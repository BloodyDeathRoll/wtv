package com.wtv.app.player

import android.util.Log
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.ui.PlayerView
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.wtv.app.R
import com.wtv.app.WtvApplication
import com.wtv.app.data.Channel
import com.wtv.app.data.channelByNumber
import com.wtv.app.ui.live.NumberOverlay
import com.wtv.app.ui.live.rememberNumberEntry
import com.wtv.app.ui.theme.WtvColors
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Live TV, full screen, like a TV box: Left / Right (and the remote's channel
 * keys) change channel within `channels`, wrapping at the ends; Up and OK show
 * the banner. The banner (number, logo, name, and what is on now and next from the
 * provider's short guide) shows for a few seconds on every change; on a radio
 * channel it stays. Back leaves. Nothing is saved.
 *
 * Catch-up, on channels that keep an archive: Down opens the earlier
 * programmes; one chosen plays from its start in place of the live picture.
 * Then Left and Right (and the rewind and fast-forward keys) move 30 s, or
 * 2 minutes a step while held; OK pauses or plays; the banner shows where in
 * the programme it is, and stays while paused. Back (or a channel change)
 * returns to live.
 *
 * Pause, on channels that keep an archive: OK held pauses the live picture (a
 * short OK opens the channel list, as before), and the remote's play and pause
 * keys do too. The picture is then behind live: the banner says how far and
 * stays while paused, OK plays and pauses, Left and Right step as in
 * catch-up, and Back returns to live. So does a step forward near live. The
 * remote has no play key (P7-1), so OK held is the way.
 *
 * Media3 holds 50 s of a paused stream. Past what it holds, the picture comes
 * from the provider's archive of the channel, asked as a file of known length
 * so Media3 can step in it, and found by the stream's own timestamps (P7-1):
 * when the live stream ends during the pause, on a step out of what is held,
 * and when the app comes back from the background. Where that cannot be (no
 * guide gives the provider's clock), live comes back; when the stream ended,
 * the banner says why.
 *
 * On a channel without an archive the pause is kept on the device (P8-1): from
 * the pause on, the live stream is written to a file, and past what Media3
 * holds the picture comes from that file, found by its timestamps. Such a pause
 * lasts an hour at most, then plays on by itself and the banner says why; it is
 * offered only while the device has room for it.
 */
@OptIn(UnstableApi::class)
@Composable
fun LivePlayerScreen(
    channels: List<Channel>,
    start: Int,
    /** Null for an M3U playlist: its channels carry their own address, and have no guide or archive. */
    login: ProviderLogin?,
    firstFocus: FocusRequester,
    /** The live format the account allows (G1-9). The pause without an archive records a `ts` stream only. */
    liveExt: String = "ts",
    /** Every channel the user can watch, for a number typed that is not in `channels`. */
    all: List<Channel> = channels,
) {
    /** A channel's live stream: an M3U channel's own address, else made from the login. */
    fun liveUrl(c: Channel): String = c.url ?: streamUrl(login!!, StreamKind.Live, c.extId, liveExt)
    // The recording reads MPEG-TS only: an Xtream stream in `ts`; an M3U address unless it is HLS.
    fun recordable(c: Channel): Boolean = c.url?.let { !it.substringBefore('?').endsWith(".m3u8") } ?: (liveExt == "ts")
    require(channels.isNotEmpty()) { "A live page needs at least one channel" }
    val context = LocalContext.current
    // The channels Left and Right move through: the group watched from, or all of them after a number jump outside it.
    var list by remember { mutableStateOf(channels) }
    var index by remember { mutableIntStateOf(start.coerceIn(channels.indices)) }
    val channel = list[index]
    var error by remember { mutableStateOf<String?>(null) }
    var bannerAt by remember { mutableIntStateOf(0) } // bumped to show the banner again
    var banner by remember { mutableStateOf(true) }
    var buffering by remember { mutableStateOf(false) }
    // The channel's guide, read again each time the banner shows: what is on changes.
    var guide by remember { mutableStateOf(emptyList<Programme>()) }
    var guideFor by remember { mutableStateOf<Long?>(null) }
    // The banner's clock: ticks while the banner is up (on radio it stays), so the line and bar move on.
    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    val http = (context.applicationContext as WtvApplication).http
    // The past programme playing instead of live, if any; the full-screen panel open over the picture (null: none) and its list.
    var catchup by remember { mutableStateOf<Programme?>(null) }
    var panel by remember { mutableStateOf<LivePanel?>(null) }
    var panelList by remember { mutableStateOf(emptyList<Programme>()) }
    var panelLoading by remember { mutableStateOf(false) }
    var panelFailed by remember { mutableStateOf(false) }
    // Catch-up's place in the programme, for the banner's time bar (ms), and whether it is paused.
    var position by remember { mutableLongStateOf(0L) }
    var length by remember { mutableLongStateOf(0L) }
    var paused by remember { mutableStateOf(false) }
    // Live, but behind it: paused by the viewer. Live's newest picture at the first pause (ms on the player's
    // time line) and the clock then, for how far behind; the time behind; and whether live came back because
    // the stream ended meanwhile.
    var behind by remember { mutableStateOf(false) }
    // Live's newest picture at the first pause: its timestamp (µs, the stream's own) and the clock then (ms).
    var edge by remember { mutableStateOf(0L to 0L) }
    // Behind live, on the archive: the picture still to find in it (timestamp µs, and ms from the window's start by
    // the clock), whether to stay paused once there, what puts this archive's timestamps on live's (µs; 0 where they
    // are the same), where the last stream of the archive ended, and the picture when the app went to the background.
    var onArchive by remember { mutableStateOf(false) }
    // The third: found by the timestamp alone (the device's own recording), not checked against the clock.
    var pending by remember { mutableStateOf<Triple<Long, Long, Boolean>?>(null) }
    var resumePaused by remember { mutableStateOf(false) }
    var lineUs by remember { mutableLongStateOf(0L) }
    var endedAt by remember { mutableStateOf<Long?>(null) }
    var hiddenAt by remember { mutableStateOf<Long?>(null) }
    var gap by remember { mutableLongStateOf(0L) }
    var ranOut by remember { mutableStateOf(false) }
    // The pause on a channel without an archive reached its hour and played on: the banner says why.
    var limited by remember { mutableStateOf(false) }
    // Bumped to open live again, at the live picture.
    var liveAgain by remember { mutableIntStateOf(0) }

    val clockOf = remember { StreamClock() }
    val player = remember {
        // Media3's own user agent, as for movies: the stream server blocks the API client's.
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(http, clockOf.extractors)).build().apply { playWhenReady = true }
    }
    // A live channel's archive as a file of known length (a range from its start): Media3 steps in it only so (P7-1).
    val archiveSource = remember {
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(mapOf("Range" to "bytes=0-"))
        ProgressiveMediaSource.Factory(http, clockOf.extractors)
    }
    // A channel without an archive, paused: the live stream written to the device, in files of the app's own.
    val recording = remember { LiveRecording(context.cacheDir) }
    // The open stream's own timestamp (µs, on live's time line) at `ms` of its positions; null before its first picture.
    fun rawUs(ms: Long = player.currentPosition): Long? = clockOf.offsetUs?.let { ms * 1000 + it + lineUs }

    // Behind live on a channel without an archive: opens the recording at the picture `target` (µs), or at its first
    // picture if it begins later; paused if the picture is. False when nothing is recorded yet, or the picture is so
    // near live that live is the way.
    fun shiftToRecording(target: Long): Boolean {
        val first = recording.firstUs ?: return false
        val picture = target.coerceAtLeast(first)
        val (raw, at) = edge
        if (System.currentTimeMillis() - (at + (picture - raw) / 1000) < RECORDING_LIVE_MS) return false
        pending = Triple(picture, 0L, true)
        resumePaused = paused || !player.playWhenReady
        onArchive = true
        lineUs = 0L
        error = null
        player.playWhenReady = false
        clockOf.reset()
        val source = ProgressiveMediaSource.Factory({ recording.dataSource() }, clockOf.extractors)
        player.setMediaSource(source.createMediaSource(MediaItem.fromUri("file:live-pause")))
        player.prepare()
        return true
    }

    // Behind live: opens the archive at the picture `target` (µs), paused if the picture is. False where it cannot:
    // the provider's clock is not known (no guide), or the picture is so new the archive may not hold it yet.
    //
    // `nearest`: a picture too new is replaced by the newest the archive surely holds, for a step back near live.
    fun shift(target: Long, nearest: Boolean = false): Boolean {
        if (channel.archiveDays == 0) return shiftToRecording(target)
        if (login == null) return false
        val offset = providerClockOffset(guide) ?: return false
        val (raw, at) = edge
        val newest = System.currentTimeMillis() - ARCHIVE_LAG_MS
        // When the picture was live's newest.
        var aired = at + (target - raw) / 1000
        var picture = target
        if (aired > newest) {
            if (!nearest) return false
            aired = newest
            picture = raw + (newest - at) * 1000
        }
        // The start of a window is a whole minute and loose: the minute before holds the picture.
        val start = aired / 60_000 * 60 - 60
        pending = Triple(picture, aired - start * 1000, false)
        resumePaused = paused || !player.playWhenReady
        onArchive = true
        lineUs = 0L
        error = null
        player.playWhenReady = false
        clockOf.reset()
        player.setMediaSource(archiveSource.createMediaSource(MediaItem.fromUri(liveShiftUrl(login, channel.extId, start, offset))))
        player.prepare()
        return true
    }
    LaunchedEffect(channel.id, catchup, liveAgain) {
        // A new stream at the live picture: a recording of the pause before it goes.
        recording.delete()
        limited = false
        error = null
        paused = false
        position = 0L
        // A new stream starts at the live picture: the pause is dropped.
        behind = false
        gap = 0L
        onArchive = false
        pending = null
        lineUs = 0L
        endedAt = null
        val url = catchup?.let { c -> login?.let { timeshiftUrl(it, channel.extId, c) } } ?: liveUrl(channel)
        clockOf.reset()
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.play()
    }
    // The panel's list, read when it opens.
    val panelOpen = panel != null
    LaunchedEffect(panel, channel.id) {
        val kind = panel ?: return@LaunchedEffect
        panelList = emptyList()
        panelFailed = false
        if (kind == LivePanel.Channels) {
            panelLoading = false
            return@LaunchedEffect
        }
        panelLoading = true
        runCatching {
            val login = login ?: error("no guide")
            when (kind) {
                LivePanel.Earlier -> archive(http, login, channel.extId, System.currentTimeMillis() / 1000)
                LivePanel.Guide -> shortEpg(http, login, channel.extId, limit = GUIDE_LIMIT)
                LivePanel.Channels -> emptyList()
            }
        }
            .onSuccess { panelList = it }
            .onFailure {
                if (it is CancellationException) throw it
                panelFailed = true
            }
        panelLoading = false
    }
    BackHandler(enabled = panelOpen) {
        panel = null
        runCatching { firstFocus.requestFocus() }
    }
    BackHandler(enabled = !panelOpen && catchup != null) {
        catchup = null
        bannerAt++
    }
    BackHandler(enabled = !panelOpen && catchup == null && behind) {
        liveAgain++
        ranOut = false
        bannerAt++
    }
    // A stream that never starts shows no error of its own: after a while it counts as failed.
    LaunchedEffect(channel.id, buffering) {
        if (buffering) {
            delay(STALL_MS)
            error = STALLED
            banner = true
        }
    }
    LaunchedEffect(channel.id, bannerAt) {
        if (guideFor != channel.id) {
            guide = emptyList()
            guideFor = channel.id
        }
        // A nicety: without a guide the banner shows the channel only.
        runCatching { shortEpg(http, login ?: return@LaunchedEffect, channel.extId) }
            .onSuccess { guide = it }
            .onFailure {
                // A fetch cancelled by a newer one is not a missing guide.
                if (it is CancellationException) throw it
                Log.d("WtvGuide", "No guide for channel ${channel.extId}: ${it.message}")
            }
    }
    LaunchedEffect(banner) {
        var first = true
        while (banner) {
            now = System.currentTimeMillis() / 1000
            // The programme on air ended: read the guide again for the one after. Not on the
            // first tick: showing the banner has just started a read.
            if (!first && guide.isNotEmpty() && nowAndNext(guide, now).first == null) bannerAt++
            first = false
            delay(CLOCK_TICK_MS)
        }
    }
    // The time bar moves while it shows.
    LaunchedEffect(banner, catchup) {
        val p = catchup ?: return@LaunchedEffect
        while (banner) {
            position = player.currentPosition
            // The stream's own length once known; the guide's until then.
            length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: ((p.end - p.start) * 1000)
            delay(POSITION_TICK_MS)
        }
    }
    // Another channel: the message of the one before goes.
    LaunchedEffect(channel.id) { ranOut = false }
    // How far behind live, by the clock since the first pause: Media3 stops reading a paused stream after 50 s (P7-1).
    LaunchedEffect(behind) {
        while (behind) {
            val (raw, at) = edge
            // Not while the archive is still looking for the picture: its position is not the picture's yet.
            val now = rawUs()
            if (now != null && pending == null) gap = ((System.currentTimeMillis() - at) - (now - raw) / 1000).coerceAtLeast(0L)
            if (channel.archiveDays == 0 && pending == null) {
                // Played on from the live stream: once past the recording's first picture, the recording, before
                // what Media3 held runs out.
                val first = recording.firstUs
                if (!onArchive && player.isPlaying && now != null && first != null && now >= first + RECORDING_SWITCH_MS * 1000) shift(now)
                // The hour of O2: no more is kept, so the picture plays on, from where it was.
                if (!player.playWhenReady && gap >= KEEP_FOR_MS) {
                    player.playWhenReady = true
                    limited = true
                    bannerAt++
                }
            }
            delay(POSITION_TICK_MS)
        }
    }
    LaunchedEffect(channel.id, bannerAt, paused) {
        banner = true
        if (!channel.isRadio && !paused) {
            delay(BANNER_MS)
            banner = false
            ranOut = false
            limited = false
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(player, lifecycle) {
        // Live: paused in the background, and back to the live edge on return.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    hiddenAt = if (behind) pending?.first ?: rawUs() else null
                    player.stop()
                }
                // Not on the first start (the observer is told at once): nothing is set yet. Behind live, the
                // stream is gone: the archive from the same picture, or live again.
                Lifecycle.Event.ON_START -> when {
                    behind -> hiddenAt.let { at -> if (at == null || !shift(at)) liveAgain++ }
                    player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0 -> player.prepare()
                }
                else -> Unit
            }
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                // A past programme played to its end: back to live.
                if (state == Player.STATE_ENDED && catchup != null) {
                    catchup = null
                    bannerAt++
                }
                // The archive has opened: to the picture, by its timestamp.
                val find = pending
                if (state == Player.STATE_READY && find != null) {
                    val first = clockOf.offsetUs
                    if (first != null) {
                        val (target, fromStart, exact) = find
                        val wanted = (target - first) / 1000
                        // On most channels the archive shares live's timestamps; where it is far off (3 of the 16
                        // channels measured), the clock places the picture, to within the provider's loose minute.
                        val at = if (exact || abs(wanted - fromStart) <= SAME_LINE_MS) wanted else fromStart.also { lineUs = target - (it * 1000 + first) }
                        pending = null
                        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
                        player.seekTo(if (length != null) at.coerceIn(0L, length) else at.coerceAtLeast(0L))
                        player.playWhenReady = !resumePaused
                    }
                }
                // Behind live, the stream ended: the provider closed live, or the archive's file ran out. The
                // archive goes on from that picture; not from one that ended no further than the last, which
                // would end again. Else live again, and why.
                if (state == Player.STATE_ENDED && catchup == null && behind) {
                    val at = rawUs()
                    val last = endedAt
                    endedAt = at
                    if (at == null || (last != null && at <= last + END_MARGIN_MS * 1000) || !shift(at)) {
                        liveAgain++
                        ranOut = true
                    }
                    bannerAt++
                }
                // A stall that ends: the picture is back, so the failed banner goes (after its usual few seconds).
                if (state == Player.STATE_READY && error == STALLED) {
                    error = null
                    bannerAt++
                }
            }

            // Paused follows the player, whatever paused it.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // While the archive looks for the picture it is held, which is not the viewer's pause.
                paused = (catchup != null || behind) && !(if (pending != null) !resumePaused else playWhenReady)
            }

            override fun onPlayerError(e: PlaybackException) {
                error = e.errorCodeName
                banner = true
                // Behind live a failed read has no picture to go on from: live again, which shows its own error if any.
                if (catchup == null && behind) {
                    liveAgain++
                    ranOut = true
                }
            }
        }
        lifecycle.addObserver(observer)
        player.addListener(listener)
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
            recording.delete()
        }
    }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    fun open(kind: LivePanel) {
        panelList = emptyList()
        panelLoading = true // from the first frame, not "nothing to show"
        panel = kind
    }

    fun move(step: Int) {
        catchup = null
        index = Math.floorMod(index + step, list.size)
    }

    // A number typed on the remote goes to that channel, from wherever the screen is.
    val numbers = rememberNumberEntry { num ->
        val found = channelByNumber(num, list, all) ?: return@rememberNumberEntry false
        panel = null
        if (found.first[found.second].id != channel.id) catchup = null // the same channel keeps its programme
        list = found.first
        index = found.second
        bannerAt++
        runCatching { firstFocus.requestFocus() }
        true
    }

    // Live at the live picture, on a channel that keeps an archive, with a picture to pause on.
    // And its timestamps known: the time behind and the archive go by them.
    // Without an archive, the device needs room for the recording, and a stream it can record (a `ts` one, not HLS).
    fun canPause() = catchup == null && !behind && player.playbackState == Player.STATE_READY && clockOf.offsetUs != null &&
        (channel.archiveDays > 0 || (recordable(channel) && context.cacheDir.usableSpace >= LiveRecording.NEEDED_BYTES))

    // Pause and play: catch-up, and live on a channel that keeps an archive. A live channel that has not
    // started has no picture to pause on.
    fun toggle() {
        when {
            // At the hour no more is kept: no pause again, and the banner says why.
            behind && channel.archiveDays == 0 && player.playWhenReady && gap >= KEEP_FOR_MS -> limited = true
            catchup != null || behind -> player.playWhenReady = !player.playWhenReady
            canPause() -> {
                behind = true
                edge = rawUs(player.bufferedPosition)!! to System.currentTimeMillis()
                player.playWhenReady = false
                if (channel.archiveDays == 0) recording.start(liveUrl(channel))
            }
        }
        bannerAt++
    }

    // Behind live, a step: inside the archive's file a seek; out of it, or on the live stream (Media3 cannot seek
    // in it), the archive from the new picture. Near live a step forward is live again.
    fun stepBehind(forward: Boolean, held: Boolean) {
        val step = (if (held) SEEK_HELD_MS else SEEK_MS) * if (forward) 1 else -1
        val raw = pending?.first ?: rawUs() ?: return
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        val to = player.currentPosition + step
        // A step is the viewer's: where the archive ended before no longer holds the next end back.
        endedAt = null
        when {
            onArchive && pending == null && player.playerError == null && length != null && to >= 0 && to <= length - END_MARGIN_MS -> player.seekTo(to)
            shift(raw + step * 1000, nearest = !forward) -> Unit
            forward -> liveAgain++
        }
    }

    // OK is read on its release: held, it pauses instead of opening the list.
    var okDown by remember { mutableStateOf(false) }
    var okHeld by remember { mutableStateOf(false) }

    // Catch-up: back or forward, further a step while the key is held. Held keys repeat many
    // times a second: steps are spaced out, and a forward step stops short of the end (the end
    // returns to live).
    var lastStepAt by remember { mutableLongStateOf(0L) }
    fun seek(forward: Boolean, event: AndroidKeyEvent): Boolean {
        if (catchup == null && !behind) return false
        val held = event.repeatCount >= HELD_REPEATS
        if (event.repeatCount > 0 && event.eventTime - lastStepAt < HELD_STEP_GAP_MS) return true
        lastStepAt = event.eventTime
        if (behind) {
            stepBehind(forward, held)
            bannerAt++
            return true
        }
        val length = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        val to = nextPosition(player.currentPosition, length, forward, held)
        if (to != player.currentPosition) player.seekTo(to)
        position = to
        // After a failed read the player is stopped: a skip tries again from the new place.
        if (player.playerError != null) {
            error = null
            player.prepare()
        }
        bannerAt++
        return true
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(firstFocus)
            .onKeyEvent {
                if (numbers.key(it.nativeKeyEvent)) return@onKeyEvent true
                val ok = it.nativeKeyEvent.keyCode.let { k -> k == AndroidKeyEvent.KEYCODE_DPAD_CENTER || k == AndroidKeyEvent.KEYCODE_ENTER }
                // A release of OK whose press was here: short, the channel list (in catch-up and behind live,
                // pause and play); held, the pause was done on the hold.
                if (ok && it.type == KeyEventType.KeyUp && !panelOpen && okDown) {
                    okDown = false
                    when {
                        okHeld -> Unit
                        catchup != null || behind -> toggle()
                        else -> open(LivePanel.Channels)
                    }
                    return@onKeyEvent true
                }
                // With the panel open, its list has the keys.
                if (it.type != KeyEventType.KeyDown || panelOpen) return@onKeyEvent false
                when (it.nativeKeyEvent.keyCode) {
                    // Left and Right change channel; in catch-up they move through the programme.
                    AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> seek(forward = true, it.nativeKeyEvent) || move(1).let { true }
                    AndroidKeyEvent.KEYCODE_DPAD_LEFT -> seek(forward = false, it.nativeKeyEvent) || move(-1).let { true }
                    AndroidKeyEvent.KEYCODE_CHANNEL_UP -> move(1).let { true }
                    AndroidKeyEvent.KEYCODE_CHANNEL_DOWN -> move(-1).let { true }
                    // Up: the earlier programmes, on a channel that keeps them. Down: what is on and the channel's guide.
                    AndroidKeyEvent.KEYCODE_DPAD_UP -> {
                        if (channel.archiveDays > 0) open(LivePanel.Earlier) else bannerAt++
                        true
                    }
                    AndroidKeyEvent.KEYCODE_DPAD_DOWN -> open(LivePanel.Guide).let { true }
                    // OK: acted on at its release (above); held, live on a channel with an archive pauses.
                    AndroidKeyEvent.KEYCODE_DPAD_CENTER, AndroidKeyEvent.KEYCODE_ENTER -> {
                        val e = it.nativeKeyEvent
                        if (e.repeatCount == 0) {
                            okDown = true
                            okHeld = false
                        } else if (okDown && !okHeld && (e.isLongPress || e.eventTime - e.downTime >= OK_HELD_MS) && canPause()) {
                            // Only a hold that pauses counts: a slow press elsewhere still opens the list.
                            okHeld = true
                            toggle()
                        }
                        true
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> toggle().let { true }
                    AndroidKeyEvent.KEYCODE_INFO -> {
                        if (catchup != null || behind) toggle() else bannerAt++
                        true
                    }
                    // The remote's own play and pause keys set the state rather than toggle it.
                    AndroidKeyEvent.KEYCODE_MEDIA_PLAY, AndroidKeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        val play = it.nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY
                        if (catchup != null || behind) {
                            player.playWhenReady = play
                            bannerAt++
                        } else if (!play) {
                            toggle()
                        }
                        catchup != null || behind || channel.archiveDays > 0
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(forward = true, it.nativeKeyEvent)
                    AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> seek(forward = false, it.nativeKeyEvent)
                    else -> false
                }
            }
            .focusable(),
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = false
                    keepScreenOn = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    // Not focusable: the keys belong to the box around it.
                    isFocusable = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (banner || error != null) {
            val shown = catchup
            Banner(
                channel, error, if (shown != null) shown to null else nowAndNext(guide, now), now,
                catchup = if (shown != null) CatchupPlace(position, length, paused) else null,
                behind = if (behind) gap to paused else null,
                ranOut = ranOut,
                limited = limited,
            )
        }
        when (panel) {
            LivePanel.Earlier -> EarlierPanel(
                channel = channel,
                programmes = panelList,
                loading = panelLoading,
                failed = panelFailed,
                onPlay = { p ->
                    panel = null
                    catchup = p
                    bannerAt++
                    runCatching { firstFocus.requestFocus() }
                },
            )
            LivePanel.Guide -> GuidePanel(channel, panelList, playing = catchup, loading = panelLoading, failed = panelFailed)
            LivePanel.Channels -> ChannelsPanel(list, index) { i ->
                panel = null
                if (i != index) catchup = null // the same channel keeps its programme
                index = i
                bannerAt++
                runCatching { firstFocus.requestFocus() }
            }
            null -> Unit
        }
        NumberOverlay(numbers)
    }
}

