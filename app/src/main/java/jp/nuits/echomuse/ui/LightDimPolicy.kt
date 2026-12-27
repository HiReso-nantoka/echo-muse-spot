package jp.nuits.echomuse.ui

/**
 * Hysteresis policy for ambient-light auto-dim on the round panel.
 *
 * Enters dim at or below [ENTER_LUX], leaves at or above [EXIT_LUX], and
 * only after the condition has held for [SUSTAIN_MS] so a hand passing over
 * the sensor or a brief shadow does not flap the brightness. Invalid
 * readings (NaN / negative) never change the state.
 */
internal object LightDimPolicy {
    const val ENTER_LUX = 10f
    const val EXIT_LUX = 25f
    const val SUSTAIN_MS = 3_000L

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
}
