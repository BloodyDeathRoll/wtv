package com.wtv.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wtv.app.data.Category
import com.wtv.app.data.CategoryKind
import com.wtv.app.data.Kind
import com.wtv.app.data.LiveFilters
import com.wtv.app.data.LocalCatalog
import com.wtv.app.data.LocalDb
import com.wtv.app.data.PlaylistKind
import com.wtv.app.data.ProviderCategory
import com.wtv.app.data.ProviderChannel
import com.wtv.app.data.ProviderEpisode
import com.wtv.app.data.ProviderTitle
import com.wtv.app.data.Role
import com.wtv.app.data.Sort
import com.wtv.app.data.Title
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The catalog read from the TV's own database (G1-3), with a small playlist and TMDB rows as G1-5 will write them. */
@RunWith(AndroidJUnit4::class)
class LocalCatalogTest {
    private val local = LocalDb(InstrumentationRegistry.getInstrumentation().targetContext, name = null)
    private val db get() = local.writableDatabase
    private val loaded = mutableListOf<Long>()
    private val playlist = local.addPlaylist(PlaylistKind.Xtream, "Home", "sealed")
    private val catalog = LocalCatalog(local, playlist) { t -> loaded += t.extId }

    @After fun close() = local.close()

    private fun setUp() {
        refreshList()
        db.execSQL("INSERT INTO tmdb_title (kind, tmdb_id, name_en, name_he, genre_ids, rating, poster, fetched_at) VALUES ('movie', 603, 'The Matrix', 'המטריקס', '28,878', 8.2, '/m.jpg', 0)")
        db.execSQL("INSERT INTO tmdb_title (kind, tmdb_id, name_en, name_he, genre_ids, fetched_at) VALUES ('series', 1396, 'Breaking Bad', 'שובר שורות', '18', 0)")
        db.execSQL("INSERT INTO tmdb_genre VALUES ('movie', 28, 'Action', 'אקשן'), ('movie', 878, 'Science Fiction', 'מדע בדיוני')")
        db.execSQL("INSERT INTO person VALUES (6384, 'Keanu Reeves', '/k.jpg'), (9340, 'Lana Wachowski', NULL)")
        db.execSQL("INSERT INTO credit VALUES ('movie', 603, 6384, 'actor', 'Neo', 0), ('movie', 603, 9340, 'director', NULL, 0), ('movie', 603, 9340, 'writer', NULL, 0)")
    }

    /** The provider's lists, as a refresh writes them, with the matches G1-5 would set. */
    private fun refreshList() {
        local.refresh(
            playlist,
            listOf(
                ProviderCategory(CategoryKind.Movie, 10, "Drama", 1),
                ProviderCategory(CategoryKind.Movie, 11, "4K Movies", 0),
                ProviderCategory(CategoryKind.Series, 20, "סדרות", 0),
                ProviderCategory(CategoryKind.Live, 30, "News", 1),
                ProviderCategory(CategoryKind.Live, 31, "Sport", 0),
            ),
            listOf(
                // Two copies of one film: the 4K one has the later added date.
                ProviderTitle(Kind.Movie, 1, "המטריקס", year = 1999, rating = 6.0, categoryIds = listOf(10), addedAt = 1_000),
                ProviderTitle(Kind.Movie, 2, "Matrix 4K", categoryIds = listOf(11), addedAt = 3_000),
                ProviderTitle(Kind.Movie, 3, "Amélie", year = 2001, rating = 8.0, categoryIds = listOf(10), addedAt = 2_000),
                ProviderTitle(Kind.Movie, 4, "Zed", categoryIds = listOf(10)),
                ProviderTitle(Kind.Series, 5, "שובר שורות", categoryIds = listOf(20), addedAt = 500),
            ),
            listOf(
                ProviderChannel(100, "Ch 2", num = 2, categoryIds = listOf(30, 31)),
                ProviderChannel(101, "No number", categoryIds = listOf(30)),
                ProviderChannel(102, "Ch 1", num = 1, archiveDays = 3, isRadio = false, categoryIds = listOf(31)),
            ),
        )
        db.execSQL("UPDATE title SET tmdb_id = 603 WHERE ext_id IN (1, 2) AND kind = 'movie'")
        db.execSQL("UPDATE title SET tmdb_id = 1396 WHERE ext_id = 5")
        local.regroup(playlist)
    }

