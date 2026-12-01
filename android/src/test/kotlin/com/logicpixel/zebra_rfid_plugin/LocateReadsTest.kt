package com.logicpixel.zebra_rfid_plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val TAG_A = "144210381604767000000AAA"
private const val TAG_B = "144210381604767000000BBB"

class LocateReadsTest {
    private fun locating(tagId: String?, location: Boolean, tracked: String? = TAG_A) =
        classifyRead(tagId, location, true, tracked)

    private fun inventory(tagId: String?, location: Boolean, tracked: String? = null) =
        classifyRead(tagId, location, false, tracked)

    @Test
    fun locationResultWithoutIdIsTheTrackedTags() {
        assertEquals(ReadKind.LOCATION, locating(null, true))
        assertEquals(ReadKind.LOCATION, locating("", true))
    }

    @Test
    fun locatingKeepsTheFilterForReadsWithAnId() {
        for (location in listOf(true, false)) {
            assertEquals(ReadKind.TAG, locating(TAG_A, location))
            assertEquals(ReadKind.TAG, locating("3000$TAG_A", location))
            assertEquals(ReadKind.SKIP_OTHER_TAG, locating(TAG_B, location))
            assertEquals(ReadKind.TAG, locating(TAG_B, location, null))
        }
    }

    @Test
    fun withoutIdAndLocationNothingIsSent() {
        assertEquals(ReadKind.SKIP_NO_ID, locating(null, false))
        assertEquals(ReadKind.SKIP_NO_ID, locating("", false))
    }

    @Test
    fun locationResultWithoutATargetIsDropped() {
        assertEquals(ReadKind.SKIP_NO_ID, locating(null, true, null))
        assertEquals(ReadKind.SKIP_NO_ID, locating(null, true, ""))
        assertEquals(ReadKind.SKIP_NO_ID, inventory(null, true))
        // A target left over from a locate that ended.
        assertEquals(ReadKind.SKIP_NO_ID, inventory(null, true, TAG_A))
        assertEquals(ReadKind.SKIP_NO_ID, inventory("", true, TAG_A))
    }

    @Test
    fun inventoryIsUnfiltered() {
        assertEquals(ReadKind.TAG, inventory(TAG_B, false))
        assertEquals(ReadKind.TAG, inventory(TAG_B, false, TAG_A))
        assertEquals(ReadKind.SKIP_NO_ID, inventory(null, false))
        assertEquals(ReadKind.SKIP_NO_ID, inventory("", false))
    }

    @Test
    fun logsFirstEventAndFirstLocationOnce() {
        val s = LocateStats()
        s.begin(0)
        assertEquals("Locate: first read event", s.onEvent())
        assertNull(s.onEvent())
        assertNull(s.onResult(ReadKind.TAG, true, null))
        assertEquals(
            "Locate: first location result, distance=0, tagId present=false",
            s.onResult(ReadKind.LOCATION, false, 0)
        )
        assertNull(s.onResult(ReadKind.LOCATION, false, 5))
    }

    @Test
    fun summarisesAtMostOnceASecondAndTotalsOnce() {
        val s = LocateStats()
        s.begin(5000)
        s.onResult(ReadKind.LOCATION, false, 60)
        s.onResult(ReadKind.LOCATION, false, 40)
        s.onResult(ReadKind.SKIP_OTHER_TAG, true, null)
        s.onResult(ReadKind.SKIP_NO_ID, false, null)
        s.onResult(ReadKind.SKIP_NO_ID, false, null)
        val counts = "results=5 withLocation=2 otherTag=1 noId=2 distance last=40 max=60"
        assertNull(s.summary(5999))
        assertEquals("Locate: $counts", s.summary(6000))
        assertNull(s.summary(6999))
        assertEquals("Locate: $counts", s.summary(7000))
        assertEquals("Locate totals: $counts", s.end())
        assertNull(s.end())
    }

    @Test
    fun beginResetsEverything() {
        val s = LocateStats()
        s.begin(0)
        s.onEvent()
        s.onResult(ReadKind.LOCATION, false, 60)
        s.onResult(ReadKind.SKIP_OTHER_TAG, true, null)
        s.onResult(ReadKind.SKIP_NO_ID, false, null)
        s.begin(10_000)
        assertNull(s.summary(10_999))
        assertEquals("Locate: first read event", s.onEvent())
        assertEquals(
            "Locate: first location result, distance=1, tagId present=true",
            s.onResult(ReadKind.TAG, true, 1)
        )
        assertEquals(
            "Locate totals: results=1 withLocation=1 otherTag=0 noId=0 distance last=1 max=1",
            s.end()
        )
    }

    @Test
    fun countsNothingOutsideALocate() {
        val s = LocateStats()
        repeat(2) {
            assertNull(s.onEvent())
            assertNull(s.onResult(ReadKind.LOCATION, false, 60))
            assertNull(s.summary(1_000_000))
            assertNull(s.end())
            s.begin(0)
            s.end()
        }
    }
}