/** The earlier programmes of a catch-up channel, newest first, on the start side. OK plays one; Back closes. */
@Composable
private fun BoxScope.EarlierPanel(channel: Channel, programmes: List<Programme>, loading: Boolean, failed: Boolean, onPlay: (Programme) -> Unit) {
    val first = remember { FocusRequester() }
    val locale = LocalConfiguration.current.locales[0]
    val day = remember(locale) { java.time.format.DateTimeFormatter.ofPattern("EEE d.M", locale) }
    Column(Modifier.fullScreenPanel()) {
        // Title and channel apart: a Hebrew channel name inside an English line comes out in the wrong order.
        Text(stringResource(R.string.live_earlier), style = MaterialTheme.typography.headlineSmall, color = WtvColors.TextPrimary)
        Text(channel.name, style = MaterialTheme.typography.titleMedium, color = WtvColors.TextSecondary)
        Spacer(Modifier.height(16.dp))
        when {
            failed -> Text(stringResource(R.string.live_archive_failed), color = WtvColors.TextSecondary)
            loading -> Text(stringResource(R.string.loading), color = WtvColors.TextMuted)
            programmes.isEmpty() -> Text(stringResource(R.string.live_no_archive), color = WtvColors.TextSecondary)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 40.dp)) {
                itemsIndexed(programmes, key = { _, p -> p.start }) { i, p ->
                    ListItem(
                        selected = false,
                        onClick = { onPlay(p) },
                        headlineContent = { Text(p.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text("${dayOf(p.start, day)}   ${clock(p.start)}–${clock(p.end)}") },
                        modifier = if (i == 0) Modifier.focusRequester(first) else Modifier,
                    )
                }
            }
        }
    }
    LaunchedEffect(programmes.isNotEmpty()) { if (programmes.isNotEmpty()) runCatching { first.requestFocus() } }
}

