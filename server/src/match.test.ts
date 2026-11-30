import assert from 'node:assert/strict'
import { test } from 'node:test'
import { DATA_DAYS, MATCH_DAYS, matchKey, matchTitles, MAX_TITLES, NO_MATCH_DAYS, parseTitles, type Kind, type MatchStore, type TmdbData } from './match.ts'
import type { Tmdb, TmdbMovieFull, TmdbSeriesFull } from './tmdb.ts'

const DAY = 24 * 60 * 60 * 1000

const movie = (over: Partial<TmdbMovieFull> = {}): TmdbMovieFull => ({
  id: 603,
  title: 'The Matrix',
  overview: 'A hacker…',
  genres: [{ id: 28, name: 'Action' }],
  vote_average: 8.2,
  original_language: 'en',
  poster_path: '/m.jpg',
  backdrop_path: '/mb.jpg',
  runtime: 136,
  release_date: '1999-03-31',
  credits: {
    cast: [{ id: 6384, name: 'Keanu Reeves', profile_path: '/k.jpg', order: 0, character: 'Neo' }],
    crew: [{ id: 9340, name: 'Lana Wachowski', profile_path: null, job: 'Director', department: 'Directing' }],
  },
  release_dates: { results: [{ iso_3166_1: 'US', release_dates: [{ certification: 'R' }] }] },
  translations: { translations: [{ iso_639_1: 'he', data: { title: 'המטריקס', overview: 'האקר…' } }] },
  ...over,
})

const series = (over: Partial<TmdbSeriesFull> = {}): TmdbSeriesFull => ({
  id: 1396,
  name: 'Breaking Bad',
  overview: 'A teacher…',
  genres: [{ id: 18, name: 'Drama' }],
  vote_average: 8.9,
  original_language: 'en',
  poster_path: '/bb.jpg',
  backdrop_path: null,
  first_air_date: '2008-01-20',
  episode_run_time: [47],
  aggregate_credits: { cast: [], crew: [] },
  created_by: [{ id: 66633, name: 'Vince Gilligan', profile_path: null }],
  content_ratings: { results: [] },
  translations: { translations: [] },
  ...over,
})

/** A TMDB that finds The Matrix by name and Breaking Bad by its season id, and counts its calls. */
function fakeTmdb() {
  const calls: string[] = []
  const tmdb: Tmdb = {
    searchMovie: async (name, year) => (calls.push(`searchMovie ${name} ${year}`), /matrix|מטריקס/i.test(name) ? [603] : []),
    movieFull: async id => (calls.push(`movieFull ${id}`), id === 603 ? movie() : null),
    searchSeries: async name => (calls.push(`searchSeries ${name}`), /breaking|שובר/i.test(name) ? [1396] : []),
    series: async id => (calls.push(`series ${id}`), { id, name: 'Breaking Bad', original_name: 'Breaking Bad', seasons: [{ id: 3572, season_number: 1, episode_count: 7 }], first_air_date: '2008-01-20' }),
    seriesFull: async id => (calls.push(`seriesFull ${id}`), id === 1396 ? series() : null),
    searchPerson: async () => null,
    personSeries: async () => [],
    season: async () => null,
    genres: async () => [],
  }
  return { tmdb, calls }
}

function memoryStore(): MatchStore & { matchRows: Map<string, { tmdbId: number | null; at: number }>; dataRows: Map<string, { data: TmdbData | null; at: number }> } {
  const matchRows = new Map<string, { tmdbId: number | null; at: number }>()
  const dataRows = new Map<string, { data: TmdbData | null; at: number }>()
  return {
    matchRows,
    dataRows,
    matches: async (kind: Kind, keys: string[]) => new Map(keys.filter(k => matchRows.has(`${kind}:${k}`)).map(k => [k, matchRows.get(`${kind}:${k}`)!])),
    saveMatches: async rows => rows.forEach(r => matchRows.set(`${r.kind}:${r.key}`, { tmdbId: r.tmdbId, at: r.at })),
    data: async (kind: Kind, ids: number[]) => new Map(ids.filter(id => dataRows.has(`${kind}:${id}`)).map(id => [id, dataRows.get(`${kind}:${id}`)!])),
    saveData: async rows => rows.forEach(r => dataRows.set(`${r.kind}:${r.tmdbId}`, { data: r.data, at: r.at })),
  }
}

