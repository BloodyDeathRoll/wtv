package com.wtv.app.data

import android.util.JsonReader
import android.util.JsonToken
import com.wtv.app.player.ProviderLogin
import com.wtv.app.player.serverBase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Reader
import java.util.concurrent.TimeUnit

/**
 * The TV's client for an Xtream provider's `player_api.php` (G1-2), a port of `server/src/xtream.ts`. The provider's
 * JSON is loose: the same field is a string in one row, a number in the next, and null or "" when unknown. Everything
 * returned here is cleaned and typed, in the shape [LocalDb] stores. The guide calls are in `player/Epg.kt`.
 *
 * The URL carries the login: it never goes into an error, and a redirect is refused rather than followed.
 */
class Xtream(http: OkHttpClient, private val login: ProviderLogin) {
    // OkHttp's own user agent is the player one providers ask for ("okhttp/4.12.0"); the full lists are tens of MB.
    private val http = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(LIST_TIMEOUT_SECS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECS, TimeUnit.SECONDS)
        .build()

    /** Throws unless the account is active. */
    suspend fun signIn(): Account = call(null) { r ->
        val user = readValue(r).let { it as? JSONObject }?.optJSONObject("user_info") ?: JSONObject()
        if (user.opt("status") != "Active") throw XtreamException("sign-in: the account is not active")
        val formats = (user.opt("allowed_output_formats") as? JSONArray)?.let { a -> (0 until a.length()).mapNotNull { text(a.opt(it)) } }.orEmpty()
        Account(int(user.opt("max_connections")), positive(user.opt("exp_date"))?.times(1000), liveExt(formats))
    }

    // Some panels answer an empty category or channel list with `{}`, `null` or `false`: read as empty. The title lists
    // stay strict, so a refused login never reads as an empty catalog (a refresh would drop every title).
    suspend fun categories(kind: CategoryKind): List<ProviderCategory> = call("get_${listAction(kind)}_categories") { r ->
        var position = 0
        readRows(r, "categories", emptyIfNotAList = true) { o -> toCategory(kind, o, position++) }
    }

    suspend fun movies(): List<ProviderTitle> = call("get_vod_streams") { readRows(it, "movies", map = ::toMovie) }

    suspend fun series(): List<ProviderTitle> = call("get_series") { readRows(it, "series", map = ::toSeries) }

    suspend fun channels(): List<ProviderChannel> = call("get_live_streams") { readRows(it, "channels", emptyIfNotAList = true, map = ::toChannel) }

    suspend fun movieInfo(extId: Long): MovieInfo = call("get_vod_info", "vod_id" to extId.toString()) { toMovieInfo(readValue(it)) }

    suspend fun seriesInfo(extId: Long): SeriesInfo = call("get_series_info", "series_id" to extId.toString()) { toSeriesInfo(readValue(it)) }

    private suspend fun <T> call(action: String?, vararg params: Pair<String, String>, read: (Reader) -> T): T = withContext(Dispatchers.IO) {
        val what = action ?: "sign-in"
        val url = apiUrl(login, action, *params)
        val call = http.newCall(Request.Builder().url(url).build())
        // A cancelled refresh frees its connection now, not at the timeout: an account has few (3 here).
        val cancel = coroutineContext.job.invokeOnCompletion { if (it != null) call.cancel() }
        val response = try {
            call.execute()
        } catch (e: IOException) {
            cancel.dispose()
            ensureActive()
            // OkHttp's message can hold the URL: only the kind of failure is kept.
            throw XtreamException("$what: request failed (${e.javaClass.simpleName})")
        }
        try { response.use {
            if (!it.isSuccessful) throw XtreamException("$what: HTTP ${it.code}")
            try {
                read(it.body!!.charStream())
            } catch (e: XtreamException) {
                throw e
            } catch (e: android.util.MalformedJsonException) {
                throw XtreamException("$what: the answer is not JSON")
            } catch (e: java.io.EOFException) {
                throw XtreamException("$what: the answer is not JSON")
            } catch (e: IOException) {
                ensureActive()
                throw XtreamException("$what: request failed (${e.javaClass.simpleName})")
            } catch (e: IllegalStateException) {
                throw XtreamException("$what: the answer is not JSON")
            } catch (e: org.json.JSONException) {
                throw XtreamException("$what: the answer is not JSON")
            }
        } } finally {
            cancel.dispose()
        }
    }

    /** `liveExt`: the live stream format to ask for, of those the account allows ([liveExt]). */
    data class Account(val maxConnections: Int?, val expiresAt: Long?, val liveExt: String = "ts")

