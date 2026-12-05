-- Run once: Supabase dashboard -> SQL Editor -> paste this file -> Run.

create table matches (
  id         bigint primary key,          -- PandaScore match id
  game       text not null,               -- PandaScore game path: lol / csgo
  team       text not null,               -- T1 / Team Spirit
  title      text not null,               -- e.g. "T1 vs GEN"
  league     text,
  begin_at   timestamptz not null,
  status     text,                        -- not_started / running / finished / canceled / postponed
  stream_url text,
  notified   boolean not null default false
);
alter table matches enable row level security;
create policy "anyone can read matches" on matches for select using (true);
grant select on matches to anon;
-- Newer Supabase projects do not grant new tables to service_role, and the functions below run as the caller.
grant select, insert, update on matches to service_role;

-- Browsers add themselves here from the web page; only the Java sync (service key) can read them.
-- Anyone can insert, so only real browser push services are accepted: the sync never posts to arbitrary URLs.
create table push_subscriptions (
  endpoint   text primary key check (endpoint ~ '^https://(fcm\.googleapis\.com|updates\.push\.services\.mozilla\.com|web\.push\.apple\.com|[a-z0-9-]+\.notify\.windows\.com)/\S+$'),
  p256dh     text not null check (p256dh ~ '^[A-Za-z0-9_=-]{1,200}$'),
  auth       text not null check (auth ~ '^[A-Za-z0-9_=-]{1,200}$'),
  created_at timestamptz not null default now()
);
alter table push_subscriptions enable row level security;
create policy "anyone can subscribe" on push_subscriptions for insert with check (true);
grant insert on push_subscriptions to anon;
grant select, delete on push_subscriptions to service_role; -- read by due_notifications(), dead endpoints deleted by the sync

-- Upserts one PandaScore /matches response and returns how many matches it held.
create function sync_matches(game_path text, team_name text, payload jsonb) returns int language sql as $$
  with upserted as (
    insert into matches (id, game, team, title, league, begin_at, status, stream_url)
    select (m->>'id')::bigint, game_path, team_name, m->>'name',
           concat_ws(' · ', m->'league'->>'name', m->'serie'->>'full_name'),
           -- planned time first: begin_at moves to the real start when a match begins late
           coalesce(m->>'scheduled_at', m->>'begin_at')::timestamptz,
           m->>'status',
           (select s->>'raw_url' from jsonb_array_elements(m->'streams_list') s
            order by (s->>'main')::boolean desc limit 1)
    from jsonb_array_elements(payload) m
    where coalesce(m->>'scheduled_at', m->>'begin_at') is not null
    on conflict (id) do update set
      title = excluded.title, league = excluded.league, begin_at = excluded.begin_at,
      status = excluded.status, stream_url = excluded.stream_url,
      notified = matches.notified and matches.begin_at = excluded.begin_at -- rescheduled -> notify again
    returning 1
  )
  select count(*)::int from upserted;
$$;

-- Marks matches starting soon as notified and returns one line per (match, subscriber):
-- endpoint TAB p256dh TAB auth TAB payload-json. The 15-minute look-back covers a late cron run.
-- Each match also gets one line for Discord, sent even when nobody subscribed to Web Push:
-- match TAB HH:MI (Asia/Taipei) TAB title TAB league TAB stream url.
-- An older Sync.java treats that line as a broken subscription and skips it.
-- PostgREST 12+ only answers Accept: text/plain for functions returning a domain with that name.
create domain "text/plain" as text;
create function due_notifications() returns "text/plain" language sql as $$
  with due as (
    update matches set notified = true
    where not notified
      and status in ('not_started', 'running')
      and begin_at between now() - interval '15 minutes' and now() + interval '60 minutes'
    returning title, league, begin_at, stream_url
  ), lines as (
    select concat_ws(E'\t', s.endpoint, s.p256dh, s.auth,
             json_build_object('title', d.title, 'league', d.league, 'begin_at', d.begin_at, 'url', d.stream_url)) as line
    from due d cross join push_subscriptions s
    union all
    -- translate(): a tab or newline in PandaScore text must not shift fields or start a line that looks like a subscription.
    select concat_ws(E'\t', 'match', to_char(d.begin_at at time zone 'Asia/Taipei', 'HH24:MI'),
             translate(d.title, E'\t\r\n', '   '), translate(coalesce(d.league, ''), E'\t\r\n', '   '),
             translate(coalesce(d.stream_url, ''), E'\t\r\n', '   '))
    from due d
  )
  select coalesce(string_agg(line, E'\n'), '')::"text/plain" from lines;
$$;

-- Twice-daily Discord digest: one row per 00:00 / 12:00 Asia/Taipei slot already sent.
create table digest_slots (slot timestamptz primary key);
alter table digest_slots enable row level security;
grant select, insert on digest_slots to service_role;

-- Called on every sync. If the latest 00:00 / 12:00 Asia/Taipei slot is under 3 hours old and not sent yet,
-- records it and returns today's (Asia/Taipei) matches, one per line: HH:MI TAB status TAB title TAB league.
-- Otherwise returns ''. The 3-hour limit keeps a late run from sending a stale digest, except for the very first
-- digest (nothing in digest_slots yet): it goes out on the first run after setup, starts with a "first" line,
-- and is sent even when there are no matches today.
create function due_digest() returns "text/plain" language sql as $$
  with slot as (
    select (date_trunc('day', now() at time zone 'Asia/Taipei')
            + case when extract(hour from now() at time zone 'Asia/Taipei') >= 12 then interval '12 hours' else interval '0 hours' end
           ) at time zone 'Asia/Taipei' as starts,
           not exists (select from digest_slots) as is_first -- every part of this statement sees the table before the insert
  ), claimed as (
    insert into digest_slots (slot)
    select starts from slot where is_first or now() < starts + interval '3 hours'
    on conflict do nothing
    returning slot
  ), today as (
    select string_agg(concat_ws(E'\t', to_char(m.begin_at at time zone 'Asia/Taipei', 'HH24:MI'),
             coalesce(m.status, ''), translate(m.title, E'\t\r\n', '   '), translate(coalesce(m.league, ''), E'\t\r\n', '   ')),
             E'\n' order by m.begin_at) as lines
    from matches m
    where (m.begin_at at time zone 'Asia/Taipei')::date = (now() at time zone 'Asia/Taipei')::date
      and m.status not in ('canceled', 'postponed')
  )
  select (case when exists (select from claimed)
               then concat_ws(E'\n', case when slot.is_first then 'first' end, today.lines)
               else '' end)::"text/plain"
  from slot, today;
$$;

-- All three functions are for the service key only: due_notifications() would leak subscriptions.
revoke execute on function sync_matches(text, text, jsonb), due_notifications(), due_digest() from public, anon, authenticated;
grant execute on function sync_matches(text, text, jsonb), due_notifications(), due_digest() to service_role;
