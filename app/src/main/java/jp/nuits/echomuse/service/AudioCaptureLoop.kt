package jp.nuits.echomuse.service

import android.os.SystemClock
import android.util.Log
import jp.nuits.echomuse.customwake.CustomWakeAudioSession
import jp.nuits.echomuse.customwake.CustomWakeModel
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.muse.wakeword.WakeWordDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/** Live frame telemetry emitted while the unified S3 sensitivity & test screen is open. */
data class WakeLiveTelemetry(
    val score: Float = 0f,
    val micRms: Int = 0,
    val hitCount: Int = 0,
    val hitAtElapsedMs: Long = 0L,
    val seq: Long = 0L,
)

/** Each detector reset also invalidates any detection still waiting to start a call. */
internal class WakeCallGuard {
    private val revision = AtomicLong()
    val generation get() = revision.get()
    fun reset() { revision.incrementAndGet() }

    private var wakeCall: Long? = null

    fun register(call: Long, detection: Long?, enabled: Boolean): Boolean {
        if (detection != null && (!enabled || detection != generation)) return false
        wakeCall = if (detection != null) call else null
        return true
    }

    fun disable(activeCall: Long): Long? {
        reset()
        return wakeCall?.takeIf { it == activeCall }
    }
}

internal enum class WakeResetAction {
    NONE,
    COLD,
    WARM_WINDOW,
}

internal fun wakeDetectorResetAction(
    wasFeeding: Boolean,
    willFeed: Boolean,
    detectorGeneration: Long,
    currentGeneration: Long,
    previousRequest: WakeTest?,
    currentRequest: WakeTest?,
    wasTuning: Boolean = false,
    isTuning: Boolean = false,
): WakeResetAction = when {
    !willFeed -> WakeResetAction.NONE
    !wasFeeding -> WakeResetAction.COLD
    wasTuning && !isTuning -> WakeResetAction.COLD
    previousRequest !== currentRequest && currentRequest != null -> WakeResetAction.COLD
    detectorGeneration != currentGeneration -> WakeResetAction.WARM_WINDOW
    else -> WakeResetAction.NONE
}

internal fun shouldReleaseIdleDetectors(
    willFeed: Boolean,
    callActive: Boolean,
    trainingActive: Boolean,
    soundSuppressed: Boolean,
    inCooldown: Boolean,
    testOrCaptureConfigured: Boolean,
): Boolean = !willFeed && (
    callActive ||
        (!testOrCaptureConfigured && (trainingActive || (!soundSuppressed && !inCooldown)))
    )

internal fun stepWakeTestFrame(
    test: WakeMeasurement,
    captureEndElapsedMs: Long?,
    frameDurationMs: Long = WakeMeasurement.FRAME_MS,
    resetWindow: (Float) -> Unit,
    onPrepared: () -> Unit = {},
    feedAndMeasure: () -> Pair<Boolean, Float>,
    takePeakScore: () -> Float,
): WakeTest? {
    val threshold = test.request.threshold / 100f
    when (test.step(captureEndElapsedMs, frameDurationMs)) {
        SettleStep.SETTLING -> Unit
        SettleStep.PREPARING -> feedAndMeasure()
        SettleStep.PREPARED -> {
            feedAndMeasure()
            resetWindow(threshold)
            onPrepared()
        }
        SettleStep.READY -> {
            val (hit, peakWindowMean) = feedAndMeasure()
            if (test.append(peakWindowMean, hit)) return test.result(takePeakScore())
        }
    }
    return null
}

private fun pcm16Rms(pcmBytes: ByteArray): Int {
    val samples = pcmBytes.size / 2
    if (samples <= 0) return 0
    var sum = 0.0
    var count = 0
    var i = 0
    while (i + 1 < pcmBytes.size) {
        val lo = pcmBytes[i].toInt() and 0xFF
        val hi = pcmBytes[i + 1].toInt()
        val sample = (hi shl 8) or lo
        sum += sample.toDouble() * sample.toDouble()
        count++
        i += 8 // stride 4 samples for ultra-lightweight UI RMS
    }
    return if (count > 0) sqrt(sum / count).toInt() else 0
}

