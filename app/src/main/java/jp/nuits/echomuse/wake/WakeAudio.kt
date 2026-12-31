package jp.nuits.echomuse.wake

import android.os.SystemClock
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
        val request = Enrollment(negative, startedAtElapsedMs = SystemClock.elapsedRealtime(), onStart = onStart)
        check(recording.compareAndSet(null, request))
        try {
            return withTimeout(10_000) { request.result.await() }
        } finally {
            recording.compareAndSet(request, null)
        }
    }
}

internal const val TEST_STEPS = 38
internal const val ENROLL_STEPS = 50
internal const val ENROLL_SETTLE_MS = 220L

/** Single-use recording. Only features leave the audio thread. */
internal class Enrollment(
    private val negative: Boolean,
    val startedAtElapsedMs: Long = 0L,
    private val onStart: () -> Unit = {},
) {
    val result = CompletableDeferred<String>()
    private val power = FloatArray(if (negative) 50 else ENROLL_STEPS)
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
        val last = speechEnd()
        if (last == null) {
            result.completeExceptionally(IllegalArgumentException("Expected one utterance"))
            return
        }
        val end = (last + 4).coerceIn(STEPS + 2, size)
        result.complete(features.copyOfRange((end - STEPS - 2) * CHANNELS, end * CHANNELS).packed())
    }

    private data class Group(val start: Int, val end: Int, val peak: Float)

    // Require three active blocks per speech group so a transient click straddling
    // a block boundary never replaces the utterance. Allow lower SNR (+3.4 dB) and
    // brief voiceless-consonant dips for far-field speech, and ignore minor rustles
    // (<20% of the main speech peak) while still rejecting two distinct utterances.
    private fun speechEnd(): Int? {
        val sorted = power.sortedArray()
        val gate = maxOf(180f, sorted[size / 5] * 2.2f, sorted[size - 3] * 0.008f)
        val groups = mutableListOf<Group>()
        var last = -1
        var start = 0
        var count = 0
        var peak = 0f
        for (i in power.indices) {
            if (power[i] <= gate) continue
            if (last == -1 || i - last > 4) {
                if (count >= 3) groups += Group(start, last, peak)
                count = 0
                start = i
                peak = 0f
            }
            last = i
            count++
            if (power[i] > peak) peak = power[i]
        }
        if (count >= 3) groups += Group(start, last, peak)
        if (groups.isEmpty()) return null
        val strongest = groups.maxOf { it.peak }
        val speech = groups.filter { it.peak >= strongest * 0.20f }
        for (k in 1 until speech.size) {
            // Allow a pause of up to 640 ms between words, e.g. ねえ、ひまり.
            if (speech[k].start - speech[k - 1].end - 1 > 8) return null
        }
        return speech.last().end
    }
}

internal class FamilyScorer(private val model: FamilyModel) {
    private val projected = FloatArray(PROJ_INPUTS)
    private var filled = 0
    private var previous = 0f
    var peak = 0f
        private set
    var score = 0f
        private set

    fun resetWindow() {
        previous = 0f
        peak = 0f
        score = 0f
    }

    fun append(vector: FloatArray): Float {
        projected.copyInto(projected, 0, PROJ_DIM)
        model.projectFrame(vector, 0, projected, PROJ_INPUTS - PROJ_DIM)
        if (filled < STEPS && ++filled < STEPS) return 0f
        val raw = model.scoreProjected(projected)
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
    private var suppressed = false

    fun setSuppressed(suppressed: Boolean) {
        this.suppressed = suppressed
        standard?.setSuppressed(suppressed)
        if (suppressed) scorer?.resetWindow()
    }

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
            standard!!.setSuppressed(suppressed)
            standard!!.resetWithThreshold(cutoff)
        }
    }

    fun resetWindow(cutoff: Float) {
        threshold = cutoff
        standard?.resetWindow(cutoff)
        scorer?.resetWindow()
    }

    fun reset() {
        standard?.reset()
        extractor?.reset()
        scorer?.resetWindow()
    }

    fun feed24k(pcm: ShortArray, size: Int, enrollment: Enrollment?): Boolean {
        val pipeline = extractor ?: return standard!!.feed24k(pcm, size)
        var hit = false
        pipeline.feed(pcm, size) { features, energy ->
            if (enrollment != null) enrollment.append(features, energy)
            else if (!suppressed && scorer!!.append(features) > threshold) hit = true
        }
        return hit
    }

    fun feedCaptured(
        nativePcm: ByteArray,
        nativeSampleRate: Int,
        pcm24k: ByteArray,
        enrollment: Enrollment?,
        enrollReady: Boolean = true,
    ): Boolean {
        val pipeline = extractor ?: return standard!!.feedPcm(nativePcm, sampleRateHz = nativeSampleRate)
        var hit = false
        pipeline.feedPcm(nativePcm, nativeSampleRate, pcm24k) { features, energy ->
            if (enrollment != null) {
                if (enrollReady) enrollment.append(features, energy)
            } else if (!suppressed && scorer!!.append(features) > threshold) {
                hit = true
            }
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
