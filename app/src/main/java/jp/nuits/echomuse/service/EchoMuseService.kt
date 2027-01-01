package jp.nuits.echomuse.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.R
import jp.nuits.echomuse.audio.EarconPlayer
import jp.nuits.echomuse.audio.WakeCuePlayer
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.muse.audio.AndroidPcm24kTrack
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.PlaybackEchoGuard
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import jp.nuits.muse.ble.AndroidBlePairingServer
import jp.nuits.muse.protocol.AuthRejectionGate
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.CallSilenceConfig
import jp.nuits.muse.protocol.CallSilenceTimer
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.CommandSlots
import jp.nuits.muse.protocol.DEFAULT_OVERALL_GRACE_SEC
import jp.nuits.muse.protocol.DeviceDescription
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.MuseVmEntry
import jp.nuits.muse.protocol.EndCallResult
import jp.nuits.muse.protocol.RealtimeCall
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.SavedPairingState
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.chat
import jp.nuits.muse.protocol.streamTts
import jp.nuits.muse.protocol.sendEndCall
import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.video.AndroidH264SurfaceDecoder
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.customwake.WakeProfile
import jp.nuits.echomuse.customwake.WakeSensitivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private const val CALL_OVERALL_GRACE_SEC = DEFAULT_OVERALL_GRACE_SEC
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()
    private val _wakeLiveTelemetry = MutableStateFlow(WakeLiveTelemetry())
    val wakeLiveTelemetry: StateFlow<WakeLiveTelemetry> = _wakeLiveTelemetry.asStateFlow()
    @Volatile
    private var standardLiveTestCutoff: Int? = null
    @Volatile
    private var liveTestSuppressedUntilMs: Long = 0L
    internal val commandPermissions = CommandPermissions()

    private var appContext: Context? = null

    private fun s(resId: Int, fallback: String): String = AppStrings.get(appContext, resId, fallback)

    private fun sf(resId: Int, fallback: String, vararg args: Any): String =
        AppStrings.format(appContext, resId, fallback, *args)

    private fun mainChatNames(): Set<String> =
        setOfNotNull(appContext?.getString(R.string.chat_main), appContext?.getString(R.string.chat_main_full))

    private var store: GadgetStateStore? = null
    private var storeDir: File? = null
    @Volatile
    private var activeProfileSlot: String = "A"

    // Wake routing table (standard/custom phrase -> profile A/B and/or chat).
    // Device-level, like active-profile.txt, because rows reference both
    // profiles. Empty rows keep the previous single-phrase behaviour.
    @Volatile
    private var wakeRoutesState: WakeRoutes = WakeRoutes()

    private fun wakeRoutesFile(ctx: Context): File = File(ctx.filesDir, WakeRouteStore.FILE)

    // Profile A keeps the original directory so existing pairing/token carry over
    // untouched. Profile B is a fully separate GadgetStateStore directory, so it
    // gets its own identity, SDK token, pairing, avatar cache and chat targets.
    private fun profileDir(ctx: Context, slot: String): File =
        File(ctx.filesDir, if (slot == "B") "musegadget-b" else "musegadget")

    private fun readActiveProfileSlot(ctx: Context): String = try {
        if (File(ctx.filesDir, "active-profile.txt").readText().trim() == "B") "B" else "A"
    } catch (_: Exception) {
        "A"
    }

    private fun otherProfileUsername(ctx: Context, slot: String): String = try {
        val other = if (slot == "B") "A" else "B"
        GadgetStateStore(profileDir(ctx, other)).loadPairing()?.username ?: ""
    } catch (_: Exception) {
        ""
    }
    private val soundPlayerLock = Any()
    private val soundInterruptions = AtomicLong()
    private val commandSlots = CommandSlots()
    private var soundPlayer: SoundPlayer? = null
    internal var soundPlayerFactory: () -> SoundPlayer = ::AlarmSoundPlayer
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private val nextControlSessionSeq = AtomicLong(0L)
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
        val seq: Long,
    )

    /**
     * One account profile's always-on control link. Both A and B run a
     * link loop; [activeProfileSlot] only selects whose snapshot is shown
     * and whose commands may drive the display/speaker. Switching is a
     * display swap, not a disconnect/reconnect.
     */
    private class ProfileRuntime(val slot: String, val dir: File, val store: GadgetStateStore) {
        @Volatile var linkJob: Job? = null
        @Volatile var stopDeferred: CompletableDeferred<Unit>? = null
        val controlLink = AtomicReference<OwnedControlSession?>(null)
        @Volatile var ownerKey: String = ""
        @Volatile var avatarSyncJob: Job? = null
        @Volatile var snapshot: ProfileDisplaySnapshot = ProfileDisplaySnapshot()
        // Per-profile liveness for the watchdog. The old watchdog only
        // watched the displayed profile and restarted both loops, so a
        // stuck hidden profile was invisible and a healthy profile was
        // needlessly kicked whenever the shown one was down.
        @Volatile var disconnectedSinceMs: Long = 0L
        @Volatile var lastWatchdogRestartMs: Long = 0L
        @Volatile var linkGeneration: Long = 0L
        // Session sequence the current loop will accept registrations
        // from; Long.MIN_VALUE blocks a just-restarted loop's old session.
        @Volatile var acceptingSessionSeq: Long? = null
        val commandSlots = CommandSlots()
    }

    private val profileRuntimes = mutableMapOf<String, ProfileRuntime>()

    @Synchronized
    private fun profileRuntime(ctx: Context, slot: String): ProfileRuntime =
        profileRuntimes.getOrPut(slot) {
            val dir = profileDir(ctx, slot)
            ProfileRuntime(slot, dir, GadgetStateStore(dir))
        }

    private fun profileRuntimeOrNull(slot: String): ProfileRuntime? =
        synchronized(this) { profileRuntimes[slot] }

    private fun runtimeForOwner(ownerKey: String): ProfileRuntime? {
        val ctx = appContext ?: return null
        return listOf("A", "B").map { profileRuntime(ctx, it) }
            .firstOrNull { it.store.loadPairing()?.pairingId == ownerKey }
    }

    private fun slotForOwner(ownerKey: String): String? = runtimeForOwner(ownerKey)?.slot

    private fun isActiveOwner(ownerKey: String): Boolean =
        store?.matchesPairing(ownerKey) == true

    private fun connectedOwnerKeys(): Set<String> =
        synchronized(this) { profileRuntimes.values.toList() }
            .mapNotNull { rt ->
                rt.controlLink.get()?.takeIf { it.session.isReadyAndOpen }?.ownerKey
            }.toSet()

    private fun captureDisplaySnapshot(slot: String) {
        val rt = profileRuntimeOrNull(slot) ?: return
        val st = _state.value
        if (st.activeProfile != slot) return
        rt.snapshot = ProfileDisplaySnapshot(
            ownerKey = st.pairedOwnerKey,
            museName = st.museName,
            pairedUsername = st.pairedUsername,
            chats = st.chats,
            avatarAssets = st.avatarAssets,
            pinnedNotice = st.pinnedNotice,
            workStatus = st.workStatus,
            notifyStatus = st.notifyStatus,
            notifyResult = st.notifyResult,
            suspendedVmId = st.suspendedVmId,
        )
        rt.ownerKey = st.pairedOwnerKey
    }

    private fun GadgetStateStore.matchesPairing(pairingId: String): Boolean =
        loadPairing()?.pairingId == pairingId

    private fun obtainSoundPlayer(): SoundPlayer = synchronized(soundPlayerLock) {
        val current = soundPlayer
        if (current != null && current.state != SoundPlayer.State.CLOSED) {
            current
        } else {
            soundPlayerFactory().also { soundPlayer = it }
        }
    }

    internal val runtimeSoundPlayer: SoundPlayer = object : SoundPlayer {
        override val interruptions get() = soundInterruptions.get()
        override val state: SoundPlayer.State
            get() {
                if (isMediaMuted()) return SoundPlayer.State.MUTED
                return synchronized(soundPlayerLock) {
                    soundPlayer?.state?.takeIf { it != SoundPlayer.State.CLOSED } ?: SoundPlayer.State.IDLE
                }
            }

        override fun isPlayingOrInEchoTail(nowElapsedMs: Long): Boolean =
            synchronized(soundPlayerLock) {
                soundPlayer?.takeIf { it.state != SoundPlayer.State.CLOSED }
                    ?.isPlayingOrInEchoTail(nowElapsedMs) == true
            }

        override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int =
            obtainSoundPlayer().play(mp3, limitMs) {
                if (isMediaMuted()) throw CommandFailure("muted", "Sound is muted")
                beforeStart()
                if (isCallActive) {
                    _state.update { if (isCallActive && !it.soundEffectActive) it.copy(soundEffectActive = true) else it }
                }
            }
    }

    /** Speaker belongs to the shown profile; hidden profile sound.play is refused. */
    private fun soundPlayerFor(ownerKey: String): SoundPlayer = object : SoundPlayer {
        override val interruptions get() = runtimeSoundPlayer.interruptions
        override val state: SoundPlayer.State
            get() = if (isActiveOwner(ownerKey)) runtimeSoundPlayer.state else SoundPlayer.State.MUTED
        override fun isPlayingOrInEchoTail(nowElapsedMs: Long): Boolean =
            runtimeSoundPlayer.isPlayingOrInEchoTail(nowElapsedMs)
        override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
            if (!isActiveOwner(ownerKey)) {
                throw CommandFailure(
                    "inactive_profile",
                    "This Muse profile is connected but not shown on the device; sound.play runs only for the shown profile.",
                )
            }
            return runtimeSoundPlayer.play(mp3, limitMs, beforeStart)
        }
    }

    internal fun shouldMuteCallMicForSound(): Boolean =
        shouldMuteCallMicForSound(nowElapsedMs = SystemClock.elapsedRealtime())

    internal fun shouldMuteCallMicForSound(
        nowElapsedMs: Long,
        player: SoundPlayer? = synchronized(soundPlayerLock) { soundPlayer },
        captureStartElapsedMs: Long = nowElapsedMs,
    ): Boolean = soundEchoGuard.overlaps(player, captureStartElapsedMs, nowElapsedMs)

    internal fun callSilenceConfigFor(
        wakeGeneration: Long?,
        naming: Boolean = false,
    ): CallSilenceConfig =
        // Spot fork (beta.12): longer silence timeouts than upstream
        // (initial 20s instead of 5/7s, normal 45s, question 90s), now
        // expressed through the SDK CallSilenceConfig instead of the old
        // reflection-based SilenceTimeoutExtender.
        CallSilenceConfig(
            initialTimeoutMs = SPOT_INITIAL_SILENCE_MS,
            normalTimeoutMs = SPOT_NORMAL_SILENCE_MS,
            questionTimeoutMs = SPOT_QUESTION_SILENCE_MS,
        )

    private fun isMediaMuted(): Boolean {
        val audio = appContext?.getSystemService(AudioManager::class.java) ?: return false
        return audio.isStreamMute(AudioManager.STREAM_ALARM) || audio.getStreamVolume(AudioManager.STREAM_ALARM) == 0
    }

    internal fun closeSoundPlayer(
        clearEchoTail: Boolean = false,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) {
        val current = synchronized(soundPlayerLock) {
            soundInterruptions.incrementAndGet()
            val active = soundPlayer.also { soundPlayer = null }
            if (clearEchoTail) {
                soundEchoGuard.clear()
                _state.update { if (it.soundEffectActive) it.copy(soundEffectActive = false) else it }
            } else if (active?.isPlayingOrInEchoTail(nowElapsedMs) == true) {
                soundEchoGuard.isActive(busy = true, nowElapsedMs = nowElapsedMs)
            }
            active
        }
        try {
            (current as? Closeable)?.close()
        } catch (_: Exception) {
        }
    }

    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallJob: Job? = null
    @Volatile
    private var closingCallJob: Job? = null

    // Both profiles stay paired/connected, so an end-call retry for the
    // hidden profile remains valid after a display switch.
    private val pendingEndCalls = PendingEndCalls(currentOwner = { null })
    // Text as shown, so the warning is still recognized after a device locale change.
    @Volatile
    private var endWarningText: String = ""
    private val endCallFlushMutex = Mutex()

    private val links = LinkCoordinator(
        scope, { store }, { _state.value.linkConnected }, { isCallActive },
        ::isNetworkOnline, ::buildDeviceDescription,
        storeForOwner = { owner -> runtimeForOwner(owner)?.store },
        connectedOwners = ::connectedOwnerKeys,
    )
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 190L
    private const val TURN_CHIME_MUTE_MS = 250L
    private const val END_CHIME_MUTE_MS = 470L
    private const val CUE_ECHO_TAIL_MS = 80L
    private const val SOUND_ECHO_TAIL_MS = 220L
    private const val ENROLLMENT_HANDOFF_REASON = "enrollment_handoff"
    private const val SPOT_INITIAL_SILENCE_MS = 20_000L
    private const val SPOT_NORMAL_SILENCE_MS = 45_000L
    private const val SPOT_QUESTION_SILENCE_MS = 90_000L
    private const val NAME_SET = "name.set"
    private const val NAMING_LINK_WAIT_MS = 10_000L
    private const val NAMING_REPLY_TIMEOUT_MS = 20_000L
    private const val NAMING_SPEECH_TIMEOUT_MS = 12_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

    private val soundEchoGuard = PlaybackEchoGuard(SOUND_ECHO_TAIL_MS)

    @Volatile
    private var currentCall: RealtimeCall? = null
    private var avatarSyncJob: Job? = null
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val wakeCalls = WakeCallGuard()
    internal var wakeEngine: WakeEngine? = null
        private set

    internal fun requireWakeEngine(): WakeEngine = checkNotNull(wakeEngine) { "WakeEngine not initialized" }

    private val wakeCommandController = WakeCommandController(
        engineProvider = { wakeEngine },
        standardWakeLabel = { s(R.string.wake_default, "Hey Muse") },
        defaultMemberLabel = { num -> sf(R.string.cw_member_default, "Member %1\$d", num) },
        onEnrollmentRequested = ::onWakeEnrollmentRequested,
        onMemberRemovedRetrain = { trainInBackground(it) },
        onAllMembersRemoved = {
            cancelTraining()
            clearCustomTrainedSignature()
        },
        onStandardSelected = { synchronized(trainingLock) { selectWhenTrained = false } },
        routesProvider = { wakeRoutesState },
        onSetRoute = { source, route -> setWakeRoute(source, route) },
    )

    private val trainingLock = Any()
    private var activeTrainingJob: Job? = null
    private var runningTrainingJob: Job? = null
    private var selectWhenTrained = false
    private var trainingPaused = false

    /** Trains in the background and keeps going when the screen that started it is closed. */
    fun trainInBackground(modelNumber: Int, select: Boolean = false) {
        val engine = wakeEngine ?: return
        val oldActive: Job?
        val previous: Job?
        val job: Job
        synchronized(trainingLock) {
            oldActive = activeTrainingJob
            previous = runningTrainingJob
            selectWhenTrained = selectWhenTrained || select
            trainingPaused = false
            _state.update { it.copy(trainingPercent = 0, trainingFailed = false) }
            job = scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                try {
                    previous?.join()
                    ensureActive()
                    synchronized(trainingLock) {
                        if (activeTrainingJob !== self) return@launch
                        _state.update { it.copy(trainingPercent = 0, trainingFailed = false) }
                    }
                    val profile = engine.store.library.profileOrNull(modelNumber) ?: run {
                        synchronized(trainingLock) { if (activeTrainingJob === self) selectWhenTrained = false }
                        return@launch
                    }
                    val level = profile.sensitivityLevel
                        .coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)
                    val candidate = engine.trainOnDevice(modelNumber = modelNumber) { percent ->
                        if (isActive) {
                            synchronized(trainingLock) {
                                if (activeTrainingJob === self) {
                                    _state.update { it.copy(trainingPercent = percent) }
                                }
                            }
                        }
                    }
                    ensureActive()
                    if (engine.store.library.profileOrNull(modelNumber) == null) {
                        synchronized(trainingLock) { if (activeTrainingJob === self) selectWhenTrained = false }
                        return@launch
                    }
                    val cutoff = WakeSensitivity.thresholdForLevel(candidate.evaluation.recommendedThreshold, level)
                    val shouldSelect = synchronized(trainingLock) {
                        if (activeTrainingJob !== self) return@launch
                        selectWhenTrained.also { selectWhenTrained = false }
                    }
                    val updated = engine.applyTrainedCandidate(candidate, cutoff, level, select = shouldSelect)
                    markCustomProfileTrained(updated.profile(modelNumber), updated.householdSounds.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Wake-word training failed: ${t.message}")
                    synchronized(trainingLock) {
                        if (activeTrainingJob === self) {
                            selectWhenTrained = false
                            _state.update { it.copy(trainingPercent = null, trainingFailed = true) }
                        }
                    }
                } finally {
                    synchronized(trainingLock) {
                        if (runningTrainingJob === self) runningTrainingJob = null
                        if (activeTrainingJob === self) {
                            activeTrainingJob = null
                            _state.update { it.copy(trainingPercent = null) }
                        }
                    }
                }
            }
            activeTrainingJob = job
            runningTrainingJob = job
        }
        oldActive?.cancel()
        previous?.cancel()
        job.start()
    }

    /** Training competes with recording for the processor, so it stops first and [resumeTraining] starts it again. */
    fun pauseTraining() {
        val toCancel = synchronized(trainingLock) {
            trainingPaused = trainingPaused || activeTrainingJob != null || _state.value.trainingPercent != null
            activeTrainingJob.also {
                activeTrainingJob = null
                _state.update { s -> s.copy(trainingPercent = null, trainingFailed = false) }
            }
        }
        toCancel?.cancel()
    }

    fun resumeTraining() {
        val shouldResume = synchronized(trainingLock) {
            trainingPaused.also { trainingPaused = false }
        }
        if (!shouldResume) return
        wakeEngine?.store?.library?.primaryCustomProfile()?.let { trainInBackground(it.number) }
    }

    /** Stops training permanently when all custom wake-word profiles are cleared or reset. */
    fun cancelTraining() {
        val (active, running) = synchronized(trainingLock) {
            selectWhenTrained = false
            trainingPaused = false
            val pair = activeTrainingJob to runningTrainingJob
            activeTrainingJob = null
            _state.update { it.copy(trainingPercent = null, trainingFailed = false) }
            pair
        }
        active?.cancel()
        running?.cancel()
    }

    internal suspend fun awaitCallClosed() {
        closingCallJob?.join()
    }

    /** Switches between "Hey Muse" and the custom wake word, training the custom one first when needed. */
    fun useCustomWake(custom: Boolean) {
        val engine = wakeEngine ?: return
        val profile = engine.store.library.primaryCustomProfile()
        when {
            !custom || profile == null -> {
                synchronized(trainingLock) { selectWhenTrained = false }
                engine.selectProfile(null)
            }
            profile.model != null -> engine.selectProfile(profile.number)
            else -> trainInBackground(profile.number, select = true)
        }
    }

    private val capture = AudioCaptureLoop(
        scope = scope,
        _state = _state,
        preRollBuffer = preRollBuffer,
        wakeCalls = wakeCalls,
        wakeEngine = ::requireWakeEngine,
        isCallActive = { isCallActive },
        canListen = { closingCallJob?.isCompleted != false && !pendingEndCalls.paused && _state.value.naming == null },
        muteCallInput = { captureStart, now ->
            shouldMuteCallMicForSound(nowElapsedMs = now, captureStartElapsedMs = captureStart)
        },
        standardLiveTestThreshold = { standardLiveTestCutoff },
        suppressLiveUntilMs = { liveTestSuppressedUntilMs },
        onLiveTelemetry = { _wakeLiveTelemetry.value = it },
        wakeRoutes = { wakeRoutesState },
        standardThreshold = { getStandardWakeThreshold() },
        onWake = { generation, source -> startRoutedVoiceCall(generation, source) },
    ) {
        hangupCall("input_overflow")
        _state.update {
            it.copy(
                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                errorMessage = s(R.string.error_input_overflow, "Recording buffer limit exceeded while waiting for call connection"),
            )
        }
    }

    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private fun deviceGuide(firstMsg: String): String = """# Amazon Echo Show 5 (2nd Gen)

Echo Muse on LineageOS 18.1 (Echo Show 5 960x480 / Echo Spot round 480), local wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Echo Muse can start realtime voice and video calls in side chats. The first text message creates the chat. Echo Muse then targets it by thread ID when starting a call. Users do not need to supply IDs. Never speak IDs.
- When asked to use a side chat for calls, check `chat.list` for local names. For an existing name use `chat.switch`. To return to main, switch to Main. Use `chat.current` to distinguish the active call from the next one.
- A side chat created in the app/browser is not in `chat.list` until registered. If you know its UUID, call `chat.register_existing` {name, thread_id, select:true}; no message is sent.
- For a new side chat, ask for any missing local name and whether to use it for future calls. Explain that creation sends "$firstMsg" to the new chat and ask permission. If declined, stop. Only after explicit consent call `chat.create` with confirmed=true and select=true for a requested switch (select=false for creation only).
- "Use a side chat called Living Room from next time" means select it for future calls. Report success only from the result; never retry a failed creation.
- Changing the destination keeps the live call in its original chat. Tell the user to end the call and say their configured wake word or tap to start the next one. The selection persists. History is not copied.
- Supports `echomuse.health` to inspect `app_version`, `sdk_version`, `custom_wake_version`, uptime, memory, and wake-word status.
- Supports `display.card` to pin or clear a short reminder or status note on the ambient clock screen.
- Push `status.set_work` {working:true, text:"<summary>"} for long background work; update on phase changes, {working:false} when done (TTL 15 min).
- Push `status.set_notify` {level:"card"|"important"|"info"|"clear"}: ring blinks 2 min, then dim badge + reblink; tap snoozes 10 min. Physical LED time-boxed (physical_led_seconds, default 120), suppressed in calls/listening. Optional card_id/title/body/actions (max 3 {id,label}); read tap via `status.get_notify`. A tap cannot press a platform approval card.
- Space settings: compare revision via `settings.get_space_state`; only when newer push `settings.apply_space` {revision, updatedAt, settings}.
- Two Muse profiles stay connected; only one is shown. Profile-scoped commands (chat.*, status.*, display.card, settings.*) work for either and appear when that profile is shown. Speaker/display/media/wake commands from the hidden profile return inactive_profile.
- Supports `sound.play` to play an MP3 file stored on this VM (up to 512 KiB and 30 seconds).
- `audio.set_volume` (media), `audio.set_alarm_volume` (alarm/sound.play), `display.set_brightness`: integer percent 0-100.
- Use `media.play`, `media.pause`, `media.next`, `media.previous`, and `media.now_playing` for the active Android media player. Use pause for stop requests. These commands cannot launch a player.
${WakeCommandController.deviceGuideSection(s(R.string.wake_default, "Hey Muse"))}
- On permission_required, explain the requested access and ask the user to allow it and return to Echo Muse. On permission_pending, wait for the user. Do not repeat the command or claim success. The device retries once on return and displays the result locally."""

    @Volatile private var lastConnectedElapsedMs: Long = SystemClock.elapsedRealtime()
    @Volatile private var lastWatchdogRestartMs: Long = 0L
    private var watchdogJob: Job? = null
    private var networkCallbackRegistered = false

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        DiagLog.init(ctx)
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                activeProfileSlot = readActiveProfileSlot(ctx)
                // A damaged routing file falls back to no routing (the
                // previous behaviour) rather than guessing a destination.
                wakeRoutesState = WakeRouteStore.load(wakeRoutesFile(ctx)) ?: WakeRoutes().also {
                    DiagLog.log("wake routes unreadable; routing disabled")
                }
                WakeCuePlayer.onCuePlayback = { durationMs ->
                    soundEchoGuard.suppressFor(durationMs + CUE_ECHO_TAIL_MS)
                }
                val engine = WakeEngine(
                    context = ctx,
                    onLibraryChanged = ::refreshFamilySettings,
                )
                runCatching { engine.verifyRequiredAssets() }
                    .onFailure { Log.e(TAG, "Custom wake-word assets missing: ${it.message}") }
                wakeEngine = engine
                val prefs = ctx.getSharedPreferences("wake", Context.MODE_PRIVATE)
                val wakeEnabled = prefs.getBoolean("enabled", true)
                val minutes = ctx.getSharedPreferences("call", Context.MODE_PRIVATE)
                    .getInt("limitMinutes", _state.value.callLimitMinutes)
                if (engine.store.loadFailed) {
                    _state.update { it.copy(wakeDataError = true, wakeWordEnabled = false, callLimitMinutes = minutes) }
                } else {
                    _state.update { it.copy(wakeWordEnabled = wakeEnabled, callLimitMinutes = minutes) }
                    refreshFamilySettings()
                }
                // Both profiles get a runtime/link loop from boot; the
                // active one is only the display selection.
                profileRuntime(ctx, "A")
                profileRuntime(ctx, "B")
                val active = profileRuntime(ctx, activeProfileSlot)
                storeDir = active.dir
                store = active.store
            }
        }
        refreshStateFromDisk()
        val space = SpaceSettings.current(ctx)
        _state.update {
            it.copy(
                activeProfile = activeProfileSlot,
                otherProfileUsername = otherProfileUsername(ctx, activeProfileSlot),
                wakeRoutes = wakeRoutesState,
                spaceSettingsRevision = space?.revision ?: -1L,
                spaceSettingsUpdatedAt = space?.updatedAt ?: "",
            )
        }
        restoreWorkStatus(ctx)
        val micMuted = ctx.getSharedPreferences("mic_mute", Context.MODE_PRIVATE)
            .getBoolean("software_mic_muted", false)
        _state.update { it.copy(softwareMicMuted = micMuted) }
        applySystemMicMute(micMuted)
        val notifyPrefs = ctx.getSharedPreferences("notify_card", Context.MODE_PRIVATE)
        val savedAction = notifyPrefs.getString("action_id", null)
        if (savedAction != null) {
            _state.update {
                it.copy(notifyResult = NotifyResult(
                    notifyPrefs.getString("card_id", "") ?: "",
                    savedAction,
                    notifyPrefs.getLong("at_wall_ms", 0L),
                ))
            }
        }
        ensureBackgroundLoops()
        registerNetworkCallback(ctx)
        ensureWatchdog()
    }

    /**
     * Wi-Fi drops / AP restarts can leave the control session half-open:
     * session.run() blocks forever on a dead socket and the link loop never
     * retries. Force a fresh link loop whenever connectivity returns, and
     * log losses for diagnosis.
     */
    private fun registerNetworkCallback(ctx: Context) {
        synchronized(this) {
            if (networkCallbackRegistered) return
            networkCallbackRegistered = true
        }
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DiagLog.log("network available")
                val ctx2 = appContext
                if (ctx2 != null) {
                    for (slot in listOf("A", "B")) {
                        val rt = profileRuntime(ctx2, slot)
                        val owner = rt.store.loadPairing()?.pairingId
                        if (owner != null && !hasLiveControlSession(owner)) {
                            DiagLog.log("network back while profile $slot disconnected; restarting its link loop")
                            restartLinkLoop(slot = slot)
                        }
                    }
                }
            }
            override fun onLost(network: Network) {
                DiagLog.log("network lost")
            }
        }
        try {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
            )
        } catch (e: Exception) {
            DiagLog.log("network callback register failed: ${e.message}")
        }
    }

    /**
     * Last-resort recovery: if paired but disconnected for minutes despite
     * being online (stuck session, dead loop), restart the link loop.
     * Throttled so it cannot fight the normal backoff.
     */
    private fun restoreWorkStatus(ctx: Context) {
        val owner = _state.value.pairedOwnerKey
        val restored = WorkStatusStore.load(ctx, activeProfileSlot, owner, System.currentTimeMillis())
        _state.update { it.copy(workStatus = restored) }
    }

    private fun expireWorkStatusIfNeeded() {
        val status = _state.value.workStatus ?: return
        if (status.isActive(System.currentTimeMillis())) return
        _state.update { if (it.workStatus == status) it.copy(workStatus = null) else it }
        appContext?.let { WorkStatusStore.save(it, activeProfileSlot, _state.value.pairedOwnerKey, null) }
        DiagLog.log("work status expired")
    }

    private fun expireNotifyStatusIfNeeded() {
        val status = _state.value.notifyStatus ?: return
        if (status.isActive(System.currentTimeMillis())) return
        _state.update { if (it.notifyStatus == status) it.copy(notifyStatus = null) else it }
        DiagLog.log("notify status expired")
    }

    private fun ensureWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(15_000L)
                expireWorkStatusIfNeeded()
                expireNotifyStatusIfNeeded()
                val ctx = appContext ?: continue
                val now = SystemClock.elapsedRealtime()
                val online = isNetworkOnline()
                for (slot in listOf("A", "B")) {
                    val rt = profileRuntime(ctx, slot)
                    val owner = rt.store.loadPairing()?.pairingId
                    if (owner.isNullOrEmpty()) {
                        rt.disconnectedSinceMs = 0L
                        continue
                    }
                    if (hasLiveControlSession(owner)) {
                        rt.disconnectedSinceMs = 0L
                        if (slot == activeProfileSlot) lastConnectedElapsedMs = now
                        continue
                    }
                    if (rt.disconnectedSinceMs == 0L) rt.disconnectedSinceMs = now
                    val disconnectedMs = now - rt.disconnectedSinceMs
                    // A paired profile with Wi-Fi up but no live control
                    // session for 75s is stuck (half-open socket, dead
                    // loop, or a session the server dropped without a
                    // close frame). Restart only that profile's loop;
                    // never kick the other, possibly healthy, profile.
                    // Throttle to one restart per 90s per profile so the
                    // normal reconnect backoff still gets room to work.
                    if (online && disconnectedMs > 75_000L &&
                        now - rt.lastWatchdogRestartMs > 90_000L
                    ) {
                        rt.lastWatchdogRestartMs = now
                        rt.disconnectedSinceMs = now
                        DiagLog.log(
                            "watchdog: profile $slot disconnected " +
                                "${disconnectedMs / 1000}s while online; restarting its link loop",
                        )
                        restartLinkLoop(slot = slot)
                    }
                }
            }
        }
    }

    internal fun onConfigurationChanged() = refreshStateFromDisk()

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) {
            capture.ensureAudioLoop()
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            (currentCall as? RealtimeVideoCall)?.requestKeyframe()
        }
    }

    fun setCallLimitMinutes(minutes: Int) {
        appContext?.getSharedPreferences("call", Context.MODE_PRIVATE)
            ?.edit()?.putInt("limitMinutes", minutes)?.apply()
        _state.update { it.copy(callLimitMinutes = minutes) }
    }

    fun toggleVideoCallMode() {
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
    }

    internal fun attachStoreForTest(
        testStore: GadgetStateStore?,
        testStoreDir: File? = null,
        initialState: EchoMuseUiState? = null,
        testWakeEngine: WakeEngine? = wakeEngine,
    ) {
        closeSoundPlayer(clearEchoTail = true, nowElapsedMs = 0L)
        synchronized(this) {
            profileRuntimes.values.forEach { rt ->
                rt.stopDeferred?.complete(Unit); rt.linkJob?.cancel(); rt.avatarSyncJob?.cancel()
                rt.controlLink.set(null)
            }
            profileRuntimes.clear()
        }
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        links.clearPrewarmedVoiceLink(clearVmCache = true)
        pendingEndCalls.clear()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        storeDir = testStoreDir
        wakeEngine = testWakeEngine
        if (initialState != null) {
            _state.value = initialState
        }
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val st = store ?: return
        val baseDir = storeDir
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = if (baseDir != null) {
            AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
        } else {
            (st.loadPairing()?.pairingId ?: "") to AvatarAssets()
        }
        val pairing = if ((initialPairing?.pairingId ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.pairingId ?: ""
        val effectiveCachedAvatar = if (cachedAvatar.ownerKey == ownerKey) cachedAvatar else AvatarAssets()
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }
        onDuringDiskLoadForTest?.invoke()

        _state.update { prev ->
            if ((st.loadPairing()?.pairingId ?: "") != ownerKey) {
                return@update prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val snapshot = profileRuntimeOrNull(activeProfileSlot)?.snapshot
                ?.takeIf { it.ownerKey == ownerKey }
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            // A warm hidden profile is already connected: showing it must
            // not flash waiting/reconnecting merely because prev was other.
            val effectiveConnected = hasLiveSession && (sameOwner && prev.linkConnected || snapshot != null || !sameOwner)
            val effectiveName = when {
                sameOwner -> prev.museName
                snapshot != null -> snapshot.museName
                else -> "Muse"
            }
            prev.copy(
                initialized = true,
                activeProfile = activeProfileSlot,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = if (token.isNullOrBlank()) {
                    s(R.string.token_not_set, "Not set")
                } else {
                    GadgetStateStore.sdkTokenFingerprint(token)
                },
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                needsPairingRepair = pairing == null && st.hasUnreadablePairing(),
                pairedOwnerKey = ownerKey,
                chats = if (sameOwner) prev.chats else snapshot?.chats ?: ChatTargets.load(baseDir, ownerKey, mainChatNames()),
                pairedUsername = pairing?.username ?: "",
                museName = effectiveName,
                linkConnected = effectiveConnected,
                suspendedVmId = if (sameOwner) prev.suspendedVmId else snapshot?.suspendedVmId,
                avatarAssets = if (!sameOwner) {
                    snapshot?.avatarAssets?.takeIf { it.ownerKey == ownerKey && it.hasAnyMedia }
                        ?: effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else snapshot?.pinnedNotice ?: "",
                workStatus = if (sameOwner) prev.workStatus else snapshot?.workStatus,
                notifyStatus = if (sameOwner) prev.notifyStatus else snapshot?.notifyStatus,
                notifyResult = if (sameOwner) prev.notifyResult else snapshot?.notifyResult,
                transcriptText = if (sameOwner) prev.transcriptText else "",
                transcriptUserParts = if (sameOwner) prev.transcriptUserParts else emptyList(),
                linkStatusText = if (pairing == null) {
                    s(R.string.status_unpaired, "Unpaired")
                } else if (effectiveConnected) {
                    sf(R.string.status_connected, "%1\$s connected", effectiveName)
                } else {
                    sf(R.string.status_waiting_connection, "%1\$s waiting to connect", effectiveName)
                },
                errorSeverity = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) "" else prev.errorMessage,
            )
        }
    }

    fun setSdkToken(rawToken: String): Result<Unit> {
        val st = store ?: return Result.failure(IllegalStateException("Not initialized"))
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            _state.update {
                it.copy(
                    setupOverrideStep = if (!it.isPaired) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSetupStep(step: Int?) {
        _state.update { it.copy(setupOverrideStep = step) }
        if (step == null && _state.value.pairingWindowOpen) {
            stopBlePairing()
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        if (_state.value.wakeDataError) return
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.putBoolean("enabled", enabled)?.apply()
        if (enabled) pendingEndCalls.resumeListening()
        val stop = synchronized(callLock) {
            _state.update {
                it.copy(
                    wakeWordEnabled = enabled,
                    wakeTuning = false,
                    wakeTest = null,
                    wakeTestSettling = false,
                ).clearEndWarning()
            }
            if (enabled) {
                wakeCalls.reset()
                null
            } else wakeCalls.disable(activeCallGen)
        }
        if (stop != null) hangupCall(expectedCall = stop)
    }

    fun setSoftwareMicMuted(muted: Boolean) {
        appContext?.getSharedPreferences("mic_mute", Context.MODE_PRIVATE)
            ?.edit()?.putBoolean("software_mic_muted", muted)?.apply()
        _state.update { it.copy(softwareMicMuted = muted, wakeListeningActive = if (muted) false else it.wakeListeningActive) }
        applySystemMicMute(muted)
        wakeCalls.reset()
        DiagLog.log("software mic muted=$muted")
    }

    /**
     * Records a notify-card button tap from standby, clears the card,
     * and persists the result for status.get_notify. Returns false when
     * there is no active card or the action is not one of its buttons
     * (the built-in "ack"/"later" actions are always accepted).
     */
    fun answerNotifyCard(actionId: String): Boolean {
        val now = System.currentTimeMillis()
        val active = _state.value.notifyStatus?.takeIf { it.isActive(now) } ?: return false
        val known = active.actions.any { it.id == actionId } ||
            actionId == "ack" || actionId == "later"
        if (!known) return false
        val result = NotifyResult(active.cardId, actionId, now)
        appContext?.getSharedPreferences("notify_card", Context.MODE_PRIVATE)?.edit()
            ?.putString("card_id", result.cardId)
            ?.putString("action_id", result.actionId)
            ?.putLong("at_wall_ms", result.atWallMs)?.apply()
        _state.update { it.copy(notifyStatus = null, notifyResult = result) }
        profileRuntimeOrNull(activeProfileSlot)?.let { rt ->
            rt.snapshot = rt.snapshot.copy(notifyStatus = null, notifyResult = result)
        }
        DiagLog.log("notify card answered card=${result.cardId} action=$actionId")
        return true
    }

    /**
     * Tap-to-snooze: hide the notify message/card/ring for a few
     * minutes and restore the mic immediately (physical LED window
     * closes for good). The notification reappears after the snooze
     * if its TTL remains. Returns false when nothing is showing.
     */
    fun snoozeNotify(minutes: Int = NotifyStatus.DEFAULT_SNOOZE_MINUTES): Boolean {
        val now = System.currentTimeMillis()
        val active = _state.value.notifyStatus?.takeIf { it.isShowing(now) } ?: return false
        val snoozed = active.snoozed(now, minutes)
        _state.update { if (it.notifyStatus == active) it.copy(notifyStatus = snoozed) else it }
        profileRuntimeOrNull(activeProfileSlot)?.let { rt ->
            rt.snapshot = rt.snapshot.copy(notifyStatus = snoozed)
        }
        DiagLog.log("notify snoozed until=${snoozed.snoozedUntilWallMs}")
        return true
    }

    fun toggleSoftwareMicMuted(): Boolean {
        val next = !_state.value.softwareMicMuted
        setSoftwareMicMuted(next)
        return next
    }

    private fun applySystemMicMute(muted: Boolean) {
        // Best effort: AudioManager mic mute is global but some HALs ignore
        // it; the capture loop zeroing is the guarantee for this app.
        try {
            appContext?.getSystemService(AudioManager::class.java)?.isMicrophoneMute = muted
        } catch (e: Exception) {
            DiagLog.log("setMicrophoneMute($muted) failed: ${e.message}")
        }
    }

    fun beginWakeTuning(allowWhenDisabled: Boolean = false): Boolean = synchronized(callLock) {
        val state = _state.value
        if (isCallActive ||
            (!allowWhenDisabled && !state.wakeWordEnabled && !state.wakeDataError) ||
            state.effectiveStage != ScreenStage.STANDBY
        ) {
            return false
        }
        _state.update {
            it.copy(
                wakeTuning = true,
                wakeTest = null,
                wakeTestSettling = false,
                wakeListeningActive = false,
            )
        }
        wakeCalls.reset()
        true
    }

    fun startStandardLiveTest(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
        standardLiveTestCutoff = clamped
        suppressLiveTestFor(220L)
    }

    fun updateStandardLiveTestThreshold(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        if (standardLiveTestCutoff != null) {
            standardLiveTestCutoff = clamped
        }
        suppressLiveTestFor(220L)
    }

    fun stopStandardLiveTest() {
        standardLiveTestCutoff = null
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
    }

    fun suppressLiveTestFor(durationMs: Long) {
        val until = SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(0L)
        if (until > liveTestSuppressedUntilMs) {
            liveTestSuppressedUntilMs = until
        }
    }

    fun getStandardWakeThreshold(): Int =
        (appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.getInt("threshold", WakeTest.DEFAULT) ?: _state.value.wakeThreshold)
            .coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)

    fun setStandardWakeThreshold(threshold: Int) {
        val clamped = threshold.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.putInt("threshold", clamped)?.apply()
        val lib = wakeEngine?.takeIf { !it.store.loadFailed }?.store?.library
        if (lib?.active == null) {
            _state.update { it.copy(wakeThreshold = clamped) }
        }
    }

    private fun trainingSignature(profile: WakeProfile, householdCount: Int): String =
        "${profile.number}|${profile.speakers.joinToString(",") { "${it.number}:${it.clips.size}:${it.talkClips.size}" }}|${profile.similarPhrases.size}|$householdCount"

    fun markCustomProfileTrained(profile: WakeProfile, householdCount: Int) {
        val sig = trainingSignature(profile, householdCount)
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.putString("custom_trained_sig", sig)?.apply()
    }

    fun clearCustomTrainedSignature() {
        appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
            ?.edit()?.remove("custom_trained_sig")?.apply()
    }

    fun isCustomProfileDirty(profile: WakeProfile, householdCount: Int): Boolean {
        if (profile.model == null) return true
        val prefs = appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE) ?: return false
        val currentSig = trainingSignature(profile, householdCount)
        val savedSig = prefs.getString("custom_trained_sig", null)
        if (savedSig == null) {
            // Existing pre-upgrade trained profile starts clean.
            prefs.edit().putString("custom_trained_sig", currentSig).apply()
            return false
        }
        return savedSig != currentSig
    }

    fun startWakeTest(threshold: Int, kind: WakeTest.Kind = WakeTest.Kind.STANDARD) {
        val clamped = if (kind == WakeTest.Kind.STANDARD) {
            threshold.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        } else {
            threshold.coerceIn(5, 99)
        }
        val request = WakeTest(
            threshold = clamped,
            startedAtElapsedMs = SystemClock.elapsedRealtime(),
            kind = kind,
        )
        synchronized(callLock) {
            if (!_state.value.wakeTuning || _state.value.wakeTest?.running == true) return
            _state.update {
                it.copy(wakeTest = request, wakeTestSettling = true)
            }
        }
        // A stalled or unavailable microphone must not leave the screen waiting forever.
        scope.launch {
            delay(6000L)
            _state.update { it.finishWakeTest(request, request.copy(running = false, failed = true)) }
        }
    }

    fun endWakeTuning(threshold: Int? = null) {
        val clamped = threshold?.coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        standardLiveTestCutoff = null
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
        synchronized(callLock) {
            if (!_state.value.wakeTuning) return
            if (clamped != null) {
                appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
                    ?.edit()?.putInt("threshold", clamped)?.apply()
            }
            _state.update {
                it.copy(
                    wakeTuning = false,
                    wakeTest = null,
                    wakeTestSettling = false,
                    wakeThreshold = clamped ?: it.wakeThreshold,
                )
            }
            wakeCalls.reset()
        }
    }

    internal fun refreshFamilySettings() {
        val engine = wakeEngine ?: return
        if (engine.store.loadFailed) return
        val library = engine.store.library
        val active = library.active
        val std = s(R.string.wake_default, "Hey Muse")
        val label = active?.let { library.modelLabel(it.number, std) }
        val cutoff = active?.threshold ?:
            (appContext?.getSharedPreferences("wake", Context.MODE_PRIVATE)
                ?.getInt("threshold", WakeTest.DEFAULT) ?: WakeTest.DEFAULT)
                .coerceIn(WakeTest.MIN_THRESHOLD, WakeTest.MAX_THRESHOLD)
        synchronized(callLock) {
            _state.update {
                it.copy(
                    customWakeName = label,
                    customWakeSensitivityLevel = active?.sensitivityLevel,
                    wakeThreshold = cutoff,
                    wakeWordEnabled = it.wakeWordEnabled || it.wakeDataError,
                    wakeDataError = false,
                )
            }
            wakeCalls.reset()
        }
    }

    private var enrollmentHangupJob: Job? = null

    private fun onWakeEnrollmentRequested(request: WakeEnrollmentRequest) {
        _state.update { it.copy(pendingWakeEnrollment = request) }
        hangUpAfterClosingSentence()
    }

    private fun hangUpAfterClosingSentence() {
        enrollmentHangupJob?.cancel()
        val callGenToEnd = synchronized(callLock) { activeCallGen }
        if (callGenToEnd == 0L) return
        enrollmentHangupJob = scope.launch {
            // Give Muse a brief window to finish speaking its closing sentence, then hang up cleanly.
            var sawSpeaking = _state.value.callPhase == CallPhase.SPEAKING
            val deadline = SystemClock.elapsedRealtime() + 9_500L
            val minWait = SystemClock.elapsedRealtime() + 1_200L
            while (isCallGenActive(callGenToEnd) && SystemClock.elapsedRealtime() < deadline) {
                val phase = _state.value.callPhase
                if (phase == CallPhase.SPEAKING) sawSpeaking = true
                if (sawSpeaking && phase == CallPhase.LISTENING && SystemClock.elapsedRealtime() >= minWait) {
                    delay(450L)
                    break
                }
                delay(150L)
            }
            if (isCallGenActive(callGenToEnd)) {
                hangupCall(reason = ENROLLMENT_HANDOFF_REASON, expectedCall = callGenToEnd)
            }
        }
    }

    private val nextNamingId = AtomicLong(0L)
    private var namingJob: Job? = null

    /** Muse asks for a name in the selected chat, then sets it with `name.set` from the spoken answer. */
    fun startNaming(kind: NamingKind, subject: String = "", speaker: Int? = null, startsOver: Boolean = false) {
        val previous = namingJob
        previous?.cancel()
        if (_state.value.naming != null) endNamingCall()
        val naming = Naming(kind, subject, speaker, startsOver, id = nextNamingId.incrementAndGet())
        _state.update { it.copy(naming = naming, errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        namingJob = scope.launch {
            previous?.join()
            runNaming(naming)
        }
    }

    fun stopNaming() {
        if (_state.value.naming == null) return
        namingJob?.cancel()
        endNamingCall()
        _state.update { it.copy(naming = null) }
    }

    private fun endNamingCall() {
        if (isCallActive) hangupCall("naming_closed") else closeSoundPlayer()
    }

    private fun updateNaming(id: Long, change: (Naming) -> Naming) =
        _state.update { s -> if (s.naming?.id == id) s.copy(naming = change(s.naming)) else s }

    private suspend fun runNaming(naming: Naming) {
        fun step(step: NamingStep) = updateNaming(naming.id) { it.copy(step = step) }
        // Muse must not ask while the answer cannot be heard.
        state.first { !it.hardwareMicMuted }
        withTimeoutOrNull(NAMING_LINK_WAIT_MS) { state.first { it.canTalkWithMuse } }
        closingCallJob?.join()
        val session = activeControlLink.get()?.session?.takeIf { it.isReadyAndOpen && _state.value.canTalkWithMuse }
        val chats = _state.value.chats
        if (session == null || chats == null) return step(NamingStep.OFFLINE)
        val question = when (naming.kind) {
            NamingKind.ADD_VOICE -> s(R.string.naming_question_add, "Whose voice are we adding?")
            NamingKind.RENAME_VOICE -> sf(R.string.naming_question_rename, "What should I call \"%1\$s\" from now on?", naming.subject)
            NamingKind.NEW_CHAT -> s(R.string.naming_question_chat, "What should the new chat be called?")
        }
        val startedAt = SystemClock.elapsedRealtime()
        val speech = try {
            val reply = session.chat(
                message = Naming.prompt(naming.kind, question, naming.subject),
                sessionId = chats.threadId,
                voice = true,
                timeoutMs = NAMING_REPLY_TIMEOUT_MS,
            ).last()
            val mp3 = java.io.ByteArrayOutputStream()
            withTimeout(NAMING_SPEECH_TIMEOUT_MS) { session.streamTts(reply.messageId) { mp3.write(it) } }
            mp3.toByteArray()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Muse could not ask for the name: ${e.javaClass.simpleName}")
            return step(NamingStep.OFFLINE)
        }
        Log.i(TAG, "Name question ready in ${SystemClock.elapsedRealtime() - startedAt}ms")
        step(NamingStep.ASKING)
        // The question is also on the screen, so a muted speaker does not stop the conversation.
        try {
            runtimeSoundPlayer.play(speech, limitMs = 30_000) {}
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Name question was not played: ${e.message}")
        }
        currentCoroutineContext().ensureActive()
        // Connect while the question plays. The microphone stays muted until it has finished.
        if (!startVoiceCall(naming = true)) return step(NamingStep.OFFLINE)
        val connected = state.first { it.callPhase != CallPhase.CONNECTING && it.callPhase != CallPhase.WAKING_VM }
            .callPhase != CallPhase.IDLE
        val ended = state.first { it.callPhase == CallPhase.IDLE }
        val failed = !connected || ended.errorSeverity != ErrorSeverity.NONE
        _state.update { s ->
            if (s.naming?.id != naming.id) s else s.copy(
                naming = if (s.naming.step == NamingStep.DECIDED) s.naming
                else s.naming.copy(step = if (failed) NamingStep.OFFLINE else NamingStep.NO_NAME),
                errorSeverity = if (s.showsEndWarning()) s.errorSeverity else ErrorSeverity.NONE,
                errorMessage = if (s.showsEndWarning()) s.errorMessage else "",
            )
        }
    }

    private fun setNameFromMuse(params: JSONObject, ownerKey: String?): JSONObject {
        if (ownerKey == null || store?.matchesPairing(ownerKey) != true) throw CommandFailure("unpaired", "unpaired")
        val naming = _state.value.naming?.takeIf { it.step == NamingStep.ASKING }
            ?: throw CommandFailure("not_asked", "Echo Muse is not asking for a name now")
        val raw = params.opt("name") as? String ?: throw CommandFailure("invalid_params", "name must be a string")
        val profile = wakeEngine?.takeIf { !it.store.loadFailed }?.store?.library?.primaryCustomProfile()
        val taken = when (naming.kind) {
            NamingKind.NEW_CHAT -> _state.value.chats?.threads?.keys.orEmpty() + mainChatNames() +
                ChatTargets.RESERVED_MAIN_NAMES
            else -> if (naming.startsOver) emptyList() else profile?.speakers.orEmpty()
                .filter { it.number != naming.speaker }.map { it.alias }
        }
        val name = try {
            Naming.check(raw, taken)
        } catch (e: CommandFailure) {
            if (e.code == "duplicate_name") updateNaming(naming.id) { it.copy(duplicate = Naming.clean(raw)) }
            throw e
        }
        if (naming.kind == NamingKind.RENAME_VOICE) {
            val engine = requireWakeEngine()
            engine.renameSpeaker(requireNotNull(profile).number, requireNotNull(naming.speaker), name)
        }
        updateNaming(naming.id) { it.copy(step = NamingStep.DECIDED, name = name) }
        hangUpAfterClosingSentence()
        return JSONObject().put("ok", true).put("name", name)
            .put("next_step", "Say one short closing sentence, then stop speaking.")
    }

    fun consumePendingWakeEnrollment(id: Long): WakeEnrollmentRequest? {
        var consumed: WakeEnrollmentRequest? = null
        _state.update { s ->
            if (s.pendingWakeEnrollment?.id == id) {
                consumed = s.pendingWakeEnrollment
                s.copy(pendingWakeEnrollment = null)
            } else {
                s
            }
        }
        return consumed
    }

    internal fun clearFamilyTest() {
        standardLiveTestCutoff = null
        _wakeLiveTelemetry.value = WakeLiveTelemetry()
        wakeEngine?.clearActiveSessionState()
        clearWakeMeasurement()
        wakeCalls.reset()
    }

    internal fun clearWakeMeasurement() {
        _state.update { it.copy(wakeTest = null, wakeTestSettling = false) }
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
    }

    fun startBlePairing(timeoutSec: Int = 600, force: Boolean = false) {
        val ctx = appContext ?: return
        val st = store ?: return
        stopBlePairing()

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { it.copy(pairingStatusText = msg) }
            },
            onProvisionCommitted = {
                handleProvisionCommitted()
            },
            onPairedSuccess = { saved ->
                handlePairingCompleted(expectedOwnerKey = saved.pairingId)
            },
            onClosed = ::handleBleServerClosed,
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec, force = force)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = s(R.string.ble_starting, "Starting BLE advertising…"),
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = sf(R.string.ble_start_error, "BLE start error: %1\$s", e.message ?: e.javaClass.simpleName),
                )
            }
        }
    }

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = if (reason.isNotEmpty()) reason else it.pairingStatusText,
            )
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    internal fun pendingEndCallsFor(ownerKey: String, vmId: String) = pendingEndCalls.snapshot(ownerKey, vmId)

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        // Pairing changed inside the shown profile. The hidden profile's
        // link, VM cache and prewarmed voice session are untouched.
        val rt = profileRuntimeOrNull(activeProfileSlot)
        val oldOwner = rt?.ownerKey.orEmpty()
        if (oldOwner.isNotEmpty() && oldOwner != newOwnerKey) {
            links.clearPrewarmedVoiceLink(clearVmCache = true, ownerKey = oldOwner)
            rt?.snapshot = ProfileDisplaySnapshot()
        }
        if (newOwnerKey.isEmpty()) {
            closeSoundPlayer()
            rt?.avatarSyncJob?.cancel(); rt?.avatarSyncJob = null
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        rt?.ownerKey = newOwnerKey
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val runtimes = synchronized(this) { profileRuntimes.values.toList() }
        for (rt in runtimes) {
            val cur = rt.controlLink.get() ?: continue
            if (!cur.session.isReadyAndOpen) {
                rt.controlLink.compareAndSet(cur, null)
                if (activeControlLink.get() === cur) activeControlLink.compareAndSet(cur, null)
                continue
            }
            if (ownerKey == null || cur.ownerKey == ownerKey) return true
        }
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    private fun controlSessionFor(ownerKey: String): LinkSession? {
        val rt = runtimeForOwner(ownerKey)
        val cur = rt?.controlLink?.get()
        if (cur != null && cur.ownerKey == ownerKey && cur.session.isReadyAndOpen) return cur.session
        return activeControlLink.get()?.takeIf {
            it.ownerKey == ownerKey && it.session.isReadyAndOpen
        }?.session
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.pairingId ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.matchesPairing(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected) {
            restartLinkLoop(slot = activeProfileSlot, clearVmCache = links.cachedTarget(ownerKey) == null)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.pairingId
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.pairingId ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.matchesPairing(ownerKey)) return
        _state.update { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.matchesPairing(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = 3,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.matchesPairing(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected) {
            restartLinkLoop(slot = activeProfileSlot, clearVmCache = links.cachedTarget(ownerKey) == null)
        }
    }

    fun reconnectNow() {
        _state.update { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        // Restart every paired profile that has no live session, not just
        // the displayed one: "waiting to connect" on both accounts must
        // be recoverable from the one reconnect action. Healthy profiles
        // are left alone.
        val ctx = appContext
        if (ctx == null) {
            restartLinkLoop()
            return
        }
        var restarted = false
        for (slot in listOf("A", "B")) {
            val owner = profileRuntime(ctx, slot).store.loadPairing()?.pairingId
            if (!owner.isNullOrEmpty() && !hasLiveControlSession(owner)) {
                restartLinkLoop(slot = slot)
                restarted = true
            }
        }
        if (!restarted) restartLinkLoop()
    }

    /**
     * Switch between the two account profiles (A/B). Both profiles keep
     * their control (and prewarmed voice) sessions connected; this only
     * swaps which profile's snapshot/language/avatar/chat is displayed.
     */
    fun switchProfile() {
        switchProfileTo(if (activeProfileSlot == "B") "A" else "B")
    }

    /** Switch to a specific slot; a no-op (returning true) when already there. */
    fun switchProfileTo(slot: String): Boolean {
        val ctx = appContext ?: return false
        if (slot != "A" && slot != "B") return false
        if (slot == activeProfileSlot) return true
        if (isCallActive) hangupCall("profile_switched")
        stopBlePairing()
        captureDisplaySnapshot(activeProfileSlot)
        val target = profileRuntime(ctx, slot)
        synchronized(this) {
            try {
                File(ctx.filesDir, "active-profile.txt").writeText(slot)
            } catch (_: Exception) {
            }
            activeProfileSlot = slot
            storeDir = target.dir
            store = target.store
        }
        val newOwnerKey = target.store.loadPairing()?.pairingId ?: ""
        target.ownerKey = newOwnerKey
        // Mirror the already-warm session for existing call/UI code.
        activeControlLink.set(
            target.controlLink.get()?.takeIf {
                it.ownerKey == newOwnerKey && it.session.isReadyAndOpen
            },
        )
        activeLinkOwnerKey = newOwnerKey
        val snapshot = target.snapshot.takeIf { it.ownerKey == newOwnerKey }
        _state.update {
            it.copy(
                activeProfile = slot,
                otherProfileUsername = otherProfileUsername(ctx, slot),
                setupOverrideStep = null,
                workStatus = snapshot?.workStatus,
                notifyStatus = snapshot?.notifyStatus,
                notifyResult = snapshot?.notifyResult,
                pinnedNotice = snapshot?.pinnedNotice ?: "",
                museName = snapshot?.museName ?: "Muse",
                avatarAssets = snapshot?.avatarAssets ?: AvatarAssets(),
                chats = snapshot?.chats,
                suspendedVmId = snapshot?.suspendedVmId,
                linkConnected = activeControlLink.get() != null,
                errorSeverity = ErrorSeverity.NONE,
                errorMessage = "",
            )
        }
        refreshStateFromDisk()
        if (snapshot?.workStatus == null) restoreWorkStatus(ctx)
        val micMuted = ctx.getSharedPreferences("mic_mute", Context.MODE_PRIVATE)
            .getBoolean("software_mic_muted", false)
        _state.update { it.copy(softwareMicMuted = micMuted) }
        applySystemMicMute(micMuted)
        // Normally already running for both slots; this only starts a
        // loop that has not run yet (e.g. newly paired profile).
        ensureLinkLoop(slot)
        ensureLinkLoop(if (slot == "A") "B" else "A")
        if (!isCallActive) links.ensurePrewarmedVoiceLink()
        triggerAvatarSync(slot)
        DiagLog.log("profile display switched to $slot connected=${activeControlLink.get() != null}")
        return true
    }

    // ---------------------------------------------------------------- wake routing

    fun wakeRoutes(): WakeRoutes = wakeRoutesState

    /**
     * Chat labels registered in [slot] (Main first), or null when that
     * profile is unpaired or its chat destinations could not be loaded.
     * Reads the other profile from disk; never switches to it.
     */
    fun chatNamesForSlot(slot: String): List<String>? {
        val ctx = appContext ?: return null
        if (slot == activeProfileSlot) {
            val chats = _state.value.chats ?: return null
            if (!_state.value.isPaired) return null
            return listOf(ChatTargets.MAIN) + chats.threads.keys
        }
        val rt = profileRuntime(ctx, slot)
        val owner = try {
            rt.store.loadPairing()?.pairingId
        } catch (_: Exception) {
            null
        } ?: return null
        val chats = rt.snapshot.takeIf { it.ownerKey == owner }?.chats
            ?: ChatTargets.load(rt.dir, owner, mainChatNames()) ?: return null
        return listOf(ChatTargets.MAIN) + chats.threads.keys
    }

    /**
     * Set one routing-table row and persist it. A chat destination must
     * already be registered in the target profile, so a typo can never
     * silently route a call somewhere unexpected; a profile-only row may
     * point at a not-yet-paired slot (it then fails visibly at wake time
     * until that profile is paired).
     */
    fun setWakeRoute(source: WakeSource, route: WakeRoute): WakeRoutes {
        val ctx = appContext ?: throw CommandFailure("unavailable", "device unavailable")
        val chat = route.chatName
        if (chat != null && !ChatTargets.isMain(chat) && chat !in mainChatNames()) {
            val targetSlot = route.profileSlot ?: activeProfileSlot
            val names = chatNamesForSlot(targetSlot)
                ?: throw CommandFailure(
                    "unpaired_profile",
                    "Profile $targetSlot is not paired or its chats could not be loaded",
                )
            if (chat !in names) {
                throw CommandFailure(
                    "unknown_chat",
                    "Chat destination is not registered in profile $targetSlot",
                )
            }
        }
        val updated = wakeRoutesState.withRoute(source, route)
        try {
            WakeRouteStore.save(wakeRoutesFile(ctx), updated)
        } catch (e: Exception) {
            throw CommandFailure("storage_error", "Could not save wake routing: ${e.message}")
        }
        wakeRoutesState = updated
        _state.update { it.copy(wakeRoutes = updated) }
        // Detector selection changes with the table; invalidate any
        // detection still waiting to start a call, as refreshFamilySettings does.
        wakeCalls.reset()
        DiagLog.log("wake route ${source.wireName} -> ${route.summary("none", ChatTargets.MAIN)}")
        return updated
    }

    /**
     * A wake phrase was detected: apply its route (profile switch and/or
     * chat selection) before starting the call, so the call lands in the
     * routed Muse/chat. An empty route is the previous behaviour. When the
     * route cannot be honoured (target profile unpaired, chat no longer
     * registered) no call is started in the wrong place; the error is shown
     * on standby instead.
     */
    internal fun startRoutedVoiceCall(wakeGeneration: Long, source: WakeSource): Boolean {
        val route = wakeRoutesState.routeFor(source)
        if (route.isEmpty) return startVoiceCall(wakeGeneration = wakeGeneration)

        val targetSlot = route.profileSlot ?: activeProfileSlot
        val targetChatNames = chatNamesForSlot(targetSlot)
        val plan = planWakeRoute(
            route = route,
            currentSlot = activeProfileSlot,
            targetChatNames = targetChatNames,
            extraMainNames = mainChatNames(),
        )
        // Validate before switching anything: a routed call must never land
        // in the wrong profile or chat because part of the route failed.
        val targetPaired = targetChatNames != null ||
            (plan.switchToSlot == null && _state.value.isPaired)
        if (!targetPaired || plan.chatKnown == false) {
            DiagLog.log(
                "wake route ${source.wireName} unavailable: slot=$targetSlot " +
                    "chat=${plan.chatName} paired=$targetPaired known=${plan.chatKnown}",
            )
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = s(
                        R.string.error_wake_route_unavailable,
                        "Wake routing destination is unavailable. Check the routing settings.",
                    ),
                )
            }
            return false
        }

        if (plan.switchToSlot != null && !switchProfileTo(plan.switchToSlot)) return false

        if (plan.chatName != null) {
            val chats = _state.value.chats
            val owner = _state.value.pairedOwnerKey
            val dir = storeDir
            if (chats == null || owner.isEmpty() || dir == null) return false
            val selected = try {
                chats.select(plan.chatName, mainChatNames())
            } catch (_: CommandFailure) {
                return false
            }
            if (selected != chats) {
                // Same SELECT persistence as ChatController, minus its live
                // session check: right after a profile switch the link is
                // still reconnecting, and selection is a local setting.
                try {
                    selected.save(dir, owner)
                } catch (_: Exception) {
                    return false
                }
                _state.update { if (it.pairedOwnerKey == owner) it.copy(chats = selected) else it }
            }
        }
        DiagLog.log("wake route ${source.wireName} applied: slot=$targetSlot chat=${plan.chatName}")
        return startVoiceCall(wakeGeneration = wakeGeneration)
    }

    fun applyUiPreview(mode: String) {
        when (mode) {
            "standby" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        hasSdkToken = true,
                        isPaired = true,
                        linkConnected = true,
                        linkStatusText = sf(R.string.status_connected, "%1\$s connected", "Muse"),
                        wakeWordEnabled = true,
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                    )
                }
            }
            "speaking" -> _state.update {
                it.copy(
                    callPhase = CallPhase.SPEAKING,
                    transcriptText = s(R.string.preview_transcript, "Good morning. It's sunny today with a high of 14°C. You have a design review scheduled at 10:00 AM. Are there any notes or items you'd like to prepare?"),
                    transcriptUserParts = emptyList(),
                )
            }
            "listening" -> _state.update {
                it.copy(
                    callPhase = CallPhase.LISTENING,
                    transcriptText = "",
                    transcriptUserParts = emptyList(),
                    micRms = 1100,
                )
            }
            "reset" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        transcriptText = "",
                        transcriptUserParts = emptyList(),
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                refreshStateFromDisk()
            }
        }
    }

    fun startVoiceCall(
        threadId: String? = null,
        wakeGeneration: Long? = null,
        naming: Boolean = false,
    ): Boolean {
        if (threadId != null && threadId.isBlank()) return false
        if (_state.value.suspendedVmId != null) return false
        if (_state.value.softwareMicMuted) return false
        if (!naming && _state.value.naming != null) return false
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!naming && nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            return false
        }
        val st = store ?: return false
        val pairing = st.loadPairing()
        if (pairing == null) {
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return false
        }
        if (!_state.value.hasMicPermission) {
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = s(R.string.error_mic_permission, "Microphone permission is not granted"),
                )
            }
            return false
        }

        // Capture once, before any connection work. Changes while dialing apply to the next call.
        val state = _state.value
        if (state.pairedOwnerKey != pairing.pairingId) return false
        val chats = state.chats
        if (threadId == null && chats == null) {
            _state.update { it.copy(errorMessage = s(R.string.error_cannot_load_chats, "Cannot start call because chat destinations could not be loaded")) }
            return false
        }
        val destination = threadId ?: chats?.threadId
        val callGen: Long
        synchronized(callLock) {
            if ((_state.value.wakeTuning && !naming) || activeCallGen != 0L || closingCallJob?.isCompleted == false) {
                return false
            }
            if (!naming && SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                return false
            }
            callGen = ++nextCallGen
            if (!wakeCalls.register(callGen, wakeGeneration, _state.value.wakeWordEnabled)) return false
            // Arm capture before exposing the call so a concurrent disable cannot be undone.
            preRollBuffer.startCapture(
                includePreRoll = false,
                muteUntilElapsedMs = SystemClock.elapsedRealtime() + if (naming) 0L else WAKE_CHIME_MUTE_MS,
            )
            wakeCalls.reset()
            activeCallGen = callGen
            activeCallOwnerKey = pairing.pairingId
        }

        // Muse is still reading out the question when a naming call starts.
        if (!naming) closeSoundPlayer()

        if (!isCallGenActive(callGen)) return false
        CallDiagnostics.record("call", if (naming) "naming" else if (wakeGeneration != null) "wake" else "manual")
        if (!naming) {
            wakeDisplayAndBringToFront()
            EarconPlayer.playWakeChime()
        }

        enrollmentHangupJob?.cancel()
        enrollmentHangupJob = null
        _state.update { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    activeChatName = if (threadId != null) s(R.string.chat_temporary, "Temporary") else requireNotNull(chats).selected,
                    pendingWakeEnrollment = null,
                    hangupSeconds = 0,
                    transcriptText = "",
                    transcriptUserParts = emptyList(),
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }

        val timeoutSec = _state.value.callLimitMinutes * 60.0
        val wakeLockMs = ((timeoutSec + CALL_OVERALL_GRACE_SEC + 10.0) * 1000).toLong()
        val launchedJob = scope.launch {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall")?.apply {
                acquire(wakeLockMs)
            }
            @Suppress("DEPRECATION")
            val screenWl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:callscreen",
            )?.apply {
                acquire(wakeLockMs)
            }
            var track: AndroidPcm24kTrack? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            val callStartMs = SystemClock.elapsedRealtime()
            try {
                val ownerKey = pairing.pairingId
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                fun connectedVmId() = controlSessionFor(ownerKey)?.vmId

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
                    val connectedVm = connectedVmId()
                    val cached = if (allowCache) links.cachedTarget(ownerKey, connectedVm) else null
                    var target = cached ?: run {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.matchesPairing(ownerKey)) return null
                            if (!updated) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_token_refresh_failed, "Could not refresh token. Please try again shortly."),
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.pairingId == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) {
                                            sf(
                                                R.string.error_fetch_vms_failed,
                                                "Could not fetch Muse VMs (HTTP %1\$s)",
                                                status ?: s(R.string.error_connection_failed_short, "connection failed"),
                                            )
                                        } else {
                                            s(R.string.error_wifi_disconnected, "Wi-Fi is disconnected")
                                        },
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = if (connectedVm != null) MuseApi.requireVm(vms, connectedVm)
                            else requireNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
                        val targetVmId = MuseApi.vmSessionId(targetVm)
                        if (targetVmId.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = s(R.string.error_vm_id_unresolved, "Could not resolve target Muse VM ID"),
                                    )
                                } else s
                            }
                            return null
                        }
                        links.cacheVmTarget(ownerKey, targetVmId, targetVm.vmAuthToken, ServerHosts.noiseHost(pairing.noiseHost))
                    }

                    val targetVmId = target.vmId
                    for (attempt in 1..3) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = links.callSession(target, pairing.nodeId, st)
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt < 3 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                st.wake(pairing, targetVmId)
                            }
                        }
                        try {
                            candidate.waitTransportReady(45_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt < 3) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.pairingId == ownerKey }?.accessToken ?: return null
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.requireVm(refreshedVms, targetVmId)
                                target = links.cacheVmTarget(ownerKey, targetVmId, updated.vmAuthToken, target.noiseHost)
                            }
                        }
                    }
                    _state.update { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = s(R.string.error_vm_connect_timeout, "Timed out connecting to Muse VM. Please try again shortly."),
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val createdTrack = AndroidPcm24kTrack()
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.close()
                        return@launch
                    }
                    track = createdTrack
                }

                val pcmSource = CallInput(
                    buffer = preRollBuffer,
                    muteInput = ::shouldMuteCallMicForSound,
                    deviceLatencyMs = { capture.inputLatencyMs },
                ) { isCallGenActive(callGen) }

                val silenceTimer = CallSilenceTimer(
                    config = callSilenceConfigFor(wakeGeneration, naming),
                    isBusy = ::shouldMuteCallMicForSound,
                ) { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
                    }
                }
                val events = CallCoordinator(
                    _state, { isCallGenActive(callGen) }, silenceTimer, soundPlaying = ::shouldMuteCallMicForSound,
                ) {
                    // No turn follows Muse's closing sentence.
                    val s = _state.value
                    if (s.pendingWakeEnrollment == null && s.naming?.step != NamingStep.DECIDED) {
                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + TURN_CHIME_MUTE_MS)
                        EarconPlayer.playTurnChime()
                    }
                }
                fun cleanupFailure(session: LinkSession): (String, ByteArray) -> Unit = { id, body ->
                    enqueuePendingEndCall(ownerKey, session.vmId, id, body)
                }
                var admissionSent = false

                val useVideoCall = _state.value.videoCallEnabled && !naming
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession) {
                    if (!isCallGenActive(callGen)) return
                    val control = controlSessionFor(ownerKey)
                    check(control == null || control.vmId == session.vmId) {
                        "Call aborted because connection target changed"
                    }
                    if (threadId == null && destination != null) {
                        check(chats?.vmId == session.vmId) { "Call aborted because chat destination Muse changed" }
                    }
                    val call: RealtimeCall = if (useVideoCall) {
                        RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            videoSink = h264Decoder,
                            threadId = destination,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = timeoutSec,
                            overallGraceSec = CALL_OVERALL_GRACE_SEC,
                            onRemoteCleanupFailed = cleanupFailure(session),
                            onEvent = events::onVideo,
                        )
                    } else {
                        RealtimeVoiceCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            threadId = destination,
                            screen = true,
                            halfDuplex = true,
                            holdMicDuringReplyTurn = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = timeoutSec,
                            overallGraceSec = CALL_OVERALL_GRACE_SEC,
                            onRemoteCleanupFailed = cleanupFailure(session),
                            onEvent = events::onVoice,
                        )
                    }
                    synchronized(callLock) {
                        if (!isCallGenActive(callGen)) return
                        currentCall = call
                    }
                    val chat = if (useVideoCall) launch { callChat(ownerKey, session.vmId, destination, events).run() } else null
                    val reason = try {
                        call.run(pcmSource, createdTrack)
                    } finally {
                        chat?.cancel()
                        admissionSent = call.admissionSent
                    }
                    CallDiagnostics.record("call", reason)
                }

                val prewarmed = links.takePrewarmedVoiceLink(ownerKey, connectedVmId())
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (admissionSent || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed transport failed before admission, reopening")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentCall = null
                            }
                        }
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        links.clearCachedTarget(ownerKey)
                        val fresh = openFreshVoiceSession(allowCache = false) ?: return@launch
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: return@launch
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first)
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                CallDiagnostics.record("call", "timeout")
                if (isCallGenActive(callGen)) _state.update {
                    if (it.showsEndWarning()) it else it.copy(
                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                        errorMessage = s(R.string.error_call_timeout, "Call processing timed out"),
                    )
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                CallDiagnostics.record("call", "failed")
                if (isCallGenActive(callGen)) {
                    _state.update {
                        if (it.showsEndWarning()) it else it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = sf(R.string.error_call_failed, "Call error: %1\$s", e.message ?: s(R.string.error_disconnected_short, "disconnected")),
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                synchronized(callLock) {
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        closingCallJob = activeCallJob
                        activeCallJob = null
                        currentCall = null
                    }
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.close()
                } catch (_: Exception) {
                }
                if (endedAsActiveCall) {
                    enrollmentHangupJob?.cancel()
                    enrollmentHangupJob = null
                    closeSoundPlayer()
                    resetCallState(SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS)
                    playEndChime()
                    resumeAfterCall(500L)
                }
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
        return true
    }

    /** Uses the control connection, which stays open next to the call. */
    private fun callChat(ownerKey: String, vmId: String, threadId: String?, events: CallCoordinator) = CallChat(
        threadId = threadId,
        session = {
            controlSessionFor(ownerKey)?.takeIf { it.vmId == vmId }
        },
        onUserLine = events::onVideoUserLine,
        onReplyLine = events::onVideoReplyLine,
    )

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        closeSoundPlayer()
        val call = currentCall ?: return
        scope.launch {
            try {
                call.bargeIn()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup", expectedCall: Long? = null) {
        var jobToCancel: Job? = null
        var callToStop: RealtimeCall? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        val keepEnrollment = reason == ENROLLMENT_HANDOFF_REASON
        synchronized(callLock) {
            if (expectedCall != null && activeCallGen != expectedCall) return
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                callToStop = currentCall
                currentCall = null
                closingCallJob = jobToCancel
            }
        }
        if (!keepEnrollment) {
            enrollmentHangupJob?.cancel()
            enrollmentHangupJob = null
        }

        resetCallState(guardUntil, clearPendingEnrollment = !keepEnrollment)
        if (wasActive) {
            closeSoundPlayer()
            playEndChime()
        }

        // Leave the transport and playback owner alive until end-call completes.
        callToStop?.requestHangup(reason) ?: jobToCancel?.cancel()
        if (wasActive) resumeAfterCall(700L)
    }

    private fun playEndChime() {
        if (_state.value.naming?.step != NamingStep.DECIDED) {
            soundEchoGuard.suppressFor(END_CHIME_MUTE_MS)
            EarconPlayer.playEndChime()
        }
    }

    private fun resetCallState(guardUntil: Long, clearPendingEnrollment: Boolean = false) {
        preRollBuffer.reset()
        wakeCalls.reset()
        h264Decoder.resetSession()
        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                pendingWakeEnrollment = if (clearPendingEnrollment) null else it.pendingWakeEnrollment,
                soundEffectActive = false,
                hangupSeconds = 0,
                micRms = 0,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }
    }

    private fun resumeAfterCall(delayMs: Long) {
        if (_state.value.isPaired && _state.value.linkConnected) {
            links.ensurePrewarmedVoiceLink(delayMs = delayMs)
            triggerAvatarSync(activeProfileSlot, delayMs = 1_500L)
        }
    }

    private fun EchoMuseUiState.showsEndWarning() =
        errorMessage.isNotEmpty() && errorMessage == endWarningText

    private fun EchoMuseUiState.clearEndWarning() =
        if (showsEndWarning()) copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") else this

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        vmId: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
    ) {
        if (!pendingEndCalls.enqueue(ownerKey, vmId, callId, bodyBytes)) return
        Log.w(TAG, "Waiting for end-call acknowledgement")
        val warning = s(R.string.error_end_call_pending, "Could not confirm call end; wake-word listening is paused")
        endWarningText = warning
        _state.update { s ->
            if (s.pairedOwnerKey != ownerKey) s else s.copy(
                wakeListeningActive = false, errorSeverity = ErrorSeverity.NETWORK_WARNING,
                errorMessage = warning,
            )
        }
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    private suspend fun flushPendingEndCalls(ownerKey: String) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val session = controlSessionFor(ownerKey) ?: return@withLock
        for (item in pendingEndCalls.snapshot(ownerKey, session.vmId)) {
            if (runtimeForOwner(ownerKey) == null) break
            if (controlSessionFor(ownerKey) !== session || !session.isReadyAndOpen) break
            val result = try {
                session.sendEndCall(item.bodyBytes, timeoutMs = 5_000L)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "End-call retry timed out")
                EndCallResult.UNCONFIRMED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "End-call retry failed")
                EndCallResult.UNCONFIRMED
            }
            if (pendingEndCalls.complete(item, result)) {
                wakeCalls.reset()
                _state.update {
                    if (it.pairedOwnerKey == ownerKey && !pendingEndCalls.paused) it.clearEndWarning() else it
                }
            }
        }
    }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop("A")
        // Stagger the second profile so both control registrations (and
        // their avatar syncs) do not hit the network in the same instant
        // at boot / after an update.
        ensureLinkLoop("B", initialDelayMs = 2_500L)
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        if (_state.value.hasMicPermission) {
            capture.ensureAudioLoop()
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    for (slot in listOf("A", "B")) {
                        val rt = profileRuntimeOrNull(slot) ?: continue
                        val owner = rt.store.loadPairing()?.pairingId ?: continue
                        if (hasLiveControlSession(owner)) triggerAvatarSync(slot)
                    }
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(slot: String = activeProfileSlot, delayMs: Long = 0L) {
        val ctx = appContext ?: return
        val rt = profileRuntime(ctx, slot)
        if (rt.avatarSyncJob?.isActive == true) return
        rt.avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = rt.store.loadPairing() ?: return@launch
            val ownerKey = pairing.pairingId
            val session = controlSessionFor(ownerKey) ?: return@launch
            fun publish(updated: AvatarAssets) {
                if (!rt.store.matchesPairing(ownerKey)) return
                rt.snapshot = rt.snapshot.copy(ownerKey = ownerKey, avatarAssets = updated)
                if (slot == activeProfileSlot) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) {
                            s.copy(avatarAssets = updated)
                        } else s
                    }
                }
            }
            val synced = AvatarSync.sync(session, rt.dir, ownerKey, preferLight = true, onUpdate = ::publish)
            publish(synced)
        }
    }

    private fun restartLinkLoop(slot: String = activeProfileSlot, clearVmCache: Boolean = false) {
        val ctx = appContext ?: return
        val rt = profileRuntime(ctx, slot)
        val owner = rt.store.loadPairing()?.pairingId ?: ""
        if (clearVmCache && owner.isNotEmpty()) {
            links.clearPrewarmedVoiceLink(clearVmCache = true, ownerKey = owner)
        }
        // Invalidate the old loop/session first: if its socket was
        // half-open, cancellation may not stop it promptly, and a late
        // registration from it must not fight the replacement session.
        rt.linkGeneration++
        rt.acceptingSessionSeq = Long.MIN_VALUE
        rt.stopDeferred?.complete(Unit)
        rt.stopDeferred = null
        rt.linkJob?.cancel()
        rt.linkJob = null
        val old = rt.controlLink.getAndSet(null)
        if (old != null && activeControlLink.get() === old) activeControlLink.set(null)
        if (slot == activeProfileSlot) {
            _state.update { s ->
                if (s.isPaired && s.linkConnected) {
                    s.copy(
                        linkConnected = false,
                        linkStatusText = sf(R.string.status_reconnecting, "%1\$s reconnecting…", s.museName),
                    )
                } else s
            }
            activeLinkOwnerKey = owner
        }
        ensureLinkLoop(slot)
    }

    internal fun handleControlRegistered(
        ownerKey: String,
        pairingUsername: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        session: LinkSession,
        resolvedMuseName: String?,
        sessionSeq: Long = nextControlSessionSeq.incrementAndGet(),
        slot: String = slotForOwner(ownerKey) ?: activeProfileSlot,
    ) {
        val ctx = appContext
        val rt = if (ctx != null) profileRuntime(ctx, slot) else profileRuntimeOrNull(slot)
        val st = rt?.store ?: store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (st != null && !st.matchesPairing(ownerKey)) return
        val accepting = rt?.acceptingSessionSeq
        if (accepting != null && accepting != sessionSeq) return
        val owned = OwnedControlSession(ownerKey, session, sessionSeq)
        val link = if (rt != null) {
            rt.controlLink.updateAndGet { cur ->
                when {
                    cur == null -> owned
                    cur.ownerKey == ownerKey && cur.session === session -> cur
                    cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                    else -> owned
                }
            }
        } else {
            activeControlLink.updateAndGet { cur ->
                when {
                    cur == null -> owned
                    cur.ownerKey == ownerKey && cur.session === session -> cur
                    cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.seq > sessionSeq -> cur
                    else -> owned
                }
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) return
        if (st != null && !st.matchesPairing(ownerKey)) {
            rt?.controlLink?.compareAndSet(link, null)
            return
        }
        if (slot == activeProfileSlot) {
            activeControlLink.set(link)
            activeLinkOwnerKey = ownerKey
        }
        links.cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost)
        val baseDir = rt?.dir ?: storeDir
        val diskAvatar = if (st != null && baseDir != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(baseDir) {
                st.loadPairing()?.pairingId ?: ""
            }
            if (liveOwner == ownerKey) loaded else return
        } else AvatarAssets()
        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
        val chats = ChatTargets.load(baseDir, ownerKey, mainChatNames())
        if (rt != null) {
            val prevSnap = rt.snapshot.takeIf { it.ownerKey == ownerKey }
            rt.ownerKey = ownerKey
            rt.snapshot = ProfileDisplaySnapshot(
                ownerKey = ownerKey,
                museName = name,
                pairedUsername = pairingUsername,
                chats = prevSnap?.chats ?: chats,
                avatarAssets = prevSnap?.avatarAssets?.takeIf { it.hasAnyMedia } ?: diskAvatar,
                pinnedNotice = prevSnap?.pinnedNotice ?: "",
                workStatus = prevSnap?.workStatus,
                notifyStatus = prevSnap?.notifyStatus,
                notifyResult = prevSnap?.notifyResult,
                suspendedVmId = null,
            )
        }
        if (slot == activeProfileSlot) {
            _state.update { prev ->
                if (activeControlLink.get() !== link || !session.isReadyAndOpen ||
                    (st != null && !st.matchesPairing(ownerKey))
                ) prev else {
                    val sameOwner = prev.pairedOwnerKey == ownerKey
                    prev.copy(
                        isPaired = true,
                        pairedOwnerKey = ownerKey,
                        chats = if (sameOwner && prev.chats != null) prev.chats else chats,
                        pairedUsername = pairingUsername,
                        museName = name,
                        linkConnected = true,
                        linkStatusText = sf(R.string.status_connected, "%1\$s connected", name),
                        suspendedVmId = null,
                        avatarAssets = if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                            prev.avatarAssets
                        } else diskAvatar,
                        pinnedNotice = if (sameOwner) prev.pinnedNotice else rt?.snapshot?.pinnedNotice ?: "",
                        workStatus = if (sameOwner) prev.workStatus else rt?.snapshot?.workStatus,
                        notifyStatus = if (sameOwner) prev.notifyStatus else rt?.snapshot?.notifyStatus,
                        notifyResult = if (sameOwner) prev.notifyResult else rt?.snapshot?.notifyResult,
                        transcriptText = if (sameOwner) prev.transcriptText else "",
                        transcriptUserParts = if (sameOwner) prev.transcriptUserParts else emptyList(),
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
            }
            lastConnectedElapsedMs = SystemClock.elapsedRealtime()
        }
        if (pendingEndCalls.hasPending(ownerKey)) {
            scope.launch { flushPendingEndCalls(ownerKey) }
        }
        rt?.disconnectedSinceMs = 0L
        DiagLog.log("control link registered profile=$slot")
        // Prewarm voice only for the displayed profile. Both control
        // links stay up, but four simultaneous sessions (2 control +
        // 2 voice) made reconnects fragile; the hidden profile warms
        // on switch / wake routing instead.
        if (!isCallActive && slot == activeProfileSlot) {
            links.ensurePrewarmedVoiceLink(ownerKey = ownerKey)
        }
        triggerAvatarSync(slot)
    }

    internal fun handleRemoteUnpair(ownerKey: String, slot: String = slotForOwner(ownerKey) ?: activeProfileSlot): Boolean {
        val ctx = appContext
        val rt = if (ctx != null) profileRuntime(ctx, slot) else profileRuntimeOrNull(slot)
        val st = rt?.store ?: store ?: return false
        val before = st.pairingState()
        val matchesOwner = before.pairing?.pairingId == ownerKey &&
            (before.state == SavedPairingState.VALID || before.state == SavedPairingState.REJECTED)
        if (!matchesOwner) return false
        if (before.state == SavedPairingState.VALID) {
            st.unpairIfOwner(ownerKey)
        } else {
            before.pairing?.let { runCatching { st.reject(it, hold = false) } }
        }
        if (st.loadPairing() != null) return false
        links.clearPrewarmedVoiceLink(clearVmCache = true, ownerKey = ownerKey)
        rt?.snapshot = ProfileDisplaySnapshot()
        rt?.ownerKey = ""
        val old = rt?.controlLink?.getAndSet(null)
        if (old != null && activeControlLink.get() === old) activeControlLink.set(null)
        if (slot == activeProfileSlot) {
            handleAuthUnpaired("remote_unpair", s(R.string.error_remote_unpaired, "Unpaired from Muse"))
        }
        return true
    }

    private fun ensureLinkLoop(slot: String = activeProfileSlot, initialDelayMs: Long = 0L) {
        val ctx = appContext ?: return
        val rt = profileRuntime(ctx, slot)
        if (rt.linkJob?.isActive == true) return
        val generation = rt.linkGeneration
        rt.linkJob = scope.launch {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            val backoff = ControlReconnectBackoff()
            val authGate = AuthRejectionGate()
            var loopOwnerKey = ""
            var wakeJob: Job? = null
            try {
                while (isActive && rt.linkGeneration == generation) {
                    val st = rt.store
                    run {
                        val ps = st.pairingState()
                        if (ps.state == SavedPairingState.REJECTED && ps.pairing != null) {
                            runCatching { st.reject(ps.pairing!!, hold = false) }
                        }
                    }
                    val pairing = st.loadPairing()
                    if (pairing == null) {
                        if (slot == activeProfileSlot) activeLinkOwnerKey = ""
                        rt.ownerKey = ""
                        loopOwnerKey = ""
                        wakeJob?.cancel()
                        wakeJob = null
                        backoff.reset()
                        if (slot == activeProfileSlot) {
                            _state.update { it.copy(linkConnected = false, linkStatusText = s(R.string.status_unpaired, "Unpaired")) }
                        }
                        delay(3000L)
                        continue
                    }
                    val ownerKey = pairing.pairingId
                    if (loopOwnerKey != ownerKey) {
                        loopOwnerKey = ownerKey
                        wakeJob?.cancel()
                        wakeJob = null
                        backoff.reset()
                    }
                    rt.ownerKey = ownerKey
                    if (slot == activeProfileSlot) activeLinkOwnerKey = ownerKey
                    if (!isNetworkOnline()) {
                        if (slot == activeProfileSlot && st.matchesPairing(ownerKey)) {
                            _state.update {
                                it.copy(
                                    linkConnected = false,
                                    linkStatusText = s(R.string.status_wifi_disconnected, "Wi-Fi disconnected"),
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = s(R.string.error_wifi_disconnected, "Wi-Fi is disconnected"),
                                )
                            }
                        }
                        delay(4000L)
                        continue
                    }

                    val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                    val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                    if (!isActive || !st.matchesPairing(ownerKey)) continue
                    if (authGate.onFetchStatus(ownerKey, status)) {
                        val rotResult = rotateDeviceTokenWithStatus(pairing, slot)
                        val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                        if (slot == activeProfileSlot && isActive && waitMs > 0L && st.matchesPairing(ownerKey)) {
                            _state.update {
                                it.copy(
                                    linkConnected = false,
                                    linkStatusText = s(R.string.status_waiting_auth_refresh, "Waiting to refresh auth"),
                                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                    errorMessage = if (rotResult.first) {
                                        s(R.string.error_token_rejected_retry, "Token rejected by server. Retrying shortly.")
                                    } else {
                                        s(R.string.error_token_refresh_temp, "Temporary token refresh failure. Retrying.")
                                    },
                                )
                            }
                            delay(waitMs)
                        }
                        continue
                    }
                    val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                    val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                    if (chosen == null || vmId.isEmpty()) {
                        if (slot == activeProfileSlot && st.matchesPairing(ownerKey)) {
                            _state.update { it.copy(linkConnected = false, linkStatusText = s(R.string.status_waiting_vm, "Waiting for VM")) }
                        }
                        delay(backoff.take())
                        continue
                    }

                    if (slot == activeProfileSlot) {
                        _state.update { it.observeVm(ownerKey, vmId, chosen.suspended) }
                    } else if (chosen.suspended) {
                        rt.snapshot = rt.snapshot.copy(ownerKey = ownerKey, suspendedVmId = vmId)
                    }
                    val stopDef = CompletableDeferred<Unit>()
                    rt.stopDeferred = stopDef
                    if (slot == activeProfileSlot) linkStopDeferred = stopDef
                    val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                    val registeredAtMs = AtomicLong(0L)
                    val sessionSeq = nextControlSessionSeq.incrementAndGet()
                    rt.acceptingSessionSeq = sessionSeq
                    lateinit var session: LinkSession
                    session = LinkSession(
                        noiseHost = noiseHost,
                        vmId = vmId,
                        vmAuthToken = chosen.vmAuthToken,
                        device = buildDeviceDescription(pairing.nodeId),
                        registerDevice = true,
                        commandSlots = rt.commandSlots,
                        onCommandEvent = CallDiagnostics::record,
                        ownerGuard = { st.matchesPairing(ownerKey) },
                        onRegistered = { resolvedMuseName ->
                            registeredAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                            CallDiagnostics.record("control", "registered")
                            handleControlRegistered(
                                ownerKey = ownerKey,
                                pairingUsername = pairing.username,
                                vmId = vmId,
                                vmAuthToken = chosen.vmAuthToken,
                                noiseHost = noiseHost,
                                session = session,
                                resolvedMuseName = resolvedMuseName,
                                sessionSeq = sessionSeq,
                                slot = slot,
                            )
                        },
                        onUnpaired = {
                            handleRemoteUnpair(ownerKey, slot)
                        },
                        commands = { buildDeviceCommands(this, ownerKey, soundPlayerFor(ownerKey)) },
                        crashReports = st.crashReports,
                    )

                    val outcome = runControlSession(ownerKey, session, stopDef, slot)
                    if (!isActive) break
                    if (!st.matchesPairing(ownerKey)) continue

                    val regAt = registeredAtMs.get()
                    val registeredLivedMs = if (regAt > 0L) (SystemClock.elapsedRealtime() - regAt).coerceAtLeast(0L) else 0L
                    when (outcome) {
                        LinkOutcome.UNPAIRED -> {
                            handleRemoteUnpair(ownerKey, slot)
                        }
                        LinkOutcome.AUTH_REJECTED, LinkOutcome.FORBIDDEN -> {
                            links.clearPrewarmedVoiceLink(clearVmCache = true, ownerKey = ownerKey)
                            delay(backoff.onSessionEnded(outcome, registeredLivedMs))
                        }
                        LinkOutcome.UNREACHABLE -> {
                            if (wakeJob?.isActive != true) {
                                wakeJob = launch { st.wake(pairing, vmId) }
                            }
                            delay(backoff.onSessionEnded(outcome, registeredLivedMs))
                        }
                        LinkOutcome.STOPPED, LinkOutcome.CLOSED -> {
                            delay(backoff.onSessionEnded(outcome, registeredLivedMs))
                        }
                    }
                }
            } finally {
                wakeJob?.cancel()
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                val ctx = appContext ?: continue
                for (slot in listOf("A", "B")) {
                    val pairing = profileRuntime(ctx, slot).store.loadPairing() ?: continue
                    val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                    if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                        rotateDeviceTokenWithStatus(pairing, slot)
                    }
                }
            }
        }
    }

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
        slot: String = slotForOwner(ownerKey) ?: activeProfileSlot,
    ): LinkOutcome {
        val ctx = appContext
        val rt = if (ctx != null) profileRuntime(ctx, slot) else profileRuntimeOrNull(slot)
        val st = rt?.store ?: store
        val outcome = try {
            session.run(stopDef)
        } finally {
            if (slot == activeProfileSlot) closeSoundPlayer()
            // Only clear our own session: a restarted loop may already
            // have registered a replacement that must not be evicted by
            // this old session finally ending.
            rt?.controlLink?.updateAndGet { cur ->
                if (cur != null && cur.session === session) null else cur
            }
            if (rt != null && rt.disconnectedSinceMs == 0L &&
                !hasLiveControlSession(ownerKey)
            ) {
                rt.disconnectedSinceMs = SystemClock.elapsedRealtime()
            }
            activeControlLink.updateAndGet { cur ->
                if (cur != null && cur.session === session) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.matchesPairing(ownerKey)) return outcome
        if (slot == activeProfileSlot) {
            _state.update { s ->
                if (hasLiveControlSession(ownerKey)) s
                else s.copy(
                    linkConnected = false,
                    linkStatusText = if (s.isPaired) {
                        sf(R.string.status_reconnecting, "%1\$s reconnecting…", s.museName)
                    } else {
                        s(R.string.status_unpaired, "Unpaired")
                    },
                )
            }
        }
        return outcome
    }

    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        // Active profile only; hidden-profile unpair is handled in
        // handleRemoteUnpair without touching the shown display.
        val rt = profileRuntimeOrNull(activeProfileSlot)
        val st = rt?.store ?: store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            stopBlePairing()
            closeSoundPlayer()
            rt?.stopDeferred?.complete(Unit)
            linkStopDeferred?.complete(Unit)
            rt?.controlLink?.set(null)
            activeControlLink.set(null)
            val baseDir = rt?.dir ?: storeDir ?: appContext?.let { profileDir(it, activeProfileSlot) }
            if (st != null) {
                if (baseDir != null) {
                    AvatarSync.reconcileAndLoadCache(baseDir) { st.loadPairing()?.pairingId ?: "" }
                }
            } else if (baseDir != null) {
                AvatarSync.clearCache(baseDir)
            }
            rt?.snapshot = ProfileDisplaySnapshot()
            rt?.avatarSyncJob?.cancel()
            rt?.avatarSyncJob = null
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            stopNaming()
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        _state.update { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                chats = ChatTargets(),
                activeChatName = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = s(R.string.status_unpaired, "Unpaired"),
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                workStatus = null,
                notifyStatus = null,
                transcriptText = "",
                transcriptUserParts = emptyList(),
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(
        pairing: SavedPairing,
        slot: String = slotForOwner(pairing.pairingId) ?: activeProfileSlot,
    ): Pair<Boolean, Int?> {
        val ctx = appContext
        val rt = if (ctx != null) profileRuntime(ctx, slot) else profileRuntimeOrNull(slot)
        val st = rt?.store ?: store ?: return false to null
        if (st.loadPairing()?.pairingId != pairing.pairingId) return false to null
        val result = st.refresh(pairing)
        if (result.first || result.second == 401) {
            links.clearPrewarmedVoiceLink(clearVmCache = true, ownerKey = pairing.pairingId)
        }
        if (result.second == 401 && st.loadPairing() == null) {
            rt?.snapshot = ProfileDisplaySnapshot()
            if (slot == activeProfileSlot) {
                handleAuthUnpaired("refresh_rejected", s(R.string.error_device_token_rejected, "Device token rejected. Please pair again."))
            }
        }
        return result
    }

    internal fun levelForPercent(percent: Int, max: Int): Int = (percent * max / 100.0).roundToInt()

    internal fun buildDeviceDescription(nodeId: String): DeviceDescription =
        DeviceDescription(
            nodeId = nodeId,
            displayName = "Echo Show 5",
            version = MuseApi.APP_VERSION,
            modelId = "echo-show-5-cronos",
            modelName = "Amazon Echo Show 5 2nd Gen",
            guide = deviceGuide(s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE)),
        )

    private val chat = ChatController(
        _state,
        { owner -> runtimeForOwner(owner) != null || store?.matchesPairing(owner) == true },
        { owner -> controlSessionFor(owner) },
        { owner -> runtimeForOwner(owner)?.dir ?: storeDir },
        ::mainChatNames, ::s,
        chatsForOwner = { owner ->
            runtimeForOwner(owner)?.let { rt ->
                rt.snapshot.takeIf { it.ownerKey == owner }?.chats
                    ?: ChatTargets.load(rt.dir, owner, mainChatNames())
            }
        },
        onChatsChanged = { owner, chats ->
            runtimeForOwner(owner)?.let { rt ->
                rt.snapshot = rt.snapshot.copy(ownerKey = owner, chats = chats)
            }
        },
    )

    internal suspend fun changeChat(
        owner: String,
        name: String,
        action: ChatAction,
        session: LinkSession? = controlSessionFor(owner),
        threadId: String = "",
    ): ChatTargets = chat.changeChat(owner, name, action, session, threadId)

    private fun chatCommands(session: LinkSession, owner: String): List<Command> {
        val firstMsg = s(R.string.chat_first_message, ChatTargets.FIRST_MESSAGE)
        val name = Parameter(JsonType.STRING, "Exact local chat name, up to 32 characters.")
        fun status(chats: ChatTargets): JSONObject {
            val state = _state.value
            return JSONObject().put("next", chats.selected)
                .put("active", if (state.callPhase == CallPhase.IDLE) JSONObject.NULL else state.activeChatName)
        }
        return listOf(
            Command(
                "chat.current",
                "Get the active and next voice and video call destinations on Echo Muse, including side chats.",
            ) {
                status(chat.chatsFor(owner, session))
            },
            Command(
                "chat.list",
                "List main and side chats available for voice and video calls on this Echo Muse. Check before creating or switching.",
            ) {
                val chats = chat.chatsFor(owner, session)
                status(chats).put("names", JSONArray(listOf(ChatTargets.MAIN) + chats.threads.keys))
            },
            Command(
                "chat.switch",
                "Select a listed side chat or Main for future voice and video calls on Echo Muse. The current call stays in place.",
                required = mapOf("name" to name),
            ) {
                status(changeChat(owner, it.getString("name"), ChatAction.SELECT, session))
            },
            Command(
                "chat.create",
                "Create a side chat for voice and video calls on Echo Muse. " +
                    "Set select=true to use it from the next call. " +
                    "Ask permission before sending \"$firstMsg\" to a new chat. Never retry automatically.",
                required = mapOf(
                    "name" to name,
                    "select" to Parameter(JsonType.BOOLEAN, "Use for future calls if true."),
                    "confirmed" to Parameter(JsonType.BOOLEAN, "User confirmed sending the initial message."),
                ),
            ) {
                if (!it.getBoolean("confirmed")) throw CommandFailure("confirmation_required", s(R.string.chat_error_confirmation_required, "Confirmation is required before creating a chat."))
                val action = if (it.getBoolean("select")) ChatAction.CREATE_AND_SELECT else ChatAction.CREATE
                status(changeChat(owner, it.getString("name"), action, session))
            },
            Command(
                "chat.register_existing",
                "Register an existing Muse side chat (created in the app/browser) as a call destination on Echo Muse, by its thread/chat UUID. " +
                    "The device cannot list existing chats, so supply the ID. No message is sent. " +
                    "Set select=true to make it the standard destination for future voice and video calls; the selection persists across restarts.",
                required = mapOf(
                    "name" to name,
                    "thread_id" to Parameter(JsonType.STRING, "UUID of the existing side chat."),
                    "select" to Parameter(JsonType.BOOLEAN, "Use for future calls if true."),
                ),
            ) {
                val action = if (it.getBoolean("select")) ChatAction.REGISTER_AND_SELECT else ChatAction.REGISTER
                status(changeChat(owner, it.getString("name"), action, session, it.getString("thread_id")))
            },
        )
    }

    internal fun buildDeviceCommands(
        session: LinkSession,
        ownerKey: String,
        player: SoundPlayer,
    ): List<Command> {
        suspend fun invokeGuarded(cmdName: String, params: JSONObject): JSONObject {
            if (runtimeForOwner(ownerKey) == null && store?.matchesPairing(ownerKey) != true) {
                throw CommandFailure("unpaired", "unpaired")
            }
            if (!ProfileCommandPolicy.mayRun(cmdName, isActiveOwner(ownerKey))) {
                throw CommandFailure(
                    "inactive_profile",
                    "This Muse profile is connected but not shown on the device; " +
                        "speaker/display/media/wake commands run only for the shown profile.",
                )
            }
            return dispatchDeviceCommand(cmdName, params, ownerKey)
        }
        val percentParam = mapOf(
            "percent" to Parameter(JsonType.INTEGER, "Absolute percentage from 0 to 100 inclusive."),
        )
        val wakeCommands = WakeCommandController.buildCommands { cmdName, params ->
            invokeGuarded(cmdName, params)
        }
        return listOf(
            session.soundPlayCommand(player),
            Command(
                name = "echomuse.health",
                description = "Report muse-gadget-android sdk_version, uptime, JVM memory usage, and wake-word status on Echo Show 5.",
            ) { params -> invokeGuarded("echomuse.health", params) },
            Command(
                name = "display.card",
                description = "Show or clear a short text note on the Echo Show 5 ambient standby display.",
                required = mapOf(
                    "text" to Parameter(JsonType.STRING, "Note text to pin on screen, or empty string to clear."),
                ),
            ) { params -> invokeGuarded("display.card", params) },
            Command(
                name = "status.set_work",
                description = "Show or clear the working avatar and work-status text on standby. Push working=true with a short summary when starting long background work, update text on phase changes, and push working=false when done. Text scrolls on the round display when long. Expires after ttl_seconds (default 900, max 3600).",
                required = mapOf(
                    "working" to Parameter(JsonType.BOOLEAN, "True while Muse is working on a long task; false to clear."),
                ),
                optional = mapOf(
                    "text" to Parameter(JsonType.STRING, "Short work summary, up to 200 characters."),
                    "ttl_seconds" to Parameter(JsonType.INTEGER, "Seconds until the status auto-clears (1-3600, default 900)."),
                ),
            ) { params -> invokeGuarded("status.set_work", params) },
            Command(
                name = "status.set_notify",
                description = "Blink the standby perimeter ring briefly to get the user's attention (first 2 minutes, then a dim static badge with a 10-second reblink every 5 minutes; tap snoozes 10 minutes): level=card (amber double-blink) when an approval card or decision is waiting, level=important (slow red blink) for important content, level=info (gentle cyan pulse) for a plain notice, level=clear to stop. Optional text is shown with the notice. Expires after ttl_seconds (default 1800, max 86400). Clear it once the user has acted. The physical LED blink is separately time-boxed by physical_led_seconds (default 120, max 300) and never runs during a call or wake-word listening, since it may gate the mic; the screen ring continues regardless.",
                required = mapOf(
                    "level" to Parameter(JsonType.STRING, "info | important | card | clear."),
                ),
                optional = mapOf(
                    "text" to Parameter(JsonType.STRING, "Short notice text, up to 200 characters."),
                    "ttl_seconds" to Parameter(JsonType.INTEGER, "Seconds until the blink auto-clears (1-86400, default 1800)."),
                    "card_id" to Parameter(JsonType.STRING, "Caller-chosen card ID echoed back in the tap result."),
                    "title" to Parameter(JsonType.STRING, "Card title shown on standby, up to 60 characters."),
                    "body" to Parameter(JsonType.STRING, "Card body shown on standby, up to 300 characters."),
                    "physical_led_seconds" to Parameter(JsonType.INTEGER, "Seconds the physical mute LED may blink (0-300, default 120; 0 = screen ring only). Driving it may gate the mic, so it is time-boxed, suppressed during calls and wake-word listening, and auto-restores; the screen ring continues for the full ttl_seconds (dim static after its 2-minute blink window)."),
                    "actions" to Parameter(JsonType.STRING, "JSON array string of up to 3 {id,label} buttons shown on the card, e.g. [{\"id\":\"approve\",\"label\":\"Approve\"}]. Tapping records the result; read it with status.get_notify."),
                ),
            ) { params -> invokeGuarded("status.set_notify", params) },
            Command(
                name = "status.get_notify",
                description = "Report the active notify card and the last card button tapped on this Echo Spot (card_id, action_id, at_wall_ms). Poll after pushing a card with actions; a tap clears the card.",
            ) { params -> invokeGuarded("status.get_notify", params) },
            Command(
                name = "camera.check",
                description = "Report camera metadata on this Echo Spot: camera_count, permission_granted, lens facing, max preview size, and state (no_camera | permission_needed | ready). Metadata only: this never opens the camera. The one-frame operation test runs only from an explicit on-device Settings > Camera check tap; open_test=true returns needs_on_device_tap. On the current OS camera_count is 0, which is expected; re-check after an OS with camera support.",
                optional = mapOf(
                    "open_test" to Parameter(JsonType.BOOLEAN, "Ask for the frame test; always refused remotely with needs_on_device_tap."),
                ),
            ) { params -> invokeGuarded("camera.check", params) },
            Command(
                name = "settings.get_space_state",
                description = "Report the Space settings revision and updatedAt currently applied on this Echo Spot (-1 when none). Compare with the settings Space revision before pushing.",
            ) { params -> invokeGuarded("settings.get_space_state", params) },
            Command(
                name = "settings.apply_space",
                description = "Apply Echo Muse settings authored in the settings Space. Pass revision, updatedAt, and the settings object exactly as read from the Space (strip defaults). Only a strictly newer revision is applied; re-sending the same revision is a no-op. Applies standby element layout/visibility, swipe pages, alarm badge, weather place/swipe, seconds/page indicator, and audio/display levels.",
                required = mapOf(
                    "revision" to Parameter(JsonType.INTEGER, "Space settings revision; must be newer than the applied revision."),
                    "settings" to Parameter(JsonType.OBJECT, "The settings object from the Space getsettings result, unchanged."),
                ),
                optional = mapOf(
                    "updatedAt" to Parameter(JsonType.STRING, "Space settings updatedAt timestamp, passed through unchanged."),
                ),
                timeoutMs = 30_000L,
            ) { params -> invokeGuarded("settings.apply_space", params) },
            Command(
                name = NAME_SET,
                description = "Set the name that Echo Muse is asking for right now. Only works during that question.",
                required = mapOf(
                    "name" to Parameter(JsonType.STRING, "Only the name or nickname from the user's answer, up to ${Naming.MAX_LENGTH} characters."),
                ),
            ) { params -> invokeGuarded(NAME_SET, params) },
            Command(
                name = "audio.set_volume",
                description = "Set media volume to the nearest supported step. Zero mutes playback.",
                required = percentParam,
            ) { params -> invokeGuarded("audio.set_volume", params) },
            Command(
                name = "audio.set_alarm_volume",
                description = "Set alarm volume (used by sound.play) to the nearest supported step, separate from media volume. Zero mutes playback.",
                required = percentParam,
            ) { params -> invokeGuarded("audio.set_alarm_volume", params) },
            Command(
                name = "display.set_brightness",
                description = "Set manual system brightness. Zero means minimum, not screen off. Night dim still overrides brightness outside calls.",
                required = percentParam,
            ) { params -> invokeGuarded("display.set_brightness", params) },
        ) + chatCommands(session, ownerKey) + wakeCommands + MediaControls.descriptions.map { (name, description) ->
            Command(name = name, description = description) { params -> invokeGuarded(name, params) }
        }
    }

    internal suspend fun dispatchDeviceCommand(name: String, params: JSONObject, ownerKey: String): JSONObject {
        if (commandPermissions.isPending(name, ownerKey, SystemClock.elapsedRealtime())) {
            throw CommandPermissions.pendingError()
        }
        return try {
            executeDeviceCommand(name, params, ownerKey)
        } catch (e: CommandFailure) {
            if (e.code != CommandPermissions.REQUIRED) throw e
            val requested = withContext(Dispatchers.Main.immediate) {
                if (!isActiveOwner(ownerKey)) {
                    CommandFailure("inactive_profile", "This Muse profile is connected but not shown on the device.")
                } else {
                    commandPermissions.request(name, params, ownerKey, SystemClock.elapsedRealtime())
                }
            }
            throw requested
        }
    }

    private val deviceCommands = DeviceCommandHandler(
        _state, { store }, { appContext }, ::closeSoundPlayer, wakeCommandController,
        activeProfile = { activeProfileSlot },
        storeForOwner = { owner -> runtimeForOwner(owner)?.store },
        slotForOwner = { owner -> slotForOwner(owner) },
        snapshotForOwner = { owner ->
            runtimeForOwner(owner)?.snapshot?.takeIf { it.ownerKey == owner }
        },
        updateSnapshot = { owner, change ->
            runtimeForOwner(owner)?.let { rt -> rt.snapshot = change(rt.snapshot) }
        },
    )

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        if (ownerKey != null && runtimeForOwner(ownerKey) != null &&
            !ProfileCommandPolicy.mayRun(name, isActiveOwner(ownerKey))
        ) {
            throw CommandFailure("inactive_profile", "This Muse profile is connected but not shown on the device.")
        }
        return if (name == NAME_SET) setNameFromMuse(params, ownerKey)
        else deviceCommands.executeDeviceCommand(name, params, ownerKey, onBeforeStateUpdateForTest)
    }

    private fun isNetworkOnline(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /**
     * Mains-powered standby device: hold CPU + Wi-Fi awake so Doze / Wi-Fi
     * power-save cannot silently drop the control link overnight (the
     * 2026-12-28 23:28 offline episode). Released only on destroy.
     */
    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:resident")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            DiagLog.log("wake lock failed: ${e.message}")
        }
        try {
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "echomuse:resident")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            DiagLog.log("wifi lock failed: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        CallDiagnostics.snapshot().forEach { writer.println(it) }
    }

    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, EchoMuseService::class.java)
            context.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        DiagLog.log("service onCreate")
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        acquireLocks()
        KeepAlive.schedule(this)
        EchoMuseRuntime.initialize(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        acquireLocks()
        KeepAlive.schedule(this)
        EchoMuseRuntime.initialize(this)
        EchoMuseRuntime.refreshPermissions()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the home activity away must not take the resident link
        // down with it; ask the system to bring the service back.
        DiagLog.log("service onTaskRemoved; scheduling restart")
        KeepAlive.schedule(this)
        try { start(this) } catch (_: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        DiagLog.log("service onDestroy")
        releaseLocks()
        EchoMuseRuntime.closeSoundPlayer()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannel()
        if (android.os.Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
        }
        EchoMuseRuntime.onConfigurationChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_content_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "jp.nuits.echomuse.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "jp.nuits.echomuse.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "jp.nuits.echomuse.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "jp.nuits.echomuse.ACTION_START_CALL"
        const val ACTION_HANGUP = "jp.nuits.echomuse.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "jp.nuits.echomuse.ACTION_TOGGLE_WAKEWORD"
        const val ACTION_TOGGLE_MIC_MUTE = "jp.nuits.echomuse.ACTION_TOGGLE_MIC_MUTE"
        const val ACTION_SET_MIC_MUTE = "jp.nuits.echomuse.ACTION_SET_MIC_MUTE"
        // Space settings manual import/state. This receiver is exported
        // only with android.permission.DUMP, so in practice only adb shell
        // / system callers can use it; other apps cannot push settings.
        const val ACTION_APPLY_SETTINGS = "jp.nuits.echomuse.APPLY_SETTINGS"
        const val ACTION_GET_SPACE_STATE = "jp.nuits.echomuse.GET_SPACE_STATE"

        internal fun startCall(intent: Intent, start: (String?) -> Boolean): Boolean {
            if (!intent.hasExtra("thread_id")) return start(null)
            val threadId = intent.getStringExtra("thread_id")?.takeIf { it.isNotBlank() } ?: return false
            return start(threadId)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing(force = intent.getBooleanExtra("force", false))
                val state = EchoMuseRuntime.state.value
                resultCode = if (state.pairingWindowOpen) 0 else 1
                resultData = if (state.pairingWindowOpen) "OK: BLE advertising as ${state.bleName}" else state.pairingStatusText
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                val started = startCall(intent) { EchoMuseRuntime.startVoiceCall(threadId = it) }
                resultCode = if (started) 0 else 1
                resultData = if (started) "OK: starting call" else "ERROR: invalid thread_id or call unavailable"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            ACTION_TOGGLE_MIC_MUTE -> {
                val next = EchoMuseRuntime.toggleSoftwareMicMuted()
                resultCode = 0
                resultData = "OK: softwareMicMuted=$next"
            }
            ACTION_SET_MIC_MUTE -> {
                val next = intent.getBooleanExtra("muted", true)
                EchoMuseRuntime.setSoftwareMicMuted(next)
                resultCode = 0
                resultData = "OK: softwareMicMuted=$next"
            }
            ACTION_APPLY_SETTINGS -> {
                // Extras: json (payload string) or json_base64 (same,
                // base64-encoded to avoid shell quoting), force (boolean,
                // apply even when the revision is not newer; local use).
                try {
                    val payload = when {
                        intent.hasExtra("json_base64") ->
                            SpaceSettings.decodeBase64Payload(
                                intent.getStringExtra("json_base64") ?: "",
                            )
                        intent.hasExtra("json") ->
                            JSONObject(intent.getStringExtra("json") ?: "")
                        else -> throw IllegalArgumentException(
                            "pass --es json '...' or --es json_base64 '...'",
                        )
                    }
                    val result = SpaceSettings.apply(
                        context,
                        payload,
                        force = intent.getBooleanExtra("force", false),
                    )
                    resultCode = 0
                    resultData = result.toString()
                } catch (e: Exception) {
                    resultCode = 1
                    resultData = "ERROR: ${e.message}"
                }
            }
            ACTION_GET_SPACE_STATE -> {
                resultCode = 0
                resultData = SpaceSettings.stateJson(context).toString()
            }
            "jp.nuits.echomuse.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                EchoMuseRuntime.applyUiPreview(mode)
                resultCode = 0
                resultData = "OK: preview=$mode"
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) return
        DiagLog.init(context)
        DiagLog.log("boot receiver: $action")
        KeepAlive.schedule(context)
        try {
            EchoMuseService.start(context)
        } catch (e: Exception) {
            DiagLog.log("boot service start failed: ${e.message}")
        }
        if (action != Intent.ACTION_BOOT_COMPLETED) return
        val plan = BootLaunch.plan(context)
        // Exempt when default home / overlay is granted; silently dropped
        // by Android 10+ background-launch restrictions otherwise, which
        // is why the fallback below exists. See BootLaunch.
        try {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } catch (_: Exception) {
        }
        if (plan == BootLaunchPlan.DIRECT_WITH_FULLSCREEN_FALLBACK) {
            postBootFallbackNotification(context)
        }
    }

    private fun postBootFallbackNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                BOOT_CHANNEL_ID,
                context.getString(R.string.notif_boot_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { setShowBadge(false) }
        )
        val pi = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Full-screen intent: launches standby directly while the device
        // is locked/asleep; while unlocked it degrades to a heads-up the
        // user taps. It cannot silently foreground the UI on an unlocked
        // device, so Settings guides the user to grant home/overlay.
        val notification = Notification.Builder(context, BOOT_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.notif_boot_title))
            .setContentText(context.getString(R.string.notif_boot_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setTimeoutAfter(120_000L)
            .build()
        try {
            nm.notify(BOOT_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS denied on newer Android; service still runs.
        }
    }

    private companion object {
        const val BOOT_CHANNEL_ID = "echomuse_boot"
        const val BOOT_NOTIFICATION_ID = 1002
    }
}