/**
 * Host application audio loop: reads 16/24 kHz PCM once via [AndroidMic24kCapture] and multiplexes
 * between call input ([PreRollFrameBuffer]), standard "Hey Muse" detection & live test ([WakeWordDetector]),
 * and custom wake-word capture/test/standby ([CustomWakeAudioSession]).
 */
internal class AudioCaptureLoop(
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val preRollBuffer: PreRollFrameBuffer,
    private val wakeCalls: WakeCallGuard,
    private val wakeEngine: () -> WakeEngine,
    private val isCallActive: () -> Boolean,
    private val canListen: () -> Boolean,
    private val muteCallInput: (captureStartElapsedMs: Long, nowElapsedMs: Long) -> Boolean = { _, _ -> false },
    private val standardLiveTestThreshold: () -> Int? = { null },
    private val suppressLiveUntilMs: () -> Long = { 0L },
    private val onLiveTelemetry: (WakeLiveTelemetry) -> Unit = {},
    /** Wake routing table; any configured route opts in to dual-phrase listening. */
    private val wakeRoutes: () -> WakeRoutes = { WakeRoutes() },
    /** Standard-phrase threshold percent, used when both phrases are listened for. */
    private val standardThreshold: () -> Int = { WakeTest.DEFAULT },
    private val onWake: (Long, WakeSource) -> Unit,
    private val onOverflow: () -> Unit,
) {
    private var audioLoopJob: Job? = null
    @Volatile
    private var activeRecord: AndroidMic24kCapture? = null
    val inputLatencyMs: Long
        get() = activeRecord?.inputLatencyMs ?: 0L

    fun ensureAudioLoop() {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            var loggedCaptureRate: Int? = null
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AndroidMic24kCapture? = null
                val engine = wakeEngine()
                var standardDetector: WakeWordDetector? = null
                var customSession: CustomWakeAudioSession? = null
                try {
                    customSession = engine.createAudioSession()
                    record = AndroidMic24kCapture()
                    activeRecord = record
                    var silentSamples = 0
                    val muteSamples = RealtimeVoiceCall.SAMPLE_RATE * 600 / 1000
                    var detectorGeneration = -1L
                    var measurement: WakeMeasurement? = null
                    var selectedCustomModel: CustomWakeModel? = null
                    var wasUsingCustom = false
                    var wasDualListen = false
                    var selectedStandardThreshold = -1
                    var selectedCustomThreshold = -1
                    var wasFeedingDetector = false
                    var wasTuning = false

                    var lastStdLiveCutoff = 0
                    var stdLiveHitCount = 0
                    var lastStdLiveHitMs = 0L
                    var telemetrySeq = 0L

                    fun ensureStandardDetector(): WakeWordDetector =
                        standardDetector ?: WakeWordDetector().also { standardDetector = it }

                    fun closeStandardDetector() {
                        standardDetector?.close()
                        standardDetector = null
                    }

                    while (isActive && _state.value.hasMicPermission) {
                        val generation = wakeCalls.generation
                        val captured = record.nextCapturedFrame()
                        // Software mute (Spot fork): zero frames here so neither
                        // wake detection (standard or custom) nor call audio ever
                        // sees real samples, even if the HAL ignores mic mute.
                        val softwareMuted = _state.value.softwareMicMuted
                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (loggedCaptureRate != captured.nativeSampleRate) {
                            Log.i("EchoMuse", "Microphone capture rate: ${captured.nativeSampleRate}Hz")
                            loggedCaptureRate = captured.nativeSampleRate
                        }
                        val pcmBytes = if (softwareMuted) ByteArray(captured.pcm24k.size) else captured.pcm24k
                        val nativePcm = if (softwareMuted) ByteArray(captured.nativePcm.size) else captured.nativePcm
                        val frameDurationMs = (pcmBytes.size.toLong() * 1000L / (RealtimeVoiceCall.SAMPLE_RATE * 2L))
                            .coerceAtLeast(1L)
                        val captureEndElapsed = captured.captureEndElapsedMs
                        val captureStartElapsed = (captureEndElapsed ?: nowElapsed) - frameDurationMs
                        silentSamples = if (pcmBytes.all { it == 0.toByte() }) {
                            (silentSamples + pcmBytes.size / 2).coerceAtMost(muteSamples)
                        } else 0
                        val hwMuted = !softwareMuted && silentSamples >= muteSamples
                        val soundSuppressed = muteCallInput(
                            captured.earliestStartElapsedMs ?: captureStartElapsed,
                            nowElapsed,
                        )

                        val callActive = isCallActive()
                        if (callActive) {
                            val callFrame = if (soundSuppressed || softwareMuted) ByteArray(pcmBytes.size) else pcmBytes
                            val callScale = if (soundSuppressed) 1.0 else captured.autoGainScale
                            try {
                                preRollBuffer.pushFrame(callFrame, captureStartElapsed, callScale)
                            } catch (_: WakeWordBacklogException) {
                                onOverflow()
                                continue
                            }
                        }

                        val tapSuppressed = nowElapsed < suppressLiveUntilMs()
                        val curState = _state.value
                        if (generation != wakeCalls.generation) continue

                        val customCaptureActive = !softwareMuted && !curState.wakeDataError && curState.wakeTuning && engine.isCaptureActive
                        if (customCaptureActive && (hwMuted || callActive)) {
                            engine.cancelActiveCapture(IllegalStateException("Microphone unavailable"))
                            wasFeedingDetector = false
                        }
                        val activeCustomCapture = customCaptureActive && !hwMuted && !callActive && !soundSuppressed

                        val activeStandardTest = curState.wakeTest?.takeIf { !curState.wakeDataError && it.running }
                        if (activeStandardTest != null && (hwMuted || callActive || soundSuppressed)) {
                            measurement = null
                            wasFeedingDetector = false
                            _state.update { it.finishWakeTest(activeStandardTest, activeStandardTest.copy(running = false, failed = true)) }
                        }
                        val standardTestRequest = if (hwMuted || callActive || soundSuppressed) null else activeStandardTest

                        val inCooldown = nowElapsed < curState.postHangupGuardUntilElapsedMs
                        val canMonitorAudio = !curState.wakeDataError && !callActive && canListen() &&
                            !inCooldown &&
                            !soundSuppressed &&
                            curState.wakeWordEnabled && !softwareMuted &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted
                        val shouldDetect = !curState.wakeTuning && canMonitorAudio

                        val activeCustomLiveTest = !softwareMuted && !curState.wakeDataError &&
                            curState.wakeTuning &&
                            !activeCustomCapture &&
                            standardTestRequest == null &&
                            engine.isLiveTestActive &&
                            !hwMuted &&
                            !callActive &&
                            !soundSuppressed

                        val stdLiveCutoff = if (!softwareMuted && !curState.wakeDataError &&
                            curState.wakeTuning &&
                            !activeCustomCapture &&
                            !activeCustomLiveTest &&
                            standardTestRequest == null &&
                            !hwMuted &&
                            !callActive &&
                            !soundSuppressed
                        ) {
                            standardLiveTestThreshold()
                        } else {
                            null
                        }
                        val activeStandardLiveTest = stdLiveCutoff != null

                        customSession.setSuppressed(soundSuppressed || (activeCustomLiveTest && tapSuppressed))
                        standardDetector?.setSuppressed(soundSuppressed || (activeStandardLiveTest && tapSuppressed))

                        val wakeLibrary = if (!curState.wakeDataError && !engine.store.loadFailed) {
                            engine.store.library
                        } else {
                            null
                        }
                        val activeStandbyCustomModel = wakeLibrary?.active?.model
                        // The enrolled custom phrase, whether or not it is the
                        // selected one: routing listens for it alongside the
                        // standard phrase so either can route the call.
                        val primaryCustomProfile = wakeLibrary?.primaryCustomProfile()
                        val listenPlan = wakeListenPlan(
                            shouldDetect = shouldDetect,
                            routesConfigured = wakeRoutes().anyConfigured,
                            customSelected = activeStandbyCustomModel != null,
                            customTrained = primaryCustomProfile?.model != null,
                        )
                        val dualListen = listenPlan.dual && !activeCustomCapture && !activeCustomLiveTest

                        val useCustom = activeCustomCapture ||
                            activeCustomLiveTest ||
                            (shouldDetect && activeStandbyCustomModel != null)
                        val willFeed = shouldDetect ||
                            standardTestRequest != null ||
                            activeCustomCapture ||
                            activeCustomLiveTest ||
                            activeStandardLiveTest

                        val desiredCustomModel = when {
                            dualListen -> primaryCustomProfile?.model
                            shouldDetect && !activeCustomCapture && !activeCustomLiveTest ->
                                activeStandbyCustomModel
                            else -> null
                        }
                        val thresholdPercent = standardTestRequest?.threshold
                            ?: stdLiveCutoff
                            ?: curState.wakeThreshold
                        // Dual listening needs each detector's own line:
                        // curState.wakeThreshold only carries the selected
                        // phrase's. Single-phrase paths keep thresholdPercent.
                        val dualStandardThreshold = standardThreshold()
                        val dualCustomThreshold = primaryCustomProfile?.threshold ?: thresholdPercent
                        val targetChanged = useCustom != wasUsingCustom ||
                            selectedCustomModel !== desiredCustomModel ||
                            dualListen != wasDualListen ||
                            (dualListen && (
                                selectedStandardThreshold != dualStandardThreshold ||
                                    selectedCustomThreshold != dualCustomThreshold
                                ))

                        val action = if (willFeed && targetChanged) {
                            WakeResetAction.COLD
                        } else {
                            wakeDetectorResetAction(
                                wasFeeding = wasFeedingDetector,
                                willFeed = willFeed,
                                detectorGeneration = detectorGeneration,
                                currentGeneration = generation,
                                previousRequest = measurement?.request,
                                currentRequest = standardTestRequest,
                                wasTuning = wasTuning,
                                isTuning = curState.wakeTuning,
                            )
                        }

                        when (action) {
                            WakeResetAction.COLD -> {
                                if (dualListen) {
                                    customSession.selectModel(desiredCustomModel, dualCustomThreshold)
                                    customSession.reset()
                                    val std = ensureStandardDetector()
                                    std.setSuppressed(soundSuppressed)
                                    std.resetWithThreshold(dualStandardThreshold / 100f)
                                } else if (useCustom) {
                                    closeStandardDetector()
                                    customSession.selectModel(desiredCustomModel, thresholdPercent)
                                    customSession.reset()
                                } else {
                                    customSession.selectModel(null, thresholdPercent)
                                    val std = ensureStandardDetector()
                                    std.setSuppressed(soundSuppressed || (activeStandardLiveTest && tapSuppressed))
                                    std.resetWithThreshold(thresholdPercent / 100f)
                                }
                                selectedCustomModel = desiredCustomModel
                                wasUsingCustom = useCustom
                                wasDualListen = dualListen
                                selectedStandardThreshold = dualStandardThreshold
                                selectedCustomThreshold = dualCustomThreshold
                                detectorGeneration = generation
                                measurement = standardTestRequest?.let { WakeMeasurement(it) }
                                if (activeStandardLiveTest) {
                                    lastStdLiveCutoff = stdLiveCutoff ?: 0
                                    stdLiveHitCount = 0
                                    lastStdLiveHitMs = 0L
                                }
                            }
                            WakeResetAction.WARM_WINDOW -> {
                                if (dualListen) {
                                    customSession.resetWindow(dualCustomThreshold)
                                    ensureStandardDetector().resetWindow(dualStandardThreshold / 100f)
                                    selectedStandardThreshold = dualStandardThreshold
                                    selectedCustomThreshold = dualCustomThreshold
                                } else if (useCustom) {
                                    customSession.resetWindow(thresholdPercent)
                                } else {
                                    ensureStandardDetector().resetWindow(thresholdPercent / 100f)
                                }
                                detectorGeneration = generation
                                measurement = standardTestRequest?.let { WakeMeasurement(it) }
                            }
                            WakeResetAction.NONE -> {
                                if (!willFeed) {
                                    measurement = null
                                    val testOrCaptureConfigured = engine.isSessionActive ||
                                        standardLiveTestThreshold() != null ||
                                        curState.wakeTest?.running == true
                                    if (shouldReleaseIdleDetectors(
                                            willFeed = false,
                                            callActive = callActive,
                                            trainingActive = curState.trainingPercent != null,
                                            soundSuppressed = soundSuppressed,
                                            inCooldown = inCooldown,
                                            testOrCaptureConfigured = testOrCaptureConfigured,
                                        )
                                    ) {
                                        closeStandardDetector()
                                        customSession.selectModel(null, thresholdPercent)
                                        selectedCustomModel = null
                                        wasUsingCustom = false
                                        wasDualListen = false
                                    }
                                }
                            }
                        }
                        if (!activeStandardLiveTest) {
                            lastStdLiveCutoff = 0
                        }
                        wasFeedingDetector = willFeed
                        wasTuning = curState.wakeTuning

                        var woke = false
                        var wokeSource = if (useCustom) WakeSource.CUSTOM else WakeSource.STANDARD
                        var wokeThresholdPercent = thresholdPercent
                        var decisionScore = 0f
                        var peakScore = 0f
                        if (willFeed) {
                            if (dualListen) {
                                // Routing configured: feed both detectors so
                                // either phrase can start (and route) a call.
                                val res = customSession.feedPcm(
                                    nativePcm = nativePcm,
                                    nativeSampleRate = captured.nativeSampleRate,
                                    pcm24k = pcmBytes,
                                    captureStartElapsedMs = captureStartElapsed,
                                    captureEndElapsedMs = captureEndElapsed,
                                    nowElapsedMs = nowElapsed,
                                )
                                val std = ensureStandardDetector()
                                val standardHit = std.feedPcm(nativePcm, captured.nativeSampleRate)
                                val standardScore = std.takePeakWindowMean()
                                val source = if (shouldDetect) {
                                    pickWakeSource(
                                        customHit = res.detected,
                                        customScore = res.decisionScore,
                                        customThresholdPercent = dualCustomThreshold,
                                        standardHit = standardHit,
                                        standardScore = standardScore,
                                        standardThresholdPercent = dualStandardThreshold,
                                    )
                                } else {
                                    null
                                }
                                if (source != null) {
                                    woke = true
                                    wokeSource = source
                                    if (source == WakeSource.CUSTOM) {
                                        decisionScore = res.decisionScore
                                        peakScore = res.peakScore
                                        wokeThresholdPercent = dualCustomThreshold
                                    } else {
                                        decisionScore = standardScore
                                        peakScore = std.takePeakScore()
                                        wokeThresholdPercent = dualStandardThreshold
                                    }
                                }
                            } else if (useCustom) {
                                val res = customSession.feedPcm(
                                    nativePcm = nativePcm,
                                    nativeSampleRate = captured.nativeSampleRate,
                                    pcm24k = pcmBytes,
                                    captureStartElapsedMs = captureStartElapsed,
                                    captureEndElapsedMs = captureEndElapsed,
                                    nowElapsedMs = nowElapsed,
                                )
                                if (activeCustomLiveTest) {
                                    val hitState = engine.liveTestHit.value
                                    onLiveTelemetry(
                                        WakeLiveTelemetry(
                                            score = if (tapSuppressed) 0f else res.decisionScore,
                                            micRms = pcm16Rms(pcmBytes),
                                            hitCount = hitState?.count ?: 0,
                                            hitAtElapsedMs = hitState?.timestampMs ?: 0L,
                                            seq = ++telemetrySeq,
                                        ),
                                    )
                                } else if (activeCustomCapture) {
                                    onLiveTelemetry(
                                        WakeLiveTelemetry(
                                            score = 0f,
                                            micRms = pcm16Rms(pcmBytes),
                                            seq = ++telemetrySeq,
                                        ),
                                    )
                                } else if (shouldDetect && res.detected) {
                                    woke = true
                                    decisionScore = res.decisionScore
                                    peakScore = res.peakScore
                                }
                            } else {
                                val std = ensureStandardDetector()
                                val test = measurement
                                if (test != null) {
                                    val completed = stepWakeTestFrame(
                                        test = test,
                                        captureEndElapsedMs = captureEndElapsed,
                                        frameDurationMs = frameDurationMs,
                                        resetWindow = std::resetWindow,
                                        onPrepared = { _state.update { it.markWakeTestReady(test.request) } },
                                        feedAndMeasure = {
                                            val hit = std.feedPcm(nativePcm, captured.nativeSampleRate)
                                            hit to std.takePeakWindowMean()
                                        },
                                        takePeakScore = std::takePeakScore,
                                    )
                                    if (completed != null) {
                                        _state.update { it.finishWakeTest(test.request, completed) }
                                    }
                                } else if (stdLiveCutoff != null) {
                                    if (lastStdLiveCutoff != stdLiveCutoff) {
                                        std.resetWindow(stdLiveCutoff / 100f)
                                        lastStdLiveCutoff = stdLiveCutoff
                                    }
                                    val hit = std.feedPcm(nativePcm, captured.nativeSampleRate)
                                    val score = if (tapSuppressed) 0f else std.takePeakWindowMean()
                                    if (hit && !tapSuppressed && nowElapsed - lastStdLiveHitMs >= LIVE_TEST_DEBOUNCE_MS) {
                                        stdLiveHitCount++
                                        lastStdLiveHitMs = nowElapsed
                                        std.resetWindow(stdLiveCutoff / 100f)
                                    }
                                    onLiveTelemetry(
                                        WakeLiveTelemetry(
                                            score = score,
                                            micRms = pcm16Rms(pcmBytes),
                                            hitCount = stdLiveHitCount,
                                            hitAtElapsedMs = lastStdLiveHitMs,
                                            seq = ++telemetrySeq,
                                        ),
                                    )
                                } else {
                                    val hit = std.feedPcm(nativePcm, captured.nativeSampleRate)
                                    if (shouldDetect && hit) {
                                        woke = true
                                        decisionScore = std.takePeakWindowMean()
                                        peakScore = std.takePeakScore()
                                    }
                                }
                            }
                        }

                        // Presence estimation reuses this capture only while
                        // standby/unmuted/no call. It receives PCM transiently
                        // and retains one-second scalar features only.
                        val presenceSnapshot = if (!softwareMuted && !hwMuted && !callActive &&
                            !soundSuppressed && curState.effectiveStage == ScreenStage.STANDBY
                        ) {
                            PresenceRuntime.onAudioPcm(pcmBytes, frameDurationMs, nowElapsed)
                        } else {
                            PresenceRuntime.suspend()
                        }
                        val cur = _state.value
                        val soundEffectInCall = callActive && soundSuppressed
                        if (woke ||
                            cur.presence != presenceSnapshot ||
                            cur.wakeListeningActive != shouldDetect ||
                            cur.hardwareMicMuted != hwMuted ||
                            cur.soundEffectActive != soundEffectInCall
                        ) {
                            if (woke) {
                                Log.i(
                                    "EchoMuse",
                                    String.format(
                                        Locale.ROOT,
                                        "Wake triggered: source=%s score=%.3f peak=%.3f threshold=%.2f",
                                        wokeSource.wireName,
                                        decisionScore,
                                        peakScore,
                                        wokeThresholdPercent / 100f,
                                    ),
                                )
                            }
                            _state.update { s ->
                                s.copy(
                                    presence = presenceSnapshot,
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    soundEffectActive = soundEffectInCall,
                                    lastWakeScore = if (woke && peakScore > 0f) peakScore else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive()) {
                            if (dualListen || useCustom) customSession.reset()
                            if (dualListen || !useCustom) standardDetector?.reset()
                            onWake(generation, wokeSource)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    engine.cancelActiveCapture(e)
                    Log.w("EchoMuse", "Audio capture loop restarting after error: ${e.message}")
                    _state.update { state ->
                        val test = state.wakeTest
                        state.copy(
                            wakeListeningActive = false,
                            wakeTestSettling = false,
                            wakeTest = if (test?.running == true) test.copy(running = false, failed = true) else test,
                        )
                    }
                    delay(1500L)
                } finally {
                    if (activeRecord === record) {
                        activeRecord = null
                    }
                    try {
                        record?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        customSession?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        standardDetector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    companion object {
        private const val LIVE_TEST_DEBOUNCE_MS = 1_400L
    }
}
