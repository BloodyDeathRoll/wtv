package com.wtv.app

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wtv.app.data.CategoryKind
import com.wtv.app.data.Kind
import com.wtv.app.data.LocalDb
import com.wtv.app.data.MovieInfo
import com.wtv.app.data.PlaylistKind
import com.wtv.app.data.ProviderCategory
import com.wtv.app.data.ProviderChannel
import com.wtv.app.data.ProviderEpisode
import com.wtv.app.data.ProviderTitle
import com.wtv.app.data.parseM3u
import com.wtv.app.data.sortM3u
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The TV's own database (G1-1), in memory, on Android's own SQLite. */
@RunWith(AndroidJUnit4::class)
class LocalDbTest {
    private val local = LocalDb(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
    private val db: SQLiteDatabase get() = local.writableDatabase

    @After fun close() = local.close()

    private fun longs(sql: String, vararg args: Any): List<Long> =
        db.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }

    private fun strings(sql: String, vararg args: Any): List<String?> =
        db.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    private val drama = ProviderCategory(CategoryKind.Movie, 10, "Drama", 0)
    private val comedy = ProviderCategory(CategoryKind.Movie, 11, "Comedy", 1)
    private val news = ProviderCategory(CategoryKind.Live, 10, "News", 0)

    @Test
    fun aRefreshKeepsEachRowsIdAndDropsWhatTheProviderNoLongerLists() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        local.refresh(
            p,
            listOf(drama, comedy, news),
            listOf(
                ProviderTitle(Kind.Movie, 1, "One", year = 2001, categoryIds = listOf(10, 11)),
                ProviderTitle(Kind.Movie, 2, "Two", categoryIds = listOf(10)),
                // Same ext id, other kind: another row.
                ProviderTitle(Kind.Series, 1, "Series one", categoryIds = listOf(99)),
            ),
            listOf(ProviderChannel(5, "Ch 5", num = 5, archiveDays = 3, categoryIds = listOf(10))),
        )
        val one = longs("SELECT id FROM title WHERE kind = 'movie' AND ext_id = 1").single()
        assertEquals(3, longs("SELECT id FROM title").size)
        // A category id is per kind: live category 10 is not movie category 10; an unknown one is skipped.
        assertEquals(listOf("Comedy", "Drama"), strings("SELECT c.name FROM title_category tc JOIN category c ON c.id = tc.category_id WHERE tc.title_id = ? ORDER BY c.name", one))
        assertEquals(listOf("News"), strings("SELECT c.name FROM channel_category cc JOIN category c ON c.id = cc.category_id"))
        assertEquals(0, longs("SELECT COUNT(*) FROM title_category tc JOIN title t ON t.id = tc.title_id WHERE t.kind = 'series'").single())
        db.execSQL("UPDATE title SET tmdb_id = 77 WHERE id = ?", arrayOf(one))

