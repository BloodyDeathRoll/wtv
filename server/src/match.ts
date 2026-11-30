/**
 * The match function's work (WTV-public, G1-4): titles a TV sends (names, years, the provider's TMDB ids; never a
 * login) in, TMDB text, images, genres, cast and crew out. Matching is `details.ts`'s, and the fields are `enrich.ts`'s,
 * so a TV with any provider shows what today's WTV shows.
 *
 * A shared cache answers a title another TV asked for already: a match by its names and year, and TMDB's data by TMDB
 * id. Nothing per user is stored.
 */

import { blank, movieCrew, seriesCrew, tmdbFields, topCast } from './tmdb-fields.ts'
import { pool } from './pool.ts'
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
/** A match is checked again after this, so a wrong one does not last. */
export const MATCH_DAYS = 60
/** Titles matched side by side in one call. */
const PARALLEL = 5
/** TMDB data is read again after this: names, images and cast change. */
export const DATA_DAYS = 30
const DAY_MS = 24 * 60 * 60 * 1000

/**
 * What a match is cached by: everything that decides it, so a caller with other hints (or made-up ones) gets an
 * answer of its own and cannot change another TV's. The names as compared and the year; for a series its season ids,
 * episodes per season and cast (its cast search); for a movie without a year its length, to five minutes. Hashed, so
 * 50 keys fit in one lookup's address. (A movie with a year falls back to its length only when TMDB has no release
 * year: rare, and left out.)
 */
export function matchKey(t: MatchInput): string {
  const names = titleNames(t.name).map(nameKey).join('/')
  let hints = ''
  if (t.kind === 'movie') {
    if (t.year === null && t.durationSecs) hints = String(Math.round(t.durationSecs / 300))
  } else {
    const seasons = [...(t.seasonIds ?? [])].sort((a, b) => a - b).join(',')
    const counts = Object.entries(t.episodeCounts ?? {}).sort(([a], [b]) => Number(a) - Number(b)).map(([s, n]) => `${s}:${n}`).join(',')
    hints = `${seasons}|${counts}|${(t.castNames ?? '').trim().toLowerCase()}`
  }
  return `${t.kind}|${t.year ?? ''}|${hash(`${names}|${hints}`)}`
}

/** 64 bits of FNV-1a over UTF-16 units, as hex: two seeds. Enough to tell apart the titles of one kind and year. */
function hash(text: string): string {
  const one = (seed: number) => {
    let h = seed
    for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 0x01000193) >>> 0
    return h.toString(16).padStart(8, '0')
  }
  return one(0x811c9dc5) + one(0x01000193)
}

/** A series with neither season ids nor episode counts cannot be matched (`matchSeries`): nothing to cache. */
const hasHints = (t: MatchInput) => t.kind === 'movie' || (t.seasonIds ?? []).length > 0 || Object.keys(t.episodeCounts ?? {}).length > 0

/** One answer per title, in order: its TMDB data, or null when no match was found. */
export async function matchTitles(tmdb: Tmdb, store: MatchStore, titles: MatchInput[], now = Date.now()): Promise<(TmdbData | null)[]> {
  const ids: (number | null)[] = new Array(titles.length).fill(null)
  for (const kind of ['movie', 'series'] as const) {
    const asked = titles.map((t, i) => ({ t, i })).filter(x => x.t.kind === kind)
    const searched = asked.filter(x => !(x.t.tmdbId && x.t.tmdbId > 0))
    for (const x of asked) if (x.t.tmdbId && x.t.tmdbId > 0) ids[x.i] = x.t.tmdbId
    const cached = await store.matches(kind, [...new Set(searched.map(x => matchKey(x.t)))])
    const fresh = (hit: { tmdbId: number | null; at: number }) => now - hit.at < (hit.tmdbId === null ? NO_MATCH_DAYS : MATCH_DAYS) * DAY_MS
    // One search per key; a title the cache answers needs none.
    const todo = new Map<string, MatchInput>()
    for (const x of searched) {
      const key = matchKey(x.t)
      const hit = cached.get(key)
      if (hit && fresh(hit)) ids[x.i] = hit.tmdbId
      else if (hasHints(x.t)) todo.set(key, x.t)
    }
    const found = new Map<string, number | null>()
    try {
      await pool([...todo], PARALLEL, async ([key, t]) => {
        found.set(key, kind === 'movie'
          ? await matchMovie(tmdb, t, t.durationSecs ?? null)
          : await matchSeries(tmdb, { name: t.name, year: t.year, castNames: t.castNames ?? null }, t.seasonIds ?? [], t.episodeCounts ?? {}))
      })
    } finally {
      // Kept when a later search fails: the TV's next call goes on from there.
      if (found.size > 0) await store.saveMatches([...found].map(([key, tmdbId]) => ({ kind, key, tmdbId, at: now })))
    }
    for (const x of searched) {
      const key = matchKey(x.t)
      if (found.has(key)) ids[x.i] = found.get(key)!
    }
  }

  const out: (TmdbData | null)[] = new Array(titles.length).fill(null)
  for (const kind of ['movie', 'series'] as const) {
    const wanted = [...new Set(titles.flatMap((t, i) => (t.kind === kind && ids[i] !== null ? [ids[i]!] : [])))]
    if (wanted.length === 0) continue
    const cached = await store.data(kind, wanted)
    const fresh: { kind: Kind; tmdbId: number; data: TmdbData | null; at: number }[] = []
    const data = new Map<number, TmdbData | null>()
    const read = wanted.filter(id => {
      const hit = cached.get(id)
      if (hit && now - hit.at < DATA_DAYS * DAY_MS) data.set(id, hit.data)
      return !data.has(id)
    })
    try {
      await pool(read, PARALLEL, async id => {
        const full = kind === 'movie' ? await tmdb.movieFull(id) : await tmdb.seriesFull(id)
        const d = full === null ? null : tmdbData(id, kind, full)
        fresh.push({ kind, tmdbId: id, data: d, at: now })
        data.set(id, d)
      })
    } finally {
      if (fresh.length > 0) await store.saveData(fresh)
    }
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
  const year = (v: unknown) => (typeof v === 'number' && Number.isInteger(v) && v >= 1880 && v <= 2100 ? v : null)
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
      year: year(o.year),
      tmdbId: int(o.tmdb_id),
      castNames: typeof o.cast === 'string' ? o.cast.slice(0, 500) : null,
      durationSecs: int(o.duration_secs),
      seasonIds: Array.isArray(o.season_ids) ? o.season_ids.map(int).filter((n): n is number => n !== null).slice(0, 100) : [],
      episodeCounts: counts,
    })
  }
  return out
}
