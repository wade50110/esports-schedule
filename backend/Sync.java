// Pulls T1 (LoL) and Team Spirit (CS2) matches from PandaScore into Supabase,
// then sends a Web Push to every subscriber and a Discord message for matches starting within the hour,
// plus a Discord digest of the day's matches after 00:00 and 12:00 Asia/Taipei.
// Needs only JDK 21, no build step:
//   java backend/Sync.java              sync + notify (what the GitHub Action runs)
//   java backend/Sync.java keys         print a new VAPID key pair
//   java backend/Sync.java selftest     check push encryption against RFC 8291's example, and Discord formatting
//   java backend/Sync.java discordtest  post a test message to DISCORD_WEBHOOK_URL
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

public class Sync {
    // {PandaScore game path, name shown in the calendar, PandaScore team slug}
    static final String[][] TEAMS = {{"lol", "T1", "t1"}, {"csgo", "Team Spirit", "spirit"}};
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    static final Base64.Decoder UNB64 = Base64.getUrlDecoder();

    public static void main(String[] args) throws Exception {
        switch (args.length > 0 ? args[0] : "run") {
            case "keys" -> {
                KeyPair kp = newKeyPair();
                System.out.println("VAPID_PUBLIC_KEY=" + B64.encodeToString(raw((ECPublicKey) kp.getPublic())));
                System.out.println("VAPID_PRIVATE_KEY=" + B64.encodeToString(fixed32(((ECPrivateKey) kp.getPrivate()).getS())));
            }
            case "selftest" -> selfTest();
            case "discordtest" -> {
                if (discord("✅ Discord 通知設定成功，之後的賽程提醒會發到這個頻道。")) {
                    System.out.println("discord test sent, tagging " + mentionIds(optEnv("DISCORD_MENTION_IDS")).size() + " user(s) and "
                            + mentionIds(optEnv("DISCORD_ROLE_IDS")).size() + " role(s)");
                }
            }
            default -> {
                sync();
                notifyDue();
                digest();
            }
        }
    }

