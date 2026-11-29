-- Directors, writers and series creators of a title (P9-1), beside the cast.
-- Filled by the enrichment job from the TMDB answer it already reads. One row
-- per title, holding TMDB person ids (rows of `people`, as the actors are):
-- an upsert replaces a title's crew whole, with nothing to delete first.
create table public.title_crew (
  title_id  bigint    primary key references public.titles (id) on delete cascade,
  directors integer[] not null default '{}',
  writers   integer[] not null default '{}',
  creators  integer[] not null default '{}'
);

-- No index on the arrays. A person's titles (`directors @> array[id]`, and the
-- same for the others) are found by reading the table whole: with 19,000 rows
-- it is 4 MB and takes 3 ms, and the planner did not use GIN indexes on it.

-- Read by every signed-in user, written by the job only: as `title_cast`.
alter table public.title_crew enable row level security;
create policy title_crew_read on public.title_crew for select to authenticated using (true);
revoke insert, update, delete, truncate, references, trigger on public.title_crew from authenticated;

-- Search finds directors, writers and creators too. A person's titles are
-- counted over the cast and the crew, each title once. `role` is the role the
-- person has in the most titles here; a tie goes to the first of actor,
-- director, writer, creator. The return type changes, so the function is
-- dropped first; an app that does not read `role` is not affected.
drop function public.search_people(text, text, integer);

create function public.search_people(p_query text, p_kind text default null, p_limit integer default 12)
returns table (tmdb_id integer, name text, profile text, role text)
language sql stable security invoker set search_path = public
as $$
  with q as (select replace(replace(replace(trim(p_query), '\', '\\'), '%', '\%'), '_', '\_') as s),
  -- Counting titles is the slow part: only the first 500 name matches are counted
  -- (those starting with the query first), so a short query stays fast.
  matches as (
    select p.tmdb_id, p.name, p.profile, p.name ilike q.s || '%' as starts
    from people p, q
    where length(q.s) >= 2 and p.name ilike '%' || q.s || '%'
    order by starts desc
    limit 500
  ),
  -- The matched people's crew links, in one pass over the table: a lookup per
  -- person reads it whole each time (see above), and 500 of those took 2 s.
  crew as (
    select x.person_id, x.role, c.title_id
    from title_crew c
    cross join lateral (
      select unnest(c.directors) as person_id, 'director' as role
      union all
      select unnest(c.writers), 'writer'
      union all
      select unnest(c.creators), 'creator'
    ) x
    where x.person_id in (select m.tmdb_id from matches m)
  ),
  shown as (
    select l.person_id, l.role, l.title_id
    from (
      select tc.person_id, 'actor' as role, tc.title_id from matches m join title_cast tc on tc.person_id = m.tmdb_id
      union all
      select person_id, role, title_id from crew
    ) l
    join titles t on t.id = l.title_id
    where t.available and t.is_primary and (p_kind is null or t.kind = p_kind)
  ),
  totals as (select person_id, count(distinct title_id) as titles from shown group by person_id),
  roles as (
    select distinct on (person_id) person_id, role
    from (select person_id, role, count(*) as titles from shown group by person_id, role) r
    order by person_id, titles desc, array_position(array['actor', 'director', 'writer', 'creator'], role)
  )
  select m.tmdb_id, m.name, m.profile, r.role
  from matches m
  join totals t on t.person_id = m.tmdb_id
  join roles r on r.person_id = m.tmdb_id
  -- Names starting with the query, then the people with the most titles here.
  order by m.starts desc, t.titles desc, m.name
  limit least(greatest(p_limit, 0), 50)
$$;

revoke execute on function public.search_people(text, text, integer) from public, anon;
grant execute on function public.search_people(text, text, integer) to authenticated;
