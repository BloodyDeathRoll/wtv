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
 * on from the file. The file is the app's own and only one exists: it is deleted when the recording stops and at
 * the next start of a recording. It stops at [MAX_BYTES], when the device has less than [MIN_FREE_BYTES] left, and
 * when the provider closes the stream.
 */
@OptIn(UnstableApi::class)
class LiveRecording(private val file: File) {
    @Volatile var written = 0L
        private set

    /** Still writing: a reader at the file's end waits for more. */
    @Volatile var recording = false
        private set

    /** The timestamp (µs) of the file's first video picture; null until it is written. */
    @Volatile var firstUs: Long? = null
        private set

    @Volatile private var stopped = false
    private var thread: Thread? = null

    /** Starts writing `url`; a recording before it is dropped. */
    fun start(url: String) {
        stop()
        file.delete()
        written = 0L
        firstUs = null
        stopped = false
        recording = true
        thread = Thread({
            // Media3's own reader: the stream server takes its user agent and blocks the API client's.
            val source = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).createDataSource()
            runCatching {
                source.open(DataSpec(Uri.parse(url)))
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var head = ByteArray(0)
                    while (!stopped && written < MAX_BYTES && file.parentFile!!.usableSpace > MIN_FREE_BYTES) {
                        val n = source.read(buffer, 0, buffer.size)
                        if (n == C.RESULT_END_OF_INPUT) break
                        out.write(buffer, 0, n)
                        if (firstUs == null && head.size < HEAD_BYTES) {
                            head += buffer.copyOf(n)
                            firstVideoPtsUs(head)?.let { firstUs = it }
                        }
                        written += n
                    }
                }
            }
            runCatching { source.close() }
            recording = false
        }, "live-recording").apply { start() }
    }

    /** Stops writing; what was written stays until [delete]. */
    fun stop() {
        stopped = true
        thread?.join(2000)
        thread = null
        recording = false
    }

    fun delete() {
        stop()
        file.delete()
        written = 0L
        firstUs = null
    }

    /** The file as Media3 reads it: with the length it has now, so Media3 can step in it (P8-1). */
    fun dataSource(): BaseDataSource = Reader(file, written)

    /** Reads up to `length` bytes of the file; at the end of what is written, waits while the recording goes on. */
    private inner class Reader(private val file: File, private val length: Long) : BaseDataSource(false) {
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
                if (!recording) return C.RESULT_END_OF_INPUT
                Thread.sleep(20)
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
