package jp.nuits.echomuse.service

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import jp.nuits.echomuse.BuildConfig
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.GadgetStateStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import kotlin.math.roundToInt

internal class DeviceCommandHandler(
    private val _state: MutableStateFlow<EchoMuseUiState>,
    private val store: () -> GadgetStateStore?,
    private val appContext: () -> Context?,
    private val closeSoundPlayer: () -> Unit,
    private val wakeCommands: WakeCommandController,
    private val activeProfile: () -> String = { "A" },
    private val storeForOwner: (String) -> GadgetStateStore? = { store() },
    private val slotForOwner: (String) -> String? = { null },
    private val snapshotForOwner: (String) -> ProfileDisplaySnapshot? = { null },
    private val updateSnapshot: (String, (ProfileDisplaySnapshot) -> ProfileDisplaySnapshot) -> Unit = { _, _ -> },
) {
    private fun isActiveOwner(owner: String?): Boolean =
        owner != null && store()?.matchesPairing(owner) == true
    private fun ownerStore(owner: String?): GadgetStateStore? =
        owner?.let(storeForOwner) ?: store()
    private fun GadgetStateStore.matchesPairing(owner: String) = loadPairing()?.pairingId == owner

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        return when {
            name in MediaControls.descriptions -> {
                if (ownerKey == null || store()?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext() ?: throw CommandFailure("unavailable", "device unavailable")
                if (!MediaControls.hasAccess(ctx)) throw CommandPermissions.missingAccess()
                MediaControls.execute(ctx, name)
            }
            WakeCommandController.isWakeCommandName(name) -> {
                if (ownerKey == null || store()?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                wakeCommands.execute(name, params)
            }
            name == "audio.set_volume" || name == "audio.set_alarm_volume" || name == "display.set_brightness" -> {
                val value = (params.opt("percent") as? Number)?.toDouble()
                if (value == null || value !in 0.0..100.0 || value % 1.0 != 0.0) {
                    throw CommandFailure("invalid_params", "percent must be an integer from 0 to 100")
                }
                if (ownerKey == null || store()?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext() ?: throw CommandFailure("unavailable", "device unavailable")
                val payload = JSONObject()
                if (name == "audio.set_volume" || name == "audio.set_alarm_volume") {
                    val audio = ctx.getSystemService(AudioManager::class.java)
                        ?: throw CommandFailure("unavailable", "audio unavailable")
                    if (audio.isVolumeFixed) throw CommandFailure("unsupported", "volume is fixed")
                    val stream = if (name == "audio.set_alarm_volume") AudioManager.STREAM_ALARM else AudioManager.STREAM_MUSIC
                    val max = audio.getStreamMaxVolume(stream)
                    audio.setStreamVolume(stream, EchoMuseRuntime.levelForPercent(value.toInt(), max), 0)
                    val actual = audio.getStreamVolume(stream)
                    if (actual == 0) closeSoundPlayer()
                    payload.put("percent", (actual * 100.0 / max).roundToInt())
                        .put("level", actual).put("max_level", max)
                } else {
                    if (!Settings.System.canWrite(ctx)) {
                        throw CommandPermissions.missingAccess()
                    }
                    val resolver = ctx.contentResolver
                    val level = EchoMuseRuntime.levelForPercent(value.toInt(), 255).coerceAtLeast(1)
                    if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, level) ||
                        !Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    ) throw CommandFailure("failed", "could not set manual brightness")
                    payload.put("percent", value.toInt()).put("level", level)
                        .put("night_dim_enabled", _state.value.nightDimEnabled)
                }
                payload
            }
            name == "echomuse.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                JSONObject()
                    .put("app_version", BuildConfig.APP_VERSION)
                    .put("sdk_version", BuildConfig.MUSE_GADGET_SDK_VERSION)
                    .put("custom_wake_version", BuildConfig.CUSTOM_WAKE_VERSION)
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
                    .put("active_profile", activeProfile())
                    .put("caller_profile", ownerKey?.let(slotForOwner) ?: JSONObject.NULL)
                    .put("caller_is_active_profile", isActiveOwner(ownerKey))
            }
            name == "display.card" -> {
                val st = ownerStore(ownerKey)
                if (ownerKey != null && st != null && !st.matchesPairing(ownerKey)) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                onBeforeStateUpdateForTest?.invoke()
                var accepted = true
                if (ownerKey != null) {
                    updateSnapshot(ownerKey) { it.copy(ownerKey = ownerKey, pinnedNotice = text) }
                }
                _state.update { prev ->
                    val ownerValid = ownerKey == null ||
                        ((st == null || st.matchesPairing(ownerKey)) &&
                            (prev.pairedOwnerKey == ownerKey || (st == null && prev.pairedOwnerKey.isEmpty())))
                    if (!ownerValid && isActiveOwner(ownerKey)) {
                        accepted = false
                        prev
                    } else if (prev.pairedOwnerKey == ownerKey || ownerKey == null) {
                        prev.copy(pinnedNotice = text)
                    } else prev
                }
                if (!accepted) {
                    throw CommandFailure("unpaired", "unpaired")
                } else {
                    JSONObject().put("pinned", text)
                }
            }
            name == "status.set_work" -> {
                if (ownerKey == null || ownerStore(ownerKey)?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val status = try {
                    WorkStatusPolicy.fromParams(params, System.currentTimeMillis())
                } catch (e: IllegalArgumentException) {
                    throw CommandFailure("invalid_params", e.message ?: "invalid work status")
                }
                updateSnapshot(ownerKey) { it.copy(ownerKey = ownerKey, workStatus = status) }
                if (isActiveOwner(ownerKey)) _state.update { it.copy(workStatus = status) }
                appContext()?.let {
                    WorkStatusStore.save(it, slotForOwner(ownerKey) ?: activeProfile(), ownerKey, status)
                }
                JSONObject()
                    .put("working", status != null)
                    .put("text", status?.text ?: "")
                    .put("expires_at_wall_ms", status?.expiresAtWallMs ?: 0L)
            }
            name == "status.set_notify" -> {
                if (ownerKey == null || ownerStore(ownerKey)?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val status = try {
                    NotifyStatusPolicy.fromParams(params, System.currentTimeMillis())
                } catch (e: IllegalArgumentException) {
                    throw CommandFailure("invalid_params", e.message ?: "invalid notify status")
                }
                updateSnapshot(ownerKey) { it.copy(ownerKey = ownerKey, notifyStatus = status) }
                if (isActiveOwner(ownerKey)) _state.update { it.copy(notifyStatus = status) }
                val decision = PhysicalLedPolicy.decide(
                    micMuted = _state.value.softwareMicMuted || _state.value.hardwareMicMuted,
                    notify = status,
                    nowWallMs = System.currentTimeMillis(),
                    inCall = _state.value.callPhase != CallPhase.IDLE,
                    wakeListeningActive = _state.value.wakeListeningActive,
                )
                JSONObject()
                    .put("level", status?.level?.name?.lowercase() ?: "clear")
                    .put("text", status?.text ?: "")
                    .put("card_id", status?.cardId ?: "")
                    .put("expires_at_wall_ms", status?.expiresAtWallMs ?: 0L)
                    .put("physical_led_expires_at_wall_ms", status?.physicalLedExpiresAtWallMs ?: 0L)
                    .put("physical_led_active", decision.micMayBeGated)
                    .put("physical_led_pause", decision.physicalPause.name.lowercase())
            }
            name == "status.get_notify" -> {
                if (ownerKey == null || ownerStore(ownerKey)?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val now = System.currentTimeMillis()
                val snap = snapshotForOwner(ownerKey)
                val active = (if (isActiveOwner(ownerKey)) _state.value.notifyStatus else snap?.notifyStatus)
                    ?.takeIf { it.isActive(now) }
                val result = if (isActiveOwner(ownerKey)) _state.value.notifyResult else snap?.notifyResult
                val decision = PhysicalLedPolicy.decide(
                    micMuted = _state.value.softwareMicMuted || _state.value.hardwareMicMuted,
                    notify = active,
                    nowWallMs = now,
                    inCall = _state.value.callPhase != CallPhase.IDLE,
                    wakeListeningActive = _state.value.wakeListeningActive,
                )
                JSONObject()
                    .put("active", active != null)
                    .put("level", active?.level?.name?.lowercase() ?: "clear")
                    .put("card_id", active?.cardId ?: "")
                    .put("title", active?.title ?: "")
                    .put("expires_at_wall_ms", active?.expiresAtWallMs ?: 0L)
                    .put("physical_led_expires_at_wall_ms", active?.physicalLedExpiresAtWallMs ?: 0L)
                    .put("physical_led_active", decision.micMayBeGated)
                    .put("physical_led_pause", decision.physicalPause.name.lowercase())
                    .put("snoozed_until_wall_ms", active?.snoozedUntilWallMs ?: 0L)
                    // Unresolved card: blink phase first 2 min, then dim
                    // badge + brief reblink; resolved = clear = off at once.
                    .put("blink_phase", active != null &&
                        jp.nuits.echomuse.service.LedPatternPolicy.isBlinkPhase(active, now))
                    .put("last_result", if (result == null) JSONObject.NULL else JSONObject()
                        .put("card_id", result.cardId)
                        .put("action_id", result.actionId)
                        .put("at_wall_ms", result.atWallMs))
            }
            name == "camera.check" -> {
                // Metadata only. Opening the camera requires an explicit
                // on-device Settings tap (docs/camera-check.md); a remote
                // caller can never start capture.
                if (ownerKey == null || ownerStore(ownerKey)?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext() ?: throw CommandFailure("unavailable", "device unavailable")
                val result = CameraCheck.probe(ctx).toJson()
                if (params.optBoolean("open_test", false)) {
                    result.put("open_test_result", "needs_on_device_tap")
                        .put("message", "Open Settings > Camera check on the device and tap Start. " +
                            "The frame test cannot be started remotely; nothing is saved or sent.")
                }
                result
            }
            name == "settings.apply_space" || name == "settings.get_space_state" -> {
                // Space settings are authored by the paired Muse's user;
                // only the paired owner may push or inspect them.
                if (ownerKey == null || ownerStore(ownerKey)?.matchesPairing(ownerKey) != true) {
                    throw CommandFailure("unpaired", "unpaired")
                }
                val ctx = appContext() ?: throw CommandFailure("unavailable", "device unavailable")
                if (name == "settings.get_space_state") {
                    val result = SpaceSettings.stateJson(ctx)
                    _state.update {
                        it.copy(
                            spaceSettingsRevision = result.optLong("revision", -1L),
                            spaceSettingsUpdatedAt = result.optString("updated_at", ""),
                        )
                    }
                    result
                } else {
                    val result = try {
                        SpaceSettings.apply(ctx, params)
                    } catch (e: IllegalArgumentException) {
                        throw CommandFailure("invalid_params", e.message ?: "invalid settings")
                    }
                    _state.update {
                        it.copy(
                            spaceSettingsRevision = result.optLong("revision", -1L),
                            spaceSettingsUpdatedAt = result.optString("updated_at", ""),
                        )
                    }
                    result
                }
            }
            else -> throw CommandFailure("unsupported", "unknown command: $name")
        }
    }
}
