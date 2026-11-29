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

-- A person's titles: `directors @> array[id]`, and the same for the others.
create index title_crew_directors_idx on public.title_crew using gin (directors);
create index title_crew_writers_idx on public.title_crew using gin (writers);
create index title_crew_creators_idx on public.title_crew using gin (creators);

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
  hits as (
    select m.*, shown.titles, shown.role
    from matches m
    cross join lateral (
      select count(distinct l.title_id) as titles,
        (array_agg(l.role order by l.role_titles desc, array_position(array['actor', 'director', 'writer', 'creator'], l.role)))[1] as role
      from (
        select x.title_id, x.role, count(*) over (partition by x.role) as role_titles
        from (
          select tc.title_id, 'actor' as role from title_cast tc where tc.person_id = m.tmdb_id
          union all
          select c.title_id, 'director' from title_crew c where c.directors @> array[m.tmdb_id]
          union all
          select c.title_id, 'writer' from title_crew c where c.writers @> array[m.tmdb_id]
          union all
          select c.title_id, 'creator' from title_crew c where c.creators @> array[m.tmdb_id]
        ) x
        join titles t on t.id = x.title_id
        where t.available and t.is_primary and (p_kind is null or t.kind = p_kind)
      ) l
    ) shown
  )
  select tmdb_id, name, profile, role from hits
  where titles > 0
  -- Names starting with the query, then the people with the most titles here.
  order by starts desc, titles desc, name
  limit least(greatest(p_limit, 0), 50)
$$;

revoke execute on function public.search_people(text, text, integer) from public, anon;
grant execute on function public.search_people(text, text, integer) to authenticated;