        // Two goes, three comes, one changes its name and loses a category; Comedy goes.
        local.refresh(
            p,
            listOf(drama, news),
            listOf(
                ProviderTitle(Kind.Movie, 1, "One (new)", year = 2001, categoryIds = listOf(10, 11)),
                ProviderTitle(Kind.Movie, 3, "Three", categoryIds = listOf(10)),
            ),
            emptyList(),
        )
        assertEquals(listOf(one), longs("SELECT id FROM title WHERE ext_id = 1 AND kind = 'movie'"))
        assertEquals(listOf("One (new)"), strings("SELECT name FROM title WHERE id = ?", one))
        assertEquals("the match stays", listOf(77L), longs("SELECT tmdb_id FROM title WHERE id = ?", one))
        assertEquals(listOf(1L, 3L), longs("SELECT ext_id FROM title ORDER BY ext_id"))
        assertEquals(listOf("Drama"), strings("SELECT c.name FROM title_category tc JOIN category c ON c.id = tc.category_id WHERE tc.title_id = ?", one))
        assertEquals(listOf("Drama", "News"), strings("SELECT name FROM category ORDER BY name"))
        assertEquals(0, longs("SELECT COUNT(*) FROM channel").single())
        assertEquals(listOf(2L), longs("SELECT refresh_run FROM playlist"))
    }

    @Test
    fun theUsersDataOutlivesATitleThatLeavesAndAKeptChannelKeepsItsId() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        val one = ProviderTitle(Kind.Movie, 1, "One")
        val ch = ProviderChannel(5, "Ch 5", categoryIds = listOf(10))
        local.refresh(p, listOf(news), listOf(one), listOf(ch, ProviderChannel(6, "Ch 6")))
        val channelId = longs("SELECT id FROM channel WHERE ext_id = 5").single()
        db.execSQL("INSERT INTO progress VALUES (?, 'movie', 1, 0, 0, 600, 6000, 0)", arrayOf(p))
        db.execSQL("INSERT INTO watchlist VALUES (?, 'movie', 1, 0)", arrayOf(p))
        db.execSQL("INSERT INTO favorite_channel VALUES (?, 6)", arrayOf(p))

        local.refresh(p, listOf(news), emptyList(), listOf(ch.copy(name = "Ch 5 HD")))
        assertEquals(0L, longs("SELECT COUNT(*) FROM title").single())
        assertEquals(listOf(600L), longs("SELECT position_secs FROM progress"))
        assertEquals(1L, longs("SELECT COUNT(*) FROM watchlist").single())
        assertEquals("a favourite channel that left stays a favourite", 1L, longs("SELECT COUNT(*) FROM favorite_channel").single())
        assertEquals(listOf(channelId), longs("SELECT id FROM channel"))
        assertEquals(listOf("Ch 5 HD"), strings("SELECT name FROM channel"))
        assertEquals(listOf("News"), strings("SELECT c.name FROM channel_category cc JOIN category c ON c.id = cc.category_id"))

        // Back in the list: the same progress is there for it.
        local.refresh(p, listOf(news), listOf(one), listOf(ch))
        assertEquals(listOf(600L), longs("SELECT g.position_secs FROM title t JOIN progress g ON g.playlist_id = t.playlist_id AND g.kind = t.kind AND g.title_ext_id = t.ext_id"))
    }

    @Test
    fun aMoviesDetailsFillWhatTheListLeftEmptyAndARefreshKeepsThem() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        local.refresh(p, emptyList(), listOf(ProviderTitle(Kind.Movie, 1, "One", runtimeMin = 90)), emptyList())
        val one = longs("SELECT id FROM title").single()
        local.setMovieInfo(one, MovieInfo(tmdbId = 550, durationSecs = 5940, backdropUrl = "https://img/b.jpg"))
        assertEquals("the list's runtime is kept", listOf(90L), longs("SELECT runtime_min FROM title"))
        assertEquals(listOf(550L), longs("SELECT provider_tmdb_id FROM title"))

        local.refresh(p, emptyList(), listOf(ProviderTitle(Kind.Movie, 1, "One", runtimeMin = 91)), emptyList())
        assertEquals(listOf(550L), longs("SELECT provider_tmdb_id FROM title"))
        assertEquals(listOf("https://img/b.jpg"), strings("SELECT backdrop_url FROM title"))
        assertEquals(listOf(91L), longs("SELECT runtime_min FROM title"))
        assertTrue(local.refreshedAt(p) != null)
    }

    @Test
    fun aTitleListedTwiceIsOneRowInBothCategories() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        local.refresh(
            p,
            listOf(drama, comedy),
            listOf(ProviderTitle(Kind.Movie, 1, "One", categoryIds = listOf(10)), ProviderTitle(Kind.Movie, 1, "One", categoryIds = listOf(11))),
            emptyList(),
        )
        assertEquals(1L, longs("SELECT COUNT(*) FROM title").single())
        assertEquals(2L, longs("SELECT COUNT(*) FROM title_category").single())
    }

    @Test
    fun anM3uIsWrittenWithItsEpisodesAndStreamAddresses() {
        val p = local.addPlaylist(PlaylistKind.M3u, "List", "sealed")
        val m3u = sortM3u(
            parseM3u(
                "#EXTM3U\n#EXTINF:-1 group-title=\"Shows\",Show S01E01\nhttp://x/series/1.mp4\n" +
                    "#EXTINF:-1 group-title=\"Shows\",Show S01E02\nhttp://x/series/2.mp4\n#EXTINF:-1,Ch\nhttp://x/live.m3u8\n",
            ),
        )
        local.refreshM3u(p, m3u)
        local.refreshM3u(p, m3u)
        assertEquals(listOf("Show"), strings("SELECT name FROM title"))
        assertEquals(listOf("http://x/series/1.mp4", "http://x/series/2.mp4"), strings("SELECT url FROM episode ORDER BY number"))
        assertEquals(listOf("http://x/live.m3u8"), strings("SELECT url FROM channel"))
        assertEquals(listOf("Shows"), strings("SELECT c.name FROM title_category tc JOIN category c ON c.id = tc.category_id"))
    }

    @Test
    fun episodesAreReplacedForTheirSeriesOnly() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        local.refresh(p, emptyList(), listOf(ProviderTitle(Kind.Series, 1, "A"), ProviderTitle(Kind.Series, 2, "B")), emptyList())
        val (a, b) = longs("SELECT id FROM title ORDER BY ext_id")
        local.replaceEpisodes(a, listOf(ProviderEpisode(100, 1, 1, name = "Pilot"), ProviderEpisode(101, 1, 2)))
        local.replaceEpisodes(b, listOf(ProviderEpisode(200, 1, 1)))
        val pilot = longs("SELECT id FROM episode WHERE ext_id = 100").single()

        local.replaceEpisodes(a, listOf(ProviderEpisode(100, 1, 1, name = "Pilot (HD)"), ProviderEpisode(102, 1, 3)))
        assertEquals(listOf(pilot), longs("SELECT id FROM episode WHERE ext_id = 100"))
        assertEquals(listOf("Pilot (HD)"), strings("SELECT name FROM episode WHERE id = ?", pilot))
        assertEquals(listOf(100L, 102L), longs("SELECT ext_id FROM episode WHERE title_id = ? ORDER BY ext_id", a))
        assertEquals(listOf(200L), longs("SELECT ext_id FROM episode WHERE title_id = ?", b))
    }

    @Test
    fun deletingAPlaylistTakesItsRowsAndUserDataButLeavesTmdb() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        val other = local.addPlaylist(PlaylistKind.M3u, "Other", "sealed")
        local.refresh(p, listOf(drama), listOf(ProviderTitle(Kind.Series, 1, "A", categoryIds = listOf(10))), listOf(ProviderChannel(5, "Ch 5")))
        local.refresh(other, emptyList(), listOf(ProviderTitle(Kind.Movie, 1, "B")), emptyList())
        local.replaceEpisodes(longs("SELECT id FROM title WHERE playlist_id = ?", p).single(), listOf(ProviderEpisode(100, 1, 1)))
        db.execSQL("INSERT INTO tmdb_title (kind, tmdb_id, fetched_at) VALUES ('series', 77, 0)")
        db.execSQL("INSERT INTO progress VALUES (?, 'series', 1, 1, 1, 60, 3000, 0)", arrayOf(p))
        db.execSQL("INSERT INTO watchlist VALUES (?, 'series', 1, 0)", arrayOf(p))
        db.execSQL("INSERT INTO favorite_channel VALUES (?, 5)", arrayOf(p))
        db.execSQL("INSERT INTO hidden_category VALUES (?, 'live', 10)", arrayOf(p))

        local.deletePlaylist(p)
        for (table in listOf("category", "title_category", "episode", "channel", "progress", "watchlist", "favorite_channel", "hidden_category")) {
            assertEquals(table, 0L, longs("SELECT COUNT(*) FROM $table").single())
        }
        assertEquals(listOf("B"), strings("SELECT name FROM title"))
        assertEquals(1L, longs("SELECT COUNT(*) FROM tmdb_title").single())
    }

    @Test
    fun aRefreshOfAnUnknownPlaylistFailsAndTouchesNoOther() {
        val p = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
        local.refresh(p, listOf(drama), listOf(ProviderTitle(Kind.Movie, 1, "One", categoryIds = listOf(10))), emptyList())
        val failed = runCatching { local.refresh(p + 1, emptyList(), emptyList(), emptyList()) }
        assertTrue(failed.isFailure)
        assertEquals(listOf("One"), strings("SELECT name FROM title"))
        assertEquals(listOf(1L), longs("SELECT refresh_run FROM playlist WHERE id = ?", p))
    }
}
