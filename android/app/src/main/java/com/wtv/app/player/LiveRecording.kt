package com.wtv.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import java.io.File
import java.io.RandomAccessFile

/**
 * A live channel without an archive, written to a file on the device while it is paused (P8-1): the pause plays
 * on from the file. The files are the app's own: [delete] stops the recording and deletes its file, a new
 * recording starts with it, and files left by a stop of the app go when the next screen opens. It stops at [MAX_BYTES], when the device has less than [MIN_FREE_BYTES] left, and
 * when the provider closes the stream.
 */
@OptIn(UnstableApi::class)
class LiveRecording(private val dir: File) {
    // Each recording's number, and its file: a writer of an older recording, still in a call the network holds,
    // has a file of its own and changes none of the shared fields when the call returns. So a stop never waits.
    private var run = 0
    private fun fileOf(n: Int) = File(dir, "$PREFIX$n.ts")

    init {
        // Left by a stop of the app: none is in use now.
        dir.listFiles { f -> f.name.startsWith(PREFIX) }?.forEach { it.delete() }
    }

    @Volatile var written = 0L
        private set

    /** Still writing: a reader at the file's end waits for more. */
    @Volatile var recording = false
        private set

    /** The timestamp (µs) of the file's first video picture; null until it is written. */
    @Volatile var firstUs: Long? = null
        private set

    /** Starts writing `url`; a recording before it is dropped. Never waits on the network. */
    fun start(url: String) {
        val mine = synchronized(this) {
            delete()
            recording = true
            run
        }
        val file = fileOf(mine)
        Thread({
            // Media3's own reader: the stream server takes its user agent and blocks the API client's.
            val source = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).createDataSource()
            runCatching {
                source.open(DataSpec(Uri.parse(url)))
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    val head = java.io.ByteArrayOutputStream()
                    var count = 0L
                    while (count < MAX_BYTES && dir.usableSpace > MIN_FREE_BYTES) {
                        val n = source.read(buffer, 0, buffer.size)
                        if (n == C.RESULT_END_OF_INPUT) break
                        out.write(buffer, 0, n)
                        count += n
                        val first = if (firstUs == null && head.size() < HEAD_BYTES) {
                            head.write(buffer, 0, n)
                            firstVideoPtsUs(head.toByteArray())
                        } else {
                            null
                        }
                        val current = synchronized(this) {
                            if (run == mine) {
                                written = count
                                if (first != null) firstUs = first
                            }
                            run == mine
                        }
                        if (!current) break
                    }
                }
            }
            runCatching { source.close() }
            synchronized(this) {
                if (run == mine) recording = false
            }
            // An older recording's file: nobody reads it any more.
            if (synchronized(this) { run != mine }) file.delete()
        }, "live-recording").start()
    }

    /** Stops the recording and deletes its file, at once: a writer still in a network call ends when the call does. */
    fun delete() = synchronized(this) {
        fileOf(run).delete()
        run++
        recording = false
        written = 0L
        firstUs = null
    }

    /** The file as Media3 reads it: with the length it has now, so Media3 can step in it (P8-1). */
    fun dataSource(): BaseDataSource = synchronized(this) { Reader(fileOf(run), written, run) }

    /** Reads up to `length` bytes of the file; at the end of what is written, waits while its recording goes on. */
    private inner class Reader(private val file: File, private val length: Long, private val mine: Int) : BaseDataSource(false) {
        private var raf: RandomAccessFile? = null
        private var uri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            raf = RandomAccessFile(file, "r").also { it.seek(dataSpec.position) }
            transferStarted(dataSpec)
            return length - dataSpec.position
        }

        override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
            val f = raf ?: return C.RESULT_END_OF_INPUT
            while (true) {
                val want = (length - f.filePointer).coerceAtMost(readLength.toLong()).toInt()
                if (want <= 0) return C.RESULT_END_OF_INPUT
                val n = f.read(buffer, offset, want)
                if (n > 0) {
                    bytesTransferred(n)
                    return n
                }
                if (!recording || run != mine) return C.RESULT_END_OF_INPUT
                try {
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    // Media3 cancels a load so; it expects an IOException.
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException()
                }
            }
        }

        override fun getUri() = uri

        override fun close() {
            raf?.close()
            raf = null
            if (uri != null) transferEnded()
            uri = null
        }
    }

    companion object {
        /** About 80 minutes of a channel of 44 MB a minute: more than the hour a pause may last. */
        const val MAX_BYTES = 3_500_000_000L

        /** Left free on the device: a pause stops recording before the device is full. */
        const val MIN_FREE_BYTES = 500_000_000L

        /** Room a pause needs to start: the most it may write and what is left free. */
        const val NEEDED_BYTES = MAX_BYTES + MIN_FREE_BYTES

        private const val HEAD_BYTES = 4 * 1024 * 1024
        private const val PREFIX = "live-pause-"
    }
}

/**
 * The presentation timestamp (µs) of the first video picture in an MPEG-TS stream's first bytes, as Media3's
 * timestamp adjuster gives it; null when none is there yet.
 */
internal fun firstVideoPtsUs(ts: ByteArray): Long? {
    var i = 0
    // To the first packet: two sync bytes a packet apart.
    while (i + 188 < ts.size && !(ts[i] == SYNC && ts[i + 188] == SYNC)) i++
    while (i + 188 <= ts.size) {
        if (ts[i] != SYNC) return null
        val start = ts[i + 1].toInt() and 0x40 != 0
        var o = i + 4
        if (ts[i + 3].toInt() and 0x20 != 0) o += 1 + (ts[i + 4].toInt() and 0xff)
        // A PES packet of a video stream (stream id 0xE0 to 0xEF) with a PTS.
        if (start && o + 14 <= i + 188 && ts[o] == 0.toByte() && ts[o + 1] == 0.toByte() && ts[o + 2] == 1.toByte() &&
            ts[o + 3].toInt() and 0xf0 == 0xe0 && ts[o + 7].toInt() and 0x80 != 0
        ) {
            val q = o + 9
            fun b(k: Int) = (ts[q + k].toInt() and 0xff).toLong()
            val pts = ((b(0) and 0x0e) shl 29) or (b(1) shl 22) or ((b(2) shr 1) shl 15) or (b(3) shl 7) or (b(4) shr 1)
            return pts * 100 / 9
        }
        i += 188
    }
    return null
}

private const val SYNC: Byte = 0x47
