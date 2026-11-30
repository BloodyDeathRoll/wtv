-- The match function's tables (WTV-public, G1-4). The cache is shared by every TV: what a title's names and year
-- matched on TMDB (null: no match), and TMDB's data by id. Nothing in them belongs to a user.
create table public.match_cache (
  kind       text not null check (kind in ('movie', 'series')),
  key        text not null,
  tmdb_id    integer,
  matched_at timestamptz not null default now(),
  primary key (kind, key)
);

create table public.tmdb_cache (
  kind       text not null check (kind in ('movie', 'series')),
  tmdb_id    integer not null,
  data       jsonb,
  fetched_at timestamptz not null default now(),
  primary key (kind, tmdb_id)
);

-- Calls per address and minute, for the function's limit. The address is a salted hash, never the address itself,
-- and rows go after an hour.
create table public.match_calls (
  address text not null,
  minute  timestamptz not null,
  n       integer not null default 1,
  primary key (address, minute)
);

-- Read and written by the function's service key only: no policies.
alter table public.match_cache enable row level security;
alter table public.tmdb_cache enable row level security;
alter table public.match_calls enable row level security;

-- Counts one call of `p_address` in this minute; true while it is within `p_limit`.
create function public.match_call(p_address text, p_limit integer)
returns boolean
language sql
volatile
set search_path = ''
as $$
  with gone as (
    delete from public.match_calls where minute < now() - interval '1 hour'
  ),
  counted as (
    insert into public.match_calls (address, minute) values (p_address, date_trunc('minute', now()))
    on conflict (address, minute) do update set n = public.match_calls.n + 1
    returning n
  )
  select n <= p_limit from counted
$$;

revoke execute on function public.match_call(text, integer) from public, anon, authenticated;
