package com.wtv.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wtv.app.data.Kind
import com.wtv.app.data.LocalCatalog
import com.wtv.app.data.LocalDb
import com.wtv.app.data.Matcher
import com.wtv.app.data.PlaylistKind
import com.wtv.app.data.ProviderEpisode
import com.wtv.app.data.ProviderTitle
import com.wtv.app.data.Role
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A match run (G1-5) against a fake match function: what is sent, what is stored, and what the catalog then shows. */
@RunWith(AndroidJUnit4::class)
class MatcherRunTest {
    private val local = LocalDb(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
    private val playlist = local.addPlaylist(PlaylistKind.M3u, "Home", "sealed")
    private val sent = mutableListOf<JSONObject>()

    @After fun close() = local.close()

    private val matrix = """{"tmdb_id":603,"title_en":"The Matrix","title_he":"מטריקס","tmdb_genre_ids":[28],"tmdb_poster":"/m.jpg","year":1999,
        "cast":[{"id":6384,"name":"Keanu Reeves","profile":"/k.jpg","character":"Neo"}],"crew":[{"id":9340,"name":"Lana Wachowski","profile":null,"role":"director"}]}"""
    private val breakingBad = """{"tmdb_id":1396,"title_en":"Breaking Bad","title_he":"שובר שורות","tmdb_genre_ids":[18],
        "cast":[{"id":17419,"name":"Bryan Cranston","profile":null,"character":"Walter White"}],"crew":[]}"""

    /** The fake function: The Matrix by name, a series by its episode counts; anything else has no match. */
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertTrue("a body of known length", request.body!!.contentLength() > 0)
        val titles = JSONObject(body).getJSONArray("titles")
        sent += (0 until titles.length()).map { titles.getJSONObject(it) }
        val results = JSONArray((0 until titles.length()).map { i ->
            val t = titles.getJSONObject(i)
            when {
                t.getString("name").contains("Matrix") -> JSONObject(matrix)
                t.optJSONObject("episode_counts") != null -> JSONObject(breakingBad)
                else -> JSONObject.NULL
            }
        })
        val answer = JSONObject().put("results", results)
            .put("genres", JSONArray("""[{"kind":"movie","id":28,"name_en":"Action","name_he":"אקשן"}]"""))
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(answer.toString().toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun refresh() = local.refresh(
        playlist,
        emptyList(),
        listOf(
            ProviderTitle(Kind.Movie, 1, "The Matrix", year = 1999, runtimeMin = 136, addedAt = 1_000),
            ProviderTitle(Kind.Movie, 2, "Matrix 4K", addedAt = 3_000),
            ProviderTitle(Kind.Movie, 3, "Nobody knows this", addedAt = 2_000),
            ProviderTitle(Kind.Series, 4, "שובר שורות", castNames = "Bryan Cranston", addedAt = 500),
        ),
        emptyList(),
    )

    @Test
    fun aRunStoresTheMatchesAndTheCatalogShowsThem() = runBlocking {
        refresh()
        local.replaceEpisodes(
            local.writableDatabase.rawQuery("SELECT id FROM title WHERE kind = 'series'", null).use { it.moveToFirst(); it.getLong(0) },
            listOf(ProviderEpisode(1, 1, 1), ProviderEpisode(2, 1, 2), ProviderEpisode(3, 2, 1)),
        )
        val report = Matcher(local, http, url = "https://match.test/").match(playlist, xtream = null) { 1_000_000L }
        assertEquals(Matcher.Report(asked = 4, matched = 3, seriesRead = 0, waits = 0), report)
        // Newest first; a series sends its episodes per season and its cast; no login is in what is sent.
        assertEquals(listOf("Matrix 4K", "Nobody knows this", "The Matrix", "שובר שורות"), sent.map { it.getString("name") })
        assertEquals(2, sent[3].getJSONObject("episode_counts").getInt("1"))
        assertTrue(sent.none { it.toString().contains("sealed") })

        val catalog = LocalCatalog(local, playlist) {}
        val movies = catalog.latest(Kind.Movie, null, 10, genre = false)
        // The two copies of The Matrix are one card now, under TMDB's names; the unmatched one keeps the provider's.
        assertEquals(listOf("The Matrix" to "מטריקס", "Nobody knows this" to null), movies.map { (it.nameEn ?: it.name) to it.nameHe })
        val card = movies.first()
        assertEquals(listOf("Keanu Reeves"), catalog.cast(card.id).map { it.name })
        assertEquals(mapOf((Kind.Movie to 28) to "אקשן"), catalog.genres().mapValues { it.value.nameHe })
        assertEquals(listOf(Role.Director), catalog.personTitles(9340).map { it.first })

        // Nothing is pending now; the one with no match is asked again after 14 days, the matches after 30.
        assertEquals(0, local.pendingMatches(playlist, 1_000_000L).size)
        assertEquals(listOf("Nobody knows this"), local.pendingMatches(playlist, 1_000_001L + LocalDb.UNMATCHED_AGAIN_MS).map { it.name })
        assertEquals(4, local.pendingMatches(playlist, 1_000_001L + LocalDb.MATCHED_AGAIN_MS).size)
    }

    @Test
    fun noMatchWhenAskedAgainKeepsTheMatchFoundBefore() = runBlocking {
        refresh()
        Matcher(local, http, url = "https://match.test/").match(playlist, xtream = null) { 1_000_000L }
        // 30 days on, the function finds nothing for The Matrix: its match and its card stay.
        val nothing = OkHttpClient.Builder().addInterceptor { chain ->
            val titles = JSONObject(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()).getJSONArray("titles")
            val answer = JSONObject().put("results", JSONArray(List(titles.length()) { JSONObject.NULL }))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(answer.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val later = 1_000_001L + LocalDb.MATCHED_AGAIN_MS
        Matcher(local, nothing, url = "https://match.test/").match(playlist, xtream = null) { later }
        val names = LocalCatalog(local, playlist) {}.latest(Kind.Movie, null, 10, genre = false).map { it.nameEn ?: it.name }
        assertEquals(listOf("The Matrix", "Nobody knows this"), names)
        assertEquals(0, local.pendingMatches(playlist, later).size)
    }

    @Test
    fun aRefreshKeepsTheMatchesAndASeriesWithoutSeasonsIsNotSentWithoutAProvider() = runBlocking {
        refresh()
        Matcher(local, http, url = "https://match.test/").match(playlist, xtream = null) { 1_000_000L }
        // The series had no episodes and no provider to read them from: sent bare, no match.
        assertTrue(sent.last { it.getString("kind") == "series" }.optJSONObject("episode_counts") == null)
        refresh()
        assertEquals(0, local.pendingMatches(playlist, 1_000_000L).size)
        val names = LocalCatalog(local, playlist) {}.latest(Kind.Movie, null, 10, genre = false).map { it.nameEn ?: it.name }
        assertEquals(listOf("The Matrix", "Nobody knows this"), names)
    }
}