    static void sync() throws Exception {
        for (String[] t : TEAMS) {
            // Newest first, so the 30 rows are the upcoming matches plus the latest results.
            URI uri = URI.create("https://api.pandascore.co/" + t[0] + "/matches?filter%5Bopponent_id%5D=" + t[2]
                    + "&sort=-scheduled_at&per_page=30");
            String matches = send(HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + env("PANDASCORE_TOKEN")).build());
            // The JSON is handed to Postgres as-is; sync_matches() in schema.sql picks the fields.
            String count = send(supabase("/rest/v1/rpc/sync_matches").header("Content-Type", "application/json")
                    .POST(BodyPublishers.ofString("{\"game_path\":\"" + t[0] + "\",\"team_name\":\"" + t[1] + "\",\"payload\":" + matches + "}"))
                    .build());
            System.out.println("synced " + t[1] + ": " + count + " matches" + (count.equals("0") ? " (check the slug in TEAMS)" : ""));
        }
    }

    static void notifyDue() throws Exception {
        // One line per (match, subscriber): endpoint TAB p256dh TAB auth TAB payload-json
        // and one per match for Discord:    match TAB HH:MI TAB title TAB league TAB stream url
        String lines = send(supabase("/rest/v1/rpc/due_notifications").header("Content-Type", "application/json")
                .header("Accept", "text/plain").POST(BodyPublishers.ofString("{}")).build());
        int sent = 0;
        List<String[]> discordMatches = new ArrayList<>();
        for (String line : lines.split("\n")) {
            if (line.isBlank()) continue;
            if (line.startsWith("match\t")) {
                discordMatches.add(Arrays.copyOfRange(line.split("\t", -1), 1, 5));
                continue;
            }
            String[] f = line.split("\t", 4);
            try {
                int status = push(f[0], f[1], f[2], f[3]);
                if (status == 404 || status == 410) { // the browser unsubscribed
                    send(supabase("/rest/v1/push_subscriptions?endpoint=eq." + URLEncoder.encode(f[0], UTF_8)).DELETE().build());
                } else if (status >= 300) {
                    System.err.println("push rejected: " + status + " " + URI.create(f[0]).getHost());
                } else {
                    sent++;
                }
            } catch (Exception e) { // one bad subscription must not stop the others
                System.err.println("push failed: " + e);
            }
        }
        System.out.println("pushes sent: " + sent);
        if (discordMatches.isEmpty()) return;
        try {
            if (discord(alertMessage(discordMatches))) System.out.println("discord alerts sent: " + discordMatches.size());
        } catch (Exception e) { // the Web Push already went out; report and carry on
            System.err.println("discord failed: " + e);
        }
    }

    static void digest() {
        // Asking due_digest() uses up the current slot, so don't ask when nothing could be sent.
        if (optEnv("DISCORD_WEBHOOK_URL") == null) return;
        try {
            // Today's matches, one per line: HH:MI TAB status TAB title TAB league. Empty unless a 00:00 / 12:00 slot just began.
            String lines = send(supabase("/rest/v1/rpc/due_digest").header("Content-Type", "application/json")
                    .header("Accept", "text/plain").POST(BodyPublishers.ofString("{}")).build());
            String message = digestMessage(LocalDate.now(TAIPEI), lines);
            if (message != null && discord(message)) System.out.println("discord digest sent");
        } catch (Exception e) { // like the alerts: report and carry on, so a Discord problem never fails the sync run
            System.err.println("discord digest failed: " + e);
        }
    }

    static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");

    // Returns false when DISCORD_WEBHOOK_URL is not set.
    static boolean discord(String content) throws Exception {
        String url = optEnv("DISCORD_WEBHOOK_URL");
        if (url == null) {
            System.out.println("discord: DISCORD_WEBHOOK_URL not set, skipped");
            return false;
        }
        // The URL's path is the webhook's secret and this repo's Actions logs are public, so no error here may contain it:
        // the strict pattern keeps URI.create from failing with the URL in its message, and send() is not used for the same reason.
        if (!url.matches("https://([a-z]+\\.)?discord(app)?\\.com/api/webhooks/\\d+/[\\w-]+(\\?[\\w=&-]*)?")) {
            throw new IllegalStateException("DISCORD_WEBHOOK_URL is not a Discord webhook URL");
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(discordBody(content, mentionIds(optEnv("DISCORD_MENTION_IDS")), mentionIds(optEnv("DISCORD_ROLE_IDS")))))
                .build();
        var res = HTTP.send(req, BodyHandlers.ofString());
        if (res.statusCode() >= 300) {
            throw new IllegalStateException("discord rejected the message: " + res.statusCode() + " " + redact(res.body(), url));
        }
        return true;
    }

    static int push(String endpoint, String p256dh, String auth, String payload) throws Exception {
        URI uri = URI.create(endpoint);
        byte[] salt = new byte[16];
        new java.security.SecureRandom().nextBytes(salt);
        byte[] body = encrypt(payload.getBytes(UTF_8), UNB64.decode(p256dh), UNB64.decode(auth), newKeyPair(), salt);
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30)) // a stalled push service must not eat the whole run
                .header("TTL", "3600")
                .header("Urgency", "high")
                .header("Content-Encoding", "aes128gcm")
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", "vapid t=" + vapidJwt(uri) + ", k=" + env("VAPID_PUBLIC_KEY"))
                .POST(BodyPublishers.ofByteArray(body)).build();
        return HTTP.send(req, BodyHandlers.discarding()).statusCode();
    }

    // --- Discord message formatting.

    // Each match is {HH:MI, title, league, stream url}, from the "match" lines of due_notifications().
    static String alertMessage(List<String[]> matches) {
        StringBuilder b = new StringBuilder();
        for (String[] m : matches) {
            if (!b.isEmpty()) b.append('\n');
            b.append("🔔 **").append(m[1]).append("** ").append(m[0]).append(" 開打");
            if (!m[2].isEmpty()) b.append(" · ").append(m[2]);
            if (!m[3].isEmpty()) b.append("\n<").append(m[3]).append('>'); // <> keeps Discord from adding a link preview
        }
        return b.toString();
    }

    // lines come from due_digest(): HH:MI TAB status TAB title TAB league, after a "first" line on the very first digest
    // (which is sent even without matches, to show the setup works). Returns null when there is nothing to send.
    static String digestMessage(LocalDate day, String lines) {
        boolean first = false;
        StringBuilder b = new StringBuilder();
        for (String line : lines.split("\n")) {
            if (line.isBlank()) continue;
            if (line.equals("first")) {
                first = true;
                continue;
            }
            String[] f = line.split("\t", -1);
            b.append("\n`").append(f[0]).append("` ").append(f[2]);
            if (!f[3].isEmpty()) b.append(" · ").append(f[3]);
            if (f[1].equals("running")) b.append("（進行中）");
            if (f[1].equals("finished")) b.append("（已結束）");
        }
        String date = day.format(DateTimeFormatter.ofPattern("MM/dd")) + "（" + day.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.TAIWAN) + "）";
        String start = first ? "✅ **賽程通知已啟動**\n" : "";
        if (b.isEmpty()) return first ? start + "📅 今天 " + date + "沒有比賽" : null;
        return start + "📅 **今天 " + date + "的比賽**" + b;
    }

    // allowed_mentions limits pings to these users and roles, so "@everyone" in a match title pings nobody.
    static String discordBody(String content, List<String> userIds, List<String> roleIds) {
        String mentions = java.util.stream.Stream.concat(userIds.stream().map(id -> "<@" + id + ">"), roleIds.stream().map(id -> "<@&" + id + ">"))
                .collect(Collectors.joining(" "));
        return "{\"content\":" + json(mentions.isEmpty() ? content : mentions + "\n" + content)
                + ",\"allowed_mentions\":{\"users\":[" + userIds.stream().map(Sync::json).collect(Collectors.joining(","))
                + "],\"roles\":[" + roleIds.stream().map(Sync::json).collect(Collectors.joining(",")) + "]}}";
    }

    // DISCORD_MENTION_IDS (users) and DISCORD_ROLE_IDS (roles): every standalone 17-20 digit number is an id, whatever
    // separates them (full-width commas typed with a Chinese IME, pasted <@id> / <@&id> mentions, spaces).
    static List<String> mentionIds(String raw) {
        if (raw == null) return List.of();
        return java.util.regex.Pattern.compile("(?<!\\d)\\d{17,20}(?!\\d)").matcher(raw).results().map(m -> m.group()).toList();
    }

    // An error page from Discord (a redirect, say) could quote the webhook URL: keep its token out of the public log.
    static String redact(String text, String webhookUrl) {
        String token = webhookUrl.replaceAll("^.*/webhooks/\\d+/([\\w-]+).*$", "$1");
        String safe = text.replace(token, "***");
        return safe.length() > 300 ? safe.substring(0, 300) : safe;
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> b.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
            }
        }
        return b.append('"').toString();
    }

    // RFC 8291 (aes128gcm) with a single record.
    static byte[] encrypt(byte[] plaintext, byte[] uaPublic, byte[] authSecret, KeyPair as, byte[] salt) throws Exception {
        KeyAgreement ecdh = KeyAgreement.getInstance("ECDH");
        ecdh.init(as.getPrivate());
        ecdh.doPhase(publicKey(uaPublic), true);
        byte[] asPublic = raw((ECPublicKey) as.getPublic());
        byte[] prkKey = hmac(authSecret, ecdh.generateSecret());
        byte[] ikm = hmac(prkKey, concat("WebPush: info\0".getBytes(US_ASCII), uaPublic, asPublic, new byte[]{1}));
        byte[] prk = hmac(salt, ikm);
        byte[] cek = Arrays.copyOf(hmac(prk, "Content-Encoding: aes128gcm\0\1".getBytes(US_ASCII)), 16);
        byte[] nonce = Arrays.copyOf(hmac(prk, "Content-Encoding: nonce\0\1".getBytes(US_ASCII)), 12);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] ciphertext = aes.doFinal(concat(plaintext, new byte[]{2})); // 0x02: last-record padding delimiter
        return concat(salt, ByteBuffer.allocate(4).putInt(4096).array(), new byte[]{65}, asPublic, ciphertext);
    }

    // RFC 8292 VAPID token, ES256.
    static String vapidJwt(URI endpoint) throws Exception {
        String claims = "{\"aud\":\"" + endpoint.getScheme() + "://" + endpoint.getRawAuthority() + "\",\"exp\":"
                + (Instant.now().getEpochSecond() + 12 * 3600) + ",\"sub\":\"" + env("VAPID_SUBJECT") + "\"}";
        String unsigned = B64.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(UTF_8)) + "."
                + B64.encodeToString(claims.getBytes(UTF_8));
        Signature es256 = Signature.getInstance("SHA256withECDSAinP1363Format");
        es256.initSign(privateKey(UNB64.decode(env("VAPID_PRIVATE_KEY"))));
        es256.update(unsigned.getBytes(US_ASCII));
        return unsigned + "." + B64.encodeToString(es256.sign());
    }

    static void selfTest() throws Exception {
        // Inputs and expected output from RFC 8291 section 5 / appendix A.
        KeyPair as = new KeyPair(publicKey(b64("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")),
                privateKey(b64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")));
        byte[] got = encrypt(b64("V2hlbiBJIGdyb3cgdXAsIEkgd2FudCB0byBiZSBhIHdhdGVybWVsb24"),
                b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"),
                b64("BTBZMqHH6r4Tts7J_aSIgg"), as, b64("DGv6ra1nlYgDCS1FRnbzlw"));
        byte[] want = concat(b64("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8"),
                b64("8pfeW0KbunFT06SuDKoJH9Ql87S1QUrdirN6GcG7sFz1y1sqLgVi1VhjVkHsUoEsbI_0LpXMuGvnzQ"));
        check(Arrays.equals(got, want), "RFC 8291 encryption");

        // A token signed with a fresh key must verify against the public half we would publish.
        KeyPair kp = newKeyPair();
        byte[] d = fixed32(((ECPrivateKey) kp.getPrivate()).getS());
        Signature es256 = Signature.getInstance("SHA256withECDSAinP1363Format");
        es256.initSign(privateKey(d));
        es256.update("x".getBytes(US_ASCII));
        byte[] sig = es256.sign();
        es256.initVerify(publicKey(raw((ECPublicKey) kp.getPublic())));
        es256.update("x".getBytes(US_ASCII));
        check(sig.length == 64 && es256.verify(sig), "VAPID ES256 signature");

        check(json("a\"b\\c\nd\te\u0001ü").equals("\"a\\\"b\\\\c\\nd\\te\\u0001ü\""), "JSON string escaping");
        check(mentionIds(" 123456789012345678, 98765432109876543210\nabc,12 ").equals(List.of("123456789012345678", "98765432109876543210")),
                "mention ids keep only Discord user ids");
        check(mentionIds(null).isEmpty(), "mention ids when unset");
        check(mentionIds("123456789012345678，<@234567890123456789>、<@!345678901234567890> 1234567890123456789012").equals(
                List.of("123456789012345678", "234567890123456789", "345678901234567890")),
                "mention ids with full-width separators and pasted mentions");
        String hook = "https://discord.com/api/webhooks/123/SECRET-token_x?thread_id=9";
        String redacted = redact("<a href=\"" + hook + "\">moved</a>" + "x".repeat(1000), hook);
        check(!redacted.contains("SECRET-token_x") && redacted.length() <= 300, "Discord errors hide the webhook token");
        check(discordBody("hi", List.of("111111111111111111", "222222222222222222"), List.of()).equals(
                "{\"content\":\"<@111111111111111111> <@222222222222222222>\\nhi\",\"allowed_mentions\":{\"users\":[\"111111111111111111\",\"222222222222222222\"],\"roles\":[]}}"),
                "Discord body pings only the listed users");
        check(discordBody("hi", List.of(), List.of("333333333333333333")).equals(
                "{\"content\":\"<@&333333333333333333>\\nhi\",\"allowed_mentions\":{\"users\":[],\"roles\":[\"333333333333333333\"]}}"),
                "Discord body pings the listed roles");
        check(discordBody("hi", List.of("111111111111111111"), List.of("333333333333333333")).startsWith(
                "{\"content\":\"<@111111111111111111> <@&333333333333333333>\\nhi\""), "Discord body with users and roles");
        check(discordBody("@everyone hi", List.of(), List.of()).equals("{\"content\":\"@everyone hi\",\"allowed_mentions\":{\"users\":[],\"roles\":[]}}"),
                "Discord body without mentions pings nobody");
        check(alertMessage(List.of(new String[]{"17:00", "T1 vs GEN", "LCK · Spring", "https://www.twitch.tv/lck"},
                new String[]{"18:30", "Team Spirit vs NAVI", "", ""})).equals(
                "🔔 **T1 vs GEN** 17:00 開打 · LCK · Spring\n<https://www.twitch.tv/lck>\n🔔 **Team Spirit vs NAVI** 18:30 開打"),
                "Discord match alert");
        check(digestMessage(LocalDate.of(2026, 12, 6),
                "10:00\tfinished\tTeam Spirit vs NAVI\tIEM Katowice\n15:00\trunning\tT1 vs HLE\t\n17:00\tnot_started\tT1 vs GEN\tLCK").equals(
                "📅 **今天 12/06（週日）的比賽**\n`10:00` Team Spirit vs NAVI · IEM Katowice（已結束）\n`15:00` T1 vs HLE（進行中）\n`17:00` T1 vs GEN · LCK"),
                "Discord daily digest");
        check(digestMessage(LocalDate.of(2026, 12, 6), "") == null, "no daily digest without matches");
        check(digestMessage(LocalDate.of(2026, 12, 6), "first\n17:00\tnot_started\tT1 vs GEN\tLCK").equals(
                "✅ **賽程通知已啟動**\n📅 **今天 12/06（週日）的比賽**\n`17:00` T1 vs GEN · LCK"), "first digest announces the start");
        check(digestMessage(LocalDate.of(2026, 12, 6), "first").equals("✅ **賽程通知已啟動**\n📅 今天 12/06（週日）沒有比賽"),
                "first digest is sent even without matches");
        System.out.println("selftest ok");
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what + " failed");
        System.out.println("ok: " + what);
    }

    static HttpRequest.Builder supabase(String path) {
        String key = env("SUPABASE_SERVICE_KEY");
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(env("SUPABASE_URL").replaceAll("/+$", "") + path)).header("apikey", key);
        // Legacy service_role keys are JWTs and also go in Authorization; the newer sb_secret_ keys are not JWTs.
        return key.startsWith("eyJ") ? b.header("Authorization", "Bearer " + key) : b;
    }

    static String send(HttpRequest req) throws Exception {
        var res = HTTP.send(req, BodyHandlers.ofString());
        if (res.statusCode() >= 300) {
            throw new IllegalStateException(req.method() + " " + req.uri().getHost() + req.uri().getPath() + " -> " + res.statusCode() + " " + res.body());
        }
        return res.body();
    }

    static String env(String name) {
        String v = optEnv(name);
        if (v == null) throw new IllegalStateException("missing environment variable " + name);
        return v;
    }

    static String optEnv(String name) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? null : v.trim();
    }

    // --- P-256 key plumbing: browsers use raw 65-byte public keys and 32-byte private keys.

    static final ECParameterSpec P256 = p256();

    static ECParameterSpec p256() {
        try {
            AlgorithmParameters p = AlgorithmParameters.getInstance("EC");
            p.init(new ECGenParameterSpec("secp256r1"));
            return p.getParameterSpec(ECParameterSpec.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    static ECPublicKey publicKey(byte[] raw) throws Exception {
        if (raw.length != 65 || raw[0] != 4) throw new IllegalArgumentException("not an uncompressed P-256 key");
        ECPoint w = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)), new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
        return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, P256));
    }

    static ECPrivateKey privateKey(byte[] d) throws Exception {
        return (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(new BigInteger(1, d), P256));
    }

    static byte[] raw(ECPublicKey k) {
        return concat(new byte[]{4}, fixed32(k.getW().getAffineX()), fixed32(k.getW().getAffineY()));
    }

    static byte[] fixed32(BigInteger n) { // BigInteger bytes may carry a sign byte or be shorter than 32
        byte[] b = n.toByteArray(), out = new byte[32];
        int len = Math.min(b.length, 32);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }

    static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    static byte[] concat(byte[]... parts) {
        ByteBuffer buf = ByteBuffer.allocate(Arrays.stream(parts).mapToInt(p -> p.length).sum());
        for (byte[] p : parts) buf.put(p);
        return buf.array();
    }

    static byte[] b64(String s) {
        return UNB64.decode(s);
    }
}
