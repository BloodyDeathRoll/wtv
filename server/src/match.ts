/**
 * The match function's work (WTV-public, G1-4): titles a TV sends (names, years, the provider's TMDB ids; never a
 * login) in, TMDB text, images, genres, cast and crew out. Matching is `details.ts`'s, and the fields are `enrich.ts`'s,
 * so a TV with any provider shows what today's WTV shows.
 *
 * A shared cache answers a title another TV asked for already: a match by its names and year, and TMDB's data by TMDB
 * id. Nothing per user is stored.
 */

import { blank, movieCrew, seriesCrew, tmdbFields, topCast } from './tmdb-fields.ts'
import { matchMovie, matchSeries, nameKey, titleNames } from './tmdb-match.ts'
import type { Tmdb, TmdbMovieFull, TmdbSeriesFull } from './tmdb.ts'

export type Kind = 'movie' | 'series'

/** A title as the TV knows it from its provider. */
export interface MatchInput {
  kind: Kind
  name: string
  year: number | null
  /** The provider's TMDB id, when it gives one: no search then. */
  tmdbId?: number | null
  castNames?: string | null
  /** Movies: the length, for a match without a year. */
  durationSecs?: number | null
  /** Series: the provider's TMDB season ids, and episodes per season. */
  seasonIds?: number[]
  episodeCounts?: Record<number, number>
}

export interface Person {
  id: number
  name: string
  profile: string | null
}

export type TmdbData = ReturnType<typeof tmdbFields> & {
  tmdb_id: number
  year: number | null
  cast: (Person & { character: string | null })[]
  crew: (Person & { role: 'director' | 'writer' | 'creator' })[]
}

/** What the cache holds. A miss is `undefined`; a title TMDB has no match for is cached as `null`. */
export interface MatchStore {
  matches(kind: Kind, keys: string[]): Promise<Map<string, { tmdbId: number | null; at: number }>>
  saveMatches(rows: { kind: Kind; key: string; tmdbId: number | null; at: number }[]): Promise<void>
  data(kind: Kind, ids: number[]): Promise<Map<number, { data: TmdbData | null; at: number }>>
  saveData(rows: { kind: Kind; tmdbId: number; data: TmdbData | null; at: number }[]): Promise<void>
}

/** Titles per call. */
export const MAX_TITLES = 50
/** A title with no match is searched again after this: the provider may list more of it, TMDB may add it. */
export const NO_MATCH_DAYS = 14
/** TMDB data is read again after this: names, images and cast change. */
export const DATA_DAYS = 30
const DAY_MS = 24 * 60 * 60 * 1000

/** What a match is cached by: the kind, the names as compared, and the year. */
export function matchKey(t: Pick<MatchInput, 'kind' | 'name' | 'year'>): string {
  return `${t.kind}|${titleNames(t.name).map(nameKey).join('/')}|${t.year ?? ''}`
}

