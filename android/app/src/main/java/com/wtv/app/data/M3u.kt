package com.wtv.app.data

import com.wtv.app.player.ProviderLogin
import java.net.URLDecoder

/**
 * M3U playlists (WTV-public, G1-7): the entries of an extended M3U, sorted into movies, series and channels by their
 * address and name, as [LocalDb] stores them. An M3U has no ids: an entry's id is made from its address, so it stays
 * the same from one refresh to the next. No programme guide for M3U channels yet (open point O2).
 */
data class M3uEntry(val name: String, val url: String, val group: String?, val logo: String?, val tvgId: String?)

/** What an M3U holds, sorted, each with its stream address (`url`). Episodes are by their series' id. */
data class M3uPlaylist(
    val categories: List<ProviderCategory>,
    val titles: List<ProviderTitle>,
    val channels: List<ProviderChannel>,
    val episodes: Map<Long, List<ProviderEpisode>>,
)

/** The entries of an extended M3U (`#EXTINF:-1 tvg-logo="…" group-title="…",Name` then the address). */
fun parseM3u(text: String): List<M3uEntry> {
    val out = ArrayList<M3uEntry>()
    var info: String? = null
    // A byte order mark is not whitespace: it would hide the first `#EXTM3U`.
    for (raw in text.removePrefix("\uFEFF").lineSequence()) {
        val line = raw.trim()
        when {
            line.startsWith("#EXTINF", ignoreCase = true) -> info = line
            // Only an address is an entry: stray text is not a channel.
            line.isEmpty() || line.startsWith("#") -> Unit
            // Stray text is not an entry, and the name before it is not the next address's.
            !line.contains("://") -> info = null
            else -> {
                // The attributes are before the name: a name with `group-title="…"` in it changes nothing.
                val attrs = info?.let { attributes(it.substring(0, titleStart(it) ?: it.length)) }.orEmpty()
                // The name is after the first comma outside quotes.
                val name = info?.let(::titleOf)?.takeIf { it.isNotBlank() } ?: attrs["tvg-name"] ?: line.substringAfterLast('/')
                // shortcut: Kodi-style player hints after `|` (User-Agent=…) are dropped; keep them if a provider needs them.
                out += M3uEntry(name.trim(), line.substringBefore('|').trim(), attrs["group-title"]?.trim()?.ifEmpty { null }, attrs["tvg-logo"]?.ifEmpty { null }, attrs["tvg-id"]?.ifEmpty { null })
                info = null
            }
        }
    }
    return out
}

