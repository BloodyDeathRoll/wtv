package com.wtv.app.data

import android.database.Cursor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * The catalog of a playlist the user added, read from the TV's own database (WTV-public, G1-3): the same methods as
 * [ServerCatalog], so the screens stay as they are. Cards are as on the server: copies of a title share its TMDB id.
 *
 * Category and channel ids here are the local rows', not the provider's. Names are the provider's until a TMDB match
 * (G1-5) gives English and Hebrew ones; category names are shown as the provider wrote them (G1-9).
 *
 * `loadDetails` reads a title's details from the provider when its page opens (G1-2's `loadDetails`).
 *
 * The user's data is the device's (G1-6). Not here: what needs WTW (G1-10 hides it, Goal 2 adds it). Those methods answer "none".
 */
class LocalCatalog(
    private val db: LocalDb,
    private val playlistId: Long,
    private val loadDetails: suspend (Title) -> Unit,
) : Catalog {

    override suspend fun categories(kind: Kind): List<Category> = categoryChoices(kind).filterNot { it.second }.map { it.first }

    override suspend fun categoryChoices(kind: Kind): List<Pair<Category, Boolean>> = read(
        "SELECT c.id, c.name, EXISTS (SELECT 1 FROM hidden_category h WHERE h.playlist_id = c.playlist_id AND h.kind = c.kind " +
            "AND h.category_ext_id = c.ext_id) FROM category c WHERE c.playlist_id = ? AND c.kind = ? ORDER BY c.position",
        playlistId, kind.db,
    ) { Category(it.getInt(0), kind, it.getString(1), null, null) to (it.getInt(2) == 1) }

    override suspend fun setCategoryHidden(categoryId: Int, hidden: Boolean) = hide(categoryId, hidden, "kind <> 'live'")

    override suspend fun genreCategories(kind: Kind, hebrew: Boolean): List<Category> =
        genres().filterKeys { it.first == kind }
            .map { (key, g) -> Category(key.second, kind, g.nameEn, g.nameEn, g.nameHe, genre = true) }
            .sortedBy { it.label(hebrew) }

    override suspend fun genres(): Map<Pair<Kind, Int>, Genre> =
        read("SELECT kind, id, name_en, name_he FROM tmdb_genre") { kindOf(it.getString(0)) to it.getInt(1) to Genre(it.getString(2), it.text(3)) }
            .toMap()

    override suspend fun latest(kind: Kind, category: Int?, limit: Int, genre: Boolean): List<Title> =
        cards(kind, category, genre, "t.group_added_at DESC, t.id", 0, limit)

    // Without WTW there is no ranking: newest first, as on the server.
    override suspend fun recommendedPage(category: Category, offset: Int, limit: Int): List<Title> =
        page(category, Sort.Added, hebrew = false, offset, limit)

    override suspend fun page(category: Category, sort: Sort, hebrew: Boolean, offset: Int, limit: Int): List<Title> {
        // SQLite sorts NULL below every value: a descending order puts titles without one last, as the server does.
        val order = when (sort) {
            Sort.Added -> "t.group_added_at DESC, t.id"
            Sort.Year -> "COALESCE(t.year, tm.year) DESC, t.id"
            Sort.Name -> "LOWER(COALESCE(${if (hebrew) "tm.name_he" else "tm.name_en"}, t.name)), t.id"
            Sort.Rating -> "COALESCE(tm.rating, t.rating) DESC, t.id"
        }
        return cards(category.kind, category.id.takeUnless { category.all }, category.genre, order, offset, limit)
    }

    // A few rows at a time: WAL lets reads run side by side.
    override suspend fun rows(kind: Kind, perRow: Int, extra: List<Category>): List<Pair<Category, List<Title>>> = coroutineScope {
        (categories(kind) + extra).map { c -> async { rowReads.withPermit { c to latest(kind, c.id, perRow, c.genre) } } }
            .awaitAll()
            .filter { it.second.isNotEmpty() }
    }

    private val rowReads = Semaphore(4)

    override suspend fun categoryCounts(kind: Kind): Map<Pair<String, Int>, Int> {
        val all = read("SELECT COUNT(*) FROM title t WHERE $CARD AND t.kind = ?", playlistId, kind.db) { it.getInt(0) }.single()
        val categories = read(
            "SELECT tc.category_id, COUNT(DISTINCT t.group_id) FROM title_category tc JOIN title t ON t.id = tc.title_id " +
                "WHERE t.playlist_id = ? AND t.kind = ? GROUP BY tc.category_id",
            playlistId, kind.db,
        ) { ("category" to it.getInt(0)) to it.getInt(1) }
        val genres = read("SELECT tm.genre_ids FROM title t JOIN tmdb_title tm ON tm.kind = t.kind AND tm.tmdb_id = t.tmdb_id WHERE $CARD AND t.kind = ?", playlistId, kind.db) {
            it.text(0)
        }.flatMap(::genreIds).groupingBy { "genre" to it }.eachCount()
        return mapOf(("all" to 0) to all) + categories + genres
    }

    override suspend fun search(query: String, hebrew: Boolean, kind: Kind?): List<Title> {
        val q = query.replace("*", "").trim()
        if (q.isEmpty()) return emptyList()
        val literal = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        suspend fun matching(pattern: String): List<Title> {
            val like = "LIKE ? ESCAPE '\\'"
            val where = "$CARD${if (kind != null) " AND t.kind = ?" else ""} AND (tm.name_en $like OR tm.name_he $like OR t.name $like)"
            val args = listOfNotNull<Any>(playlistId, kind?.db, pattern, pattern, pattern).toTypedArray()
            return titles("WHERE $where ORDER BY LOWER(COALESCE(${if (hebrew) "tm.name_he" else "tm.name_en"}, t.name)), t.id LIMIT $SEARCH_LIMIT", *args)
        }
        return mergeSearch(matching("$literal%"), matching("%$literal%"))
    }

    override suspend fun searchPeople(query: String, kind: Kind?): List<CastMember> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val literal = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        // A person with a title here (of `kind`); their role is the one they have in the most titles, the best known first.
        return read(
            "SELECT p.id, p.name, p.profile, cr.role, COUNT(DISTINCT t.group_id) AS n FROM person p " +
                "JOIN credit cr ON cr.person_id = p.id JOIN title t ON t.kind = cr.kind AND t.tmdb_id = cr.tmdb_id " +
                "WHERE t.playlist_id = ?${if (kind != null) " AND t.kind = ?" else ""} AND p.name LIKE ? ESCAPE '\\' " +
                "GROUP BY p.id, cr.role ORDER BY n DESC LIMIT 200",
            *listOfNotNull<Any>(playlistId, kind?.db, "%$literal%").toTypedArray(),
        ) { Triple(CastMember(it.getInt(0), it.getString(1), null, it.text(2), roleOf(it.getString(3))), it.getInt(4), it.getInt(0)) }
            .groupBy { it.third }.values
            .map { roles -> roles.maxWith(compareBy({ it.second }, { -Role.entries.indexOf(it.first.role) })) }
            .sortedByDescending { it.second }
            .map { it.first }
            .take(PEOPLE_LIMIT)
    }

    override suspend fun cast(titleId: Long): List<CastMember> = read(
        "SELECT p.id, p.name, cr.character, p.profile FROM title t JOIN credit cr ON cr.kind = t.kind AND cr.tmdb_id = t.tmdb_id " +
            "JOIN person p ON p.id = cr.person_id WHERE t.id = ? AND cr.role = 'actor' ORDER BY cr.position",
        titleId,
    ) { CastMember(it.getInt(0), it.getString(1), it.text(2), it.text(3)) }

    override suspend fun personTitles(personId: Int): List<Pair<Role, List<Title>>> {
        val roles = read(
            "SELECT DISTINCT t.group_id, cr.role FROM credit cr JOIN title t ON t.kind = cr.kind AND t.tmdb_id = cr.tmdb_id " +
                "WHERE cr.person_id = ? AND t.playlist_id = ?",
            personId, playlistId,
        ) { it.getLong(0) to roleOf(it.getString(1)) }
        if (roles.isEmpty()) return emptyList()
        val cards = titles("WHERE t.id IN (${roles.map { it.first }.distinct().joinToString(",")})")
            .sortedWith(compareByDescending<Title> { it.year ?: Int.MIN_VALUE }.thenBy { it.id })
        return Role.entries.map { role -> role to cards.filter { (it.id to role) in roles } }
            .filter { it.second.isNotEmpty() }
            .sortedByDescending { it.second.size }
    }

    override suspend fun episodes(series: Title): List<Episode> {
        // From the provider when the page opens; what was read before when it cannot answer.
        runCatching { loadDetails(series) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        val episodes = read(
            "SELECT e.id, e.ext_id, e.container_ext, e.season, e.number, te.name_en, te.name_he, te.overview_en, te.overview_he, e.plot, " +
                "e.duration_secs, te.still, e.image_url, e.name, e.url FROM episode e JOIN title t ON t.id = e.title_id " +
                "LEFT JOIN tmdb_episode te ON te.series_tmdb_id = t.tmdb_id AND te.season = e.season AND te.number = e.number " +
                "WHERE e.title_id = ? ORDER BY e.season, e.number, e.id",
            series.id,
        ) {
            Episode(
                it.getLong(0), it.getLong(1), it.text(2), it.getInt(3), it.getInt(4), it.text(5), it.text(6), it.text(7), it.text(8), it.text(9),
                it.intOrNull(10), it.text(11), it.text(12), it.text(13), it.text(14),
            )
        }
        return oneEach(episodes, series.name)
    }

    override suspend fun copies(title: Title): List<Copy> {
        if (title.kind == Kind.Movie) runCatching { loadDetails(title) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        return read(
            "SELECT t.id, t.ext_id, t.container_ext, EXISTS (SELECT 1 FROM title_category tc JOIN category c ON c.id = tc.category_id " +
                "WHERE tc.title_id = t.id AND c.name LIKE '%4K%'), t.url FROM title t WHERE t.group_id = ? ORDER BY t.id",
            title.groupId ?: title.id,
        ) { Copy(it.getLong(0), it.getLong(1), it.text(2), it.getInt(3) == 1, it.text(4)) }
            .ifEmpty { listOf(title.asCopy()) }
            .sortedByDescending { it.is4k }
    }

    override suspend fun liveCategories(): List<LiveCategory> = read(
        "SELECT id, name FROM category WHERE playlist_id = ? AND kind = 'live' ORDER BY position",
        playlistId,
    ) { LiveCategory(it.getInt(0), it.getString(1), null, null) }

    override suspend fun channels(): List<Channel> {
        val categories = read(
            "SELECT cc.channel_id, cc.category_id FROM channel_category cc JOIN channel ch ON ch.id = cc.channel_id WHERE ch.playlist_id = ?",
            playlistId,
        ) { it.getLong(0) to it.getInt(1) }.groupBy({ it.first }, { it.second })
        return read(
            "SELECT id, ext_id, name, num, logo_url, archive_days, is_radio, url FROM channel WHERE playlist_id = ? ORDER BY num IS NULL, num, id",
            playlistId,
        ) { Channel(it.getLong(0), it.getLong(1), it.getString(2), it.intOrNull(3), it.text(4), it.getInt(5), it.getInt(6) == 1, categories[it.getLong(0)].orEmpty(), it.text(7)) }
    }

    // ── The user's data (G1-6): keyed by the provider's ids, so it outlives a title that leaves the list ──

    override suspend fun saveProgress(titleId: Long, episodeId: Long?, positionSecs: Int, durationSecs: Int?) = write {
        // A movie's progress is season and episode 0.
        val (season, number) = episodeId?.let { id ->
            longs("SELECT season, number FROM episode WHERE id = ? AND title_id = ?", id, titleId).let { it[0].toInt() to it[1].toInt() }
        } ?: (0 to 0)
        it.execSQL(
            "INSERT OR REPLACE INTO progress SELECT playlist_id, kind, ext_id, ?, ?, ?, ?, ? FROM title WHERE id = ?",
            arrayOf<Any?>(season, number, positionSecs, durationSecs, System.currentTimeMillis(), titleId),
        )
    }

    override suspend fun progress(title: Title): List<Progress> = read(
        "SELECT t.id, g.season, g.episode, g.position_secs, g.duration_secs FROM progress g $PROGRESS_TITLE WHERE $CARD_OF_T = CAST(? AS INTEGER) ORDER BY g.updated_at DESC",
        title.groupId ?: title.id,
    ) { progressOf(it, 0) }

    /** Forgets the positions saved on these copies; pass every copy's (`progress(title)`'s ids) to clear a card. */
    override suspend fun clearProgress(titleIds: Collection<Long>) {
        if (titleIds.isEmpty()) return
        write {
            it.execSQL(
                "DELETE FROM progress WHERE EXISTS (SELECT 1 FROM title t WHERE t.id IN (${titleIds.joinToString(",")}) AND " +
                    "t.playlist_id = progress.playlist_id AND t.kind = progress.kind AND t.ext_id = progress.title_ext_id)",
            )
        }
    }

    override suspend fun continueWatching(): List<ContinueItem> {
        val rows = read(
            "SELECT t.id, g.season, g.episode, g.position_secs, g.duration_secs, $CARD_OF_T FROM progress g $PROGRESS_TITLE " +
                "WHERE g.playlist_id = ? ORDER BY g.updated_at DESC LIMIT $CONTINUE_ROWS",
            playlistId,
        ) { it.getLong(5) to progressOf(it, 0) }
        if (rows.isEmpty()) return emptyList()
        val cards = titles("WHERE t.id IN (${rows.map { it.first }.distinct().joinToString(",")})").associateBy { it.id }
        // One card per title, from its newest row; a finished movie leaves the row, a series stays for its next episode.
        return rows.mapNotNull { (card, p) -> cards[card]?.let { ContinueItem(it, p) } }
            .distinctBy { it.title.id }
            .filterNot { !it.progress.isEpisode && it.progress.finished }
            .take(CONTINUE_CARDS)
    }

    // "Watch it again" without WTW: cards finished, last first; a series when its last stored episode is.
    override suspend fun finishedTitles(limit: Int, kind: Kind?): List<Title> {
        val done = read(
            "SELECT $CARD_OF_T, MAX(g.updated_at) FROM progress g $PROGRESS_TITLE WHERE g.playlist_id = ?${if (kind != null) " AND g.kind = ?" else ""} " +
                "AND g.duration_secs > 0 AND g.position_secs >= g.duration_secs * $FINISHED_AT AND NOT EXISTS (SELECT 1 FROM episode e " +
                "WHERE e.title_id = t.id AND (e.season > g.season OR (e.season = g.season AND e.number > g.episode))) " +
                "GROUP BY 1 ORDER BY 2 DESC LIMIT $limit",
            *listOfNotNull<Any>(playlistId, kind?.db).toTypedArray(),
        ) { it.getLong(0) }
        if (done.isEmpty()) return emptyList()
        val cards = titles("WHERE t.id IN (${done.joinToString(",")})").associateBy { it.id }
        return done.mapNotNull { cards[it] }
    }

    override suspend fun favoriteChannels(): Set<Long> = read(
        "SELECT ch.id FROM favorite_channel f JOIN channel ch ON ch.playlist_id = f.playlist_id AND ch.ext_id = f.channel_ext_id WHERE f.playlist_id = ?",
        playlistId,
    ) { it.getLong(0) }.toSet()

    override suspend fun setFavorite(channelId: Long, favorite: Boolean) = channelMark("favorite_channel", channelId, favorite)

    override suspend fun marks(title: Title): Marks = Marks(
        rating = null,
        // By the card's group: an entry made while another copy was the card counts too.
        onWatchlist = read("SELECT 1 FROM watchlist w $WATCHLIST_TITLE WHERE $CARD_OF_T = CAST(? AS INTEGER)", title.cardId) { true }.isNotEmpty(),
    )

    override suspend fun setWatchlist(title: Title, on: Boolean) {
        write {
            if (on) {
                it.execSQL("INSERT OR IGNORE INTO watchlist SELECT playlist_id, kind, ext_id, ? FROM title WHERE id = ?", arrayOf<Any?>(System.currentTimeMillis(), title.cardId))
            } else {
                it.execSQL(
                    "DELETE FROM watchlist WHERE EXISTS (SELECT 1 FROM title t WHERE $CARD_OF_T = CAST(? AS INTEGER) AND t.playlist_id = watchlist.playlist_id " +
                        "AND t.kind = watchlist.kind AND t.ext_id = watchlist.title_ext_id)",
                    arrayOf<Any?>(title.cardId),
                )
            }
        }
        watchlistVersion++
    }

    // A title the provider dropped is left out, as on the server; its entry comes back with it. An entry made on a copy
    // that is no longer the card shows as its card.
    override suspend fun watchlist(): List<Title> {
        val cards = read("SELECT $CARD_OF_T FROM watchlist w $WATCHLIST_TITLE WHERE w.playlist_id = ? ORDER BY w.added_at DESC", playlistId) { it.getLong(0) }.distinct()
        if (cards.isEmpty()) return emptyList()
        val byId = titles("WHERE t.id IN (${cards.joinToString(",")})").associateBy { it.id }
        return cards.mapNotNull { byId[it] }
    }

    override suspend fun liveFilters(): LiveFilters = LiveFilters(
        hiddenChannels = read(
            "SELECT ch.id FROM hidden_channel h JOIN channel ch ON ch.playlist_id = h.playlist_id AND ch.ext_id = h.channel_ext_id WHERE h.playlist_id = ?",
            playlistId,
        ) { it.getLong(0) }.toSet(),
        hiddenGroups = read(
            "SELECT c.id FROM hidden_category h JOIN category c ON c.playlist_id = h.playlist_id AND c.kind = h.kind AND c.ext_id = h.category_ext_id " +
                "WHERE h.playlist_id = ? AND h.kind = 'live'",
            playlistId,
        ) { it.getInt(0) }.toSet(),
        showRadio = read("SELECT value FROM setting WHERE key = ?", SHOW_RADIO) { it.getString(0) }.firstOrNull() != "false",
    )

    override suspend fun setChannelHidden(channelId: Long, hidden: Boolean) = channelMark("hidden_channel", channelId, hidden)

    override suspend fun setGroupHidden(categoryId: Int, hidden: Boolean) = hide(categoryId, hidden, "kind = 'live'")

    /** A category hidden by its provider id, so it stays hidden across refreshes. `kinds`: which kinds this call may hide. */
    private suspend fun hide(categoryId: Int, hidden: Boolean, kinds: String) = write {
        if (hidden) {
            it.execSQL("INSERT OR IGNORE INTO hidden_category SELECT playlist_id, kind, ext_id FROM category WHERE id = ? AND $kinds", arrayOf<Any?>(categoryId))
        } else {
            it.execSQL(
                "DELETE FROM hidden_category WHERE EXISTS (SELECT 1 FROM category c WHERE c.id = ? AND c.playlist_id = hidden_category.playlist_id " +
                    "AND c.kind = hidden_category.kind AND c.ext_id = hidden_category.category_ext_id)",
                arrayOf<Any?>(categoryId),
            )
        }
    }

    override suspend fun setShowRadio(show: Boolean) = write {
        it.execSQL("INSERT OR REPLACE INTO setting (key, value) VALUES (?, ?)", arrayOf<Any?>(SHOW_RADIO, show.toString()))
    }

    override var watchlistVersion by mutableIntStateOf(0)
        private set

    private suspend fun channelMark(table: String, channelId: Long, on: Boolean) = write {
        if (on) {
            it.execSQL("INSERT OR IGNORE INTO $table SELECT playlist_id, ext_id FROM channel WHERE id = ?", arrayOf<Any?>(channelId))
        } else {
            it.execSQL(
                "DELETE FROM $table WHERE EXISTS (SELECT 1 FROM channel ch WHERE ch.id = ? AND ch.playlist_id = $table.playlist_id AND ch.ext_id = $table.channel_ext_id)",
                arrayOf<Any?>(channelId),
            )
        }
    }

    // ── What needs WTW: hidden in Goal 1 (G1-10), by TMDB key in Goal 2 ──

    override suspend fun topPicks(limit: Int): List<Title> = emptyList()
    override suspend fun topPicksPage(kind: Kind?, offset: Int, limit: Int): List<Title> = emptyList()
    override suspend fun newForYou(limit: Int): List<Title> = emptyList()
    override suspend fun alsoLiked(title: Title, limit: Int): List<Title> = emptyList()
    override suspend fun watchAgain(limit: Int, kind: Kind?): List<Title> = emptyList()
    override suspend fun refreshRanking(wtwToken: String): Boolean = false
    override suspend fun wtwScores(wtwToken: String, ids: List<Long>): Map<Long, Int?> = emptyMap()
    override suspend fun setRating(title: Title, rating: Rating?) = Unit
    override var ratingsVersion by mutableIntStateOf(0)
        private set

    // ── Reads ──

    /** Cards of a kind, in a provider category (any copy in it) or a TMDB genre, or all. */
    private suspend fun cards(kind: Kind, category: Int?, genre: Boolean, order: String, offset: Int, limit: Int): List<Title> {
        val filter = when {
            category == null -> ""
            genre -> " AND (',' || tm.genre_ids || ',') LIKE ?"
            else -> " AND t.group_id IN (SELECT c.group_id FROM title_category tc JOIN title c ON c.id = tc.title_id WHERE tc.category_id = ?)"
        }
        val args = listOfNotNull<Any>(playlistId, kind.db, category?.let { if (genre) "%,$it,%" else it }).toTypedArray()
        return titles("WHERE $CARD AND t.kind = ?$filter ORDER BY $order LIMIT $limit OFFSET $offset", *args)
    }

    private suspend fun titles(where: String, vararg args: Any): List<Title> = read("SELECT $TITLE FROM title t $TMDB $where", *args, map = ::title)

    private suspend fun write(block: (android.database.sqlite.SQLiteDatabase) -> Unit) = withContext(Dispatchers.IO) { block(db.writableDatabase) }

    /** The longs of the first row of `sql`. */
    private fun longs(sql: String, vararg args: Any): List<Long> =
        db.readableDatabase.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c -> if (c.moveToFirst()) List(c.columnCount) { c.getLong(it) } else error("not found") }

    // Arguments are bound as text: fine against INTEGER columns, which convert them; not against an expression.
    private suspend fun <T> read(sql: String, vararg args: Any, map: (Cursor) -> T): List<T> = withContext(Dispatchers.IO) {
        db.readableDatabase.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c -> buildList { while (c.moveToNext()) add(map(c)) } }
    }

    private companion object {
        /** A card of this playlist: the bound playlist id comes first. */
        const val CARD = "t.playlist_id = ? AND t.id = t.group_id"
        const val TMDB = "LEFT JOIN tmdb_title tm ON tm.kind = t.kind AND tm.tmdb_id = t.tmdb_id"
        const val TITLE = "t.id, t.ext_id, t.container_ext, t.kind, t.name, tm.name_en, tm.name_he, COALESCE(t.year, tm.year), t.plot, " +
            "tm.overview_en, tm.overview_he, tm.genre_ids, tm.certification, tm.backdrop, tm.poster, t.backdrop_url, t.poster_url, " +
            "COALESCE(tm.runtime_min, t.runtime_min), t.director, t.cast_names, tm.rating, tm.original_language, t.group_id"
        const val PEOPLE_LIMIT = 20
        /** The title a user-data row is about, by the provider's ids: none when the provider dropped it. */
        const val PROGRESS_TITLE = "JOIN title t ON t.playlist_id = g.playlist_id AND t.kind = g.kind AND t.ext_id = g.title_ext_id"
        const val WATCHLIST_TITLE = "JOIN title t ON t.playlist_id = w.playlist_id AND t.kind = w.kind AND t.ext_id = w.title_ext_id"
        const val SHOW_RADIO = "show_radio"
        /** A title row's card: its group, or itself before the first regroup. */
        const val CARD_OF_T = "COALESCE(t.group_id, t.id)"
        /** Rows read for Continue watching (a series has one per episode watched), and the cards it shows. */
        const val CONTINUE_ROWS = 200
        const val CONTINUE_CARDS = 20

        /** A progress row from `c` at column `i`: title id, season, episode (0 and 0 for a movie), position, duration. */
        fun progressOf(c: Cursor, i: Int): Progress {
            val season = c.getInt(i + 1)
            val number = c.getInt(i + 2)
            val episode = season != 0 || number != 0
            return Progress(c.getLong(i), season.takeIf { episode }, number.takeIf { episode }, c.getInt(i + 3), c.intOrNull(i + 4))
        }

        fun title(c: Cursor) = Title(
            id = c.getLong(0),
            extId = c.getLong(1),
            containerExt = c.text(2),
            kind = kindOf(c.getString(3)),
            name = c.getString(4),
            nameEn = c.text(5),
            nameHe = c.text(6),
            year = c.intOrNull(7),
            plot = c.text(8),
            overviewEn = c.text(9),
            overviewHe = c.text(10),
            genreIds = genreIds(c.text(11)),
            certification = c.text(12),
            tmdbBackdrop = c.text(13),
            tmdbPoster = c.text(14),
            providerBackdrop = c.text(15),
            providerPoster = c.text(16),
            runtimeMin = c.intOrNull(17),
            director = c.text(18),
            castNames = c.text(19),
            tmdbRating = if (c.isNull(20)) null else c.getDouble(20),
            originalLanguage = c.text(21),
            groupId = if (c.isNull(22)) null else c.getLong(22),
        )

        fun kindOf(db: String): Kind = Kind.entries.first { it.db == db }

        /** TMDB genre ids as stored: "18,80". */
        fun genreIds(text: String?): List<Int> = text?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()

        fun Cursor.text(i: Int): String? = if (isNull(i)) null else getString(i).takeIf { it.isNotBlank() }

        fun Cursor.intOrNull(i: Int): Int? = if (isNull(i)) null else getInt(i)
    }
}
