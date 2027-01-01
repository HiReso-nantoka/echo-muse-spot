package jp.nuits.echomuse.service

import android.content.Context
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Privacy-preserving nearby-presence estimation.
 *
 * The detector consumes only aggregate level/shape features computed
 * in-memory from frames the wake-word loop already captured. It never
 * stores, logs, transcribes, or sends PCM or speech content. Feature
 * history is a few scalars in RAM and is cleared when disabled/muted.
 * This is an activity estimate, not proof that a person is present:
 * television, pets, appliances, curtains, and daylight can resemble it.
 */
internal data class PresenceConfig(
    val enabled: Boolean = false, // explicit opt-in
    val sensitivity: Int = 3, // 1..5
    val holdMinutes: Int = 10,
    val useLux: Boolean = true,
    val showIndicator: Boolean = true,
) {
    fun sanitized() = copy(
        sensitivity = sensitivity.coerceIn(1, 5),
        holdMinutes = holdMinutes.coerceIn(1, 60),
    )
}

internal object PresenceStore {
    private const val PREFS = "presence"
    fun load(context: Context): PresenceConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return PresenceConfig(
            enabled = p.getBoolean("enabled", false),
            sensitivity = p.getInt("sensitivity", 3),
            holdMinutes = p.getInt("hold_minutes", 10),
            useLux = p.getBoolean("use_lux", true),
            showIndicator = p.getBoolean("show_indicator", true),
        ).sanitized()
    }
    fun save(context: Context, c: PresenceConfig) {
        val v = c.sanitized()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", v.enabled)
            .putInt("sensitivity", v.sensitivity)
            .putInt("hold_minutes", v.holdMinutes)
            .putBoolean("use_lux", v.useLux)
            .putBoolean("show_indicator", v.showIndicator)
            .apply()
        PresenceRuntime.configure(v)
    }
}

enum class PresenceState { DISABLED, UNKNOWN, LIKELY_ABSENT, POSSIBLE, LIKELY_PRESENT }

data class PresenceSnapshot(
    val enabled: Boolean = false,
    val state: PresenceState = PresenceState.DISABLED,
    val confidence: Float = 0f,
    val lastEvidenceElapsedMs: Long = 0L,
    val evidence: String = "", // sound | lux | sound+lux; no content
    val showIndicator: Boolean = true,
)

/** Aggregate features for roughly one second; contains no audio. */
internal data class PresenceAudioFeatures(
    val rmsDbfs: Float,
    val peakDbfs: Float,
    val crestDb: Float,
    val zeroCrossingRate: Float,
    val transientCount: Int,
    val activeRatio: Float,
    val modulation: Float,
)

internal object PresenceFeatureExtractor {
    /** Strided PCM16 analysis: about 1/4 samples, negligible beside wake ONNX. */
    fun extract(pcm: ByteArray): PresenceAudioFeatures? {
        val samples = pcm.size / 2
        if (samples < 16) return null
        var sumSq = 0.0
        var peak = 0
        var crossings = 0
        var previous = 0
        var count = 0
        var active = 0
        var previousEnvelope = 0.0
        var modulationSum = 0.0
        var transients = 0
        var blockSum = 0.0
        var blockCount = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF))
                .let { if (it >= 32768) it - 65536 else it }
            val a = abs(sample)
            sumSq += sample.toDouble() * sample
            if (a > peak) peak = a
            if (count > 0 && ((sample >= 0) != (previous >= 0))) crossings++
            if (a > 328) active++ // about -40 dBFS
            previous = sample
            blockSum += a
            blockCount++
            if (blockCount == 64) { // ~10.7 ms at the 6 kHz strided rate
                val envelope = blockSum / blockCount
                if (previousEnvelope > 20.0) {
                    modulationSum += abs(ln((envelope + 1.0) / (previousEnvelope + 1.0)))
                    if (envelope > previousEnvelope * 2.4 && envelope > 180.0) transients++
                }
                previousEnvelope = envelope
                blockSum = 0.0; blockCount = 0
            }
            count++
            i += 8
        }
        if (count == 0) return null
        val rms = sqrt(sumSq / count)
        fun db(v: Double) = (20.0 * log10((v.coerceAtLeast(1.0)) / 32768.0)).toFloat()
        val rmsDb = db(rms); val peakDb = db(peak.toDouble())
        return PresenceAudioFeatures(
            rmsDbfs = rmsDb,
            peakDbfs = peakDb,
            crestDb = peakDb - rmsDb,
            zeroCrossingRate = crossings.toFloat() / count,
            transientCount = transients,
            activeRatio = active.toFloat() / count,
            modulation = (modulationSum / maxOf(1, count / 64)).toFloat(),
        )
    }
}

