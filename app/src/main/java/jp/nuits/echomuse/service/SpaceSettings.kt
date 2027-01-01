package jp.nuits.echomuse.service

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import kotlin.math.roundToInt

/**
 * Settings authored in the "Echo Muse設定" Space, pushed to this device by
 * the paired Muse through the `settings.apply_space` device command (the app
 * itself has no Space credentials and never pulls). See
 * docs/space-settings-sync.md for the sync procedure and payload shape.
 *
 * The payload is generic JSON: nothing user-specific is baked into the app.
 * Only a strictly newer [SpaceSettingsData.revision] is applied (unless a
 * local, physically-present import forces it), so re-sending the same
 * revision is a no-op and the Muse-side sync can run on a plain timer.
 */
internal data class SpaceElement(
    val id: String,
    val x: Double?,
    val y: Double?,
    val w: Double?,
    val h: Double?,
    val size: Double?,
    val weight: Int?,
    val opacity: Float?,
    val visible: Boolean,
    val showWhen: String?,
    val font: String?,
)

internal data class SpacePage(val id: String, val enabled: Boolean)

internal data class SpaceLocation(
    val id: String,
    val kind: String,
    val name: String,
    val note: String,
    /**
     * Concrete place query. For kind=other this is the authored place; for
     * kind=home it is only Muse's transient resolvedQuery injected into the
     * sync payload, never an address stored in the Space/sample.
     */
    val query: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
)

internal data class SpaceSettingsData(
    val revision: Long,
    val updatedAt: String,
    val elements: Map<String, SpaceElement>,
    /** True when element coordinates look like percents of the 480 canvas. */
    val elementsArePercent: Boolean,
    val pages: List<SpacePage>,
    val alarmTime: String?,
    val alarmLabel: String?,
    val alarmEnabled: Boolean?,
    val alarmShowOnClock: Boolean?,
    val alarmAutoStopSeconds: Int?,
    val weatherSwipeEnabled: Boolean?,
    val weatherLocations: List<SpaceLocation>,
    val weatherActiveLocationId: String?,
    val showSeconds: Boolean?,
    val pageIndicator: Boolean?,
    val mediaVolumePercent: Int?,
    val alarmVolumePercent: Int?,
    val brightnessPercent: Int?,
    /** Device settings-screen row ids in authored order (known ids only). */
    val settingsOrder: List<String> = emptyList(),
    /** Settings rows the Space explicitly disabled (enabled/visible false). */
    val settingsHiddenRows: Set<String> = emptySet(),
    /** "ja" / "en" when the Space sets the UI language. */
    val language: String? = null,
    /** Dark-room clock config when the Space authors display.nightClock. */
    val nightClock: NightClockConfig? = null,
    val rawSettingsJson: String,
) {
    /** Enabled swipe pages in authored order, excluding the clock itself. */
    val swipePages: List<String>
        get() = pages.filter { it.enabled && it.id != "clock" }.map { it.id }

    /** Place that may seed local weather: concrete city and/or coordinates. */
    data class WeatherPlace(val city: String, val lat: Double?, val lon: Double?)

    fun weatherPlaceCandidate(): WeatherPlace? {
        val chosen = weatherLocations.firstOrNull { it.id == weatherActiveLocationId }
            ?: weatherLocations.firstOrNull { it.kind == "home" }
            ?: weatherLocations.firstOrNull { it.kind == "other" }
            ?: weatherLocations.firstOrNull()
            ?: return null
        if (chosen.kind !in setOf("home", "other", "") &&
            chosen.id != weatherActiveLocationId
        ) return null
        val query = chosen.query.trim()
        val name = chosen.name.trim()
        val city = when {
            query.isNotEmpty() && query.lowercase() !in GENERIC_LOCATION_NAMES -> query
            name.isNotEmpty() && name.lowercase() !in GENERIC_LOCATION_NAMES -> name
            else -> ""
        }.take(64)
        val lat = chosen.lat?.takeIf { it in -90.0..90.0 }
        val lon = chosen.lon?.takeIf { it in -180.0..180.0 }
        if (city.isEmpty() && (lat == null || lon == null)) return null
        return WeatherPlace(city, lat, lon)
    }

    /** Location whose name may seed the local weather city, if any. */
    fun weatherCityCandidate(): String? =
        weatherPlaceCandidate()?.city?.ifEmpty { null }

    companion object {
        private val GENERIC_LOCATION_NAMES = setOf(
            "自宅", "現在地", "現在位置", "home", "current location", "current",
        )
    }
}

