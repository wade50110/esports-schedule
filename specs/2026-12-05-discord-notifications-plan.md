# Discord 賽程通知 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 每天 00:00／12:00（Asia/Taipei）把當天賽程發到 Discord 並 tag 指定的人，開賽前一小時也發一則。

> **2026-12-06 更新：** Discord 開賽前提醒已取消（`alertMessage`、`due_notifications()` 的 `match` 行都已移除，見設計文件）。下面是當初的計畫，保留作紀錄。

**Architecture:** 沿用現有每 10 分鐘的 `java backend/Sync.java`。Supabase 函式負責挑資料並回傳以 TAB 分隔的文字行（跟 `due_notifications()` 相同模式），Java 只負責排版與 POST 到 Discord Webhook。

**Tech Stack:** JDK 21 單檔 Java（無第三方套件）、Supabase Postgres + PostgREST、GitHub Actions。

**Spec:** `specs/2026-12-05-discord-notifications-design.md`

## Global Constraints
- 不加任何依賴；`java backend/Sync.java` 直接跑。
- 環境變數：`DISCORD_WEBHOOK_URL`（機密）、`DISCORD_MENTION_IDS`（逗號分隔的使用者 ID）。兩者都是選填；沒設 Webhook 時略過 Discord，網頁推播照常。
- 時區一律 `Asia/Taipei`；每日時段 00:00 與 12:00；超過時段 3 小時不補發。
- 永遠不把 Webhook 網址印進 log（公開 repo 的 Actions log 是公開的）。
- `allowed_mentions.users` 只放設定的 ID。
- 不 commit，除非使用者要求。

## Review Focus
1. 沒有任何網頁推播訂閱者時，開賽提醒仍要發到 Discord → `due_notifications()` 的 `match` 行來自 `due`，不經過 cross join。
2. 舊版 Java 搭新版 SQL（或反過來）在部署空窗期不能弄壞推播 → `match` 行對舊版 Java 會在 base64 decode 時丟例外並被逐行 catch。
3. 沒設 `DISCORD_WEBHOOK_URL` 時不能佔掉當前時段 → `digest()` 在呼叫 `due_digest()` 前先檢查。
4. 聯賽或直播網址為 NULL 時欄位不能錯位 → SQL 一律 `coalesce(x, '')`；Java 用 `split("\t", -1)`。selftest 覆蓋空聯賽、空網址。
5. Discord 回錯誤時 log 不含 Webhook token → `discord()` 自行處理錯誤，不走 `send()`。

---

### Task 1: Supabase 函式

**Files:**
- Modify: `supabase/schema.sql`（`due_notifications()`、新增 `digest_slots`、`due_digest()`、權限）
- Create: `supabase/upgrade-discord.sql`（現有資料庫跑一次：`create or replace due_notifications()`、建表、建函式、權限、`notify pgrst, 'reload schema'`）

**Interfaces:**
- Produces: `due_notifications()` 除原有推播行外，每場到期比賽多一行 `match TAB HH:MI TAB title TAB league TAB stream_url`。
- Produces: `due_digest()` 回傳 `HH:MI TAB status TAB title TAB league` 每行一場（依 `begin_at` 排序）；已發過、超過 3 小時或當天沒比賽時回傳 `''`。只授權 `service_role`。

- [ ] 寫 SQL。`due_digest()` 用 data-modifying CTE `insert into digest_slots ... on conflict do nothing returning slot` 搶時段，主查詢 `where exists (select from claimed)`；排除 `canceled`、`postponed`。
- [ ] 驗證：本機沒有 Postgres，逐行人工檢查；實際執行由使用者在 SQL Editor 完成。

### Task 2: Sync.java 排版函式（TDD）

**Files:** Modify `backend/Sync.java`（`selfTest()` 加檢查，新增純函式）

**Interfaces:**
- `static String json(String s)`：JSON 字串字面值（含引號），跳脫 `"`、`\`、`\n`、`\r`、`\t` 與其他 < 0x20 字元。
- `static List<String> mentionIds(String raw)`：以逗號／空白切開，只留 17–20 位數字。
- `static String discordBody(String content, List<String> ids)`：`{"content":"<@id> <@id>\n…","allowed_mentions":{"users":["id",…]}}`；沒有 ID 時不加前綴、`users` 為 `[]`。
- `static String alertMessage(List<String[]> matches)`：每個元素 `{time, title, league, url}` → `🔔 **title** time 開打 · league`，有網址時下一行 `<url>`。
- `static String digestMessage(LocalDate day, String lines)`：標題 `📅 **今天 MM/dd（週X）的比賽**`，每場 `` `HH:MI` title · league``，`running` 加「（進行中）」、`finished` 加「（已結束）」；空輸入回傳 `null`。

- [ ] 在 `selfTest()` 加檢查（JSON 跳脫、有／無 mention 的 body、digest 含已結束與空聯賽、alert 含空網址、`mentionIds` 過濾非法值、空 digest 回 `null`）。
- [ ] 執行 `java backend/Sync.java selftest`，預期編譯失敗。
- [ ] 實作上述函式。
- [ ] 再跑 selftest，預期印出 `selftest ok`。

### Task 3: 串接 Discord 發送與 workflow／README

**Files:** Modify `backend/Sync.java`、`.github/workflows/sync.yml`、`README.md`

**Interfaces:**
- `static String optEnv(String name)`：未設或空白回傳 `null`。
- `static void discord(String content)`：沒設 Webhook → 印 skip 並返回；網址不符 `https://([a-z]+\.)?discord(app)?\.com/api/webhooks/…` → 丟例外；HTTP ≥ 300 → 丟例外（訊息只含狀態碼與回應內容）。
- `static void digest()`：沒設 Webhook 直接返回；呼叫 `rpc/due_digest`（`Accept: text/plain`），有內容才 `discord(...)`。
- `notifyDue()`：`match\t` 開頭的行收集起來，推播迴圈後 `discord(alertMessage(...))`，失敗只記 log。
- `main`：新增 `discordtest` 模式；預設模式改為 `sync(); notifyDue(); digest();`。

- [ ] 實作以上串接。
- [ ] `sync.yml` 傳入 `DISCORD_WEBHOOK_URL`、`DISCORD_MENTION_IDS`。
- [ ] README 補 Discord 設定步驟、`discordtest`、架構圖。
- [ ] 驗證：selftest 通過；`discordtest` 不設 Webhook 時印 skip；用假 Webhook 網址時錯誤訊息不含網址。