/**
 * What is on (or the catch-up programme playing) with its description, then the channel's guide after it.
 * Rows take focus only so the remote can scroll the list.
 */
@Composable
private fun BoxScope.GuidePanel(channel: Channel, programmes: List<Programme>, playing: Programme?, loading: Boolean, failed: Boolean) {
    val first = remember { FocusRequester() }
    val (lead, after) = guideOf(programmes, playing, System.currentTimeMillis() / 1000)
    Column(Modifier.fullScreenPanel()) {
        Text(channel.name, style = MaterialTheme.typography.titleMedium, color = WtvColors.TextSecondary)
        Spacer(Modifier.height(12.dp))
        if (lead != null) {
            Text(lead.title, style = MaterialTheme.typography.headlineMedium, color = WtvColors.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${clock(lead.start)}–${clock(lead.end)}", style = MaterialTheme.typography.titleMedium, color = WtvColors.Accent)
            lead.description?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodyLarge, color = WtvColors.TextSecondary, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(24.dp))
        }
        Text(stringResource(R.string.live_guide), style = MaterialTheme.typography.titleLarge, color = WtvColors.TextPrimary)
        Spacer(Modifier.height(8.dp))
        when {
            failed -> Text(stringResource(R.string.live_guide_failed), color = WtvColors.TextSecondary)
            loading -> Text(stringResource(R.string.loading), color = WtvColors.TextMuted)
            after.isEmpty() -> Text(stringResource(R.string.live_no_guide), color = WtvColors.TextSecondary)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 40.dp)) {
                itemsIndexed(after, key = { _, p -> p.start }) { i, p ->
                    ListItem(
                        selected = false,
                        onClick = {},
                        // Time and title apart: a Hebrew title in one line with the time swaps their order.
                        leadingContent = { Text(clock(p.start), style = MaterialTheme.typography.titleMedium) },
                        headlineContent = { Text(p.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = p.description?.let { d -> { Text(d, maxLines = 2, overflow = TextOverflow.Ellipsis) } },
                        modifier = if (i == 0) Modifier.focusRequester(first) else Modifier,
                    )
                }
            }
        }
    }
    LaunchedEffect(after.isNotEmpty()) { if (after.isNotEmpty()) runCatching { first.requestFocus() } }
}

