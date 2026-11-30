/**
 * Matching a provider title to TMDB by its names and year, and the name rules it compares with (`details.ts` uses it
 * for the sync, `match.ts` for the match function). Fetch only, no Node: the edge function runs on Deno.
 */

import type { Tmdb, TmdbSeries } from './tmdb.ts'

/** Search hits checked per query; cast members tried; shows checked per cast member. */
const TITLE_HITS = 5
/** Minutes a movie's running time may differ from TMDB's (cuts, credits). */
const RUNTIME_SLACK_MIN = 5
const CAST_TRIED = 2
const CAST_SHOWS = 6
/** Other Hebrew spellings searched per series, at most: each is one more search. */
const MAX_SPELLINGS = 4

/**
 * Provider season ids below this are dummies (seen: 1, 2). Real TMDB season
 * ids are in the tens of thousands and up.
 */
const MIN_SEASON_ID = 1000

/**
 * The TMDB id of a series, or null. Searches each name the provider gives
 * ("המשרד ארה"ב - The Office US" is two), for the year, then for any year.
 *
 * With real provider season ids, a hit counts when one of its seasons has one,
 * and the TV credits of the first cast members are searched too (nearest year
 * first). Without them (most series), a hit counts only when its name,
 * original name or Hebrew name is one of the provider's names, its air years cover the
 * provider's year, and every provider season exists with at least as many
 * episodes (one fewer allowed).
 */
export async function matchSeries(
  tmdb: Tmdb,
  title: { name: string; year: number | null; castNames: string | null },
  seasonIds: number[],
  episodeCounts: Record<number, number> = {},
): Promise<number | null> {
  // Any one real season id is enough: the provider may list seasons TMDB lacks (and back).
  const want = new Set(seasonIds.filter(id => id >= MIN_SEASON_ID))
  const counts = Object.entries(episodeCounts).map(([season, n]) => [Number(season), n] as const).filter(([season]) => season > 0)
  if (want.size === 0 && counts.length === 0) return null
  const names = titleNames(title.name)
  // An empty key (a name of punctuation only) must not match anything.
  const keys = new Set(names.map(nameKey).filter(Boolean))
  const tried = new Set<number>()

  function agrees(s: TmdbSeries): boolean {
    // Provider names are often only Hebrew, and TMDB's name is English: its Hebrew translation counts too.
    const hebrew = s.translations?.translations.find(x => x.iso_639_1 === 'he')?.data.name
    if (![s.name, s.original_name, hebrew].some(n => n && keys.has(nameKey(n)))) return false
    const first = Number(s.first_air_date?.slice(0, 4)) || null
    const last = Number(s.last_air_date?.slice(0, 4)) || first
    if (title.year !== null && first !== null && (title.year < first - 1 || title.year > (last ?? first) + 1)) return false
    const episodes = new Map(s.seasons.map(x => [x.season_number, x.episode_count ?? 0]))
    return counts.every(([season, n]) => (episodes.get(season) ?? -1) >= n - 1)
  }

  async function confirm(candidates: number[]): Promise<number | null> {
    for (const id of candidates) {
      if (tried.has(id)) continue
      tried.add(id)
      const s = await tmdb.series(id)
      if (want.size > 0 ? s.seasons.some(x => want.has(x.id)) : agrees(s)) return id
    }
    return null
  }

  for (const name of names) {
    const found =
      (title.year !== null ? await confirm(await tmdb.searchSeries(name, title.year, TITLE_HITS)) : null) ??
      (await confirm(await tmdb.searchSeries(name, null, TITLE_HITS)))
    if (found !== null) return found
  }
  // TMDB search does not match across Hebrew spellings ("ויניל" finds nothing, "וייניל" finds Vinyl).
  for (const name of names.flatMap(hebrewSpellings).slice(0, MAX_SPELLINGS)) {
    const found = await confirm(await tmdb.searchSeries(name, null, TITLE_HITS))
    if (found !== null) return found
  }
  if (want.size === 0) return null

  const cast = (title.castNames ?? '').split(/,|\s{2,}/).map(n => n.trim()).filter(Boolean).slice(0, CAST_TRIED)
  for (const name of cast) {
    const personId = await tmdb.searchPerson(name)
    if (personId === null) continue
    const distance = (date?: string) => (title.year === null || !date ? 9999 : Math.abs(Number(date.slice(0, 4)) - title.year))
    const shows = (await tmdb.personSeries(personId)).sort((a, b) => distance(a.first_air_date) - distance(b.first_air_date))
    const match = await confirm([...new Set(shows.map(s => s.id))].slice(0, CAST_SHOWS))
    if (match !== null) return match
  }
  return null
}

