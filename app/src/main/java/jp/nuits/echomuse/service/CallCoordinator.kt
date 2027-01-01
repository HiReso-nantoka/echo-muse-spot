package jp.nuits.echomuse.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.rtc.VideoCallEvent

internal class CallCoordinator(
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val active: () -> Boolean,
    private val silenceTimer: CallSilenceTimer,
    private val playReady: () -> Unit,
) {
    private val transcript = CallTranscript()

    private inline fun updateCall(change: (EchoMuseUiState) -> EchoMuseUiState) {
        _state.update { if (active() && it.callPhase != CallPhase.IDLE) change(it) else it }
    }

    private fun ready(transport: String? = null) {
        CallDiagnostics.record("call", if (transport == null) "voice_ready" else "video_ready")
        playReady()
        updateCall { it.copy(callPhase = CallPhase.LISTENING, videoTransport = transport ?: it.videoTransport) }
    }

    private fun audioLevel(rms: Int, speaking: Boolean) = updateCall { state ->
        val phase = when {
            speaking -> CallPhase.SPEAKING
            state.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
            else -> state.callPhase
        }
        if (state.micRms == rms && state.callPhase == phase) state
        else state.copy(micRms = rms, callPhase = phase)
    }

    fun onVoice(ev: VoiceCallEvent) {
        if (!active() || _state.value.callPhase == CallPhase.IDLE) return
        when (ev) {
            is VoiceCallEvent.Ready -> ready()
            is VoiceCallEvent.WorkingChanged -> updateCall { state ->
                when {
                    ev.working && state.callPhase != CallPhase.SPEAKING -> state.copy(callPhase = CallPhase.THINKING)
                    !ev.working && state.callPhase == CallPhase.THINKING -> state.copy(callPhase = CallPhase.LISTENING)
                    else -> state
                }
            }
            is VoiceCallEvent.TranscriptDelta -> {
                val text = transcript.update(ev.responseId, sanitizeDisplayText(ev.text), final = false)
                silenceTimer.reply(text.takeLast(32))
                updateCall { it.copy(callPhase = CallPhase.SPEAKING, transcriptText = text) }
            }
            is VoiceCallEvent.TranscriptDone -> {
                val cleaned = sanitizeDisplayText(ev.text)
                if (cleaned.isNotEmpty()) {
                    silenceTimer.reply(cleaned)
                    val text = transcript.update(ev.responseId, cleaned, final = true)
                    updateCall { it.copy(transcriptText = text) }
                }
            }
            is VoiceCallEvent.AudioLevel -> audioLevel(ev.micRms, ev.speaking)
            is VoiceCallEvent.PlaybackFlushed -> updateCall { it.copy(callPhase = CallPhase.LISTENING) }
            is VoiceCallEvent.ResponseStarted,
            is VoiceCallEvent.ResponseDone,
            is VoiceCallEvent.AudioChunk,
            VoiceCallEvent.InputSuppressed -> Unit
        }
    }

    fun onVideo(ev: VideoCallEvent) {
        if (!active() || _state.value.callPhase == CallPhase.IDLE) return
        when (ev) {
            is VideoCallEvent.Connected -> ready(ev.transport)
            is VideoCallEvent.VideoFrame -> updateCall {
                if (it.liveVideoWidth == ev.width && it.liveVideoHeight == ev.height) it
                else it.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
            }
            is VideoCallEvent.AudioLevel -> audioLevel(ev.micRms, ev.speaking)
        }
    }

    fun onVideoUserLine(line: UserLine) {
        // A new subscription could repeat messages from before the call.
        if (!active() || _state.value.callPhase !in talking) return
        transcript.user(line)
        showTranscript()
    }

    /** What Muse replied in a video call. The text can arrive at another time than the voice. */
    fun onVideoReplyLine(line: ReplyLine) {
        if (!active() || _state.value.callPhase !in talking) return
        if (line.done) silenceTimer.reply(line.text)
        transcript.update(line.id, line.text, final = true)
        showTranscript()
    }

    private fun showTranscript() = updateCall {
        val (text, userParts) = transcript.snapshot()
        it.copy(transcriptText = text, transcriptUserParts = userParts)
    }

    private companion object {
        val talking = setOf(CallPhase.LISTENING, CallPhase.THINKING, CallPhase.SPEAKING)
    }
}

/** The captions of a call, oldest first. */
internal class CallTranscript {
    private class Entry(val user: Boolean, val text: String)

    private val entries = linkedMapOf<String, Entry>()
    private var anonymous = 0L

    /** Returns the text of all captions. */
    @Synchronized
    fun update(id: String?, text: String, final: Boolean): String {
        val key = id?.let { "id:$it" } ?: "anonymous:$anonymous"
        put(key, user = false, if (final) text else entries[key]?.text.orEmpty() + text)
        if (id == null && final) anonymous++
        return snapshot().first
    }

    @Synchronized
    fun user(line: UserLine) = put("user:${line.id}", user = true, line.text)

    private fun put(key: String, user: Boolean, text: String) {
        entries[key] = Entry(user, text.takeLast(MAX_CHARS))
        while (entries.size > 1 && entries.values.drop(1).sumOf { it.text.length + SEPARATOR.length } >= MAX_CHARS)
            entries.remove(entries.keys.first())
    }

    /** The text of all captions, and the parts of it that the user said. */
    @Synchronized
    fun snapshot(): Pair<String, List<IntRange>> {
        val full = entries.values.joinToString(SEPARATOR) { it.text }
        val cut = maxOf(0, full.length - MAX_CHARS)
        var start = -cut
        val parts = buildList {
            for (entry in entries.values) {
                val end = start + entry.text.length
                if (entry.user && end > 0) add(maxOf(0, start) until end)
                start = end + SEPARATOR.length
            }
        }
        return full.substring(cut) to parts
    }

    private companion object {
        const val MAX_CHARS = 2400
        const val SEPARATOR = "\n\n"
    }
}

internal fun sanitizeDisplayText(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
        }
    }