internal class PresenceDetector(private var config: PresenceConfig = PresenceConfig()) {
    private var confidence = 0f
    private var state = if (config.enabled) PresenceState.UNKNOWN else PresenceState.DISABLED
    private var noiseFloorDb: Float? = null
    private var lastAudioMs = 0L
    private var lastEvidenceMs = 0L
    private var lastSoundEvidenceMs = 0L
    private var lastLuxEvidenceMs = 0L
    private var evidence = ""
    private var luxBaseline: Float? = null
    private var lastLuxMs = 0L
    private var recentSoundEvents = ArrayDeque<Long>()

    fun configure(c: PresenceConfig) {
        config = c.sanitized()
        if (!config.enabled) reset(PresenceState.DISABLED)
        else if (state == PresenceState.DISABLED) state = PresenceState.UNKNOWN
    }

    fun reset(next: PresenceState = PresenceState.UNKNOWN) {
        confidence = 0f; state = next; noiseFloorDb = null
        lastEvidenceMs = 0L; lastSoundEvidenceMs = 0L; lastLuxEvidenceMs = 0L
        evidence = ""; luxBaseline = null; recentSoundEvents.clear()
    }

    fun snapshot() = PresenceSnapshot(
        enabled = config.enabled, state = state, confidence = confidence,
        lastEvidenceElapsedMs = lastEvidenceMs, evidence = evidence,
        showIndicator = config.showIndicator,
    )

    private fun decay(nowMs: Long, dtMs: Long) {
        if (dtMs <= 0) return
        // Evidence fades over the configured hold; hysteresis below keeps
        // a present state from flapping on brief quiet gaps.
        val halfLifeMs = config.holdMinutes * 60_000.0 / 2.0
        confidence = (confidence * Math.pow(0.5, dtMs / halfLifeMs)).toFloat()
        if (lastEvidenceMs > 0 && nowMs - lastEvidenceMs > config.holdMinutes * 60_000L) {
            confidence = minOf(confidence, 0.18f)
        }
    }

    private fun updateState(nowMs: Long) {
        if (!config.enabled) { state = PresenceState.DISABLED; return }
        state = when {
            confidence >= 0.65f -> PresenceState.LIKELY_PRESENT
            state == PresenceState.LIKELY_PRESENT && confidence >= 0.38f -> PresenceState.LIKELY_PRESENT
            confidence >= 0.34f -> PresenceState.POSSIBLE
            state == PresenceState.POSSIBLE && confidence >= 0.22f -> PresenceState.POSSIBLE
            lastAudioMs == 0L && luxBaseline == null -> PresenceState.UNKNOWN
            else -> PresenceState.LIKELY_ABSENT
        }
    }

    private fun addEvidence(nowMs: Long, amount: Float, kind: String) {
        val correlated = (kind == "sound" && nowMs - lastLuxEvidenceMs in 0..20_000L) ||
            (kind == "lux" && nowMs - lastSoundEvidenceMs in 0..20_000L)
        confidence = (confidence + amount + if (correlated) 0.18f else 0f).coerceIn(0f, 1f)
        lastEvidenceMs = nowMs
        if (kind == "sound") lastSoundEvidenceMs = nowMs else lastLuxEvidenceMs = nowMs
        evidence = if (correlated) "sound+lux" else kind
        updateState(nowMs)
    }

    /** Feed one aggregate feature bucket (normally ~1 s). */
    fun onAudio(f: PresenceAudioFeatures, nowMs: Long): PresenceSnapshot {
        if (!config.enabled) return snapshot()
        decay(nowMs, if (lastAudioMs == 0L) 0 else nowMs - lastAudioMs)
        lastAudioMs = nowMs
        val floor = noiseFloorDb
        if (floor == null) {
            noiseFloorDb = f.rmsDbfs.coerceIn(-85f, -35f)
            updateState(nowMs); return snapshot()
        }
        val thresholdDb = when (config.sensitivity) {
            1 -> 16f; 2 -> 13f; 3 -> 10f; 4 -> 8f; else -> 6f
        }
        val aboveFloor = f.rmsDbfs - floor
        val audible = f.rmsDbfs > -58f || f.peakDbfs > -38f
        // Motion-like patterns: repeated short transients / modulated
        // envelope (footsteps, chair, handling) or sustained activity.
        // No attempt is made to identify speech or its content.
        val patterned = f.transientCount >= 2 || f.modulation > 0.55f ||
            (f.activeRatio > 0.18f && f.crestDb in 5f..24f)
        val event = audible && aboveFloor >= thresholdDb && patterned
        if (event) {
            recentSoundEvents.addLast(nowMs)
            while (recentSoundEvents.isNotEmpty() && nowMs - recentSoundEvents.first() > 60_000L) {
                recentSoundEvents.removeFirst()
            }
            val repetitionBonus = when {
                recentSoundEvents.size >= 4 -> 0.16f
                recentSoundEvents.size >= 2 -> 0.08f
                else -> 0f
            }
            addEvidence(nowMs, 0.30f + repetitionBonus, "sound")
        } else {
            // Adapt only to non-event sound, slowly, so a person does not
            // immediately become the new noise floor. Cap prevents a loud
            // appliance/TV from masking everything forever.
            val target = f.rmsDbfs.coerceIn(-85f, -38f)
            noiseFloorDb = floor + (target - floor) * 0.025f
            updateState(nowMs)
        }
        return snapshot()
    }

