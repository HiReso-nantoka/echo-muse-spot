package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CallSilenceTimer
import kotlinx.coroutines.delay

/**
 * Maps SDK silence timeouts to longer Spot-friendly values.
 *
 * The SDK (media-rtc v0.2.0) exposes no configuration for CallSilenceTimer:
 * its private timeoutMs is 7s initially, 15s after speech or a normal reply,
 * and 30s after a reply ending in a question. speech()/reply() rewrite the
 * value, so this extender watches for those known defaults and scales them,
 * preserving the SDK's countdown and expiry semantics. If the field cannot
 * be reached (e.g. a future SDK renames it), the original timeouts remain.
 */
internal class SilenceTimeoutExtender(private val timer: CallSilenceTimer) {

    private val timeoutField = runCatching {
        CallSilenceTimer::class.java.getDeclaredField("timeoutMs").apply { isAccessible = true }
    }.getOrNull()

    // Guarded by synchronized(timer), matching the SDK's own synchronized methods.
    private var lastWrittenMs: Long? = null

    /** Same contract as CallSilenceTimer.reply, with the timeout scaled right away. */
    fun reply(text: String) {
        synchronized(timer) {
            timer.reply(text)
            extendLocked(force = true)
        }
    }

    /** Scales the current timeout if the SDK has (re)set it to a known default. */
    fun adjust() {
        synchronized(timer) { extendLocked(force = false) }
    }

    private fun extendLocked(force: Boolean) {
        val field = timeoutField ?: return
        runCatching {
            val current = field.getLong(timer)
            if (!force && current == lastWrittenMs) return
            if (current !in SDK_DEFAULT_TIMEOUTS_MS) {
                // Unknown value (already scaled, or a future SDK default): leave it alone.
                lastWrittenMs = current
                return
            }
            val extended = EXTENDED_TIMEOUTS_MS[current] ?: return
            field.setLong(timer, extended)
            lastWrittenMs = extended
        }
    }

    /** Polls for SDK-side resets (speech detection) while the call is active. */
    suspend fun run(active: () -> Boolean) {
        while (active()) {
            adjust()
            delay(POLL_INTERVAL_MS)
        }
    }

    internal fun currentTimeoutMs(): Long? =
        timeoutField?.let { field -> runCatching { synchronized(timer) { field.getLong(timer) } }.getOrNull() }

    companion object {
        // 7s initial -> 20s, 15s speech/reply -> 45s, 30s question -> 90s.
        // Slow device/network and thinking time should not end the call.
        private val EXTENDED_TIMEOUTS_MS = mapOf(7_000L to 20_000L, 15_000L to 45_000L, 30_000L to 90_000L)
        const val IDLE_TIMEOUT_SEC = 120.0
        const val OVERALL_TIMEOUT_SEC = 600.0

        private const val POLL_INTERVAL_MS = 100L
        private val SDK_DEFAULT_TIMEOUTS_MS = setOf(7_000L, 15_000L, 30_000L)
    }
}
