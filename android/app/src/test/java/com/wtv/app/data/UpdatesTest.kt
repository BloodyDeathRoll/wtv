package com.wtv.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesTest {
    private val row = """[{"version":"0.9.1","code":11,"url":"market://details?id=com.wtv.player"}]"""

    @Test fun readsTheRow() = assertEquals(Release("0.9.1", 11, "market://details?id=com.wtv.player"), parseRelease(row))

    @Test fun noRowIsNoRelease() = assertNull(parseRelease("[]"))

    @Test fun otherLinksAreDropped() = assertNull(parseRelease("""[{"version":"1","code":1,"url":"file:///sdcard/x"}]"""))

    @Test(expected = ApiException::class) fun htmlIsAFailedCheck() { parseRelease("<html>portal</html>") }

    @Test(expected = ApiException::class) fun aRowOfAnotherShapeIsAFailedCheck() { parseRelease("""[{"version":"1"}]""") }

    @Test fun newerOnlyAboveThisBuild() {
        val r = Release("0.9.1", 11, "https://x")
        assertTrue(isNewer(r, 10))
        assertFalse(isNewer(r, 11))
        assertFalse(isNewer(null, 10))
    }
}
