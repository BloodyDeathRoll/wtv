package com.wtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveRecordingTest {
    /** One TS packet; with `pts`, the start of a PES packet of stream `streamId` carrying it. */
    private fun packet(pts: Long? = null, streamId: Int = 0xe0, adaptation: Int = 0): ByteArray {
        val p = ByteArray(188) { 0xff.toByte() }
        p[0] = 0x47
        p[1] = (if (pts != null) 0x40 else 0x00).toByte()
        p[2] = 0x44
        var o = 4
        if (adaptation > 0) {
            p[3] = 0x30
            p[4] = (adaptation - 1).toByte()
            o += adaptation
        } else {
            p[3] = 0x10
        }
        if (pts != null) {
            val pes = byteArrayOf(0, 0, 1, streamId.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
                (0x21 or ((pts shr 29).toInt() and 0x0e)).toByte(), (pts shr 22).toByte(), ((pts shr 14).toInt() or 1).toByte(),
                (pts shr 7).toByte(), ((pts shl 1).toInt() or 1).toByte())
            pes.copyInto(p, o)
        }
        return p
    }

    @Test fun `the first video picture's timestamp, in µs, after other packets, audio and an adaptation field`() {
        // 12 hours in, as the provider's channels are: 3_888_000_000 ticks of 90 kHz.
        val pts = 3_888_000_000L
        val ts = byteArrayOf(1, 2, 3) + packet() + packet(pts = 999, streamId = 0xc0) + packet(pts = pts, adaptation = 8) + packet(pts = pts + 3600)
        assertEquals(pts * 100 / 9, firstVideoPtsUs(ts))
    }

    @Test fun `none yet, and not on a broken stream`() {
        assertNull(firstVideoPtsUs(packet() + packet(pts = 999, streamId = 0xc0)))
        assertNull(firstVideoPtsUs(ByteArray(0)))
        val broken = packet() + packet(pts = 900).also { it[0] = 0 }
        assertNull(firstVideoPtsUs(broken))
    }
}