    companion object {
        const val LIST_TIMEOUT_SECS = 180L
        const val READ_TIMEOUT_SECS = 30L
    }
}

class XtreamException(message: String) : IOException(message)

/** What a movie's details add: the provider's TMDB id, the length, a backdrop. */
data class MovieInfo(val tmdbId: Long?, val durationSecs: Int?, val backdropUrl: String?)

/**
 * A series' details: TMDB ids of its seasons, by season number (the provider gives none for the series itself; a
 * season id confirms a match found by name), and its episodes.
 */
data class SeriesInfo(val tmdbSeasonIds: Map<Int, Long>, val episodes: List<ProviderEpisode>)

private fun listAction(kind: CategoryKind) = when (kind) {
    CategoryKind.Movie -> "vod"
    CategoryKind.Series -> "series"
    CategoryKind.Live -> "live"
}

/** `player_api.php` on the login's server: a path in the server is kept; a query, fragment or user:password is dropped. */
internal fun apiUrl(login: ProviderLogin, action: String?, vararg params: Pair<String, String>): HttpUrl {
    // OkHttp's own error would quote the address, which can hold user:password.
    val base = serverBase(login).toHttpUrlOrNull() ?: throw XtreamException("the server address is not a valid URL")
    return base.newBuilder()
        .encodedPath(base.encodedPath.trimEnd('/') + "/player_api.php")
        .query(null)
        .fragment(null)
        .username("")
        .password("")
        .addQueryParameter("username", login.user.trim())
        .addQueryParameter("password", login.password)
        .apply {
            if (action != null) addQueryParameter("action", action)
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }
        .build()
}

/**
 * The rows of a list answer, read one at a time (a movie list is ~16,000 rows) and mapped; rows `map` rejects are
 * dropped. A title in two categories is listed twice: [LocalDb.refresh] keeps one row with both.
 */
internal fun <T> readRows(reader: Reader, what: String, emptyIfNotAList: Boolean = false, map: (JSONObject) -> T?): List<T> {
    val json = JsonReader(reader).apply { isLenient = true }
    if (json.peek() != JsonToken.BEGIN_ARRAY) {
        // `{}`, `null` or `false` only; anything else (an error object, an HTML page) is an error, so it cannot empty the list.
        if (emptyIfNotAList && emptyAnswer(json)) return emptyList()
        throw XtreamException("$what: expected a list")
    }
    json.beginArray()
    val out = ArrayList<T>()
    while (json.hasNext()) {
        val row = readValue(json)
        if (row is JSONObject) map(row)?.let(out::add)
    }
    json.endArray()
    return out
}

private fun emptyAnswer(json: JsonReader): Boolean = when (json.peek()) {
    JsonToken.NULL -> true
    JsonToken.BOOLEAN -> !json.nextBoolean()
    JsonToken.BEGIN_OBJECT -> json.run { beginObject(); !hasNext() }
    else -> false
}

internal fun readValue(reader: Reader): Any? = readValue(JsonReader(reader).apply { isLenient = true })

private fun readValue(json: JsonReader): Any? = when (json.peek()) {
    JsonToken.BEGIN_OBJECT -> JSONObject().also { o ->
        json.beginObject()
        while (json.hasNext()) o.put(json.nextName(), readValue(json) ?: JSONObject.NULL)
        json.endObject()
    }
    JsonToken.BEGIN_ARRAY -> JSONArray().also { a ->
        json.beginArray()
        while (json.hasNext()) a.put(readValue(json) ?: JSONObject.NULL)
        json.endArray()
    }
    // Kept as text: "0x10" or "1e3" must not pass as ids, as in xtream.ts.
    JsonToken.STRING, JsonToken.NUMBER -> json.nextString()
    JsonToken.BOOLEAN -> json.nextBoolean()
    else -> null.also { json.skipValue() }
}

// ── Row mappers (internal for tests) ─────────────────────────────────

private fun text(v: Any?): String? = (v as? String)?.trim()?.takeIf { it.isNotEmpty() }

/** A finite number from a number or a plain decimal string ("12", "5.3"), else null. */
internal fun num(v: Any?): Double? = when (v) {
    is Number -> v.toDouble().takeIf { it.isFinite() }
    is String -> v.trim().takeIf { DECIMAL.matches(it) }?.toDouble()
    else -> null
}

private val DECIMAL = Regex("""^-?\d+(\.\d+)?$""")

private fun int(v: Any?): Int? = num(v)?.takeIf { it >= Int.MIN_VALUE && it <= Int.MAX_VALUE }?.toInt()

