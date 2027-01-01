package jp.nuits.echomuse.service

import org.json.JSONArray
import org.json.JSONObject

/**
 * Attention notification pushed via `status.set_notify`
 * (docs/led-notification.md). The paired Muse pushes this when something
 * needs the user: an approval card waiting, an important result, or a
 * plain notice. The app renders it as a blinking perimeter ring (screen
 * edge glow); a hardware LED backend can replace that rendering later
 * without changing the protocol (see [LedController]).
 *
 * TTL prevents a forgotten push from blinking forever.
 */
enum class NotifyLevel { INFO, IMPORTANT, CARD }

data class NotifyAction(val id: String, val label: String)

data class NotifyStatus(
    val level: NotifyLevel,
    val text: String = "",
    val expiresAtWallMs: Long = 0L,
    val cardId: String = "",
    val title: String = "",
    val body: String = "",
    val actions: List<NotifyAction> = emptyList(),
    /**
     * End of the short window in which a hardware LED backend may blink.
     * Driving the rook mute LED line may gate the mic, so this is capped
     * far below the screen-ring TTL (see [PhysicalLedPolicy]); 0 disables
     * the physical LED for this notification.
     */
    val physicalLedExpiresAtWallMs: Long = 0L,
    /**
     * Tap-to-snooze deadline: while in the future the message, card,
     * screen ring and physical LED are all off and the mic is fully
     * usable; the notification reappears afterwards if its TTL remains.
     */
    val snoozedUntilWallMs: Long = 0L,
    /** Push time; drives the short blink window (see [LedPatternPolicy]). */
    val startedAtWallMs: Long = 0L,
) {
    fun isActive(nowWallMs: Long): Boolean = expiresAtWallMs > nowWallMs
    fun isPhysicalLedWindowOpen(nowWallMs: Long): Boolean =
        physicalLedExpiresAtWallMs > nowWallMs
    fun isSnoozed(nowWallMs: Long): Boolean = snoozedUntilWallMs > nowWallMs
    /** Active and not snoozed: what standby should actually show. */
    fun isShowing(nowWallMs: Long): Boolean = isActive(nowWallMs) && !isSnoozed(nowWallMs)

    /**
     * Snoozed copy: hidden for [minutes], physical LED window closed
     * for good (mic restored at once and stays usable after restore;
     * only the screen ring/card come back).
     */
    fun snoozed(nowWallMs: Long, minutes: Int = DEFAULT_SNOOZE_MINUTES): NotifyStatus =
        copy(
            snoozedUntilWallMs = nowWallMs + minutes.coerceIn(1, MAX_SNOOZE_MINUTES) * 60_000L,
            physicalLedExpiresAtWallMs = 0L,
        )

    companion object {
        const val DEFAULT_SNOOZE_MINUTES = 10
        const val MAX_SNOOZE_MINUTES = 60
    }
    /** True when standby should show the tappable card panel. */
    val hasCard: Boolean get() = title.isNotEmpty() || body.isNotEmpty() || actions.isNotEmpty()
}

/** Result of the user tapping a notify card button on the device. */
data class NotifyResult(
    val cardId: String,
    val actionId: String,
    val atWallMs: Long,
)

internal object NotifyStatusPolicy {
    const val DEFAULT_TTL_SECONDS = 1800
    const val MAX_TTL_SECONDS = 86_400
    const val MAX_TEXT_CHARS = 200
    const val MAX_TITLE_CHARS = 60
    const val MAX_BODY_CHARS = 300
    const val MAX_ACTIONS = 3
    const val MAX_LABEL_CHARS = 20
    private val ID_PATTERN = Regex("[A-Za-z0-9_.-]{1,64}")

