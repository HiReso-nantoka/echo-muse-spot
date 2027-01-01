package jp.nuits.echomuse.service

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Wake-word routing: which account profile (A/B) and/or chat destination a
 * detected wake phrase starts its call in.
 *
 * There are exactly two detectable phrases on this device: the standard
 * "Hey Muse" and the single enrolled custom wake word (the app keeps one
 * custom profile; see [primaryCustomProfile]). Multiple custom phrases are
 * not possible with the current custom-wake library usage, so the routing
 * table has one row per phrase source instead of one per phrase text.
 *
 * An empty route (the default for both) keeps the previous behaviour
 * exactly: only the selected phrase is listened for, and the call starts in
 * the currently active profile and its selected chat. Configuring any route
 * opts in to listening for both phrases at once (the custom one only when a
 * trained custom profile exists), because a phrase that is not being
 * listened for can never route anywhere.
 */
enum class WakeSource(val wireName: String) {
    STANDARD("standard"),
    CUSTOM("custom");

    companion object {
        fun parse(raw: String?): WakeSource? = when (raw?.trim()?.lowercase()) {
            "standard", "hey_muse", "hey muse" -> STANDARD
            "custom" -> CUSTOM
            else -> null
        }
    }
}

/**
 * One routing-table row. [profileSlot] is "A"/"B" or null for "whichever
 * profile is active when the phrase is heard". [chatName] is a local chat
 * label registered on this device (or [ChatTargets.MAIN]) in the target
 * profile, or null for "that profile's selected chat".
 */
data class WakeRoute(
    val profileSlot: String? = null,
    val chatName: String? = null,
) {
    init {
        require(profileSlot == null || profileSlot == "A" || profileSlot == "B") {
            "profileSlot must be A, B, or null"
        }
        require(chatName == null || isValidChatName(chatName)) {
            "chatName must be 1-32 characters without control characters"
        }
    }

    val isEmpty: Boolean get() = profileSlot == null && chatName == null

    /** Short label for settings rows and status payloads, e.g. "B · echo雑談". */
    fun summary(noneLabel: String, mainLabel: String): String {
        if (isEmpty) return noneLabel
        val chat = chatName?.let { if (ChatTargets.isMain(it)) mainLabel else it }
        return listOfNotNull(profileSlot, chat).joinToString(" · ")
    }

    internal fun toJson(): JSONObject {
        val out = JSONObject()
        profileSlot?.let { out.put("profile", it) }
        chatName?.let { out.put("chat", it) }
        return out
    }

    companion object {
        /** Chat labels follow the same shape as [ChatTargets] names; Main aliases are allowed. */
        fun isValidChatName(name: String): Boolean =
            name.isNotBlank() && name == name.trim() && name.length <= 32 &&
                name.none { it.isISOControl() }

        /** Null when either field is present but invalid; blank strings mean "not set". */
        fun of(profileSlot: String?, chatName: String?): WakeRoute? {
            val slot = profileSlot?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            if (slot != null && slot != "A" && slot != "B") return null
            val chat = chatName?.trim()?.takeIf { it.isNotEmpty() }
            if (chat != null && !isValidChatName(chat)) return null
            return WakeRoute(slot, chat)
        }

        internal fun fromJson(data: JSONObject): WakeRoute? {
            fun field(key: String): String? =
                if (!data.has(key)) null else data.opt(key) as? String
            val profile = field("profile")
            val chat = field("chat")
            if ((data.has("profile") && profile == null) || (data.has("chat") && chat == null)) {
                return null
            }
            return of(profile, chat)
        }
    }
}

/** The full routing table: one row for the standard phrase, one for the custom phrase. */
data class WakeRoutes(
    val standard: WakeRoute = WakeRoute(),
    val custom: WakeRoute = WakeRoute(),
) {
    val anyConfigured: Boolean get() = !standard.isEmpty || !custom.isEmpty

    fun routeFor(source: WakeSource): WakeRoute = when (source) {
        WakeSource.STANDARD -> standard
        WakeSource.CUSTOM -> custom
    }

    fun withRoute(source: WakeSource, route: WakeRoute): WakeRoutes = when (source) {
        WakeSource.STANDARD -> copy(standard = route)
        WakeSource.CUSTOM -> copy(custom = route)
    }

    /**
     * Both phrases are listened for only while routing is configured and a
     * trained custom profile exists to listen with. Otherwise the previous
     * single-phrase behaviour (and its CPU/false-trigger profile) is kept.
     */
    fun dualListen(customTrained: Boolean): Boolean = anyConfigured && customTrained

    internal fun toJson(): JSONObject {
        val out = JSONObject()
        if (!standard.isEmpty) out.put(WakeSource.STANDARD.wireName, standard.toJson())
        if (!custom.isEmpty) out.put(WakeSource.CUSTOM.wireName, custom.toJson())
        return out
    }

    companion object {
        /** Null on any malformed content, so a damaged file never silently misroutes. */
        internal fun fromJson(data: JSONObject): WakeRoutes? {
            fun row(source: WakeSource): WakeRoute? {
                if (!data.has(source.wireName)) return WakeRoute()
                val raw = data.opt(source.wireName) as? JSONObject ?: return null
                return WakeRoute.fromJson(raw)
            }
            val standard = row(WakeSource.STANDARD) ?: return null
            val custom = row(WakeSource.CUSTOM) ?: return null
            return WakeRoutes(standard, custom)
        }
    }
}

