package jp.nuits.echomuse.wake

import jp.nuits.muse.wakeword.WakeWordDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

internal class FamilyWake(val store: WakeStore, val load: (String) -> ByteArray) {
    val recording = AtomicReference<Enrollment?>()
    @Volatile var trial: FamilyModel? = null

    suspend fun record(negative: Boolean, onStart: () -> Unit): String {
        val request = Enrollment(negative, onStart)
        check(recording.compareAndSet(null, request))
        try {
            return withTimeout(10_000) { request.result.await() }
        } finally {
            recording.compareAndSet(request, null)
        }
    }
}

/** Single-use recording. Only features leave the audio thread. */
internal class Enrollment(private val negative: Boolean, private val onStart: () -> Unit = {}) {
    val result = CompletableDeferred<String>()
    private val power = FloatArray(if (negative) 50 else 38)
    private val features = FloatArray(power.size * CHANNELS)
    private var size = 0

    fun append(values: FloatArray, energy: Float) {
        if (result.isCompleted) return
        if (size == 0) onStart()
        values.copyInto(features, size * CHANNELS)
        power[size++] = energy
        if (size < power.size) return

        if (negative) {
            result.complete(features.packed())
            return
        }
        // Three overlapping training windows around the end of the utterance.
        // Estimate the room floor from quiet blocks, so steady fan noise does
        // not extend the utterance to the end of the three-second capture.
        val floor = power.sortedArray()[power.size / 10]
        val gate = maxOf(20f * 20f, floor * 4, power.max() * 0.012f)
        if (power.count { it > gate } < 3) {
            result.completeExceptionally(IllegalArgumentException("No speech"))
            return
        }
        val end = (power.indexOfLast { it > gate } + 4).coerceIn(STEPS + 2, size)
        result.complete(features.copyOfRange((end - STEPS - 2) * CHANNELS, end * CHANNELS).packed())
    }
}

internal class FamilyScorer(private val model: FamilyModel) {
    private val features = FloatArray(INPUTS)
    private var filled = 0
    private var previous = 0f
    var peak = 0f
        private set
    var score = 0f
        private set

    fun append(vector: FloatArray): Float {
        features.copyInto(features, 0, CHANNELS)
        vector.copyInto(features, INPUTS - CHANNELS)
        if (filled < STEPS && ++filled < STEPS) return 0f
        val raw = model.score(features)
        peak = maxOf(peak, raw)
        // Require two consecutive hits. The browser evaluates held-out clips identically.
        score = min(raw, previous)
        previous = raw
        return score
    }
}

/** The capture loop owns both detectors and never opens a second microphone. */
internal class WakeAudio(private val family: FamilyWake) : Closeable {
    private var standard: WakeWordDetector? = null
    private var extractor: SpeechFeatures? = null
    private var scorer: FamilyScorer? = null
    private var threshold = 0f

    fun select(model: FamilyModel?, cutoff: Float, enrolling: Boolean) {
        threshold = cutoff
        scorer = if (enrolling) null else model?.let(::FamilyScorer)
        if (model != null || enrolling) {
            standard?.close()
            standard = null
            if (extractor == null) extractor = SpeechFeatures(family.load)
            extractor!!.reset()
        } else {
            extractor?.close()
            extractor = null
            if (standard == null) standard = WakeWordDetector()
            standard!!.resetWithThreshold(cutoff)
        }
    }

    fun feed24k(pcm: ShortArray, size: Int, enrollment: Enrollment?): Boolean {
        val pipeline = extractor ?: return standard!!.feed24k(pcm, size)
        var hit = false
        pipeline.feed(pcm, size) { features, energy ->
            if (enrollment != null) enrollment.append(features, energy)
            else if (scorer!!.append(features) > threshold) hit = true
        }
        return hit
    }

    fun takePeakScore() = scorer?.peak ?: standard!!.takePeakScore()
    fun takePeakWindowMean() = scorer?.score ?: standard!!.takePeakWindowMean()

    override fun close() {
        extractor?.close()
        standard?.close()
    }
}
