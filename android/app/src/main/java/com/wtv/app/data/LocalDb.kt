package com.wtv.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement

/**
 * The TV's own database for WTV-public (G1-1): the user's playlists, each one's catalog as the provider lists it, the
 * TMDB data matched to its titles, and the user's data. Platform SQLite, no library.
 *
 * Provider rows are keyed by playlist and the provider's own id, so a refresh keeps each row's local id. The user's
 * data is keyed by the provider's ids, not the local ones, so it outlives a title that leaves the list and comes back.
 * TMDB rows are keyed by TMDB id and shared by every copy of a title.
 *
 * SQLite on Android 8 (the app's minimum) is 3.18, without `ON CONFLICT DO UPDATE`: an upsert is an update, then an
 * insert when it changed nothing.
 */
class LocalDb(context: Context, name: String? = NAME) : SQLiteOpenHelper(context, name, null, VERSION) {
    // A refresh writes for seconds (6–8 s for 20,000 titles on the streamer): the screens read meanwhile.
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) = SCHEMA.forEach(db::execSQL)

    // Version 1 is not released: the app opens no LocalDb before G1-8, so no device has the file, and its tables may
    // still change until G1-11 ships them. From then on a change bumps VERSION and adds its migration here.
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** Adds a playlist. `login` is the provider login sealed by the keystore, never in clear: nothing here checks it. */
    fun addPlaylist(kind: PlaylistKind, name: String, login: String, now: Long = System.currentTimeMillis()): Long =
        writableDatabase.insertOrThrow(
            "playlist",
            null,
            ContentValues().apply {
                put("kind", kind.db)
                put("name", name)
                put("login", login)
                put("added_at", now)
            },
        )

    /** The saved playlists, oldest first. */
    fun playlists(): List<SavedPlaylist> = readableDatabase.rawQuery("SELECT id, kind, name FROM playlist ORDER BY id", null).use { c ->
        buildList { while (c.moveToNext()) add(SavedPlaylist(c.getLong(0), PlaylistKind.entries.first { it.db == c.getString(1) }, c.getString(2))) }
    }

    /** A playlist's sealed login, as [addPlaylist] stored it; null when there is no such playlist. */
    fun sealedLogin(playlistId: Long): String? =
        readableDatabase.rawQuery("SELECT login FROM playlist WHERE id = ?", arrayOf(playlistId.toString())).use { if (it.moveToFirst()) it.getString(0) else null }

    fun setting(key: String): String? =
        readableDatabase.rawQuery("SELECT value FROM setting WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }

    fun setSetting(key: String, value: String?) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO setting (key, value) VALUES (?, ?)", arrayOf<Any?>(key, value))
    }

    /** Deletes a playlist, and with it its catalog and the user's data for it. TMDB rows stay: they are shared. */
    fun deletePlaylist(id: Long) {
        writableDatabase.delete("playlist", "id = ?", arrayOf(id.toString()))
    }

    /**
     * Writes a playlist's lists as the provider gave them now, in one transaction. Rows the provider still lists keep
     * their local id; rows it no longer lists go, with their links and episodes. TMDB matches of a kept title stay; a
     * title that leaves loses its match (the shared TMDB rows stay) and is matched again if it comes back. The user's
     * data stays either way: it is keyed by the provider's ids.
     */
    fun refresh(
        playlistId: Long,
        categories: List<ProviderCategory>,
        titles: List<ProviderTitle>,
        channels: List<ProviderChannel>,
        now: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val run = db.longQuery("SELECT refresh_run + 1 FROM playlist WHERE id = ?", playlistId)
                ?: error("no playlist $playlistId")
            upsertCategories(db, playlistId, categories, run)
            db.execSQL("DELETE FROM category WHERE playlist_id = ? AND refresh_run <> ?", arrayOf(playlistId, run))
            val categoryIds = db.rawQuery("SELECT kind, ext_id, id FROM category WHERE playlist_id = ?", arrayOf(playlistId.toString())).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0) to c.getLong(1), c.getLong(2)) }
            }
            upsertTitles(db, playlistId, titles, categoryIds, run)
            upsertChannels(db, playlistId, channels, categoryIds, run)
            for (table in listOf("title", "channel")) {
                db.execSQL("DELETE FROM $table WHERE playlist_id = ? AND refresh_run <> ?", arrayOf(playlistId, run))
            }
            db.execSQL("UPDATE playlist SET refresh_run = ?, refreshed_at = ? WHERE id = ?", arrayOf(run, now, playlistId))
            regroup(db, playlistId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Recomputes the cards (#56, as the server's `refresh_title_groups`): copies of a title share its TMDB id, and the
     * lowest id of them is the card; a title without one is its own card. Run after a refresh and after matches: a
     * title written any other way shows nowhere until it runs (the screens read cards only).
     */
    fun regroup(playlistId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            regroup(db, playlistId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun regroup(db: SQLiteDatabase, playlistId: Long) {
        db.execSQL(
            "UPDATE title SET group_id = CASE WHEN tmdb_id IS NULL THEN id ELSE (SELECT MIN(c.id) FROM title c WHERE " +
                "c.playlist_id = title.playlist_id AND c.kind = title.kind AND c.tmdb_id = title.tmdb_id) END WHERE playlist_id = ?",
            arrayOf(playlistId),
        )
        db.execSQL(
            "UPDATE title SET group_added_at = (SELECT MAX(c.added_at) FROM title c WHERE c.group_id = title.group_id) WHERE playlist_id = ?",
            arrayOf(playlistId),
        )
    }

    /** When the playlist's lists were last written; null before the first refresh. */
    fun refreshedAt(playlistId: Long): Long? = readableDatabase.longQuery("SELECT refreshed_at FROM playlist WHERE id = ?", playlistId)

    /** A movie's details from its page: they fill what the list left empty, and a refresh keeps them. */
    fun setMovieInfo(titleId: Long, info: MovieInfo) {
        writableDatabase.execSQL(
            "UPDATE title SET provider_tmdb_id = COALESCE(provider_tmdb_id, ?), backdrop_url = COALESCE(backdrop_url, ?), " +
                "runtime_min = COALESCE(runtime_min, ?) WHERE id = ?",
            arrayOf<Any?>(info.tmdbId, info.backdropUrl, info.durationSecs?.let { (it + 30) / 60 }, titleId),
        )
    }

    /**
     * Titles to send to the match function (G1-5), newest first: never asked, or asked long enough ago that the
     * answer may have changed ([MATCHED_AGAIN_MS] for a match, [UNMATCHED_AGAIN_MS] for none). A series carries its
     * episodes per season when they are stored here (an M3U lists them; an Xtream series' page stores them).
     */
    fun pendingMatches(playlistId: Long, now: Long = System.currentTimeMillis()): List<PendingMatch> = readableDatabase.rawQuery(
        "SELECT t.id, t.kind, t.ext_id, t.name, t.year, t.provider_tmdb_id, t.cast_names, t.runtime_min, " +
            "(SELECT group_concat(season || ':' || n) FROM (SELECT season, COUNT(*) AS n FROM episode WHERE title_id = t.id GROUP BY season)) " +
            "FROM title t WHERE t.playlist_id = ? AND (t.match_tried_at IS NULL OR t.match_tried_at < CASE WHEN t.tmdb_id IS NULL THEN ? ELSE ? END) " +
            "ORDER BY t.added_at DESC, t.id DESC",
        arrayOf(playlistId.toString(), (now - UNMATCHED_AGAIN_MS).toString(), (now - MATCHED_AGAIN_MS).toString()),
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(
                    PendingMatch(
                        id = c.getLong(0),
                        kind = if (c.getString(1) == Kind.Movie.db) Kind.Movie else Kind.Series,
                        extId = c.getLong(2),
                        name = c.getString(3),
                        year = c.intOrNull(4),
                        tmdbId = if (c.isNull(5)) null else c.getLong(5),
                        castNames = c.getString(6),
                        runtimeMin = c.intOrNull(7),
                        episodeCounts = c.getString(8)?.split(',')?.associate { e -> e.substringBefore(':').toInt() to e.substringAfter(':').toInt() }.orEmpty(),
                    ),
                )
            }
        }
    }

    /**
     * Writes the match function's answers in one transaction: each title's TMDB id and the time it was asked, and the
     * TMDB rows, people and credits of the ones found. No match keeps a match found before: asked again, the function
     * may fail to find a title it found once (a provider's seasons change), and the card would fall apart. Run [regroup] after: copies that now
     * share a TMDB id become one card.
     */
    fun saveMatches(answers: List<Pair<Long, TmdbMatch?>>, genres: List<TmdbGenre>, now: Long = System.currentTimeMillis()) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val genre = db.compileStatement("INSERT OR REPLACE INTO tmdb_genre (kind, id, name_en, name_he) VALUES (?, ?, ?, ?)")
            for (g in genres) {
                genre.clearBindings()
                genre.bindString(1, g.kind.db)
                genre.bindLong(2, g.id.toLong())
                genre.bindString(3, g.nameEn)
                genre.text(4, g.nameHe)
                genre.executeInsert()
            }
            val tmdb = db.compileStatement(
                "INSERT OR REPLACE INTO tmdb_title (kind, tmdb_id, name_en, name_he, overview_en, overview_he, year, genre_ids, " +
                    "certification, poster, backdrop, rating, original_language, runtime_min, fetched_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            )
            val personUpdate = db.compileStatement("UPDATE person SET name = ?, profile = ? WHERE id = ?")
            val personInsert = db.compileStatement("INSERT INTO person (name, profile, id) VALUES (?, ?, ?)")
            val credit = db.compileStatement(
                "INSERT OR IGNORE INTO credit (kind, tmdb_id, person_id, role, character, position) VALUES (?, ?, ?, ?, ?, ?)",
            )
            val title = db.compileStatement("UPDATE title SET tmdb_id = COALESCE(?, tmdb_id), match_tried_at = ? WHERE id = ?")
            val written = HashSet<Pair<Kind, Long>>()
            for ((titleId, m) in answers) {
                title.clearBindings()
                title.long(1, m?.tmdbId)
                title.bindLong(2, now)
                title.bindLong(3, titleId)
                title.executeUpdateDelete()
                // Copies in one batch share a TMDB title: written once.
                if (m == null || !written.add(m.kind to m.tmdbId)) continue
                tmdb.clearBindings()
                tmdb.bindString(1, m.kind.db)
                tmdb.bindLong(2, m.tmdbId)
                tmdb.text(3, m.nameEn)
                tmdb.text(4, m.nameHe)
                tmdb.text(5, m.overviewEn)
                tmdb.text(6, m.overviewHe)
                tmdb.long(7, m.year?.toLong())
                tmdb.text(8, m.genreIds.joinToString(",").ifEmpty { null })
                tmdb.text(9, m.certification)
                tmdb.text(10, m.poster)
                tmdb.text(11, m.backdrop)
                if (m.rating == null) tmdb.bindNull(12) else tmdb.bindDouble(12, m.rating)
                tmdb.text(13, m.originalLanguage)
                tmdb.long(14, m.runtimeMin?.toLong())
                tmdb.bindLong(15, now)
                tmdb.executeInsert()
                db.execSQL("DELETE FROM credit WHERE kind = ? AND tmdb_id = ?", arrayOf<Any>(m.kind.db, m.tmdbId))
                m.credits.forEachIndexed { position, p ->
                    for (s in listOf(personUpdate, personInsert)) {
                        s.clearBindings()
                        s.bindString(1, p.name)
                        s.text(2, p.profile)
                        s.bindLong(3, p.id)
                    }
                    if (personUpdate.executeUpdateDelete() == 0) personInsert.executeInsert()
                    credit.clearBindings()
                    credit.bindString(1, m.kind.db)
                    credit.bindLong(2, m.tmdbId)
                    credit.bindLong(3, p.id)
                    credit.bindString(4, p.role)
                    credit.text(5, p.character)
                    credit.bindLong(6, position.toLong())
                    credit.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Writes an M3U playlist (G1-7): its lists as [refresh] does, then each series' episodes, which the M3U lists too. */
    fun refreshM3u(playlistId: Long, m3u: M3uPlaylist, now: Long = System.currentTimeMillis()) {
        // One transaction: the two steps' own ones nest in it.
        val db = writableDatabase
        db.beginTransaction()
        try {
            refresh(playlistId, m3u.categories, m3u.titles, m3u.channels, now)
            val ids = db.rawQuery("SELECT ext_id, id FROM title WHERE playlist_id = ? AND kind = 'series'", arrayOf(playlistId.toString())).use { c ->
                buildMap { while (c.moveToNext()) put(c.getLong(0), c.getLong(1)) }
            }
            for ((series, episodes) in m3u.episodes) ids[series]?.let { replaceEpisodes(it, episodes) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Writes a series' episodes as the provider gave them when its page opened; the rest of its episodes go. */
    fun replaceEpisodes(titleId: Long, episodes: List<ProviderEpisode>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val keep = episodes.map { it.extId }.toSet()
            val stale = db.rawQuery("SELECT ext_id FROM episode WHERE title_id = ?", arrayOf(titleId.toString())).use { c ->
                buildList { while (c.moveToNext()) c.getLong(0).takeIf { it !in keep }?.let(::add) }
            }
            stale.forEach { db.execSQL("DELETE FROM episode WHERE title_id = ? AND ext_id = ?", arrayOf(titleId, it)) }
            val update = db.compileStatement(
                "UPDATE episode SET season = ?, number = ?, name = ?, plot = ?, duration_secs = ?, image_url = ?, " +
                    "container_ext = ?, added_at = ?, url = ? WHERE title_id = ? AND ext_id = ?",
            )
            val insert = db.compileStatement(
                "INSERT INTO episode (season, number, name, plot, duration_secs, image_url, container_ext, added_at, url, " +
                    "title_id, ext_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            )
            for (e in episodes) {
                for (s in listOf(update, insert)) {
                    s.clearBindings()
                    s.bindLong(1, e.season.toLong())
                    s.bindLong(2, e.number.toLong())
                    s.text(3, e.name)
                    s.text(4, e.plot)
                    s.long(5, e.durationSecs?.toLong())
                    s.text(6, e.imageUrl)
                    s.text(7, e.containerExt)
                    s.long(8, e.addedAt)
                    s.text(9, e.url)
                    s.bindLong(10, titleId)
                    s.bindLong(11, e.extId)
                }
                if (update.executeUpdateDelete() == 0) insert.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun upsertCategories(db: SQLiteDatabase, playlistId: Long, categories: List<ProviderCategory>, run: Long) {
        val update = db.compileStatement(
            "UPDATE category SET name = ?, position = ?, refresh_run = ? WHERE playlist_id = ? AND kind = ? AND ext_id = ?",
        )
        val insert = db.compileStatement(
            "INSERT INTO category (name, position, refresh_run, playlist_id, kind, ext_id) VALUES (?, ?, ?, ?, ?, ?)",
        )
        for (c in categories) {
            for (s in listOf(update, insert)) {
                s.clearBindings()
                s.bindString(1, c.name)
                s.bindLong(2, c.position.toLong())
                s.bindLong(3, run)
                s.bindLong(4, playlistId)
                s.bindString(5, c.kind.db)
                s.bindLong(6, c.extId)
            }
            if (update.executeUpdateDelete() == 0) insert.executeInsert()
        }
    }

    private fun upsertTitles(db: SQLiteDatabase, playlistId: Long, titles: List<ProviderTitle>, categoryIds: Map<Pair<String, Long>, Long>, run: Long) {
        val columns = listOf(
            "name", "year", "plot", "genres", "cast_names", "director", "rating", "poster_url", "backdrop_url", "trailer",
            "runtime_min", "container_ext", "provider_tmdb_id", "added_at", "refresh_run", "url",
        )
        val known = db.rawQuery("SELECT kind, ext_id, id FROM title WHERE playlist_id = ?", arrayOf(playlistId.toString())).use { c ->
            HashMap<Pair<String, Long>, Long>().apply { while (c.moveToNext()) put(c.getString(0) to c.getLong(1), c.getLong(2)) }
        }
        // What a title's details added (G1-2: `setMovieInfo`) stays when the list has nothing for it. So a value the
        // provider removes from both is kept here: an old backdrop or TMDB id outlives it.
        val kept = setOf("backdrop_url", "runtime_min", "provider_tmdb_id")
        val update = db.compileStatement(
            "UPDATE title SET ${columns.joinToString { if (it in kept) "$it = COALESCE(?, $it)" else "$it = ?" }} WHERE id = ?",
        )
        val insert = db.compileStatement(
            "INSERT INTO title (${columns.joinToString()}, playlist_id, kind, ext_id) VALUES (${List(columns.size + 3) { "?" }.joinToString()})",
        )
        db.execSQL("DELETE FROM title_category WHERE title_id IN (SELECT id FROM title WHERE playlist_id = ?)", arrayOf(playlistId))
        val link = db.compileStatement("INSERT OR IGNORE INTO title_category (title_id, category_id) VALUES (?, ?)")
        for (t in titles) {
            val existing = known[t.kind.db to t.extId]
            val s = if (existing == null) insert else update
            s.clearBindings()
            s.bindString(1, t.name)
            s.long(2, t.year?.toLong())
            s.text(3, t.plot)
            s.text(4, t.genres)
            s.text(5, t.castNames)
            s.text(6, t.director)
            if (t.rating == null) s.bindNull(7) else s.bindDouble(7, t.rating)
            s.text(8, t.posterUrl)
            s.text(9, t.backdropUrl)
            s.text(10, t.trailer)
            s.long(11, t.runtimeMin?.toLong())
            s.text(12, t.containerExt)
            s.long(13, t.tmdbId)
            s.long(14, t.addedAt)
            s.bindLong(15, run)
            s.text(16, t.url)
            if (existing == null) {
                s.bindLong(17, playlistId)
                s.bindString(18, t.kind.db)
                s.bindLong(19, t.extId)
            } else {
                s.bindLong(17, existing)
            }
            // A title listed twice (in two categories, by some providers) is one row: the second is an update.
            val titleId = existing ?: insert.executeInsert().also { known[t.kind.db to t.extId] = it }
            if (existing != null) update.executeUpdateDelete()
            for (ext in t.categoryIds) {
                val categoryId = categoryIds[t.kind.db to ext] ?: continue
                link.bindLong(1, titleId)
                link.bindLong(2, categoryId)
                link.executeInsert()
            }
        }
    }

    private fun upsertChannels(db: SQLiteDatabase, playlistId: Long, channels: List<ProviderChannel>, categoryIds: Map<Pair<String, Long>, Long>, run: Long) {
        val update = db.compileStatement(
            "UPDATE channel SET name = ?, num = ?, logo_url = ?, epg_channel_id = ?, archive_days = ?, is_radio = ?, " +
                "position = ?, refresh_run = ?, url = ? WHERE playlist_id = ? AND ext_id = ?",
        )
        val insert = db.compileStatement(
            "INSERT INTO channel (name, num, logo_url, epg_channel_id, archive_days, is_radio, position, refresh_run, url, " +
                "playlist_id, ext_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        val id = db.compileStatement("SELECT id FROM channel WHERE playlist_id = ? AND ext_id = ?")
        db.execSQL("DELETE FROM channel_category WHERE channel_id IN (SELECT id FROM channel WHERE playlist_id = ?)", arrayOf(playlistId))
        val link = db.compileStatement("INSERT OR IGNORE INTO channel_category (channel_id, category_id) VALUES (?, ?)")
        channels.forEachIndexed { position, ch ->
            for (s in listOf(update, insert)) {
                s.clearBindings()
                s.bindString(1, ch.name)
                s.long(2, ch.num?.toLong())
                s.text(3, ch.logoUrl)
                s.text(4, ch.epgChannelId)
                s.bindLong(5, ch.archiveDays.toLong())
                s.bindLong(6, if (ch.isRadio) 1 else 0)
                s.bindLong(7, position.toLong())
                s.bindLong(8, run)
                s.text(9, ch.url)
                s.bindLong(10, playlistId)
                s.bindLong(11, ch.extId)
            }
            val channelId = if (update.executeUpdateDelete() == 0) {
                insert.executeInsert()
            } else {
                id.clearBindings()
                id.bindLong(1, playlistId)
                id.bindLong(2, ch.extId)
                id.simpleQueryForLong()
            }
            for (ext in ch.categoryIds) {
                val categoryId = categoryIds[CategoryKind.Live.db to ext] ?: continue
                link.bindLong(1, channelId)
                link.bindLong(2, categoryId)
                link.executeInsert()
            }
        }
    }

    companion object {
        const val NAME = "wtv-local.db"
        const val VERSION = 1

        /** A title matched is asked again after this: TMDB's text, images and cast change (the server reads them again after 30 days). */
        const val MATCHED_AGAIN_MS = 30 * 24 * 60 * 60 * 1000L

        /** A title with no match is asked again after this: TMDB may add it (the server searches again after 14 days). */
        const val UNMATCHED_AGAIN_MS = 14 * 24 * 60 * 60 * 1000L

        /** Version 1 of the tables. Every provider row goes with its playlist; TMDB rows are shared and stay. */
        internal val SCHEMA = listOf(
            // A login sealed by the keystore (ProviderLogin's cipher). `refresh_run` counts refreshes: a row not seen in
            // the latest one is gone from the provider.
            """CREATE TABLE playlist (
                id INTEGER PRIMARY KEY,
                kind TEXT NOT NULL CHECK (kind IN ('xtream', 'm3u')),
                name TEXT NOT NULL,
                login TEXT NOT NULL,
                added_at INTEGER NOT NULL,
                refreshed_at INTEGER,
                refresh_run INTEGER NOT NULL DEFAULT 0
            )""",
            """CREATE TABLE category (
                id INTEGER PRIMARY KEY,
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series', 'live')),
                ext_id INTEGER NOT NULL,
                name TEXT NOT NULL,
                position INTEGER NOT NULL,
                refresh_run INTEGER NOT NULL,
                UNIQUE (playlist_id, kind, ext_id)
            )""",
            // The provider's text and images, as listed; `tmdb_id` and `match_tried_at` are set by the match (G1-5).
            """CREATE TABLE title (
                id INTEGER PRIMARY KEY,
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series')),
                ext_id INTEGER NOT NULL,
                name TEXT NOT NULL,
                year INTEGER,
                plot TEXT,
                genres TEXT,
                cast_names TEXT,
                director TEXT,
                rating REAL,
                poster_url TEXT,
                backdrop_url TEXT,
                trailer TEXT,
                runtime_min INTEGER,
                container_ext TEXT,
                provider_tmdb_id INTEGER,
                added_at INTEGER,
                refresh_run INTEGER NOT NULL,
                tmdb_id INTEGER,
                match_tried_at INTEGER,
                -- The card of this title's copies (regroup), and the newest copy's added_at.
                group_id INTEGER,
                group_added_at INTEGER,
                -- An M3U entry's stream address.
                url TEXT,
                UNIQUE (playlist_id, kind, ext_id)
            )""",
            "CREATE INDEX title_added ON title (playlist_id, kind, added_at)",
            "CREATE INDEX title_tmdb ON title (kind, tmdb_id)",
            "CREATE INDEX title_group ON title (group_id)",
            "CREATE INDEX card_added ON title (playlist_id, kind, group_added_at) WHERE id = group_id",
            """CREATE TABLE title_category (
                title_id INTEGER NOT NULL REFERENCES title ON DELETE CASCADE,
                category_id INTEGER NOT NULL REFERENCES category ON DELETE CASCADE,
                PRIMARY KEY (title_id, category_id)
            )""",
            "CREATE INDEX title_category_by_category ON title_category (category_id)",
            """CREATE TABLE episode (
                id INTEGER PRIMARY KEY,
                title_id INTEGER NOT NULL REFERENCES title ON DELETE CASCADE,
                ext_id INTEGER NOT NULL,
                season INTEGER NOT NULL,
                number INTEGER NOT NULL,
                name TEXT,
                plot TEXT,
                duration_secs INTEGER,
                image_url TEXT,
                container_ext TEXT,
                added_at INTEGER,
                url TEXT,
                UNIQUE (title_id, ext_id)
            )""",
            """CREATE TABLE channel (
                id INTEGER PRIMARY KEY,
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                ext_id INTEGER NOT NULL,
                name TEXT NOT NULL,
                num INTEGER,
                logo_url TEXT,
                epg_channel_id TEXT,
                archive_days INTEGER NOT NULL,
                is_radio INTEGER NOT NULL,
                position INTEGER NOT NULL,
                refresh_run INTEGER NOT NULL,
                url TEXT,
                UNIQUE (playlist_id, ext_id)
            )""",
            """CREATE TABLE channel_category (
                channel_id INTEGER NOT NULL REFERENCES channel ON DELETE CASCADE,
                category_id INTEGER NOT NULL REFERENCES category ON DELETE CASCADE,
                PRIMARY KEY (channel_id, category_id)
            )""",
            // TMDB data from the match function (G1-4), one row per TMDB title, shared by its copies in every playlist.
            """CREATE TABLE tmdb_title (
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series')),
                tmdb_id INTEGER NOT NULL,
                name_en TEXT,
                name_he TEXT,
                overview_en TEXT,
                overview_he TEXT,
                year INTEGER,
                genre_ids TEXT,
                certification TEXT,
                poster TEXT,
                backdrop TEXT,
                rating REAL,
                original_language TEXT,
                runtime_min INTEGER,
                fetched_at INTEGER NOT NULL,
                PRIMARY KEY (kind, tmdb_id)
            )""",
            """CREATE TABLE tmdb_genre (
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series')),
                id INTEGER NOT NULL,
                name_en TEXT NOT NULL,
                name_he TEXT,
                PRIMARY KEY (kind, id)
            )""",
            """CREATE TABLE tmdb_episode (
                series_tmdb_id INTEGER NOT NULL,
                season INTEGER NOT NULL,
                number INTEGER NOT NULL,
                name_en TEXT,
                name_he TEXT,
                overview_en TEXT,
                overview_he TEXT,
                still TEXT,
                PRIMARY KEY (series_tmdb_id, season, number)
            )""",
            """CREATE TABLE person (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                profile TEXT
            )""",
            // Cast (role 'actor', in billing order) and crew of a TMDB title.
            """CREATE TABLE credit (
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series')),
                tmdb_id INTEGER NOT NULL,
                person_id INTEGER NOT NULL REFERENCES person,
                role TEXT NOT NULL CHECK (role IN ('actor', 'director', 'writer', 'creator')),
                character TEXT,
                position INTEGER NOT NULL,
                PRIMARY KEY (kind, tmdb_id, role, person_id)
            )""",
            "CREATE INDEX credit_by_person ON credit (person_id)",
            // The user's data, by the provider's ids. A movie's progress has season and episode 0.
            """CREATE TABLE progress (
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series')),
                title_ext_id INTEGER NOT NULL,
                season INTEGER NOT NULL,
                episode INTEGER NOT NULL,
                position_secs INTEGER NOT NULL,
                duration_secs INTEGER,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, kind, title_ext_id, season, episode)
            )""",
            "CREATE INDEX progress_newest ON progress (playlist_id, updated_at)",
            """CREATE TABLE watchlist (
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series')),
                title_ext_id INTEGER NOT NULL,
                added_at INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, kind, title_ext_id)
            )""",
            """CREATE TABLE favorite_channel (
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                channel_ext_id INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, channel_ext_id)
            )""",
            """CREATE TABLE hidden_channel (
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                channel_ext_id INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, channel_ext_id)
            )""",
            // A hidden live group, or with kind 'movie' or 'series' a hidden category (G1-8).
            """CREATE TABLE hidden_category (
                playlist_id INTEGER NOT NULL REFERENCES playlist ON DELETE CASCADE,
                kind TEXT NOT NULL CHECK (kind IN ('movie', 'series', 'live')),
                category_ext_id INTEGER NOT NULL,
                PRIMARY KEY (playlist_id, kind, category_ext_id)
            )""",
            // App-wide choices: the active playlist, the radio switch. An active playlist that was deleted is the
            // caller's to replace (G1-8).
            """CREATE TABLE setting (
                key TEXT PRIMARY KEY,
                value TEXT
            )""",
        )
    }
}

enum class PlaylistKind(val db: String) { Xtream("xtream"), M3u("m3u") }

data class SavedPlaylist(val id: Long, val kind: PlaylistKind, val name: String)

enum class CategoryKind(val db: String) { Movie("movie"), Series("series"), Live("live") }

/** A category as the provider lists it; `position` is its place in the provider's list. */
data class ProviderCategory(val kind: CategoryKind, val extId: Long, val name: String, val position: Int)

/** A movie or series as the provider lists it. `addedAt` is in milliseconds; `tmdbId` is the provider's own, if any. */
data class ProviderTitle(
    val kind: Kind,
    val extId: Long,
    val name: String,
    val year: Int? = null,
    val plot: String? = null,
    val genres: String? = null,
    val castNames: String? = null,
    val director: String? = null,
    val rating: Double? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val trailer: String? = null,
    val runtimeMin: Int? = null,
    val containerExt: String? = null,
    val tmdbId: Long? = null,
    val categoryIds: List<Long> = emptyList(),
    val addedAt: Long? = null,
    /** An M3U entry's own stream address; an Xtream title's is made from the login. */
    val url: String? = null,
)

/** A live channel as the provider lists it, in the provider's order. */
data class ProviderChannel(
    val extId: Long,
    val name: String,
    val num: Int? = null,
    val logoUrl: String? = null,
    val epgChannelId: String? = null,
    val archiveDays: Int = 0,
    val isRadio: Boolean = false,
    val categoryIds: List<Long> = emptyList(),
    val url: String? = null,
)

/** A title to match (G1-5). `episodeCounts`: episodes per season, as stored here; empty when none are. */
data class PendingMatch(
    val id: Long,
    val kind: Kind,
    val extId: Long,
    val name: String,
    val year: Int?,
    val tmdbId: Long?,
    val castNames: String?,
    val runtimeMin: Int?,
    val episodeCounts: Map<Int, Int>,
)

/** A title's TMDB data, as the match function answers it. `credits`: the cast in billing order, then the crew. */
data class TmdbMatch(
    val kind: Kind,
    val tmdbId: Long,
    val nameEn: String? = null,
    val nameHe: String? = null,
    val overviewEn: String? = null,
    val overviewHe: String? = null,
    val year: Int? = null,
    val genreIds: List<Int> = emptyList(),
    val certification: String? = null,
    val poster: String? = null,
    val backdrop: String? = null,
    val rating: Double? = null,
    val originalLanguage: String? = null,
    val runtimeMin: Int? = null,
    val credits: List<TmdbCredit> = emptyList(),
)

/** A person in a title's cast (role `actor`, with the character) or crew (`director`, `writer`, `creator`). */
data class TmdbCredit(val id: Long, val name: String, val profile: String?, val role: String, val character: String? = null)

data class TmdbGenre(val kind: Kind, val id: Int, val nameEn: String, val nameHe: String?)

/** A series episode as the provider lists it. */
data class ProviderEpisode(
    val extId: Long,
    val season: Int,
    val number: Int,
    val name: String? = null,
    val plot: String? = null,
    val durationSecs: Int? = null,
    val imageUrl: String? = null,
    val containerExt: String? = null,
    val addedAt: Long? = null,
    val url: String? = null,
)

private fun SQLiteStatement.text(i: Int, v: String?) = if (v == null) bindNull(i) else bindString(i, v)

private fun SQLiteStatement.long(i: Int, v: Long?) = if (v == null) bindNull(i) else bindLong(i, v)

private fun android.database.Cursor.intOrNull(i: Int): Int? = if (isNull(i)) null else getInt(i)

private fun SQLiteDatabase.longQuery(sql: String, vararg args: Any): Long? =
    rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
