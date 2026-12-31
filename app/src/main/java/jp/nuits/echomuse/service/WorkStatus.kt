package jp.nuits.echomuse.service

import android.content.Context
import org.json.JSONObject

/**
 * Muse-side "working" status pushed via `status.set_work`
 * (docs/avatar-work-status.md). The SDK has no event for work outside a
 * call, so the paired Muse pushes this when starting long background
 * work and clears it when done. TTL prevents a forgotten push from
 * leaving the working avatar on forever.
 */
data class WorkStatus(
    val working: Boolean = true,
    val text: String = "",
    val expiresAtWallMs: Long = 0L,
) {
    fun isActive(nowWallMs: Long): Boolean = working && expiresAtWallMs > nowWallMs
}

internal object WorkStatusPolicy {
    const val DEFAULT_TTL_SECONDS = 900
    const val MAX_TTL_SECONDS = 3600
    const val MAX_TEXT_CHARS = 200

    /** Returns the new status, or null when the push clears it. Throws on bad params. */
    fun fromParams(params: JSONObject, nowWallMs: Long): WorkStatus? {
        val working = params.opt("working") as? Boolean
            ?: throw IllegalArgumentException("working must be a boolean")
        if (!working) return null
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
        return WorkStatus(working = true, text = text, expiresAtWallMs = nowWallMs + ttl * 1000L)
    }

    /** Standby clip choice: working clip while active, idle otherwise. */
    fun useWorkingClip(status: WorkStatus?, nowWallMs: Long): Boolean =
        status?.isActive(nowWallMs) == true

    /** Marquee only when the text overflows one line and not night-dimmed. */
    fun shouldScroll(textWidthPx: Float, viewWidthPx: Int, nightDim: Boolean): Boolean =
        !nightDim && viewWidthPx > 0 && textWidthPx > viewWidthPx
}

/** Per-profile persistence so a reboot during long work restores status until TTL. */
internal object WorkStatusStore {
    private const val PREFS = "work_status"

    fun save(context: Context, profile: String, ownerKey: String, status: WorkStatus?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        if (status == null) {
            edit.remove("${profile}_owner").remove("${profile}_text").remove("${profile}_expires")
        } else {
            edit.putString("${profile}_owner", ownerKey)
                .putString("${profile}_text", status.text)
                .putLong("${profile}_expires", status.expiresAtWallMs)
        }
        edit.apply()
    }

    fun load(context: Context, profile: String, ownerKey: String, nowWallMs: Long): WorkStatus? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val expires = prefs.getLong("${profile}_expires", 0L)
        if (expires <= nowWallMs) {
            if (expires != 0L) save(context, profile, ownerKey, null)
            return null
        }
        val savedOwner = prefs.getString("${profile}_owner", "") ?: ""
        if (ownerKey.isNotEmpty() && savedOwner.isNotEmpty() && savedOwner != ownerKey) {
            save(context, profile, ownerKey, null)
            return null
        }
        return WorkStatus(
            working = true,
            text = prefs.getString("${profile}_text", "") ?: "",
            expiresAtWallMs = expires,
        )
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
