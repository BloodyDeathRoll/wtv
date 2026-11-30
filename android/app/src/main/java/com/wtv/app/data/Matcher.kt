package com.wtv.app.data

import com.wtv.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import java.util.concurrent.atomic.AtomicInteger

/**
 * G1-5: a playlist's titles get TMDB's text, images, genres, cast and crew from the match function (G1-4), in
 * batches of [BATCH], after a refresh. Until a title's answer arrives the screens show the provider's text and images.
 *
 * The function finds a series by its seasons: a series with no episodes stored here has its seasons read from an
 * Xtream provider first (as the server's sync does). Only names, years and
 * the provider's TMDB ids are sent, never the login.
 */
class Matcher(
    private val db: LocalDb,
    http: OkHttpClient,
    private val url: String = "${BuildConfig.SUPABASE_URL}/functions/v1/match",
    private val key: String = BuildConfig.SUPABASE_KEY,
) {
    // A batch the cache does not hold searches and reads TMDB for each title: tens of seconds.
    private val http = http.newBuilder().readTimeout(CALL_TIMEOUT_SECS, TimeUnit.SECONDS).callTimeout(CALL_TIMEOUT_SECS, TimeUnit.SECONDS).build()

    /** What one run did, for the log and the measurement. */
    data class Report(val asked: Int, val matched: Int, val seriesRead: Int, val waits: Int)

    /**
     * Matches the playlist's pending titles ([LocalDb.pendingMatches]). Throws [MatchException] when the function
     * fails; the titles not answered yet stay pending for the next run.
     */
    suspend fun match(playlistId: Long, xtream: Xtream?, now: () -> Long = System::currentTimeMillis): Report {
        val pending = withContext(Dispatchers.IO) { db.pendingMatches(playlistId, now()) }
        val asked = AtomicInteger()
        val matched = AtomicInteger()
        val seriesRead = AtomicInteger()
        val waits = AtomicInteger()
        val saved = AtomicInteger()
        val providerCalls = Semaphore(PROVIDER_PARALLEL)
        // Batches overlap: one reads the provider while another waits on the function. Started in order, newest first.
        val batches = Semaphore(BATCHES_AT_ONCE)
        try {
            coroutineScope {
                pending.chunked(BATCH).forEach { batch ->
                    batches.acquire()
                    launch {
                        try {
                            val ready = batch.map { t ->
                                async {
                                    if (t.kind != Kind.Series || t.tmdbId != null || t.episodeCounts.isNotEmpty() || xtream == null) return@async t to emptyList()
                                    // A series the provider fails to read is left for the next run rather than sent without seasons.
                                    val info = try {
                                        providerCalls.withPermit { xtream.seriesInfo(t.extId) }
                                    } catch (e: XtreamException) {
                                        return@async null
                                    }
                                    seriesRead.incrementAndGet()
                                    // Only the counts: storing every series' episodes grew the file from 23 to 129 MB (measured); a
                                    // series page reads its own when it opens.
                                    t.copy(episodeCounts = info.episodes.groupingBy { it.season }.eachCount()) to info.tmdbSeasonIds.values.toList()
                                }
                            }.awaitAll().filterNotNull()
                            if (ready.isEmpty()) return@launch
                            val body = JSONObject().put("titles", JSONArray(ready.map { (t, seasons) -> input(t, seasons) })).toString()
                            var answer = post(body, ready.map { it.first.kind })
                            var waited = 0
                            while (answer == null) {
                                if (++waited > MAX_WAITS) throw MatchException("The match function kept asking to wait")
                                waits.incrementAndGet()
                                // Spread out: batches that waited together do not all ask again together.
                                delay(WAIT_MS + Random.nextLong(WAIT_MS / 4))
                                answer = post(body, ready.map { it.first.kind })
                            }
                            withContext(Dispatchers.IO) { db.saveMatches(ready.map { it.first.id }.zip(answer.results), answer.genres, now()) }
                            matched.addAndGet(answer.results.count { it != null })
                            // The cards change as copies get one TMDB id; every few batches, so Home fills in as it goes.
                            asked.addAndGet(ready.size)
                            if (saved.incrementAndGet() % REGROUP_EVERY == 0) withContext(Dispatchers.IO) { db.regroup(playlistId) }
                        } finally {
                            batches.release()
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { db.regroup(playlistId) }
        }
        return Report(asked.get(), matched.get(), seriesRead.get(), waits.get())
    }

    /** One call. Null when the function asks to wait (429): too many calls from this address this minute. */
    private suspend fun post(body: String, kinds: List<Kind>): MatchAnswer? = withContext(Dispatchers.IO) {
        // A body of known length: the function refuses one without Content-Length (413).
        val request = Request.Builder().url(url).header("apikey", key).post(body.toByteArray().toRequestBody(JSON)).build()
        val (code, text) = try {
            http.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        } catch (e: IOException) {
            throw MatchException("No connection to the match function (${e.javaClass.simpleName})")
        }
        if (code == 429) return@withContext null
        if (code !in 200..299) throw MatchException("The match function failed (HTTP $code)")
        try {
            readAnswer(JSONObject(text), kinds)
        } catch (e: JSONException) {
            throw MatchException("The match function's answer is not readable")
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val BATCH = 50
        /** The function's limit is 40 calls a minute per address: a refused call waits this long. */
        const val WAIT_MS = 20_000L
        /** Waits for one batch before the run ends; its titles stay pending for the next run. */
        const val MAX_WAITS = 10
        /** Provider calls at once: an account allows few connections, and a stream may be playing. */
        const val PROVIDER_PARALLEL = 4
        const val REGROUP_EVERY = 10
        /** Batches at once: measured, a batch of uncached series spends ~9 s on the provider and ~13 s at the function. */
        const val BATCHES_AT_ONCE = 3
        /** Edge functions stop at 150 s. */
        const val CALL_TIMEOUT_SECS = 150L
    }
}

class MatchException(message: String) : IOException(message)

/** A title as the match function takes it (`server/src/match.ts`, `parseTitles`). */
internal fun input(t: PendingMatch, seasonIds: List<Long>): JSONObject = JSONObject().apply {
    put("kind", t.kind.db)
    put("name", t.name)
    t.year?.let { put("year", it) }
    t.tmdbId?.let { put("tmdb_id", it) }
    if (t.kind == Kind.Movie) {
        t.runtimeMin?.let { put("duration_secs", it * 60) }
    } else {
        t.castNames?.let { put("cast", it) }
        if (seasonIds.isNotEmpty()) put("season_ids", JSONArray(seasonIds))
        if (t.episodeCounts.isNotEmpty()) put("episode_counts", JSONObject(t.episodeCounts.mapKeys { it.key.toString() }))
    }
}

internal class MatchAnswer(val results: List<TmdbMatch?>, val genres: List<TmdbGenre>)

/**
 * The function's answer, read: one result per title sent, in order, of the kind sent (`kinds`). A result of
 * another count than was sent is refused: it could not be put to the right titles.
 */
internal fun readAnswer(o: JSONObject, kinds: List<Kind>): MatchAnswer {
    val results = o.getJSONArray("results")
    if (results.length() != kinds.size) throw JSONException("${results.length()} results for ${kinds.size} titles")
    val genres = o.optJSONArray("genres") ?: JSONArray()
    return MatchAnswer(
        kinds.mapIndexed { i, kind -> results.optJSONObject(i)?.let { readMatch(it, kind) } },
        // A genre that cannot be read is left out; the matches stand.
        (0 until genres.length()).mapNotNull { i ->
            val g = genres.optJSONObject(i) ?: return@mapNotNull null
            val kind = Kind.entries.firstOrNull { it.db == g.optString("kind") } ?: return@mapNotNull null
            val id = g.optInt("id", -1).takeIf { it >= 0 } ?: return@mapNotNull null
            TmdbGenre(kind, id, g.str("name_en") ?: return@mapNotNull null, g.str("name_he"))
        },
    )
}

/** `server/src/match.ts`'s `TmdbData`. */
private fun readMatch(o: JSONObject, kind: Kind): TmdbMatch {
    fun people(name: String) = o.optJSONArray(name) ?: JSONArray()
    val cast = people("cast").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        .map { TmdbCredit(it.getLong("id"), it.getString("name"), it.str("profile"), "actor", it.str("character")) }
    val crew = people("crew").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        .map { TmdbCredit(it.getLong("id"), it.getString("name"), it.str("profile"), it.getString("role")) }
    return TmdbMatch(
        kind = kind,
        tmdbId = o.getLong("tmdb_id"),
        nameEn = o.str("title_en"),
        nameHe = o.str("title_he"),
        overviewEn = o.str("overview_en"),
        overviewHe = o.str("overview_he"),
        year = if (o.isNull("year")) null else o.optInt("year"),
        genreIds = o.optJSONArray("tmdb_genre_ids")?.let { a -> (0 until a.length()).map { a.getInt(it) } }.orEmpty(),
        certification = o.str("certification"),
        poster = o.str("tmdb_poster"),
        backdrop = o.str("tmdb_backdrop"),
        rating = if (o.isNull("tmdb_rating")) null else o.optDouble("tmdb_rating"),
        originalLanguage = o.str("original_language"),
        runtimeMin = if (o.isNull("tmdb_runtime_min")) null else o.optInt("tmdb_runtime_min"),
        credits = cast + crew,
    )
}

private fun JSONObject.str(name: String): String? = if (isNull(name)) null else optString(name).trim().ifEmpty { null }
