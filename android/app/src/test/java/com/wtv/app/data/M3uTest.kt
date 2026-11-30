package com.wtv.app.data

import com.wtv.app.player.ProviderLogin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M3U playlists (G1-7): parsing, the Xtream login a link may carry, and sorting into movies, series and channels. */
class M3uTest {
    private val playlist = """
        #EXTM3U x-tvg-url="http://epg.example/guide.xml"
        #EXTINF:-1 tvg-id="kan11.il" tvg-logo="http://img/kan.png" group-title="News",Kan 11, HD
        http://tv.example/live/u/p/100.ts
        #EXTINF:-1 group-title="Movies" tvg-logo="http://img/m.jpg",The Matrix (1999)
        http://tv.example/movie/u/p/200.mkv
        #EXTINF:-1 group-title="Shows",Breaking Bad S01E02
        http://tv.example/series/u/p/301.mp4
        #EXTINF:-1 group-title="Shows",Breaking Bad - S01 E01 - Pilot
        http://tv.example/series/u/p/300.mp4

        #EXTVLCOPT:http-user-agent=Foo
        #EXTINF:-1,No group
        https://cdn.example/stream.m3u8
    """.trimIndent()

    @Test fun anExtendedM3uIsReadWithItsAttributesAndNames() {
        val entries = parseM3u(playlist)
        assertEquals(5, entries.size)
        // A comma inside the name stays in the name.
        assertEquals(M3uEntry("Kan 11, HD", "http://tv.example/live/u/p/100.ts", "News", "http://img/kan.png", "kan11.il"), entries[0])
        assertEquals("The Matrix (1999)", entries[1].name)
        assertNull(entries[4].group)
    }

    @Test fun entriesAreSortedIntoMoviesSeriesAndChannelsEachWithItsAddress() {
        val m3u = sortM3u(parseM3u(playlist))
        assertEquals(listOf("Kan 11, HD", "No group"), m3u.channels.map { it.name })
        assertEquals(listOf(1, 2), m3u.channels.map { it.num })
        assertEquals("https://cdn.example/stream.m3u8", m3u.channels[1].url)

        val movie = m3u.titles.single { it.kind == Kind.Movie }
        assertEquals("The Matrix", movie.name)
        assertEquals(1999, movie.year)
        assertEquals("mkv", movie.containerExt)
        assertEquals("http://tv.example/movie/u/p/200.mkv", movie.url)

        // Both episodes in one series, by its name and group, in the playlist's order.
        val series = m3u.titles.single { it.kind == Kind.Series }
        assertEquals("Breaking Bad", series.name)
        assertEquals(listOf(1 to 2, 1 to 1), m3u.episodes.getValue(series.extId).map { it.season to it.number })
        assertEquals("http://tv.example/series/u/p/300.mp4", m3u.episodes.getValue(series.extId)[1].url)

        // A group is a category of each kind it holds, in the playlist's order.
        assertEquals(listOf(CategoryKind.Live to "News", CategoryKind.Movie to "Movies", CategoryKind.Series to "Shows"), m3u.categories.map { it.kind to it.name })
        assertEquals(listOf(m3u.categories[1].extId), movie.categoryIds)
        assertTrue(m3u.channels[1].categoryIds.isEmpty())
    }

    @Test fun idsStayTheSameFromOneRefreshToTheNext() {
        val a = sortM3u(parseM3u(playlist))
        val b = sortM3u(parseM3u(playlist))
        assertEquals(a.titles.map { it.extId }, b.titles.map { it.extId })
        assertEquals(a.channels.map { it.extId }, b.channels.map { it.extId })
        assertTrue(a.titles.all { it.extId > 0 })
        assertNotEquals(stableId("http://a/1.ts"), stableId("http://a/2.ts"))
    }

    @Test fun aByteOrderMarkStrayTextAndANameWithAttributesInItChangeNothing() {
        val entries = parseM3u("\uFEFF#EXTM3U\nnot an address\n#EXTINF:-1 group-title=\"G\",Foo group-title=\"X\"\nhttp://a/1.ts\n")
        assertEquals(listOf("Foo group-title=\"X\"" to "G"), entries.map { it.name to it.group })
        // Stray text clears the name before it.
        assertEquals(listOf("2.ts"), parseM3u("#EXTINF:-1,Old\nstray\nhttp://a/2.ts\n").map { it.name })
    }

    @Test fun anIdOutlivesANewPasswordOrTokenAndTheSameAddressIsOneEntry() {
        assertEquals(entryKey("http://tv.example/live/u/old/100.ts"), entryKey("http://tv.example/live/u/new/100.ts"))
        assertEquals(entryKey("https://cdn.example/a.m3u8?token=1"), entryKey("https://cdn.example/a.m3u8?token=2"))
        assertNotEquals(entryKey("http://tv.example/live/u/p/100.ts"), entryKey("http://tv.example/movie/u/p/100.mkv"))
        // What java.net.URI refuses: an underscore host, a space, `|User-Agent=` after the address.
        assertEquals("my_host.example" to "/live/u/p/7.ts", hostAndPath("http://my_host.example/live/u/p/7.ts|User-Agent=VLC"))
        assertNotEquals(entryKey("http://a_1.example/live/u/p/7.ts"), entryKey("http://a_2.example/live/u/p/7.ts"))
        val odd = sortM3u(parseM3u("#EXTINF:-1,My film\nhttp://h_x.example/movie/u/p/9.mkv|Referer=x\n#EXTINF:-1,Spaced\nhttp://h.example/files/My Film.mp4\n"))
        assertEquals(listOf(Kind.Movie, Kind.Movie), odd.titles.map { it.kind })
        assertEquals("http://h_x.example/movie/u/p/9.mkv", odd.titles.first().url)
        val channels = sortM3u(parseM3u("#EXTINF:-1,A\nhttp://a/1.ts\n#EXTINF:-1,B\nhttp://a/2.ts\n#EXTINF:-1,A\nhttp://a/1.ts\n")).channels
        assertEquals(listOf("A" to 1, "B" to 2), channels.map { it.name to it.num })
        val twice = sortM3u(parseM3u("#EXTINF:-1,A\nhttp://a/x.mkv\n#EXTINF:-1,A again\nhttp://a/x.mkv\n#EXTINF:-1,No year\nhttp://a/y.mp4\n"))
        assertEquals(2, twice.titles.size)
        assertNull(twice.titles.single { it.name == "No year" }.year)
    }

    @Test fun aLinkThatCarriesAnXtreamLoginIsAnXtreamAccount() {
        assertEquals(
            ProviderLogin("http://tv.example:8080", "me", "p@ss w"),
            xtreamLoginOf("http://tv.example:8080/get.php?username=me&password=p%40ss%20w&type=m3u_plus&output=ts"),
        )
        // A path before get.php is kept.
        assertEquals("https://tv.example/panel", xtreamLoginOf("https://tv.example/panel/get.php?username=me&password=x")?.server)
        assertEquals("a+b", xtreamLoginOf("http://tv.example/get.php?username=me&password=a+b")?.password)
        assertEquals(ProviderLogin("http://my_host.example:80", "me", "x"), xtreamLoginOf("http://my_host.example:80/get.php?username=me&password=x&type=m3u plus"))
        assertNull(xtreamLoginOf("http://tv.example/playlist.m3u"))
        assertNull(xtreamLoginOf("http://tv.example/get.php?username=me"))
        assertNull(xtreamLoginOf("ftp://tv.example/get.php?username=me&password=x"))
    }
}