    private fun parsePhysicalLedSeconds(raw: Any?): Int = when (raw) {
        null -> PhysicalLedPolicy.DEFAULT_PHYSICAL_LED_SECONDS
        is Number -> {
            val v = raw.toDouble()
            if (v % 1.0 != 0.0 || v < 0 || v > PhysicalLedPolicy.MAX_PHYSICAL_LED_SECONDS) {
                throw IllegalArgumentException(
                    "physical_led_seconds must be an integer from 0 to " +
                        "${PhysicalLedPolicy.MAX_PHYSICAL_LED_SECONDS} (0 disables the physical LED)",
                )
            }
            v.toInt()
        }
        else -> throw IllegalArgumentException(
            "physical_led_seconds must be an integer from 0 to " +
                "${PhysicalLedPolicy.MAX_PHYSICAL_LED_SECONDS} (0 disables the physical LED)",
        )
    }

    /**
     * Returns the new status, or null when the push clears it
     * (level "clear"/"none"/"off"). Throws on bad params.
     */
    fun fromParams(params: JSONObject, nowWallMs: Long): NotifyStatus? {
        val rawLevel = params.opt("level") as? String
            ?: throw IllegalArgumentException("level must be a string: info|important|card|clear")
        val level = when (rawLevel.trim().lowercase()) {
            "clear", "none", "off" -> return null
            "info" -> NotifyLevel.INFO
            "important" -> NotifyLevel.IMPORTANT
            "card" -> NotifyLevel.CARD
            else -> throw IllegalArgumentException("level must be info|important|card|clear")
        }
        val rawText = params.opt("text")
        if (rawText != null && rawText !is String) {
            throw IllegalArgumentException("text must be a string")
        }
        val text = sanitizeDisplayText((rawText as? String).orEmpty())
            .replace(Regex("\\s+"), " ").trim().take(MAX_TEXT_CHARS)
        val rawTtl = params.opt("ttl_seconds")
        val ttl = when (rawTtl) {
            null -> DEFAULT_TTL_SECONDS
            is Number -> {
                val v = rawTtl.toDouble()
                if (v % 1.0 != 0.0 || v < 1 || v > MAX_TTL_SECONDS) {
                    throw IllegalArgumentException("ttl_seconds must be an integer from 1 to $MAX_TTL_SECONDS")
                }
                v.toInt()
            }
            else -> throw IllegalArgumentException("ttl_seconds must be an integer from 1 to $MAX_TTL_SECONDS")
        }
        fun optText(key: String, max: Int): String {
            val raw = params.opt(key)
            if (raw != null && raw !is String) throw IllegalArgumentException("$key must be a string")
            return sanitizeDisplayText((raw as? String).orEmpty())
                .replace(Regex("\\s+"), " ").trim().take(max)
        }
        val cardId = optText("card_id", 64)
        if (cardId.isNotEmpty() && !ID_PATTERN.matches(cardId)) {
            throw IllegalArgumentException("card_id must match [A-Za-z0-9_.-]{1,64}")
        }
        val actions = parseActions(params.opt("actions"))
        val physicalSeconds = parsePhysicalLedSeconds(params.opt("physical_led_seconds"))
        return NotifyStatus(
            level, text, nowWallMs + ttl * 1000L,
            cardId = cardId,
            title = optText("title", MAX_TITLE_CHARS),
            body = optText("body", MAX_BODY_CHARS),
            actions = actions,
            // The physical window never outlives the notification itself.
            physicalLedExpiresAtWallMs = if (physicalSeconds == 0) 0L else
                nowWallMs + minOf(physicalSeconds, ttl) * 1000L,
            startedAtWallMs = nowWallMs,
        )
    }
    /**
     * Actions arrive either as a JSON array of {"id","label"} objects or
     * as a JSON string encoding that array (the command schema has no
     * array type). At most [MAX_ACTIONS]; ids must be unique.
     */
    private fun parseActions(raw: Any?): List<NotifyAction> {
        if (raw == null) return emptyList()
        val array = when (raw) {
            is JSONArray -> raw
            is String -> if (raw.isBlank()) return emptyList() else try {
                JSONArray(raw)
            } catch (e: Exception) {
                throw IllegalArgumentException("actions must be a JSON array string")
            }
            else -> throw IllegalArgumentException("actions must be a JSON array string")
        }
        if (array.length() > MAX_ACTIONS) {
            throw IllegalArgumentException("actions allows at most $MAX_ACTIONS entries")
        }
        val seen = mutableSetOf<String>()
        return (0 until array.length()).map { i ->
            val obj = array.optJSONObject(i)
                ?: throw IllegalArgumentException("actions[$i] must be an object")
            val id = obj.optString("id").trim()
            val label = sanitizeDisplayText(obj.optString("label"))
                .replace(Regex("\\s+"), " ").trim().take(MAX_LABEL_CHARS)
            if (!ID_PATTERN.matches(id)) {
                throw IllegalArgumentException("actions[$i].id must match [A-Za-z0-9_.-]{1,64}")
            }
            if (label.isEmpty()) throw IllegalArgumentException("actions[$i].label is required")
            if (!seen.add(id)) throw IllegalArgumentException("actions ids must be unique")
            NotifyAction(id, label)
        }
    }
}

