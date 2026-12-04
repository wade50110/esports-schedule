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
-- PostgREST 12+ only answers Accept: text/plain for functions returning a domain with that name.
create domain "text/plain" as text;
create function due_notifications() returns "text/plain" language sql as $$
  with due as (
    update matches set notified = true
    where not notified
      and status in ('not_started', 'running')
      and begin_at between now() - interval '15 minutes' and now() + interval '60 minutes'
    returning title, league, begin_at, stream_url
  )
  select coalesce(string_agg(concat_ws(E'\t', s.endpoint, s.p256dh, s.auth,
           json_build_object('title', d.title, 'league', d.league, 'begin_at', d.begin_at, 'url', d.stream_url)), E'\n'), '')::"text/plain"
  from due d cross join push_subscriptions s;
$$;

-- Both functions are for the service key only: due_notifications() would leak subscriptions.
revoke execute on function sync_matches(text, text, jsonb), due_notifications() from public, anon, authenticated;
grant execute on function sync_matches(text, text, jsonb), due_notifications() to service_role;
