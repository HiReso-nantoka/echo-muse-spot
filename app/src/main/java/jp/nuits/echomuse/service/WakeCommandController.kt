package jp.nuits.echomuse.service

import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.customwake.WakeLibrary
import jp.nuits.echomuse.customwake.WakeProfile
import jp.nuits.echomuse.customwake.WakeSensitivity
import jp.nuits.echomuse.customwake.checkedWakeLabel
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.Parameter
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

enum class WakeDialogMode(val wireName: String) {
    NEW("new"),
    ADD_MEMBER("add_member"),
    EDIT("edit"),
    TROUBLESHOOT("troubleshoot");

    companion object {
        fun parse(raw: String?): WakeDialogMode? = when (raw?.trim()?.lowercase()) {
            "new" -> NEW
            "add_member" -> ADD_MEMBER
            "edit" -> EDIT
            "troubleshoot" -> TROUBLESHOOT
            else -> null
        }
    }
}

enum class WakeEnrollmentMode(val wireName: String) {
    NEW("new"),
    ADD_MEMBER("add_member"),
    SIMILAR_PHRASE("similar_phrase");

    companion object {
        fun parse(raw: String?): WakeEnrollmentMode? = when (raw?.trim()?.lowercase()) {
            "new" -> NEW
            "add_member" -> ADD_MEMBER
            "similar_phrase" -> SIMILAR_PHRASE
            else -> null
        }
    }
}

/** Where to return when leaving a Muse setup wizard or local enrollment screen. */
sealed class WakeReturnTarget {
    data object Standby : WakeReturnTarget()
    data object Settings : WakeReturnTarget()
    data object WakeHome : WakeReturnTarget()
    data class WakeManage(val modelNumber: Int) : WakeReturnTarget()
}

/** Live confirmation state shown on Echo Muse while Muse guides wake-word setup one question at a time. */
data class WakeDialogDraft(
    val mode: WakeDialogMode,
    val wakeName: String = "",
    val memberName: String = "",
    val detail: String = "",
)

/** Handoff payload emitted when Muse confirms setup and asks Echo Muse to open local recording. */
data class WakeEnrollmentRequest(
    val id: Long,
    val mode: WakeEnrollmentMode,
    val wakeName: String = "",
    val memberName: String = "",
    val phrase: String = "",
    val returnTarget: WakeReturnTarget = WakeReturnTarget.Standby,
)

/**
 * Echo Muse application-layer controller for Muse conversational `wakeword.*` device commands,
 * Echo Show 5 device guide text, one-question-at-a-time setup drafts, and automatic background
 * retraining after voice member deletion.
 */
