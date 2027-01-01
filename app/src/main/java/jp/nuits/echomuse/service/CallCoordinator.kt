package jp.nuits.echomuse.service

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.rtc.VideoCallEvent

/**
 * Turns call events into the call phase, and plays the turn sound each time it becomes the user's turn to speak.
 * [playTurn] briefly mutes the microphone, so it is skipped when the user is already talking.
 */
internal class CallCoordinator(
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val active: () -> Boolean,
    private val silenceTimer: CallSilenceTimer,
    private val soundPlaying: () -> Boolean = { false },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val playTurn: () -> Unit,
) {
    private val transcript = CallTranscript()
    /** Since when Muse has been quiet, while it is not yet certain that Muse has finished. */
    private var quietSince: Long? = null
    private var loudFrames = 0
    private var hadTurn = false

    private inline fun updateCall(change: (EchoMuseUiState) -> EchoMuseUiState) {
        _state.update { if (active() && it.callPhase != CallPhase.IDLE) change(it) else it }
    }

    private fun ready(transport: String? = null) {
        CallDiagnostics.record("call", if (transport == null) "voice_ready" else "video_ready")
        updateCall { it.copy(callPhase = CallPhase.LISTENING, videoTransport = transport ?: it.videoTransport) }
        signalTurn()
    }

    private fun speaking() {
        quietSince = null
        loudFrames = 0
    }

    private fun handOver() {
        speaking()
        updateCall { it.copy(callPhase = CallPhase.LISTENING) }
    }

    private fun signalTurn() {
        val state = _state.value
        val turn = state.callPhase == CallPhase.LISTENING && !state.hardwareMicMuted && !soundPlaying()
        if (turn && !hadTurn) playTurn()
        hadTurn = turn
    }

    private fun audioLevel(rms: Int, isSpeaking: Boolean, settleMs: Long) {
        val state = _state.value
        if (isSpeaking) {
            speaking()
            if (state.callPhase != CallPhase.SPEAKING || state.micRms != rms) {
                updateCall { it.copy(micRms = rms, callPhase = CallPhase.SPEAKING) }
            }
        } else {
            if (state.micRms != rms) updateCall { it.copy(micRms = rms) }
            if (state.callPhase == CallPhase.SPEAKING || quietSince != null) {
                val since = quietSince ?: now().also { quietSince = it }
                loudFrames = if (rms >= VOICE_RMS) loudFrames + 1 else 0
                if (loudFrames >= VOICE_FRAMES) {
                    handOver()
                    hadTurn = true
                } else if (now() - since >= settleMs) {
                    handOver()
                }
            }
        }
        signalTurn()
    }

    @Synchronized
    fun onVoice(ev: VoiceCallEvent) {
        if (!active() || _state.value.callPhase == CallPhase.IDLE) return
        when (ev) {
            is VoiceCallEvent.Ready -> ready()
            is VoiceCallEvent.WorkingChanged -> {
                val phase = _state.value.callPhase
                if (ev.working && phase != CallPhase.SPEAKING) {
                    speaking()
                    updateCall { it.copy(callPhase = CallPhase.THINKING) }
                    hadTurn = false
                } else if (!ev.working && phase == CallPhase.THINKING) {
                    quietSince = now()
                }
            }
            is VoiceCallEvent.TranscriptDelta -> {
                val text = transcript.update(ev.responseId, sanitizeDisplayText(ev.text), final = false)
                silenceTimer.reply(text.takeLast(32))
                speaking()
                updateCall { it.copy(callPhase = CallPhase.SPEAKING, transcriptText = text) }
                hadTurn = false
            }
            is VoiceCallEvent.TranscriptDone -> {
                val cleaned = sanitizeDisplayText(ev.text)
                if (cleaned.isNotEmpty()) {
                    silenceTimer.reply(cleaned)
                    val text = transcript.update(ev.responseId, cleaned, final = true)
                    updateCall { it.copy(transcriptText = text) }
                }
            }
            is VoiceCallEvent.AudioLevel -> audioLevel(ev.micRms, ev.speaking, VOICE_SETTLE_MS)
            is VoiceCallEvent.PlaybackFlushed -> {
                handOver()
                signalTurn()
            }
            is VoiceCallEvent.ResponseStarted,
            is VoiceCallEvent.ResponseDone,
            is VoiceCallEvent.AudioChunk,
            VoiceCallEvent.InputSuppressed -> Unit
        }
    }

    @Synchronized
    fun onVideo(ev: VideoCallEvent) {
        if (!active() || _state.value.callPhase == CallPhase.IDLE) return
        when (ev) {
            is VideoCallEvent.Connected -> ready(ev.transport)
            is VideoCallEvent.VideoFrame -> updateCall {
                if (it.liveVideoWidth == ev.width && it.liveVideoHeight == ev.height) it
                else it.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
            }
            is VideoCallEvent.AudioLevel -> audioLevel(ev.micRms, ev.speaking, VIDEO_SETTLE_MS)
        }
    }

    companion object {
        /** A voice call holds the microphone until the whole reply has played, so a short check is enough. */
        const val VOICE_SETTLE_MS = 300L

        /** A video call only tells sound from silence, so pauses inside a reply must not look like its end. */
        const val VIDEO_SETTLE_MS = 1_000L

        private const val VOICE_RMS = 1_200
        private const val VOICE_FRAMES = 3
    }
}

internal class CallTranscript {
    private val responses = linkedMapOf<String, String>()
    private var anonymous = 0L

    fun update(id: String?, text: String, final: Boolean): String {
        val key = id?.let { "id:$it" } ?: "anonymous:$anonymous"
        responses[key] = (if (final) text else responses[key].orEmpty() + text).takeLast(2400)
        if (id == null && final) anonymous++
        while (responses.size > 1 && responses.values.drop(1).sumOf { it.length + 2 } >= 2400)
            responses.remove(responses.keys.first())
        return responses.values.joinToString("\n\n").takeLast(2400)
    }
}

internal fun sanitizeDisplayText(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
        }
    }
