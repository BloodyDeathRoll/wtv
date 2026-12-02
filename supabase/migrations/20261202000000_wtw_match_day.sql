-- WTW is asked once a day per title: a kept answer is read for 24 hours, as the
-- wtw-scores function keeps it (KEEP_HOURS).
create or replace function public.wtw_match(t public.titles)
returns integer
language sql
stable
set search_path = ''
as $$
  select round(least(s.match, 0.97) * 100)::integer
  from public.wtw_scores s
  where s.user_id = (select auth.uid()) and s.kind = t.kind and s.tmdb_id = t.tmdb_id
    and s.scored_at > now() - interval '24 hours' and s.match >= 0.005
$$;