test('a match brings the TMDB text, images, genres, cast and crew, and a provider TMDB id needs no search', async () => {
  const { tmdb, calls } = fakeTmdb()
  const [matrix, bb, unknown] = await matchTitles(tmdb, memoryStore(), [
    { kind: 'movie', name: 'המטריקס (1999)', year: 1999 },
    { kind: 'series', name: 'Breaking Bad', year: 2008, tmdbId: 1396 },
    { kind: 'movie', name: 'Nothing like it', year: 2020 },
  ], 0)
  assert.equal(matrix?.tmdb_id, 603)
  assert.equal(matrix?.title_en, 'The Matrix')
  assert.equal(matrix?.title_he, 'המטריקס')
  assert.equal(matrix?.year, 1999)
  assert.deepEqual(matrix?.tmdb_genre_ids, [28])
  assert.equal(matrix?.certification, 'R')
  assert.deepEqual(matrix?.cast, [{ id: 6384, name: 'Keanu Reeves', profile: '/k.jpg', character: 'Neo' }])
  assert.deepEqual(matrix?.crew, [{ id: 9340, name: 'Lana Wachowski', profile: null, role: 'director' }])
  assert.equal(bb?.title_en, 'Breaking Bad')
  assert.deepEqual(bb?.crew.map(c => c.role), ['creator'])
  assert.equal(unknown, null)
  assert.ok(!calls.some(c => c.startsWith('searchSeries')), 'the provider id is used as it is')
})

test('the cache answers another TV: no TMDB call for a title matched before, until its data is old', async () => {
  const store = memoryStore()
  const first = fakeTmdb()
  await matchTitles(first.tmdb, store, [{ kind: 'movie', name: 'The Matrix', year: 1999 }], 0)
  const again = fakeTmdb()
  const [hit] = await matchTitles(again.tmdb, store, [{ kind: 'movie', name: 'The Matrix', year: 1999 }], DAY)
  assert.equal(hit?.tmdb_id, 603)
  assert.deepEqual(again.calls, [])
  const later = fakeTmdb()
  await matchTitles(later.tmdb, store, [{ kind: 'movie', name: 'The Matrix', year: 1999 }], DATA_DAYS * DAY + 1)
  assert.deepEqual(later.calls, ['movieFull 603'])
})

test('no match is cached too, and searched again after some days', async () => {
  const store = memoryStore()
  await matchTitles(fakeTmdb().tmdb, store, [{ kind: 'movie', name: 'Nothing like it', year: 2020 }], 0)
  const soon = fakeTmdb()
  assert.deepEqual(await matchTitles(soon.tmdb, store, [{ kind: 'movie', name: 'Nothing like it', year: 2020 }], DAY), [null])
  assert.deepEqual(soon.calls, [])
  const later = fakeTmdb()
  await matchTitles(later.tmdb, store, [{ kind: 'movie', name: 'Nothing like it', year: 2020 }], NO_MATCH_DAYS * DAY + 1)
  assert.ok(later.calls.length > 0)
})

test('the same title twice in one call is searched once', async () => {
  const { tmdb, calls } = fakeTmdb()
  const out = await matchTitles(tmdb, memoryStore(), [
    { kind: 'movie', name: 'The Matrix', year: 1999 },
    { kind: 'movie', name: 'The Matrix', year: 1999 },
  ], 0)
  assert.deepEqual(out.map(d => d?.tmdb_id), [603, 603])
  assert.equal(calls.filter(c => c.startsWith('searchMovie')).length, 1)
  // One read to check the match, one for the data: the data is read once for both titles.
  assert.equal(calls.filter(c => c === 'movieFull 603').length, 2)
})

