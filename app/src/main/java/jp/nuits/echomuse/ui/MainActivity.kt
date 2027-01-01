package jp.nuits.echomuse.ui

import android.Manifest
import jp.nuits.echomuse.R
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.BatteryManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.service.BootLaunch
import jp.nuits.echomuse.service.BootLaunchStatus
import jp.nuits.echomuse.service.ChatAction
import jp.nuits.echomuse.service.ChatTargets
import jp.nuits.echomuse.service.AudioOutputChoice
import jp.nuits.echomuse.service.AudioOutputs
import jp.nuits.echomuse.service.InternetRadioPlayer
import jp.nuits.echomuse.service.RadioState
import jp.nuits.echomuse.service.RadioStation
import jp.nuits.echomuse.service.TuneInDirectory
import jp.nuits.muse.protocol.CommandFailure
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.service.CallPhase
import jp.nuits.echomuse.service.CommandPermissions
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseService
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.WorkStatusPolicy
import jp.nuits.echomuse.service.ErrorSeverity
import jp.nuits.echomuse.service.MediaAccessService
import jp.nuits.echomuse.service.ProfileLanguage
import jp.nuits.echomuse.service.NightClockConfig
import jp.nuits.echomuse.service.NightClockStore
import jp.nuits.echomuse.service.PresenceConfig
import jp.nuits.echomuse.service.PresenceLedPolicy
import jp.nuits.echomuse.service.PresenceRuntime
import jp.nuits.echomuse.service.PresenceState
import jp.nuits.echomuse.service.PresenceStore
import jp.nuits.echomuse.service.ScreenStage
import jp.nuits.echomuse.service.SpaceElement
import jp.nuits.echomuse.service.SpaceSettings
import jp.nuits.echomuse.service.SpaceSettingsData
import org.json.JSONObject
import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.GadgetStateStore
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import android.media.MediaMetadataRetriever
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import jp.nuits.echomuse.service.Turn
import jp.nuits.echomuse.service.WakeRoute
import jp.nuits.echomuse.service.WakeSource
import jp.nuits.echomuse.service.callTurn
import jp.nuits.echomuse.service.primaryCustomProfile



class PerimeterFrameView(context: android.content.Context) : View(context) {
    enum class SignalMode {
        OFF,
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        WARNING,
        ERROR,
        // Attention states (docs/led-notification.md), standby only.
        MUTED,
        NOTIFY_CARD,
        NOTIFY_IMPORTANT,
        NOTIFY_INFO,
        // Dim static badge after the blink window (docs/led-notification.md).
        NOTIFY_CARD_DIM,
        NOTIFY_IMPORTANT_DIM,
        NOTIFY_INFO_DIM,
        PRESENCE_DIM,
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val strokeWidthPx = dp(9f)
    private var mode: SignalMode = SignalMode.OFF
    private var dimFactor: Float = 1f
    private var countdownEnd = 0L
    private val border = Path()
    private val remainingBorder = Path()
    private val measure = PathMeasure()
    private var phaseStartMs = System.currentTimeMillis()

    fun setCountdown(seconds: Int) {
        if (seconds == 0 && countdownEnd == 0L) return
        if (seconds > 0 && countdownEnd != 0L) return
        countdownEnd = if (seconds == 0) 0L else android.os.SystemClock.uptimeMillis() + seconds * 1000L
        invalidate()
    }

    fun setSignal(newMode: SignalMode, nightDim: Boolean) {
        val changed = mode != newMode || dimFactor != (if (nightDim) 0.55f else 1f)
        mode = newMode
        dimFactor = if (nightDim) 0.55f else 1f
        if (changed) {
            phaseStartMs = System.currentTimeMillis()
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (mode == SignalMode.OFF) return

        val now = System.currentTimeMillis()
        val t = (now - phaseStartMs) / 1000.0
        val half = strokeWidthPx / 2f
        rect.set(half, half, width - half, height - half)

        val baseColor = when (mode) {
            SignalMode.OFF -> return
            SignalMode.CONNECTING -> 0xFF38BDF8.toInt()
            SignalMode.LISTENING -> 0xFF00D4FF.toInt()
            SignalMode.THINKING -> 0xFFA78BFA.toInt()
            SignalMode.SPEAKING -> 0xFF34D399.toInt()
            SignalMode.WARNING -> 0xFFF59E0B.toInt()
            SignalMode.ERROR -> 0xFFEF4444.toInt()
            SignalMode.MUTED -> 0xFFEF4444.toInt()
            SignalMode.NOTIFY_CARD -> 0xFFF59E0B.toInt()
            SignalMode.NOTIFY_IMPORTANT -> 0xFFEF4444.toInt()
            SignalMode.NOTIFY_INFO -> 0xFF38BDF8.toInt()
            SignalMode.NOTIFY_CARD_DIM -> 0xFFF59E0B.toInt()
            SignalMode.NOTIFY_IMPORTANT_DIM -> 0xFFEF4444.toInt()
            SignalMode.NOTIFY_INFO_DIM -> 0xFF38BDF8.toInt()
            SignalMode.PRESENCE_DIM -> 0xFF9AF4E3.toInt()
        }

        val pulse = when (mode) {
            SignalMode.CONNECTING -> (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 2 * PI / 1.4))).toFloat()
            SignalMode.SPEAKING -> (0.65 + 0.35 * (0.5 + 0.5 * sin(t * 2 * PI / 0.9))).toFloat()
            SignalMode.THINKING -> 0.55f
            // Mute keeps the stock LED meaning: steady, dimmer than alerts.
            SignalMode.MUTED -> 0.55f
            // Approval card: double-blink every 2 s (on-off-on, then pause).
            SignalMode.NOTIFY_CARD -> {
                // Double-blink with soft edges (screen ring can fade;
                // the physical GPIO LED is binary, docs/led-notification.md).
                val c = t % 2.0
                fun bump(center: Double): Float {
                    val d = kotlin.math.abs(c - center)
                    return when {
                        d < 0.11 -> 1f
                        d < 0.24 -> (1.0 - (d - 0.11) / 0.13 * 0.92).toFloat()
                        else -> 0.08f
                    }
                }
                maxOf(bump(0.11), bump(0.55))
            }
            // Important: slow 1.6 s blink, sine-faded.
            SignalMode.NOTIFY_IMPORTANT ->
                (0.08 + 0.92 * (0.5 + 0.5 * sin(t * 2 * PI / 1.6 - PI / 2))).toFloat()
            SignalMode.NOTIFY_INFO ->
                (0.35 + 0.65 * (0.5 + 0.5 * sin(t * 2 * PI / 2.4))).toFloat()
            // Dim static badge: steady, faint, no animation loop.
            SignalMode.NOTIFY_CARD_DIM,
            SignalMode.NOTIFY_IMPORTANT_DIM,
            SignalMode.NOTIFY_INFO_DIM -> 0.18f
            SignalMode.PRESENCE_DIM -> 0.12f
            else -> 0.95f
        }
        val nightScale = if (dimFactor < 1f &&
            (mode == SignalMode.NOTIFY_CARD_DIM || mode == SignalMode.NOTIFY_IMPORTANT_DIM ||
                mode == SignalMode.NOTIFY_INFO_DIM || mode == SignalMode.PRESENCE_DIM)
        ) 0.6f else 1f
        val alpha = (255 * pulse * dimFactor * nightScale).toInt().coerceIn(8, 255)
        strokePaint.strokeWidth = strokeWidthPx
        strokePaint.color = (baseColor and 0x00FFFFFF) or (alpha shl 24)
        if (countdownEnd != 0L && mode == SignalMode.LISTENING) {
            val fraction = ((countdownEnd - android.os.SystemClock.uptimeMillis()) / 5000f).coerceIn(0f, 1f)
            border.rewind()
            if (kotlin.math.abs(width - height) < width / 5) {
                // Round panel: the countdown ring follows the circle, not a rounded rect.
                border.addCircle(width / 2f, height / 2f, minOf(width, height) / 2f - half, Path.Direction.CW)
            } else {
                border.addRoundRect(rect, dp(10f), dp(10f), Path.Direction.CW)
            }
            measure.setPath(border, true)
            remainingBorder.rewind()
            measure.getSegment(0f, measure.length * fraction, remainingBorder, true)
            strokePaint.color = 0x40FFD38A
            canvas.drawPath(border, strokePaint)
            strokePaint.color = 0xFFFFD38A.toInt()
            canvas.drawPath(remainingBorder, strokePaint)
            if (fraction > 0f) postInvalidateDelayed(33L)
            return
        }
        if (kotlin.math.abs(width - height) < width / 5) {
            // Round panel (e.g. Echo Spot 480x480): signal ring follows the circle.
            canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 2f - half, strokePaint)
        } else {
            canvas.drawRoundRect(rect, dp(10f), dp(10f), strokePaint)
        }

        if (mode == SignalMode.THINKING) {
            val cycle = ((t % 1.2) / 1.2).toFloat()
            val pos = if (cycle < 0.5f) cycle * 2f else (1f - cycle) * 2f
            sweepPaint.color = (0xFFC4B5FD.toInt() and 0x00FFFFFF) or ((240 * dimFactor).toInt() shl 24)
            if (kotlin.math.abs(width - height) < width / 5) {
                // Round panel: sweep an arc along the ring instead of a straight
                // top band, which would fall mostly outside the circle.
                strokePaint.color = sweepPaint.color
                val arcRect = RectF(half, half, width - half, height - half)
                canvas.drawArc(arcRect, -90f + pos * 300f, 60f, false, strokePaint)
            } else {
                val bandW = width * 0.28f
                val left = pos * (width - bandW)
                canvas.drawRoundRect(left, 0f, left + bandW, strokeWidthPx * 1.15f, dp(4f), dp(4f), sweepPaint)
            }
        }

        if (mode == SignalMode.CONNECTING || mode == SignalMode.THINKING || mode == SignalMode.SPEAKING ||
            mode == SignalMode.NOTIFY_CARD || mode == SignalMode.NOTIFY_IMPORTANT ||
            mode == SignalMode.NOTIFY_INFO
        ) {
            postInvalidateDelayed(33L)
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}

class StageVisualizerView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase: CallPhase = CallPhase.LISTENING
    private var smoothedLevel = 0.15f

    fun updateState(callPhase: CallPhase, micRms: Int) {
        phase = callPhase
        val norm = (micRms / 1800f).coerceIn(0.08f, 1.0f)
        smoothedLevel = smoothedLevel * 0.55f + norm * 0.45f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val t = System.currentTimeMillis() / 1000.0

        when (phase) {
            CallPhase.LISTENING -> {
                paint.color = Color.WHITE
                val barW = dp(9f)
                val gap = dp(9f)
                val maxH = dp(112f).coerceAtMost(height * 0.78f)
                val minH = dp(22f)
                val weights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.82f, 0.52f)
                val totalW = weights.size * barW + (weights.size - 1) * gap
                var x = cx - totalW / 2f
                for (i in weights.indices) {
                    val wave = (0.85 + 0.15 * sin(t * 7.0 + i * 0.9)).toFloat()
                    val h = (minH + (maxH - minH) * smoothedLevel * weights[i] * wave).coerceIn(minH, maxH)
                    canvas.drawRoundRect(x, cy - h / 2f, x + barW, cy + h / 2f, barW / 2f, barW / 2f, paint)
                    x += barW + gap
                }
                postInvalidateDelayed(40L)
            }
            CallPhase.THINKING -> {
                val r = dp(12f)
                val gap = dp(34f)
                for (i in -1..1) {
                    val pulse = (0.35 + 0.65 * (0.5 + 0.5 * sin(t * 5.0 - i * 0.85))).toFloat()
                    val alpha = (255 * pulse).toInt().coerceIn(60, 255)
                    paint.color = (0xFFA78BFA.toInt() and 0x00FFFFFF) or (alpha shl 24)
                    val radius = r * (0.8f + 0.3f * pulse)
                    canvas.drawCircle(cx + i * gap, cy, radius, paint)
                }
                postInvalidateDelayed(40L)
            }
            else -> {
                val r = dp(24f)
                val pulse = (0.45 + 0.55 * (0.5 + 0.5 * sin(t * 4.0))).toFloat()
                paint.color = (0xFF38BDF8.toInt() and 0x00FFFFFF) or ((220 * pulse).toInt() shl 24)
                canvas.drawCircle(cx, cy, r * (0.85f + 0.2f * pulse), paint)
                postInvalidateDelayed(40L)
            }
        }
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}


/**
 * Curved scrollbar hugging the right rim of the round panel, like the
 * stock Echo settings. Draws a faint arc track and a mint thumb whose
 * length/position mirror the scroll viewport; purely an indicator
 * (touch goes to the ScrollView underneath).
 */
class ArcScrollbarView(context: Context) : View(context) {
    var scrollFraction: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }
    var viewportFraction: Float = 1f
        set(value) { field = value.coerceIn(0.05f, 1f); invalidate() }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        color = 0x33FFFFFF
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        color = 0xCC9AF4E3.toInt()
    }
    private val arcRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f - 13f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        // Right rim: -58..58 degrees around the 3 o'clock direction.
        val start = -58f
        val sweep = 116f
        canvas.drawArc(arcRect, start, sweep, false, trackPaint)
        val thumbSweep = maxOf(18f, sweep * viewportFraction)
        val thumbStart = start + (sweep - thumbSweep) * scrollFraction
        canvas.drawArc(arcRect, thumbStart, thumbSweep, false, thumbPaint)
    }
}

