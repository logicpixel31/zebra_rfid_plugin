package com.logicpixel.zebra_rfid_plugin

// No Android or Zebra types in here, so it can be tested on a plain JVM.

/** What eventReadNotify does with one entry of the SDK's read queue. */
internal enum class ReadKind {
    /** Ordinary read: use its own tag id. */
    TAG,

    /**
     * Result of TagLocationing without a tag id, RSSI or PC. The SDK reports only
     * the distance (Response_TagProximityPercent), so it is the tracked tag's.
     */
    LOCATION,

    SKIP_NO_ID,
    SKIP_OTHER_TAG
}

/** [trackedTagId] is the tag being located. Ignored unless [locating]. */
internal fun classifyRead(
    tagId: String?,
    hasLocation: Boolean,
    locating: Boolean,
    trackedTagId: String?
): ReadKind {
    val tracked = if (locating) trackedTagId else null
    return when {
        tagId.isNullOrEmpty() ->
            if (hasLocation && !tracked.isNullOrEmpty()) ReadKind.LOCATION else ReadKind.SKIP_NO_ID
        tracked != null && !tagId.contains(tracked) -> ReadKind.SKIP_OTHER_TAG
        else -> ReadKind.TAG
    }
}

/**
 * Counts what arrives during one locate, for the log. Fed by the SDK callback
 * thread, started and ended by the executors. The methods return the line to
 * log, if any, so that nothing is logged while the lock is held.
 */
internal class LocateStats {
    private var active = false
    private var eventSeen = false
    private var locationSeen = false
    private var results = 0
    private var withLocation = 0
    private var otherTag = 0
    private var noId = 0
    private var lastDistance: Int? = null
    private var maxDistance: Int? = null
    private var lastSummaryMs = 0L

    @Synchronized
    fun begin(nowMs: Long) {
        active = true
        eventSeen = false
        locationSeen = false
        results = 0
        withLocation = 0
        otherTag = 0
        noId = 0
        lastDistance = null
        maxDistance = null
        lastSummaryMs = nowMs
    }

    /** A read event arrived, whatever is in it. */
    @Synchronized
    fun onEvent(): String? {
        if (!active || eventSeen) return null
        eventSeen = true
        return "Locate: first read event"
    }

    /** [distance] is null for a read without location info. */
    @Synchronized
    fun onResult(kind: ReadKind, hasTagId: Boolean, distance: Int?): String? {
        if (!active) return null
        results++
        when (kind) {
            ReadKind.SKIP_NO_ID -> noId++
            ReadKind.SKIP_OTHER_TAG -> otherTag++
            else -> {}
        }
        if (distance == null) return null
        withLocation++
        lastDistance = distance
        maxDistance = maxOf(maxDistance ?: distance, distance)
        if (locationSeen) return null
        locationSeen = true
        return "Locate: first location result, distance=$distance, tagId present=$hasTagId"
    }

    /** At most one line a second. */
    @Synchronized
    fun summary(nowMs: Long): String? {
        if (!active || nowMs - lastSummaryMs < SUMMARY_INTERVAL_MS) return null
        lastSummaryMs = nowMs
        return "Locate: ${counts()}"
    }

    /** The totals, or null if no locate was being counted. */
    @Synchronized
    fun end(): String? {
        if (!active) return null
        active = false
        return "Locate totals: ${counts()}"
    }

    private fun counts() =
        "results=$results withLocation=$withLocation otherTag=$otherTag noId=$noId " +
            "distance last=$lastDistance max=$maxDistance"

    private companion object {
        const val SUMMARY_INTERVAL_MS = 1000L
    }
}
