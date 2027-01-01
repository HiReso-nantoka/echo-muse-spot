package jp.nuits.echomuse.service

/** User/Space-configurable dark-room clock (ambient auto-dim) settings. */
internal data class NightClockConfig(
    val enabled: Boolean = true,
    val enterLux: Float = 10f,
    val exitLux: Float = 25f,
    val delaySeconds: Int = 3,
    /** Window brightness while auto-dimmed, percent (never fully dark). */
    val brightnessPercent: Int = 15,
    /** Minutes a sun-button tap keeps auto-dim suppressed. */
    val overrideMinutes: Int = 15,
    /** When true, auto-dim only engages inside the start..end window. */
    val scheduleEnabled: Boolean = false,
    val scheduleStartMinute: Int = 22 * 60,
    val scheduleEndMinute: Int = 7 * 60,
) {
    fun sanitized(): NightClockConfig {
        val enter = enterLux.takeIf { it.isFinite() }?.coerceIn(0f, 500f) ?: 10f
        val exit = exitLux.takeIf { it.isFinite() }?.coerceIn(1f, 1000f) ?: 25f
        return copy(
            enterLux = enter,
            // Hysteresis needs a real gap or the panel flaps at one level.
            exitLux = maxOf(exit, enter + 1f),
            delaySeconds = delaySeconds.coerceIn(0, 300),
            brightnessPercent = brightnessPercent.coerceIn(1, 80),
            overrideMinutes = overrideMinutes.coerceIn(1, 720),
            scheduleStartMinute = scheduleStartMinute.coerceIn(0, 1439),
            scheduleEndMinute = scheduleEndMinute.coerceIn(0, 1439),
        )
    }
    val sustainMs: Long get() = delaySeconds * 1_000L
    val suppressMs: Long get() = overrideMinutes * 60_000L
    val brightness: Float get() = brightnessPercent / 100f
}

/** On-device overrides for [NightClockConfig] (ui prefs). A Space push
 *  carrying nightClock clears these so the Space value wins; editing on
 *  the device afterwards wins until the next such push. */
internal object NightClockStore {
    private const val PREFIX = "night_clock_"
    fun local(context: android.content.Context): NightClockConfig? {
        val p = context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE)
        if (!p.contains(PREFIX + "enabled")) return null
        return NightClockConfig(
            enabled = p.getBoolean(PREFIX + "enabled", true),
            enterLux = p.getFloat(PREFIX + "enter_lux", 10f),
            exitLux = p.getFloat(PREFIX + "exit_lux", 25f),
            delaySeconds = p.getInt(PREFIX + "delay_sec", 3),
            brightnessPercent = p.getInt(PREFIX + "brightness", 15),
            overrideMinutes = p.getInt(PREFIX + "override_min", 15),
            scheduleEnabled = p.getBoolean(PREFIX + "schedule", false),
            scheduleStartMinute = p.getInt(PREFIX + "start_min", 22 * 60),
            scheduleEndMinute = p.getInt(PREFIX + "end_min", 7 * 60),
        ).sanitized()
    }
    fun effective(context: android.content.Context, space: NightClockConfig?): NightClockConfig =
        local(context) ?: space?.sanitized() ?: NightClockConfig()
    fun save(context: android.content.Context, c: NightClockConfig) {
        val v = c.sanitized()
        context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean(PREFIX + "enabled", v.enabled)
            .putFloat(PREFIX + "enter_lux", v.enterLux)
            .putFloat(PREFIX + "exit_lux", v.exitLux)
            .putInt(PREFIX + "delay_sec", v.delaySeconds)
            .putInt(PREFIX + "brightness", v.brightnessPercent)
            .putInt(PREFIX + "override_min", v.overrideMinutes)
            .putBoolean(PREFIX + "schedule", v.scheduleEnabled)
            .putInt(PREFIX + "start_min", v.scheduleStartMinute)
            .putInt(PREFIX + "end_min", v.scheduleEndMinute).apply()
    }
    fun clearLocal(context: android.content.Context) {
        val e = context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE).edit()
        listOf("enabled","enter_lux","exit_lux","delay_sec","brightness",
            "override_min","schedule","start_min","end_min")
            .forEach { e.remove(PREFIX + it) }
        e.apply()
    }
}
