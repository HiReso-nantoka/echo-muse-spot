package jp.nuits.echomuse.service

import jp.nuits.echomuse.wake.CALL_STEPS
import jp.nuits.muse.protocol.RealtimeVoiceCall

/** Thresholds use hundredths so that repeated +/- taps never drift. */
data class WakeTest(
    val threshold: Int,
    val running: Boolean = true,
    val detected: Boolean = false,
    val peakScore: Float = 0f,
    val peakMean: Float = 0f,
    val means: List<Float> = emptyList(),
    val failed: Boolean = false,
    val kind: Kind = Kind.STANDARD,
) {
    enum class Kind { STANDARD, CALL, OTHER }

    val passed get() = !running && !failed && detected == (kind != Kind.OTHER)

    companion object {
        const val LOW = 26
        const val DEFAULT = 22
        const val HIGH = 13
        const val MIN_THRESHOLD = 10
        const val MAX_THRESHOLD = LOW
    }
}

/** Audio-thread only. Keep one maximum per 40 ms frame, never the microphone PCM. */
internal class WakeMeasurement(val request: WakeTest) {
    private val means = mutableListOf<Float>()
    private var detected = false
    private val durationMs = if (request.kind == WakeTest.Kind.STANDARD) 3000 else CALL_STEPS * 80

    fun append(mean: Float, woke: Boolean): Boolean {
        means.add(mean)
        detected = detected || woke
        return means.size * RealtimeVoiceCall.FRAME_SAMPLES >= durationMs * RealtimeVoiceCall.SAMPLE_RATE / 1000
    }

    fun result(peakScore: Float) = request.copy(
        running = false, detected = detected, peakScore = peakScore,
        peakMean = means.max(), means = means.toList(),
    )
}

/** Results from one model and one threshold. Retesting replaces only that side. */
internal class FamilyChecks(val threshold: Int) {
    var call: WakeTest? = null
        private set
    var other: WakeTest? = null
        private set
    val passed get() = call?.passed == true && other?.passed == true

    fun record(test: WakeTest?) {
        if (test == null || test.running || test.threshold != threshold) return
        when (test.kind) {
            WakeTest.Kind.CALL -> call = test
            WakeTest.Kind.OTHER -> other = test
            WakeTest.Kind.STANDARD -> Unit
        }
    }
}

internal fun EchoMuseUiState.finishWakeTest(request: WakeTest, result: WakeTest): EchoMuseUiState =
    if (wakeTuning && wakeTest === request) copy(wakeTest = result) else this
