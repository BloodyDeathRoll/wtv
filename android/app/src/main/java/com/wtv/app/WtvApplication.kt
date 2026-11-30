package com.wtv.app

import android.app.Application
import android.util.Log
import com.wtv.app.data.Api
import com.wtv.app.data.Catalog
import com.wtv.app.data.GoogleSignIn
import com.wtv.app.data.LocalCatalog
import com.wtv.app.data.LocalDb
import com.wtv.app.data.Matcher
import com.wtv.app.data.Playlists
import com.wtv.app.data.REFRESH_EVERY_MS
import com.wtv.app.data.ServerCatalog
import com.wtv.app.data.Session
import com.wtv.app.data.Source
import com.wtv.app.data.WtwScores
import com.wtv.app.data.Xtream
import com.wtv.app.data.loadDetails
import com.wtv.app.player.ProviderLogin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Holds the app-wide services. */
class WtvApplication : Application() {
    val http by lazy { OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build() }
    val session by lazy { Session(this, http) }
    // WTW is read-only for us: its session is used only to read the user's taste profile and ratings.
    val wtw by lazy { Session(this, http, "wtw_session", BuildConfig.WTW_SUPABASE_URL, BuildConfig.WTW_SUPABASE_KEY, anonymous = false, settingNames = "WTW_SUPABASE_URL, WTW_SUPABASE_ANON_KEY") }
    val google by lazy { GoogleSignIn(http) }
    val localDb by lazy { LocalDb(this) }
    val playlists by lazy { Playlists(localDb, http) { null } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Where the catalog comes from (G1-8). Changed by [switchTo]; the screens are rebuilt after it. */
    var source: Source = Source.None
        private set
    private var sourceRead = false

    /** The catalog of [source]. */
    val catalog: Catalog
        get() {
            if (!sourceRead) {
                sourceRead = true
                source = readSource()
                startSync()
            }
            return built?.takeIf { it.first == source }?.second ?: build(source).also { built = source to it }
        }
    private var built: Pair<Source, Catalog>? = null

    /** WTW's own match for the cards on screen; app-wide, so answers outlive the page that asked. */
    val wtwScores by lazy { WtwScores({ catalog }, wtw, scope) }

    /**
     * The WTW account in use, if any: connected, and not on a playlist the user added (G1-10), where the app is the
     * plain player and shows nothing that needs WTW.
     */
    val wtwEmail: String? get() = if (BuildConfig.PUBLIC || source.also { catalog } is Source.Local) null else wtw.email

    /** Ratings (Love / Like / Dislike) and the Recommended sort: today's mode only (G1-10). */
    val ranks: Boolean get() = source.also { catalog } !is Source.Local

    /** The login streams are made from: the active Xtream playlist's, or today's from Settings; null for M3U. */
    fun providerLogin(): ProviderLogin? = when (val s = source.also { catalog }) {
        is Source.Local -> s.login
        Source.Server -> ProviderLogin.load(this)?.takeIf { it.isComplete }
        Source.None -> null
    }

    /** Reads the source chosen in [playlists] again; the caller rebuilds the screens (Activity.recreate). */
    fun switchTo() {
        sourceRead = true
        source = readSource()
        startSync()
    }

    /** WTV always reads our server's catalog; the public player only the playlists the user added. */
    private fun readSource(): Source = if (BuildConfig.PUBLIC) playlists.source() else Source.Server

    private fun build(source: Source): Catalog = when (source) {
        is Source.Local -> {
            val xtream = source.login?.let { Xtream(http, it) }
            LocalCatalog(localDb, source.id) { t -> if (xtream != null) loadDetails(localDb, t.id, t.kind, t.extId, xtream) }
        }
        // First run shows the Add playlist page; the server's catalog stands in until a playlist is added.
        Source.Server, Source.None -> ServerCatalog(Api(session, http))
    }

    private var sync: Job? = null

    /** A local playlist is read again every [REFRESH_EVERY_MS] while the app runs, and matched after each read. */
    private fun startSync() {
        sync?.cancel()
        val local = source as? Source.Local ?: return
        sync = scope.launch {
            val matcher = Matcher(localDb, http)
            while (true) {
                try {
                    playlists.sync(local, matcher)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The next round tries again; the screens show what was read before.
                    Log.w("WTV", "playlist sync failed: ${e.message}")
                }
                delay(REFRESH_EVERY_MS)
            }
        }
    }
}