    private fun Title.names() = displayName(hebrew = false)

    @Test
    fun categoriesAndRowsShowCardsNewestFirstWithCopiesAsOne() = runBlocking {
        setUp()
        assertEquals(listOf("4K Movies", "Drama"), catalog.categories(Kind.Movie).map { it.name })
        val drama = catalog.categories(Kind.Movie).single { it.name == "Drama" }
        // The Matrix's card is the lower id (ext 1), and its date is its newest copy's (3_000): first. Zed has no date: last.
        assertEquals(listOf("The Matrix", "Amélie", "Zed"), catalog.latest(Kind.Movie, drama.id).map { it.names() })
        // A card is in a category when any copy is: the 4K category shows the card, not its 4K copy.
        val fourK = catalog.categories(Kind.Movie).single { it.name == "4K Movies" }
        assertEquals(listOf(1L), catalog.latest(Kind.Movie, fourK.id).map { it.extId })
        assertEquals(listOf("The Matrix", "Amélie", "Zed"), catalog.rows(Kind.Movie).single { it.first.id == drama.id }.second.map { it.names() })
    }

    @Test
    fun aGridSortsByNameInTheAppsLanguageByYearAndByRating() = runBlocking {
        setUp()
        val all = Category(0, Kind.Movie, "All", null, null, all = true)
        assertEquals(listOf("Amélie", "The Matrix", "Zed"), catalog.page(all, Sort.Name, hebrew = false, 0, 10).map { it.names() })
        assertEquals(listOf("Amélie", "Zed", "המטריקס"), catalog.page(all, Sort.Name, hebrew = true, 0, 10).map { it.displayName(true) })
        assertEquals(listOf(3L, 1L, 4L), catalog.page(all, Sort.Year, false, 0, 10).map { it.extId })
        // TMDB's rating first, the provider's without one.
        assertEquals(listOf(1L, 3L, 4L), catalog.page(all, Sort.Rating, false, 0, 10).map { it.extId })
        assertEquals(listOf(3L), catalog.page(all, Sort.Rating, false, 1, 1).map { it.extId })
    }

    @Test
    fun genresCountsAndSearch() = runBlocking {
        setUp()
        assertEquals(listOf("Action", "Science Fiction"), catalog.genreCategories(Kind.Movie, hebrew = false).map { it.name })
        assertEquals(listOf(1L), catalog.latest(Kind.Movie, 878, genre = true).map { it.extId })
        val counts = catalog.categoryCounts(Kind.Movie)
        val drama = catalog.categories(Kind.Movie).single { it.name == "Drama" }
        assertEquals(3, counts["all" to 0])
        assertEquals(3, counts["category" to drama.id])
        assertEquals(1, counts["genre" to 28])

        // TMDB's English and Hebrew names and the provider's; starting with the query first.
        assertEquals(listOf(1L), catalog.search("matrix", hebrew = false).map { it.extId })
        assertEquals(listOf(1L), catalog.search("מטר", hebrew = true).map { it.extId })
        assertEquals(listOf(5L), catalog.search("breaking", hebrew = false, kind = Kind.Series).map { it.extId })
        assertEquals(emptyList<Long>(), catalog.search("breaking", hebrew = false, kind = Kind.Movie).map { it.extId })
        // "Amélie" starts with it; "The Matrix" only holds it.
        assertEquals(listOf(3L, 1L), catalog.search("a", hebrew = false, kind = Kind.Movie).map { it.extId })
        assertEquals(emptyList<Long>(), catalog.search("100%", hebrew = false).map { it.extId })
    }

