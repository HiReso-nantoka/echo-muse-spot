package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Animated standby sky: the background gradient follows the configured
 * place's sunrise/sunset (Open-Meteo daily values carried by
 * [Weather.Now]; a fixed 06:00/18:00 clock is the fallback when no
 * forecast is available), and precipitation/cloud/fog/stars are drawn
 * from the current weather code. Wind speed tilts and speeds up the
 * particles, so a strong wind is visible at a glance.
 *
 * Deliberately cheap: at most ~90 particles, ~20 fps, and animation
 * stops entirely while the screen is night-dimmed (a single static
 * frame remains) or the view is not shown. All decision logic lives in
 * [SkyPolicy] so it can be unit-tested without Android.
 */
internal enum class SkyWeather { CLEAR, CLOUD, FOG, RAIN, SNOW, THUNDER }

internal object SkyPolicy {
    /** Sun elevation proxy: +1 at solar noon, 0 at sunrise/sunset, -1 deep night. */
    fun sunElevation(nowMs: Long, sunriseMs: Long?, sunsetMs: Long?, minutesOfDay: Int): Double {
        if (sunriseMs != null && sunsetMs != null && sunsetMs > sunriseMs) {
            return when {
                nowMs in sunriseMs..sunsetMs -> {
                    val frac = (nowMs - sunriseMs).toDouble() / (sunsetMs - sunriseMs)
                    sin(PI * frac)
                }
                nowMs < sunriseMs -> -((sunriseMs - nowMs) / 7_200_000.0).coerceIn(0.0, 1.0)
                else -> -((nowMs - sunsetMs) / 7_200_000.0).coerceIn(0.0, 1.0)
            }
        }
        // Fallback clock: sunrise 06:00, sunset 18:00.
        val frac = (minutesOfDay - 360) / 720.0
        return if (frac in 0.0..1.0) sin(PI * frac)
        else -((if (frac < 0) -frac else frac - 1) * 6).coerceIn(0.0, 1.0)
    }

    /** 0 at sunrise, 1 at sunset; null at night (moon is drawn instead). */
    fun sunProgress(nowMs: Long, sunriseMs: Long?, sunsetMs: Long?, minutesOfDay: Int): Double? {
        if (sunriseMs != null && sunsetMs != null && sunsetMs > sunriseMs) {
            if (nowMs !in sunriseMs..sunsetMs) return null
            return (nowMs - sunriseMs).toDouble() / (sunsetMs - sunriseMs)
        }
        val frac = (minutesOfDay - 360) / 720.0
        return if (frac in 0.0..1.0) frac else null
    }

    fun weatherKind(code: Int?): SkyWeather = when (code) {
        null -> SkyWeather.CLEAR
        0, 1 -> SkyWeather.CLEAR
        2, 3 -> SkyWeather.CLOUD
        45, 48 -> SkyWeather.FOG
        51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> SkyWeather.RAIN
        71, 73, 75, 77, 85, 86 -> SkyWeather.SNOW
        95, 96, 99 -> SkyWeather.THUNDER
        else -> SkyWeather.CLOUD
    }

    /** Particle count by kind; heavier codes get more. */
    fun particleCount(kind: SkyWeather, code: Int?): Int = when (kind) {
        SkyWeather.RAIN, SkyWeather.THUNDER -> when (code) {
            51, 80 -> 35
            65, 82, 95, 96, 99 -> 85
            else -> 60
        }
        SkyWeather.SNOW -> when (code) { 71, 85 -> 30; 75, 86 -> 70; else -> 50 }
        SkyWeather.CLOUD -> 7
        SkyWeather.FOG -> 5
        SkyWeather.CLEAR -> 45 // stars, only visible at night
    }

    /**
     * Horizontal particle drift in px/s on a 480px panel. Wind direction
     * is where the wind blows *from*, so an east wind (90°) pushes
     * particles left. Unknown direction drifts right, gently.
     */
    fun windDriftPxPerSec(windKmh: Double?, windDirDeg: Double?): Double {
        val kmh = (windKmh ?: 0.0).coerceIn(0.0, 80.0)
        val base = kmh * 2.2
        if (windDirDeg == null) return base * 0.4
        return -sin(windDirDeg * PI / 180.0) * base
    }