/** A panel over the whole picture, dark enough to read on but letting the programme show through. */
private fun Modifier.fullScreenPanel(): Modifier =
    fillMaxSize().background(Color(0xD9000000)).padding(horizontal = 96.dp, vertical = 48.dp)

/** The full-screen panels: earlier programmes (Up), what is on with the guide (Down), the channel list (OK). */
private enum class LivePanel { Earlier, Guide, Channels }

/** The channels Left and Right move through, the one watched focused; OK switches to one, Back closes. */
@Composable
private fun BoxScope.ChannelsPanel(channels: List<Channel>, current: Int, onPick: (Int) -> Unit) {
    val focus = remember { FocusRequester() }
    val rows = rememberLazyListState(initialFirstVisibleItemIndex = (current - 3).coerceAtLeast(0))
    Column(Modifier.fullScreenPanel()) {
        Text(stringResource(R.string.live_channels), style = MaterialTheme.typography.headlineSmall, color = WtvColors.TextPrimary)
        Spacer(Modifier.height(16.dp))
        LazyColumn(state = rows, verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 40.dp)) {
            itemsIndexed(channels, key = { _, c -> c.id }) { i, c ->
                ListItem(
                    selected = i == current,
                    onClick = { onPick(i) },
                    leadingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text(c.num?.toString() ?: "", style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(56.dp))
                            Box(Modifier.size(width = 64.dp, height = 36.dp)) {
                                if (c.logo != null) AsyncImage(model = c.logo, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                            }
                        }
                    },
                    headlineContent = { Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = if (i == current) Modifier.focusRequester(focus) else Modifier,
                )
            }
        }
    }
    LaunchedEffect(Unit) {
        // The focused row is composed once the list has laid out.
        delay(50)
        runCatching { focus.requestFocus() }
    }
}