/** Ids: whole numbers only, read exactly (a Double would round ids above 2^53). */
private fun long(v: Any?): Long? = when (v) {
    is Int, is Long -> (v as Number).toLong()
    is String -> v.trim().takeIf { INTEGER.matches(it) }?.toLongOrNull() ?: num(v)?.takeIf { it == Math.floor(it) && kotlin.math.abs(it) < 9.0E15 }?.toLong()
    is Number -> v.toDouble().takeIf { it == Math.floor(it) && kotlin.math.abs(it) < 9.0E15 }?.toLong()
    else -> null
}

private val INTEGER = Regex("""^-?\d+$""")

/** A whole number above zero, else null. The provider writes "unknown" as 0. */
private fun positive(v: Any?): Long? = long(v)?.takeIf { it > 0 }

/** A number above zero, else null. */
private fun aboveZero(v: Any?): Double? = num(v)?.takeIf { it > 0 }

/** Unix seconds (number or string) to milliseconds. */
private fun unixMillis(v: Any?): Long? = positive(v)?.times(1000)

private fun JSONObject.value(key: String): Any? = opt(key).takeIf { it != JSONObject.NULL }

private fun ids(v: Any?): List<Long> = (v as? JSONArray)?.let { a -> (0 until a.length()).mapNotNull { long(a.opt(it)) } }.orEmpty()

/** `backdrop_path` is a list in the lists and sometimes a bare string. */
private fun firstUrl(v: Any?): String? = text(if (v is JSONArray) v.opt(0) else v)

private fun year(v: Any?): Int? = int(v)?.takeIf { it in 1880..2100 }

private fun categoryIds(o: JSONObject): List<Long> = ids(o.value("category_ids")).ifEmpty { listOfNotNull(long(o.value("category_id"))) }

/** Some providers list the TMDB id with each title (`tmdb` or `tmdb_id`). */
private fun tmdbId(o: JSONObject): Long? = positive(o.value("tmdb")) ?: positive(o.value("tmdb_id"))

internal fun toCategory(kind: CategoryKind, o: JSONObject, position: Int): ProviderCategory? {
    val extId = long(o.value("category_id")) ?: return null
    val name = text(o.value("category_name")) ?: return null
    return ProviderCategory(kind, extId, name, position)
}

internal fun toMovie(o: JSONObject): ProviderTitle? {
    val extId = long(o.value("stream_id")) ?: return null
    // `name` is "Title (Year)"; `title` is the bare title.
    val name = text(o.value("title")) ?: text(o.value("name")) ?: return null
    return ProviderTitle(
        kind = Kind.Movie,
        extId = extId,
        name = name,
        year = year(o.value("year")),
        plot = text(o.value("plot")),
        genres = text(o.value("genre")),
        castNames = text(o.value("cast")),
        director = text(o.value("director")),
        rating = aboveZero(o.value("rating")),
        posterUrl = text(o.value("stream_icon")),
        trailer = text(o.value("youtube_trailer")),
        runtimeMin = positive(o.value("episode_run_time"))?.toInt(),
        containerExt = text(o.value("container_extension"))?.lowercase(),
        tmdbId = tmdbId(o),
        categoryIds = categoryIds(o),
        addedAt = unixMillis(o.value("added")),
    )
}

internal fun toSeries(o: JSONObject): ProviderTitle? {
    val extId = long(o.value("series_id")) ?: return null
    val name = text(o.value("title")) ?: text(o.value("name")) ?: return null
    return ProviderTitle(
        kind = Kind.Series,
        extId = extId,
        name = name,
        year = year(o.value("year")),
        plot = text(o.value("plot")),
        genres = text(o.value("genre")),
        castNames = text(o.value("cast")),
        director = text(o.value("director")),
        rating = aboveZero(o.value("rating")),
        posterUrl = text(o.value("cover")),
        backdropUrl = firstUrl(o.value("backdrop_path")),
        trailer = text(o.value("youtube_trailer")),
        runtimeMin = positive(o.value("episode_run_time"))?.toInt(),
        tmdbId = tmdbId(o),
        categoryIds = categoryIds(o),
        // When it last changed, which also moves when an episode is added.
        addedAt = unixMillis(o.value("last_modified")),
    )
}

