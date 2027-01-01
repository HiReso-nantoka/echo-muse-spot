package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.VoiceCallEvent
import jp.nuits.muse.rtc.VideoCallEvent
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class CallCoordinatorTest {
    private val state = MutableStateFlow(EchoMuseUiState(callPhase = CallPhase.CONNECTING))
    private var active = true
    private var chimes = 0
    private val events = CallCoordinator(state, { active }, CallSilenceTimer {}) { chimes++ }

    @Test fun levelsDoNotSignalReadinessOrEndThinking() {
        events.onVideo(VideoCallEvent.AudioLevel(10, false))
        assertEquals(CallPhase.CONNECTING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.Ready)
        events.onVoice(VoiceCallEvent.WorkingChanged(true))
        events.onVoice(VoiceCallEvent.AudioLevel(5, false))
        assertEquals(CallPhase.THINKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(0, true))
        assertEquals(CallPhase.SPEAKING, state.value.callPhase)
        events.onVoice(VoiceCallEvent.AudioLevel(10, false))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)
    }

    @Test fun videoCallsShowTheCaptionsOfTheChat() {
        events.onVideoReplyLine(ReplyLine("old", "またね", true))
        events.onVideo(VideoCallEvent.Connected("udp"))
        events.onVideoUserLine(UserLine("a", "天気は?"))
        events.onVideoReplyLine(ReplyLine("b", "晴れ", false))
        events.onVideoReplyLine(ReplyLine("b", "晴れです。", true))
        events.onVideoUserLine(UserLine("c", "明日は?"))
        events.onVideoReplyLine(ReplyLine("d", "雨です。", true))
        assertEquals("天気は?\n\n晴れです。\n\n明日は?\n\n雨です。", state.value.transcriptText)
        assertEquals(listOf("天気は?", "明日は?"), state.value.transcriptUserParts.map {
            state.value.transcriptText.substring(it)
        })
    }

    @Test fun onlyCompletedVideoQuestionsExtendTheSilenceTimeout() {
        val timer = CallSilenceTimer(jp.nuits.muse.protocol.CallSilenceConfig(
            initialTimeoutMs = 100, normalTimeoutMs = 200, questionTimeoutMs = 400,
        )) {}
        val video = CallCoordinator(state, { active }, timer) {}
        video.onVideo(VideoCallEvent.Connected("udp"))
        video.onVideoReplyLine(ReplyLine("a", "Ready?", false))
        assertFalse(timer.expired(false, 0))
        assertTrue(timer.expired(false, 100))
        video.onVideoReplyLine(ReplyLine("a", "Ready?", true))
        assertFalse(timer.expired(false, 200))
        assertFalse(timer.expired(false, 400))
        assertTrue(timer.expired(false, 600))
        video.onVideoReplyLine(ReplyLine("b", "Done.", true))
        assertFalse(timer.expired(false, 700))
        assertTrue(timer.expired(false, 900))
    }

    @Test fun videoCaptionsStayWithinTheActiveCall() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        events.onVideoUserLine(UserLine("a", "またね"))
        assertEquals(CallPhase.LISTENING, state.value.callPhase)
        val before = state.value
        active = false
        events.onVideoUserLine(UserLine("b", "late"))
        events.onVideoReplyLine(ReplyLine("c", "late?", true))
        assertSame(before, state.value)
    }

    @Test fun closedAndReplacedCallsCannotUpdateTheScreenOrPlayReady() {
        events.onVideo(VideoCallEvent.Connected("udp"))
        assertEquals("udp", state.value.videoTransport)
        events.onVideo(VideoCallEvent.AudioLevel(30, true))
        assertEquals(CallPhase.SPEAKING, state.value.callPhase)
        active = false
        val before = state.value
        events.onVideo(VideoCallEvent.VideoFrame(320, 240))
        events.onVideo(VideoCallEvent.Connected("tcp"))
        assertSame(before, state.value)
        active = true
        state.value = EchoMuseUiState()
        events.onVoice(VoiceCallEvent.Ready)
        assertEquals(CallPhase.IDLE, state.value.callPhase)
        assertEquals(1, chimes)
    }

    @Test fun cachedTargetsRequireMatchingOwnerVmAndAge() {
        val target = LinkCoordinator.CachedVmTarget("a", "one", "", "", 10L)
        assertTrue(target.usableBy("a", null, 10L))
        assertTrue(target.usableBy("a", "one", 10L))
        assertFalse(target.usableBy("a", "two", 10L))
        assertFalse(target.usableBy("b", "one", 10L))
        assertFalse(target.usableBy("a", "one", 10L + 25 * 60_000L))
    }

    @Test fun soundEffectDuringListeningCallSuppressesSpeakPromptUntilEchoTailClears() {
        val listening = EchoMuseUiState(callPhase = CallPhase.LISTENING, soundEffectActive = false, transcriptText = "")
        assertFalse(listening.isSoundEffectPlayingInCall)
        assertTrue(listening.shouldShowListeningPrompt)

        val playingSound = listening.copy(soundEffectActive = true)
        assertTrue(playingSound.isSoundEffectPlayingInCall)
        assertFalse(playingSound.shouldShowListeningPrompt)

        val withCaption = listening.copy(transcriptText = "Hello")
        assertFalse(withCaption.shouldShowListeningPrompt)

        val resumed = playingSound.copy(soundEffectActive = false)
        assertFalse(resumed.isSoundEffectPlayingInCall)
        assertTrue(resumed.shouldShowListeningPrompt)
    }
}
