-- Adds Discord notifications to a database created from an earlier schema.sql.
-- Run once: Supabase dashboard -> SQL Editor -> paste this file -> Run. Safe to run again.
-- A fresh project only needs schema.sql, which already contains everything below.

-- An earlier version of this file also changed due_notifications() to return "match" lines for Discord match alerts.
-- Those alerts were dropped on 2026-12-06; Sync.java skips such lines, so a database that ran it needs no change.

create table if not exists digest_slots (slot timestamptz primary key);
alter table digest_slots enable row level security;
grant select, insert on digest_slots to service_role;

create or replace function due_digest() returns "text/plain" language sql as $$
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

revoke execute on function due_digest() from public, anon, authenticated;
grant execute on function due_digest() to service_role;

-- Let the API see the new function right away.
notify pgrst, 'reload schema';
