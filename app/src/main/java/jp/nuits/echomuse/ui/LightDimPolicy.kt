package jp.nuits.echomuse.ui

/**
 * Hysteresis policy for ambient-light auto-dim on the round panel.
 *
 * Enters dim at or below [ENTER_LUX], leaves at or above [EXIT_LUX], and
 * only after the condition has held for [SUSTAIN_MS] so a hand passing over
 * the sensor or a brief shadow does not flap the brightness. Invalid
 * readings (NaN / negative) never change the state.
 *
 * TYPE_LIGHT is an on-change sensor: a constant reading (e.g. a steady
 * 0 lx in a dark room) may deliver a single event and then nothing. The
 * caller must therefore re-run [decide] on a timer once a pending sustain
 * starts ([recheckDelayMs] says when), using the last smoothed lux, or the
 * sustain never completes and auto-dim never engages. The same applies to
 * leaving dim in constant bright light.
 */
internal object LightDimPolicy {
    const val ENTER_LUX = 10f
    const val EXIT_LUX = 25f
    const val SUSTAIN_MS = 3_000L

    /**
     * How long tapping the sun/daytime button suppresses auto-dim. After
     * this, a still-dark room auto-dims again even if no new sensor event
     * arrives (the caller timers the expiry). Suppression also ends early
     * once the room is bright again ([EXIT_LUX] or above), so a later
     * darkening auto-dims normally, and tapping the moon (manual night)
     * clears it immediately.
     */
    const val SUPPRESS_MS = 15 * 60_000L

    /** Interval for timer re-checks while the smoothed value catches up. */
    const val SMOOTHING_RECHECK_MS = 500L

    data class Result(val dim: Boolean, val pendingSinceMs: Long?)

    fun decide(currentDim: Boolean, lux: Float, nowMs: Long, pendingSinceMs: Long?): Result {
        if (lux.isNaN() || lux < 0f) return Result(currentDim, pendingSinceMs)
        val wantsChange = if (currentDim) lux >= EXIT_LUX else lux <= ENTER_LUX
        if (!wantsChange) return Result(currentDim, null)
        val since = pendingSinceMs ?: nowMs
        return if (nowMs - since >= SUSTAIN_MS) {
            Result(!currentDim, null)
        } else {
            Result(currentDim, since)
        }
    }

    /** One exponential-smoothing step toward the latest raw reading. */
    fun smooth(previous: Float?, raw: Float): Float =
        if (previous == null) raw else previous * 0.7f + raw * 0.3f

    /**
     * True when the raw reading already crosses the threshold that would
     * flip [dim] but the smoothed value has not caught up yet. With an
     * on-change sensor no further event may arrive to finish the
     * smoothing, so the caller re-checks on a timer, applying one
     * [smooth] step per re-check, until the smoothed value crosses.
     */
    fun needsSmoothingRecheck(dim: Boolean, rawLux: Float, smoothedLux: Float): Boolean =
        if (dim) rawLux >= EXIT_LUX && smoothedLux < EXIT_LUX
        else rawLux <= ENTER_LUX && smoothedLux > ENTER_LUX

    /**
     * Delay after which the caller must re-run [decide] even without a new
     * sensor event, or null when no timer is needed. A pending sustain
     * re-checks just after it completes; a smoothed value still catching
     * up to a threshold-crossing raw reading re-checks sooner.
     */
    fun recheckDelayMs(
        result: Result,
        rawLux: Float,
        smoothedLux: Float,
        nowMs: Long,
    ): Long? {
        result.pendingSinceMs?.let { since ->
            // +1ms so the re-check lands past the sustain boundary.
            return (SUSTAIN_MS - (nowMs - since)).coerceAtLeast(0L) + 1L
        }
        if (needsSmoothingRecheck(result.dim, rawLux, smoothedLux)) {
            return SMOOTHING_RECHECK_MS
        }
        return null
    }

    /** True while a daytime override suppressing auto-dim is in effect. */
    fun isSuppressed(suppressUntilMs: Long?, nowMs: Long): Boolean =
        suppressUntilMs != null && nowMs < suppressUntilMs

    /**
     * Effective dim level: 2 = manual night, 1 = ambient auto-dim,
     * 0 = normal brightness.
     *
     * Manual night is explicit, so it wins everywhere except a call —
     * including over the settings overlay. Auto-dim is ambient, so it
     * only applies on standby, never while settings are open (settings
     * must stay readable), and not during a daytime override
     * ([autoSuppressed]).
     */
    fun dimLevel(
        manualNight: Boolean,
        isCall: Boolean,
        isStandby: Boolean,
        autoDim: Boolean,
        settingsOpen: Boolean,
        autoSuppressed: Boolean,
    ): Int {
        val manualDim = manualNight && !isCall
        val auto = !manualDim && autoDim && isStandby && !settingsOpen && !autoSuppressed
        return when {
            manualDim -> 2
            auto -> 1
            else -> 0
        }
    }
}
