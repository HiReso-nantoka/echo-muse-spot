package jp.nuits.echomuse.customwake

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Adapter interface for a host app's built-in standard wake-word detector (such as "Hey Muse").
 * Keeps `:custom-wake` completely independent of any specific SDK or communication library.
 */
interface StandardWakeDetector : Closeable {
    fun setSuppressed(suppressed: Boolean)
    fun resetWithThreshold(cutoff: Float)
    fun resetWindow(cutoff: Float)
    fun reset()
    fun feed24k(pcm: ShortArray, size: Int): Boolean
    fun feedPcm(pcm: ByteArray, sampleRateHz: Int): Boolean
    fun takePeakScore(): Float
    fun takePeakWindowMean(): Float
}

enum class WakeParamType {
    STRING,
    INTEGER,
    BOOLEAN,
}

data class WakeCommandParam(
    val type: WakeParamType,
    val description: String,
)

data class WakeCommandSpec(
    val name: String,
    val description: String,
    val required: Map<String, WakeCommandParam> = emptyMap(),
    val optional: Map<String, WakeCommandParam> = emptyMap(),
    val execute: (JSONObject) -> JSONObject,
)

class WakeCommandException(val code: String, override val message: String) : RuntimeException(message)

data class WakeEngineState(
    val loadFailed: Boolean = false,
    val library: WakeLibrary? = null,
    val activeCustomLabel: String? = null,
    val activeThreshold: Int? = null,
    val trainingModelNumber: Int? = null,
    val trainingProgress: Int? = null,
)

/**
 * Single audio-thread detector session multiplexing the built-in [StandardWakeDetector],
 * custom [EnsembleScorer], and enrollment [CaptureRequest] without opening a second AudioRecord.
 */
