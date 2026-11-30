package com.wtv.app.data

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The match function's request and answer, as the TV sends and reads them (G1-5). */
class MatcherTest {
    private fun pending(kind: Kind, counts: Map<Int, Int> = emptyMap()) =
        PendingMatch(1, kind, 7, "שובר שורות", 2008, null, "Bryan Cranston, Aaron Paul", 47, counts)

    @Test fun aMovieSendsItsLengthAndASeriesItsSeasonsAndCast() {
        val movie = input(pending(Kind.Movie), emptyList())
        assertEquals(
            mapOf("kind" to "movie", "name" to "שובר שורות", "year" to 2008, "duration_secs" to 2820),
            movie.keys().asSequence().associateWith { movie.get(it) },
        )
        val series = input(pending(Kind.Series, mapOf(1 to 7, 2 to 13)), listOf(3572L, 3573L))
        assertEquals(listOf(3572, 3573), (0 until 2).map { series.getJSONArray("season_ids").getInt(it) })
        assertEquals(13, series.getJSONObject("episode_counts").getInt("2"))
        assertEquals("Bryan Cranston, Aaron Paul", series.getString("cast"))
        assertNull(series.opt("duration_secs"))
    }

    @Test fun theAnswerIsReadWithTheKindsSentAndItsGenreNames() {
        val answer = readAnswer(
            JSONObject(
                """{"results":[null,{"tmdb_id":1396,"title_en":"Breaking Bad","title_he":"שובר שורות","overview_en":" ","overview_he":null,
                "tmdb_genre_ids":[18,80],"certification":"TV-MA","tmdb_rating":8.9,"original_language":"en","tmdb_poster":"/p.jpg",
                "tmdb_backdrop":null,"tmdb_runtime_min":null,"year":2008,
                "cast":[{"id":17419,"name":"Bryan Cranston","profile":"/b.jpg","character":"Walter White"}],
                "crew":[{"id":66633,"name":"Vince Gilligan","profile":null,"role":"creator"}]}],
                "genres":[{"kind":"series","id":18,"name_en":"Drama","name_he":"דרמה"},{"kind":"other","id":1,"name_en":"x","name_he":null},
                {"kind":"movie","id":28},"x"]}""",
            ),
            listOf(Kind.Movie, Kind.Series),
        )
        assertNull(answer.results[0])
        val bb = answer.results[1]!!
        assertEquals(Kind.Series, bb.kind)
        assertEquals(1396L, bb.tmdbId)
        assertEquals("שובר שורות", bb.nameHe)
        // A blank text is no text.
        assertNull(bb.overviewEn)
        assertEquals(listOf(18, 80), bb.genreIds)
        assertEquals(8.9, bb.rating!!, 0.0)
        assertNull(bb.runtimeMin)
        assertEquals(
            listOf(TmdbCredit(17419, "Bryan Cranston", "/b.jpg", "actor", "Walter White"), TmdbCredit(66633, "Vince Gilligan", null, "creator")),
            bb.credits,
        )
        assertEquals(listOf(TmdbGenre(Kind.Series, 18, "Drama", "דרמה")), answer.genres)
    }

    @Test(expected = JSONException::class)
    fun anAnswerOfAnotherCountIsRefused() {
        readAnswer(JSONObject("""{"results":[null]}"""), listOf(Kind.Movie, Kind.Movie))
    }
}
