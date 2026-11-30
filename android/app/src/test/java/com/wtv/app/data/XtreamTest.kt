package com.wtv.app.data

import com.wtv.app.player.ProviderLogin
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The row mappers of the TV's Xtream client (G1-2), with the cases of `server/src/xtream.test.ts`. */
class XtreamTest {
    private fun o(vararg pairs: Pair<String, Any?>) = JSONObject().apply { for ((k, v) in pairs) put(k, v ?: JSONObject.NULL) }

    @Test fun aMovieRowBecomesTypedValues() {
        val movie = toMovie(
            o(
                "stream_id" to 387982, "name" to "החיה (2026)", "title" to "החיה", "year" to "2026", "rating" to 5.3,
                "added" to "1794871453", "plot" to " plot ", "cast" to "A, B", "director" to "D", "genre" to "אקשן, מותחן",
                "youtube_trailer" to "p_F6pzv20Vg", "episode_run_time" to "99", "category_id" to "118",
                "category_ids" to JSONArray(listOf(118)), "container_extension" to "MP4", "stream_icon" to "https://img/p.jpg",
            ),
        )
        assertEquals(
            ProviderTitle(
                kind = Kind.Movie, extId = 387982, name = "החיה", year = 2026, plot = "plot", genres = "אקשן, מותחן",
                castNames = "A, B", director = "D", rating = 5.3, posterUrl = "https://img/p.jpg", trailer = "p_F6pzv20Vg",
                runtimeMin = 99, containerExt = "mp4", categoryIds = listOf(118L), addedAt = 1794871453_000L,
            ),
            movie,
        )
    }

    @Test fun unknownValuesAreNullWhateverFormTheProviderUses() {
        val movie = toMovie(
            o(
                "stream_id" to 1, "name" to "Only name (1999)", "title" to null, "year" to null, "rating" to 0, "plot" to "",
                "cast" to null, "youtube_trailer" to "", "episode_run_time" to 0, "category_id" to "7", "stream_icon" to "",
                "added" to "",
            ),
        )!!
        assertEquals("Only name (1999)", movie.name)
        listOf(movie.year, movie.rating, movie.plot, movie.castNames, movie.trailer, movie.runtimeMin, movie.posterUrl, movie.addedAt)
            .forEach { assertNull(it) }
        // No category_ids list: the single category_id.
        assertEquals(listOf(7L), movie.categoryIds)
        assertEquals(0.5, toMovie(o("stream_id" to 1, "name" to "x", "rating" to "0.5"))!!.rating)
    }

    @Test fun aTmdbIdInTheListIsKept() {
        assertEquals(550L, toMovie(o("stream_id" to 1, "name" to "x", "tmdb" to "550"))!!.tmdbId)
        assertEquals(1399L, toSeries(o("series_id" to 1, "name" to "x", "tmdb_id" to 1399))!!.tmdbId)
        assertNull(toMovie(o("stream_id" to 1, "name" to "x", "tmdb" to "0"))!!.tmdbId)
    }

    @Test fun rowsWithoutAnIdOrANameAreDropped() {
        assertNull(toMovie(o("stream_id" to 5, "name" to null, "title" to null)))
        assertNull(toMovie(o("name" to "x")))
        assertNull(toSeries(o("series_id" to 5, "name" to "")))
        assertNull(toChannel(o("stream_id" to 5)))
    }

    @Test fun idsAcceptPlainDecimalsOnly() {
        assertEquals(12L, toMovie(o("stream_id" to "12", "name" to "x"))!!.extId)
        assertNull(toMovie(o("stream_id" to "0x10", "name" to "x")))
        assertNull(toMovie(o("stream_id" to "1e3", "name" to "x")))
        // Exact above 2^53, and nothing past a Long.
        assertEquals(9007199254740993L, toMovie(o("stream_id" to "9007199254740993", "name" to "x"))!!.extId)
        assertNull(toMovie(o("stream_id" to "99999999999999999999", "name" to "x")))
    }

    @Test fun aSeriesRowHasItsBackdropListAndLastChange() {
        val series = toSeries(
            o(
                "series_id" to 5829, "name" to "דוקטור X (2026)", "title" to "דוקטור X", "year" to "2026", "rating" to "9",
                "last_modified" to "1794873137", "cover" to "https://img/c.jpg",
                "backdrop_path" to JSONArray(listOf("https://img/b1.jpg", "https://img/b2.jpg")), "episode_run_time" to "0",
                "youtube_trailer" to null, "category_ids" to JSONArray(listOf(107)),
            ),
        )!!
        assertEquals(Kind.Series, series.kind)
        assertEquals(9.0, series.rating)
        assertEquals("https://img/c.jpg", series.posterUrl)
        assertEquals("https://img/b1.jpg", series.backdropUrl)
        assertNull(series.runtimeMin)
        assertNull(series.containerExt)
        assertEquals(1794873137_000L, series.addedAt)
        assertNull(toSeries(o("series_id" to 1, "name" to "x", "backdrop_path" to JSONArray()))!!.backdropUrl)
    }