internal class WakeCommandController(
    private val engineProvider: () -> WakeEngine?,
    private val standardWakeLabel: () -> String,
    private val defaultMemberLabel: (Int) -> String,
    private val currentDraft: () -> WakeDialogDraft?,
    private val currentReturnTarget: () -> WakeReturnTarget?,
    private val onDraftChanged: (WakeDialogDraft?) -> Unit,
    private val onEnrollmentRequested: (WakeEnrollmentRequest) -> Unit,
    private val onMemberRemovedRetrain: (modelNumber: Int) -> Unit,
) {
    private val nextEnrollmentId = AtomicLong(0L)

    fun execute(name: String, params: JSONObject): JSONObject = when (name) {
        "wakeword.status" -> executeStatus()
        "wakeword.set_draft" -> executeSetDraft(params)
        "wakeword.start_enrollment" -> executeStartEnrollment(params)
        "wakeword.select" -> executeSelect(params)
        "wakeword.set_sensitivity" -> executeSetSensitivity(params)
        "wakeword.rename" -> executeRename(params)
        "wakeword.remove_member" -> executeRemoveMember(params)
        else -> throw CommandFailure("unsupported", "unknown command: $name")
    }

    private fun requireEngine(): WakeEngine =
        engineProvider() ?: throw CommandFailure("unavailable", "device unavailable")

    private fun requireReadableLibrary(engine: WakeEngine): WakeLibrary {
        if (engine.store.loadFailed) {
            throw CommandFailure("unavailable", "wake-word data could not be read")
        }
        return engine.store.library
    }

    private fun WakeLibrary.primaryCustomProfile(): WakeProfile? = active ?: profiles.firstOrNull()

    private fun strictIntParam(params: JSONObject, key: String): Int? {
        if (!params.has(key) || params.isNull(key)) return null
        val raw = params.opt(key)
        if (raw is Boolean || raw !is Number) {
            throw CommandFailure("invalid_params", "$key must be an integer")
        }
        val d = raw.toDouble()
        if (!d.isFinite() || d % 1.0 != 0.0 || d < Int.MIN_VALUE || d > Int.MAX_VALUE) {
            throw CommandFailure("invalid_params", "$key must be an integer")
        }
        return d.toInt()
    }

    private fun optionalLabel(params: JSONObject, key: String): String? {
        if (!params.has(key) || params.isNull(key)) return null
        val raw = params.opt(key)
        if (raw !is String) {
            throw CommandFailure("invalid_params", "$key must be a string")
        }
        return try {
            raw.checkedWakeLabel()
        } catch (_: IllegalArgumentException) {
            throw CommandFailure("invalid_params", "$key must be up to 40 valid characters")
        }
    }

    private fun statusPayload(lib: WakeLibrary): JSONObject {
        val std = standardWakeLabel()
        val custom = lib.primaryCustomProfile()
        val active = lib.active
        val draft = currentDraft()
        val out = JSONObject()
            .put("standard_name", std)
            .put("active_mode", if (active != null) "custom" else "standard")
            .put("active_name", active?.let { lib.modelLabel(it.number, std) } ?: std)
            .put("household_sounds", lib.householdSounds.size)
        if (custom != null) {
            out.put(
                "custom",
                JSONObject()
                    .put("name", custom.name)
                    .put("trained", custom.model != null)
                    .put("sensitivity_level", custom.sensitivityLevel)
                    .put("similar_phrases", custom.similarPhrases.size)
                    .put(
                        "members",
                        JSONArray(
                            custom.speakers.map { sp ->
                                JSONObject()
                                    .put("member_number", sp.number)
                                    .put("name", sp.alias.ifBlank { defaultMemberLabel(sp.number) })
                                    .put("clips", sp.clips.size)
                            },
                        ),
                    ),
            )
        } else {
            out.put("custom", JSONObject.NULL)
        }
        if (draft != null) {
            out.put(
                "dialog_draft",
                JSONObject()
                    .put("mode", draft.mode.wireName)
                    .put("wake_name", draft.wakeName)
                    .put("member_name", draft.memberName)
                    .put("detail", draft.detail),
            )
        }
        return out
    }

    private fun executeStatus(): JSONObject {
        val engine = requireEngine()
        return statusPayload(requireReadableLibrary(engine))
    }

    private fun executeSetDraft(params: JSONObject): JSONObject {
        requireEngine()
        val prev = currentDraft()
        val mode = if (params.has("mode") && !params.isNull("mode")) {
            WakeDialogMode.parse(params.opt("mode") as? String)
                ?: throw CommandFailure("invalid_params", "mode must be new, add_member, edit, or troubleshoot")
        } else {
            prev?.mode ?: WakeDialogMode.NEW
        }
        val wakeName = optionalLabel(params, "wake_name") ?: prev?.wakeName ?: ""
        val memberName = optionalLabel(params, "member_name") ?: prev?.memberName ?: ""
        val detail = optionalLabel(params, "detail") ?: prev?.detail ?: ""
        val next = WakeDialogDraft(
            mode = mode,
            wakeName = wakeName,
            memberName = memberName,
            detail = detail,
        )
        onDraftChanged(next)
        return JSONObject()
            .put("ok", true)
            .put("mode", next.mode.wireName)
            .put("wake_name", next.wakeName)
            .put("member_name", next.memberName)
            .put("detail", next.detail)
    }

    private fun executeStartEnrollment(params: JSONObject): JSONObject {
        val engine = requireEngine()
        val lib = requireReadableLibrary(engine)
        val mode = WakeEnrollmentMode.parse(params.opt("mode") as? String)
            ?: throw CommandFailure("invalid_params", "mode must be new, add_member, or similar_phrase")
        val draft = currentDraft()
        val wakeName = optionalLabel(params, "wake_name").orEmpty().ifBlank {
            draft?.wakeName.orEmpty().ifBlank { lib.primaryCustomProfile()?.name.orEmpty() }
        }
        val memberName = optionalLabel(params, "member_name").orEmpty().ifBlank {
            draft?.memberName.orEmpty()
        }
        val phrase = optionalLabel(params, "phrase").orEmpty().ifBlank {
            draft?.detail.orEmpty()
        }
        if ((mode == WakeEnrollmentMode.ADD_MEMBER || mode == WakeEnrollmentMode.SIMILAR_PHRASE) &&
            lib.primaryCustomProfile() == null
        ) {
            throw CommandFailure("not_found", "no custom wake word is configured yet")
        }
        val request = WakeEnrollmentRequest(
            id = nextEnrollmentId.incrementAndGet(),
            mode = mode,
            wakeName = wakeName,
            memberName = memberName,
            phrase = phrase,
            returnTarget = currentReturnTarget() ?: WakeReturnTarget.Standby,
        )
        onEnrollmentRequested(request)
        return JSONObject()
            .put("ok", true)
            .put("mode", request.mode.wireName)
            .put("wake_name", request.wakeName)
            .put("member_name", request.memberName)
            .put("phrase", request.phrase)
            .put("next_step", "Say one short closing sentence that local recording is starting, then stop speaking.")
    }

    private fun executeSelect(params: JSONObject): JSONObject {
        val engine = requireEngine()
        val lib = requireReadableLibrary(engine)
        val mode = (params.opt("mode") as? String)?.trim()?.lowercase()
            ?: throw CommandFailure("invalid_params", "mode must be standard or custom")
        val updated = when (mode) {
            "standard" -> engine.selectProfile(null)
            "custom" -> {
                val target = lib.primaryCustomProfile()
                    ?: throw CommandFailure("not_found", "no custom wake word is configured")
                if (target.model == null) {
                    throw CommandFailure("untrained", "custom wake word is not trained yet")
                }
                engine.selectProfile(target.number)
            }
            else -> throw CommandFailure("invalid_params", "mode must be standard or custom")
        }
        return statusPayload(updated)
    }

    private fun executeSetSensitivity(params: JSONObject): JSONObject {
        val engine = requireEngine()
        val lib = requireReadableLibrary(engine)
        val level = strictIntParam(params, "level")
            ?: throw CommandFailure("invalid_params", "level must be an integer from 1 to 5")
        if (level !in WakeSensitivity.MIN_LEVEL..WakeSensitivity.MAX_LEVEL) {
            throw CommandFailure("invalid_params", "level must be an integer from 1 to 5")
        }
        val target = lib.primaryCustomProfile()
            ?: throw CommandFailure("not_found", "no custom wake word is configured")
        val updated = engine.setSensitivityLevel(target.number, level)
        return statusPayload(updated)
    }

    private fun executeRename(params: JSONObject): JSONObject {
        val engine = requireEngine()
        val lib = requireReadableLibrary(engine)
        val target = lib.primaryCustomProfile()
            ?: throw CommandFailure("not_found", "no custom wake word is configured")
        val newWake = optionalLabel(params, "wake_name")
        val oldMember = optionalLabel(params, "member_name")
        val newMember = optionalLabel(params, "new_member_name")
        if (newWake == null && oldMember == null) {
            throw CommandFailure("invalid_params", "provide wake_name and/or member_name with new_member_name")
        }
        var updated = lib
        if (newWake != null) {
            if (newWake.isBlank()) throw CommandFailure("invalid_params", "wake_name must not be blank")
            updated = engine.renameProfile(target.number, newWake)
        }
        if (oldMember != null) {
            if (newMember == null || newMember.isBlank()) {
                throw CommandFailure("invalid_params", "new_member_name must not be blank")
            }
            val currentProfile = updated.profile(target.number)
            val speaker = currentProfile.speakerByLabelOrNull(oldMember)
                ?: throw CommandFailure("not_found", "unknown member: $oldMember")
            updated = engine.renameSpeaker(target.number, speaker.number, newMember)
        }
        return statusPayload(updated)
    }

    private fun executeRemoveMember(params: JSONObject): JSONObject {
        val engine = requireEngine()
        val lib = requireReadableLibrary(engine)
        val target = lib.primaryCustomProfile()
            ?: throw CommandFailure("not_found", "no custom wake word is configured")
        val memberName = optionalLabel(params, "member_name")
        if (memberName.isNullOrBlank()) {
            throw CommandFailure("invalid_params", "member_name must not be blank")
        }
        val speaker = target.speakerByLabelOrNull(memberName)
            ?: throw CommandFailure("not_found", "unknown member: $memberName")
        val updated = engine.removeSpeaker(target.number, speaker.number, removeEmptyProfile = true)
        val remaining = updated.profileOrNull(target.number)
        val retraining = remaining != null && updated.canTrain(remaining)
        if (retraining) {
            onMemberRemovedRetrain(target.number)
        }
        return statusPayload(updated)
            .put("removed_member", memberName)
            .put("retraining", retraining)
    }

    companion object {
        private val COMMAND_NAMES = setOf(
            "wakeword.status",
            "wakeword.set_draft",
            "wakeword.start_enrollment",
            "wakeword.select",
            "wakeword.set_sensitivity",
            "wakeword.rename",
            "wakeword.remove_member",
        )

        fun isWakeCommandName(name: String): Boolean = name in COMMAND_NAMES

        fun deviceGuideSection(standardLabel: String = "Hey Muse"): String =
            "- Custom on-device wake word alongside \"$standardLabel\": use `wakeword.status`, `wakeword.set_draft`, `wakeword.start_enrollment`, `wakeword.select`, `wakeword.set_sensitivity` (1=fewest false triggers to 5=most responsive), `wakeword.rename`, and `wakeword.remove_member`.\n" +
                "- Wake-word setup rule: ask strictly ONE question per turn (never ask two items at once). " +
                "For a new wake word: (1) if unknown, ask only for the desired wake word (recommend 4-7 characters); " +
                "(2) once answered, immediately call `wakeword.set_draft` with `mode=new` and `wake_name` so it appears on screen, then ask only for the first speaker's name (in Japanese: 「最初に声を登録する人のお名前を教えてください」); " +
                "(3) once answered, call `wakeword.set_draft` with both `wake_name` and `member_name`, confirm briefly, and on agreement call `wakeword.start_enrollment(mode=new)`.\n" +
                "- For adding a family member: ask only for the person's name (「声を登録する人のお名前を教えてください」), call `wakeword.set_draft(mode=add_member)`, then `wakeword.start_enrollment(mode=add_member)`. " +
                "For false triggers or misses: offer sensitivity 1-5 (`wakeword.set_sensitivity`) or recording the confusing word for 4s (`wakeword.start_enrollment(mode=similar_phrase, phrase=...)`). " +
                "After `wakeword.start_enrollment`, say one brief closing sentence that local recording is starting, then stop speaking."

        fun buildCommands(invokeGuarded: suspend (String, JSONObject) -> JSONObject): List<Command> = listOf(
            Command(
                name = "wakeword.status",
                description = "Inspect active wake word, custom wake word name, 1-5 sensitivity level, enrolled family members, and any active setup draft.",
            ) { params -> invokeGuarded("wakeword.status", params) },
            Command(
                name = "wakeword.set_draft",
                description = "Display confirmed wake word and/or speaker name on the Echo Show 5 screen immediately during setup dialogue.",
                optional = mapOf(
                    "mode" to Parameter(JsonType.STRING, "One of: new, add_member, edit, troubleshoot."),
                    "wake_name" to Parameter(JsonType.STRING, "Confirmed custom wake word label (up to 40 chars)."),
                    "member_name" to Parameter(JsonType.STRING, "Confirmed person's name whose voice will be enrolled."),
                    "detail" to Parameter(JsonType.STRING, "Optional short note (e.g. confusing word for troubleshoot)."),
                ),
            ) { params -> invokeGuarded("wakeword.set_draft", params) },
            Command(
                name = "wakeword.start_enrollment",
                description = "End the voice call cleanly after one closing sentence and open local on-device hands-free recording.",
                required = mapOf(
                    "mode" to Parameter(JsonType.STRING, "One of: new, add_member, similar_phrase."),
                ),
                optional = mapOf(
                    "wake_name" to Parameter(JsonType.STRING, "Custom wake word name (for mode=new)."),
                    "member_name" to Parameter(JsonType.STRING, "Speaker name (for mode=new or add_member)."),
                    "phrase" to Parameter(JsonType.STRING, "Confusing phrase to reject (for mode=similar_phrase)."),
                ),
            ) { params -> invokeGuarded("wakeword.start_enrollment", params) },
            Command(
                name = "wakeword.select",
                description = "Switch active wake word between standard (Hey Muse) and custom.",
                required = mapOf(
                    "mode" to Parameter(JsonType.STRING, "Either 'standard' or 'custom'."),
                ),
            ) { params -> invokeGuarded("wakeword.select", params) },
            Command(
                name = "wakeword.set_sensitivity",
                description = "Set custom wake-word responsiveness from 1 (fewest false triggers) to 5 (most responsive; 3 is standard).",
                required = mapOf(
                    "level" to Parameter(JsonType.INTEGER, "Integer from 1 to 5."),
                ),
            ) { params -> invokeGuarded("wakeword.set_sensitivity", params) },
            Command(
                name = "wakeword.rename",
                description = "Rename the custom wake word label and/or a family member's name.",
                optional = mapOf(
                    "wake_name" to Parameter(JsonType.STRING, "New custom wake word display label."),
                    "member_name" to Parameter(JsonType.STRING, "Existing family member name to rename."),
                    "new_member_name" to Parameter(JsonType.STRING, "New name for member_name."),
                ),
            ) { params -> invokeGuarded("wakeword.rename", params) },
            Command(
                name = "wakeword.remove_member",
                description = "Remove an enrolled family member by name and retrain automatically in the background.",
                required = mapOf(
                    "member_name" to Parameter(JsonType.STRING, "Family member name from wakeword.status."),
                ),
            ) { params -> invokeGuarded("wakeword.remove_member", params) },
        )
    }
}