    /** Vertical fall speed px/s; wind makes rain slant and fall faster. */
    fun fallPxPerSec(kind: SkyWeather, windKmh: Double?): Double {
        val kmh = (windKmh ?: 0.0).coerceIn(0.0, 80.0)
        return when (kind) {
            SkyWeather.RAIN, SkyWeather.THUNDER -> 260.0 + kmh * 4.0
            SkyWeather.SNOW -> 34.0 + kmh * 1.2
            else -> 0.0
        }
    }

    private fun lerpColor(a: Int, b: Int, t: Double): Int {
        val f = t.coerceIn(0.0, 1.0)
        fun ch(shift: Int): Int {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * f).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * Gradient (top, bottom) for a sun elevation. Keyframes: deep night
     * matches the previous static background (#11172E family), horizon
     * (dawn/dusk) warms the bottom, day is a readable mid blue that
     * keeps white standby text legible. Overcast/fog grays it out.
     */
    fun gradient(elevation: Double, kind: SkyWeather): Pair<Int, Int> {
        val night = 0xFF050A1E.toInt() to 0xFF11172E.toInt()
        val horizon = 0xFF3B3F6B.toInt() to 0xFFB96A44.toInt()
        val day = 0xFF2B5EA7.toInt() to 0xFF6FA8CF.toInt()
        var g = when {
            elevation <= -0.25 -> night
            elevation < 0.0 -> {
                val t = (elevation + 0.25) / 0.25
                lerpColor(night.first, horizon.first, t) to lerpColor(night.second, horizon.second, t)
            }
            elevation < 0.45 -> {
                val t = elevation / 0.45
                lerpColor(horizon.first, day.first, t) to lerpColor(horizon.second, day.second, t)
            }
            else -> day
        }
        val gray = when (kind) {
            SkyWeather.CLOUD -> 0.35
            SkyWeather.FOG -> 0.55
            SkyWeather.RAIN, SkyWeather.THUNDER -> 0.45
            SkyWeather.SNOW -> 0.25
            SkyWeather.CLEAR -> 0.0
        }
        if (gray > 0.0 && elevation > -0.25) {
            val grayTop = 0xFF3A4356.toInt()
            val grayBottom = 0xFF6B7686.toInt()
            g = lerpColor(g.first, grayTop, gray) to lerpColor(g.second, grayBottom, gray)
        }
        return g
    }
}

internal class SkyBackgroundView(context: Context) : View(context) {
    private var weather: Weather.Now? = null
    private var dimLevel = 0
    private var skyEnabled = true
    private var lastFrameMs = 0L
    private var phaseSec = 0.0

    // Normalized particle seeds (x, y, size/speed jitter), fixed count.
    private val seeds = Array(90) { floatArrayOf(Random.nextFloat(), Random.nextFloat(), 0.6f + Random.nextFloat() * 0.8f) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init { isClickable = false }

    fun setWeather(now: Weather.Now?) {
        weather = now
        invalidate()
    }

    /** 0 bright, 1 auto-dim, 2 manual night (see LightDimPolicy). */
    fun setDimLevel(level: Int) {
        if (dimLevel != level) {
            dimLevel = level
            invalidate()
        }
    }

    fun setSkyEnabled(enabled: Boolean) {
        skyEnabled = enabled
        visibility = if (enabled) VISIBLE else GONE
        invalidate()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!skyEnabled || width == 0 || height == 0) return
        val nowMs = System.currentTimeMillis()
        val dt = if (lastFrameMs == 0L) 0.05 else ((nowMs - lastFrameMs) / 1000.0).coerceIn(0.0, 0.25)
        lastFrameMs = nowMs
        if (dimLevel < 2) phaseSec += dt

        val w = width.toFloat()
        val h = height.toFloat()
        val scale = w / 480f
        val tokyo = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Tokyo"))
        val minutes = tokyo.hour * 60 + tokyo.minute
        val now = weather
        // Ignore stale sun times (cache is 30 min, but a place change or
        // long offline stretch can leave old values behind).
        val fresh = now != null && now.sunriseMs != null &&
            abs(nowMs - now.sunriseMs) < 36 * 3_600_000L
        val sunrise = if (fresh) now?.sunriseMs else null
        val sunset = if (fresh) now?.sunsetMs else null
        val elevation = SkyPolicy.sunElevation(nowMs, sunrise, sunset, minutes)
        val kind = SkyPolicy.weatherKind(now?.code)
        val (top, bottom) = SkyPolicy.gradient(elevation, kind)

        paint.shader = LinearGradient(0f, 0f, 0f, h, top, bottom, Shader.TileMode.CLAMP)
        paint.alpha = 255
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        val dimAlpha = when (dimLevel) { 2 -> 0.35f; 1 -> 0.65f; else -> 1f }
        drawSunMoon(canvas, w, h, elevation,
            SkyPolicy.sunProgress(nowMs, sunrise, sunset, minutes), kind, dimAlpha)
        drawParticles(canvas, w, h, scale, kind, now, elevation, dimAlpha)

        // Manual night: one static frame. Auto-dim: slow refresh.
        // Otherwise ~20 fps, only while actually shown.
        if (isShown && windowVisibility == VISIBLE && dimLevel < 2) {
            postInvalidateDelayed(if (dimLevel == 1) 120L else 50L)
        }
    }

    private fun drawSunMoon(
        canvas: Canvas, w: Float, h: Float, elevation: Double,
        progress: Double?, kind: SkyWeather, dimAlpha: Float,
    ) {
        if (kind == SkyWeather.RAIN || kind == SkyWeather.THUNDER || kind == SkyWeather.FOG) return
        if (progress != null) {
            // Sun arcs left→right; low near sunrise/sunset, warm color.
            val x = (0.12 + 0.76 * progress).toFloat() * w
            val y = (0.62 - 0.42 * sin(PI * progress)).toFloat() * h
            val warm = 1.0 - elevation.coerceIn(0.0, 1.0)
            paint.color = if (warm > 0.55) 0xFFFFB066.toInt() else 0xFFFFE9A8.toInt()
            paint.alpha = (200 * dimAlpha).toInt()
            canvas.drawCircle(x, y, w * 0.045f, paint)
            paint.alpha = (60 * dimAlpha).toInt()
            canvas.drawCircle(x, y, w * 0.085f, paint)
        } else if (elevation < -0.05 && kind == SkyWeather.CLEAR) {
            paint.color = 0xFFF2F0DC.toInt()
            paint.alpha = (190 * dimAlpha).toInt()
            canvas.drawCircle(w * 0.78f, h * 0.20f, w * 0.035f, paint)
            // Crescent shadow in the night-top color.
            paint.color = SkyPolicy.gradient(elevation, kind).first
            paint.alpha = 255
            canvas.drawCircle(w * 0.795f, h * 0.185f, w * 0.032f, paint)
        }
    }

    private fun drawParticles(
        canvas: Canvas, w: Float, h: Float, scale: Float,
        kind: SkyWeather, now: Weather.Now?, elevation: Double, dimAlpha: Float,
    ) {
        val count = SkyPolicy.particleCount(kind, now?.code)
        val drift = SkyPolicy.windDriftPxPerSec(now?.windKmh, now?.windDirDeg) * scale
        val fall = SkyPolicy.fallPxPerSec(kind, now?.windKmh) * scale
        when (kind) {
            SkyWeather.RAIN, SkyWeather.THUNDER -> {
                paint.color = 0xFFCFE6FF.toInt()
                paint.strokeWidth = 2f * scale
                val slant = (drift * 0.09).toFloat()
                for (i in 0 until count) {
                    val s = seeds[i]
                    val speed = fall * s[2]
                    val y = ((s[1] * h + phaseSec * speed) % (h + 40 * scale)).toFloat() - 20 * scale
                    val x = wrap(s[0] * w + (phaseSec * drift * s[2]).toFloat(), w)
                    paint.alpha = (130 * dimAlpha).toInt()
                    canvas.drawLine(x, y, x - slant, y + 16 * scale * s[2], paint)
                }
                if (kind == SkyWeather.THUNDER && dimLevel == 0) {
                    // Brief, rare flash; never while dimmed.
                    val cycle = phaseSec % 9.0
                    if (cycle < 0.12) {
                        paint.color = 0xFFFFFFFF.toInt()
                        paint.alpha = 46
                        canvas.drawRect(0f, 0f, w, h, paint)
                    }
                }
            }
            SkyWeather.SNOW -> {
                paint.color = 0xFFFFFFFF.toInt()
                for (i in 0 until count) {
                    val s = seeds[i]
                    val y = ((s[1] * h + phaseSec * fall * s[2]) % (h + 20 * scale)).toFloat() - 10 * scale
                    val sway = sin(phaseSec * 1.4 + i * 1.7) * 8 * scale
                    val x = wrap(s[0] * w + (phaseSec * drift * s[2]).toFloat() + sway.toFloat(), w)
                    paint.alpha = (200 * dimAlpha).toInt()
                    canvas.drawCircle(x, y, (2.2f + 2.4f * s[2]) * scale, paint)
                }
            }
            SkyWeather.CLOUD -> {
                paint.color = if (elevation < 0) 0xFF2A3350.toInt() else 0xFFFFFFFF.toInt()
                val cloudDrift = (6.0 * scale + drift * 0.55)
                for (i in 0 until count) {
                    val s = seeds[i]
                    val cx = wrap(s[0] * (w * 1.3f) + (phaseSec * cloudDrift * s[2]).toFloat(), w * 1.3f) - w * 0.15f
                    val cy = (0.08f + s[1] * 0.38f) * h
                    val r = (34f + 40f * s[2]) * scale
                    paint.alpha = ((if (elevation < 0) 120 else 84) * dimAlpha).toInt()
                    canvas.drawCircle(cx, cy, r, paint)
                    canvas.drawCircle(cx + r * 0.8f, cy + r * 0.18f, r * 0.72f, paint)
                    canvas.drawCircle(cx - r * 0.8f, cy + r * 0.22f, r * 0.64f, paint)
                }
            }
            SkyWeather.FOG -> {
                paint.color = 0xFFD8DEE8.toInt()
                for (i in 0 until count) {
                    val s = seeds[i]
                    val cy = (0.22f + i * 0.16f) * h
                    val offset = sin(phaseSec * 0.25 + i * 2.1) * 18 * scale +
                        (phaseSec * drift * 0.3).toFloat() % (w * 0.4f)
                    paint.alpha = (44 * dimAlpha).toInt()
                    canvas.drawRoundRect(-w * 0.2f + offset.toFloat(), cy - 16 * scale,
                        w * 1.2f + offset.toFloat(), cy + 16 * scale, 16 * scale, 16 * scale, paint)
                }
            }
            SkyWeather.CLEAR -> {
                if (elevation < -0.08) {
                    paint.color = 0xFFFFFFFF.toInt()
                    val starAlpha = ((-elevation - 0.08) / 0.4).coerceIn(0.0, 1.0)
                    for (i in 0 until count) {
                        val s = seeds[i]
                        val twinkle = 0.55 + 0.45 * sin(phaseSec * (1.0 + s[2]) + i * 2.3)
                        paint.alpha = (210 * starAlpha * twinkle * dimAlpha).toInt().coerceIn(0, 255)
                        canvas.drawCircle(s[0] * w, s[1] * h * 0.72f,
                            (0.9f + 1.3f * s[2]) * scale, paint)
                    }
                }
            }
        }
        paint.alpha = 255
    }

    private fun wrap(value: Float, span: Float): Float {
        val m = value % span
        return if (m < 0) m + span else m
    }
}