/**
 * UI language per account profile (A/B), with the legacy global value as
 * fallback.
 *
 * Each Muse/profile can keep its own language: profile A may run in
 * Japanese while profile B runs in English. Storage is the existing "ui"
 * SharedPreferences:
 *  - `language_a` / `language_b`: explicit per-profile choice ("ja"/"en")
 *  - `language`: legacy global value, read only as a fallback for a
 *    profile with no explicit choice (and never rewritten by a
 *    per-profile change, so setting A's language cannot silently change
 *    an unset B).
 *
 * The active slot is the same `active-profile.txt` the runtime writes on
 * profile switch, so MainActivity attach, the language row, a Space
 * language push and a profile switch all resolve the same value. When a
 * switch (or a Space push for the active profile) changes the effective
 * language, MainActivity recreates itself to apply it.
 */
internal object ProfileLanguage {
    const val PREFS = "ui"
    const val GLOBAL_KEY = "language"
    const val DEFAULT_LANGUAGE = "ja"

    fun normalizeSlot(slot: String?): String =
        if (slot?.trim()?.uppercase() == "B") "B" else "A"

    fun keyFor(slot: String?): String =
        if (normalizeSlot(slot) == "B") "language_b" else "language_a"

    /** Per-profile value wins, then the legacy global, then Japanese. */
    fun resolve(perProfile: String?, global: String?): String =
        SpaceSettings.normalizeLanguage(perProfile)
            ?: SpaceSettings.normalizeLanguage(global)
            ?: DEFAULT_LANGUAGE

    /** Active A/B slot from the file the runtime maintains. */
    fun activeSlot(context: Context): String = try {
        normalizeSlot(File(context.filesDir, "active-profile.txt").readText())
    } catch (_: Exception) {
        "A"
    }

    fun current(context: Context, slot: String = activeSlot(context)): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return resolve(
            prefs.getString(keyFor(slot), null),
            prefs.getString(GLOBAL_KEY, null),
        )
    }

    /** Explicit per-profile value, or null when only the fallback applies. */
    fun explicit(context: Context, slot: String): String? =
        SpaceSettings.normalizeLanguage(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(keyFor(slot), null),
        )

    /**
     * Persist [language] for [slot] only. Returns the canonical value, or
     * null for an unsupported language (nothing written). The legacy
     * global fallback is deliberately left untouched.
     */
    fun setForProfile(context: Context, slot: String, language: String?): String? {
        val canonical = SpaceSettings.normalizeLanguage(language) ?: return null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(keyFor(slot), canonical)
            .apply()
        return canonical
    }

    fun setForActiveProfile(context: Context, language: String?): String? =
        setForProfile(context, activeSlot(context), language)
}

internal object SpaceSettings {
    private const val PREFS = "space_settings"
    private const val KEY_REVISION = "revision"
    private const val KEY_UPDATED_AT = "updated_at"
    private const val KEY_JSON = "settings_json"
    private const val KEY_APPLIED_AT_MS = "applied_at_ms"
    private const val MAX_JSON_CHARS = 256 * 1024

    val KNOWN_ELEMENTS = setOf(
        "brand", "clock", "weekday", "weatherIcon", "date", "avatar",
        "alarmBadge", "talk", "moon", "gear", "account",
    )
    val KNOWN_PAGES = setOf(
        "clock", "weather", "schedule", "alarm", "radio", "memo",
        "delivery", "battery", "nowPlaying", "rainRadar",
    )

    /**
     * Device settings-screen (gear) row ids, in the built-in default order.
     * The Space mirrors this screen: it may reorder rows via
     * `settingsOrder` and hide rows with `{id, enabled:false}` entries.
     * Rows the Space does not mention keep their relative default order
     * after the mentioned ones, so a partial order never loses a row.
     */
    val DEFAULT_SETTINGS_ORDER = listOf(
        "profile", "chat", "callMode", "wake", "micMute", "sensitivity",
        "customWake", "callLimit", "pairing", "token", "update", "language",
        "mediaVolume", "alarmVolume", "audioOutput", "radio", "weather", "light", "presence", "sky", "camera",
        "space", "boot",
    )
    val KNOWN_SETTINGS_ROWS = DEFAULT_SETTINGS_ORDER.toSet()