/**
 * Persistence for the routing table. It lives at device level (next to
 * `active-profile.txt`), not inside a profile directory, because rows
 * reference both profiles and must survive profile switches.
 */
internal object WakeRouteStore {
    const val FILE = "wake-routes.json"

    /** Empty table when no file exists; null when the file is unreadable or malformed. */
    fun load(file: File): WakeRoutes? {
        if (!file.exists()) return WakeRoutes()
        return try {
            WakeRoutes.fromJson(JSONObject(file.readText()))
        } catch (_: Exception) {
            null
        }
    }

    fun save(file: File, routes: WakeRoutes) {
        val dir = file.parentFile ?: File(".")
        val temp = File.createTempFile("wake-routes-", ".tmp", dir)
        try {
            temp.outputStream().use {
                it.write(routes.toJson().toString().encodeToByteArray())
                it.fd.sync()
            }
            Files.move(
                temp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temp.delete()
        }
    }
}

/** Which detectors standby detection feeds for one frame. */
internal data class WakeListenPlan(val feedStandard: Boolean, val feedCustom: Boolean) {
    val dual: Boolean get() = feedStandard && feedCustom
}

/**
 * Standby detector selection. Without routing this is the previous
 * behaviour: the custom detector only when the custom phrase is the
 * selected one ([customSelected] with a trained model), else standard.
 * With routing configured and a trained custom profile, both are fed so
 * either phrase can be heard and routed.
 */
internal fun wakeListenPlan(
    shouldDetect: Boolean,
    routesConfigured: Boolean,
    customSelected: Boolean,
    customTrained: Boolean,
): WakeListenPlan = when {
    !shouldDetect -> WakeListenPlan(feedStandard = false, feedCustom = false)
    routesConfigured && customTrained -> WakeListenPlan(feedStandard = true, feedCustom = true)
    customSelected && customTrained -> WakeListenPlan(feedStandard = false, feedCustom = true)
    else -> WakeListenPlan(feedStandard = true, feedCustom = false)
}

/**
 * When both detectors fire on the same frame, the phrase whose score clears
 * its own threshold by more wins; raw scores are not comparable across
 * detectors. Ties go to the custom phrase (it was enrolled deliberately).
 */
internal fun pickWakeSource(
    customHit: Boolean,
    customScore: Float,
    customThresholdPercent: Int,
    standardHit: Boolean,
    standardScore: Float,
    standardThresholdPercent: Int,
): WakeSource? = when {
    customHit && standardHit ->
        if (customScore - customThresholdPercent / 100f >=
            standardScore - standardThresholdPercent / 100f
        ) {
            WakeSource.CUSTOM
        } else {
            WakeSource.STANDARD
        }
    customHit -> WakeSource.CUSTOM
    standardHit -> WakeSource.STANDARD
    else -> null
}

/** What applying a route at detection time requires, resolved before any switch. */
internal data class WakeRoutePlan(
    /** Slot to switch to first, or null when the target is already active. */
    val switchToSlot: String?,
    /** Normalized chat label to select in the target profile, or null to keep its selection. */
    val chatName: String?,
    /** False when [chatName] is not registered in the target profile; null when not checked. */
    val chatKnown: Boolean?,
)

/**
 * Resolve [route] against the currently active slot and the chat labels
 * registered in the target profile ([targetChatNames], including
 * [ChatTargets.MAIN]; null when that profile is unpaired or its chats could
 * not be loaded). Main aliases normalize to [ChatTargets.MAIN].
 */
internal fun planWakeRoute(
    route: WakeRoute,
    currentSlot: String,
    targetChatNames: Collection<String>?,
    extraMainNames: Set<String> = emptySet(),
): WakeRoutePlan {
    val chat = route.chatName?.let {
        if (ChatTargets.isMain(it) || it in extraMainNames) ChatTargets.MAIN else it
    }
    val known = when {
        chat == null -> null
        targetChatNames == null -> false
        chat == ChatTargets.MAIN -> true
        else -> chat in targetChatNames
    }
    return WakeRoutePlan(
        switchToSlot = route.profileSlot?.takeIf { it != currentSlot },
        chatName = chat,
        chatKnown = known,
    )
}
