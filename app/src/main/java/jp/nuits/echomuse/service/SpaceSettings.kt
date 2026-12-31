package jp.nuits.echomuse.service

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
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
    val rawSettingsJson: String,
) {
    /** Enabled swipe pages in authored order, excluding the clock itself. */
    val swipePages: List<String>
        get() = pages.filter { it.enabled && it.id != "clock" }.map { it.id }

    /** Location whose name may seed the local weather city, if any. */
    fun weatherCityCandidate(): String? {
        val chosen = weatherLocations.firstOrNull { it.id == weatherActiveLocationId }
            ?: weatherLocations.firstOrNull { it.kind == "home" }
            ?: weatherLocations.firstOrNull()
            ?: return null
        val name = chosen.name.trim()
        if (name.isEmpty() || name.lowercase() in GENERIC_LOCATION_NAMES) return null
        if (chosen.kind !in setOf("home", "custom", "") &&
            chosen.id != weatherActiveLocationId
        ) return null
        return name.take(64)
    }

    companion object {
        private val GENERIC_LOCATION_NAMES = setOf(
            "自宅", "現在地", "現在位置", "home", "current location", "current",
        )
    }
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

        // Weather city: only a concrete place name replaces the local one;
        // a generic name (自宅 / 現在地 / ...) preserves what is on device.
        val city = data.weatherCityCandidate()
        if (city != null) {
            val ui = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
            if (ui.getString("weather_city", "") != city) {
                ui.edit()
                    .putString("weather_city", city)
                    .remove("weather_cache")
                    .remove("weather_cache_at")
                    .apply()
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

        val locations = mutableListOf<SpaceLocation>()
        val locationArray = weather?.optJSONArray("locations")
        if (locationArray != null) {
            for (i in 0 until minOf(locationArray.length(), 32)) {
                val l = locationArray.optJSONObject(i) ?: continue
                locations += SpaceLocation(
                    id = l.optString("id", "").trim().take(48),
                    kind = l.optString("kind", "").trim().lowercase().take(24),
                    name = l.optString("name", "").trim().take(64),
                    note = l.optString("note", "").trim().take(128),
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
            ),
            alarmVolumePercent = percentAt(
                audio to "alarmVolume", audio to "alarm_volume",
            ),
            brightnessPercent = percentAt(
                display to "brightness", display to "brightnessPercent",
            ),
            rawSettingsJson = settings.toString(),
        )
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