    @Test
    fun copiesCastPeopleAndEpisodes() = runBlocking {
        setUp()
        val matrix = catalog.search("matrix", hebrew = false).single()
        val copies = catalog.copies(matrix)
        assertEquals(listOf(2L, 1L), copies.map { it.extId })
        assertEquals(listOf(true, false), copies.map { it.is4k })
        assertEquals(listOf(1L), loaded)

        assertEquals(listOf("Keanu Reeves" to "Neo"), catalog.cast(matrix.id).map { it.name to it.character })
        val sections = catalog.personTitles(9340)
        assertEquals(setOf(Role.Director, Role.Writer), sections.map { it.first }.toSet())
        assertEquals(listOf(1L), sections.first().second.map { it.extId })
        assertEquals(listOf("Keanu Reeves"), catalog.searchPeople("keanu").map { it.name })
        assertEquals(Role.Actor, catalog.searchPeople("keanu").single().role)
        assertEquals(emptyList<String>(), catalog.searchPeople("keanu", kind = Kind.Series).map { it.name })

        val series = catalog.search("breaking", hebrew = false).single()
        local.replaceEpisodes(series.id, listOf(ProviderEpisode(500, 1, 1, name = "S01E01"), ProviderEpisode(501, 1, 2)))
        db.execSQL("INSERT INTO tmdb_episode (series_tmdb_id, season, number, name_en) VALUES (1396, 1, 1, 'Pilot')")
        val episodes = catalog.episodes(series)
        assertEquals(listOf(500L, 501L), episodes.map { it.extId })
        assertEquals(listOf("Pilot", null), episodes.map { it.displayName(false) })
        assertTrue(5L in loaded)
    }

    @Test
    fun regroupingAgainChangesNothing() = runBlocking {
        setUp()
        val before = catalog.page(Category(0, Kind.Movie, "All", null, null, all = true), Sort.Added, false, 0, 10).map { it.id to it.groupId }
        local.regroup(playlist)
        assertEquals(before, catalog.page(Category(0, Kind.Movie, "All", null, null, all = true), Sort.Added, false, 0, 10).map { it.id to it.groupId })
    }

    @Test
    fun progressContinueWatchingAndWatchAgainAreTheDevicesAndOutliveARefresh() = runBlocking {
        setUp()
        val matrix = catalog.search("matrix", hebrew = false).single()
        val fourK = catalog.copies(matrix).first { it.is4k }
        // Watched on the 4K copy: the card shows it, and Continue watching has the card.
        catalog.saveProgress(fourK.id, null, 600, 8000)
        assertEquals(listOf(fourK.id to 600), catalog.progress(matrix).map { it.titleId to it.positionSecs })
        assertEquals(listOf(matrix.id), catalog.continueWatching().map { it.title.id })

        val series = catalog.search("breaking", hebrew = false).single()
        local.replaceEpisodes(series.id, listOf(ProviderEpisode(500, 1, 1), ProviderEpisode(501, 1, 2)))
        val e1 = catalog.episodes(series).first()
        catalog.saveProgress(series.id, e1.id, 3000, 3000)
        assertEquals(listOf(series.id, matrix.id), catalog.continueWatching().map { it.title.id })
        assertEquals(1 to 1, catalog.progress(series).single().let { it.season to it.episode })
        assertEquals("an episode with one after it is not watched to the end", emptyList<Long>(), catalog.finishedTitles(10, null).map { it.id })

        // The movie finished: it leaves Continue watching and comes into Watch it again.
        catalog.saveProgress(fourK.id, null, 7900, 8000)
        assertEquals(listOf(series.id), catalog.continueWatching().map { it.title.id })
        assertEquals(listOf(matrix.id), catalog.finishedTitles(10, Kind.Movie).map { it.id })

        // Gone from the provider and back: the same progress.
        local.refresh(playlist, emptyList(), emptyList(), emptyList())
        assertEquals(emptyList<Long>(), catalog.continueWatching().map { it.title.id })
        refreshList()
        assertEquals(1, catalog.continueWatching().size)

        // A series whose last episode is finished is watched again (the rows came back with new ids).
        val series2 = catalog.search("breaking", hebrew = false).single()
        val matrix2 = catalog.search("matrix", hebrew = false).single()
        local.replaceEpisodes(series2.id, listOf(ProviderEpisode(500, 1, 1), ProviderEpisode(501, 1, 2)))
        catalog.saveProgress(series2.id, catalog.episodes(series2).last().id, 3000, 3000)
        assertEquals(listOf(series2.id, matrix2.id), catalog.finishedTitles(10, null).map { it.id })

        // Before a regroup a new title is its own card.
        db.execSQL("UPDATE title SET group_id = NULL WHERE id = ?", arrayOf(series2.id))
        assertEquals(series2.id, catalog.continueWatching().first().title.id)
        local.regroup(playlist)

        catalog.clearProgress(catalog.progress(series2).map { it.titleId })
        assertEquals(emptyList<Long>(), catalog.continueWatching().map { it.title.id })
    }