/**
 * The TMDB id of a movie the provider gives none for, or null. Searches each
 * name (for the year, then any year); a hit counts only when its title,
 * original title or Hebrew title is one of the provider's names and its
 * release year is within a year of the provider's, or, when either year is
 * unknown, its running time is within a few minutes of the provider's. A name
 * alone is not enough: remakes share names.
 */
export async function matchMovie(
  tmdb: Tmdb,
  title: { name: string; year: number | null },
  durationSecs: number | null,
): Promise<number | null> {
  const names = titleNames(title.name)
  const keys = new Set(names.map(nameKey).filter(Boolean))
  if (keys.size === 0) return null
  const minutes = durationSecs ? durationSecs / 60 : null
  const tried = new Set<number>()
  for (const name of names) {
    for (const year of title.year !== null ? [title.year, null] : [null]) {
      for (const id of await tmdb.searchMovie(name, year, TITLE_HITS)) {
        if (tried.has(id)) continue
        tried.add(id)
        const m = await tmdb.movieFull(id)
        if (m === null) continue
        const hebrew = m.translations.translations.find(x => x.iso_639_1 === 'he')?.data.title
        if (![m.title, m.original_title, hebrew].some(n => n && keys.has(nameKey(n)))) continue
        const released = Number(m.release_date?.slice(0, 4)) || null
        if (title.year !== null && released !== null) {
          if (Math.abs(title.year - released) <= 1) return id
        } else if (minutes !== null && m.runtime && Math.abs(minutes - m.runtime) <= RUNTIME_SLACK_MIN) {
          return id
        }
      }
    }
  }
  return null
}

/**
 * The names in a provider title: the whole, then each side of " - " ("Shtisel - שטיסל"; – — | too).
 * A trailing year ("עיר של מרגלים (2020)") is dropped: TMDB finds no title with it.
 */
export function titleNames(name: string): string[] {
  const bare = name.replace(/\s*\(\d{4}\)\s*$/, '')
  return [...new Set([bare, ...bare.split(/\s+[-–—|]\s+/)].map(n => n.trim()).filter(Boolean))]
}

/**
 * Other Hebrew spellings of a name, one letter changed in each: a ו or י inside
 * a word doubled ("ויניל" to "וייניל"), or a doubled one made single.
 */
export function hebrewSpellings(name: string): string[] {
  const out = new Set<string>()
  // A run of the same letter is changed as a whole, and only when it is one or two long.
  for (const m of name.matchAll(/(?<=\p{L})(?:(?<!ו)ו{1,2}(?!ו)|(?<!י)י{1,2}(?!י))(?=\p{L})/gu)) {
    const run = m[0]
    out.add(name.slice(0, m.index) + (run.length === 1 ? run + run : run[0]) + name.slice(m.index + run.length))
  }
  return [...out]
}

/**
 * A name for comparing: lower case, letters and digits only, no "the", no country tag ("US", "ארה"ב"),
 * and a doubled ו or י made single (Hebrew spells them either way).
 */
export function nameKey(name: string): string {
  return name
    .toLowerCase()
    .replace(/\((?:us|uk|il)\)|\b(?:us|uk)\b|ארה"ב/g, ' ')
    .replace(/^\s*the\b/, '')
    .replace(/[^\p{L}\p{N}]+/gu, '')
    .replace(/([וי])\1/g, '$1')
}
