package com.logicpixel.zebra_rfid_plugin

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/**
 * Geiger-style beeper for Locate. The beep rate follows the level (0-100).
 *
 * All state lives on one private HandlerThread, so calls are safe from any
 * thread and take effect in call order. ToneGenerator.startTone() can block,
 * which is why this does not use the main thread.
 *
 * Fails silent: without an update() in the last [SIGNAL_TIMEOUT_MS] there is no
 * beep, whatever the Dart side is doing.
 */
class ProximityBeeper {

    companion object {
        private const val TAG = "ProximityBeeper"
        const val DEFAULT_VOLUME = 50
        private const val SIGNAL_TIMEOUT_MS = 1000L
        private const val SLOWEST_INTERVAL_MS = 1200L
        private const val FASTEST_INTERVAL_MS = 100L
        private const val TONE_MS = 45
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // Confined to the handler thread.
    private var tone: ToneGenerator? = null
    private var level = 0
    private var lastUpdateAt = 0L
    private var lastBeepAt = 0L
    private val tick = Runnable { onTick() }

    @Synchronized
    fun start(volume: Int) {
        val h = handler ?: run {
            val t = HandlerThread("rfid-proximity-beeper").also { it.start() }
            thread = t
            Handler(t.looper).also { handler = it }
        }
        h.post {
            releaseTone()
            level = 0
            lastUpdateAt = 0L
            lastBeepAt = 0L
            try {
                tone = ToneGenerator(AudioManager.STREAM_MUSIC, volume.coerceIn(0, 100))
            } catch (e: RuntimeException) {
                // Thrown when the audio system has no free track.
                RfidLog.e(TAG, "ToneGenerator unavailable", e)
            }
        }
    }

    /** Report a fresh signal. Level 0 or less means "signal lost": silent now. */
    @Synchronized
    fun update(newLevel: Int) {
        val h = handler ?: return
        h.post {
            if (tone == null) return@post
            level = newLevel.coerceIn(0, 100)
            h.removeCallbacks(tick)
            if (level == 0) {
                silence()
                return@post
            }
            lastUpdateAt = SystemClock.uptimeMillis()
            // Reschedule from the last beep, so a rising level takes effect
            // immediately instead of after the previous, slower interval.
            h.postAtTime(tick, maxOf(lastUpdateAt, lastBeepAt + intervalFor(level)))
        }
    }

    @Synchronized
    fun stop() {
        val h = handler ?: return
        h.post { releaseTone() }
    }

    /** Stop and end the thread. A later start() creates a new one. */
    @Synchronized
    fun release() {
        stop()
        thread?.quitSafely() // runs the release posted by stop() first
        thread = null
        handler = null
    }

    private fun onTick() {
        val t = tone ?: return
        val now = SystemClock.uptimeMillis()
        // Nothing rescheduled: the next update() starts the beeps again.
        if (level == 0 || now - lastUpdateAt > SIGNAL_TIMEOUT_MS) return
        try {
            t.startTone(ToneGenerator.TONE_PROP_BEEP, TONE_MS)
        } catch (e: RuntimeException) {
            RfidLog.e(TAG, "startTone failed", e)
        }
        lastBeepAt = now
        val h = handlerForTick() ?: return
        // Remove first: update() may not have run in between, but a duplicate
        // tick would double the beep rate.
        h.removeCallbacks(tick)
        h.postAtTime(tick, now + intervalFor(level))
    }

    @Synchronized
    private fun handlerForTick(): Handler? = handler

    private fun silence() {
        try { tone?.stopTone() } catch (_: RuntimeException) {}
    }

    private fun releaseTone() {
        handlerForTick()?.removeCallbacks(tick)
        silence()
        try { tone?.release() } catch (_: RuntimeException) {}
        tone = null
    }

    private fun intervalFor(level: Int): Long =
        SLOWEST_INTERVAL_MS - (SLOWEST_INTERVAL_MS - FASTEST_INTERVAL_MS) * level / 100
}
