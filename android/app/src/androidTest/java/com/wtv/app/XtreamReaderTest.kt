package com.wtv.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wtv.app.data.Kind
import com.wtv.app.data.XtreamException
import com.wtv.app.data.readRows
import com.wtv.app.data.toMovie
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.StringReader

/** The Xtream client's list reader (G1-2), on Android's own `JsonReader`. */
@RunWith(AndroidJUnit4::class)
class XtreamReaderTest {
    @Test
    fun aListIsReadRowByRowWithTheProvidersLooseValues() {
        val body = """[
            {"stream_id": 1, "name": "A (2001)", "title": "A", "year": "2001", "rating": 5.3, "category_ids": [10, 20], "added": "1794871453"},
            {"stream_id": "2", "name": "B", "category_id": "7", "stream_icon": null, "rating": "0", "nested": {"x": [1, {"y": true}]}},
            {"stream_id": "0x10", "name": "bad id"},
            "not a row",
            {"stream_id": 3, "title": null, "name": null}
        ]"""
        val movies = readRows(StringReader(body), "movies", map = ::toMovie)
        assertEquals(listOf(1L, 2L), movies.map { it.extId })
        assertEquals(listOf("A", "B"), movies.map { it.name })
        assertEquals(2001, movies[0].year)
        assertEquals(5.3, movies[0].rating)
        assertEquals(listOf(10L, 20L), movies[0].categoryIds)
        assertEquals(1794871453_000L, movies[0].addedAt)
        assertEquals(listOf(7L), movies[1].categoryIds)
        assertEquals(null, movies[1].rating)
        assertEquals(Kind.Movie, movies[1].kind)
    }

    @Test
    fun anAnswerThatIsNotAListIsRefused() {
        assertThrows(XtreamException::class.java) { readRows(StringReader("""{"user_info": {}}"""), "movies", map = ::toMovie) }
    }

    @Test
    fun anEmptyCategoryOrChannelListMayComeAsAnythingButAList() {
        for (body in listOf("{}", "null", "false", "[]")) {
            assertEquals(body, emptyList<Any>(), readRows(StringReader(body), "channels", emptyIfNotAList = true, map = ::toMovie))
        }
        // An error object, `true` or a page that is not JSON at all is an error, so it cannot empty the channels.
        for (body in listOf("""{"user_info": {"auth": 0}}""", "true", "<html>blocked</html>")) {
            assertThrows(body, XtreamException::class.java) { readRows(StringReader(body), "channels", emptyIfNotAList = true, map = ::toMovie) }
        }
    }
}