/** One answer per title, in order: its TMDB data, or null when no match was found. */
export async function matchTitles(tmdb: Tmdb, store: MatchStore, titles: MatchInput[], now = Date.now()): Promise<(TmdbData | null)[]> {
  const ids: (number | null)[] = new Array(titles.length).fill(null)
  for (const kind of ['movie', 'series'] as const) {
    const asked = titles.map((t, i) => ({ t, i })).filter(x => x.t.kind === kind)
    const searched = asked.filter(x => !(x.t.tmdbId && x.t.tmdbId > 0))
    for (const x of asked) if (x.t.tmdbId && x.t.tmdbId > 0) ids[x.i] = x.t.tmdbId
    const cached = await store.matches(kind, [...new Set(searched.map(x => matchKey(x.t)))])
    const found: { kind: Kind; key: string; tmdbId: number | null; at: number }[] = []
    for (const x of searched) {
      const key = matchKey(x.t)
      const hit = cached.get(key) ?? found.find(f => f.key === key)
      if (hit && (hit.tmdbId !== null || now - hit.at < NO_MATCH_DAYS * DAY_MS)) {
        ids[x.i] = hit.tmdbId
        continue
      }
      const id = kind === 'movie'
        ? await matchMovie(tmdb, x.t, x.t.durationSecs ?? null)
        : await matchSeries(tmdb, { name: x.t.name, year: x.t.year, castNames: x.t.castNames ?? null }, x.t.seasonIds ?? [], x.t.episodeCounts ?? {})
      found.push({ kind, key, tmdbId: id, at: now })
      ids[x.i] = id
    }
    if (found.length > 0) await store.saveMatches(found)
  }

  const out: (TmdbData | null)[] = new Array(titles.length).fill(null)
  for (const kind of ['movie', 'series'] as const) {
    const wanted = [...new Set(titles.flatMap((t, i) => (t.kind === kind && ids[i] !== null ? [ids[i]!] : [])))]
    if (wanted.length === 0) continue
    const cached = await store.data(kind, wanted)
    const fresh: { kind: Kind; tmdbId: number; data: TmdbData | null; at: number }[] = []
    const data = new Map<number, TmdbData | null>()
    for (const id of wanted) {
      const hit = cached.get(id)
      if (hit && now - hit.at < DATA_DAYS * DAY_MS) {
        data.set(id, hit.data)
        continue
      }
      const full = kind === 'movie' ? await tmdb.movieFull(id) : await tmdb.seriesFull(id)
      const d = full === null ? null : tmdbData(id, kind, full)
      fresh.push({ kind, tmdbId: id, data: d, at: now })
      data.set(id, d)
    }
    if (fresh.length > 0) await store.saveData(fresh)
    titles.forEach((t, i) => {
      if (t.kind === kind && ids[i] !== null) out[i] = data.get(ids[i]!) ?? null
    })
  }
  return out
}

/** A TMDB title as the TV stores it: `enrich.ts`'s fields, the year, the top cast and the crew. */
export function tmdbData(id: number, kind: Kind, full: TmdbMovieFull | TmdbSeriesFull): TmdbData {
  const movie = kind === 'movie' ? (full as TmdbMovieFull) : null
  const series = kind === 'series' ? (full as TmdbSeriesFull) : null
  const date = movie ? movie.release_date : series!.first_air_date
  return {
    tmdb_id: id,
    ...tmdbFields(full, kind),
    year: Number(date?.slice(0, 4)) || null,
    cast: topCast(movie ? movie.credits.cast : series!.aggregate_credits.cast).map(c => ({
      id: c.id,
      name: c.name,
      profile: c.profile_path,
      character: blank(c.character) ?? blank(c.roles?.[0]?.character),
    })),
    crew: (movie ? movieCrew(movie.credits.crew ?? []) : seriesCrew(series!)).map(c => ({ id: c.id, name: c.name, profile: c.profile_path, role: c.role })),
  }
}

/**
 * The titles of a request body, checked: at most [MAX_TITLES], each with a kind and a name. Null when the body is not
 * that shape; nothing in it is trusted further.
 */
export function parseTitles(body: unknown): MatchInput[] | null {
  const list = (body as { titles?: unknown } | null)?.titles
  if (!Array.isArray(list) || list.length === 0 || list.length > MAX_TITLES) return null
  const int = (v: unknown) => (typeof v === 'number' && Number.isInteger(v) && v > 0 && v < 2 ** 31 ? v : null)
  const out: MatchInput[] = []
  for (const r of list) {
    if (typeof r !== 'object' || r === null) return null
    const o = r as Record<string, unknown>
    if ((o.kind !== 'movie' && o.kind !== 'series') || typeof o.name !== 'string' || o.name.trim() === '' || o.name.length > 300) return null
    const counts: Record<number, number> = {}
    if (typeof o.episode_counts === 'object' && o.episode_counts !== null) {
      for (const [season, n] of Object.entries(o.episode_counts).slice(0, 100)) {
        if (int(Number(season)) !== null && int(n) !== null) counts[Number(season)] = n as number
      }
    }
    out.push({
      kind: o.kind,
      name: o.name.trim(),
      year: int(o.year),
      tmdbId: int(o.tmdb_id),
      castNames: typeof o.cast === 'string' ? o.cast.slice(0, 500) : null,
      durationSecs: int(o.duration_secs),
      seasonIds: Array.isArray(o.season_ids) ? o.season_ids.map(int).filter((n): n is number => n !== null).slice(0, 100) : [],
      episodeCounts: counts,
    })
  }
  return out
}