    /** Resolve the effective row order: authored first, then unmentioned
     *  defaults, minus hidden rows. Never empty. */
    fun effectiveSettingsOrder(data: SpaceSettingsData?): List<String> {
        val authored = data?.settingsOrder.orEmpty()
            .filter { it in KNOWN_SETTINGS_ROWS }
        val hidden = data?.settingsHiddenRows.orEmpty()
        val order = (authored + DEFAULT_SETTINGS_ORDER.filter { it !in authored })
            .filter { it !in hidden }
        return order.ifEmpty { DEFAULT_SETTINGS_ORDER }
    }

    /** Incremented whenever settings change in-process (even a forced
     *  re-apply of the same revision), so collectors always re-render. */
    val changes = MutableStateFlow(0L)

    @Volatile
    private var cached: SpaceSettingsData? = null
    @Volatile
    private var cacheLoaded = false

    @Synchronized
    fun current(context: Context): SpaceSettingsData? {
        if (cacheLoaded) return cached
        cacheLoaded = true
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_JSON, null) ?: return null
        cached = try {
            parse(
                JSONObject(json),
                prefs.getLong(KEY_REVISION, -1L),
                prefs.getString(KEY_UPDATED_AT, "") ?: "",
            )
        } catch (_: Exception) {
            null
        }
        return cached
    }

    fun stateJson(context: Context): JSONObject {
        val data = current(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject()
            .put("applied", data != null)
            .put("revision", data?.revision ?: -1L)
            .put("updated_at", data?.updatedAt ?: "")
            .put("applied_at_ms", prefs.getLong(KEY_APPLIED_AT_MS, 0L))
            .put("elements", JSONArray(data?.elements?.keys?.toList() ?: emptyList<String>()))
            .put("pages", JSONArray(data?.swipePages ?: emptyList<String>()))
            .put("settings_order", JSONArray(effectiveSettingsOrder(data)))
            // `language` is the effective UI language of the active
            // profile (what the screen actually shows); the Space-authored
            // value and each profile's explicit choice are reported too,
            // so a sync can tell A and B apart.
            .put("language", ProfileLanguage.current(context))
            .put("space_language", data?.language ?: JSONObject.NULL)
            .put("active_profile", ProfileLanguage.activeSlot(context))
            .put(
                "language_a",
                ProfileLanguage.explicit(context, "A") ?: JSONObject.NULL,
            )
            .put("night_clock", data?.nightClock?.let { c ->
                JSONObject().put("enabled", c.enabled).put("enter_lux", c.enterLux.toDouble())
                    .put("exit_lux", c.exitLux.toDouble()).put("delay_seconds", c.delaySeconds)
                    .put("brightness_percent", c.brightnessPercent)
                    .put("override_minutes", c.overrideMinutes)
                    .put("schedule_enabled", c.scheduleEnabled)
                    .put("schedule_start_minute", c.scheduleStartMinute)
                    .put("schedule_end_minute", c.scheduleEndMinute)
            } ?: JSONObject.NULL)
            .put(
                "language_b",
                ProfileLanguage.explicit(context, "B") ?: JSONObject.NULL,
            )
    }

    /**
     * Validate and persist a payload of the form
     * `{revision, updatedAt, settings:{...}}` (a bare settings object, or a
     * full Space `getsettings` result including `defaults`, is also accepted;
     * `defaults` is ignored). Returns a small summary object; throws
     * [IllegalArgumentException] with a short reason on invalid input.
     */
    @Synchronized
    fun apply(context: Context, payload: JSONObject, force: Boolean = false): JSONObject {
        val previous = current(context)
        val (settings, incomingRevision, updatedAt) = unwrap(payload, allowMissingRevision = force)
        // A forced local import without a revision keeps the current one,
        // so the next newer Space revision still syncs over it.
        val revision = if (incomingRevision >= 0L) incomingRevision
        else (previous?.revision ?: 0L)
        val previousRevision = previous?.revision ?: -1L
        if (!force && revision <= previousRevision) {
            return summary(applied = false, reason = "not_newer", data = previous)
                .put("incoming_revision", revision)
        }
        val data = parse(settings, revision, updatedAt)
        val appliedFields = mutableListOf<String>()
        val skipped = mutableListOf<String>()

        if (data.elements.isNotEmpty()) appliedFields += "elements"
        data.elements.keys.filter { it !in KNOWN_ELEMENTS }
            .forEach { skipped += "element:$it" }
        if (data.pages.isNotEmpty()) appliedFields += "pages"
        data.pages.map { it.id }.filter { it !in KNOWN_PAGES }
            .forEach { skipped += "page:$it" }
        if (data.alarmTime != null || data.alarmShowOnClock != null) appliedFields += "alarm"
        if (data.weatherSwipeEnabled != null) appliedFields += "weather.swipeEnabled"
        if (data.showSeconds != null) appliedFields += "layout.showSeconds"
        if (data.pageIndicator != null) appliedFields += "layout.pageIndicator"
        if (data.settingsOrder.isNotEmpty() || data.settingsHiddenRows.isNotEmpty()) {
            appliedFields += "settingsOrder"
        }
        if (data.nightClock != null) {
            // Space-authored dark-room clock wins over on-device edits
            // until the user edits on the device again.
            NightClockStore.clearLocal(context)
            appliedFields += "display.nightClock"
        }
        if (data.language != null) {
            // The Space belongs to the paired Muse, so its language is
            // stored for the currently active profile only (A/B), exactly
            // like the on-device language row. The other profile keeps
            // its own choice / the legacy global fallback. MainActivity
            // recreates itself when the active profile's effective
            // language differs from the running locale.
            ProfileLanguage.setForActiveProfile(context, data.language)
            appliedFields += "language"
        }

        // Weather place: a concrete city name and/or coordinates replace
        // the local ones; a generic name (自宅 / 現在地 / ...) without a
        // query or coordinates preserves what is on device. Stored only
        // in local preferences, never in the repo.
        val place = data.weatherPlaceCandidate()
        if (place != null) {
            val ui = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
            val edit = ui.edit()
            var changed = false
            if (place.city.isNotEmpty() && ui.getString("weather_city", "") != place.city) {
                edit.putString("weather_city", place.city)
                changed = true
            }
            if (place.lat != null && place.lon != null) {
                val latS = place.lat.toString()
                val lonS = place.lon.toString()
                if (ui.getString("weather_lat", "") != latS ||
                    ui.getString("weather_lon", "") != lonS
                ) {
                    edit.putString("weather_lat", latS).putString("weather_lon", lonS)
                    changed = true
                }
            }
            if (changed) {
                edit.remove("weather_cache").remove("weather_cache2").remove("weather_cache_at").apply()
            }
            appliedFields += "weather.city"
        }

        // Volumes / brightness are applied once per accepted revision, so a
        // later local adjustment is not fought by the periodic sync.
        val audio = context.getSystemService(AudioManager::class.java)
        fun setVolume(stream: Int, percent: Int?, field: String) {
            if (percent == null) return
            if (audio == null || audio.isVolumeFixed) {
                skipped += field
                return
            }
            val max = audio.getStreamMaxVolume(stream)
            if (max <= 0) {
                skipped += field
                return
            }
            audio.setStreamVolume(
                stream,
                (percent.coerceIn(0, 100) * max / 100.0).roundToInt(),
                0,
            )
            appliedFields += field
        }
        setVolume(AudioManager.STREAM_MUSIC, data.mediaVolumePercent, "audio.mediaVolume")
        setVolume(AudioManager.STREAM_ALARM, data.alarmVolumePercent, "audio.alarmVolume")

        if (data.brightnessPercent != null) {
            // Never drive the panel fully dark from a remote setting.
            val percent = data.brightnessPercent.coerceIn(5, 100)
            val ok = Settings.System.canWrite(context) &&
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    (percent * 255 / 100.0).roundToInt().coerceAtLeast(1),
                ) &&
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                )
            if (ok) appliedFields += "display.brightness" else skipped += "display.brightness"
        }

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_REVISION, data.revision)
            .putString(KEY_UPDATED_AT, data.updatedAt)
            .putString(KEY_JSON, data.rawSettingsJson)
            .putLong(KEY_APPLIED_AT_MS, System.currentTimeMillis())
            .apply()
        cached = data
        cacheLoaded = true
        changes.value = changes.value + 1
        return summary(applied = true, reason = if (force) "forced" else "newer", data = data)
            .put("previous_revision", previousRevision)
            .put("applied_fields", JSONArray(appliedFields))
            .put("skipped", JSONArray(skipped))
            .put("active_profile", ProfileLanguage.activeSlot(context))
            .put("language", ProfileLanguage.current(context))
    }

    private fun summary(applied: Boolean, reason: String, data: SpaceSettingsData?): JSONObject =
        JSONObject()
            .put("applied", applied)
            .put("reason", reason)
            .put("revision", data?.revision ?: -1L)
            .put("updated_at", data?.updatedAt ?: "")

    /** Extract (settings, revision, updatedAt) from any accepted wrapper. */
    internal fun unwrap(
        payload: JSONObject,
        allowMissingRevision: Boolean = false,
    ): Triple<JSONObject, Long, String> {
        var root = payload
        // {json: "<string>"} / {settings_json: "<string>"} wrappers.
        for (key in listOf("json", "settings_json", "settingsJson")) {
            val text = root.optString(key, "")
            if (text.isNotBlank()) {
                root = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    throw IllegalArgumentException("$key is not valid JSON")
                }
                break
            }
        }
        val settings = root.optJSONObject("settings") ?: root
        if (settings.toString().length > MAX_JSON_CHARS) {
            throw IllegalArgumentException("settings JSON too large")
        }
        val revision = when {
            root.has("revision") -> root.optLong("revision", -1L)
            settings.has("revision") -> settings.optLong("revision", -1L)
            else -> -1L
        }
        if (revision < 0L && !allowMissingRevision) {
            throw IllegalArgumentException("revision is required")
        }
        val updatedAt = listOf("updatedAt", "updated_at")
            .firstNotNullOfOrNull { key ->
                root.optString(key, "").ifBlank { null }
                    ?: settings.optString(key, "").ifBlank { null }
            } ?: ""
        return Triple(settings, revision, updatedAt.take(64))
    }

    internal fun parse(
        settings: JSONObject,
        revision: Long,
        updatedAt: String,
    ): SpaceSettingsData {
        val elements = linkedMapOf<String, SpaceElement>()
        val elementArray = settings.optJSONArray("elements")
        if (elementArray != null) {
            for (i in 0 until minOf(elementArray.length(), 64)) {
                val e = elementArray.optJSONObject(i) ?: continue
                val id = e.optString("id", "").trim().take(48)
                if (id.isEmpty()) continue
                elements[id] = SpaceElement(
                    id = id,
                    x = e.optNumber("x"),
                    y = e.optNumber("y"),
                    w = e.optNumber("w") ?: e.optNumber("width"),
                    h = e.optNumber("h") ?: e.optNumber("height"),
                    size = e.optNumber("size"),
                    weight = parseWeight(e.opt("weight")),
                    opacity = parseOpacity(e.opt("opacity")),
                    visible = e.optBooleanLoose("visible", true),
                    showWhen = e.optString("showWhen", "").ifBlank {
                        e.optString("show_when", "")
                    }.ifBlank { null }?.take(32),
                    font = e.optString("font", "").ifBlank { null }?.take(32),
                )
            }
        }
        // Coordinates are either pixels on the 480x480 canvas or percents.
        // A full element set contains values > 100 only in the pixel form.
        val coords = elements.values.flatMap { listOfNotNull(it.x, it.y, it.w, it.h) }
        val arePercent = coords.isNotEmpty() && coords.all { it in -20.0..100.0 }

        val pages = mutableListOf<SpacePage>()
        val pageArray = settings.optJSONArray("pages")
        if (pageArray != null) {
            for (i in 0 until minOf(pageArray.length(), 32)) {
                val p = pageArray.optJSONObject(i)
                if (p != null) {
                    val id = p.optString("id", "").trim().take(48)
                    if (id.isNotEmpty()) {
                        pages += SpacePage(id, p.optBooleanLoose("enabled", true))
                    }
                } else {
                    val id = pageArray.optString(i, "").trim().take(48)
                    if (id.isNotEmpty()) pages += SpacePage(id, true)
                }
            }
        }

        val alarm = settings.optJSONObject("alarm")
        val weather = settings.optJSONObject("weather")
        val layout = settings.optJSONObject("layout")
        val design = settings.optJSONObject("design")
        val audio = settings.optJSONObject("audio")
        val display = settings.optJSONObject("display")
        val ui = settings.optJSONObject("ui")
        val general = settings.optJSONObject("general")
        val settingsSection = settings.optJSONObject("settings")

        val locations = mutableListOf<SpaceLocation>()
        val locationArray = weather?.optJSONArray("locations")
        if (locationArray != null) {
            for (i in 0 until minOf(locationArray.length(), 32)) {
                val l = locationArray.optJSONObject(i) ?: continue
                fun num(vararg keys: String): Double? =
                    keys.firstNotNullOfOrNull { k ->
                        when (val v = l.opt(k)) {
                            is Number -> v.toDouble()
                            is String -> v.trim().toDoubleOrNull()
                            else -> null
                        }
                    }
                val rawKind = l.optString("kind", "").trim().lowercase().take(24)
                val id = l.optString("id", "").trim().take(48)
                val name = l.optString("name", "").trim().take(64)
                // Address schema is a category only: home / other. Legacy
                // custom/current entries are "other". A home entry stores no
                // address in the Space; Muse resolves the actual place
                // privately while syncing and injects resolvedQuery (and
                // optionally resolvedLat/resolvedLon) into that payload only.
                val kind = when (rawKind) {
                    "home" -> "home"
                    "other", "custom", "current" -> "other"
                    "" -> if (id == "home" || name.lowercase() in setOf("自宅", "home")) {
                        "home"
                    } else {
                        "other"
                    }
                    else -> rawKind
                }
                fun text(vararg keys: String): String =
                    keys.firstNotNullOfOrNull { k ->
                        l.optString(k, "").trim().ifBlank { null }
                    }?.take(64) ?: ""
                locations += SpaceLocation(
                    id = id,
                    kind = kind,
                    name = name,
                    note = l.optString("note", "").trim().take(128),
                    query = if (kind == "home") {
                        text("resolvedQuery", "resolved_query")
                    } else {
                        text("query", "city", "place", "address")
                    },
                    lat = if (kind == "home") {
                        num("resolvedLat", "resolved_lat")
                    } else {
                        num("lat", "latitude")
                    },
                    lon = if (kind == "home") {
                        num("resolvedLon", "resolved_lon")
                    } else {
                        num("lon", "lng", "longitude")
                    },
                )
            }
        }

        fun boolAt(vararg paths: Pair<JSONObject?, String>): Boolean? =
            paths.firstNotNullOfOrNull { (obj, key) ->
                if (obj != null && obj.has(key)) obj.optBooleanLoose(key, false) else null
            }

        fun percentAt(vararg paths: Pair<JSONObject?, String>): Int? =
            paths.firstNotNullOfOrNull { (obj, key) ->
                if (obj != null && obj.has(key)) parsePercent(obj.opt(key)) else null
            }

        // Settings-screen row order. Accepted shapes:
        //   "settingsOrder": ["language", "mediaVolume", ...]
        //   "settingsOrder": [{"id":"language"}, {"id":"token","enabled":false}]
        //   also under settings.settings.order / ui.settingsOrder.
        val orderArray = settings.optJSONArray("settingsOrder")
            ?: settings.optJSONArray("settings_order")
            ?: settingsSection?.optJSONArray("order")
            ?: settingsSection?.optJSONArray("settingsOrder")
            ?: ui?.optJSONArray("settingsOrder")
        val settingsOrder = mutableListOf<String>()
        val settingsHidden = mutableSetOf<String>()
        if (orderArray != null) {
            for (i in 0 until minOf(orderArray.length(), 64)) {
                val entry = orderArray.optJSONObject(i)
                val rawId = entry?.optString("id", "")
                    ?: orderArray.optString(i, "")
                val id = normalizeSettingsRowId(rawId) ?: continue
                val enabled = entry?.let {
                    it.optBooleanLoose("enabled", true) &&
                        it.optBooleanLoose("visible", true)
                } ?: true
                if (!enabled) {
                    settingsHidden += id
                    settingsOrder.remove(id)
                } else if (id !in settingsHidden && id !in settingsOrder) {
                    settingsOrder += id
                }
            }
        }

        val language = listOf(
            settings to "language", settings to "locale",
            ui to "language", ui to "locale",
            general to "language", general to "locale",
        ).firstNotNullOfOrNull { (obj, key) ->
            obj?.optString(key, "")?.let { normalizeLanguage(it) }
        }

        // Dark-room clock: display.nightClock {enabled, enterLux, exitLux,
        // delaySeconds, brightnessPercent, overrideMinutes,
        // scheduleEnabled, scheduleStart "22:00", scheduleEnd "07:00"}
        // (snake_case and nightDim/autoDim section aliases accepted).
        val nightObj = display?.optJSONObject("nightClock")
            ?: display?.optJSONObject("night_clock")
            ?: settings.optJSONObject("nightClock")
            ?: settings.optJSONObject("nightDim")
            ?: settings.optJSONObject("autoDim")
        fun nightNum(vararg keys: String): Double? = keys.firstNotNullOfOrNull { k ->
            when (val v = nightObj?.opt(k)) {
                is Number -> v.toDouble()
                is String -> v.trim().toDoubleOrNull()
                else -> null
            }
        }
        fun nightMinute(vararg keys: String): Int? = keys.firstNotNullOfOrNull { k ->
            val v = nightObj?.opt(k) ?: return@firstNotNullOfOrNull null
            when (v) {
                is Number -> v.toInt()
                is String -> {
                    val m = Regex("""(\d{1,2}):(\d{2})""").matchEntire(v.trim())
                    if (m != null) m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
                    else v.trim().toIntOrNull()
                }
                else -> null
            }
        }
        val nightClock = nightObj?.let { obj ->
            val d = NightClockConfig()
            NightClockConfig(
                enabled = boolAt(obj to "enabled", obj to "autoDimEnabled") ?: d.enabled,
                enterLux = (nightNum("enterLux", "enter_lux", "thresholdLux", "lux")
                    ?: d.enterLux.toDouble()).toFloat(),
                exitLux = (nightNum("exitLux", "exit_lux", "restoreLux")
                    ?: d.exitLux.toDouble()).toFloat(),
                delaySeconds = (nightNum("delaySeconds", "delay_seconds", "sustainSeconds")
                    ?: d.delaySeconds.toDouble()).roundToInt(),
                brightnessPercent = (nightNum("brightnessPercent", "brightness_percent", "brightness")
                    ?: d.brightnessPercent.toDouble()).roundToInt(),
                overrideMinutes = (nightNum("overrideMinutes", "override_minutes", "suppressMinutes")
                    ?: d.overrideMinutes.toDouble()).roundToInt(),
                scheduleEnabled = boolAt(obj to "scheduleEnabled", obj to "schedule_enabled")
                    ?: d.scheduleEnabled,
                scheduleStartMinute = nightMinute("scheduleStart", "schedule_start", "startMinute")
                    ?: d.scheduleStartMinute,
                scheduleEndMinute = nightMinute("scheduleEnd", "schedule_end", "endMinute")
                    ?: d.scheduleEndMinute,
            ).sanitized()
        }

        return SpaceSettingsData(
            revision = revision,
            updatedAt = updatedAt,
            elements = elements,
            elementsArePercent = arePercent,
            pages = pages,
            alarmTime = alarm?.optString("time", "")?.trim()
                ?.takeIf { Regex("""\d{1,2}:\d{2}""").matches(it) },
            alarmLabel = alarm?.optString("label", "")?.trim()?.ifBlank { null }?.take(64),
            alarmEnabled = boolAt(alarm to "enabled"),
            alarmShowOnClock = boolAt(alarm to "showOnClock", alarm to "show_on_clock"),
            alarmAutoStopSeconds = alarm?.optNumber("autoStopSeconds")
                ?.roundToInt()?.coerceIn(0, 3600),
            weatherSwipeEnabled = boolAt(
                weather to "swipeEnabled", weather to "swipe_enabled",
                layout to "swipeEnabled",
            ),
            weatherLocations = locations,
            weatherActiveLocationId = weather?.optString("activeLocationId", "")
                ?.ifBlank { weather.optString("active_location_id", "") }
                ?.ifBlank { null }?.take(48),
            showSeconds = boolAt(
                layout to "showSeconds", design to "showSeconds",
                settings to "showSeconds",
            ),
            pageIndicator = boolAt(
                layout to "pageIndicator", design to "pageIndicator",
                settings to "pageIndicator",
            ),
            mediaVolumePercent = percentAt(
                audio to "mediaVolume", audio to "musicVolume",
                audio to "media_volume", audio to "music_volume",
                audio to "volume",
                settings to "mediaVolume", settings to "musicVolume",
                ui to "mediaVolume",
            ),
            alarmVolumePercent = percentAt(
                audio to "alarmVolume", audio to "alarm_volume",
                settings to "alarmVolume", ui to "alarmVolume",
            ),
            brightnessPercent = percentAt(
                display to "brightness", display to "brightnessPercent",
            ),
            settingsOrder = settingsOrder,
            settingsHiddenRows = settingsHidden,
            language = language,
            nightClock = nightClock,
            rawSettingsJson = settings.toString(),
        )
    }

    /** Canonical settings row id from Space spellings, or null if unknown. */
    internal fun normalizeSettingsRowId(raw: String?): String? {
        val key = raw?.trim()?.lowercase()
            ?.replace("-", "")?.replace("_", "")?.replace(" ", "")
            ?: return null
        if (key.isEmpty()) return null
        return SETTINGS_ROW_ALIASES[key]
    }

    private val SETTINGS_ROW_ALIASES: Map<String, String> = buildMap {
        for (id in DEFAULT_SETTINGS_ORDER) put(id.lowercase(), id)
        putAll(
            mapOf(
                "account" to "profile", "profiles" to "profile",
                "subchat" to "chat", "destination" to "chat",
                "conversation" to "chat", "chatdestination" to "chat",
                "call" to "callMode", "mode" to "callMode",
                "videocall" to "callMode",
                "wakeword" to "wake", "wakeuplistening" to "wake",
                "mute" to "micMute", "mic" to "micMute",
                "microphone" to "micMute", "micmute" to "micMute",
                "wakesensitivity" to "sensitivity",
                "customwakeword" to "customWake",
                "calllimitminutes" to "callLimit", "longestcall" to "callLimit",
                "pair" to "pairing", "repair" to "pairing",
                "sdktoken" to "token",
                "updates" to "update", "version" to "update",
                "lang" to "language", "locale" to "language",
                "volume" to "mediaVolume", "musicvolume" to "mediaVolume",
                "mediavol" to "mediaVolume",
                "alarmvol" to "alarmVolume",
                "weatherlocation" to "weather", "weatherplace" to "weather",
                "lux" to "light", "ambientlight" to "light", "presence" to "presence", "occupancy" to "presence",
                "brightnesssensor" to "light",
                "skybackground" to "sky", "background" to "sky",
                "spacesettings" to "space", "sync" to "space",
                "bootscreen" to "boot", "homeapp" to "boot",
                "startup" to "boot",
            ),
        )
    }

    /** "ja" / "en" from Space spellings, or null when unset/unknown. */
    internal fun normalizeLanguage(raw: String?): String? {
        val value = raw?.trim()?.lowercase() ?: return null
        return when {
            value.isEmpty() -> null
            value == "ja" || value.startsWith("ja-") ||
                value.startsWith("ja_") || value == "日本語" ||
                value == "japanese" -> "ja"
            value == "en" || value.startsWith("en-") ||
                value.startsWith("en_") || value == "english" -> "en"
            else -> null
        }
    }

    /** 0..100 percent; a fractional 0..1 value is read as a ratio. */
    internal fun parsePercent(value: Any?): Int? {
        val number = (value as? Number)?.toDouble() ?: return null
        if (number.isNaN() || number.isInfinite()) return null
        // org.json yields Double on Android but may yield BigDecimal
        // elsewhere; both spell a 0..1 ratio, unlike an integer percent.
        val percent = if (value is Double || value is Float || value is BigDecimal) {
            if (number in 0.0..1.0) number * 100 else number
        } else {
            number
        }
        return percent.roundToInt().coerceIn(0, 100)
    }

    internal fun parseOpacity(value: Any?): Float? {
        val number = (value as? Number)?.toDouble() ?: return null
        if (number.isNaN() || number.isInfinite()) return null
        val ratio = if (number > 1.0) number / 100.0 else number
        return ratio.toFloat().coerceIn(0f, 1f)
    }

    internal fun parseWeight(value: Any?): Int? = when (value) {
        is Number -> value.toInt().coerceIn(100, 900)
        is String -> when (value.trim().lowercase()) {
            "thin", "light" -> 300
            "normal", "regular" -> 400
            "medium" -> 500
            "semibold", "semi-bold" -> 600
            "bold" -> 700
            "black", "heavy" -> 900
            else -> value.trim().toIntOrNull()?.coerceIn(100, 900)
        }
        else -> null
    }

    /** Manual-import helper: base64 payloads avoid shell quoting problems. */
    fun decodeBase64Payload(text: String): JSONObject {
        val bytes = try {
            Base64.decode(text.trim(), Base64.DEFAULT)
        } catch (_: Exception) {
            throw IllegalArgumentException("json_base64 is not valid base64")
        }
        if (bytes.size > MAX_JSON_CHARS) {
            throw IllegalArgumentException("settings JSON too large")
        }
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IllegalArgumentException("json_base64 does not contain a JSON object")
        }
    }

    private fun JSONObject.optNumber(key: String): Double? {
        val value = (opt(key) as? Number)?.toDouble() ?: return null
        return if (value.isNaN() || value.isInfinite()) null else value
    }

    private fun JSONObject.optBooleanLoose(key: String, fallback: Boolean): Boolean =
        when (val value = opt(key)) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> fallback
            }
            else -> fallback
        }
}