class WakeAudioSession internal constructor(
    private val loadAsset: (String) -> ByteArray,
    private val standardFactory: () -> StandardWakeDetector,
) : Closeable {
    private var standard: StandardWakeDetector? = null
    private var extractor: SpeechFeatures? = null
    private var scorer: EnsembleScorer? = null
    private var threshold = 0f
    private var suppressed = false

    fun setSuppressed(suppressed: Boolean) {
        this.suppressed = suppressed
        standard?.setSuppressed(suppressed)
        if (suppressed) scorer?.resetWindow()
    }

    fun select(model: CustomWakeModel?, cutoff: Float, enrolling: Boolean) {
        threshold = cutoff
        scorer = if (enrolling) null else model?.let(::EnsembleScorer)
        if (model != null || enrolling) {
            standard?.close()
            standard = null
            if (extractor == null) extractor = SpeechFeatures(loadAsset)
            extractor!!.reset()
        } else {
            extractor?.close()
            extractor = null
            if (standard == null) standard = standardFactory()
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
        scorer?.resetAll()
    }

    fun feed24k(
        pcm: ShortArray,
        size: Int,
        capture: CaptureRequest? = null,
        captureReady: Boolean = true,
    ): Boolean {
        val pipeline = extractor ?: return standard!!.feed24k(pcm, size)
        var hit = false
        pipeline.feedWithBlock(pcm, size) { features, energy, block16k ->
            if (capture != null) {
                if (captureReady) capture.append(features, energy, block16k)
            } else if (!suppressed && scorer!!.append(features) > threshold) {
                hit = true
            }
        }
        return hit
    }

    fun feedCaptured(
        nativePcm: ByteArray,
        nativeSampleRate: Int,
        pcm24k: ByteArray,
        capture: CaptureRequest? = null,
        captureReady: Boolean = true,
    ): Boolean {
        val pipeline = extractor ?: return standard!!.feedPcm(nativePcm, sampleRateHz = nativeSampleRate)
        var hit = false
        pipeline.feedPcmWithBlock(nativePcm, nativeSampleRate, pcm24k) { features, energy, block16k ->
            if (capture != null) {
                if (captureReady) capture.append(features, energy, block16k)
            } else if (!suppressed && scorer!!.append(features) > threshold) {
                hit = true
            }
        }
        return hit
    }

    fun takePeakScore(): Float = scorer?.peak ?: standard!!.takePeakScore()
    fun takePeakWindowMean(): Float = scorer?.score ?: standard!!.takePeakWindowMean()

    override fun close() {
        extractor?.close()
        extractor = null
        standard?.close()
        standard = null
    }
}

/**
 * Main facade for `:custom-wake`: manages persistence, headless state flow, audio-thread sessions,
 * multi-condition waveform augmentation, on-device ensemble training, and voice-command specs.
 */
class WakeEngine(
    val store: WakeStore,
    internal val loadAsset: (String) -> ByteArray,
    private val standardDetectorFactory: () -> StandardWakeDetector,
    private val standardWakeLabel: () -> String = { "Hey Muse" },
    private val onLibraryChanged: () -> Unit = {},
) : Closeable {

    constructor(
        context: Context,
        standardDetectorFactory: () -> StandardWakeDetector,
        file: File = File(context.applicationContext.noBackupFilesDir, "family-wake.json"),
        standardWakeLabel: () -> String = { "Hey Muse" },
        onLibraryChanged: () -> Unit = {},
    ) : this(
        store = WakeStore(file),
        loadAsset = { name -> context.applicationContext.assets.open("wake/$name").use { it.readBytes() } },
        standardDetectorFactory = standardDetectorFactory,
        standardWakeLabel = standardWakeLabel,
        onLibraryChanged = onLibraryChanged,
    )

    val recording = AtomicReference<CaptureRequest?>()

    @Volatile
    var trialModel: CustomWakeModel? = null

    private val augmentMutex = Mutex()
    private var augmentExtractor: SpeechFeatures? = null

    private val _state = MutableStateFlow(snapshotState())
    val state: StateFlow<WakeEngineState> = _state.asStateFlow()

    private fun snapshotState(trainingModel: Int? = null, progress: Int? = null): WakeEngineState {
        if (store.loadFailed) {
            return WakeEngineState(loadFailed = true)
        }
        val lib = store.library
        val active = lib.active
        val std = standardWakeLabel()
        return WakeEngineState(
            loadFailed = false,
            library = lib,
            activeCustomLabel = active?.let { lib.modelLabel(it.number, std) },
            activeThreshold = active?.threshold,
            trainingModelNumber = trainingModel,
            trainingProgress = progress,
        )
    }

    fun refreshState() {
        _state.update { prev ->
            snapshotState(prev.trainingModelNumber, prev.trainingProgress)
        }
    }

    fun updateLibrary(change: (WakeLibrary) -> WakeLibrary): WakeLibrary {
        val updated = store.update(change)
        refreshState()
        onLibraryChanged()
        return updated
    }

    fun resetUnreadableLibrary(): WakeLibrary {
        val fresh = store.resetUnreadable()
        refreshState()
        onLibraryChanged()
        return fresh
    }

    fun createAudioSession(): WakeAudioSession = WakeAudioSession(loadAsset, standardDetectorFactory)

    fun clearActiveSessionState() {
        trialModel = null
        recording.getAndSet(null)?.cancel()
    }

    suspend fun releaseAugmentResources() {
        augmentMutex.withLock {
            augmentExtractor?.close()
            augmentExtractor = null
        }
    }

    /**
     * Records one positive wake-word utterance (~3.6s window) and extracts 3 multi-condition
     * ONNX waveform variants off the audio thread, discarding all raw PCM immediately.
     */
    suspend fun recordUtterance(
        timeoutMs: Long = 11_000L,
        startedAtElapsedMs: Long = elapsedRealtimeSafe(),
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        onStart: () -> Unit = {},
    ): EnrolledUtterance {
        val request = CaptureRequest(
            negative = false,
            totalSteps = ENROLL_POSITIVE_STEPS,
            startedAtElapsedMs = startedAtElapsedMs,
            onStart = onStart,
        )
        check(recording.compareAndSet(null, request)) { "Recording already in progress" }
        val captured = try {
            withTimeout(timeoutMs) { request.result.await() }
        } finally {
            recording.compareAndSet(request, null)
        }
        return try {
            val slice = captured.slice16k
            val variants = if (slice != null) {
                withContext(dispatcher) {
                    augmentMutex.withLock {
                        val feat = augmentExtractor ?: SpeechFeatures(loadAsset).also { augmentExtractor = it }
                        WaveformAugmenter.extractVariants(
                            slice16k = slice,
                            warmupBlocks = captured.warmupBlocks,
                            windowBlocks = captured.windowBlocks,
                            features = feat,
                        )
                    }
                }
            } else {
                emptyList()
            }
            EnrolledUtterance(captured.primaryClip, variants)
        } finally {
            captured.zeroPcm()
        }
    }

    /** Records a 4.0-second negative feature clip (normal everyday talk, household sound, or similar phrase). */
    suspend fun recordNegativeClip(
        steps: Int = ENROLL_NEGATIVE_STEPS,
        timeoutMs: Long = 11_000L,
        startedAtElapsedMs: Long = elapsedRealtimeSafe(),
        onStart: () -> Unit = {},
    ): String {
        val request = CaptureRequest(
            negative = true,
            totalSteps = steps,
            startedAtElapsedMs = startedAtElapsedMs,
            onStart = onStart,
        )
        check(recording.compareAndSet(null, request)) { "Recording already in progress" }
        try {
            val captured = withTimeout(timeoutMs) { request.result.await() }
            return captured.primaryClip
        } finally {
            recording.compareAndSet(request, null)
        }
    }

    /** Runs 4-fold cross-validation + 3-seed full-data ensemble training completely on the device. */
    suspend fun trainOnDevice(
        modelNumber: Int,
        newName: String? = null,
        newAliases: Map<Int, String> = emptyMap(),
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        onProgress: (Int) -> Unit = {},
    ): TrainedCandidate {
        if (store.loadFailed) throw IllegalStateException("Wake data unreadable")
        val lib = store.library
        val profile = lib.profile(modelNumber)
        check(lib.canTrain(profile)) { "Model $modelNumber does not have enough training clips" }
        _state.update { snapshotState(modelNumber, 0) }
        try {
            val negBytes = withContext(Dispatchers.IO) { loadAsset("negatives.bin") }
            return WakeTrainer.trainProfile(
                profile = profile,
                householdSounds = lib.householdSounds,
                negativePackBytes = negBytes,
                newName = newName ?: profile.name,
                newAliases = newAliases,
                dispatcher = dispatcher,
            ) { pct ->
                _state.update { prev -> prev.copy(trainingModelNumber = modelNumber, trainingProgress = pct) }
                onProgress(pct)
            }
        } finally {
            _state.update { snapshotState(null, null) }
        }
    }

    /** Concise markdown guide section for Muse device registration (`DeviceDescription.guide`). */
    fun deviceGuideSection(): String = defaultGuideSection(standardWakeLabel())

    fun commandSpecs(): List<WakeCommandSpec> = commandSpecsFor { this }

    fun isWakeCommand(name: String): Boolean = isWakeCommandName(name)

    fun executeCommand(name: String, params: JSONObject): JSONObject = when (name) {
        "wakeword.list" -> executeListCommand()
        "wakeword.rename" -> executeRenameCommand(params)
        "wakeword.select" -> executeSelectCommand(params)
        else -> throw WakeCommandException("unsupported", "unknown command: $name")
    }

    private fun requireReadableLibrary(): WakeLibrary {
        if (store.loadFailed) {
            throw WakeCommandException("unavailable", "wake-word data could not be read")
        }
        return store.library
    }

    private fun strictIntParam(params: JSONObject, key: String): Int? {
        if (!params.has(key) || params.isNull(key)) return null
        val raw = params.opt(key)
        if (raw is Boolean || raw !is Number) {
            throw WakeCommandException("invalid_params", "$key must be an integer")
        }
        val d = raw.toDouble()
        if (!d.isFinite() || d % 1.0 != 0.0 || d < Int.MIN_VALUE || d > Int.MAX_VALUE) {
            throw WakeCommandException("invalid_params", "$key must be an integer")
        }
        return d.toInt()
    }

    private fun profileSummaryJson(lib: WakeLibrary, profile: WakeProfile): JSONObject {
        val std = standardWakeLabel()
        return JSONObject()
            .put("model_number", profile.number)
            .put("name", profile.name)
            .put("display_name", lib.modelLabel(profile.number, std))
            .put("trained", profile.model != null)
            .put("active", lib.activeNumber == profile.number)
            .put("threshold", profile.threshold)
            .put("similar_phrases", profile.similarPhrases.size)
            .put(
                "members",
                JSONArray(
                    profile.speakers.map { sp ->
                        JSONObject()
                            .put("member_number", sp.number)
                            .put("alias", sp.alias)
                            .put("clips", sp.clips.size)
                            .put("talk_clips", sp.talkClips.size)
                    },
                ),
            )
    }

    private fun executeListCommand(): JSONObject {
        val lib = requireReadableLibrary()
        val std = standardWakeLabel()
        val active = lib.active
        return JSONObject()
            .put("standard", std)
            .put("active_model", lib.activeNumber ?: JSONObject.NULL)
            .put("active_name", active?.let { lib.modelLabel(it.number, std) } ?: std)
            .put("household_sounds", lib.householdSounds.size)
            .put("models", JSONArray(lib.profiles.map { profileSummaryJson(lib, it) }))
    }

    private fun executeRenameCommand(params: JSONObject): JSONObject {
        val lib = requireReadableLibrary()
        val modelNum = strictIntParam(params, "model_number")
            ?: throw WakeCommandException("invalid_params", "model_number must be an integer")
        val profile = lib.profileOrNull(modelNum)
            ?: throw WakeCommandException("not_found", "unknown model_number: $modelNum")
        val rawName = params.opt("name")
        if (rawName !is String) {
            throw WakeCommandException("invalid_params", "name must be a string")
        }
        val checked = try {
            rawName.checkedWakeLabel()
        } catch (_: IllegalArgumentException) {
            throw WakeCommandException("invalid_params", "name must be up to 40 valid characters")
        }
        val memberNum = strictIntParam(params, "member_number")
        val updated = if (memberNum != null) {
            if (profile.speakers.none { it.number == memberNum }) {
                throw WakeCommandException("not_found", "unknown member_number: $memberNum")
            }
            updateLibrary { it.renameMember(modelNum, memberNum, checked) }
        } else {
            if (checked.isBlank()) {
                throw WakeCommandException("invalid_params", "model name must not be blank")
            }
            updateLibrary { it.renameModel(modelNum, checked) }
        }
        return profileSummaryJson(updated, updated.profile(modelNum))
    }

    private fun executeSelectCommand(params: JSONObject): JSONObject {
        val lib = requireReadableLibrary()
        val modelNum = strictIntParam(params, "model_number")
            ?: throw WakeCommandException("invalid_params", "model_number must be an integer")
        if (modelNum < 0) {
            throw WakeCommandException("invalid_params", "model_number must be >= 0")
        }
        val target = if (modelNum == 0) {
            null
        } else {
            val profile = lib.profileOrNull(modelNum)
                ?: throw WakeCommandException("not_found", "unknown model_number: $modelNum")
            if (profile.model == null) {
                throw WakeCommandException("untrained", "model $modelNum is not trained yet")
            }
            modelNum
        }
        val updated = updateLibrary { it.select(target) }
        val std = standardWakeLabel()
        val active = updated.active
        return JSONObject()
            .put("active_model", updated.activeNumber ?: JSONObject.NULL)
            .put("active_name", active?.let { updated.modelLabel(it.number, std) } ?: std)
    }

    override fun close() {
        clearActiveSessionState()
        augmentExtractor?.close()
        augmentExtractor = null
    }

    companion object {
        fun isWakeCommandName(name: String): Boolean =
            name == "wakeword.list" || name == "wakeword.rename" || name == "wakeword.select"

        fun defaultGuideSection(standardLabel: String = "Hey Muse"): String =
            "- Supports custom on-device wake words alongside \"$standardLabel\". " +
                "Use `wakeword.list` to inspect configured models and member numbers, " +
                "`wakeword.rename` to rename a wake-word model or member alias (e.g. changing \"モデル01\" to \"へいくろすけ\" or member 1 to \"パパ\"), " +
                "and `wakeword.select` to switch between \"$standardLabel\" (model_number=0) and trained custom models. " +
                "Renaming changes the label only; the acoustic trigger stays what was recorded on the device."

        fun commandSpecsFor(engineProvider: () -> WakeEngine): List<WakeCommandSpec> = listOf(
            WakeCommandSpec(
                name = "wakeword.list",
                description = "List custom wake-word models, member aliases, clip counts, and the currently active wake word.",
            ) { params ->
                engineProvider().executeCommand("wakeword.list", params)
            },
            WakeCommandSpec(
                name = "wakeword.rename",
                description = "Rename a custom wake-word model or a member alias inside that model.",
                required = mapOf(
                    "model_number" to WakeCommandParam(WakeParamType.INTEGER, "Target model_number from wakeword.list."),
                    "name" to WakeCommandParam(WakeParamType.STRING, "New model name or member alias (up to 40 characters)."),
                ),
                optional = mapOf(
                    "member_number" to WakeCommandParam(WakeParamType.INTEGER, "If provided, renames this member inside model_number instead of the model."),
                ),
            ) { params ->
                engineProvider().executeCommand("wakeword.rename", params)
            },
            WakeCommandSpec(
                name = "wakeword.select",
                description = "Select the active wake word: 0 for the built-in Hey Muse detector, or a trained model_number from wakeword.list.",
                required = mapOf(
                    "model_number" to WakeCommandParam(WakeParamType.INTEGER, "0 for Hey Muse, or a trained model_number."),
                ),
            ) { params ->
                engineProvider().executeCommand("wakeword.select", params)
            },
        )

        private fun elapsedRealtimeSafe(): Long = try {
            SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            0L
        }
    }
}