private fun dayOf(unixSeconds: Long, format: java.time.format.DateTimeFormatter): String =
    java.time.Instant.ofEpochSecond(unixSeconds).atZone(java.time.ZoneId.systemDefault()).format(format)

/** The channel strip along the bottom: number, logo, name, and the error if the channel failed. */
@Composable
private fun BoxScope.Banner(
    channel: Channel,
    error: String?,
    onAir: Pair<Programme?, Programme?>,
    now: Long,
    catchup: CatchupPlace? = null,
    /** Behind live: how far (ms), and whether paused. */
    behind: Pair<Long, Boolean>? = null,
    ranOut: Boolean = false,
    /** The pause reached its hour and the picture played on. */
    limited: Boolean = false,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .align(Alignment.BottomStart)
            // Dark enough to read over any picture, channels' own graphics included.
            .background(Brush.verticalGradient(0f to Color.Transparent, 0.3f to Color(0xCC000000), 1f to Color(0xF2000000)))
            .padding(start = 64.dp, end = 64.dp, top = 64.dp, bottom = 40.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            channel.num?.let { Text(it.toString(), style = MaterialTheme.typography.displaySmall, color = WtvColors.TextPrimary) }
            if (channel.logo != null) {
                Box(Modifier.size(width = 120.dp, height = 68.dp).background(WtvColors.Surface, RoundedCornerShape(6.dp)).padding(8.dp)) {
                    AsyncImage(model = channel.logo, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                }
            }
            Column {
                Text(channel.name, style = MaterialTheme.typography.headlineSmall, color = WtvColors.TextPrimary)
                if (error != null) {
                    Text(stringResource(R.string.live_failed) + " ($error)", style = MaterialTheme.typography.bodyMedium, color = WtvColors.TextSecondary)
                }
                val (onNow, next) = onAir
                if (ranOut) Text(stringResource(R.string.live_pause_ran_out), style = MaterialTheme.typography.bodyMedium, color = WtvColors.TextSecondary)
                if (limited) Text(stringResource(R.string.live_pause_limit), style = MaterialTheme.typography.bodyMedium, color = WtvColors.TextSecondary)
                if (behind != null) {
                    val (by, isPaused) = behind
                    Text(
                        stringResource(if (isPaused) R.string.live_paused_behind else R.string.live_behind, duration(by)),
                        style = MaterialTheme.typography.labelLarge,
                        color = WtvColors.Accent,
                    )
                }
                if (catchup != null) {
                    Text(
                        stringResource(if (catchup.paused) R.string.live_catchup_paused else R.string.live_catchup),
                        style = MaterialTheme.typography.labelLarge,
                        color = WtvColors.Accent,
                    )
                }
                if (onNow != null) {
                    // Times and title apart: in one line, a Hebrew title turns the line right-to-left and swaps the times.
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("${clock(onNow.start)}–${clock(onNow.end)}", style = MaterialTheme.typography.titleMedium, color = WtvColors.TextPrimary)
                        Text(onNow.title, style = MaterialTheme.typography.titleMedium, color = WtvColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (catchup != null) {
                        TimeBar(catchup)
                    } else {
                        val elapsed = ((now - onNow.start).toFloat() / (onNow.end - onNow.start)).coerceIn(0f, 1f)
                        Box(Modifier.padding(vertical = 6.dp).width(420.dp).height(3.dp).background(WtvColors.Surface)) {
                            Box(Modifier.fillMaxWidth(elapsed).height(3.dp).background(WtvColors.Accent))
                        }
                    }
                }
                if (catchup != null || behind != null) {
                    Text(stringResource(R.string.live_catchup_hint), style = MaterialTheme.typography.bodySmall, color = WtvColors.TextMuted)
                }
                if (catchup == null && behind == null) {
                    Text(
                        stringResource(if (channel.archiveDays > 0) R.string.live_earlier_hint else R.string.live_guide_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = WtvColors.TextMuted,
                    )
                }
                if (next != null) {
                    Text(
                        stringResource(R.string.live_next, clock(next.start), next.title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = WtvColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Where catch-up is in its programme (ms), and whether it is paused. */
private class CatchupPlace(val position: Long, val length: Long, val paused: Boolean)

/** Catch-up's time bar: time in, the bar, the programme's length. Left to right in Hebrew too, like a clock. */
@Composable
private fun TimeBar(place: CatchupPlace) {
    val done = if (place.length > 0) (place.position.toFloat() / place.length).coerceIn(0f, 1f) else 0f
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(duration(place.position), style = MaterialTheme.typography.titleSmall, color = WtvColors.TextPrimary)
            Box(Modifier.width(440.dp).height(4.dp).background(WtvColors.Surface)) {
                Box(Modifier.fillMaxWidth(done).height(4.dp).background(WtvColors.Accent))
            }
            Text(duration(place.length), style = MaterialTheme.typography.titleSmall, color = WtvColors.TextSecondary)
        }
    }
}

/**
 * Where a catch-up step lands: 30 s (2 minutes held) back or forward, never before the start,
 * and forward never into the last 10 s (the end returns to live) nor backward from there.
 */
internal fun nextPosition(position: Long, length: Long?, forward: Boolean, held: Boolean): Long {
    val step = if (held) SEEK_HELD_MS else SEEK_MS
    if (!forward) return (position - step).coerceAtLeast(0L)
    val end = length?.let { (it - END_MARGIN_MS).coerceAtLeast(0L) } ?: Long.MAX_VALUE
    return maxOf(position, minOf(position + step, end))
}

/** "1:05:09" or "5:09". */
internal fun duration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** "20:00" in the device's time zone. */
private fun clock(unixSeconds: Long): String =
    java.time.Instant.ofEpochSecond(unixSeconds).atZone(java.time.ZoneId.systemDefault()).toLocalTime().format(CLOCK)

private val CLOCK = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
private const val BANNER_MS = 4_000L
private const val CLOCK_TICK_MS = 30_000L
private const val STALL_MS = 20_000L
private const val STALLED = "TIMEOUT"
private const val SEEK_MS = 30_000L
/** Held for this many key repeats (about a second), a step is 2 minutes. */
private const val HELD_REPEATS = 10

/** A pause on a channel without an archive lasts this long at most (O2). */
private const val KEEP_FOR_MS = 3_600_000L

/** Played on from the live stream, the recording takes over this far past its first picture. */
private const val RECORDING_SWITCH_MS = 2_000L

/** A picture this near live is not asked of the recording: live is the way. */
private const val RECORDING_LIVE_MS = 15_000L

/** A picture newer than this may not be in the channel's archive yet, and is not asked of it (49 s at most measured). */
private const val ARCHIVE_LAG_MS = 120_000L

/** An archive whose timestamps are further than this from live's has its own time line (D4-3). */
private const val SAME_LINE_MS = 180_000L

/**
 * The open stream's TS timestamps. Media3 counts positions from a stream's first picture; this gives back the
 * stream's own timestamps, which live and the channel's archive share (P7-1).
 */
@OptIn(UnstableApi::class)
private class StreamClock {
    @Volatile private var adjuster: TimestampAdjuster? = null

    val extractors = ExtractorsFactory {
        arrayOf<Extractor>(TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(0).also { adjuster = it }, DefaultTsPayloadReaderFactory()))
    }

    /** What to add to a position (µs) for the stream's own timestamp; null before its first picture. */
    val offsetUs: Long? get() = adjuster?.takeIf { it.isInitialized }?.let { -it.timestampOffsetUs }

    /** Before a new stream: the last one's timestamps no longer hold. */
    fun reset() {
        adjuster = null
    }
}

/** OK held pauses live: at the system's long press, as the cards' hold, or after this if a remote marks none. */
private const val OK_HELD_MS = 700L
private const val SEEK_HELD_MS = 120_000L
/** While a key is held, at most one step in this time. */
private const val HELD_STEP_GAP_MS = 400L
/** A forward step stops this far before the end: the end returns to live. */
private const val END_MARGIN_MS = 10_000L
private const val POSITION_TICK_MS = 500L
/** Programmes asked for the guide panel: the provider's short guide stops at what it has. */
private const val GUIDE_LIMIT = 30