private val ATTRIBUTE = Regex("""([A-Za-z0-9-]+)="([^"]*)"""")

private fun attributes(info: String): Map<String, String> = ATTRIBUTE.findAll(info).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

private fun titleOf(info: String): String? = titleStart(info)?.let { info.substring(it + 1) }

/** Where the name starts: the first comma outside quotes. */
private fun titleStart(info: String): Int? {
    var quoted = false
    for ((i, ch) in info.withIndex()) {
        if (ch == '"') quoted = !quoted
        if (ch == ',' && !quoted) return i
    }
    return null
}

/**
 * The Xtream login an M3U link carries (`…/get.php?username=…&password=…`): such a link is used as an Xtream account,
 * which gives far more (details, episodes, catch-up). Null for any other link.
 */
fun xtreamLoginOf(link: String): ProviderLogin? {
    // By pattern, as [hostAndPath]: an underscore in the host or a space in the query must not hide the account.
    val m = LOGIN_LINK.find(link.trim()) ?: return null
    val (scheme, host, path, query) = m.destructured
    if (scheme.lowercase() !in setOf("http", "https") || !path.endsWith("/get.php", ignoreCase = true)) return null
    val params = query.split('&').mapNotNull { p ->
        p.split('=', limit = 2).takeIf { it.size == 2 }?.let { (k, v) ->
            // Panels send passwords raw: a `+` is a plus, not a space.
            k.lowercase() to runCatching { URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v)
        }
    }.toMap()
    val user = params["username"]?.takeIf { it.isNotBlank() } ?: return null
    val password = params["password"]?.takeIf { it.isNotEmpty() } ?: return null
    return ProviderLogin("${scheme.lowercase()}://$host${path.dropLast("/get.php".length)}", user, password)
}

private val LOGIN_LINK = Regex("""^([A-Za-z][A-Za-z0-9+.-]*)://(?:[^@/?#]*@)?([^/?#]+)([^?#]*)\??([^#]*)""")

/** A series episode's name: "Show S01E02", "Show S1 E2", "Show - S01E02 - Title". */
private val EPISODE = Regex("""^(.*?)[\s._-]*\bS(\d{1,3})\s*E(\d{1,4})\b""", RegexOption.IGNORE_CASE)

private val VIDEO_FILE = Regex("""\.(mp4|mkv|avi|mov|m4v|wmv|flv|webm)$""", RegexOption.IGNORE_CASE)

/** An Xtream-style stream address: `/live/<user>/<password>/<id>.ts`. */
private val XTREAM_STREAM = Regex("""/(live|movie|series)/[^/]+/[^/]+/(\d+)(\.\w+)?$""", RegexOption.IGNORE_CASE)

/**
 * What an entry's id is made from: its address without what changes when a login or token does. An Xtream-style
 * address is its host, kind and stream number; any other its host and path, without the query (where tokens go).
 */
internal fun entryKey(url: String): String {
    val (host, path) = hostAndPath(url)
    XTREAM_STREAM.find(path)?.let { return "$host|${it.groupValues[1].lowercase()}|${it.groupValues[2]}" }
    return "$host|$path"
}

/**
 * An address's host and path, read by pattern: M3U addresses often hold what `java.net.URI` refuses (an underscore in
 * the host, a space, `|User-Agent=…` after the address). The path ends at `?`, `#` or `|`.
 */
internal fun hostAndPath(url: String): Pair<String, String> =
    ADDRESS.find(url.trim())?.let { it.groupValues[1].lowercase() to it.groupValues[2] } ?: ("" to url.trim().substringBefore('?').substringBefore('|'))

private val ADDRESS = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://(?:[^@/?#|]*@)?([^/?#|]+)([^?#|]*)""")

/** An id from text that stays the same across refreshes: 62 bits of its FNV-1a hash, above zero. */
internal fun stableId(text: String): Long {
    var h = -0x340d631b7bdddcdbL
    for (b in text.toByteArray()) h = (h xor (b.toLong() and 0xff)) * 0x100000001b3L
    return (h ushr 2).coerceAtLeast(1)
}

/**
 * Sorts entries: an address with `/series/` or a name with SxxEyy is an episode (grouped into its series by name and
 * group), one with `/movie/` or a video file's extension is a movie, anything else is a live channel. Each group is a
 * category of the kinds it holds, in the order the playlist names them.
 */
fun sortM3u(entries: List<M3uEntry>): M3uPlaylist {
    val categories = LinkedHashMap<Pair<CategoryKind, String>, ProviderCategory>()
    fun category(kind: CategoryKind, group: String?): List<Long> {
        val name = group ?: return emptyList()
        return listOf(categories.getOrPut(kind to name) { ProviderCategory(kind, stableId("${kind.db}|$name"), name, categories.size) }.extId)
    }
    val titles = LinkedHashMap<Pair<Kind, Long>, ProviderTitle>()
    val channels = LinkedHashMap<Long, ProviderChannel>()
    val episodes = LinkedHashMap<Long, MutableList<ProviderEpisode>>()
    for (e in entries) {
        val path = hostAndPath(e.url).second
        val episode = EPISODE.find(e.name)
        val ext = VIDEO_FILE.find(path)?.groupValues?.get(1)?.lowercase()
        when {
            episode != null && (path.contains("/series/", true) || ext != null || !path.contains("/live/", true)) -> {
                val show = episode.groupValues[1].trim().trimEnd('-', '|', ':').trim().ifEmpty { e.name }
                val seriesId = stableId("series|${e.group}|$show")
                titles.getOrPut(Kind.Series to seriesId) {
                    ProviderTitle(Kind.Series, seriesId, show, posterUrl = e.logo, categoryIds = category(CategoryKind.Series, e.group))
                }
                val id = stableId(entryKey(e.url))
                episodes.getOrPut(seriesId) { mutableListOf() } +=
                    ProviderEpisode(id, episode.groupValues[2].toInt(), episode.groupValues[3].toInt(), name = e.name, imageUrl = e.logo, containerExt = ext, url = e.url)
            }
            path.contains("/movie/", true) || ext != null -> {
                val id = stableId(entryKey(e.url))
                titles[Kind.Movie to id] = ProviderTitle(
                    Kind.Movie, id, e.name.replace(Regex("""\s*\((\d{4})\)\s*$"""), ""),
                    year = Regex("""\((\d{4})\)\s*$""").find(e.name)?.groupValues?.get(1)?.toInt()?.takeIf { it in 1880..2100 },
                    posterUrl = e.logo, containerExt = ext, categoryIds = category(CategoryKind.Movie, e.group), url = e.url,
                )
            }
            else -> {
                val id = stableId(entryKey(e.url))
                // A repeated address is the same channel, at its first place.
                if (id in channels) continue
                channels[id] = ProviderChannel(id, e.name, num = channels.size + 1, logoUrl = e.logo, epgChannelId = e.tvgId, categoryIds = category(CategoryKind.Live, e.group), url = e.url)
            }
        }
    }
    return M3uPlaylist(categories.values.toList(), titles.values.toList(), channels.values.toList(), episodes)
}
