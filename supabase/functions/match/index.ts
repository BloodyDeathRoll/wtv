/**
 * The match function (WTV-public, G1-4): a TV with any provider sends its titles' names and years, never a login,
 * and gets TMDB's text, images, genres, cast and crew back. No sign-in: the app's public key only. A limit per
 * address and the shared cache bound what it costs; nothing per user is stored. The work is `server/src/match.ts`.
 *
 * POST { titles: [{ kind, name, year?, tmdb_id?, cast?, duration_secs?, season_ids?, episode_counts? }] } (at most 50)
 *   → { results: [data | null] }, one per title in order.
 *
 * Deployed with `--no-verify-jwt`: a TV without sign-in has no session to verify.
 */

import { createDb, type Row } from '../../../server/src/db.ts'
import { matchTitles, parseTitles, type Kind, type MatchStore, type TmdbData } from '../../../server/src/match.ts'
import { createTmdb } from '../../../server/src/tmdb.ts'

/** Calls per address and minute. A first run of 23,000 titles is ~460 calls: about a quarter of an hour. */
const CALLS_PER_MINUTE = 40

const env = (name: string) => {
  const v = Deno.env.get(name)
  if (!v) throw new Error(`${name} is not set`)
  return v
}

const db = createDb({ url: env('SUPABASE_URL'), key: env('SUPABASE_SERVICE_ROLE_KEY') })
const tmdb = createTmdb(env('TMDB_API_KEY'))
const salt = env('MATCH_SALT')

const list = (values: (string | number)[]) => `(${values.map(v => (typeof v === 'number' ? v : `"${v.replace(/["\\]/g, m => `\\${m}`)}"`)).join(',')})`

const store: MatchStore = {
  async matches(kind: Kind, keys: string[]) {
    if (keys.length === 0) return new Map()
    const rows = await db.select<{ key: string; tmdb_id: number | null; matched_at: string }>(
      'match_cache',
      `select=key,tmdb_id,matched_at&kind=eq.${kind}&key=in.${encodeURIComponent(list(keys))}`,
    )
    return new Map(rows.map(r => [r.key, { tmdbId: r.tmdb_id, at: Date.parse(r.matched_at) }]))
  },
  async saveMatches(rows) {
    await db.upsert('match_cache', 'kind,key', rows.map(r => ({ kind: r.kind, key: r.key, tmdb_id: r.tmdbId, matched_at: new Date(r.at).toISOString() })))
  },
  async data(kind: Kind, ids: number[]) {
    const rows = await db.select<{ tmdb_id: number; data: TmdbData | null; fetched_at: string }>(
      'tmdb_cache',
      `select=tmdb_id,data,fetched_at&kind=eq.${kind}&tmdb_id=in.${list(ids)}`,
    )
    return new Map(rows.map(r => [r.tmdb_id, { data: r.data, at: Date.parse(r.fetched_at) }]))
  },
  async saveData(rows) {
    await db.upsert('tmdb_cache', 'kind,tmdb_id', rows.map(r => ({ kind: r.kind, tmdb_id: r.tmdbId, data: r.data, fetched_at: new Date(r.at).toISOString() }) as Row))
  },
}

async function addressHash(req: Request): Promise<string> {
  const address = (req.headers.get('x-forwarded-for') ?? '').split(',')[0].trim() || 'unknown'
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(`${salt}:${address}`))
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('')
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

Deno.serve(async req => {
  if (req.method !== 'POST') return json({ error: 'POST only' }, 405)
  const titles = parseTitles(await req.json().catch(() => null))
  if (titles === null) return json({ error: 'expected { titles: [...] }, at most 50' }, 400)
  const [allowed] = await db.rpc<boolean>('match_call', { p_address: await addressHash(req), p_limit: CALLS_PER_MINUTE })
  if (!allowed) return json({ error: 'too many calls; wait a minute' }, 429)
  try {
    return json({ results: await matchTitles(tmdb, store, titles) })
  } catch (err) {
    // TMDB or the database failed: the TV asks again later. The titles are not logged.
    console.error(`match failed: ${err instanceof Error ? err.message : String(err)}`)
    return json({ error: 'try again later' }, 503)
  }
})
