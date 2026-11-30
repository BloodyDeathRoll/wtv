/**
 * A TMDB title's fields as WTV shows them: text, images, certification, top cast and crew (`enrich.ts` writes them for
 * the sync, `match.ts` returns them from the match function). No Node: the edge function runs on Deno.
 */

import type { TmdbCastMember, TmdbCrewMember, TmdbMovieFull, TmdbSeriesFull } from './tmdb.ts'

/** Cast members kept per title. */
const CAST = 15
/** Directors, and writers, kept per series: those with the most episodes. */
const SERIES_CREW = 10
/** Certification countries, in order of preference. */
const CERT_COUNTRIES = ['US', 'IL', 'GB']
export const blank = (s: string | null | undefined) => (s && s.trim() !== '' ? s.trim() : null)

export const notSame = (he: string | null, en: string | null) => (he !== null && he === en ? null : he)

/** TMDB's stand-in for an episode with no name ("Episode 3", "פרק 3"): the app writes its own. */
export function episodeName(name: string | null | undefined): string | null {
  const n = blank(name)
  return n === null || /^(Episode|פרק) \d+$/.test(n) ? null : n
}

/** The Hebrew title and synopsis from TMDB's translations, if any. */
function hebrew(t: TmdbMovieFull | TmdbSeriesFull): { title: string | null; overview: string | null } {
  const he = t.translations.translations.find(x => x.iso_639_1 === 'he')?.data
  return { title: blank(he?.title ?? he?.name), overview: blank(he?.overview) }
}

/** A title's TMDB text and images, as the `titles` columns hold them. Also what the match function returns (G1-4). */
export function tmdbFields(full: TmdbMovieFull | TmdbSeriesFull, kind: 'movie' | 'series') {
  const he = hebrew(full)
  const movie = kind === 'movie' ? (full as TmdbMovieFull) : null
  const series = kind === 'series' ? (full as TmdbSeriesFull) : null
  return {
    title_en: blank(movie ? movie.title : series!.name),
    title_he: he.title,
    overview_en: blank(full.overview),
    overview_he: he.overview,
    tmdb_genre_ids: full.genres.map(g => g.id),
    certification: movie ? movieCertification(movie) : seriesCertification(series!),
    tmdb_rating: full.vote_average > 0 ? full.vote_average : null,
    original_language: blank(full.original_language),
    tmdb_poster: full.poster_path,
    tmdb_backdrop: full.backdrop_path,
    tmdb_runtime_min: (movie ? movie.runtime : series!.episode_run_time[0]) || null,
  }
}

export function movieCertification(m: TmdbMovieFull): string | null {
  for (const country of CERT_COUNTRIES) {
    const found = m.release_dates.results.find(r => r.iso_3166_1 === country)?.release_dates.map(d => blank(d.certification)).find(Boolean)
    if (found) return found
  }
  return null
}

export function seriesCertification(s: TmdbSeriesFull): string | null {
  for (const country of CERT_COUNTRIES) {
    const found = blank(s.content_ratings.results.find(r => r.iso_3166_1 === country)?.rating)
    if (found) return found
  }
  return null
}

/** Top cast by billing order, one entry per person. */
export function topCast(cast: TmdbCastMember[]): TmdbCastMember[] {
  const seen = new Set<number>()
  return [...cast]
    .sort((a, b) => a.order - b.order)
    .filter(c => !seen.has(c.id) && seen.add(c.id))
    .slice(0, CAST)
}

export type CrewRole = 'director' | 'writer' | 'creator'

export interface CrewLink {
  id: number
  name: string
  profile_path: string | null
  role: CrewRole
}

type Person = Pick<CrewLink, 'id' | 'name' | 'profile_path'>

/** One link per person and role, in the order given. */
function links(role: CrewRole, people: Person[]): CrewLink[] {
  const seen = new Set<number>()
  return people.filter(p => !seen.has(p.id) && seen.add(p.id)).map(p => ({ id: p.id, name: p.name, profile_path: p.profile_path, role }))
}

/** A movie's directors and writers. A writer is anyone in TMDB's Writing department: screenplay, story, the book. */
export function movieCrew(crew: TmdbCrewMember[]): CrewLink[] {
  return [
    ...links('director', crew.filter(c => c.job === 'Director')),
    ...links('writer', crew.filter(c => c.department === 'Writing')),
  ]
}

/**
 * A series' creators, and its directors and writers with the most episodes,
 * [SERIES_CREW] of each. A tie goes to the lower TMDB id, so a later run keeps
 * the same people.
 */
export function seriesCrew(s: Pick<TmdbSeriesFull, 'created_by' | 'aggregate_credits'>): CrewLink[] {
  const crew = s.aggregate_credits.crew ?? []
  // A person listed twice counts once, with the episodes added up.
  const most = (people: { person: Person; episodes: number }[]) => {
    const byId = new Map<number, { person: Person; episodes: number }>()
    for (const p of people) byId.set(p.person.id, { person: p.person, episodes: (byId.get(p.person.id)?.episodes ?? 0) + p.episodes })
    return [...byId.values()].sort((a, b) => b.episodes - a.episodes || a.person.id - b.person.id).slice(0, SERIES_CREW).map(p => p.person)
  }
  // "Director" is one job of the Directing department; the others (script supervisor, assistants) are not directors.
  const directors = crew
    .map(c => ({ person: c, episodes: (c.jobs ?? []).filter(j => j.job === 'Director').reduce((sum, j) => sum + j.episode_count, 0) }))
    .filter(d => d.episodes > 0)
  const writers = crew.filter(c => c.department === 'Writing').map(c => ({ person: c, episodes: c.total_episode_count ?? 0 }))
  return [...links('creator', s.created_by ?? []), ...links('director', most(directors)), ...links('writer', most(writers))]
}