test('the cache key holds what decides a match, so other hints cannot change another TV\'s answer', () => {
  assert.equal(matchKey({ kind: 'movie', name: 'The Matrix (1999)', year: 1999 }), matchKey({ kind: 'movie', name: 'matrix', year: 1999 }))
  assert.notEqual(matchKey({ kind: 'movie', name: 'Matrix', year: 1999 }), matchKey({ kind: 'series', name: 'Matrix', year: 1999 }))
  const bb = { kind: 'series' as const, name: 'Breaking Bad', year: 2008 }
  assert.notEqual(matchKey({ ...bb, episodeCounts: { 1: 7 } }), matchKey({ ...bb, episodeCounts: { 1: 99 } }))
  assert.equal(matchKey({ ...bb, seasonIds: [2, 1] }), matchKey({ ...bb, seasonIds: [1, 2] }))
  // The cast is searched when the names fail: a call without it cannot answer for one with it.
  assert.notEqual(matchKey({ ...bb, seasonIds: [3572] }), matchKey({ ...bb, seasonIds: [3572], castNames: 'Bryan Cranston' }))
  assert.ok(matchKey({ ...bb, name: 'x'.repeat(300), seasonIds: Array.from({ length: 100 }, (_, i) => 1000 + i) }).length < 40)
  // A movie's length counts only without a year.
  assert.equal(matchKey({ kind: 'movie', name: 'X', year: 2000, durationSecs: 60 }), matchKey({ kind: 'movie', name: 'X', year: 2000, durationSecs: 9000 }))
  assert.notEqual(matchKey({ kind: 'movie', name: 'X', year: null, durationSecs: 60 }), matchKey({ kind: 'movie', name: 'X', year: null, durationSecs: 9000 }))
})

test('a match is checked again after some weeks, so a wrong one does not last', async () => {
  const store = memoryStore()
  await matchTitles(fakeTmdb().tmdb, store, [{ kind: 'movie', name: 'The Matrix', year: 1999 }], 0)
  const later = fakeTmdb()
  await matchTitles(later.tmdb, store, [{ kind: 'movie', name: 'The Matrix', year: 1999 }], MATCH_DAYS * DAY + 1)
  assert.ok(later.calls.some(c => c.startsWith('searchMovie')))
})

test('a series sent without season ids or episode counts is not searched, and nothing is cached for it', async () => {
  const store = memoryStore()
  const { tmdb, calls } = fakeTmdb()
  assert.deepEqual(await matchTitles(tmdb, store, [{ kind: 'series', name: 'Breaking Bad', year: 2008 }], 0), [null])
  assert.deepEqual(calls, [])
  assert.equal(store.matchRows.size, 0)
})

test('a TMDB id TMDB does not know gives nothing', async () => {
  assert.deepEqual(await matchTitles(fakeTmdb().tmdb, memoryStore(), [{ kind: 'movie', name: 'X', year: 2000, tmdbId: 999 }], 0), [null])
})

test('matches found before a failure are kept for the next call', async () => {
  const store = memoryStore()
  const { tmdb } = fakeTmdb()
  const failing: typeof tmdb = { ...tmdb, searchMovie: async (name, year) => (/broken/.test(name) ? Promise.reject(new Error('TMDB down')) : tmdb.searchMovie(name, year)) }
  await assert.rejects(matchTitles(failing, store, [{ kind: 'movie', name: 'The Matrix', year: 1999 }, { kind: 'movie', name: 'broken', year: 2000 }], 0))
  assert.equal([...store.matchRows.values()].map(r => r.tmdbId).join(), '603')
})

test('a request body is checked before anything is trusted', () => {
  assert.deepEqual(parseTitles({ titles: [{ kind: 'movie', name: ' A ', year: 2001, tmdb_id: 5, duration_secs: 60 }] }), [
    { kind: 'movie', name: 'A', year: 2001, tmdbId: 5, castNames: null, durationSecs: 60, seasonIds: [], episodeCounts: {} },
  ])
  const s = parseTitles({ titles: [{ kind: 'series', name: 'B', season_ids: [3572, 'x', -1], episode_counts: { 1: 7, x: 2, 2: -1 } }] })
  assert.deepEqual(s?.[0]?.seasonIds, [3572])
  assert.deepEqual(s?.[0]?.episodeCounts, { 1: 7 })
  assert.equal(parseTitles({ titles: [{ kind: 'movie', name: 'A', year: 99999 }] })?.[0]?.year, null)
  for (const bad of [null, {}, { titles: [] }, { titles: [{ kind: 'film', name: 'x' }] }, { titles: [{ kind: 'movie', name: '' }] }, { titles: Array(MAX_TITLES + 1).fill({ kind: 'movie', name: 'x' }) }]) {
    assert.equal(parseTitles(bad), null, JSON.stringify(bad)?.slice(0, 40))
  }
})