class MainActivity : Activity() {
    private val uiExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("EchoMuse", "Unhandled UI coroutine exception", throwable)
    }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + uiExceptionHandler)
    private var clockJob: Job? = null

    private lateinit var rootFrame: FrameLayout
    private var commandBanner: TextView? = null
    private lateinit var perimeterView: PerimeterFrameView
    private lateinit var voiceFlow: VoiceFlow
    private lateinit var dimScrimView: View

    private lateinit var standbyContainer: FrameLayout
    private lateinit var suspendedPanel: FrameLayout
    private lateinit var callContainer: FrameLayout
    private lateinit var setupContainer: FrameLayout
    private lateinit var settingsOverlay: FrameLayout
    private lateinit var notifyCardPanel: FrameLayout
    private var notifyCardTitle: TextView? = null
    private var notifyCardBody: TextView? = null
    private var notifyCardButtons: android.widget.LinearLayout? = null
    private var notifyCardRenderedKey: String? = null
    private lateinit var weatherPanel: FrameLayout
    private lateinit var pagePanel: FrameLayout
    private lateinit var radioPanel: FrameLayout
    private var radioStatusView: TextView? = null
    private var radioOutputView: TextView? = null
    private var radioStationList: LinearLayout? = null
    private var radioPlayer: InternetRadioPlayer? = null
    private var radioStationsLoaded = false
    private var audioOutputStatusLabel: TextView? = null
    private var audioOutputButtons: Map<AudioOutputChoice, TextView> = emptyMap()
    private var pageTitleView: TextView? = null
    private var pageBodyView: TextView? = null
    private var pageIndicatorView: TextView? = null
    // Space settings (docs/space-settings-sync.md): standby element views by
    // Space element id, their captured default geometry, and swipe state.
    private val spaceElementViews = mutableMapOf<String, View>()
    private val spaceElementTextViews = mutableMapOf<String, TextView>()
    private data class ElementDefault(
        val parentOffsetX: Int, val parentOffsetY: Int,
        val x: Int, val y: Int, val w: Int, val h: Int,
        val textSizePx: Float, val alpha: Float, val typeface: Typeface?,
    )
    private val spaceElementDefaults = mutableMapOf<String, ElementDefault>()
    private var alarmBadgeView: TextView? = null
    private var spaceStatusLabel: TextView? = null
    private var cameraStatusLabel: TextView? = null
    private var currentSpace: SpaceSettingsData? = null
    private var lastAppliedSpaceRevision = Long.MIN_VALUE
    private var lastBuiltSettingsRevision = Long.MIN_VALUE
    /** -1 = clock page; otherwise index into the enabled swipe pages. */
    private var currentPageIndex = -1
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeTracking = false
    private var swipeConsumed = false

    private lateinit var micState: TextView
    private lateinit var talk: TextView
    private lateinit var walk: StandbyMotion
    private lateinit var clockTextView: TextView
    private lateinit var dateTextView: TextView
    private var weekdayTextView: TextView? = null
    private var weatherIconView: TextView? = null
    private var weatherDetailView: TextView? = null
    // Animated sky background (sunrise/sunset gradient + weather
    // particles); the lake image remains as the toggle-off fallback.
    private var skyBackgroundView: SkyBackgroundView? = null
    private var standbyLakeView: ImageView? = null
    private var skySwitch: android.widget.Switch? = null
    private var presenceSwitch: android.widget.Switch? = null
    private var presenceStatusLabel: TextView? = null
    private var presenceIndicatorView: TextView? = null
    private var presenceConfig: PresenceConfig = PresenceConfig()
    private lateinit var pinnedNoticeView: TextView
    private lateinit var standbyNightBtn: TextView
    private lateinit var standbyProfileBtn: TextView
    private lateinit var standbyPrimaryCard: FrameLayout
    private lateinit var standbyAvatarImage: ImageView
    private lateinit var standbyAvatarVideo: TextureView
    private lateinit var standbyPrimaryTitle: TextView

    private lateinit var callHeaderText: TextView
    private lateinit var callLiveVideoView: TextureView
    private lateinit var callLiveVideoCover: View
    private lateinit var callAvatarImage: ImageView
    private lateinit var stageVisualizer: StageVisualizerView
    private lateinit var captionScrollView: ScrollView
    private lateinit var captionTextView: TextView
    private lateinit var jumpLatestBtn: TextView
    private lateinit var bargeInBtn: TextView
    private lateinit var hangupBtn: TextView
    private lateinit var callName: TextView
    private lateinit var callMode: TextView

    private var loadedStillKey: String? = null
    private var loadedStillBitmap: Bitmap? = null
    private var faceJob: Job? = null
    private lateinit var callAvatarVideo: TextureView
    private var clipPlayer: MediaPlayer? = null
    private var clipTarget: TextureView? = null
    private var playingClip: File? = null
    private var playingAssets: AvatarAssets? = null
    private var resumed = false
    private var callLiveSurface: Surface? = null
    private var lastLiveVideoW: Int = 0
    private var lastLiveVideoH: Int = 0

    private lateinit var setupStepHeader: TextView
    private lateinit var setupCloseBtn: TextView
    private lateinit var setupTitle: TextView
    private lateinit var setupStatus: TextView
    private lateinit var setupPrimaryBtn: TextView
    private lateinit var setupSecondaryBtn: TextView
    private lateinit var setupHelpTitle: TextView
    private lateinit var setupHelp: TextView

    private var luxLabel: TextView? = null
    private var updateStatus: TextView? = null
    private var updateButton: TextView? = null
    private var updateChannelButton: TextView? = null
    private var bootButton: TextView? = null
    private var pendingRelease: AppUpdater.Release? = null
    private var updateBusy = false
    private var lightSensorManager: SensorManager? = null
    private var lightSensor: Sensor? = null
    private var smoothedLux: Float? = null
    private var lastRawLux: Float? = null
    private var autoDimEnabled = false
    private var autoDimPendingSinceMs: Long? = null
    // TYPE_LIGHT is on-change: a constant reading may never deliver a
    // second event, so a pending sustain is completed by this timer
    // re-evaluating with the last smoothed lux (see LightDimPolicy).
    private var autoDimTimerJob: Job? = null
    // Daytime override: tapping the sun suppresses auto-dim until this
    // elapsed-realtime deadline (LightDimPolicy.SUPPRESS_MS), so the
    // button actually brightens instead of falling back to auto-dim.
    private var autoDimSuppressUntilMs: Long? = null
    private var autoDimSuppressJob: Job? = null
    private var nightClockConfig: NightClockConfig = NightClockConfig()
    private var lastNightScheduleMinute = -1
    private fun refreshNightClockConfig() {
        nightClockConfig = NightClockStore.effective(this, currentSpace?.nightClock)
        lastAppliedDimLevel = null
        evaluateAutoDim(fromTimer = false)
    }
    private fun nightScheduleActive(): Boolean {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
        return LightDimPolicy.scheduleActive(
            nightClockConfig,
            cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE),
        )
    }
    private val lightListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_LIGHT || event.values.isEmpty()) return
            val lux = event.values[0]
            if (lux.isNaN() || lux < 0f) return
            lastRawLux = lux
            smoothedLux = LightDimPolicy.smooth(smoothedLux, lux)
            PresenceRuntime.onLux(lux, SystemClock.elapsedRealtime())
            updateLuxLabel()
            evaluateAutoDim(fromTimer = false)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun autoDimSuppressed(nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        LightDimPolicy.isSuppressed(autoDimSuppressUntilMs, nowMs)

    /**
     * Re-run the auto-dim policy with the last readings and (re)schedule
     * the timer re-check the policy asks for. Called on every sensor
     * event and by the timer itself, so constant darkness/brightness
     * still flips auto-dim after the sustain with no further events.
     */
    private fun evaluateAutoDim(fromTimer: Boolean) {
        val raw = lastRawLux ?: return
        var smoothed = smoothedLux ?: return
        if (fromTimer && LightDimPolicy.needsSmoothingRecheck(autoDimEnabled, raw, smoothed, nightClockConfig)) {
            // No new event arrived to finish smoothing toward the raw
            // reading; take one step per timer re-check.
            smoothed = LightDimPolicy.smooth(smoothed, raw)
            smoothedLux = smoothed
            updateLuxLabel()
        }
        val now = SystemClock.elapsedRealtime()
        // A bright room ends a daytime override early, so darkening
        // again afterwards auto-dims normally.
        if (autoDimSuppressed(now) && smoothed >= nightClockConfig.exitLux) {
            clearAutoDimSuppression()
        }
        val result = LightDimPolicy.decide(autoDimEnabled, smoothed, now, autoDimPendingSinceMs, nightClockConfig)
        autoDimPendingSinceMs = result.pendingSinceMs
        val changed = (result.dim && nightScheduleActive()) != autoDimEnabled
        autoDimEnabled = result.dim && nightScheduleActive()
        autoDimTimerJob?.cancel()
        autoDimTimerJob = null
        var delayMs = LightDimPolicy.recheckDelayMs(result, raw, smoothed, now, nightClockConfig)
        if (delayMs == null && autoDimSuppressed(now) &&
            raw >= nightClockConfig.exitLux && smoothed < nightClockConfig.exitLux
        ) {
            // Suppressed but the room turned bright: keep smoothing on
            // the timer so the override can end without another event.
            delayMs = LightDimPolicy.SMOOTHING_RECHECK_MS
        }
        if (delayMs != null) {
            autoDimTimerJob = uiScope.launch {
                delay(delayMs)
                evaluateAutoDim(fromTimer = true)
            }
        }
        updateLuxLabel()
        if (changed && ::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
    }

    /** Start/refresh the daytime override suppressing auto-dim. */
    private fun suppressAutoDim() {
        // Already bright: auto-dim is off/exiting anyway; don't suppress
        // a darkening that happens later.
        val smoothed = smoothedLux
        if (smoothed != null && smoothed >= nightClockConfig.exitLux) return
        autoDimSuppressUntilMs = SystemClock.elapsedRealtime() + nightClockConfig.suppressMs
        autoDimSuppressJob?.cancel()
        autoDimSuppressJob = uiScope.launch {
            delay(nightClockConfig.suppressMs)
            autoDimSuppressUntilMs = null
            autoDimSuppressJob = null
            // Still dark with no new sensor event: auto-dim re-engages.
            if (::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
        }
        if (::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
    }

    private fun clearAutoDimSuppression() {
        if (autoDimSuppressUntilMs == null) return
        autoDimSuppressUntilMs = null
        autoDimSuppressJob?.cancel()
        autoDimSuppressJob = null
        if (::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
    }

    /**
     * Sun/moon button. The icon shows the effective state: sun whenever
     * the screen is dimmed (manual night or auto-dim), moon when bright.
     * Tapping sun brightens for real — manual night off plus a daytime
     * override suppressing auto-dim — instead of falling back to the
     * milder auto-dim level. Tapping moon is manual night and clears
     * any override.
     */
    private fun onNightButton() {
        val st = EchoMuseRuntime.state.value
        when {
            st.nightDimEnabled -> {
                EchoMuseRuntime.toggleNightDim()
                suppressAutoDim()
            }
            autoDimEnabled && !autoDimSuppressed() -> suppressAutoDim()
            else -> {
                clearAutoDimSuppression()
                EchoMuseRuntime.toggleNightDim()
            }
        }
        if (::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
    }

    /** Open/close settings and re-render so auto-dim exemption applies. */
    private fun setSettingsVisible(visible: Boolean) {
        if (!::settingsOverlay.isInitialized) return
        settingsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
    }

    private lateinit var tokenStatus: TextView
    private lateinit var pairStatus: TextView
    private lateinit var profileStatus: TextView
    private lateinit var profileSwitchButton: TextView
    private lateinit var wakeSwitch: android.widget.Switch
    private lateinit var micMuteSwitch: android.widget.Switch
    private lateinit var chatButton: TextView
    private lateinit var chatLabel: TextView
    private var chatDialog: AlertDialog? = null
    private lateinit var modeButtons: List<TextView>
    private lateinit var languageButtons: Map<String, TextView>
    private var languageTitle: TextView? = null
    private var lastRenderedProfile: String? = null
    private lateinit var sensitivityButtons: Map<Int, TextView>
    private var customWakeStatus: TextView? = null
    private lateinit var customWakeButtons: List<TextView>
    private var wakeRouteButtons: Map<WakeSource, TextView> = emptyMap()
    private lateinit var callLimitButtons: Map<Int, TextView>
    private var userScrolledUp = false
    private var lastAutoScrollResetJob: Job? = null
    private var lastRenderedTranscript = ""


    companion object {
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
        private const val REQ_PERMISSIONS = 2001
        private const val REQ_CAMERA = 2002
    }

    override fun attachBaseContext(newBase: Context) {
        // Language is user-selectable in settings and stored per account
        // profile (A/B; legacy global value as fallback — see
        // ProfileLanguage). Japanese is the default and forces ja-JP so
        // Han-unified kanji use Japanese glyph forms instead of Chinese
        // variants when the device locale is not Japanese (e.g. rook
        // LineageOS defaulting to en-US).
        val lang = ProfileLanguage.current(newBase)
        val locale = if (lang == "en") Locale.US else Locale.JAPAN
        Locale.setDefault(locale)
        val config = Configuration(newBase.resources.configuration)
        config.setLocale(locale)
        config.setLocales(android.os.LocaleList(locale))
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureScreenUnlockedAndAwake()

        EchoMuseRuntime.initialize(this)
        presenceConfig = PresenceStore.load(this)
        PresenceRuntime.configure(presenceConfig)
        EchoMuseService.start(this)

        buildLayout()
        applyImmersiveFullscreen()
        window.decorView.post { applyImmersiveFullscreen() }
        requestRuntimePermissionsIfNeeded()

        uiScope.launch {
            EchoMuseRuntime.state.collect { st ->
                renderState(st)
            }
        }
        // Space settings pushed by the paired Muse re-render in place,
        // without an activity restart.
        uiScope.launch {
            SpaceSettings.changes.collect {
                if (::rootFrame.isInitialized) {
                    // A Space language change (stored for the active
                    // profile) recreates like the local language row does.
                    val lang = ProfileLanguage.current(this@MainActivity)
                    if (lang != Locale.getDefault().language) {
                        recreate()
                        return@collect
                    }
                    applySpaceSettings()
                    renderState(EchoMuseRuntime.state.value)
                    // A Space revision may have seeded the weather place.
                    lastWeatherMinute = -1
                    refreshWeather()
                }
            }
        }
        // Quiet update check shortly after launch; failures are silent and
        // never block normal operation. Installing stays a manual action.
        uiScope.launch {
            delay(20_000L)
            checkForUpdate(manual = false)
        }
        clockJob = uiScope.launch {
            while (isActive) {
                updateClockText()
                if (nightClockConfig.scheduleEnabled) {
                    val cal = java.util.Calendar.getInstance(
                        java.util.TimeZone.getTimeZone("Asia/Tokyo"))
                    val minute = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 +
                        cal.get(java.util.Calendar.MINUTE)
                    if (minute != lastNightScheduleMinute) {
                        lastNightScheduleMinute = minute
                        evaluateAutoDim(fromTimer = false)
                        if (::rootFrame.isInitialized) {
                            renderState(EchoMuseRuntime.state.value)
                        }
                    }
                }
                // Watchdog: TYPE_LIGHT is on-change and a sustain timer can
                // be lost across pause/resume or a Space recreate. Re-run
                // the policy once a second from the last reading so a
                // constant 0-4 lux room always completes the sustain and
                // a daytime override always expires on standby.
                if (resumed && lastRawLux != null) evaluateAutoDim(fromTimer = true)
                walk.tick(!isRound && standbyContainer.isShown && hasWindowFocus() && settingsOverlay.visibility != View.VISIBLE,
                    EchoMuseRuntime.state.value.nightDimEnabled)
                delay(1000L)
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        ensureScreenUnlockedAndAwake()
        applyImmersiveFullscreen()
    }

    private fun ensureScreenUnlockedAndAwake() {
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // Top hardware button: on rook it is KEY_POWER and never reaches the
    // app. If the user remaps scancode 116 in the keylayout to MUTE (or F1
    // if the system swallows MUTE), the press lands here and toggles the
    // software mic mute. See docs/mic-mute-top-button.md.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MUTE || event.keyCode == KeyEvent.KEYCODE_F1) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val muted = EchoMuseRuntime.toggleSoftwareMicMuted()
                Toast.makeText(this, getString(if (muted) R.string.toast_mic_muted else R.string.toast_mic_unmuted), Toast.LENGTH_SHORT).show()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        registerLightSensor()
        updateBootButton()
        renderState(EchoMuseRuntime.state.value)
        applyImmersiveFullscreen()
        EchoMuseRuntime.refreshPermissions()
        val permissions = EchoMuseRuntime.commandPermissions
        permissions.openSettings = ::openCommandSettings
        val command = permissions.takeOnReturn() ?: return
        uiScope.launch {
            val message = withContext(Dispatchers.IO) {
                command.retry(SystemClock.elapsedRealtime(), this@MainActivity) { name, params, owner ->
                    EchoMuseRuntime.executeDeviceCommand(name, params, owner)
                }
            }
            showCommandResult(message)
        }
    }

    private fun openCommandSettings(command: CommandPermissions.Pending): Boolean {
        val intent = if (command.brightness) {
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    ComponentName(this, MediaAccessService::class.java).flattenToString(),
                )
            } else {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
        }
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun showCommandResult(message: String) {
        commandBanner?.let { rootFrame.removeView(it) }
        val banner = label(message, 23, true).apply {
            setTextColor(ink)
            background = roundedBg(mint, 25f)
            setPadding(24, 12, 24, 12)
            maxWidth = r(864, 300)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        commandBanner = banner
        val layout = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        layout.bottomMargin = r(32, 84)
        rootFrame.addView(banner, layout)
        banner.postDelayed({
            if (commandBanner === banner) {
                rootFrame.removeView(banner)
                commandBanner = null
            }
        }, 5_000L)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyImmersiveFullscreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::voiceFlow.isInitialized && voiceFlow.isOpen) {
            voiceFlow.close()
            return
        }
        if (::settingsOverlay.isInitialized && settingsOverlay.visibility == View.VISIBLE) {
            setSettingsVisible(false)
            return
        }
        if (currentPageIndex >= 0) {
            showPage(-1)
            return
        }
        val st = EchoMuseRuntime.state.value
        when (st.effectiveStage) {
            ScreenStage.CALL -> {
                EchoMuseRuntime.hangupCall("back_button")
                return
            }
            ScreenStage.SETUP -> {
                if (st.setupOverrideStep != null && st.hasSdkToken && st.isPaired) {
                    EchoMuseRuntime.openSetupStep(null)
                    return
                }
            }
            ScreenStage.STANDBY -> {
                // Ignore Back on STANDBY so the resident display never leaves the screen.
                return
            }
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onPause() {
        unregisterLightSensor()
        EchoMuseRuntime.commandPermissions.openSettings = null
        resumed = false
        if (::voiceFlow.isInitialized) voiceFlow.close()
        super.onPause()
        walk.stop()
        releaseClip()
    }

    override fun onDestroy() {
        radioPlayer?.stop()
        releaseClip()
        EchoMuseRuntime.attachVideoSurface(null)
        callLiveSurface?.release()
        callLiveSurface = null
        clockJob?.cancel()
        autoDimTimerJob?.cancel()
        autoDimSuppressJob?.cancel()
        chatDialog?.dismiss()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            // Android 9-10 (Fire OS 7) has no WindowInsetsController
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val required = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        val needed = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            EchoMuseRuntime.refreshPermissions()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        EchoMuseRuntime.refreshPermissions()
    }

    // Ambient light (TI OPT3001 via MTK alsps on rook). Round panel only, so
    // the wide layout/behaviour is unchanged. Absent or unreadable sensor
    // simply disables auto-dim and the settings readout says so.
    private fun registerLightSensor() {
        if (!isRound) return
        try {
            val manager = getSystemService(SensorManager::class.java) ?: return
            val sensor = manager.getDefaultSensor(Sensor.TYPE_LIGHT)
            lightSensorManager = manager
            lightSensor = sensor
            if (sensor == null) {
                autoDimEnabled = false
                autoDimPendingSinceMs = null
                updateLuxLabel()
                return
            }
            manager.registerListener(lightListener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            // A constant reading may not re-deliver on re-register;
            // re-evaluate with the last readings so a pending sustain
            // still completes on the timer after a pause/resume.
            if (lastRawLux != null) evaluateAutoDim(fromTimer = false)
        } catch (_: Exception) {
            lightSensor = null
            autoDimEnabled = false
            autoDimPendingSinceMs = null
            updateLuxLabel()
        }
    }

    private fun unregisterLightSensor() {
        // Stop the sustain re-check timer with the sensor; the pending
        // state is kept and re-evaluated (and re-timered) on re-register.
        // The daytime-override expiry keeps running so it cannot stick.
        autoDimTimerJob?.cancel()
        autoDimTimerJob = null
        try {
            lightSensorManager?.unregisterListener(lightListener)
        } catch (_: Exception) {
        }
    }

    private fun updateLuxLabel() {
        val label = luxLabel ?: return
        val text = when {
            lightSensor == null && smoothedLux == null -> getString(R.string.settings_light_none)
            smoothedLux == null -> getString(R.string.settings_light_waiting)
            else -> getString(R.string.settings_light_lux, smoothedLux ?: 0f) +
                " · " + getString(
                    when {
                        !nightClockConfig.enabled -> R.string.settings_light_dim_off
                        autoDimSuppressed() -> R.string.settings_light_dim_suppressed
                        autoDimEnabled -> R.string.settings_light_dim_on
                        autoDimPendingSinceMs != null -> R.string.settings_light_dim_pending
                        else -> R.string.settings_light_dim_ready
                    },
                )
        }
        if (label.text.toString() != text) label.text = text
    }

    /** Highlight the stored audio-output choice and show which outputs /
     * inputs Android currently sees (3.5mm jack, Bluetooth A2DP out,
     * Bluetooth input/sink). Called from render, not from sensor events. */
    private fun refreshAudioOutputRow() {
        if (audioOutputButtons.isEmpty() && audioOutputStatusLabel == null) return
        val snap = AudioOutputs.snapshot(this)
        audioOutputButtons.forEach { (choice, button) ->
            button.selectOption(choice == snap.choice)
        }
        fun mark(ok: Boolean) = getString(
            if (ok) R.string.audio_connected else R.string.audio_not_connected,
        )
        audioOutputStatusLabel?.text = getString(
            R.string.audio_output_status,
            mark(snap.wiredAvailable), mark(snap.bluetoothAvailable),
            mark(snap.bluetoothInputAvailable),
        )
    }

    private fun buildLayout() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(0xFF11172E.toInt())
        }
        standbyContainer = buildStandbyLayout()
        weatherPanel = buildWeatherLayout()
        pagePanel = buildPageLayout()
        radioPanel = buildRadioLayout()
        callContainer = buildCallLayout()
        setupContainer = buildSetupLayout()
        suspendedPanel = buildSuspendedLayout()
        settingsOverlay = buildSettingsOverlay()
        notifyCardPanel = buildNotifyCardLayout()
        perimeterView = PerimeterFrameView(this)
        // Upstream custom-wake enrollment / naming flow (960x480 design).
        // On the round 480 panel it is scaled to half size so the whole
        // flow stays visible and tappable; a native round layout is future work.
        voiceFlow = VoiceFlow(
            this, uiScope, EchoMuseRuntime.requireWakeEngine(),
            onOpenChanged = { if (::rootFrame.isInitialized && resumed) renderState(EchoMuseRuntime.state.value) },
        ) { exit ->
            if (exit == VoiceFlow.Exit.BACK || exit == VoiceFlow.Exit.VOICES || exit == VoiceFlow.Exit.TRY) {
                settingsOverlay.visibility = View.VISIBLE
                renderSettings(EchoMuseRuntime.state.value)
            }
        }
        if (isRound) {
            voiceFlow.scaleX = 0.5f
            voiceFlow.scaleY = 0.5f
        }

        dimScrimView = View(this).apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = false
        }

        rootFrame.addView(standbyContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(weatherPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(pagePanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(radioPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        pageIndicatorView = label("", r(16, 14)).apply {
            setTextColor(0xFFB4C1DF.toInt())
            visibility = View.GONE
            isClickable = false
        }
        rootFrame.addView(pageIndicatorView, FrameLayout.LayoutParams(
            r(300, 220), r(28, 22), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { bottomMargin = r(8, 18) })
        rootFrame.addView(callContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(setupContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(suspendedPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(settingsOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(notifyCardPanel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(voiceFlow, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(perimeterView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootFrame.addView(dimScrimView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(rootFrame)
        applySpaceSettings()
        updateClockText()
    }

    // Round/square panel (Echo Spot 480x480) vs the wide 960x480 Echo Show panel.
    // All layout coordinates below are wide-panel pixels; r() picks the round variant.
    private val isRound: Boolean
        get() = resources.displayMetrics.let { it.widthPixels <= it.heightPixels * 6 / 5 }

    private fun r(wide: Int, round: Int): Int = if (isRound) round else wide

    private val mint = 0xFF9AF4E3.toInt()
    private val ink = 0xFF072E36.toInt()

    private fun label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun TextView.icon(id: Int, size: Int, color: Int = Color.WHITE) {
        val image = getDrawable(id)!!.mutate()
        image.setTint(color)
        image.setBounds(0, 0, size, size)
        compoundDrawablePadding = 10
        setCompoundDrawables(image, null, null, null)
    }

    // Pixel coordinates match the fixed 960x480 / round 480 design panels.
    private fun FrameLayout.place(view: View, x: Int, y: Int, w: Int, h: Int) {
        addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
    }

    private fun roundButton(id: Int, description: String, action: () -> Unit) = label("", 1).apply {
        background = roundedBg(0x12FFFFFF, 27f, 0x2BFFFFFF, 1)
        icon(id, 26)
        setPadding(14, 0, 14, 0)
        contentDescription = description
        setOnClickListener { action() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) walk.touch(true)
        // Standby pages: horizontal swipes walk the Space-enabled page
        // order (clock first, then pages[] in authored order; weather only
        // by default). Once movement is clearly horizontal we consume the
        // gesture so the tap-to-talk click underneath never fires; a plain
        // tap (below the threshold) passes through untouched.
        val swipeable = ::standbyContainer.isInitialized && standbyContainer.isShown &&
            settingsOverlay.visibility != View.VISIBLE &&
            (currentSpace?.weatherSwipeEnabled != false &&
                swipePageIds().isNotEmpty() ||
                (::weatherPanel.isInitialized &&
                    weatherPanel.visibility == View.VISIBLE) ||
                (::radioPanel.isInitialized &&
                    radioPanel.visibility == View.VISIBLE))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeTracking = swipeable
                swipeConsumed = false
                swipeDownX = event.x
                swipeDownY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeTracking && !swipeConsumed) {
                    val dx = event.x - swipeDownX
                    val dy = event.y - swipeDownY
                    if (kotlin.math.abs(dx) > 90f && kotlin.math.abs(dx) > 2f * kotlin.math.abs(dy)) {
                        swipeConsumed = true
                    }
                }
                if (swipeConsumed) return true
            }
            MotionEvent.ACTION_UP -> {
                if (swipeConsumed) {
                    swipeTracking = false
                    swipeConsumed = false
                    walk.touch(false)
                    // Swipe left = next page, swipe right = previous page.
                    val direction = if (event.x < swipeDownX) 1 else -1
                    showPage(currentPageIndex + direction)
                    return true
                }
                swipeTracking = false
            }
            MotionEvent.ACTION_CANCEL -> {
                swipeTracking = false
                swipeConsumed = false
            }
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            walk.touch(false)
        }
        return handled
    }

    // Second standby page (swipe). Placeholder until a location source is
    // chosen; see docs/weather-page.md. Round coordinates keep text inside
    // the circle chord; landscape uses the wide panel.
    private fun buildWeatherLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF11172E.toInt())
        isClickable = true
        place(label(getString(R.string.weather_title), r(40, 32), true),
            r(80, 90), r(40, 48), r(800, 300), r(60, 44))
        weatherDetailView = label(getString(R.string.weather_placeholder), r(26, 21)).apply {
            setTextColor(0xFFB4C1DF.toInt())
            setLineSpacing(4f, 1.15f)
        }
        place(weatherDetailView!!, r(80, 55), r(120, 104), r(800, 370), r(270, 282))
        place(label(getString(R.string.weather_hint), r(20, 16)).apply {
            setTextColor(0xFFB4C1DF.toInt())
        }, r(80, 110), r(400, 392), r(800, 260), r(40, 32))
    }

    // Generic standby page for Space-enabled pages without a data source
    // yet (schedule/radio/memo/...). Alarm and battery show real values
    // from the settings / device; the rest are honest placeholders.
    private fun buildPageLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF11172E.toInt())
        isClickable = true
        pageTitleView = label("", r(40, 32), true)
        place(pageTitleView!!, r(80, 90), r(60, 70), r(800, 300), r(60, 48))
        pageBodyView = label("", r(26, 20)).apply {
            setTextColor(0xFFB4C1DF.toInt())
        }
        place(pageBodyView!!, r(80, 70), r(170, 170), r(800, 340), r(120, 110))
        place(label(getString(R.string.page_hint), r(20, 16)).apply {
            setTextColor(0xFFB4C1DF.toInt())
        }, r(80, 110), r(400, 392), r(800, 260), r(40, 32))
    }


    // Internet radio page (TuneIn directory): category chips, station
    // list, stop, and the current output choice. Playback itself lives in
    // InternetRadioPlayer; output routing in AudioOutputs.
    private fun buildRadioLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF11172E.toInt())
        isClickable = true
        place(label(getString(R.string.radio_title), r(40, 30), true),
            r(80, 90), r(28, 36), r(800, 300), r(56, 42))
        radioStatusView = label(getString(R.string.radio_stopped), r(24, 19)).apply {
            setTextColor(mint); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }
        place(radioStatusView!!, r(80, 70), r(90, 82), r(800, 340), r(64, 48))
        val chips = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            val categories = listOf(
                null to R.string.radio_category_local,
                "NHK" to R.string.radio_category_nhk,
                "jazz" to R.string.radio_category_jazz,
                "classical" to R.string.radio_category_classical,
                "news" to R.string.radio_category_news,
                "rock" to R.string.radio_category_rock,
            )
            for ((query, res) in categories) {
                addView(label(getString(res), r(20, 16), true).apply {
                    background = roundedBg(0x12FFFFFF, 22f, 0x2BFFFFFF, 1)
                    setPadding(r(18, 10), 6, r(18, 10), 6)
                    setOnClickListener { loadRadioStations(query) }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, r(44, 38)).apply {
                    marginStart = 6; marginEnd = 6
                })
            }
        }
        place(chips, r(80, 55), r(160, 134), r(800, 370), r(52, 44))
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        radioStationList = list
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        place(scroll, r(120, 75), r(220, 182), r(720, 330), r(180, 158))
        val controls = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(label(getString(R.string.radio_stop), r(22, 18), true).apply {
                background = roundedBg(0x33FF949A, 24f, 0x66FF949A, 1)
                setPadding(28, 8, 28, 8)
                setOnClickListener { radioPlayer?.stop(); refreshRadioPanel() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, r(48, 42)))
            radioOutputView = label("", r(20, 16)).apply {
                setTextColor(0xFFB4C1DF.toInt())
                setPadding(18, 8, 18, 8)
                setOnClickListener { cycleAudioOutput() }
            }
            addView(radioOutputView, LinearLayout.LayoutParams(WRAP_CONTENT, r(48, 42)))
        }
        place(controls, r(80, 70), r(408, 346), r(800, 340), r(52, 46))
        place(label(getString(R.string.radio_hint), r(18, 14)).apply {
            setTextColor(0xFFB4C1DF.toInt())
        }, r(80, 110), r(452, 398), r(800, 260), r(30, 26))
    }

    private fun ensureRadioPlayer(): InternetRadioPlayer =
        radioPlayer ?: InternetRadioPlayer(applicationContext).also { player ->
            player.onStatus = { runOnUiThread { refreshRadioPanel() } }
            radioPlayer = player
        }

    private fun audioOutputLabel(choice: AudioOutputChoice): String = getString(
        when (choice) {
            AudioOutputChoice.AUTO -> R.string.audio_output_auto
            AudioOutputChoice.SPEAKER -> R.string.audio_output_speaker
            AudioOutputChoice.WIRED -> R.string.audio_output_wired
            AudioOutputChoice.BLUETOOTH -> R.string.audio_output_bluetooth
        },
    )

    private fun cycleAudioOutput() {
        val choices = AudioOutputChoice.entries
        val next = choices[(choices.indexOf(AudioOutputs.choice(this)) + 1) % choices.size]
        AudioOutputs.setChoice(this, next)
        radioPlayer?.refreshOutput()
        refreshRadioPanel()
        if (::settingsOverlay.isInitialized &&
            settingsOverlay.visibility == View.VISIBLE
        ) {
            renderSettings(EchoMuseRuntime.state.value)
        }
    }

    private fun refreshRadioPanel() {
        val status = radioPlayer?.status
        radioStatusView?.text = when (status?.state) {
            RadioState.PLAYING -> getString(
                R.string.radio_playing, status.station?.name ?: "",
            ) + if (status.routedToChoice) "" else
                "\n" + getString(R.string.audio_output_unavailable)
            RadioState.LOADING -> getString(
                R.string.radio_loading, status.station?.name ?: "",
            )
            RadioState.ERROR -> getString(
                R.string.radio_error, status.station?.name ?: "",
            )
            else -> getString(R.string.radio_stopped)
        }
        radioOutputView?.text = getString(
            R.string.radio_output, audioOutputLabel(AudioOutputs.choice(this)),
        )
    }

    private fun loadRadioStations(query: String?) {
        radioStationsLoaded = true
        val list = radioStationList ?: return
        list.removeAllViews()
        list.addView(label(getString(R.string.radio_loading_stations), r(22, 18)).apply {
            setTextColor(0xFFB4C1DF.toInt()); setPadding(12, 14, 12, 14)
        })
        uiScope.launch {
            val stations = kotlinx.coroutines.withContext(Dispatchers.IO) {
                if (query == null) TuneInDirectory.featured()
                else TuneInDirectory.search(query)
            }
            list.removeAllViews()
            if (stations.isEmpty()) {
                list.addView(label(getString(R.string.radio_no_stations), r(20, 16)).apply {
                    setTextColor(0xFFB4C1DF.toInt()); setPadding(12, 14, 12, 14)
                    maxLines = 3
                })
                return@launch
            }
            for (station in stations) {
                val detail = listOf(station.detail,
                    if (station.bitrate > 0) "${station.bitrate}kbps" else "")
                    .filter { it.isNotBlank() }.joinToString(" · ")
                list.addView(label(
                    if (detail.isBlank()) station.name
                    else station.name + "\n" + detail,
                    r(22, 18), true,
                ).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    background = roundedBg(0x12FFFFFF, 18f, 0x2BFFFFFF, 1)
                    setPadding(20, 10, 20, 10)
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener { playRadioStation(station) }
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = 8
                })
            }
        }
    }

    private fun playRadioStation(station: RadioStation) {
        radioStatusView?.text = getString(R.string.radio_loading, station.name)
        uiScope.launch {
            val urls = kotlinx.coroutines.withContext(Dispatchers.IO) {
                TuneInDirectory.streamUrls(station.id)
            }
            ensureRadioPlayer().play(station, urls)
            refreshRadioPanel()
        }
    }

    private fun showRadioPage() {
        setSettingsVisible(false)
        val index = swipePageIds().indexOf("radio")
        if (index >= 0) {
            showPage(index)
            return
        }
        currentPageIndex = -1
        if (!::radioPanel.isInitialized) return
        radioPanel.visibility = View.VISIBLE
        weatherPanel.visibility = View.GONE
        pagePanel.visibility = View.GONE
        refreshRadioPanel()
        if (!radioStationsLoaded) loadRadioStations(null)
        updatePageIndicator()
    }

    private fun buildSuspendedLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        addView(ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, MATCH_PARENT, MATCH_PARENT)
        addView(View(context).apply { setBackgroundColor(0xB509152D.toInt()) }, MATCH_PARENT, MATCH_PARENT)
        place(label(getString(R.string.app_name), r(24, 20), true).apply {
            icon(R.drawable.ic_wave, r(34, 28), mint)
            gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
        }, r(36, 90), r(24, 26), r(240, 300), r(54, 40))
        place(roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            renderSettings(EchoMuseRuntime.state.value)
            setSettingsVisible(true)
        }, r(866, 344), r(24, 64), r(54, 44), r(54, 44))
        place(label(getString(R.string.suspended_title), r(46, 34), true), r(0, 50), r(91, 110), r(960, 380), r(66, 50))
        place(label(getString(R.string.suspended_subtitle), r(30, 22)), r(0, 60), r(170, 162), r(960, 360), r(54, 40))
        place(label("muse.ai", r(88, 64), true).apply { setTextColor(mint) }, r(0, 40), r(230, 208), r(960, 400), r(114, 90))
        place(label(getString(R.string.suspended_footer), r(24, 20)), r(0, 60), r(383, 322), r(960, 360), r(48, 40))
    }

    private fun skyBackgroundEnabled(): Boolean =
        getSharedPreferences("ui", Context.MODE_PRIVATE)
            .getBoolean("sky_background_enabled", true)

    private fun applySkyBackgroundEnabled(enabled: Boolean) {
        getSharedPreferences("ui", Context.MODE_PRIVATE).edit()
            .putBoolean("sky_background_enabled", enabled).apply()
        skyBackgroundView?.setSkyEnabled(enabled)
        standbyLakeView?.visibility = if (enabled) View.GONE else View.VISIBLE
        skySwitch?.isChecked = enabled
    }

    private fun buildStandbyLayout() = FrameLayout(this).apply {
        val sky = SkyBackgroundView(context)
        skyBackgroundView = sky
        addView(sky, MATCH_PARENT, MATCH_PARENT)
        val lake = ImageView(context).apply {
            setImageResource(R.drawable.lake)
            scaleType = ImageView.ScaleType.FIT_XY
            translationX = if (isRound) 0f else 55f
        }
        standbyLakeView = lake
        place(lake, r(-67, 0), r(-34, 0), r(1094, 480), r(548, 480))
        sky.setSkyEnabled(skyBackgroundEnabled())
        lake.visibility = if (skyBackgroundEnabled()) View.GONE else View.VISIBLE
        val shade = View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x000A1536, 0x9E0A1536.toInt(), 0xBB0B1639.toInt()))
            alpha = 0f
        }
        place(shade, r(240, 0), 0, r(720, 480), 480)
        val panel = FrameLayout(context).apply { clipChildren = false }
        addView(panel, MATCH_PARENT, MATCH_PARENT)
        val brand = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            chatLabel = label(getString(R.string.app_name), r(24, 16), true).apply {
                icon(R.drawable.ic_wave, r(34, 22), mint)
                gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(chatLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            // Hardware mic ON/OFF indicator beside the chat name. Keep it
            // small: the brand row sits near the top chord of the round
            // panel, where wide content is clipped by the circle.
            micState = label("", 17, true).apply {
                setPadding(12, 6, 12, 6)
                isClickable = true
                setOnClickListener {
                    val muted = EchoMuseRuntime.toggleSoftwareMicMuted()
                    Toast.makeText(context, getString(if (muted) R.string.toast_mic_muted else R.string.toast_mic_unmuted), Toast.LENGTH_SHORT).show()
                }
            }
            addView(micState)
        }
        // Round: y=18 (not 12) so the row's top corners and the mic icon
        // at its right end stay inside the circle chord (at y=12 the chord
        // is exactly x165-315, clipping the icon).
        panel.place(brand, r(40, 158), r(28, 18), r(310, 164), r(54, 24))
        registerSpaceElement("brand", brand, chatLabel)
        standbyNightBtn = roundButton(R.drawable.ic_moon, getString(R.string.cd_night_mode)) { onNightButton() }
        panel.place(standbyNightBtn, r(356, 40), r(28, 290), r(54, 48), r(54, 48))
        registerSpaceElement("moon", standbyNightBtn, standbyNightBtn)
        val gear = roundButton(R.drawable.ic_gear, getString(R.string.cd_settings)) {
            walk.stop()
            renderSettings(EchoMuseRuntime.state.value)
            setSettingsVisible(true)
        }
        panel.place(gear, r(424, 378), r(28, 216), r(54, 48), r(54, 48))
        registerSpaceElement("gear", gear, gear)
        // Account slot pill under the gear: shows the active slot (A/B).
        // Long-press switches accounts (tap only hints), so a stray touch on
        // the standby screen never drops the current link.
        standbyProfileBtn = label("", r(19, 18), true).apply {
            background = roundedBg(if (isRound) 0x660A1536 else 0x12FFFFFF, 24f, 0x66FFFFFF, 1)
            gravity = Gravity.CENTER
            maxLines = 1
            setOnClickListener {
                val st = EchoMuseRuntime.state.value
                val other = if (st.activeProfile == "B") "A" else "B"
                Toast.makeText(context, getString(R.string.standby_profile_hint, st.activeProfile, other), Toast.LENGTH_SHORT).show()
            }
            setOnLongClickListener {
                EchoMuseRuntime.switchProfile()
                true
            }
        }
        panel.place(standbyProfileBtn, r(412, 380), r(90, 276), r(66, 64), r(48, 44))
        registerSpaceElement("account", standbyProfileBtn, standbyProfileBtn)
        val clock = FrameLayout(context).apply {
            clockTextView = label("", r(144, 68)).apply {
                typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
                letterSpacing = -0.04f
                gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
            }
            place(clockTextView, r(0, 70), r(0, 34), r(420, 340), r(170, 78))
            dateTextView = label("", r(26, 22), true).apply {
                gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
                if (isRound) {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    setAutoSizeTextTypeUniformWithConfiguration(14, 22, 1, TypedValue.COMPLEX_UNIT_PX)
                }
            }
            // Round: date sits larger at the clock's lower-right.
            place(dateTextView, r(9, 354), r(157, 114), r(410, 112), r(42, 30))
            pinnedNoticeView = label("", r(17, 16)).apply { gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL; if (isRound) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; isFocusable = true; isFocusableInTouchMode = true } }
            place(pinnedNoticeView, r(9, 90), r(200, 366), r(426, 300), r(56, 20))
            registerSpaceElement("clock", clockTextView, clockTextView, r(35, 0), r(105, 0))
            registerSpaceElement("date", dateTextView, dateTextView, r(35, 0), r(105, 0))
        }
        panel.place(clock, r(35, 0), r(105, 0), r(440, 480), r(256, 480))
        clock.pivotY = 105f
        clock.pivotX = 172f
        val portrait = FrameLayout(context).apply {
            background = roundedBg(0x17FFFFFF, 224f)
        }
        panel.place(portrait, r(496, 114), r(16, 118), r(448, 252), r(448, 252))
        registerSpaceElement("avatar", portrait, null)
        val rim = View(context).apply { background = roundedBg(0x75FFFFFF, 214f) }
        portrait.place(rim, r(10, 2), r(10, 2), r(428, 248), r(428, 248))
        standbyPrimaryCard = object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                    kotlin.math.hypot(event.x - width / 2f, event.y - height / 2f) > width / 2f) return false
                return super.dispatchTouchEvent(event)
            }
        }.apply {
            background = roundedBg(Color.WHITE, 210f)
            outlineProvider = roundedOutline(210f)
            clipToOutline = true
            contentDescription = getString(R.string.cd_talk_with_muse)
        }
        portrait.place(standbyPrimaryCard, r(14, 6), r(14, 6), r(420, 240), r(420, 240))
        standbyAvatarImage = avatarImage()
        standbyPrimaryCard.place(standbyAvatarImage, r(19, 0), r(38, 0), r(382, 240), r(382, 240))
        standbyAvatarVideo = avatarVideo()
        standbyPrimaryCard.place(standbyAvatarVideo, r(19, 0), r(38, 0), r(382, 240), r(382, 240))
        standbyPrimaryTitle = label("", r(23, 20), true).apply {
            setTextColor(ink)
            if (isRound) { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }
            setPadding(r(44, 30), 0, r(44, 30), 0)
        }
        standbyPrimaryCard.addView(standbyPrimaryTitle, MATCH_PARENT, MATCH_PARENT)
        if (isRound) {
            weekdayTextView = label("", 22, true).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(14, 22, 1, TypedValue.COMPLEX_UNIT_PX)
            }
            // Weekday mirrors the date at the clock's lower-left.
            panel.place(weekdayTextView!!, 14, 114, 112, 30)
            registerSpaceElement("weekday", weekdayTextView!!, weekdayTextView!!)
            // Weather placeholder below the weekday until a location
            // source is chosen (docs/weather-page.md); swipe page has the
            // full placeholder. No location is hardcoded, and the icon is
            // neutral so it does not show a sun at night.
            weatherIconView = label("☁\n--°", 20).apply {
                setTextColor(0xFFB4C1DF.toInt())
                alpha = 0.85f
                isClickable = true
                contentDescription = getString(R.string.weather_title)
                setOnClickListener { showWeatherPage() }
            }
            panel.place(weatherIconView!!, 24, 144, 92, 72)
            registerSpaceElement("weatherIcon", weatherIconView!!, weatherIconView!!)
        }
        presenceIndicatorView = label("", 14, true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            visibility = View.GONE
        }
        if (isRound) panel.place(presenceIndicatorView!!, 14, 218, 112, 24)
        else panel.place(presenceIndicatorView!!, 40, 330, 180, 24)
        talk = label("", r(25, 22), true).apply {
            setTextColor(ink)
            maxLines = 1
            setOnClickListener { standbyPrimaryCard.performClick() }
        }
        // Round: English "Tap to talk" is shorter than the Japanese
        // label, so narrow the button (still centered, same height).
        val talkWidth = if (isRound && Locale.getDefault().language != "ja") 190 else r(438, 250)
        panel.place(talk, r(40, (480 - talkWidth) / 2), r(372, 390), talkWidth, r(74, 44))
        registerSpaceElement("talk", talk, talk)
        // Alarm badge: Space alarm time under the clock, shown only when
        // the Space settings ask for it (alarm.showOnClock).
        alarmBadgeView = label("", r(20, 18), true).apply {
            setTextColor(mint)
            background = roundedBg(0x660A1536, 20f, 0x66FFFFFF, 1)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        panel.place(alarmBadgeView!!, r(40, 165), r(332, 112), r(220, 150), r(36, 28))
        registerSpaceElement("alarmBadge", alarmBadgeView!!, alarmBadgeView!!)
        walk = StandbyMotion(panel, lake, shade, portrait, clock, talk, listOf(gear, standbyNightBtn, standbyProfileBtn, brand))
    }

    private fun buildCallLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setBackgroundColor(0xFF11172E.toInt())
        callName = label("", r(24, 22), true).apply {
            gravity = if (isRound) Gravity.CENTER else Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            icon(R.drawable.ic_wave, r(34, 26), mint)
        }
        place(callName, r(484, 90), r(28, 20), r(236, 300), r(54, 32))
        callMode = label("", r(18, 19)).apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = if (isRound) Gravity.CENTER else Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        place(callMode, r(724, 140), r(28, 52), r(196, 200), r(54, 26))
        val orb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = 396f
            setGradientCenter(.65f, .28f)
            colors = intArrayOf(0xFFD3FFF7.toInt(), 0xFF47C9D6.toInt(), 0xFF6158C7.toInt(), 0xFFFFABAF.toInt())
        }
        val callBodyFrame = FrameLayout(context).apply {
            outlineProvider = roundedOutline(210f)
            clipToOutline = true
        }
        place(callBodyFrame, r(30, 136), r(30, 82), r(420, 208), r(420, 208))
        callLiveVideoView = TextureView(context).apply {
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    callLiveSurface?.release()
                    val surf = Surface(st)
                    callLiveSurface = surf
                    EchoMuseRuntime.attachVideoSurface(surf)
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    if (lastLiveVideoW > 0 && lastLiveVideoH > 0) {
                        applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
                    }
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    EchoMuseRuntime.attachVideoSurface(null)
                    callLiveSurface?.release()
                    callLiveSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        val videoBackdrop = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(videoBackdrop, MATCH_PARENT, MATCH_PARENT)
        callBodyFrame.place(callLiveVideoView, r(35, 8), r(35, 8), r(350, 192), r(350, 192))
        callLiveVideoCover = View(context).apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.addView(callLiveVideoCover, MATCH_PARENT, MATCH_PARENT)
        callAvatarImage = avatarImage().apply { setBackgroundColor(Color.WHITE) }
        callBodyFrame.place(callAvatarImage, r(19, 4), r(38, 4), r(382, 200), r(382, 200))
        callAvatarVideo = avatarVideo()
        callBodyFrame.place(callAvatarVideo, r(19, 4), r(38, 4), r(382, 200), r(382, 200))
        stageVisualizer = StageVisualizerView(context).apply { background = orb }
        callBodyFrame.addView(stageVisualizer, MATCH_PARENT, MATCH_PARENT)
        callHeaderText = label("", r(23, 21), true).apply {
            gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
            if (isRound) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            setTextColor(mint)
        }
        place(callHeaderText, r(484, 70), r(88, 294), r(436, 340), r(58, 30))
        captionScrollView = ScrollView(context).apply {
            // Round: side padding keeps caption line ends inside the circle.
            if (isRound) setPadding(18, 2, 18, 2) else setPadding(0, 6, 0, 6)
            isVerticalScrollBarEnabled = true
            setOnTouchListener { _, ev ->
                if (ev.action == MotionEvent.ACTION_MOVE || ev.action == MotionEvent.ACTION_DOWN) {
                    userScrolledUp = true
                    jumpLatestBtn.visibility = View.VISIBLE
                    scheduleAutoScrollResume()
                }
                false
            }
            captionTextView = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isRound) 16f else 24f)
                setLineSpacing(dp(6).toFloat(), 1.15f)
                setTextColor(0xFFFFFFFF.toInt())
            }
            addView(captionTextView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        place(captionScrollView, r(484, 75), r(146, 324), r(436, 330), r(220, 54))
        jumpLatestBtn = TextView(context).apply {
            text = getString(R.string.call_jump_latest)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFF0B0E14.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(0xFF38BDF8.toInt(), dp(20).toFloat())
            visibility = View.GONE
            setOnClickListener {
                userScrolledUp = false
                visibility = View.GONE
                captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
        place(jumpLatestBtn, r(739, 302), r(308, 290), r(176, 104), r(54, 32))
        bargeInBtn = label(getString(R.string.call_barge_in), r(22, 19), true).apply {
            setTextColor(ink)
            maxLines = 1
            background = roundedBg(mint, 32f)
            setOnClickListener {
                if (EchoMuseRuntime.state.value.callPhase == CallPhase.SPEAKING) EchoMuseRuntime.bargeInCall()
            }
        }
        place(bargeInBtn, r(484, 100), r(382, 386), r(190, 132), r(64, 48))
        hangupBtn = label(getString(R.string.call_hangup), r(23, 20), true).apply {
            background = roundedBg(0xFFFA686D.toInt(), 32f)
            setTextColor(0xFF240D14.toInt())
            maxLines = 1
            icon(R.drawable.ic_phone, r(26, 22), 0xFF240D14.toInt())
            // Round: wide side padding left no room for icon + text in 132px and wrapped.
            if (isRound) setPadding(12, 0, 12, 0) else setPadding(30, 0, 30, 0)
            setOnClickListener { EchoMuseRuntime.hangupCall() }
        }
        place(hangupBtn, r(766, 248), r(382, 386), r(154, 132), r(64, 48))
    }

    private fun buildSetupLayout() = FrameLayout(this).apply {
        visibility = View.GONE
        setupStepHeader = label("", r(30, 24), true).apply { gravity = if (isRound) Gravity.CENTER else Gravity.CENTER_VERTICAL; if (isRound) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END } }
        place(setupStepHeader, r(40, 80), r(28, 18), r(750, 320), r(54, 38))
        setupCloseBtn = roundButton(R.drawable.ic_close, getString(R.string.cd_back_to_standby)) { EchoMuseRuntime.openSetupStep(null) }
        place(setupCloseBtn, r(866, 344), r(28, 56), r(54, 44), r(54, 44))
        setupTitle = label("", r(26, 23), true).apply { if (isRound) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END } }
        place(setupTitle, r(40, 60), r(94, 60), r(880, 360), r(44, 38))
        setupStatus = label("", r(20, 19)).apply { setTextColor(mint); if (isRound) { maxLines = 3; ellipsize = TextUtils.TruncateAt.END } }
        place(setupStatus, r(40, 65), r(140, 100), r(880, 350), r(74, 62))
        setupHelpTitle = label("", r(20, 19), true)
        place(setupHelpTitle, r(40, 70), r(218, 164), r(880, 340), r(36, 30))
        setupHelp = label("", r(19, 18)).apply {
            if (isRound) { maxLines = 7; ellipsize = TextUtils.TruncateAt.END }
            setTextColor(0xFFD4DAEF.toInt())
            setLineSpacing(6f, 1f)
        }
        place(setupHelp, r(40, 60), r(256, 196), r(880, 360), r(108, 128))
        val actions = LinearLayout(context).apply { gravity = Gravity.CENTER }
        setupSecondaryBtn = label("", r(20, 17), true).apply {
            background = roundedBg(0x12FFFFFF, 30f, 0x2BFFFFFF, 1)
            setPadding(r(26, 16), 0, r(26, 16), 0)
            if (isRound) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = 118 }
        }
        actions.addView(setupSecondaryBtn, LinearLayout.LayoutParams(WRAP_CONTENT, r(60, 52)).apply { marginEnd = r(16, 10) })
        setupPrimaryBtn = label("", r(20, 17), true).apply {
            setTextColor(ink)
            setPadding(r(30, 18), 0, r(30, 18), 0)
            if (isRound) { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = 252 }
        }
        actions.addView(setupPrimaryBtn, WRAP_CONTENT, r(60, 52))
        place(actions, r(40, 40), r(380, 332), r(880, 400), r(60, 52))
    }


    private fun setUpdateStatus(text: String) {
        updateStatus?.text = text
    }

    private fun updateChannel(): AppUpdater.Channel =
        if (getSharedPreferences("ui", Context.MODE_PRIVATE)
                .getString("update_channel", "stable") == "prerelease"
        ) AppUpdater.Channel.PRERELEASE else AppUpdater.Channel.STABLE

    private fun updateChannelLabel(): String = getString(
        if (updateChannel() == AppUpdater.Channel.PRERELEASE) {
            R.string.settings_update_channel_prerelease
        } else {
            R.string.settings_update_channel_stable
        },
    )

    private fun toggleUpdateChannel() {
        val next = if (updateChannel() == AppUpdater.Channel.PRERELEASE) "stable" else "prerelease"
        getSharedPreferences("ui", Context.MODE_PRIVATE)
            .edit().putString("update_channel", next).apply()
        // A release found on the other channel no longer applies.
        pendingRelease = null
        updateChannelButton?.text = updateChannelLabel()
        updateButton?.text = getString(R.string.settings_action_check_update)
        setUpdateStatus(
            getString(R.string.update_status_current, jp.nuits.echomuse.BuildConfig.VERSION_NAME),
        )
    }

    private fun onUpdateButton() {
        if (updateBusy) return
        val release = pendingRelease
        if (release == null) {
            uiScope.launch { checkForUpdate(manual = true) }
        } else {
            uiScope.launch { downloadAndInstall(release) }
        }
    }

    private suspend fun checkForUpdate(manual: Boolean) {
        if (updateBusy) return
        updateBusy = true
        if (manual) setUpdateStatus(getString(R.string.update_status_checking))
        try {
            val release = withContext(Dispatchers.IO) { AppUpdater.fetchRelease(updateChannel()) }
            when {
                release == null -> if (manual) {
                    setUpdateStatus(getString(R.string.update_status_failed))
                }
                AppUpdater.isNewer(release.versionName, jp.nuits.echomuse.BuildConfig.VERSION_NAME) -> {
                    pendingRelease = release
                    setUpdateStatus(getString(R.string.update_status_available, release.versionName))
                    updateButton?.text = getString(R.string.settings_action_install_update)
                    if (!manual) {
                        Toast.makeText(
                            this,
                            getString(R.string.update_toast_available, release.versionName),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                else -> if (manual) setUpdateStatus(getString(R.string.update_status_latest))
            }
        } finally {
            updateBusy = false
        }
    }

    private suspend fun downloadAndInstall(release: AppUpdater.Release) {
        if (updateBusy) return
        // The system installer needs per-app consent on Android 8+.
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, R.string.update_toast_allow_install, Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
            return
        }
        updateBusy = true
        setUpdateStatus(getString(R.string.update_status_downloading))
        try {
            val updatesDir = File(cacheDir, "updates")
            val apk = File(updatesDir, release.apkName)
            // Fresh download every attempt; never reuse a cached APK, so a
            // corrupt/partial file from an earlier try cannot stick. Clear
            // stale update files first so they do not eat the free space
            // the precheck below measures.
            updatesDir.listFiles()?.forEach { it.delete() }
            if (release.apkSize > 0) {
                val free = AppUpdater.usableBytes(updatesDir)
                if (free >= 0 && !AppUpdater.hasEnoughSpace(free, release.apkSize)) {
                    setUpdateStatus(
                        getString(
                            R.string.update_status_no_space,
                            (AppUpdater.requiredFreeBytes(release.apkSize) / (1024 * 1024)).toInt(),
                            (free / (1024 * 1024)).toInt(),
                        ),
                    )
                    return
                }
            }
            var failure: String? = null
            val verified = withContext(Dispatchers.IO) {
                // Require the published digest; no digest, no install.
                val expected = release.sha256Url
                    ?.let { AppUpdater.httpGetText(it) }
                    ?.let { AppUpdater.parseSha256(it) }
                if (expected == null) {
                    failure = "no sha256"
                    return@withContext false
                }
                var ok = false
                for (attempt in 1..3) {
                    if (!AppUpdater.download(release.apkUrl, apk, release.apkSize)) {
                        failure = AppUpdater.lastDownloadError ?: "download"
                        // Retrying cannot create space.
                        if (failure.startsWith("insufficient space")) break
                        continue
                    }
                    if (AppUpdater.sha256Hex(apk) != expected) {
                        failure = "sha256 mismatch"
                        apk.delete()
                        continue
                    }
                    if (!AppUpdater.signatureMatches(this@MainActivity, apk)) {
                        failure = "signature mismatch"
                        break
                    }
                    ok = true
                    break
                }
                ok
            }
            if (!verified) {
                apk.delete()
                setUpdateStatus(
                    getString(R.string.update_status_verify_failed) +
                        (failure?.let { " ($it)" } ?: ""),
                )
                return
            }
            val uri = UpdateFileProvider.uriFor(this, apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(intent) }
                .onFailure { setUpdateStatus(getString(R.string.update_status_failed)) }
        } finally {
            updateBusy = false
        }
    }

    private fun buildSettingsOverlay() = FrameLayout(this).apply {
        val overlay = this
        setBackgroundColor(0xFF11172E.toInt())
        visibility = View.GONE
        isClickable = true
        place(label(getString(R.string.settings_title), r(30, 26), true).apply {
            gravity = if (isRound) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
        }, r(40, 90), r(8, 14), r(400, 300), r(48, 36))
        place(roundButton(R.drawable.ic_close, getString(R.string.cd_close)) { setSettingsVisible(false) }, r(866, 344), r(8, 50), r(54, 44), r(54, 44))

        // Round panel: the settings list scrolls (stock-Echo style) with a
        // curved scrollbar on the right rim, so rows can stay tall enough
        // to tap without hitting neighbours. Wide panel keeps fixed rows.
        val scrollContent: LinearLayout? = if (isRound) {
            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                // Side inset keeps rows inside the circle chord; the large
                // bottom padding lets the last rows scroll up to mid-screen
                // instead of sitting clipped at the bottom rim.
                setPadding(
                    SettingsLayoutPolicy.ROUND_CONTENT_SIDE_PADDING_PX, 6,
                    SettingsLayoutPolicy.ROUND_CONTENT_SIDE_PADDING_PX, 118,
                )
            }
            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                isFillViewport = true
                addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            val arcBar = ArcScrollbarView(context).apply { isClickable = false }
            fun syncArc() {
                val range = (content.height - scroll.height).coerceAtLeast(0)
                arcBar.scrollFraction = if (range == 0) 0f else scroll.scrollY.toFloat() / range
                arcBar.viewportFraction =
                    if (content.height == 0) 1f else scroll.height.toFloat() / content.height
            }
            scroll.setOnScrollChangeListener { _, _, _, _, _ -> syncArc() }
            scroll.viewTreeObserver.addOnGlobalLayoutListener { syncArc() }
            place(
                scroll, SettingsLayoutPolicy.ROUND_SCROLL_X_PX, 96,
                SettingsLayoutPolicy.ROUND_SCROLL_WIDTH_PX, 344,
            )
            place(arcBar, 0, 0, SettingsLayoutPolicy.ROUND_PANEL_PX,
                SettingsLayoutPolicy.ROUND_PANEL_PX)
            content
        } else null

        var roundRowCount = 0
        // Views belonging to each settings row id, so the Space-authored
        // settingsOrder can reorder/hide rows after they are built.
        val settingsRowViews = linkedMapOf<String, List<View>>()
        val settingsRowTitles = mutableMapOf<String, TextView>()

        // Long labels: wrap first, then auto-shrink, and only ellipsize
        // when even the minimum size cannot fit. (Native autosize, API 26+;
        // minSdk is 28.)
        fun TextView.autoShrink(minPx: Int, maxPx: Int): TextView = apply {
            setAutoSizeTextTypeUniformWithConfiguration(
                minPx, maxPx, 1, TypedValue.COMPLEX_UNIT_PX,
            )
        }
        fun TextView.settingsStatus(): TextView = apply {
            setTextColor(0xFFB4C1DF.toInt())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = if (isRound) 2 else 1
            ellipsize = TextUtils.TruncateAt.END
            autoShrink(r(14, 12), r(17, 15))
        }

        // Returns the horizontal controls container for the row. On the
        // round 480 panel every row is stacked: the title gets its own
        // full-width line above the controls (336px chord-safe column,
        // see SettingsLayoutPolicy), wraps to two lines and auto-shrinks,
        // so a long title or long option labels can never squeeze each
        // other or run past the circle. The wide panel keeps one line,
        // with the title weighted and auto-shrinking instead.
        fun row(title: String, y: Int, stacked: Boolean = false, id: String = ""): LinearLayout {
            val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            if (isRound) {
                val content = scrollContent!!
                val before = content.childCount
                if (roundRowCount++ > 0) {
                    content.addView(View(context).apply { setBackgroundColor(0x21FFFFFF) },
                        LinearLayout.LayoutParams(MATCH_PARENT, 1))
                }
                val titleView = label(title, 19, true).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    autoShrink(14, 19)
                    minHeight = 34
                }
                if (id.isNotEmpty()) settingsRowTitles[id] = titleView
                val outer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                outer.addView(titleView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                outer.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, 52))
                content.addView(outer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                if (id.isNotEmpty()) {
                    settingsRowViews[id] =
                        (before until content.childCount).map { content.getChildAt(it) }
                }
            } else {
                val titleView = label(title, 22).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    autoShrink(15, 22)
                }
                if (id.isNotEmpty()) settingsRowTitles[id] = titleView
                controls.addView(titleView, LinearLayout.LayoutParams(0, 48, 1f))
                val ry = 60 + (y - 78) * 48 / 56
                place(controls, 40, ry, 880, 48)
                val views = mutableListOf<View>(controls)
                if (y > 78) {
                    val divider = View(context).apply { setBackgroundColor(0x21FFFFFF) }
                    place(divider, 40, ry, 880, 1)
                    views += divider
                }
                if (id.isNotEmpty()) settingsRowViews[id] = views
            }
            return controls
        }

        // Option button with an explicit maximum width. On the round
        // panel the cap comes from SettingsLayoutPolicy (option count +
        // whether a status label shares the line), so the whole controls
        // line fits the 336px column; the label wraps to two lines and
        // auto-shrinks before it ellipsizes. `fill` stretches a lone
        // option (the chat destination) across the column.
        fun LinearLayout.option(
            name: String,
            optionCount: Int = 1,
            hasStatus: Boolean = false,
            fill: Boolean = false,
            action: () -> Unit,
        ): TextView {
            val button = label(name, r(19, 17), true).apply {
                setPadding(r(24, 12), 0, r(24, 12), 0)
                background = roundedBg(0x12FFFFFF, 24f, 0x2BFFFFFF, 1)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = if (isRound) {
                    SettingsLayoutPolicy.roundOptionMaxWidthPx(optionCount, hasStatus)
                } else if (fill) 590 else 280
                autoShrink(r(13, 12), r(19, 17))
                setOnClickListener { action() }
            }
            val params = if (fill && isRound) {
                LinearLayout.LayoutParams(0, 44, 1f)
            } else {
                LinearLayout.LayoutParams(WRAP_CONTENT, r(40, 44))
            }
            addView(button, params.apply {
                marginStart = r(14, SettingsLayoutPolicy.ROUND_OPTION_GAP_PX)
            })
            return button
        }
        val profile = row(getString(R.string.settings_row_profile), 78, id = "profile")
        profileStatus = label("", r(17, 15)).settingsStatus()
        profile.addView(profileStatus, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        profileSwitchButton = profile.option("", hasStatus = true) {
            setSettingsVisible(false)
            EchoMuseRuntime.switchProfile()
        }
        chatButton = row(getString(R.string.settings_row_chat), 134, id = "chat")
            .option("", fill = true) { showChatPicker() }
        val modes = row(getString(R.string.settings_row_call_mode), 190, id = "callMode")
        modeButtons = listOf(getString(R.string.settings_mode_voice), getString(R.string.settings_mode_video)).mapIndexed { index, name ->
            modes.option(name, optionCount = 2) {
                if (EchoMuseRuntime.state.value.videoCallEnabled != (index == 1)) EchoMuseRuntime.toggleVideoCallMode()
            }
        }
        wakeSwitch = android.widget.Switch(context).apply {
            contentDescription = getString(R.string.cd_wake_listening)
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
            switchMinWidth = 70
            setOnClickListener { EchoMuseRuntime.setWakeWordEnabled(isChecked) }
        }
        row(getString(R.string.settings_row_wake), 246, stacked = true, id = "wake").addView(wakeSwitch, r(80, 72), r(48, 44))
        micMuteSwitch = android.widget.Switch(context).apply {
            contentDescription = getString(R.string.cd_mic_mute)
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0xFFFF949A.toInt(), Color.LTGRAY))
            switchMinWidth = 70
            setOnClickListener { EchoMuseRuntime.setSoftwareMicMuted(isChecked) }
        }
        row(getString(R.string.settings_row_mic_mute), 862, stacked = true, id = "micMute").addView(micMuteSwitch, r(80, 72), r(48, 44))
        val sensitivity = row(getString(R.string.settings_row_sensitivity), 302, stacked = true, id = "sensitivity")
        // Upstream replaced the LOW/DEFAULT/HIGH enum with a threshold
        // (hundredths); the three presets keep the same meaning.
        sensitivityButtons = mapOf(
            jp.nuits.echomuse.service.WakeTest.LOW to getString(R.string.settings_sensitivity_low),
            jp.nuits.echomuse.service.WakeTest.DEFAULT to getString(R.string.settings_sensitivity_default),
            jp.nuits.echomuse.service.WakeTest.HIGH to getString(R.string.settings_sensitivity_high),
        ).mapValues { (level, name) ->
            sensitivity.option(name, optionCount = 3) { EchoMuseRuntime.setStandardWakeThreshold(level) }
        }
        // Upstream custom wake word: choose Hey Muse / custom, or add a
        // voice (opens the upstream VoiceFlow, scaled on the round panel).
        val customWake = row(getString(R.string.settings_group_wake), 918, stacked = true, id = "customWake")
        customWakeStatus = label("", r(17, 16)).settingsStatus()
        customWake.addView(customWakeStatus, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        customWakeButtons = listOf(
            customWake.option(getString(R.string.wake_default), optionCount = 3, hasStatus = true) { EchoMuseRuntime.useCustomWake(false) },
            customWake.option(getString(R.string.cw_custom_label), optionCount = 3, hasStatus = true) { EchoMuseRuntime.useCustomWake(true) },
            customWake.option(getString(R.string.settings_voices_add), optionCount = 3, hasStatus = true) {
                val st = EchoMuseRuntime.state.value
                if (!st.canTalkWithMuse) {
                    Toast.makeText(this@MainActivity, getString(R.string.settings_offline_add), Toast.LENGTH_LONG).show()
                } else {
                    setSettingsVisible(false)
                    voiceFlow.addVoice(startsOver = EchoMuseRuntime.requireWakeEngine().store.library.primaryCustomProfile() == null)
                }
            },
        )
        // Wake routing: where each phrase's calls go (profile A/B and/or
        // chat). One row per phrase; tap opens the destination picker.
        wakeRouteButtons = listOf(
            WakeSource.STANDARD to R.string.settings_row_wake_route_standard,
            WakeSource.CUSTOM to R.string.settings_row_wake_route_custom,
        ).associate { (source, titleRes) ->
            val routeRow = row(
                getString(titleRes),
                if (source == WakeSource.STANDARD) 1030 else 1086,
                stacked = true,
                id = if (source == WakeSource.STANDARD) "wakeRouteStandard" else "wakeRouteCustom",
            )
            source to routeRow.option("", fill = true) { showWakeRoutePicker(source) }
        }
        // Upstream configurable overall call limit (fork default 10 min).
        val callLimit = row(getString(R.string.settings_row_call_limit), 974, stacked = true, id = "callLimit")
        callLimitButtons = listOf(5, 10, 15, 30).associateWith { minutes ->
            callLimit.option(minutes.toString(), optionCount = 4) { EchoMuseRuntime.setCallLimitMinutes(minutes) }
        }
        val pairing = row(getString(R.string.settings_row_pairing), 358, stacked = true, id = "pairing")
        pairStatus = label("", r(17, 16)).settingsStatus()
        pairing.addView(pairStatus, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        pairing.option(getString(R.string.settings_action_repair), hasStatus = true) {
            setSettingsVisible(false)
            EchoMuseRuntime.openSetupStep(2)
        }
        val token = row(getString(R.string.settings_row_token), 414, id = "token")
        tokenStatus = label("", r(17, 15)).settingsStatus()
        token.addView(tokenStatus, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        token.option(getString(R.string.settings_action_change), hasStatus = true) {
            setSettingsVisible(false)
            showTokenInputDialog()
        }
        val update = row(getString(R.string.settings_row_update), 470, stacked = true, id = "update")
        updateStatus = label(
            pendingRelease?.let { getString(R.string.update_status_available, it.versionName) }
                ?: getString(R.string.update_status_current, jp.nuits.echomuse.BuildConfig.VERSION_NAME),
            r(17, 16),
        ).settingsStatus()
        update.addView(updateStatus, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        updateChannelButton = update.option(updateChannelLabel(), optionCount = 2, hasStatus = true) { toggleUpdateChannel() }
        updateButton = update.option(
            getString(
                if (pendingRelease != null) R.string.settings_action_install_update
                else R.string.settings_action_check_update,
            ),
            optionCount = 2, hasStatus = true,
        ) { onUpdateButton() }
        // Language is per account profile: the title names the active
        // profile, the selected button is highlighted like the other
        // option rows (renderSettings), and a change is stored for this
        // profile only before recreating to apply it.
        val language = row(
            getString(
                R.string.settings_row_language_profile,
                EchoMuseRuntime.state.value.activeProfile,
            ),
            526, id = "language",
        )
        languageTitle = settingsRowTitles["language"]
        languageButtons = listOf("ja" to "日本語", "en" to "English")
            .associate { (code, name) ->
                code to language.option(name, optionCount = 2) {
                    val slot = EchoMuseRuntime.state.value.activeProfile
                    val before = ProfileLanguage.current(this@MainActivity, slot)
                    ProfileLanguage.setForProfile(this@MainActivity, slot, code)
                    if (before != code) {
                        recreate()
                    } else {
                        // Same effective language (e.g. pinning the
                        // fallback value to this profile): just refresh
                        // the selected highlight.
                        renderSettings(EchoMuseRuntime.state.value)
                    }
                }
            }
        // Separate media / alarm volume sliders. sound.play (alarms)
        // uses STREAM_ALARM, so raising alarm volume no longer leaves
        // media volume raised.
        fun volumeRow(titleRes: Int, stream: Int, y: Int, id: String) {
            val controls = row(getString(titleRes), y, stacked = true, id = id)
            val audio = getSystemService(AudioManager::class.java)
            val max = audio?.getStreamMaxVolume(stream) ?: 0
            val valueLabel = label("", r(17, 16)).settingsStatus().apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                minWidth = 52
                maxLines = 1
            }
            fun refresh() {
                val cur = audio?.getStreamVolume(stream) ?: 0
                valueLabel.text = if (max > 0) "${cur * 100 / max}%" else "-"
            }
            val bar = SeekBar(context).apply {
                this.max = max.coerceAtLeast(1)
                progress = audio?.getStreamVolume(stream) ?: 0
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) {
                            audio?.setStreamVolume(stream, progress, 0)
                            refresh()
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {
                        // Keep the settings list from scrolling while dragging.
                        sb?.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            controls.addView(bar, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            controls.addView(valueLabel)
            refresh()
        }
        volumeRow(R.string.settings_row_media_volume, AudioManager.STREAM_MUSIC, 582, "mediaVolume")
        volumeRow(R.string.settings_row_alarm_volume, AudioManager.STREAM_ALARM, 638, "alarmVolume")
        // Audio output choice for radio/media: auto (Android routing,
        // normally 3.5mm > Bluetooth > speaker) or an explicit device.
        // Status shows what is actually connected, including Bluetooth
        // input (A2DP sink) availability.
        val audioOut = row(getString(R.string.settings_row_audio_output), 1142, stacked = true, id = "audioOutput")
        audioOutputStatusLabel = label("", r(17, 16)).settingsStatus()
        audioOut.addView(audioOutputStatusLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        audioOutputButtons = AudioOutputChoice.entries.associateWith { choice ->
            audioOut.option(audioOutputLabel(choice), optionCount = 4, hasStatus = true) {
                AudioOutputs.setChoice(this@MainActivity, choice)
                radioPlayer?.refreshOutput()
                refreshRadioPanel()
                renderSettings(EchoMuseRuntime.state.value)
            }
        }
        val radioRow = row(getString(R.string.settings_row_radio), 1198, stacked = true, id = "radio")
        radioRow.option(getString(R.string.page_radio), fill = true) { showRadioPage() }
        if (isRound) {
            val weather = row(getString(R.string.settings_row_weather), 694, id = "weather")
            weather.option(getString(R.string.settings_action_change), fill = true) { showWeatherSettingsDialog() }
            // Ambient-light readout as its own scroll row.
            val light = row(getString(R.string.settings_row_light), 750, id = "light")
            luxLabel = label(getString(R.string.settings_light_waiting), 16).settingsStatus()
            light.addView(luxLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            light.option(getString(R.string.settings_action_adjust), hasStatus = true) {
                showNightClockDialog()
            }
            // Nearby-presence estimate: explicit opt-in, aggregate
            // sound features + lux steps only (docs/presence-detection.md).
            val presenceRow = row(getString(R.string.settings_row_presence), 806, stacked = true, id = "presence")
            presenceStatusLabel = label("", 16).settingsStatus()
            presenceRow.addView(presenceStatusLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            presenceSwitch = android.widget.Switch(context).apply {
                contentDescription = getString(R.string.settings_row_presence)
                thumbTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
                switchMinWidth = 70
                isChecked = presenceConfig.enabled
                setOnClickListener {
                    presenceConfig = presenceConfig.copy(enabled = isChecked)
                    PresenceStore.save(this@MainActivity, presenceConfig)
                    renderSettings(EchoMuseRuntime.state.value)
                    renderState(EchoMuseRuntime.state.value)
                }
            }
            presenceRow.addView(presenceSwitch, r(80, 72), r(48, 44))
            presenceRow.option(getString(R.string.settings_action_adjust), hasStatus = true) {
                showPresenceDialog()
            }
            // Animated sky background on/off (sunset gradient + weather).
            skySwitch = android.widget.Switch(context).apply {
                contentDescription = getString(R.string.cd_sky_background)
                thumbTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, Color.LTGRAY))
                switchMinWidth = 70
                isChecked = skyBackgroundEnabled()
                setOnClickListener { applySkyBackgroundEnabled(isChecked) }
            }
            row(getString(R.string.settings_row_sky), 918, stacked = true, id = "sky")
                .addView(skySwitch, r(80, 72), r(48, 44))
        } else {
            row(getString(R.string.settings_row_weather), 694, id = "weather")
                .option(getString(R.string.settings_action_change)) { showWeatherSettingsDialog() }
        }
        // Camera operation check only (docs/camera-check.md): the camera
        // opens solely from the explicit tap in its dialog, one frame is
        // discarded, nothing is saved or sent.
        val cameraRow = row(getString(R.string.settings_row_camera), 1030, stacked = true, id = "camera")
        cameraStatusLabel = label("", r(17, 16)).settingsStatus()
        cameraRow.addView(cameraStatusLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        cameraRow.option(getString(R.string.settings_action_check), hasStatus = true) { showCameraCheckDialog() }
        updateCameraStatusLabel()
        // Space settings sync status + manual JSON import fallback.
        val space = row(getString(R.string.settings_row_space), 806, stacked = true, id = "space")
        spaceStatusLabel = label("", r(17, 16)).settingsStatus()
        space.addView(spaceStatusLabel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        space.option(getString(R.string.settings_action_import), hasStatus = true) { showSpaceImportDialog() }
        spaceStatusLabel?.let { updateSpaceStatusLabel(it) }
        // Boot-to-standby setup: tappable status line (round: last scroll
        // row; wide: under the fixed rows).
        bootButton = label("", r(16, 16), true).apply {
            setTextColor(0xFFB4C1DF.toInt())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            autoShrink(12, 16)
            minHeight = 52
            if (isRound) {
                gravity = Gravity.CENTER
                background = roundedBg(0x12FFFFFF, 24f, 0x2BFFFFFF, 1)
                setPadding(16, 0, 16, 0)
            }
            setOnClickListener { showBootSetupDialog() }
        }
        if (isRound) {
            val content = scrollContent!!
            val divider = View(context).apply { setBackgroundColor(0x21FFFFFF) }
            content.addView(divider, LinearLayout.LayoutParams(MATCH_PARENT, 1))
            content.addView(bootButton!!, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = 10
            })
            settingsRowViews["boot"] = listOf(divider, bootButton!!)
        } else {
            place(bootButton!!, 40, 448, 880, 28)
            settingsRowViews["boot"] = listOf(bootButton!!)
        }
        updateBootButton()

        // Apply the Space-authored settings row order/hiding. Rows are
        // built in the default order above; here they are rearranged to
        // match the Space (which mirrors this gear screen), so a Space
        // edit + sync changes the on-device order without an app update.
        val spaceData = SpaceSettings.current(context)
        val order = SpaceSettings.effectiveSettingsOrder(spaceData)
        val hidden = spaceData?.settingsHiddenRows.orEmpty()
        for ((id, views) in settingsRowViews) {
            val visibility = if (id in hidden) View.GONE else View.VISIBLE
            views.forEach { it.visibility = visibility }
        }
        if (isRound) {
            val content = scrollContent!!
            var firstVisible = true
            for (id in order) {
                val views = settingsRowViews[id] ?: continue
                for (view in views) {
                    content.removeView(view)
                    content.addView(view)
                }
                // First visible row needs no divider above it.
                if (views.size > 1) {
                    views.first().visibility =
                        if (id in hidden || firstVisible) View.GONE else View.VISIBLE
                }
                if (id !in hidden) firstVisible = false
            }
        } else {
            var index = 0
            for (id in order) {
                val views = settingsRowViews[id] ?: continue
                if (id in hidden) continue
                val top = 60 + index++ * 48
                for (view in views) {
                    (view.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                        lp.topMargin = top
                        view.layoutParams = lp
                    }
                }
            }
        }
    }

    // Round panel: keep dialogs inside the circle instead of the default
    // near-full-width window whose corners/buttons fall outside it.
    private fun AlertDialog.fitRoundWindow(): AlertDialog {
        if (isRound) window?.setLayout(336, WindowManager.LayoutParams.WRAP_CONTENT)
        return this
    }

    private fun AlertDialog.Builder.showChatDialog(): AlertDialog {
        val dialog = show().fitRoundWindow().apply {
            getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(mint)
            getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.WHITE)
            getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(mint)
            setOnDismissListener { if (chatDialog === it) chatDialog = null }
        }
        chatDialog = dialog
        return dialog
    }

    /** Full-width dialog action (register/create) that wraps instead of
     *  truncating in the round dialog's button row. */
    private fun chatDialogAction(text: String, action: () -> Unit): TextView =
        label(text, 16, true).apply {
            setTextColor(mint)
            background = roundedBg(0x12FFFFFF, 24f, 0x2BFFFFFF, 1)
            setPadding(16, 8, 16, 8)
            minHeight = 48
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setAutoSizeTextTypeUniformWithConfiguration(
                12, 16, 1, TypedValue.COMPLEX_UNIT_PX,
            )
            setOnClickListener { action() }
        }

    private fun validChatName(name: String): Boolean {
        val key = name.trim()
        return key.length in 1..32 && !ChatTargets.isMain(key) &&
            !key.equals(getString(R.string.chat_main), ignoreCase = true) &&
            !key.equals(getString(R.string.chat_main_full), ignoreCase = true) &&
            key.none { it.isISOControl() }
    }

    private fun showChatPicker() {
        val state = EchoMuseRuntime.state.value
        val chats = state.chats ?: return
        val keys = listOf(ChatTargets.MAIN) + chats.threads.keys
        val mainLabel = getString(R.string.chat_main)
        val defaultLabel = getString(R.string.chat_default_label)
        // The selected destination is the default for future calls: mark
        // it with both the radio check and an explicit ✓ + default label,
        // so "which one is in effect" never has to be guessed.
        val labels = keys.map { key ->
            SettingsLayoutPolicy.chatPickerLabel(
                name = if (key == ChatTargets.MAIN) mainLabel else key,
                selected = key == chats.selected,
                defaultLabel = defaultLabel,
                kindLabel = if (key != ChatTargets.MAIN && key == mainLabel) {
                    getString(R.string.chat_side_label)
                } else null,
            )
        }
        var dialog: AlertDialog? = null
        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            adapter = object : ArrayAdapter<String>(
                this@MainActivity,
                android.R.layout.simple_list_item_single_choice,
                labels,
            ) {
                override fun getView(
                    position: Int,
                    convertView: View?,
                    parent: android.view.ViewGroup,
                ): View = (super.getView(position, convertView, parent) as TextView).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f)
                    minHeight = 52
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setAutoSizeTextTypeUniformWithConfiguration(
                        12, 16, 1, TypedValue.COMPLEX_UNIT_PX,
                    )
                }
            }
            setItemChecked(keys.indexOf(chats.selected), true)
            setOnItemClickListener { _, _, index, _ ->
                dialog?.dismiss()
                if (keys[index] != chats.selected) {
                    applyChat(state.pairedOwnerKey, keys[index])
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 4)
            addView(label(getString(R.string.dialog_chat_picker_message), 15).apply {
                gravity = Gravity.START
                setTextColor(0xFFB4C1DF.toInt())
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(
                list,
                LinearLayout.LayoutParams(
                    MATCH_PARENT,
                    minOf(keys.size * 52, 156),
                ).apply { topMargin = 8 },
            )
            // Register-existing first and full-width: an app/browser
            // subchat only appears above after this step, and the long
            // label must not truncate in a three-button dialog row.
            addView(
                chatDialogAction(getString(R.string.dialog_chat_register_button)) {
                    dialog?.dismiss()
                    showRegisterChat(state.pairedOwnerKey)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                    .apply { topMargin = 8 },
            )
            addView(
                chatDialogAction(getString(R.string.dialog_chat_new_button)) {
                    dialog?.dismiss()
                    showNewChat(state.pairedOwnerKey)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                    .apply { topMargin = 8 },
            )
        }
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_chat_picker_title))
            .setView(content)
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    // Wake routing picker: no routing, a profile (A/B) alone, or a profile
    // plus one of its registered chats. Chat candidates come from each
    // profile's own registrations, read without switching to it.
    private fun showWakeRoutePicker(source: WakeSource) {
        val state = EchoMuseRuntime.state.value
        val current = state.wakeRoutes.routeFor(source)
        val noneLabel = getString(R.string.settings_wake_route_none)
        val mainLabel = getString(R.string.chat_main)
        val options = mutableListOf(WakeRoute())
        for (slot in listOf("A", "B")) {
            options += WakeRoute(profileSlot = slot)
            val names = EchoMuseRuntime.chatNamesForSlot(slot).orEmpty()
            for (name in names) {
                options += WakeRoute(profileSlot = slot, chatName = name)
            }
        }
        val labels = options.map { it.summary(noneLabel, mainLabel) }
        var dialog: AlertDialog? = null
        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            adapter = object : ArrayAdapter<String>(
                this@MainActivity,
                android.R.layout.simple_list_item_single_choice,
                labels,
            ) {
                override fun getView(
                    position: Int,
                    convertView: View?,
                    parent: android.view.ViewGroup,
                ): View = (super.getView(position, convertView, parent) as TextView).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f)
                    minHeight = 52
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setAutoSizeTextTypeUniformWithConfiguration(
                        12, 16, 1, TypedValue.COMPLEX_UNIT_PX,
                    )
                }
            }
            val selected = options.indexOf(current)
            if (selected >= 0) setItemChecked(selected, true)
            setOnItemClickListener { _, _, index, _ ->
                dialog?.dismiss()
                if (options[index] != current) {
                    try {
                        EchoMuseRuntime.setWakeRoute(source, options[index])
                    } catch (e: CommandFailure) {
                        Toast.makeText(
                            this@MainActivity, e.message.orEmpty(), Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 4)
            addView(label(getString(R.string.dialog_wake_route_message), 15).apply {
                gravity = Gravity.START
                setTextColor(0xFFB4C1DF.toInt())
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(
                list,
                LinearLayout.LayoutParams(
                    MATCH_PARENT,
                    minOf(options.size * 52, 208),
                ).apply { topMargin = 8 },
            )
        }
        val phrase = when (source) {
            WakeSource.STANDARD -> getString(R.string.wake_default)
            WakeSource.CUSTOM -> state.customWakeName
                ?: EchoMuseRuntime.requireWakeEngine().store.library
                    .primaryCustomProfile()?.name
                ?: getString(R.string.cw_custom_label)
        }
        dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_wake_route_title, phrase))
            .setView(content)
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
    }

    // Existing side chats (created in the app/browser) cannot be listed by
    // the SDK; register one by ID here, or ask Muse to push
    // chat.register_existing. Registering also selects it, so it becomes
    // the ✓ default destination for future calls; no message is sent.
    // Basic input errors keep the dialog open with the reason shown,
    // instead of closing and leaving only a toast behind.
    private fun showRegisterChat(owner: String) {
        val nameInput = EditText(this).apply {
            hint = getString(R.string.dialog_register_chat_name_hint)
            setSingleLine()
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val idInput = EditText(this).apply {
            hint = getString(R.string.dialog_register_chat_id_hint)
            setSingleLine()
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val errorLabel = label("", 14).apply {
            gravity = Gravity.START
            setTextColor(0xFFFF949A.toInt())
            visibility = View.GONE
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_register_chat_title))
            .setMessage(getString(R.string.dialog_register_chat_message))
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 8, 24, 0)
                addView(nameInput, MATCH_PARENT, WRAP_CONTENT)
                addView(idInput, MATCH_PARENT, WRAP_CONTENT)
                addView(errorLabel, MATCH_PARENT, WRAP_CONTENT)
            })
            .setPositiveButton(getString(R.string.dialog_register_chat_confirm), null)
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = nameInput.text.toString().trim()
            val id = idInput.text.toString().trim().lowercase()
            val canonicalId = try {
                UUID.fromString(id).toString()
            } catch (_: Exception) {
                null
            }
            when {
                !validChatName(name) -> {
                    errorLabel.text = getString(R.string.dialog_register_chat_error_name)
                    errorLabel.visibility = View.VISIBLE
                    nameInput.requestFocus()
                }
                canonicalId == null || canonicalId != id -> {
                    errorLabel.text = getString(R.string.dialog_register_chat_error_id)
                    errorLabel.visibility = View.VISIBLE
                    idInput.requestFocus()
                }
                else -> {
                    dialog.dismiss()
                    applyChat(owner, name, ChatAction.REGISTER_AND_SELECT, id)
                }
            }
        }
    }

    private fun showNewChat(owner: String) {
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_new_chat_hint)
            setSingleLine()
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val errorLabel = label("", 14).apply {
            gravity = Gravity.START
            setTextColor(0xFFFF949A.toInt())
            visibility = View.GONE
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_new_chat_title))
            .setMessage(getString(R.string.dialog_new_chat_message, getString(R.string.chat_first_message)))
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 8, 24, 0)
                addView(input, MATCH_PARENT, WRAP_CONTENT)
                addView(errorLabel, MATCH_PARENT, WRAP_CONTENT)
            })
            .setPositiveButton(getString(R.string.dialog_new_chat_confirm), null)
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .showChatDialog()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = input.text.toString().trim()
            if (!validChatName(name)) {
                errorLabel.text = getString(R.string.dialog_new_chat_error_name)
                errorLabel.visibility = View.VISIBLE
                input.requestFocus()
            } else {
                dialog.dismiss()
                applyChat(owner, name, ChatAction.CREATE_AND_SELECT)
            }
        }
    }

    private fun applyChat(owner: String, name: String, action: ChatAction = ChatAction.SELECT, threadId: String = "") {
        uiScope.launch {
            try {
                EchoMuseRuntime.changeChat(owner, name, action, threadId = threadId)
            } catch (e: CommandFailure) {
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTokenInputDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }
        val counterText = TextView(this).apply {
            text = getString(R.string.dialog_token_counter_initial)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF94A3B8.toInt())
        }
        val input = EditText(this).apply {
            hint = "mgst_..."
            setText("mgst_")
            setSelection(text.length)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val str = s?.toString()?.trim() ?: ""
                    val ok = GadgetStateStore.isValidSdkToken(str)
                    counterText.text = getString(
                        if (ok) R.string.dialog_token_counter_valid else R.string.dialog_token_counter_progress,
                        str.length,
                    )
                    counterText.setTextColor(if (ok) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
                }
            })
        }
        container.addView(counterText)
        container.addView(input)

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_token_title))
            .setView(container)
            .setPositiveButton(getString(R.string.dialog_save)) { _, _ ->
                val res = EchoMuseRuntime.setSdkToken(input.text.toString())
                if (res.isFailure) {
                    val errMsg = when (val ex = res.exceptionOrNull()) {
                        is IllegalArgumentException, null -> getString(R.string.dialog_token_error_fallback)
                        else -> ex.message ?: getString(R.string.dialog_token_error_fallback)
                    }
                    AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle(getString(R.string.dialog_token_error_title))
                        .setMessage(errMsg)
                        .setPositiveButton(getString(R.string.dialog_retry_input)) { _, _ -> showTokenInputDialog() }
                        .setNegativeButton(getString(R.string.dialog_cancel), null)
                        .show().fitRoundWindow()
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show().fitRoundWindow()
    }

    private fun updateClockText() {
        if (!::clockTextView.isInitialized) return
        // This fork already forces ja-JP (see attachBaseContext), and rook
        // LineageOS may keep the device timezone at UTC, which made the
        // standby clock show UTC (e.g. 15:34 at 00:34 JST). Pin the clock
        // to Asia/Tokyo so it is correct regardless of the device setting.
        val now = LocalDateTime.now(ZoneId.of("Asia/Tokyo"))
        val timeText = if (currentSpace?.showSeconds == true) {
            DateTimeFormatter.ofPattern("HH:mm:ss").format(now)
        } else {
            TIME_FMT.format(now)
        }
        val dateText = DateTimeFormatter.ofPattern(getString(if (isRound) R.string.standby_date_pattern else R.string.standby_date_pattern_wide), Locale.getDefault()).format(now)
        if (clockTextView.text.toString() != timeText) {
            clockTextView.text = timeText
        }
        if (dateTextView.text.toString() != dateText) {
            dateTextView.text = dateText
        }
        weekdayTextView?.let { view ->
            val weekday = DateTimeFormatter.ofPattern("EEEE", Locale.getDefault()).format(now)
            if (view.text.toString() != weekday) view.text = weekday
        }
        if (now.minute != lastWeatherMinute) {
            lastWeatherMinute = now.minute
            refreshWeather()
        }
    }

    private var lastWeatherMinute = -1

    private fun refreshWeather() {
        if (!Weather.isConfigured(this)) {
            // Say why it is blank instead of a bare --°: set the place in
            // settings > Weather place, or in the Space weather locations
            // (a 現在地 entry needs a query or coordinates there).
            weatherIconView?.text = "☁\n--°"
            weatherDetailView?.text = getString(R.string.weather_placeholder)
            skyBackgroundView?.setWeather(null)
            return
        }
        uiScope.launch {
            val now = withContext(Dispatchers.IO) {
                if (Weather.atHome(this@MainActivity)) {
                    Weather.fetch(this@MainActivity, Locale.getDefault().language)
                } else null
            }
            skyBackgroundView?.setWeather(now)
            if (now != null && !now.tempC.isNaN()) {
                weatherIconView?.text = "${now.icon}\n${now.tempC.toInt()}°"
                weatherDetailView?.text = weatherDetailText(now)
            }
        }
    }


    private fun weatherDetailText(now: Weather.Now): String {
        val lines = mutableListOf<String>()
        lines += "${now.icon} ${now.tempC.toInt()}°C" +
            if (now.place.isNotEmpty()) "  ${now.place}" else ""
        val feels = now.apparentC?.let {
            getString(R.string.weather_apparent, it.toInt())
        }
        val humidity = now.humidityPercent?.let {
            getString(R.string.weather_humidity, it)
        }
        listOfNotNull(feels, humidity).takeIf { it.isNotEmpty() }
            ?.let { lines += it.joinToString(" · ") }
        if (now.todayMaxC != null && now.todayMinC != null) {
            var line = getString(
                R.string.weather_range, now.todayMaxC.toInt(), now.todayMinC.toInt(),
            )
            now.precipProbToday?.let {
                line += " · " + getString(R.string.weather_precip, it)
            }
            lines += line
        }
        now.windKmh?.let { kmh ->
            var line = getString(R.string.weather_wind, kmh.toInt())
            now.windDirDeg?.let { deg ->
                val dirs = getString(R.string.weather_wind_dirs).split(",")
                if (dirs.size == 8) {
                    line += " " + dirs[(((deg % 360) + 22.5) / 45).toInt() % 8]
                }
            }
            lines += line
        }
        if (now.hourly.isNotEmpty()) {
            lines += now.hourly.joinToString("  ") { h ->
                val prob = h.precipProb?.let { " $it%" } ?: ""
                getString(
                    R.string.weather_hour, h.hour,
                    Weather.iconFor(h.code, h.hour in 6..17), h.tempC.toInt(),
                ) + prob
            }
        }
        if (now.tomorrowMaxC != null && now.tomorrowMinC != null) {
            var line = getString(
                R.string.weather_tomorrow,
                now.tomorrowCode?.let { Weather.iconFor(it, true) } ?: "",
                now.tomorrowMaxC.toInt(), now.tomorrowMinC.toInt(),
            )
            now.precipProbTomorrow?.let {
                line += " · " + getString(R.string.weather_precip, it)
            }
            lines += line
        }
        val sunFmt = DateTimeFormatter.ofPattern("HH:mm")
        val zone = ZoneId.of("Asia/Tokyo")
        val sunrise = now.sunriseMs?.let {
            "☀ " + sunFmt.format(java.time.Instant.ofEpochMilli(it).atZone(zone))
        }
        val sunset = now.sunsetMs?.let {
            "☾ " + sunFmt.format(java.time.Instant.ofEpochMilli(it).atZone(zone))
        }
        listOfNotNull(sunrise, sunset).takeIf { it.isNotEmpty() }
            ?.let { lines += it.joinToString(" · ") }
        return lines.joinToString("\n")
    }

    private fun showWeatherSettingsDialog() {
        val p = Weather.prefs(this)
        fun field(hintRes: Int, value: String?, numeric: Boolean = false) = EditText(this).apply {
            hint = getString(hintRes)
            setText(value ?: "")
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        }
        val city = field(R.string.weather_city_hint, p.getString("weather_city", ""))
        val lat = field(R.string.weather_lat_hint, p.getString("weather_lat", ""), numeric = true)
        val lon = field(R.string.weather_lon_hint, p.getString("weather_lon", ""), numeric = true)
        val ssids = field(R.string.weather_ssids_hint, p.getString("weather_home_ssids", ""))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(city); addView(lat); addView(lon); addView(ssids)
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.settings_row_weather))
            .setMessage(getString(R.string.weather_settings_note))
            .setView(box)
            .setPositiveButton(getString(R.string.dialog_save)) { _, _ ->
                p.edit()
                    .putString("weather_city", city.text.toString().trim())
                    .putString("weather_lat", lat.text.toString().trim())
                    .putString("weather_lon", lon.text.toString().trim())
                    .putString("weather_home_ssids", ssids.text.toString().trim())
                    .apply()
                Weather.clearCache(this)
                lastWeatherMinute = -1
                refreshWeather()
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show().fitRoundWindow()
    }


    // --- Camera operation check (docs/camera-check.md) ---
    // Metadata (count/permission) is shown first; the camera itself is
    // opened only when the user taps Start here, with a visible running
    // indicator, and the single test frame is discarded unsaved/unsent.
    private fun updateCameraStatusLabel() {
        val label = cameraStatusLabel ?: return
        val probe = jp.nuits.echomuse.service.CameraCheck.probe(this)
        label.text = when (probe.state) {
            jp.nuits.echomuse.service.CameraCheckPolicy.State.NO_CAMERA -> "0"
            jp.nuits.echomuse.service.CameraCheckPolicy.State.PERMISSION_NEEDED ->
                getString(R.string.camera_perm_needed)
            else -> "${probe.cameraCount}"
        }
    }

    private fun showCameraCheckDialog() {
        val probe = jp.nuits.echomuse.service.CameraCheck.probe(this)
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.camera_check_title))
            .setMessage(getString(
                R.string.camera_check_intro, probe.cameraCount,
                getString(if (probe.permissionGranted) R.string.camera_perm_granted
                    else R.string.camera_perm_needed)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(getString(R.string.camera_check_start), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!probe.permissionGranted && probe.cameraCount > 0) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
                    dialog.setMessage(getString(R.string.camera_result_permission))
                    return@setOnClickListener
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                dialog.setMessage(getString(R.string.camera_check_running))
                jp.nuits.echomuse.service.CameraCheck.runFrameTest(this) { result ->
                    runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        dialog.setMessage(when (result.state) {
                            jp.nuits.echomuse.service.CameraCheckPolicy.State.NO_CAMERA ->
                                getString(R.string.camera_result_none)
                            jp.nuits.echomuse.service.CameraCheckPolicy.State.PERMISSION_NEEDED ->
                                getString(R.string.camera_result_permission)
                            jp.nuits.echomuse.service.CameraCheckPolicy.State.FRAME_OK ->
                                getString(R.string.camera_result_ok, result.width, result.height)
                            jp.nuits.echomuse.service.CameraCheckPolicy.State.TIMEOUT ->
                                getString(R.string.camera_result_timeout, result.detail)
                            else -> getString(R.string.camera_result_failed, result.detail)
                        })
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        updateCameraStatusLabel()
                    }
                }
            }
        }
        dialog.show()
    }

    // --- Space settings application (docs/space-settings-sync.md) ---

    private fun registerSpaceElement(
        id: String,
        view: View,
        textView: TextView?,
        parentOffsetX: Int = 0,
        parentOffsetY: Int = 0,
    ) {
        spaceElementViews[id] = view
        if (textView != null) spaceElementTextViews[id] = textView
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        spaceElementDefaults[id] = ElementDefault(
            parentOffsetX = parentOffsetX,
            parentOffsetY = parentOffsetY,
            x = lp.leftMargin, y = lp.topMargin,
            w = lp.width, h = lp.height,
            textSizePx = textView?.textSize ?: 0f,
            alpha = view.alpha,
            typeface = textView?.typeface,
        )
    }

    private fun swipePageIds(): List<String> =
        currentSpace?.swipePages ?: listOf("weather", "radio")

    /**
     * Re-read the stored Space settings and apply them to the standby
     * layout. With no settings stored, every element returns to its
     * captured default, so the pre-sync appearance is unchanged.
     * Element position/size are applied on the round panel only (the Space
     * design canvas is the 480x480 round standby); visibility, opacity,
     * font, pages, alarm badge, seconds and indicator apply on both.
     */
    private fun applySpaceSettings() {
        val data = SpaceSettings.current(this)
        currentSpace = data
        nightClockConfig = NightClockStore.effective(this, data?.nightClock)
        lastAppliedDimLevel = null
        val revision = data?.revision ?: -1L
        val revisionChanged = revision != lastAppliedSpaceRevision
        lastAppliedSpaceRevision = revision
        for ((id, view) in spaceElementViews) {
            restoreSpaceElement(id, view)
            val element = data?.elements?.get(id)
            if (element != null && data != null) applySpaceElement(id, view, element, data)
        }
        // Keep the current page if it still exists, else back to the clock.
        val pages = swipePageIds()
        if (currentPageIndex >= pages.size) currentPageIndex = -1
        showPage(currentPageIndex)
        updateSpaceVisibility(EchoMuseRuntime.state.value)
        updateClockText()
        if (revisionChanged) {
            // A new weather place may have arrived with the settings.
            lastWeatherMinute = -1
            refreshWeather()
            // Settings row order/language/volume sliders mirror the
            // Space: rebuild the gear screen (preserving visibility) so
            // the new revision is reflected without an app restart.
            // Skipped on the very first apply during buildLayout.
            if (::settingsOverlay.isInitialized &&
                ::rootFrame.isInitialized &&
                settingsOverlay.parent === rootFrame &&
                lastBuiltSettingsRevision != Long.MIN_VALUE &&
                lastBuiltSettingsRevision != revision
            ) {
                val wasVisible = settingsOverlay.visibility == View.VISIBLE
                val index = rootFrame.indexOfChild(settingsOverlay)
                rootFrame.removeView(settingsOverlay)
                settingsOverlay = buildSettingsOverlay()
                settingsOverlay.visibility =
                    if (wasVisible) View.VISIBLE else View.GONE
                rootFrame.addView(
                    settingsOverlay, index,
                    FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
                )
                renderSettings(EchoMuseRuntime.state.value)
            }
            lastBuiltSettingsRevision = revision
        }
        spaceStatusLabel?.let { updateSpaceStatusLabel(it) }
    }

    private fun restoreSpaceElement(id: String, view: View) {
        val def = spaceElementDefaults[id] ?: return
        (view.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.leftMargin = def.x; lp.topMargin = def.y
            lp.width = def.w; lp.height = def.h
            view.layoutParams = lp
        }
        view.alpha = def.alpha
        view.visibility = if (id == "alarmBadge") View.GONE else View.VISIBLE
        spaceElementTextViews[id]?.let { text ->
            if (def.textSizePx > 0f) {
                text.setTextSize(TypedValue.COMPLEX_UNIT_PX, def.textSizePx)
            }
            text.typeface = def.typeface
        }
    }

    private fun applySpaceElement(
        id: String,
        view: View,
        element: SpaceElement,
        data: SpaceSettingsData,
    ) {
        val def = spaceElementDefaults[id] ?: return
        if (isRound) {
            // Canvas coordinates: pixels on 480x480, or percents of it.
            val canvas = resources.displayMetrics.widthPixels.toFloat()
            fun coord(value: Double?): Int? = value?.let {
                val px = if (data.elementsArePercent) it / 100.0 * canvas
                else it / 480.0 * canvas
                px.toInt()
            }
            (view.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                coord(element.x)?.let { lp.leftMargin = it - def.parentOffsetX }
                coord(element.y)?.let { lp.topMargin = it - def.parentOffsetY }
                coord(element.w)?.let { lp.width = it.coerceIn(8, 540) }
                coord(element.h)?.let { lp.height = it.coerceIn(8, 540) }
                if (element.w == null && element.h == null && element.size != null &&
                    spaceElementTextViews[id] == null
                ) {
                    val side = (coord(element.size) ?: lp.width).coerceIn(8, 540)
                    lp.width = side; lp.height = side
                }
                lp.leftMargin = lp.leftMargin.coerceIn(-160, 520)
                lp.topMargin = lp.topMargin.coerceIn(-160, 520)
                if (id == "brand") {
                    // The chat-name + mic row must stay inside the round
                    // safe area even if Space coordinates put it on the
                    // top chord, where the mic icon gets clipped.
                    val scale = canvas / 480f
                    lp.topMargin = lp.topMargin.coerceAtLeast((18 * scale).toInt())
                    val dy = 240f - lp.topMargin / scale
                    val half = kotlin.math.sqrt(
                        (240f * 240f - dy * dy).coerceAtLeast(0f),
                    )
                    val minX = ((240f - half + 6f) * scale).toInt()
                    val maxRight = ((240f + half - 6f) * scale).toInt()
                    if (lp.leftMargin < minX) lp.leftMargin = minX
                    if (lp.leftMargin + lp.width > maxRight) {
                        lp.leftMargin = (maxRight - lp.width).coerceAtLeast(minX)
                    }
                }
                view.layoutParams = lp
            }
        }
        element.opacity?.let { opacity ->
            // Keep the settings gear findable even at opacity 0.
            view.alpha = if (id == "gear") opacity.coerceAtLeast(0.15f) else opacity
        }
        spaceElementTextViews[id]?.let { text ->
            element.size?.let { size ->
                text.setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    size.toFloat().coerceIn(8f, 180f),
                )
            }
            val family = when (element.font?.lowercase()) {
                null, "", "sans", "sans-serif", "default" -> null
                "serif" -> "serif"
                "mono", "monospace" -> "monospace"
                "light" -> "sans-serif-light"
                "condensed" -> "sans-serif-condensed"
                "cursive" -> "cursive"
                else -> element.font
            }
            val base = family?.let { Typeface.create(it, Typeface.NORMAL) }
                ?: def.typeface ?: Typeface.DEFAULT
            text.typeface = element.weight?.let { weight ->
                try {
                    Typeface.create(base, weight, false)
                } catch (_: Exception) {
                    if (weight >= 600) Typeface.create(base, Typeface.BOLD) else base
                }
            } ?: base
        }
    }

    private fun spaceShowWhenMatches(showWhen: String?, st: EchoMuseUiState): Boolean =
        when (showWhen?.trim()?.lowercase()) {
            null, "", "always", "standby" -> true
            "never", "hidden", "off" -> false
            "night", "nightdim", "dim" -> st.nightDimEnabled
            "day", "daytime" -> !st.nightDimEnabled
            "alarm" -> currentSpace?.alarmEnabled == true &&
                currentSpace?.alarmTime != null
            // Unknown conditions never hide an element unexpectedly.
            else -> true
        }

    /** Visibility from element.visible / showWhen, plus the alarm badge. */
    private fun updateSpaceVisibility(st: EchoMuseUiState) {
        val data = currentSpace
        for ((id, view) in spaceElementViews) {
            if (id == "alarmBadge") continue
            val element = data?.elements?.get(id)
            // The gear is the only way into Settings; never hide it fully.
            val visible = id == "gear" || element == null ||
                (element.visible && spaceShowWhenMatches(element.showWhen, st))
            val target = if (visible) View.VISIBLE else View.GONE
            if (view.visibility != target) view.visibility = target
        }
        val badge = alarmBadgeView ?: return
        val element = data?.elements?.get("alarmBadge")
        val show = data?.alarmShowOnClock == true &&
            data.alarmTime != null &&
            data.alarmEnabled != false &&
            (element == null ||
                (element.visible && spaceShowWhenMatches(element.showWhen, st)))
        if (show) {
            val text = "⏰ " + data!!.alarmTime +
                (data.alarmLabel?.let { " $it" } ?: "")
            if (badge.text.toString() != text) badge.text = text
        }
        val target = if (show) View.VISIBLE else View.GONE
        if (badge.visibility != target) badge.visibility = target
    }

    /** Weather icon tap: open the weather page even if swipe pages omit it. */
    private fun showWeatherPage() {
        val index = swipePageIds().indexOf("weather")
        if (index >= 0) {
            showPage(index)
            return
        }
        currentPageIndex = -1
        if (!::weatherPanel.isInitialized) return
        weatherPanel.visibility = View.VISIBLE
        pagePanel.visibility = View.GONE
        if (::radioPanel.isInitialized) radioPanel.visibility = View.GONE
        lastWeatherMinute = -1
        refreshWeather()
        updatePageIndicator()
    }

    private fun showPage(index: Int) {
        val pages = swipePageIds()
        currentPageIndex = index.coerceIn(-1, pages.size - 1)
        val pageId = pages.getOrNull(currentPageIndex)
        if (!::weatherPanel.isInitialized) return
        weatherPanel.visibility =
            if (pageId == "weather") View.VISIBLE else View.GONE
        if (::radioPanel.isInitialized) {
            radioPanel.visibility =
                if (pageId == "radio") View.VISIBLE else View.GONE
        }
        pagePanel.visibility =
            if (pageId != null && pageId != "weather" && pageId != "radio")
                View.VISIBLE else View.GONE
        if (pageId == "radio") {
            refreshRadioPanel()
            if (!radioStationsLoaded) loadRadioStations(null)
        } else if (pageId == "weather") {
            lastWeatherMinute = -1
            refreshWeather()
        } else if (pageId != null) {
            pageTitleView?.text = pageTitle(pageId)
            pageBodyView?.text = pageBody(pageId)
        }
        updatePageIndicator()
    }

    private fun pageTitle(pageId: String): String {
        val resId = when (pageId) {
            "schedule" -> R.string.page_schedule
            "alarm" -> R.string.page_alarm
            "radio" -> R.string.page_radio
            "memo" -> R.string.page_memo
            "delivery" -> R.string.page_delivery
            "battery" -> R.string.page_battery
            "nowPlaying" -> R.string.page_now_playing
            "rainRadar" -> R.string.page_rain_radar
            "weather" -> R.string.weather_title
            else -> return pageId
        }
        return getString(resId)
    }

    private fun pageBody(pageId: String): String = when (pageId) {
        "alarm" -> currentSpace?.alarmTime?.let { time ->
            getString(
                R.string.page_alarm_body,
                "⏰ " + time + (currentSpace?.alarmLabel?.let { " $it" } ?: ""),
            )
        } ?: getString(R.string.page_alarm_none)
        "battery" -> {
            val manager = getSystemService(BatteryManager::class.java)
            val percent = manager?.getIntProperty(
                BatteryManager.BATTERY_PROPERTY_CAPACITY,
            ) ?: -1
            if (percent in 0..100) getString(R.string.page_battery_body, percent)
            else getString(R.string.page_placeholder)
        }
        else -> getString(R.string.page_placeholder)
    }

    private fun updatePageIndicator() {
        val indicator = pageIndicatorView ?: return
        val total = swipePageIds().size + 1
        val show = currentSpace?.pageIndicator == true && total > 1 &&
            ::standbyContainer.isInitialized && standbyContainer.isShown &&
            (!::settingsOverlay.isInitialized ||
                settingsOverlay.visibility != View.VISIBLE)
        indicator.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            indicator.text = (0 until total).joinToString(" ") {
                if (it == currentPageIndex + 1) "●" else "○"
            }
        }
    }

    private fun updateSpaceStatusLabel(label: TextView) {
        val data = currentSpace
        label.text = if (data == null) {
            getString(R.string.settings_space_none)
        } else {
            getString(
                R.string.settings_space_status,
                data.revision,
                data.updatedAt.ifBlank { "-" },
            )
        }
    }


    private fun presenceStatusText(st: EchoMuseUiState): String {
        val p = st.presence
        if (!presenceConfig.enabled) return getString(R.string.presence_off)
        val stateRes = when (p.state) {
            PresenceState.LIKELY_PRESENT -> R.string.presence_likely_present
            PresenceState.POSSIBLE -> R.string.presence_possible
            PresenceState.LIKELY_ABSENT -> R.string.presence_likely_absent
            PresenceState.UNKNOWN -> R.string.presence_unknown
            PresenceState.DISABLED -> R.string.presence_off
        }
        return getString(R.string.presence_status, getString(stateRes), (p.confidence * 100).toInt())
    }

    private fun showPresenceDialog() {
        var cfg = presenceConfig
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun addRow(labelRes: Int, value: () -> String, cycle: () -> Unit) {
            val tv = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(28, 18, 28, 18)
                fun refresh() { text = getString(labelRes) + "  " + value() }
                setOnClickListener {
                    cycle(); cfg = cfg.sanitized(); presenceConfig = cfg
                    PresenceStore.save(this@MainActivity, cfg)
                    refresh(); renderSettings(EchoMuseRuntime.state.value)
                    renderState(EchoMuseRuntime.state.value)
                }
                refresh()
            }
            list.addView(tv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun <T> next(values: List<T>, cur: T): T =
            values[(values.indexOf(cur).coerceAtLeast(0) + 1) % values.size]
        addRow(R.string.presence_enabled, { if (cfg.enabled) "ON" else "OFF" }) {
            cfg = cfg.copy(enabled = !cfg.enabled) }
        addRow(R.string.presence_sensitivity, { cfg.sensitivity.toString() }) {
            cfg = cfg.copy(sensitivity = next(listOf(1,2,3,4,5), cfg.sensitivity)) }
        addRow(R.string.presence_hold, { "${cfg.holdMinutes} min" }) {
            cfg = cfg.copy(holdMinutes = next(listOf(3,5,10,20,30,60), cfg.holdMinutes)) }
        addRow(R.string.presence_use_lux, { if (cfg.useLux) "ON" else "OFF" }) {
            cfg = cfg.copy(useLux = !cfg.useLux) }
        addRow(R.string.presence_show_indicator, { if (cfg.showIndicator) "ON" else "OFF" }) {
            cfg = cfg.copy(showIndicator = !cfg.showIndicator) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.settings_row_presence))
            .setMessage(getString(R.string.presence_note))
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton(getString(R.string.dialog_close), null)
            .show().fitRoundWindow()
    }

    /** Dark-room clock settings: tap a row to cycle its value; saved
     *  immediately as an on-device override (Space push can replace). */
    private fun showNightClockDialog() {
        var cfg = nightClockConfig
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fmtMinute(m: Int) = "%d:%02d".format(m / 60, m % 60)
        fun addRow(labelRes: Int, value: () -> String, cycle: () -> Unit) {
            val tv = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(28, 18, 28, 18)
                fun refresh() { text = getString(labelRes) + "  " + value() }
                setOnClickListener {
                    cycle(); cfg = cfg.sanitized()
                    NightClockStore.save(this@MainActivity, cfg)
                    refreshNightClockConfig(); refresh()
                    if (::rootFrame.isInitialized) renderState(EchoMuseRuntime.state.value)
                }
                refresh()
            }
            list.addView(tv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun <T> next(values: List<T>, cur: T): T =
            values[(values.indexOf(cur).coerceAtLeast(0) + 1) % values.size]
        addRow(R.string.night_clock_enabled, { if (cfg.enabled) "ON" else "OFF" }) {
            cfg = cfg.copy(enabled = !cfg.enabled) }
        addRow(R.string.night_clock_enter, { "%.0f lux".format(cfg.enterLux) }) {
            cfg = cfg.copy(enterLux = next(listOf(0f,2f,5f,10f,20f,30f,50f), cfg.enterLux)) }
        addRow(R.string.night_clock_exit, { "%.0f lux".format(cfg.exitLux) }) {
            cfg = cfg.copy(exitLux = next(listOf(5f,10f,25f,50f,80f,120f), cfg.exitLux)) }
        addRow(R.string.night_clock_delay, { "${cfg.delaySeconds}s" }) {
            cfg = cfg.copy(delaySeconds = next(listOf(0,3,10,30,60), cfg.delaySeconds)) }
        addRow(R.string.night_clock_brightness, { "${cfg.brightnessPercent}%" }) {
            cfg = cfg.copy(brightnessPercent = next(listOf(2,5,10,15,25,40), cfg.brightnessPercent)) }
        addRow(R.string.night_clock_override, { "${cfg.overrideMinutes} min" }) {
            cfg = cfg.copy(overrideMinutes = next(listOf(1,5,15,30,60,120), cfg.overrideMinutes)) }
        addRow(R.string.night_clock_schedule, {
            if (cfg.scheduleEnabled) fmtMinute(cfg.scheduleStartMinute) + "-" + fmtMinute(cfg.scheduleEndMinute)
            else "OFF" }) { cfg = cfg.copy(scheduleEnabled = !cfg.scheduleEnabled) }
        addRow(R.string.night_clock_start, { fmtMinute(cfg.scheduleStartMinute) }) {
            cfg = cfg.copy(scheduleStartMinute = (cfg.scheduleStartMinute + 60) % 1440) }
        addRow(R.string.night_clock_end, { fmtMinute(cfg.scheduleEndMinute) }) {
            cfg = cfg.copy(scheduleEndMinute = (cfg.scheduleEndMinute + 60) % 1440) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.night_clock_title))
            .setMessage(getString(R.string.night_clock_note))
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton(getString(R.string.dialog_close), null)
            .show().fitRoundWindow()
    }

    /** Manual fallback: paste a getsettings result on the device itself. */
    private fun showSpaceImportDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_space_import_hint)
            minLines = 4
            maxLines = 8
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(getString(R.string.dialog_space_import_title))
            .setMessage(getString(R.string.dialog_space_import_note))
            .setView(FrameLayout(this).apply {
                setPadding(24, 8, 24, 0)
                addView(input, MATCH_PARENT, WRAP_CONTENT)
            })
            .setPositiveButton(getString(R.string.settings_action_import)) { _, _ ->
                try {
                    val payload = JSONObject(input.text.toString().trim())
                    // Physical presence on the device is the authorization,
                    // so a pasted import applies even if not newer. The
                    // next newer Space revision syncs over it as usual.
                    val result = SpaceSettings.apply(this, payload, force = true)
                    applySpaceSettings()
                    Toast.makeText(
                        this,
                        getString(
                            R.string.space_import_done,
                            result.optLong("revision", -1L),
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        this,
                        getString(R.string.space_import_failed, e.message ?: ""),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            .setNegativeButton(getString(R.string.dialog_cancel), null)
            .show().fitRoundWindow()
    }

    private fun scheduleAutoScrollResume() {
        lastAutoScrollResetJob?.cancel()
        lastAutoScrollResetJob = uiScope.launch {
            delay(4000L)
            userScrolledUp = false
            jumpLatestBtn.visibility = View.GONE
            captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun hasOpenOverlay(): Boolean =
        settingsOverlay.visibility == View.VISIBLE ||
            (::voiceFlow.isInitialized && voiceFlow.isOpen)

    private var rendering = false

    private fun renderState(st: EchoMuseUiState) {
        // Per-profile language: switching A/B applies that profile's
        // language (legacy global fallback when unset). The runtime has
        // already persisted the new active slot when this state arrives,
        // so recreating re-reads the right value in attachBaseContext.
        val previousProfile = lastRenderedProfile
        lastRenderedProfile = st.activeProfile
        if (previousProfile != null && previousProfile != st.activeProfile &&
            ProfileLanguage.current(this, st.activeProfile) !=
            Locale.getDefault().language
        ) {
            recreate()
            return
        }
        if (rendering) return
        rendering = true
        try {
            renderStateLocked(st)
        } finally {
            rendering = false
        }
    }

    private var lastAppliedDimLevel: Int? = null
    private var lastAppliedBrightness: Float? = null
    private var lastRenderedStage: ScreenStage? = null

    private fun renderStateLocked(st: EchoMuseUiState) {
        val stage = st.effectiveStage
        if (stage != ScreenStage.STANDBY || !st.isPaired) {
            chatDialog?.dismiss()
            if (::voiceFlow.isInitialized) voiceFlow.close(VoiceFlow.Exit.HOME)
            settingsOverlay.visibility = View.GONE
        }
        if (stage != lastRenderedStage) {
            lastRenderedStage = stage
            applyImmersiveFullscreen()
            if (stage == ScreenStage.CALL) {
                // Direct assignment: already inside renderState, and the
                // dim level below is computed after this, so the call
                // brightens in the same pass.
                settingsOverlay.visibility = View.GONE
                userScrolledUp = false
                jumpLatestBtn.visibility = View.GONE
                lastLiveVideoW = 0
                lastLiveVideoH = 0
            }
        }
        // Manual night mode always wins (except in a call, and including
        // over settings: it is explicit). Ambient auto-dim is milder,
        // standby-only, exempt while settings are open so they stay
        // readable, and suppressed during a daytime override. See
        // LightDimPolicy.dimLevel.
        val dimLevel = LightDimPolicy.dimLevel(
            manualNight = st.nightDimEnabled,
            isCall = stage == ScreenStage.CALL,
            isStandby = stage == ScreenStage.STANDBY,
            autoDim = autoDimEnabled,
            settingsOpen = ::settingsOverlay.isInitialized &&
                settingsOverlay.visibility == View.VISIBLE,
            autoSuppressed = autoDimSuppressed(),
        )
        val applyLowBrightness = dimLevel > 0
        // Window brightness alone was not reliably visible on rook
        // (beta.15: 0-4 lux yet standby looked normal), so auto-dim
        // also gets a black scrim scaled by the configured brightness.
        // Manual night keeps its stronger scrim. The scrim sits above
        // settings too, but dimLevel is 0 while settings are open
        // unless manual night is explicitly on.
        dimScrimView.visibility = if (dimLevel > 0) View.VISIBLE else View.GONE
        if (dimLevel > 0) {
            val alpha = if (dimLevel == 2) 0.40f
                else ((1f - nightClockConfig.brightness) * 0.65f).coerceIn(0.15f, 0.65f)
            dimScrimView.setBackgroundColor(
                ((alpha * 255).toInt() shl 24) or 0x000000,
            )
        }
        val targetBrightness = when (dimLevel) {
            2 -> 0.02f
            1 -> nightClockConfig.brightness
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (lastAppliedDimLevel != dimLevel || lastAppliedBrightness != targetBrightness) {
            lastAppliedDimLevel = dimLevel
            lastAppliedBrightness = targetBrightness
            val lp = window.attributes
            lp.screenBrightness = targetBrightness
            window.attributes = lp
        }

        val sig = when {
            st.callPhase == CallPhase.CONNECTING || st.callPhase == CallPhase.WAKING_VM ->
                PerimeterFrameView.SignalMode.CONNECTING
            st.callPhase == CallPhase.LISTENING -> PerimeterFrameView.SignalMode.LISTENING
            st.callPhase == CallPhase.THINKING -> PerimeterFrameView.SignalMode.THINKING
            st.callPhase == CallPhase.SPEAKING -> PerimeterFrameView.SignalMode.SPEAKING
            st.errorSeverity == ErrorSeverity.AUTH_REQUIRED -> PerimeterFrameView.SignalMode.ERROR
            st.errorSeverity == ErrorSeverity.NETWORK_WARNING -> PerimeterFrameView.SignalMode.WARNING
            else -> when (
                jp.nuits.echomuse.service.LedPatternPolicy.patternFor(
                    micMuted = st.softwareMicMuted || st.hardwareMicMuted,
                    notify = st.notifyStatus,
                    nowWallMs = System.currentTimeMillis(),
                )
            ) {
                jp.nuits.echomuse.service.LedPattern.MUTE_STEADY ->
                    PerimeterFrameView.SignalMode.MUTED
                jp.nuits.echomuse.service.LedPattern.CARD_DOUBLE_BLINK ->
                    PerimeterFrameView.SignalMode.NOTIFY_CARD
                jp.nuits.echomuse.service.LedPattern.IMPORTANT_SLOW_BLINK ->
                    PerimeterFrameView.SignalMode.NOTIFY_IMPORTANT
                jp.nuits.echomuse.service.LedPattern.INFO_PULSE ->
                    PerimeterFrameView.SignalMode.NOTIFY_INFO
                jp.nuits.echomuse.service.LedPattern.CARD_DIM_STATIC ->
                    PerimeterFrameView.SignalMode.NOTIFY_CARD_DIM
                jp.nuits.echomuse.service.LedPattern.IMPORTANT_DIM_STATIC ->
                    PerimeterFrameView.SignalMode.NOTIFY_IMPORTANT_DIM
                jp.nuits.echomuse.service.LedPattern.INFO_DIM_STATIC ->
                    PerimeterFrameView.SignalMode.NOTIFY_INFO_DIM
                jp.nuits.echomuse.service.LedPattern.OFF ->
                    if (PresenceLedPolicy.screenHint(st.presence, higherPriorityActive = false)) {
                        PerimeterFrameView.SignalMode.PRESENCE_DIM
                    } else PerimeterFrameView.SignalMode.OFF
            }
        }
        perimeterView.setSignal(sig, applyLowBrightness)
        skyBackgroundView?.setDimLevel(dimLevel)
        perimeterView.setCountdown(if (sig == PerimeterFrameView.SignalMode.LISTENING) st.hangupSeconds else 0)

        val showSuspended = stage == ScreenStage.STANDBY && st.suspendedVmId != null
        suspendedPanel.visibility = if (showSuspended) View.VISIBLE else View.GONE
        standbyContainer.visibility = if (stage == ScreenStage.STANDBY && !showSuspended) View.VISIBLE else View.GONE
        if (stage != ScreenStage.STANDBY || showSuspended) {
            notifyCardPanel.visibility = View.GONE
            weatherPanel.visibility = View.GONE
            pagePanel.visibility = View.GONE
            if (::radioPanel.isInitialized) radioPanel.visibility = View.GONE
            currentPageIndex = -1
        }
        updatePageIndicator()
        callContainer.visibility = if (stage == ScreenStage.CALL) View.VISIBLE else View.GONE
        setupContainer.visibility = if (stage == ScreenStage.SETUP) View.VISIBLE else View.GONE

        if (stage == ScreenStage.STANDBY) {
            val pending = st.pendingWakeEnrollment
            if (resumed && pending != null && st.isPaired && !voiceFlow.isOpen) {
                EchoMuseRuntime.consumePendingWakeEnrollment(pending.id)?.let { request ->
                    settingsOverlay.visibility = View.GONE
                    voiceFlow.continueFromCall(request)
                }
            }
        }

        val overlayOpen = hasOpenOverlay()
        if (stage != ScreenStage.STANDBY || showSuspended || overlayOpen) walk.stop()
        // Live H.264 and avatar clips share the hardware decoder, so release the clip first.
        if (stage == ScreenStage.SETUP || (stage == ScreenStage.CALL && st.videoCallEnabled) || overlayOpen) releaseClip()
        ensureStillBitmapLoaded(st.avatarAssets)

        when (stage) {
            ScreenStage.STANDBY -> if (!showSuspended) renderStandby(st, overlayOpen) else releaseClip()
            ScreenStage.CALL -> renderCall(st)
            ScreenStage.SETUP -> renderSetup(st)
        }
        if (settingsOverlay.visibility == View.VISIBLE) renderSettings(st)
    }

    private fun renderStandby(st: EchoMuseUiState, overlayOpen: Boolean = false) {
        updateSpaceVisibility(st)
        val label = when (val selected = st.chats?.selected) {
            ChatTargets.MAIN -> getString(R.string.app_name)
            null -> getString(R.string.standby_chat_load_error)
            else -> selected
        }
        if (chatLabel.text != label) chatLabel.text = label
        val muted = st.hardwareMicMuted || st.softwareMicMuted
        val blocked = muted && st.errorSeverity == ErrorSeverity.NONE
        standbyPrimaryCard.isEnabled = !blocked
        talk.isEnabled = !blocked
        val action = when (st.errorSeverity) {
            ErrorSeverity.AUTH_REQUIRED -> getString(R.string.standby_action_repair)
            ErrorSeverity.NETWORK_WARNING -> getString(R.string.standby_action_reconnect)
            else -> if (blocked) getString(if (st.softwareMicMuted) R.string.standby_action_unmute_tap else R.string.standby_action_unmute_top) else getString(R.string.standby_action_tap_to_talk)
        }
        if (talk.text != action) {
            talk.text = action
            val inset = if (blocked || st.errorSeverity != ErrorSeverity.NONE) 16 else if (isRound) 24 else 96
            talk.setPadding(inset, 0, inset, 0)
            talk.background = roundedBg(if (blocked) 0x20FFFFFF else mint, 37f)
            talk.setTextColor(if (blocked) Color.WHITE else ink)
            if (blocked || st.errorSeverity != ErrorSeverity.NONE) talk.setCompoundDrawables(null, null, null, null)
            else talk.icon(R.drawable.ic_mic, 30, ink)
        }
        if (micState.tag != muted) {
            micState.tag = muted
            micState.text = if (muted) getString(R.string.standby_mic_off) else ""
            micState.contentDescription = getString(if (muted) R.string.cd_mic_off_tap else R.string.cd_mic_on_tap)
            micState.setTextColor(0xFFFF949A.toInt())
            micState.icon(if (muted) R.drawable.ic_muted else R.drawable.ic_mic, 22,
                if (muted) 0xFFFF949A.toInt() else mint)
        }
        presenceIndicatorView?.let { indicator ->
            val p = st.presence
            indicator.visibility = if (p.enabled && p.showIndicator) View.VISIBLE else View.GONE
            if (indicator.visibility == View.VISIBLE) {
                indicator.text = getString(R.string.presence_indicator)
                indicator.setTextColor(when (p.state) {
                    PresenceState.LIKELY_PRESENT -> mint
                    PresenceState.POSSIBLE -> 0xFFF2C94C.toInt()
                    else -> 0xFF8FA3C8.toInt()
                })
                indicator.alpha = if (p.state == PresenceState.LIKELY_PRESENT) 0.95f else 0.65f
            }
        }
        // Sun whenever effectively dimmed (manual night or auto-dim not
        // under a daytime override): tapping it brightens. Moon when
        // bright: tapping it is manual night.
        val showSun = st.nightDimEnabled || (autoDimEnabled && !autoDimSuppressed())
        if (standbyNightBtn.tag != showSun) {
            standbyNightBtn.tag = showSun
            standbyNightBtn.icon(if (showSun) R.drawable.ic_sun else R.drawable.ic_moon, 26)
            standbyNightBtn.contentDescription = if (showSun) getString(R.string.cd_normal_brightness) else getString(R.string.cd_night_mode)
        }
        val work = st.workStatus?.takeIf { it.isActive(System.currentTimeMillis()) }
        val notify = st.notifyStatus?.takeIf { it.isShowing(System.currentTimeMillis()) }
        val notice = when {
            !st.linkConnected -> st.linkStatusText
            notify != null && notify.text.isNotEmpty() -> notify.text
            work != null && work.text.isNotEmpty() -> work.text
            else -> st.pinnedNotice
        }
        if (pinnedNoticeView.text.toString() != notice) pinnedNoticeView.text = notice
        // Tapping the displayed notify message snoozes it for a few
        // minutes (mic usable meanwhile); other notices are not tappable.
        val notifyShowing = notify != null && notice == notify.text && notify.text.isNotEmpty()
        pinnedNoticeView.isClickable = notifyShowing
        pinnedNoticeView.setOnClickListener(
            if (notifyShowing) View.OnClickListener { EchoMuseRuntime.snoozeNotify() } else null,
        )
        // Long work text scrolls within the round-safe chord; short text and
        // night-dim stay static with end ellipsis.
        val noticeWidth = pinnedNoticeView.width.takeIf { it > 0 } ?: if (isRound) 300 else 426
        val scroll = isRound && work != null && notice == work.text &&
            WorkStatusPolicy.shouldScroll(pinnedNoticeView.paint.measureText(notice), noticeWidth, st.nightDimEnabled)
        pinnedNoticeView.ellipsize = if (scroll) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
        pinnedNoticeView.marqueeRepeatLimit = -1
        pinnedNoticeView.isSelected = scroll
        renderNotifyCard(st)
        val otherSlot = if (st.activeProfile == "B") "A" else "B"
        val profileLabel = st.activeProfile + " ⇄"
        if (standbyProfileBtn.text != profileLabel) standbyProfileBtn.text = profileLabel
        standbyProfileBtn.contentDescription = getString(R.string.cd_standby_profile, st.activeProfile, otherSlot)
        val hasAvatar = st.errorSeverity == ErrorSeverity.NONE && st.avatarAssets.hasAnyMedia
        standbyPrimaryTitle.visibility = if (hasAvatar) View.GONE else View.VISIBLE
        if (hasAvatar) {
            if (loadedStillBitmap != null) {
                standbyAvatarImage.setImageBitmap(loadedStillBitmap)
                applyAvatarImageMatrix(standbyAvatarImage)
                standbyAvatarImage.visibility = View.VISIBLE
            } else {
                standbyAvatarImage.visibility = View.GONE
            }
            showClip(
                standbyAvatarVideo,
                if (WorkStatusPolicy.useWorkingClip(st.workStatus, System.currentTimeMillis())) {
                    st.avatarAssets.workingClip ?: st.avatarAssets.idleClip
                } else {
                    st.avatarAssets.idleClip
                },
                st.avatarAssets,
            )
            standbyPrimaryCard.setOnClickListener {
                EchoMuseRuntime.startVoiceCall()
            }
            standbyPrimaryCard.setOnLongClickListener(null)
        } else {
            releaseClip()
            standbyAvatarVideo.visibility = View.GONE
            standbyAvatarImage.visibility = View.GONE
            standbyPrimaryTitle.text = st.errorMessage.ifEmpty { st.museName } +
                if (st.errorSeverity == ErrorSeverity.NETWORK_WARNING) getString(R.string.standby_long_press_wifi) else ""
            standbyPrimaryCard.setOnClickListener {
                when (st.errorSeverity) {
                    ErrorSeverity.AUTH_REQUIRED -> EchoMuseRuntime.openSetupStep(2)
                    ErrorSeverity.NETWORK_WARNING -> EchoMuseRuntime.reconnectNow()
                    else -> EchoMuseRuntime.startVoiceCall()
                }
            }
            standbyPrimaryCard.setOnLongClickListener(null)
            if (st.errorSeverity == ErrorSeverity.NETWORK_WARNING) {
                standbyPrimaryCard.setOnLongClickListener {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                    true
                }
            }
        }
    }

    /**
     * Tappable notify card (docs/led-notification.md): title/body/buttons
     * pushed via status.set_notify. A tap records the result for
     * status.get_notify and clears the card; it cannot press a Muse
     * platform approval card.
     */
    private fun buildNotifyCardLayout(): FrameLayout {
        val panel = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(0x990A1024.toInt())
            isClickable = true
            // Tapping the message (outside the buttons) snoozes it.
            setOnClickListener { EchoMuseRuntime.snoozeNotify() }
        }
        val card = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = roundedBg(0xF21B2447.toInt(), 28f, 0x66FFC46B, 2)
            setPadding(r(36, 28), r(28, 22), r(36, 28), r(28, 22))
            isClickable = true
            setOnClickListener { EchoMuseRuntime.snoozeNotify() }
        }
        notifyCardTitle = label("", r(30, 26), bold = true).apply { gravity = Gravity.CENTER }
        notifyCardBody = label("", r(22, 19)).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFD7DEEF.toInt())
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
        notifyCardButtons = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        card.addView(notifyCardTitle, android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        card.addView(notifyCardBody, android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = r(14, 10)
        })
        card.addView(notifyCardButtons, android.widget.LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = r(22, 16)
        })
        panel.addView(card, FrameLayout.LayoutParams(r(620, 340), WRAP_CONTENT, Gravity.CENTER))
        return panel
    }

    private fun renderNotifyCard(st: EchoMuseUiState) {
        val notify = st.notifyStatus?.takeIf {
            it.isShowing(System.currentTimeMillis()) && it.hasCard
        }
        if (notify == null) {
            notifyCardPanel.visibility = View.GONE
            notifyCardRenderedKey = null
            return
        }
        notifyCardPanel.visibility = View.VISIBLE
        val key = listOf(notify.cardId, notify.title, notify.body,
            notify.actions.joinToString(",") { it.id + ":" + it.label }).joinToString("|")
        if (key == notifyCardRenderedKey) return
        notifyCardRenderedKey = key
        notifyCardTitle?.text = notify.title.ifEmpty {
            getString(R.string.notify_card_default_title)
        }
        notifyCardBody?.text = notify.body.ifEmpty { notify.text }
        notifyCardBody?.visibility =
            if (notifyCardBody?.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        val buttons = notifyCardButtons ?: return
        buttons.removeAllViews()
        val actions = notify.actions.ifEmpty {
            listOf(
                jp.nuits.echomuse.service.NotifyAction("ack", getString(R.string.notify_ack)),
                jp.nuits.echomuse.service.NotifyAction("later", getString(R.string.notify_later)),
            )
        }
        actions.forEachIndexed { index, action ->
            val btn = label(action.label, r(22, 20), bold = true).apply {
                gravity = Gravity.CENTER
                setTextColor(if (index == 0) ink else Color.WHITE)
                background = roundedBg(if (index == 0) mint else 0x33FFFFFF, 30f)
                setPadding(r(26, 18), r(14, 12), r(26, 18), r(14, 12))
                isClickable = true
                setOnClickListener { EchoMuseRuntime.answerNotifyCard(action.id) }
            }
            buttons.addView(btn, android.widget.LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (index > 0) leftMargin = r(16, 12)
            })
        }
    }

    private fun renderCall(st: EchoMuseUiState) {
        callName.text = st.museName
        callMode.text = when {
            !st.videoCallEnabled -> getString(R.string.call_mode_voice)
            st.liveVideoActive -> getString(R.string.call_mode_video_live)
            else -> getString(R.string.call_mode_video)
        }
        val countdown = st.callPhase == CallPhase.LISTENING && st.hangupSeconds > 0
        callHeaderText.setTextColor(if (countdown) 0xFFFFD38A.toInt() else mint)
        callHeaderText.text = when (st.callPhase) {
            CallPhase.CONNECTING -> getString(R.string.call_phase_connecting)
            CallPhase.WAKING_VM -> getString(R.string.call_phase_waking)
            CallPhase.LISTENING -> if (countdown) getString(R.string.call_phase_countdown, st.hangupSeconds) else getString(R.string.call_phase_listening)
            CallPhase.THINKING -> getString(R.string.call_phase_thinking)
            CallPhase.SPEAKING -> getString(R.string.call_phase_speaking, st.museName)
            CallPhase.IDLE -> ""
        }
        // TextureView only creates its surface while VISIBLE, so a cover hides it until live video starts.
        val live = st.videoCallEnabled && st.liveVideoActive
        callLiveVideoView.visibility = if (st.videoCallEnabled) View.VISIBLE else View.GONE
        val muted = st.callTurn == Turn.WARN
        callLiveVideoCover.visibility = if (live && !muted) View.GONE else View.VISIBLE
        if (live && st.liveVideoWidth > 0 && st.liveVideoHeight > 0 &&
            (st.liveVideoWidth != lastLiveVideoW || st.liveVideoHeight != lastLiveVideoH)) {
            lastLiveVideoW = st.liveVideoWidth
            lastLiveVideoH = st.liveVideoHeight
            applyAspectFitMatrix(callLiveVideoView, lastLiveVideoW, lastLiveVideoH)
        }
        val assets = st.avatarAssets
        val clip = if (st.videoCallEnabled || muted) null else when (st.callPhase) {
            CallPhase.CONNECTING, CallPhase.WAKING_VM -> assets.wakingClip
            CallPhase.THINKING -> assets.workingClip
            else -> assets.idleClip
        }
        showClip(callAvatarVideo, clip, assets)
        val still = !live && loadedStillBitmap != null
        if (still) {
            callAvatarImage.setImageBitmap(loadedStillBitmap)
            applyAvatarImageMatrix(callAvatarImage)
        }
        callAvatarImage.visibility = if (still) View.VISIBLE else View.GONE
        val visualize = !live && !still && clip == null
        stageVisualizer.visibility = if (visualize) View.VISIBLE else View.GONE
        if (visualize) stageVisualizer.updateState(st.callPhase, st.micRms)
        val transcript = st.transcriptText.ifBlank {
            if (st.callPhase == CallPhase.LISTENING) getString(R.string.call_prompt_speak) else ""
        }
        if (transcript != lastRenderedTranscript) {
            lastRenderedTranscript = transcript
            captionTextView.text = transcript
            if (!userScrolledUp) captionScrollView.post { captionScrollView.fullScroll(View.FOCUS_DOWN) }
        }
        bargeInBtn.visibility = if (st.callPhase == CallPhase.SPEAKING) View.VISIBLE else View.GONE
        if (isRound) {
            // Center hangup when it is the only button; pair it right of barge-in while speaking.
            val lp = hangupBtn.layoutParams as FrameLayout.LayoutParams
            val x = if (st.callPhase == CallPhase.SPEAKING) 248 else 174
            if (lp.leftMargin != x) {
                lp.leftMargin = x
                hangupBtn.layoutParams = lp
            }
        }
    }

    private fun renderSetup(st: EchoMuseUiState) {
        val step = st.effectiveSetupStep
        setupCloseBtn.visibility = if (st.hasSdkToken && st.isPaired) View.VISIBLE else View.GONE
        setupStatus.setTextColor(when (st.errorSeverity) {
            ErrorSeverity.AUTH_REQUIRED -> 0xFFEF4444.toInt()
            ErrorSeverity.NETWORK_WARNING -> 0xFFF59E0B.toInt()
            ErrorSeverity.NONE -> mint
        })

        setupPrimaryBtn.background = roundedBg(if (step == 2 && st.pairingWindowOpen) 0xFFF59E0B.toInt() else mint, 30f)
        when (step) {
            1 -> {
                setupStepHeader.text = getString(R.string.setup_step1_header)
                setupTitle.text = getString(R.string.setup_step1_title)
                setupStatus.text = if (st.hasSdkToken) {
                    getString(R.string.setup_step1_registered, st.sdkTokenMasked, st.sdkTokenFingerprint)
                } else {
                    getString(R.string.setup_step1_prompt)
                }
                if (st.hasSdkToken) {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_next)
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(2) }
                    setupSecondaryBtn.visibility = View.VISIBLE
                    setupSecondaryBtn.text = getString(R.string.settings_action_change)
                    setupSecondaryBtn.setOnClickListener { showTokenInputDialog() }
                } else {
                    setupPrimaryBtn.text = getString(R.string.setup_step1_enter_on_screen)
                    setupPrimaryBtn.setOnClickListener { showTokenInputDialog() }
                    setupSecondaryBtn.visibility = View.GONE
                }

                setupHelpTitle.text = getString(R.string.setup_step1_help_title)
                setupHelp.text = getString(R.string.setup_step1_help_body)
            }
            2 -> {
                setupStepHeader.text = getString(R.string.setup_step2_header)
                setupTitle.text = "${st.bleName}"
                if (st.pairingWindowOpen) {
                    val mm = st.pairingRemainingSec / 60
                    val ss = st.pairingRemainingSec % 60
                    setupStatus.text = getString(R.string.setup_step2_open_status, mm, ss, st.pairingStatusText)
                    setupPrimaryBtn.text = getString(R.string.setup_step2_stop)

                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.stopBlePairing() }
                } else {
                    setupStatus.text = st.pairingStatusText.ifEmpty {
                        if (st.needsPairingRepair) getString(R.string.setup_step2_repair_notice)
                        else getString(R.string.setup_step2_idle_notice)
                    }
                    setupPrimaryBtn.text = getString(
                        if (st.isPaired || st.needsPairingRepair) R.string.setup_step2_start_repair else R.string.setup_step2_start,
                    )
                    setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.startBlePairing(force = st.isPaired) }
                }
                setupSecondaryBtn.visibility = View.VISIBLE
                setupSecondaryBtn.text = getString(R.string.setup_step2_back_token)
                setupSecondaryBtn.setOnClickListener {
                    EchoMuseRuntime.stopBlePairing()
                    EchoMuseRuntime.openSetupStep(1)
                }

                setupHelpTitle.text = getString(R.string.setup_step2_help_title)
                setupHelp.text = getString(R.string.setup_step2_help_body)
            }
            else -> {
                setupStepHeader.text = getString(R.string.setup_step3_header)
                setupTitle.text = getString(R.string.setup_step3_title, st.museName)
                setupStatus.text = getString(R.string.setup_step3_status, st.nodeId, st.linkStatusText)
                setupPrimaryBtn.text = getString(R.string.setup_step3_start)

                setupPrimaryBtn.setOnClickListener { EchoMuseRuntime.openSetupStep(null) }
                setupSecondaryBtn.visibility = View.GONE

                setupHelpTitle.text = getString(R.string.setup_step3_help_title)
                setupHelp.text = getString(R.string.setup_step3_help_body)
            }
        }
    }

    private fun updateBootButton() {
        val button = bootButton ?: return
        button.text = getString(
            when (BootLaunch.status(this)) {
                BootLaunchStatus.HOME -> R.string.settings_boot_home
                BootLaunchStatus.OVERLAY -> R.string.settings_boot_overlay
                BootLaunchStatus.UNCONFIGURED -> R.string.settings_boot_unconfigured
            }
        )
    }

    private fun showBootSetupDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_boot_dialog_title)
            .setMessage(R.string.settings_boot_dialog_body)
            .setPositiveButton(R.string.settings_boot_action_home) { _, _ ->
                openSettingsIntent(Intent(Settings.ACTION_HOME_SETTINGS))
            }
            .setNegativeButton(R.string.settings_boot_action_overlay) { _, _ ->
                openSettingsIntent(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    )
                )
            }
            .setNeutralButton(android.R.string.cancel, null)
            .showChatDialog()
    }

    private fun openSettingsIntent(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        } catch (_: SecurityException) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun TextView.selectOption(selected: Boolean) {
        if (tag == selected) return
        tag = selected
        isSelected = selected
        setTextColor(if (selected) ink else Color.WHITE)
        background = if (selected) roundedBg(mint, 24f) else roundedBg(0x12FFFFFF, 24f, 0x2BFFFFFF, 1)
    }

    private fun renderSettings(st: EchoMuseUiState) {
        val selectedChat = st.chats?.selected
        chatButton.text = when (selectedChat) {
            null -> getString(R.string.settings_chat_load_error)
            else -> SettingsLayoutPolicy.chatButtonLabel(
                name = if (selectedChat == ChatTargets.MAIN) {
                    getString(R.string.chat_main)
                } else selectedChat,
                defaultLabel = getString(R.string.chat_default_label),
            )
        }
        chatButton.isEnabled = st.isPaired && st.chats != null
        wakeSwitch.isChecked = st.wakeWordEnabled
        if (::micMuteSwitch.isInitialized) micMuteSwitch.isChecked = st.softwareMicMuted
        sensitivityButtons.forEach { (level, button) -> button.selectOption(level == st.wakeThreshold) }
        if (::customWakeButtons.isInitialized) {
            val custom = st.customWakeName != null
            customWakeButtons[0].selectOption(!custom)
            customWakeButtons[1].selectOption(custom)
            customWakeStatus?.text = when {
                st.wakeDataError -> getString(R.string.settings_voices_broken)
                st.trainingPercent != null -> "${st.trainingPercent}%"
                custom -> st.customWakeName
                EchoMuseRuntime.requireWakeEngine().store.library.primaryCustomProfile() != null ->
                    getString(R.string.cw_custom_label)
                else -> getString(R.string.settings_voices_none)
            }
        }
        for ((source, button) in wakeRouteButtons) {
            button.text = st.wakeRoutes.routeFor(source).summary(
                getString(R.string.settings_wake_route_none),
                getString(R.string.chat_main),
            ) + "  ▾"
        }
        if (::callLimitButtons.isInitialized) {
            callLimitButtons.forEach { (minutes, button) -> button.selectOption(minutes == st.callLimitMinutes) }
        }
        modeButtons.forEachIndexed { i, button -> button.selectOption((i == 1) == st.videoCallEnabled) }
        // Language: same selected highlight as mode/sensitivity, for the
        // active profile's effective language; the row title names the
        // profile so A/B choices are not confused after a switch that
        // keeps the same language (no recreate in that case).
        if (::languageButtons.isInitialized) {
            val effective = ProfileLanguage.current(this, st.activeProfile)
            languageTitle?.text = getString(
                R.string.settings_row_language_profile, st.activeProfile,
            )
            languageButtons.forEach { (code, button) ->
                val selected = code == effective
                button.selectOption(selected)
                button.contentDescription = getString(
                    if (selected) R.string.cd_language_selected
                    else R.string.cd_language_unselected,
                    button.text, st.activeProfile,
                )
            }
        }
        val otherSlot = if (st.activeProfile == "B") "A" else "B"
        profileStatus.text = st.activeProfile + " • " + if (st.isPaired) {
            st.pairedUsername.ifEmpty { st.museName }
        } else {
            getString(R.string.settings_profile_unpaired)
        }
        profileSwitchButton.text = getString(R.string.settings_action_switch_profile, otherSlot)
        updateLuxLabel()
        refreshAudioOutputRow()
        presenceSwitch?.isChecked = presenceConfig.enabled
        presenceStatusLabel?.text = presenceStatusText(st)
        updateBootButton()
        spaceStatusLabel?.let { updateSpaceStatusLabel(it) }
        tokenStatus.text = if (st.hasSdkToken) getString(R.string.settings_token_registered) else getString(R.string.settings_token_unregistered)
        pairStatus.text = st.bleName + " • " + if (st.isPaired) st.linkStatusText else getString(R.string.settings_pair_disconnected)
    }

    private fun stillCacheKey(assets: AvatarAssets): String? {
        val file = assets.stillFile?.takeIf { it.isFile } ?: assets.idleClip ?: return null
        return "${assets.idleClip?.path}|${assets.idleVersion}|${assets.ownerKey}|${file.absolutePath}|${assets.revision}|${assets.stillVersion}|${file.lastModified()}|${file.length()}"
    }

    private fun ensureStillBitmapLoaded(assets: AvatarAssets) {
        val key = stillCacheKey(assets)
        if (key == loadedStillKey) return
        loadedStillKey = key
        val path = assets.stillFile?.takeIf { it.isFile }?.absolutePath
        loadedStillBitmap = if (path != null) {
            try {
                BitmapFactory.decodeFile(path)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        loadFace(assets.idleClip?.takeIf { it.isFile })
    }

    /** The still can show the whole body, so the face comes from the clip that the standby screen plays. */
    private fun loadFace(clip: File?) {
        MuseFace.bitmap = loadedStillBitmap
        faceJob?.cancel()
        if (clip == null) return
        faceJob = uiScope.launch {
            val frame = withContext(Dispatchers.IO) {
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(clip.absolutePath)
                    reader.getFrameAtTime(0L)
                } catch (e: RuntimeException) {
                    Log.w("EchoMuse", "Muse's face was not read: ${e.message}")
                    null
                } finally {
                    reader.release()
                }
            } ?: return@launch
            MuseFace.bitmap = frame
            renderState(EchoMuseRuntime.state.value)
        }
    }

    private fun avatarVideo() = TextureView(this).apply {
        visibility = View.GONE
        isOpaque = false
        val view = this
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (resumed && view.isShown) renderState(EchoMuseRuntime.state.value)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                if (view === clipTarget) clipPlayer?.let { applyAspectFitMatrix(view, it.videoWidth, it.videoHeight, avatarZoom = true) }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (view === clipTarget) releaseClip()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun showClip(view: TextureView, file: File?, assets: AvatarAssets) {
        view.visibility = if (file == null) View.GONE else View.VISIBLE
        if (view === clipTarget && playingClip == file && playingAssets == assets) return
        releaseClip()
        if (!resumed || file == null) return
        val texture = view.surfaceTexture ?: return
        val player = MediaPlayer()
        clipPlayer = player
        clipTarget = view
        playingClip = file
        playingAssets = assets
        try {
            player.setDataSource(file.absolutePath)
            val surface = Surface(texture)
            try {
                player.setSurface(surface)
            } finally {
                surface.release()
            }
            player.setVolume(0f, 0f)
            player.isLooping = true
            player.setOnVideoSizeChangedListener { mp, w, h ->
                if (mp === clipPlayer) applyAspectFitMatrix(view, w, h, avatarZoom = true)
            }
            player.setOnPreparedListener { if (it === clipPlayer) it.start() }
            player.setOnErrorListener { mp, _, _ ->
                if (mp === clipPlayer) releaseClip()
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            releaseClip()
        }
    }

    private fun releaseClip() {
        val player = clipPlayer
        clipPlayer = null
        clipTarget = null
        playingClip = null
        playingAssets = null
        player?.release()
    }

    // Round panel: center-crop the avatar tighter (see AvatarCrop) so the
    // figure fills the card at an exact integer downscale. Wide panel keeps
    // the original fit-center framing.
    private fun avatarImage() = ImageView(this).apply {
        scaleType = if (isRound) ImageView.ScaleType.MATRIX else ImageView.ScaleType.FIT_CENTER
        if (isRound) addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyAvatarImageMatrix(this) }
    }

    private fun applyAvatarImageMatrix(view: ImageView) {
        if (!isRound) return
        val bitmap = loadedStillBitmap ?: return
        val viewport = minOf(view.width, view.height)
        val framing = AvatarCrop.framing(bitmap.width, bitmap.height, viewport) ?: return
        val m = Matrix()
        m.setScale(framing.scale, framing.scale)
        m.postTranslate(
            (view.width - bitmap.width * framing.scale) / 2f,
            (view.height - bitmap.height * framing.scale) / 2f,
        )
        view.imageMatrix = m
    }

    private fun applyAspectFitMatrix(view: TextureView, videoW: Int, videoH: Int, avatarZoom: Boolean = false) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoW <= 0 || videoH <= 0) return
        val videoAspect = videoW.toFloat() / videoH.toFloat()
        val viewAspect = vw / vh
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        var zoom = 1f
        if (avatarZoom && isRound) {
            val framing = AvatarCrop.framing(videoW, videoH, minOf(view.width, view.height))
            if (framing != null) zoom = minOf(videoW, videoH) / framing.cropSide
        }
        val m = Matrix()
        m.setScale(scaleX * zoom, scaleY * zoom, vw / 2f, vh / 2f)
        view.setTransform(m)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private fun roundedBg(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
