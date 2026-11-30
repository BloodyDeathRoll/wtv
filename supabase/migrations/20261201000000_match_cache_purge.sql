-- The match function's caches are shared and keyed by what callers send, so rows no TV asks for again pile up (#234).
-- Measured 2026-11-30: tmdb_cache was 46 MB for 18,677 titles. A row is read again after 30 days (tmdb_cache) or
-- checked again after 60 (match_cache) when a TV asks, which renews its time; one not renewed in 90 days is dropped.
-- match_call does it on about one call in 500, so no job is needed.
create index tmdb_cache_fetched_idx on public.tmdb_cache (fetched_at);
create index match_cache_matched_idx on public.match_cache (matched_at);

create or replace function public.match_call(p_address text, p_limit integer)
returns boolean
language sql
volatile
set search_path = ''
as $$
  with gone as (
    delete from public.match_calls where minute < now() - interval '1 hour'
  ),
  purge as (select random() < 0.002 as now_),
  old_data as (
    delete from public.tmdb_cache where (select now_ from purge) and fetched_at < now() - interval '90 days'
  ),
  old_matches as (
    delete from public.match_cache where (select now_ from purge) and matched_at < now() - interval '90 days'
  ),
  counted as (
    insert into public.match_calls (address, minute) values (p_address, date_trunc('minute', now()))
    on conflict (address, minute) do update set n = public.match_calls.n + 1
    returning n
  )
  select n <= p_limit from counted
$$;

revoke execute on function public.match_call(text, integer) from public, anon, authenticated;