    @Test
    fun watchlistFavouritesHiddenChannelsAndGroupsAndTheRadioSwitch() = runBlocking {
        setUp()
        val matrix = catalog.search("matrix", hebrew = false).single()
        assertEquals(false, catalog.marks(matrix).onWatchlist)
        catalog.setWatchlist(matrix, true)
        assertEquals(true, catalog.marks(matrix).onWatchlist)
        assertEquals(listOf(matrix.id), catalog.watchlist().map { it.id })
        assertEquals(1, catalog.watchlistVersion)
        catalog.setWatchlist(matrix, false)
        assertEquals(emptyList<Long>(), catalog.watchlist().map { it.id })

        // An entry made on a copy that is no longer the card: shown, marked and removed by the card.
        db.execSQL("INSERT INTO watchlist SELECT playlist_id, kind, ext_id, 0 FROM title WHERE ext_id = 2 AND kind = 'movie'")
        assertEquals(listOf(matrix.id), catalog.watchlist().map { it.id })
        assertEquals(true, catalog.marks(matrix).onWatchlist)
        catalog.setWatchlist(matrix, false)
        assertEquals(emptyList<Long>(), catalog.watchlist().map { it.id })

        val (ch1, ch2) = catalog.channels()
        catalog.setFavorite(ch1.id, true)
        catalog.setChannelHidden(ch2.id, true)
        val sport = catalog.liveCategories().single { it.name == "Sport" }
        catalog.setGroupHidden(sport.id, true)
        catalog.setShowRadio(false)
        assertEquals(setOf(ch1.id), catalog.favoriteChannels())
        assertEquals(LiveFilters(setOf(ch2.id), setOf(sport.id), showRadio = false), catalog.liveFilters())

        // After a refresh the rows keep their ids, and the marks are found by the provider's ids anyway.
        refreshList()
        assertEquals(setOf(ch1.id), catalog.favoriteChannels())
        catalog.setFavorite(ch1.id, false)
        catalog.setChannelHidden(ch2.id, false)
        catalog.setGroupHidden(sport.id, false)
        catalog.setShowRadio(true)
        assertEquals(emptySet<Long>(), catalog.favoriteChannels())
        assertEquals(LiveFilters(), catalog.liveFilters())
    }

    @Test
    fun liveCategoriesAndChannelsByNumber() = runBlocking {
        setUp()
        assertEquals(listOf("Sport", "News"), catalog.liveCategories().map { it.name })
        val channels = catalog.channels()
        assertEquals(listOf("Ch 1", "Ch 2", "No number"), channels.map { it.name })
        assertEquals(3, channels.first().archiveDays)
        val news = catalog.liveCategories().single { it.name == "News" }.id
        assertEquals(listOf("Ch 2", "No number"), channels.filter { news in it.categoryIds }.map { it.name })
    }
}