    fun onLux(lux: Float, nowMs: Long): PresenceSnapshot {
        if (!config.enabled || !config.useLux || lux.isNaN() || lux < 0f) return snapshot()
        decay(nowMs, if (lastLuxMs == 0L) 0 else (nowMs - lastLuxMs).coerceAtMost(5_000L))
        lastLuxMs = nowMs
        val base = luxBaseline
        if (base == null) { luxBaseline = lux; updateState(nowMs); return snapshot() }
        val delta = abs(lux - base)
        val relative = delta / maxOf(base, 2f)
        // A step (light switched, body shadowing the sensor) counts;
        // gradual sunrise/cloud drift is absorbed by the baseline.
        if (delta >= 3f && relative >= 0.45f) {
            addEvidence(nowMs, 0.28f, "lux")
            luxBaseline = lux
        } else {
            luxBaseline = base + (lux - base) * 0.04f
            updateState(nowMs)
        }
        return snapshot()
    }
}

/**
 * Process-wide bridge between the settings UI (config + lux), the audio
 * loop (features), and the standby indicator. Holds scalars only.
 */
internal object PresenceRuntime {
    @Volatile private var detector = PresenceDetector()
    @Volatile var snapshot: PresenceSnapshot = PresenceSnapshot()
        private set

    @Synchronized fun configure(c: PresenceConfig) {
        detector.configure(c); snapshot = detector.snapshot()
        bucketMs = 0; bucketEnergy = 0.0; bucketPeakDb = -120f; bucketTransients = 0
    }
    // One-second scalar bucket; PCM itself is never retained.
    private var bucketMs = 0L
    private var bucketEnergy = 0.0
    private var bucketPeakDb = -120f
    private var bucketZcr = 0.0
    private var bucketTransients = 0
    private var bucketActive = 0.0
    private var bucketModulation = 0.0
    private var bucketFrames = 0

    @Synchronized fun onAudioPcm(pcm: ByteArray, durationMs: Long, nowMs: Long): PresenceSnapshot {
        if (!snapshot.enabled) return snapshot
        val f = PresenceFeatureExtractor.extract(pcm) ?: return snapshot
        val d = durationMs.coerceIn(1L, 1_000L)
        bucketMs += d
        bucketEnergy += Math.pow(10.0, f.rmsDbfs / 10.0) * d
        bucketPeakDb = maxOf(bucketPeakDb, f.peakDbfs)
        bucketZcr += f.zeroCrossingRate * d
        bucketTransients += f.transientCount
        bucketActive += f.activeRatio * d
        bucketModulation += f.modulation * d
        bucketFrames++
        if (bucketMs < 1_000L) return snapshot
        val rmsDb = (10.0 * log10(bucketEnergy / bucketMs)).toFloat()
        val aggregate = PresenceAudioFeatures(
            rmsDbfs = rmsDb,
            peakDbfs = bucketPeakDb,
            crestDb = bucketPeakDb - rmsDb,
            zeroCrossingRate = (bucketZcr / bucketMs).toFloat(),
            transientCount = bucketTransients,
            activeRatio = (bucketActive / bucketMs).toFloat(),
            modulation = (bucketModulation / bucketMs).toFloat(),
        )
        bucketMs = 0; bucketEnergy = 0.0; bucketPeakDb = -120f; bucketZcr = 0.0
        bucketTransients = 0; bucketActive = 0.0; bucketModulation = 0.0; bucketFrames = 0
        snapshot = detector.onAudio(aggregate, nowMs)
        return snapshot
    }
    @Synchronized fun onLux(lux: Float, nowMs: Long): PresenceSnapshot {
        if (!snapshot.enabled) return snapshot
        snapshot = detector.onLux(lux, nowMs)
        return snapshot
    }
    @Synchronized fun suspend(): PresenceSnapshot {
        if (snapshot.enabled) {
            detector.reset(PresenceState.UNKNOWN)
            snapshot = detector.snapshot()
        }
        return snapshot
    }
}

/**
 * LED integration: presence never drives the physical mute-line LED
 * (that would gate the mic it depends on and imply a privacy state).
 * It may only add a dim screen-ring hint when no notification, mute,
 * call, or wake indication has priority.
 */
internal object PresenceLedPolicy {
    fun screenHint(snapshot: PresenceSnapshot, higherPriorityActive: Boolean): Boolean =
        snapshot.enabled && snapshot.showIndicator && !higherPriorityActive &&
            snapshot.state == PresenceState.LIKELY_PRESENT
    fun physicalLedAllowed(): Boolean = false
}