internal fun toChannel(o: JSONObject): ProviderChannel? {
    val extId = long(o.value("stream_id")) ?: return null
    val name = text(o.value("name")) ?: return null
    return ProviderChannel(
        extId = extId,
        name = name,
        num = int(o.value("num")),
        logoUrl = text(o.value("stream_icon")),
        epgChannelId = text(o.value("epg_channel_id")),
        archiveDays = if (int(o.value("tv_archive")) == 1) positive(o.value("tv_archive_duration"))?.toInt() ?: 0 else 0,
        isRadio = o.value("stream_type") == "radio_streams",
        categoryIds = categoryIds(o),
    )
}

internal fun toMovieInfo(body: Any?): MovieInfo {
    // The provider answers `{"info": []}` for an unknown id.
    val info = (body as? JSONObject)?.value("info") as? JSONObject ?: JSONObject()
    return MovieInfo(positive(info.value("tmdb_id")), positive(info.value("duration_secs"))?.toInt(), firstUrl(info.value("backdrop_path")))
}

internal fun toSeriesInfo(body: Any?): SeriesInfo {
    val o = body as? JSONObject ?: return SeriesInfo(emptyMap(), emptyList())
    val seasons = buildMap {
        val list = o.value("seasons") as? JSONArray
        for (i in 0 until (list?.length() ?: 0)) {
            val s = list!!.opt(i) as? JSONObject ?: continue
            val number = int(s.value("season_number")) ?: continue
            positive(s.value("id"))?.let { put(number, it) }
        }
    }
    // `episodes` is an object keyed by season number, or a list of lists.
    val groups: List<Any?> = when (val e = o.value("episodes")) {
        is JSONObject -> e.keys().asSequence().map { e.opt(it) }.toList()
        is JSONArray -> (0 until e.length()).map { e.opt(it) }
        else -> emptyList()
    }
    val seen = HashSet<Long>()
    val episodes = groups.filterIsInstance<JSONArray>().flatMap { g -> (0 until g.length()).mapNotNull { g.opt(it) as? JSONObject } }
        .mapNotNull { e ->
            val info = e.value("info") as? JSONObject ?: JSONObject()
            val extId = long(e.value("id")) ?: return@mapNotNull null
            val season = int(e.value("season")) ?: int(info.value("season")) ?: return@mapNotNull null
            val number = int(e.value("episode_num")) ?: return@mapNotNull null
            if (!seen.add(extId)) return@mapNotNull null
            ProviderEpisode(
                extId = extId,
                season = season,
                number = number,
                name = text(e.value("title")),
                plot = text(info.value("plot")),
                durationSecs = positive(info.value("duration_secs"))?.toInt(),
                imageUrl = text(info.value("movie_image")),
                containerExt = text(e.value("container_extension"))?.lowercase(),
                addedAt = unixMillis(e.value("added")),
            )
        }
    return SeriesInfo(seasons, episodes)
}

// ── Refresh ───────────────────────────────────────────────────────

/** How often the lists are read again while the app runs (plan: "every few hours"). */
const val REFRESH_EVERY_MS = 4 * 60 * 60 * 1000L

/**
 * The live format to ask for (G1-9): `ts` when the account allows it (or says nothing), else `m3u8`, else the first it
 * names. Some accounts allow only HLS.
 */
internal fun liveExt(allowed: List<String>): String = when {
    allowed.isEmpty() || "ts" in allowed -> "ts"
    "m3u8" in allowed -> "m3u8"
    else -> allowed.first()
}

/** A playlist never read, or read [REFRESH_EVERY_MS] ago or more, is read again. */
fun refreshDue(refreshedAt: Long?, now: Long): Boolean = refreshedAt == null || now - refreshedAt >= REFRESH_EVERY_MS

/** Reads all of an Xtream playlist's lists and writes them to [db] in one transaction. A failed read writes nothing. */
suspend fun refreshPlaylist(db: LocalDb, playlistId: Long, xtream: Xtream) {
    val categories = CategoryKind.entries.flatMap { xtream.categories(it) }
    val titles = xtream.movies() + xtream.series()
    val channels = xtream.channels()
    withContext(Dispatchers.IO) { db.refresh(playlistId, categories, titles, channels) }
}

/** On a title's page: a movie's details, or a series' episodes, as the provider has them now. */
suspend fun loadDetails(db: LocalDb, titleId: Long, kind: Kind, extId: Long, xtream: Xtream) {
    when (kind) {
        Kind.Movie -> xtream.movieInfo(extId).let { withContext(Dispatchers.IO) { db.setMovieInfo(titleId, it) } }
        Kind.Series -> xtream.seriesInfo(extId).let { withContext(Dispatchers.IO) { db.replaceEpisodes(titleId, it.episodes) } }
    }
}
