package com.wtv.app.data

import com.wtv.app.player.ProviderLogin
import com.wtv.app.player.ProviderLogin.Companion.json
import com.wtv.app.player.serverBase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Where the catalog comes from (G1-8). */
sealed interface Source {
    /** First run: nothing to show until a playlist is added. */
    data object None : Source

    /** Today's mode: our server's catalog of one provider, with the login typed in Settings. */
    data object Server : Source

    /** A playlist the user added. `login`: an Xtream account's; `link`: an M3U playlist's address. */
    data class Local(val id: Long, val kind: PlaylistKind, val login: ProviderLogin?, val link: String?, val liveExt: String = "ts") : Source
}

class PlaylistException(message: String) : IOException(message)

/**
 * The user's playlists on this device (G1-8): adding one, the active one, and keeping it fresh. A login or link is
 * stored sealed by the keystore, as `ProviderLogin` keeps today's login.
 */
class Playlists(private val db: LocalDb, private val http: OkHttpClient, private val legacyLogin: () -> ProviderLogin?) {

    fun list(): List<SavedPlaylist> = db.playlists()

    /**
     * The active source: the playlist chosen last, or today's mode when that was chosen. With no choice (or a deleted
     * one): the first saved playlist; else today's mode on a device that has its login (current testers lose
     * nothing); else the first run.
     */
    fun source(): Source {
        when (val active = db.setting(ACTIVE)) {
            SERVER -> return Source.Server
            null -> Unit
            else -> active.toLongOrNull()?.let { local(it) }?.let { return it }
        }
        db.playlists().firstNotNullOfOrNull { local(it.id) }?.let { return it }
        return if (legacyLogin()?.isComplete == true) Source.Server else Source.None
    }

    /** A playlist as a [Source]; null when it is gone or its login can no longer be read (the key was replaced). */
    private fun local(id: Long): Source.Local? {
        val kind = db.playlists().firstOrNull { it.id == id }?.kind ?: return null
        val plain = db.sealedLogin(id)?.let(ProviderLogin::unseal) ?: return null
        val o = runCatching { JSONObject(plain) }.getOrNull() ?: return null
        return when (kind) {
            PlaylistKind.Xtream -> ProviderLogin.fromJson(plain)?.let { Source.Local(id, kind, it, null, db.setting(liveExtKey(id)) ?: "ts") }
            PlaylistKind.M3u -> o.optString("link").takeIf { it.isNotBlank() }?.let { Source.Local(id, kind, null, it) }
        }
    }

    /** Makes a playlist the active one; null: today's mode. */
    fun activate(id: Long?) = db.setSetting(ACTIVE, id?.toString() ?: SERVER)

    /** Deletes a playlist with its catalog and the user's data for it. The active one leaves no choice made. */
    fun delete(id: Long) {
        if (db.setting(ACTIVE) == id.toString()) db.setSetting(ACTIVE, null)
        db.deletePlaylist(id)
    }

    /**
     * Adds an Xtream account, or an M3U link (a link that carries an Xtream login is added as that account), reads its
     * lists once and makes it active. Throws [PlaylistException] with a message for the screen; nothing is kept then.
     */
    suspend fun add(name: String, login: ProviderLogin?, link: String?): Long {
        val xtream = login ?: link?.let { xtreamLoginOf(it.substringBefore('|').trim()) }
        val label = name.trim().ifEmpty { hostOf(xtream?.let(::serverBase) ?: link.orEmpty()) }
        val id = if (xtream != null) {
            val reader = Xtream(http, xtream)
            val account = try {
                reader.signIn()
            } catch (e: XtreamException) {
                throw PlaylistException(e.message ?: "sign-in failed")
            }
            val sealed = ProviderLogin.seal(xtream.json()) ?: throw PlaylistException(KEYSTORE)
            val id = withContext(Dispatchers.IO) { db.addPlaylist(PlaylistKind.Xtream, label, sealed).also { db.setSetting(liveExtKey(it), account.liveExt) } }
            keepOnSuccess(id) { refreshPlaylist(db, id, reader) }
        } else {
            // A `|User-Agent=…` hint after the address is not part of it.
            val address = link?.substringBefore('|')?.trim()?.takeIf { it.isNotEmpty() } ?: throw PlaylistException("no link")
            val m3u = sortM3u(parseM3u(download(address)))
            if (m3u.titles.isEmpty() && m3u.channels.isEmpty()) throw PlaylistException("the playlist lists nothing")
            val sealed = ProviderLogin.seal(JSONObject().put("link", address).toString()) ?: throw PlaylistException(KEYSTORE)
            val id = withContext(Dispatchers.IO) { db.addPlaylist(PlaylistKind.M3u, label, sealed) }
            keepOnSuccess(id) { withContext(Dispatchers.IO) { db.refreshM3u(id, m3u) } }
        }
        activate(id)
        return id
    }

