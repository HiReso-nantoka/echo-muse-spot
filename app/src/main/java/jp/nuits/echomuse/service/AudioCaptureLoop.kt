package jp.nuits.echomuse.service

import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.muse.wakeword.WakeWordBacklogException
import jp.nuits.echomuse.wake.Enrollment
import jp.nuits.echomuse.wake.FamilyWake
import jp.nuits.echomuse.wake.WakeAudio
import java.util.concurrent.atomic.AtomicLong

/** Each detector reset also invalidates any detection still waiting to start a call. */
internal class WakeCallGuard {
    private val revision = AtomicLong()
    val generation get() = revision.get()
    fun reset() { revision.incrementAndGet() }

    // Both registration and the decision to hang up run under the service's call lock.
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

internal class AudioCaptureLoop(
    private val scope: CoroutineScope,
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val preRollBuffer: PreRollFrameBuffer,
    private val wakeCalls: WakeCallGuard,
    private val familyWake: () -> FamilyWake,
    private val isCallActive: () -> Boolean,
    private val canListen: () -> Boolean,
    private val onWake: (Long) -> Unit,
    private val onOverflow: () -> Unit,
) {
    private var audioLoopJob: Job? = null

    fun ensureAudioLoop() {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AndroidMic24kCapture? = null
                val family = familyWake()
                var detector: WakeAudio? = null
                try {
                    detector = WakeAudio(family)
                    record = AndroidMic24kCapture()

                    val frameShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES)
                    var silentSamples = 0
                    val muteSamples = RealtimeVoiceCall.SAMPLE_RATE * 600 / 1000
                    var detectorGeneration = -1L
                    var measurement: WakeMeasurement? = null
                    var enrollment: Enrollment? = null

                    while (isActive && _state.value.hasMicPermission) {
                        val generation = wakeCalls.generation
                        val pcmBytes = record.nextFrame()
                        val nowElapsed = SystemClock.elapsedRealtime()
                        silentSamples = if (pcmBytes.all { it == 0.toByte() }) {
                            (silentSamples + pcmBytes.size / 2).coerceAtMost(muteSamples)
                        } else 0
                        val hwMuted = silentSamples >= muteSamples

                        val callActive = isCallActive()
                        if (callActive) {
                            try {
                                preRollBuffer.pushFrame(pcmBytes, nowElapsed)
                            } catch (_: WakeWordBacklogException) {
                                onOverflow()
                                continue
                            }
                        }

                        val curState = _state.value
                        if (generation != wakeCalls.generation) continue
                        val request = curState.wakeTest?.takeIf { it.running }
                        val enrollmentRequest = family.recording.get()?.takeIf { curState.wakeTuning }
                        if (detectorGeneration != generation || measurement?.request !== request ||
                            enrollment !== enrollmentRequest) {
                            enrollment = enrollmentRequest
                            // Between samples keep the loaded networks idle. Reset on the next
                            // recording, test or return to standby, without reloading for every clip.
                            if (!curState.wakeDataError && (!curState.wakeTuning || request != null || enrollment != null)) {
                                val model = family.trial?.takeIf { request != null } ?: family.store.library.active?.model
                                val threshold = (request?.threshold ?: curState.wakeThreshold) / 100f
                                detector.select(model, threshold, enrollment != null)
                            }
                            detectorGeneration = generation
                            measurement = request?.let { WakeMeasurement(it) }
                        }

                        val inCooldown = nowElapsed < curState.postHangupGuardUntilElapsedMs
                        val shouldDetect = !curState.wakeDataError && !curState.wakeTuning && !callActive && canListen() &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted

                        var woke = false
                        if (enrollment != null && (hwMuted || callActive)) {
                            enrollment.result.completeExceptionally(IllegalStateException("Microphone unavailable"))
                        } else if (shouldDetect || measurement != null || enrollment != null) {
                            val readTotal = pcmBytes.size / 2
                            ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
                                .asShortBuffer().get(frameShorts, 0, readTotal)
                            val hit = detector.feed24k(frameShorts, readTotal, enrollment)
                            val test = measurement
                            if (test != null) {
                                val result = when {
                                    hwMuted || callActive -> test.request.copy(running = false, failed = true)
                                    test.append(detector.takePeakWindowMean(), hit) -> test.result(detector.takePeakScore())
                                    else -> null
                                }
                                if (result != null) {
                                    _state.update { it.finishWakeTest(test.request, result) }
                                }
                            } else if (enrollment == null) {
                                woke = hit
                            }
                        }

                        // Do not concatenate speech separated by a call or a muted interval.
                        if (curState.wakeListeningActive && !shouldDetect) detectorGeneration = -1L
                        val cur = _state.value
                        if (woke || cur.wakeListeningActive != shouldDetect || cur.hardwareMicMuted != hwMuted) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            if (woke) {
                                val decision = detector.takePeakWindowMean()
                                Log.i(
                                    "EchoMuse",
                                    String.format(
                                        java.util.Locale.ROOT,
                                        "Wake triggered: score=%.3f peak=%.3f threshold=%.2f",
                                        decision,
                                        score,
                                        curState.wakeThreshold / 100f,
                                    ),
                                )
                            }
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive()) {
                            detectorGeneration = -1L
                            onWake(generation)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    family.recording.get()?.result?.completeExceptionally(e)
                    Log.w("EchoMuse", "Audio capture loop restarting after error: ${e.message}")
                    _state.update { state ->
                        val test = state.wakeTest
                        state.copy(
                            wakeListeningActive = false,
                            wakeTest = if (test?.running == true) test.copy(running = false, failed = true) else test,
                        )
                    }
                    delay(1500L)
                } finally {
                    try {
                        record?.close()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
