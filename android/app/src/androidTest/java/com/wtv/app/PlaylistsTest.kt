package com.wtv.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wtv.app.data.CategoryKind
import com.wtv.app.data.Kind
import com.wtv.app.data.LocalCatalog
import com.wtv.app.data.LocalDb
import com.wtv.app.data.PlaylistException
import com.wtv.app.data.PlaylistKind
import com.wtv.app.data.Playlists
import com.wtv.app.data.ProviderCategory
import com.wtv.app.data.ProviderTitle
import com.wtv.app.data.Source
import com.wtv.app.player.ProviderLogin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** The playlists on the device (G1-8): which source is active, adding an M3U link, and hiding a category. */
@RunWith(AndroidJUnit4::class)
class PlaylistsTest {
    private val local = LocalDb(InstrumentationRegistry.getInstrumentation().targetContext, name = null)

    @After fun close() = local.close()

    private val m3u = """
        #EXTM3U
        #EXTINF:-1 group-title="News",Kan 11
        http://tv.example/live/u/p/100.ts
        #EXTINF:-1 group-title="Movies",The Matrix (1999)
        http://tv.example/movie/u/p/200.mkv
    """.trimIndent()

    /** Answers every request with `body` and `code`; `asked` holds the addresses asked for. */
    private fun http(body: String, code: Int = 200, asked: MutableList<String> = mutableListOf()) = OkHttpClient.Builder().addInterceptor { chain ->
        asked += chain.request().url.toString()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("text/plain".toMediaType())).build()
    }.build()

    @Test
    fun theSourceIsTheChoiceElseAPlaylistElseTodaysModeWithALoginElseTheFirstRun() = runBlocking {
        var legacy: ProviderLogin? = null
        val asked = mutableListOf<String>()
        val playlists = Playlists(local, http(m3u, asked = asked)) { legacy }
        assertEquals(Source.None, playlists.source())
        legacy = ProviderLogin("tv.example", "u", "p")
        assertEquals(Source.Server, playlists.source())

        val id = playlists.add("", login = null, link = "http://lists.example/my.m3u|User-Agent=VLC")
        assertEquals(listOf("http://lists.example/my.m3u"), asked)
        val active = playlists.source() as Source.Local
        assertEquals(id, active.id)
        assertEquals("http://lists.example/my.m3u", active.link)
        // No name typed: the host. The link is stored sealed, never in clear.
        assertEquals(listOf("lists.example"), playlists.list().map { it.name })
        assertFalse(local.sealedLogin(id)!!.contains("lists.example"))

        playlists.activate(null)
        assertEquals(Source.Server, playlists.source())
        playlists.activate(id)
        playlists.delete(id)
        assertEquals(Source.Server, playlists.source())
        legacy = null
        assertEquals(Source.None, playlists.source())
    }

    @Test
    fun aLinkThatFailsOrListsNothingAddsNothing() = runBlocking {
        for (playlists in listOf(Playlists(local, http("nope", code = 404)) { null }, Playlists(local, http("#EXTM3U\n")) { null })) {
            try {
                playlists.add("x", login = null, link = "http://lists.example/my.m3u")
                fail("added")
            } catch (e: PlaylistException) {
                // The message never holds the link: it may carry a login.
                assertFalse(e.message.orEmpty().contains("lists.example"))
            }
            assertTrue(playlists.list().isEmpty())
            assertEquals(Source.None, playlists.source())
        }
    }

    @Test
    fun anAddCancelledWhileItReadsLeavesNoPlaylist() = runBlocking {
        // Sign-in answers at once; the lists take long, and the add is cancelled meanwhile.
        val slow = OkHttpClient.Builder().addInterceptor { chain ->
            val signIn = chain.request().url.queryParameter("action") == null
            if (!signIn) Thread.sleep(3_000)
            val body = if (signIn) """{"user_info":{"status":"Active","allowed_output_formats":["ts"]}}""" else "[]"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val playlists = Playlists(local, slow) { null }
        val job = launch(Dispatchers.IO) { playlists.add("x", ProviderLogin("tv.example", "u", "p"), link = null) }
        delay(1_000)
        job.cancelAndJoin()
        assertTrue(playlists.list().isEmpty())
        assertEquals(Source.None, playlists.source())
    }

    @Test
    fun aHiddenCategoryLeavesTheRowsAndStaysHiddenAfterARefresh() = runBlocking {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        fun refresh() = local.refresh(
            p,
            listOf(ProviderCategory(CategoryKind.Movie, 10, "Drama", 0), ProviderCategory(CategoryKind.Movie, 11, "Kids", 1)),
            listOf(ProviderTitle(Kind.Movie, 1, "One", categoryIds = listOf(10)), ProviderTitle(Kind.Movie, 2, "Two", categoryIds = listOf(11))),
            emptyList(),
        )
        refresh()
        val catalog = LocalCatalog(local, p) {}
        val kids = catalog.categories(Kind.Movie).single { it.name == "Kids" }
        catalog.setCategoryHidden(kids.id, true)
        assertEquals(listOf("Drama"), catalog.categories(Kind.Movie).map { it.name })
        assertEquals(listOf("Drama" to false, "Kids" to true), catalog.categoryChoices(Kind.Movie).map { it.first.name to it.second })
        assertEquals(listOf("Drama"), catalog.rows(Kind.Movie, 10, emptyList()).map { it.first.name })
        // A live group's call cannot hide a movie category, and the other way round.
        catalog.setGroupHidden(catalog.categories(Kind.Movie).single().id, true)
        assertEquals(listOf("Drama"), catalog.categories(Kind.Movie).map { it.name })
        refresh()
        assertEquals(listOf("Drama"), catalog.categories(Kind.Movie).map { it.name })
        catalog.setCategoryHidden(kids.id, false)
        assertEquals(listOf("Drama", "Kids"), catalog.categories(Kind.Movie).map { it.name })
    }
}