    /** Runs `first` (the first read); when it fails, the new playlist goes again. */
    private suspend fun keepOnSuccess(id: Long, first: suspend () -> Unit): Long {
        try {
            first()
        } catch (e: Exception) {
            // Also when the add is cancelled (Back, a recreated screen): no half-read playlist stays.
            withContext(NonCancellable + Dispatchers.IO) { db.deletePlaylist(id) }
            if (e is IOException) throw PlaylistException(e.message ?: e.javaClass.simpleName)
            throw e
        }
        return id
    }

    /** Reads the playlist again when it is due ([refreshDue]); then matches what is pending. */
    suspend fun sync(source: Source.Local, matcher: Matcher, now: Long = System.currentTimeMillis()) {
        val xtream = source.login?.let { Xtream(http, it) }
        if (refreshDue(withContext(Dispatchers.IO) { db.refreshedAt(source.id) }, now)) {
            if (xtream != null) {
                // The formats an account allows can change: read with each refresh. The screens take it on the next start.
                // A side detail: a failed sign-in keeps the stored format and never stops the refresh.
                val account = try {
                    xtream.signIn()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (account != null) withContext(Dispatchers.IO) { db.setSetting(liveExtKey(source.id), account.liveExt) }
                refreshPlaylist(db, source.id, xtream)
            } else {
                val m3u = sortM3u(parseM3u(download(source.link!!)))
                withContext(Dispatchers.IO) { db.refreshM3u(source.id, m3u) }
            }
        }
        matcher.match(source.id, xtream)
    }

    /** The playlist's text. Its address may carry a login: it never goes into an error. */
    private suspend fun download(link: String): String = withContext(Dispatchers.IO) {
        val url = link.toHttpUrlOrNull() ?: throw PlaylistException("not a web address")
        val client = http.newBuilder().callTimeout(LIST_TIMEOUT_SECS, TimeUnit.SECONDS).readTimeout(LIST_TIMEOUT_SECS, TimeUnit.SECONDS).build()
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use {
                if (!it.isSuccessful) throw PlaylistException("HTTP ${it.code}")
                val body = it.body ?: throw PlaylistException("empty answer")
                if (body.contentLength() > MAX_M3U_BYTES) throw PlaylistException("the playlist is too large")
                // Capped while it reads: a server that sends no length cannot fill the memory.
                val bytes = Buffer()
                while (body.source().read(bytes, 64 * 1024) != -1L) {
                    if (bytes.size > MAX_M3U_BYTES) throw PlaylistException("the playlist is too large")
                }
                bytes.readUtf8()
            }
        } catch (e: PlaylistException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            throw PlaylistException("request failed (${e.javaClass.simpleName})")
        }
    }

    companion object {
        /** The `setting` row of the active source: a playlist id, or [SERVER]. */
        const val ACTIVE = "active_playlist"
        const val SERVER = "server"
        private fun liveExtKey(playlistId: Long) = "live_ext:$playlistId"
        private const val KEYSTORE = "this device could not encrypt the login"
        private const val LIST_TIMEOUT_SECS = 120L
        /** A very large M3U (100,000 entries) is about 30 MB; read as text it takes twice that in memory. */
        private const val MAX_M3U_BYTES = 40L * 1024 * 1024

        /** A playlist's name when none is typed: its server's host. */
        fun hostOf(address: String): String =
            (address.trim().let { if (Regex("^[a-z]+://", RegexOption.IGNORE_CASE).containsMatchIn(it)) it else "http://$it" })
                .toHttpUrlOrNull()?.host ?: address.trim().take(40)
    }
}