    @Test fun aChannelRowHasItsCatchUpDaysAndRadio() {
        assertEquals(
            ProviderChannel(9, "Ch", num = 3, logoUrl = null, epgChannelId = "x.il", archiveDays = 7, isRadio = false, categoryIds = listOf(1L)),
            toChannel(
                o(
                    "stream_id" to 9, "name" to "Ch", "num" to 3, "stream_type" to "live", "tv_archive" to 1, "tv_archive_duration" to 7,
                    "epg_channel_id" to "x.il", "stream_icon" to "", "category_ids" to JSONArray(listOf(1)),
                ),
            ),
        )
        val radio = toChannel(o("stream_id" to 10, "name" to "FM", "stream_type" to "radio_streams", "tv_archive" to 0, "tv_archive_duration" to 5))!!
        assertTrue(radio.isRadio)
        // A duration without the archive flag is not catch-up.
        assertEquals(0, radio.archiveDays)
        assertNull(radio.epgChannelId)
    }

    @Test fun movieDetails() {
        assertEquals(
            MovieInfo(1185344, 5940, "https://img/b.jpg"),
            toMovieInfo(o("info" to o("tmdb_id" to 1185344, "duration_secs" to 5940, "backdrop_path" to JSONArray(listOf("https://img/b.jpg"))))),
        )
        assertEquals(MovieInfo(null, null, null), toMovieInfo(o("info" to o("tmdb_id" to "", "duration_secs" to 0, "backdrop_path" to ""))))
        // The provider answers `{"info": []}` for an unknown id.
        assertEquals(MovieInfo(null, null, null), toMovieInfo(o("info" to JSONArray())))
    }

    @Test fun seriesDetailsInBothEpisodeLayouts() {
        val episode = o(
            "id" to "369702", "episode_num" to "1", "title" to "S01E01", "container_extension" to "mp4", "season" to 1,
            "added" to "1793482517", "info" to o("tmdb_id" to "6301744", "plot" to "", "duration_secs" to "3974", "movie_image" to "https://img/e.jpg"),
        )
        val expected = ProviderEpisode(369702, 1, 1, "S01E01", null, 3974, "https://img/e.jpg", "mp4", 1793482517_000L)
        val seasons = JSONArray(listOf(o("id" to 460408, "season_number" to 1), o("id" to 0, "season_number" to 2)))

        val keyed = toSeriesInfo(o("seasons" to seasons, "info" to o(), "episodes" to o("1" to JSONArray(listOf(episode, o("id" to "bad"))))))
        assertEquals(SeriesInfo(mapOf(1 to 460408L), listOf(expected)), keyed)

        val repeated = toSeriesInfo(
            o("seasons" to JSONArray(), "episodes" to o("1" to JSONArray(listOf(episode)), "2" to JSONArray(listOf(JSONObject(episode.toString()).put("title", "repeat"))))),
        )
        assertEquals(listOf(expected), repeated.episodes)

        assertEquals(SeriesInfo(emptyMap(), listOf(expected)), toSeriesInfo(o("seasons" to JSONArray(), "episodes" to JSONArray(listOf(JSONArray(listOf(episode)))))))
        assertEquals(SeriesInfo(emptyMap(), emptyList()), toSeriesInfo(o("info" to JSONArray(), "episodes" to JSONArray())))
    }

    @Test fun theAddressCarriesTheLoginAndActionAndKeepsTheServersPath() {
        val url = apiUrl(ProviderLogin("https://provider.example:443/panel/?x=1#f", " u ", "p w"), "get_vod_info", "vod_id" to "5")
        assertEquals("https", url.scheme)
        assertEquals("/panel/player_api.php", url.encodedPath)
        assertEquals("u", url.queryParameter("username"))
        assertEquals("p w", url.queryParameter("password"))
        assertEquals("get_vod_info", url.queryParameter("action"))
        assertEquals("5", url.queryParameter("vod_id"))
        assertNull(url.queryParameter("x"))
        assertNull(url.fragment)
        // A server given without a scheme is called over https; sign-in has no action.
        val signIn = apiUrl(ProviderLogin("provider.example", "u", "p"), null)
        assertEquals("https://provider.example/player_api.php?username=u&password=p", signIn.toString())
    }

    @Test fun aBadServerAddressFailsWithoutTheLogin() {
        val e = runCatching { apiUrl(ProviderLogin("https://me:secret@bad host", "me", "secret"), null) }.exceptionOrNull()
        assertTrue(e is XtreamException)
        assertFalse(e!!.message!!.contains("secret"))
    }

    @Test fun aNumberOutsideTheIntRangeIsUnknownNotWrapped() {
        assertNull(toChannel(o("stream_id" to 1, "name" to "x", "num" to "99999999999"))!!.num)
    }

    @Test fun aPlaylistIsReadAgainAfterFourHours() {
        assertTrue(refreshDue(null, 0))
        assertFalse(refreshDue(1_000, 1_000 + REFRESH_EVERY_MS - 1))
        assertTrue(refreshDue(1_000, 1_000 + REFRESH_EVERY_MS))
    }

    @Test fun liveAsksForTsWhenAllowedElseHls() {
        assertEquals("ts", liveExt(emptyList()))
        assertEquals("ts", liveExt(listOf("m3u8", "ts", "rtmp")))
        assertEquals("m3u8", liveExt(listOf("m3u8")))
        assertEquals("rtmp", liveExt(listOf("rtmp")))
    }
}