/** Blink pattern for one attention state, shared by screen and LED backends. */
enum class LedPattern {
    OFF,
    /** Mic muted: steady dim red (the stock LED's original meaning). */
    MUTE_STEADY,
    /** Approval card waiting: amber double-blink, repeating. */
    CARD_DOUBLE_BLINK,
    /** Important content: slow red blink. */
    IMPORTANT_SLOW_BLINK,
    /** Plain notice: gentle cyan pulse. */
    INFO_PULSE,
    /** After the blink window: dim steady badge ring (card/important/info). */
    CARD_DIM_STATIC,
    IMPORTANT_DIM_STATIC,
    INFO_DIM_STATIC,
}

/**
 * Where an attention pattern is rendered. Today only the screen edge
 * glow (PerimeterFrameView) implements this. A hardware backend (root
 * service driving the rook mute LED line, docs/led-notification.md)
 * can be added behind the same interface; the app itself never drives
 * unknown GPIOs.
 */
interface LedController {
    fun show(pattern: LedPattern, nightDim: Boolean)
}

internal object LedPatternPolicy {
    /**
     * Priority: call/error signals are handled by the caller first.
     * Among standby attention states, mute keeps its stock meaning and
     * wins over notifications; then card > important > info.
     */
    /**
     * Blink only briefly so a 30-minute approval-card TTL does not keep
     * the device lit for 30 minutes (user direction 2027-01-01):
     * full blink for the first [BLINK_WINDOW_MS], then a dim static
     * badge ring, with a short [REBLINK_MS] blink every
     * [REBLINK_PERIOD_MS] as a reminder. Tap-to-snooze (10 min) and
     * clear/TTL expiry work as before. Legacy statuses without a start
     * time keep blinking (no age known).
     */
    const val BLINK_WINDOW_MS = 120_000L
    const val REBLINK_PERIOD_MS = 300_000L
    const val REBLINK_MS = 10_000L

    fun isBlinkPhase(notify: NotifyStatus, nowWallMs: Long): Boolean {
        if (notify.startedAtWallMs <= 0L) return true
        val age = nowWallMs - notify.startedAtWallMs
        if (age < BLINK_WINDOW_MS) return true
        return age % REBLINK_PERIOD_MS < REBLINK_MS
    }

    fun patternFor(micMuted: Boolean, notify: NotifyStatus?, nowWallMs: Long): LedPattern {
        if (micMuted) return LedPattern.MUTE_STEADY
        val active = notify?.takeIf { it.isShowing(nowWallMs) } ?: return LedPattern.OFF
        val blink = isBlinkPhase(active, nowWallMs)
        return when (active.level) {
            NotifyLevel.CARD ->
                if (blink) LedPattern.CARD_DOUBLE_BLINK else LedPattern.CARD_DIM_STATIC
            NotifyLevel.IMPORTANT ->
                if (blink) LedPattern.IMPORTANT_SLOW_BLINK else LedPattern.IMPORTANT_DIM_STATIC
            NotifyLevel.INFO ->
                if (blink) LedPattern.INFO_PULSE else LedPattern.INFO_DIM_STATIC
        }
    }
}

/** Why the physical LED is not blinking while a notification is active. */
enum class PhysicalLedPause {
    NONE,
    /** Voice call in progress: never gate the mic. */
    CALL,
    /** Wake-word detector is listening: keep the mic usable. */
    WAKE_LISTENING,
    /** User muted the mic themselves; the stock red LED meaning wins. */
    MIC_MUTED,
    /** Short physical window elapsed (or disabled); screen ring only. */
    WINDOW_CLOSED,
    /** Level never drives the physical LED (info). */
    LEVEL_NOT_PHYSICAL,
    NO_NOTIFICATION,
    /** User tapped the message to snooze it; mic fully usable. */
    SNOOZED,
}

/**
 * One rendering decision for both backends. [screenPattern] blinks
 * only in the short blink/reblink windows, then sits as a dim static
 * badge for the rest of the TTL, even when the physical LED
 * is paused; [physicalPattern] is what a hardware backend may drive.
 * [micMayBeGated] is true only while the physical LED is actually
 * blinking, i.e. the only interval in which the mute line may cut
 * the mic — bounded by the physical window and ended early by a
 * card tap / clear, which drops the whole notification.
 */
data class LedRenderDecision(
    val screenPattern: LedPattern,
    val physicalPattern: LedPattern,
    val physicalPause: PhysicalLedPause,
    val micMayBeGated: Boolean,
)

/**
 * Mic-first policy for the physical (mute-line) LED, per user
 * direction 2027-01-01: the mic must stay usable, so physical
 * blinking is time-boxed and never runs during a voice call.
 *
 * - Physical window: default [DEFAULT_PHYSICAL_LED_SECONDS], hard cap
 *   [MAX_PHYSICAL_LED_SECONDS], also bounded by the notification TTL.
 *   When it closes, the mic/LED auto-restore and only the screen
 *   ring continues (dim static after its blink window).
 * - Suppressed (physical only) during a voice call and while the
 *   wake-word detector is actively listening; the screen ring and
 *   card keep showing, and blinking does not resume after the call
 *   unless the window is still open.
 * - Only card/important drive the physical LED; info is screen-only.
 * - A user tap on the card (or level=clear) ends everything at once.
 */
internal object PhysicalLedPolicy {
    const val DEFAULT_PHYSICAL_LED_SECONDS = 120
    const val MAX_PHYSICAL_LED_SECONDS = 300

    fun decide(
        micMuted: Boolean,
        notify: NotifyStatus?,
        nowWallMs: Long,
        inCall: Boolean,
        wakeListeningActive: Boolean,
    ): LedRenderDecision {
        val screen = LedPatternPolicy.patternFor(micMuted, notify, nowWallMs)
        fun paused(reason: PhysicalLedPause) =
            LedRenderDecision(screen, LedPattern.OFF, reason, micMayBeGated = false)
        val active = notify?.takeIf { it.isActive(nowWallMs) }
            ?: return paused(PhysicalLedPause.NO_NOTIFICATION)
        if (active.isSnoozed(nowWallMs)) return paused(PhysicalLedPause.SNOOZED)
        if (active.level == NotifyLevel.INFO) {
            return paused(PhysicalLedPause.LEVEL_NOT_PHYSICAL)
        }
        if (!active.isPhysicalLedWindowOpen(nowWallMs)) {
            return paused(PhysicalLedPause.WINDOW_CLOSED)
        }
        if (inCall) return paused(PhysicalLedPause.CALL)
        if (micMuted) return paused(PhysicalLedPause.MIC_MUTED)
        if (wakeListeningActive) return paused(PhysicalLedPause.WAKE_LISTENING)
        val physical = when (active.level) {
            NotifyLevel.CARD -> LedPattern.CARD_DOUBLE_BLINK
            NotifyLevel.IMPORTANT -> LedPattern.IMPORTANT_SLOW_BLINK
            NotifyLevel.INFO -> LedPattern.OFF // unreachable, handled above
        }
        return LedRenderDecision(
            screenPattern = screen,
            physicalPattern = physical,
            physicalPause = PhysicalLedPause.NONE,
            micMayBeGated = true,
        )
    }
}
