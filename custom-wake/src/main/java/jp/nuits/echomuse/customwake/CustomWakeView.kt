package jp.nuits.echomuse.customwake

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

interface CustomWakeHost {
    val standardWakeName: String
    fun beginTuningSession(): Boolean
    fun endTuningSession()
    /**
     * Starts a Muse-guided confirmation call for [mode].
     * Returns true if the call started (caller exits this view so the dialog screen shows);
     * returns false when offline/unavailable so this view falls back to direct local enrollment.
     */
    fun startMuseSetup(mode: WakeDialogMode): Boolean
}

/**
 * Zero-based Echo Show 5 wake-word UI matching the v5 Muse-scenario design:
 * 1. Top (Empty or Ready single-slot card layout)
 * 2. Hands-free local recording (Room 12s -> Voice 5/3/2 -> Similar 4s -> Auto Train ~33s)
 * 3. Live continuous test & 5-level responsiveness adjustment (no decimal scores)
 */
@SuppressLint("ViewConstructor")
class CustomWakeView(
    context: Context,
    private val scope: CoroutineScope,
    private val engine: WakeEngine,
    private val host: CustomWakeHost,
) : FrameLayout(context) {

    // Palette aligned with Echo Show 5 v5 mockup
    private val bgDark = 0xFF0A1022.toInt()
    private val surface = 0xFF141F38.toInt()
    private val surface2 = 0xFF1D2D4F.toInt()
    private val surfaceCyan = 0xFF112640.toInt()
    private val surfaceAmber = 0xFF282018.toInt()
    private val surfaceMint = 0xFF112B2C.toInt()
    private val borderDim = 0xFF2A3E63.toInt()
    private val textPrimary = 0xFFF3F7FF.toInt()
    private val textMuted = 0xFFA2B5D4.toInt()
    private val mint = 0xFF9AF4E3.toInt()
    private val cyan = 0xFF38BDF8.toInt()
    private val amber = 0xFFFBBF24.toInt()
    private val dangerBg = 0xFF3A1824.toInt()
    private val dangerBorder = 0xFF9F2D45.toInt()
    private val dangerText = 0xFFFECDD3.toInt()
    private val ink = 0xFF06252C.toInt()

    private val library: WakeLibrary get() = engine.store.library

    private var operation: Job? = null
    private var liveHitJob: Job? = null
    private var dialog: AlertDialog? = null
    private var backAction: () -> Unit = ::exit

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(bgDark)
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    private fun toastRes(id: Int, vararg args: Any) = toast(str(id, *args))

    private fun rounded(
        color: Int,
        radiusDp: Float = 16f,
        strokeColor: Int = 0,
        strokeDp: Float = 0f,
    ) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        if (strokeDp > 0f && strokeColor != 0) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
    }

    private fun oval(fill: Int, strokeColor: Int, strokeDp: Float = 4f) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        setStroke(dp(strokeDp).coerceAtLeast(2), strokeColor)
    }

    private fun View.setReady(ready: Boolean) {
        isEnabled = ready
        alpha = if (ready) 1f else 0.40f
    }

    private fun makeText(
        value: String,
        sp: Float = 15f,
        color: Int = textPrimary,
        bold: Boolean = false,
        center: Boolean = false,
        maxLines: Int = 3,
    ) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = if (center) Gravity.CENTER else (Gravity.START or Gravity.CENTER_VERTICAL)
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun makeBadge(
        label: String,
        bgColor: Int,
        fgColor: Int,
        sp: Float = 12f,
    ) = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(fgColor)
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = rounded(bgColor, 99f)
        setPadding(dp(10f), dp(3f), dp(10f), dp(3f))
    }

    private fun makeButton(
        title: String,
        bg: Int,
        fg: Int,
        stroke: Int = 0,
        sp: Float = 15f,
        heightDp: Float = 44f,
        radiusDp: Float = 12f,
        onClick: () -> Unit,
    ) = TextView(context).apply {
        text = title
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(fg)
        background = rounded(bg, radiusDp, stroke, if (stroke != 0) 1.2f else 0f)
        minHeight = dp(heightDp)
        setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
        setOnClickListener { onClick() }
    }

    private fun buildScaffold(
        title: String,
        backLabel: String,
        onBack: () -> Unit,
        rightPill: String? = null,
        headerExtra: View? = null,
    ): LinearLayout {
        liveHitJob?.cancel()
        liveHitJob = null
        engine.stopContinuousTest()
        backAction = onBack
        removeAllViews()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(14f))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = makeButton(
            title = "← $backLabel",
            bg = surface2,
            fg = textPrimary,
            stroke = borderDim,
            sp = 13.5f,
            heightDp = 38f,
            radiusDp = 10f,
            onClick = { goBack() },
        )
        header.addView(backBtn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(38f)))

        val titleView = makeText(title, sp = 20f, bold = true, maxLines = 1).apply {
            setPadding(dp(12f), 0, dp(8f), 0)
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (!rightPill.isNullOrBlank()) {
            header.addView(
                makeBadge(rightPill, surface2, mint, sp = 12.5f).apply {
                    background = rounded(surface2, 99f, borderDim, 1f)
                    setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
                },
            )
        }
        if (headerExtra != null) {
            header.addView(headerExtra)
        }

        root.addView(
            header,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10f) },
        )

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return body
    }

    fun open(adjustActiveSensitivity: Boolean = false) {
        visibility = VISIBLE
        if (!host.beginTuningSession()) {
            visibility = GONE
            toastRes(R.string.cw_unavailable)
            return
        }
        if (engine.store.loadFailed) {
            recoveryPage()
            return
        }
        val custom = library.primaryProfile
        if (adjustActiveSensitivity && custom?.model != null) {
            testPage(custom.number)
        } else {
            homePage()
        }
    }

    /** Opens local hands-free enrollment immediately after Muse completes confirmation dialogue. */
    fun openForEnrollment(request: WakeEnrollmentRequest) {
        visibility = VISIBLE
        if (!host.beginTuningSession()) {
            visibility = GONE
            toastRes(R.string.cw_unavailable)
            return
        }
        if (engine.store.loadFailed) {
            recoveryPage()
            return
        }
        // Wait for the call end chime and echo guard to clear before opening the first mic capture.
        startLocalEnrollment(request, initialSettleMs = 950L)
    }

    fun goBack() = backAction()

    fun exit() {
        if (visibility != VISIBLE) return
        visibility = GONE
        liveHitJob?.cancel()
        liveHitJob = null
        dialog?.dismiss()
        dialog = null
        operation?.cancel()
        operation = null
        engine.clearActiveSessionState()
        scope.launch { engine.releaseAugmentResources() }
        host.endTuningSession()
        removeAllViews()
    }

    private fun sensitivityName(level: Int): String = str(
        when (level.coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)) {
            1 -> R.string.cw_sens_1_name
            2 -> R.string.cw_sens_2_name
            3 -> R.string.cw_sens_3_name
            4 -> R.string.cw_sens_4_name
            else -> R.string.cw_sens_5_name
        },
    )

    private fun sensitivityDesc(level: Int): String = str(
        when (level.coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)) {
            1 -> R.string.cw_sens_1_desc
            2 -> R.string.cw_sens_2_desc
            3 -> R.string.cw_sens_3_desc
            4 -> R.string.cw_sens_4_desc
            else -> R.string.cw_sens_5_desc
        },
    )

    private fun persist(write: () -> Unit, done: () -> Unit) {
        if (visibility != VISIBLE) return
        operation?.cancel()
        operation = scope.launch {
            try {
                withContext(Dispatchers.IO) { write() }
                if (visibility == VISIBLE) done()
            } catch (_: IOException) {
                toastRes(R.string.cw_save_failed)
                if (engine.store.loadFailed) recoveryPage() else homePage()
            }
        }
    }

    private fun saveLibrary(change: (WakeLibrary) -> WakeLibrary, done: () -> Unit) =
        persist({ engine.updateLibrary(change) }, done)

    private fun recoveryPage() {
        val body = buildScaffold(str(R.string.cw_title), str(R.string.cw_back), ::exit)
        body.gravity = Gravity.CENTER
        body.addView(makeText(str(R.string.cw_data_error), sp = 21f, color = mint, bold = true, center = true))
        body.addView(
            makeText(str(R.string.cw_data_help), sp = 14.5f, color = textMuted, center = true, maxLines = 4).apply {
                setPadding(dp(20f), dp(10f), dp(20f), dp(18f))
            },
        )
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        actions.addView(
            makeButton(str(R.string.cw_cancel), bg = mint, fg = ink) { exit() },
            LinearLayout.LayoutParams(dp(170f), dp(44f)).apply { marginEnd = dp(12f) },
        )
        actions.addView(
            makeButton(str(R.string.cw_reset), bg = dangerBg, fg = dangerText, stroke = dangerBorder) {
                dialog?.dismiss()
                dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage(str(R.string.cw_reset_confirm, host.standardWakeName))
                    .setNegativeButton(R.string.cw_cancel, null)
                    .setPositiveButton(R.string.cw_reset) { _, _ ->
                        persist(engine::resetUnreadableLibrary, ::homePage)
                    }
                    .show()
            },
            LinearLayout.LayoutParams(dp(190f), dp(44f)),
        )
        body.addView(actions)
    }

    // -------------------------------------------------------------------------
    // Screen ①: Top (Empty / Ready)
    // -------------------------------------------------------------------------
    private fun homePage() {
        operation?.cancel()
        engine.clearActiveSessionState()
        val all = library
        val custom = all.primaryProfile
        val stdName = host.standardWakeName
        val body = buildScaffold(str(R.string.cw_title), str(R.string.cw_back), ::exit)

        if (custom == null) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

            // Left: Hey Muse card
            val leftCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(surfaceMint, 16f, mint, 1.5f)
                setPadding(dp(18f), dp(16f), dp(18f), dp(16f))
            }
            leftCard.addView(makeBadge(str(R.string.cw_badge_active), mint, ink), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            leftCard.addView(
                makeText(stdName, sp = 25f, bold = true, maxLines = 1).apply { setPadding(0, dp(12f), 0, dp(6f)) },
            )
            leftCard.addView(
                makeText(str(R.string.cw_std_active_desc), sp = 14f, color = textMuted, maxLines = 3),
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f),
            )
            leftCard.addView(makeText(str(R.string.cw_std_return_note), sp = 12f, color = textMuted, maxLines = 1))

            // Right: Create custom wake word with Muse
            val rightCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(surfaceCyan, 16f, cyan, 1.5f)
                setPadding(dp(18f), dp(16f), dp(18f), dp(16f))
            }
            rightCard.addView(
                makeBadge(str(R.string.cw_new_badge), 0x2E38BDF8, 0xFF7DD3FC.toInt()),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
            )
            rightCard.addView(
                makeText(str(R.string.cw_new_title), sp = 22f, bold = true, maxLines = 1).apply {
                    setPadding(0, dp(10f), 0, dp(6f))
                },
            )
            rightCard.addView(
                makeText(str(R.string.cw_new_desc), sp = 13.5f, color = textMuted, maxLines = 3),
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f),
            )
            rightCard.addView(
                makeButton(
                    title = str(R.string.cw_new_cta),
                    bg = cyan,
                    fg = ink,
                    sp = 16f,
                    heightDp = 46f,
                    radiusDp = 12f,
                ) { launchMuseOrLocal(WakeDialogMode.NEW) },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(46f)),
            )

            row.addView(leftCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.9f).apply { marginEnd = dp(12f) })
            row.addView(rightCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1.1f))
            body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(8f) })
            body.addView(makeHintStrip(str(R.string.cw_hint_empty)))
            return
        }

        // Ready state (custom wake word exists)
        val isStdActive = all.activeNumber == null
        val customLabel = all.modelLabel(custom.number, stdName)
        val memberNames = custom.speakers.joinToString("・") { sp ->
            sp.alias.ifBlank { str(R.string.cw_member_default, sp.number) }
        }
        val sensLabel = sensitivityName(custom.sensitivityLevel)

        val cols = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        // Left column: Hey Muse + Custom wake word switcher
        val leftCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val stdCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                if (isStdActive) surfaceMint else surface,
                16f,
                if (isStdActive) mint else borderDim,
                1.5f,
            )
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            setOnClickListener {
                if (!isStdActive) {
                    saveLibrary({ it.select(null) }) {
                        toastRes(R.string.cw_toast_switched, stdName)
                        homePage()
                    }
                }
            }
        }
        val stdTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stdTop.addView(makeText(stdName, sp = 18f, bold = true, maxLines = 1), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        stdTop.addView(
            makeBadge(
                str(if (isStdActive) R.string.cw_badge_active else R.string.cw_badge_standard),
                if (isStdActive) mint else surface2,
                if (isStdActive) ink else textMuted,
            ),
        )
        stdCard.addView(stdTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        stdCard.addView(
            makeText(
                str(if (isStdActive) R.string.cw_std_active_short else R.string.cw_badge_tap_switch),
                sp = 12f,
                color = textMuted,
                maxLines = 1,
            ).apply { setPadding(0, dp(4f), 0, 0) },
        )

        val customCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                if (!isStdActive) surfaceMint else surface,
                16f,
                if (!isStdActive) mint else borderDim,
                1.5f,
            )
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            setOnClickListener {
                if (custom.model != null && isStdActive) {
                    saveLibrary({ it.select(custom.number) }) {
                        toastRes(R.string.cw_toast_switched, customLabel)
                        homePage()
                    }
                } else if (custom.model == null && all.canTrain(custom)) {
                    startTraining(custom.number)
                }
            }
        }
        val customTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        customTop.addView(
            makeBadge(
                str(if (!isStdActive) R.string.cw_badge_active else R.string.cw_badge_tap_switch),
                if (!isStdActive) mint else surface2,
                if (!isStdActive) ink else textMuted,
            ),
        )
        customTop.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        customTop.addView(
            makeText(str(R.string.cw_family_count, custom.speakers.size), sp = 12.5f, color = mint, bold = true, maxLines = 1),
        )
        customCard.addView(customTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        customCard.addView(
            makeText(customLabel, sp = 22f, bold = true, maxLines = 1).apply { setPadding(0, dp(8f), 0, dp(3f)) },
        )
        customCard.addView(
            makeText(
                if (memberNames.isNotEmpty()) "$memberNames ／ $sensLabel" else sensLabel,
                sp = 12f,
                color = textMuted,
                maxLines = 1,
            ),
        )

        leftCol.addView(stdCard, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.85f).apply { bottomMargin = dp(9f) })
        leftCol.addView(customCard, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.15f))

        // Right column: Test & Adjust + Add family / Reset
        val rightCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val testCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(surfaceCyan, 16f, cyan, 1.5f)
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            setOnClickListener {
                if (custom.model != null) {
                    testPage(custom.number)
                } else if (all.canTrain(custom)) {
                    startTraining(custom.number)
                } else {
                    launchMuseOrLocal(WakeDialogMode.ADD_MEMBER)
                }
            }
        }
        val testHead = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        testHead.addView(
            makeText(str(R.string.cw_card_test_title), sp = 18.5f, color = 0xFFE0F2FE.toInt(), bold = true, maxLines = 1),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        testHead.addView(makeText("→", sp = 20f, color = cyan, bold = true, maxLines = 1))
        testCard.addView(testHead, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        testCard.addView(
            makeText(str(R.string.cw_card_test_desc), sp = 13f, color = textMuted, maxLines = 2).apply {
                setPadding(0, dp(4f), 0, 0)
            },
        )

        val bottomCards = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        val addCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 16f, borderDim, 1.5f)
            setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            setOnClickListener { launchMuseOrLocal(WakeDialogMode.ADD_MEMBER) }
        }
        addCard.addView(
            makeBadge(str(R.string.cw_card_add_badge), 0x2E38BDF8, 0xFF7DD3FC.toInt(), sp = 11.5f),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        addCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        addCard.addView(makeText(str(R.string.cw_card_add_title), sp = 15.5f, bold = true, maxLines = 1))
        addCard.addView(
            makeText(str(R.string.cw_card_add_desc), sp = 11.5f, color = textMuted, maxLines = 1).apply {
                setPadding(0, dp(2f), 0, 0)
            },
        )

        val resetCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 16f, borderDim, 1.5f)
            setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            setOnClickListener { showResetOverlay() }
        }
        resetCard.addView(
            makeBadge(str(R.string.cw_card_reset_badge), surface2, textMuted, sp = 11.5f),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        resetCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        resetCard.addView(makeText(str(R.string.cw_card_reset_title), sp = 15.5f, bold = true, maxLines = 1))
        resetCard.addView(
            makeText(str(R.string.cw_card_reset_desc), sp = 11.5f, color = textMuted, maxLines = 1).apply {
                setPadding(0, dp(2f), 0, 0)
            },
        )

        bottomCards.addView(addCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1.1f).apply { marginEnd = dp(9f) })
        bottomCards.addView(resetCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.9f))

        rightCol.addView(testCard, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.05f).apply { bottomMargin = dp(9f) })
        rightCol.addView(bottomCards, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.95f))

        cols.addView(leftCol, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.39f).apply { marginEnd = dp(12f) })
        cols.addView(rightCol, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.61f))

        body.addView(cols, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(8f) })
        body.addView(makeHintStrip(str(R.string.cw_hint_ready)))
    }

    private fun makeHintStrip(text: String): View = FrameLayout(context).apply {
        background = rounded(0x1638BDF8, 10f, 0x3D38BDF8, 1f)
        setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
        addView(makeText(text, sp = 12f, color = 0xFFCBD9F0.toInt(), maxLines = 1))
    }

    private fun showResetOverlay() {
        val scrim = FrameLayout(context).apply {
            setBackgroundColor(0xD0060A16.toInt())
            isClickable = true
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF17233E.toInt(), 18f, borderDim, 1.5f)
            setPadding(dp(22f), dp(18f), dp(22f), dp(18f))
        }
        card.addView(makeText(str(R.string.cw_card_reset_title), sp = 19f, bold = true))
        card.addView(
            makeText(str(R.string.cw_modal_reset_desc), sp = 13.5f, color = textMuted, maxLines = 2).apply {
                setPadding(0, dp(6f), 0, dp(12f))
            },
        )
        card.addView(
            makeButton(str(R.string.cw_modal_recreate), bg = amber, fg = ink, sp = 15f, heightDp = 44f) {
                removeView(scrim)
                launchMuseOrLocal(WakeDialogMode.NEW)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(44f)).apply { bottomMargin = dp(8f) },
        )
        card.addView(
            makeButton(
                str(R.string.cw_modal_erase_all, host.standardWakeName),
                bg = dangerBg,
                fg = dangerText,
                stroke = dangerBorder,
                sp = 15f,
                heightDp = 44f,
            ) {
                removeView(scrim)
                saveLibrary({ WakeLibrary() }) {
                    toastRes(R.string.cw_toast_erased, host.standardWakeName)
                    homePage()
                }
            },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(44f)).apply { bottomMargin = dp(8f) },
        )
        card.addView(
            makeButton(str(R.string.cw_cancel), bg = surface2, fg = textPrimary, stroke = borderDim, sp = 14f, heightDp = 40f) {
                removeView(scrim)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(40f)),
        )
        scrim.addView(card, LayoutParams(dp(460f), WRAP_CONTENT, Gravity.CENTER))
        addView(scrim, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun launchMuseOrLocal(mode: WakeDialogMode) {
        if (host.startMuseSetup(mode)) {
            // Close this view cleanly without clobbering the just-started voice call
            visibility = GONE
            liveHitJob?.cancel()
            liveHitJob = null
            operation?.cancel()
            operation = null
            removeAllViews()
            return
        }
        // Offline / disconnected fallback: proceed directly into local hands-free enrollment
        val enrollMode = if (mode == WakeDialogMode.ADD_MEMBER) WakeEnrollmentMode.ADD_MEMBER else WakeEnrollmentMode.NEW
        val existingName = if (enrollMode == WakeEnrollmentMode.ADD_MEMBER) library.primaryProfile?.name.orEmpty() else ""
        startLocalEnrollment(
            WakeEnrollmentRequest(
                id = 0L,
                mode = enrollMode,
                wakeName = existingName,
                memberName = "",
                phrase = "",
            ),
        )
    }

    // -------------------------------------------------------------------------
    // Screen ③: Local Hands-Free Enrollment Router
    // -------------------------------------------------------------------------
    private fun startLocalEnrollment(request: WakeEnrollmentRequest, initialSettleMs: Long = 0L) {
        operation?.cancel()
        engine.clearActiveSessionState()

        when (request.mode) {
            WakeEnrollmentMode.SIMILAR_PHRASE -> {
                val target = library.primaryProfile
                if (target == null) {
                    homePage()
                    return
                }
                similarPhrasePage(target.number, request.phrase, initialSettleMs)
            }
            WakeEnrollmentMode.ADD_MEMBER -> {
                val target = library.primaryProfile
                if (target == null) {
                    startLocalEnrollment(request.copy(mode = WakeEnrollmentMode.NEW), initialSettleMs)
                    return
                }
                val newMemberNum = target.nextMember
                val alias = request.memberName.trim()
                saveLibrary({ lib ->
                    lib.update(target.number) { p -> p.addSpeaker(alias) }
                }) {
                    if (library.householdSounds.size < MIN_HOUSEHOLD_SOUNDS) {
                        roomNoisePage(target.number, newMemberNum, request.wakeName.ifBlank { target.name }, initialSettleMs)
                    } else {
                        voiceEnrollmentPage(target.number, newMemberNum, displayWakeName = target.name, initialSettleMs = initialSettleMs)
                    }
                }
            }
            WakeEnrollmentMode.NEW -> {
                val chosenWake = request.wakeName.trim()
                val storedName = chosenWake.ifBlank { str(R.string.cw_fallback_wake_name) }
                val alias = request.memberName.trim()
                var createdModelNum = 0
                var createdMemberNum = 0
                saveLibrary({ lib ->
                    val cleared = lib.clearCustomProfiles()
                    val modelNum = cleared.nextModel
                    createdModelNum = modelNum
                    val added = cleared.addModel(storedName).update(modelNum) { p ->
                        createdMemberNum = p.nextMember
                        p.addSpeaker(alias)
                    }
                    added
                }) {
                    if (library.householdSounds.size < MIN_HOUSEHOLD_SOUNDS) {
                        roomNoisePage(createdModelNum, createdMemberNum, chosenWake, initialSettleMs)
                    } else {
                        voiceEnrollmentPage(createdModelNum, createdMemberNum, displayWakeName = chosenWake, initialSettleMs = initialSettleMs)
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Screen ③-A: Room Noise (3 x 4s automatic hands-free)
    // -------------------------------------------------------------------------
    private fun roomNoisePage(
        modelNumber: Int,
        memberNumber: Int,
        displayWakeName: String,
        initialSettleMs: Long = 0L,
    ) {
        operation?.cancel()
        val total = MIN_HOUSEHOLD_SOUNDS
        val startCount = library.householdSounds.size.coerceIn(0, total)
        if (startCount >= total) {
            voiceEnrollmentPage(modelNumber, memberNumber, displayWakeName)
            return
        }

        val pillView = makeBadge("", surface2, mint, sp = 12.5f).apply {
            background = rounded(surface2, 99f, borderDim, 1f)
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
        }
        val body = buildScaffold(
            title = str(R.string.cw_room_title),
            backLabel = str(R.string.cw_stop),
            onBack = {
                operation?.cancel()
                engine.clearActiveSessionState()
                homePage()
            },
            headerExtra = pillView,
        )
        body.gravity = Gravity.CENTER_HORIZONTAL

        val segRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val segs = List(total) {
            View(context).apply { background = rounded(surface2, 99f) }
        }
        segs.forEachIndexed { i, v ->
            segRow.addView(
                v,
                LinearLayout.LayoutParams(dp(76f), dp(8f)).apply {
                    if (i < total - 1) marginEnd = dp(10f)
                },
            )
        }
        body.addView(segRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16f) })

        val centerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val orb = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = oval(0x2238BDF8, cyan, 4f)
        }
        val orbBig = makeText("", sp = 28f, bold = true, center = true, maxLines = 1)
        val orbSub = makeText(str(R.string.cw_room_orb_sub), sp = 12f, color = textMuted, center = true, maxLines = 1)
        orb.addView(orbBig)
        orb.addView(orbSub)

        val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val mainPrompt = makeText(str(R.string.cw_room_prompt), sp = 22f, bold = true, maxLines = 3)
        val descView = makeText(str(R.string.cw_room_desc), sp = 13.5f, color = textMuted, maxLines = 3).apply {
            setPadding(0, dp(8f), 0, 0)
        }
        textCol.addView(mainPrompt)
        textCol.addView(descView)

        centerRow.addView(orb, LinearLayout.LayoutParams(dp(120f), dp(120f)).apply { marginEnd = dp(26f) })
        centerRow.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(centerRow, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        body.addView(makeText(str(R.string.cw_room_footer), sp = 12f, color = textMuted, center = true, maxLines = 1))

        fun renderStep(stepOneBased: Int, warn: Boolean) {
            pillView.text = if (displayWakeName.isNotBlank()) "$displayWakeName · $stepOneBased / $total" else "$stepOneBased / $total"
            segs.forEachIndexed { idx, v ->
                val color = when {
                    idx + 1 < stepOneBased -> mint
                    idx + 1 == stepOneBased -> if (warn) amber else cyan
                    else -> surface2
                }
                v.background = rounded(color, 99f)
            }
            orb.background = oval(if (warn) 0x22FBBF24 else 0x2238BDF8, if (warn) amber else cyan, 4f)
            orbBig.text = "$stepOneBased/$total"
            orbSub.text = str(if (warn) R.string.cw_room_orb_retry else R.string.cw_room_orb_sub)
            mainPrompt.setTextColor(if (warn) amber else textPrimary)
            mainPrompt.text = str(if (warn) R.string.cw_room_retry_prompt else R.string.cw_room_prompt)
        }

        operation = scope.launch {
            if (initialSettleMs > 0L) delay(initialSettleMs)
            var collected = startCount
            while (collected < total) {
                val step = collected + 1
                renderStep(step, warn = false)
                delay(280L)
                val clip = try {
                    engine.recordNegativeClip()
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    null
                } catch (_: Exception) {
                    null
                }
                if (clip == null) {
                    renderStep(step, warn = true)
                    WakeCuePlayer.playRetry()
                    delay(900L)
                    continue
                }
                withContext(Dispatchers.IO) {
                    engine.updateLibrary { it.copy(householdSounds = it.householdSounds + clip) }
                }
                collected++
            }
            WakeCuePlayer.playCapturedOk()
            delay(250L)
            voiceEnrollmentPage(modelNumber, memberNumber, displayWakeName)
        }
    }

    // -------------------------------------------------------------------------
    // Screen ③-B: Voice Enrollment (Hands-Free 5 near -> 3 far -> 2 talk)
    // -------------------------------------------------------------------------
    private fun voiceEnrollmentPage(
        modelNumber: Int,
        memberNumber: Int,
        displayWakeName: String,
        initialSettleMs: Long = 0L,
    ) {
        operation?.cancel()
        val profile = library.profileOrNull(modelNumber) ?: return homePage()
        val speaker = profile.speakers.firstOrNull { it.number == memberNumber } ?: return homePage()
        val memberLabel = speaker.alias.trim()
        val title = if (memberLabel.isNotBlank()) {
            str(R.string.cw_voice_title_named, memberLabel)
        } else {
            str(R.string.cw_voice_title_generic)
        }
        val body = buildScaffold(
            title = title,
            backLabel = str(R.string.cw_stop),
            onBack = {
                operation?.cancel()
                engine.clearActiveSessionState()
                homePage()
            },
            rightPill = displayWakeName.takeIf { it.isNotBlank() },
        )

        // 3-step top indicator bar
        val stepBar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun makeSeg(label: String): Pair<LinearLayout, TextView> {
            val seg = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(surface, 10f, borderDim, 1.2f)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            }
            val nameV = makeText(label, sp = 12f, color = textMuted, bold = true, maxLines = 1)
            val valV = makeText("", sp = 12f, color = textMuted, bold = true, maxLines = 1)
            seg.addView(nameV, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            seg.addView(valV)
            return seg to valV
        }
        val (segNear, segNearVal) = makeSeg(str(R.string.cw_step_near))
        val (segFar, segFarVal) = makeSeg(str(R.string.cw_step_far))
        val (segTalk, segTalkVal) = makeSeg(str(R.string.cw_step_talk))
        stepBar.addView(segNear, LinearLayout.LayoutParams(0, dp(32f), 1f).apply { marginEnd = dp(8f) })
        stepBar.addView(segFar, LinearLayout.LayoutParams(0, dp(32f), 1f).apply { marginEnd = dp(8f) })
        stepBar.addView(segTalk, LinearLayout.LayoutParams(0, dp(32f), 1f))
        body.addView(stepBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10f) })

        // Main container (swaps between recording card and 1-person-done card)
        val mainSlot = FrameLayout(context)
        body.addView(mainSlot, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(8f) })

        // Bottom controls
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val undoBtn = makeButton(
            title = str(R.string.cw_voice_undo),
            bg = surface2,
            fg = textPrimary,
            stroke = borderDim,
            sp = 13f,
            heightDp = 36f,
            radiusDp = 10f,
        ) {}
        val footerNote = makeText(str(R.string.cw_voice_footer), sp = 12f, color = textMuted, maxLines = 1).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        bottomRow.addView(undoBtn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(36f)))
        bottomRow.addView(footerNote, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(bottomRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Build recording card inside mainSlot
        val recCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(surfaceCyan, 16f, cyan, 1.5f)
            setPadding(dp(22f), dp(16f), dp(22f), dp(16f))
        }
        val orb = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = oval(0x2238BDF8, cyan, 4f)
        }
        val orbBig = makeText("", sp = 28f, bold = true, center = true, maxLines = 1)
        val orbSub = makeText(str(R.string.cw_orb_preparing), sp = 12f, color = textMuted, center = true, maxLines = 1)
        orb.addView(orbBig)
        orb.addView(orbSub)

        val promptCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val promptTitle = makeText("", sp = 22f, bold = true, maxLines = 3)
        val exampleChip = makeText("", sp = 13.5f, color = mint, bold = true, maxLines = 1).apply {
            background = rounded(0x209AF4E3, 10f, 0x559AF4E3, 1f)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            visibility = GONE
        }
        val warnText = makeText("", sp = 13f, color = amber, bold = true, maxLines = 2).apply {
            setPadding(0, dp(6f), 0, 0)
            visibility = GONE
        }
        val resumeBtn = makeButton(str(R.string.cw_voice_resume), bg = mint, fg = ink, sp = 14.5f, heightDp = 40f) {}.apply {
            visibility = GONE
        }
        promptCol.addView(promptTitle)
        promptCol.addView(exampleChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8f) })
        promptCol.addView(warnText)
        promptCol.addView(resumeBtn, LinearLayout.LayoutParams(dp(180f), dp(40f)).apply { topMargin = dp(8f) })

        recCard.addView(orb, LinearLayout.LayoutParams(dp(116f), dp(116f)).apply { marginEnd = dp(24f) })
        recCard.addView(promptCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        mainSlot.addView(recCard, LayoutParams(MATCH_PARENT, MATCH_PARENT))

        fun styleSeg(seg: LinearLayout, valView: TextView, state: String, rightText: String) {
            valView.text = rightText
            val labelView = seg.getChildAt(0) as TextView
            when (state) {
                "cyan" -> {
                    seg.background = rounded(0x2638BDF8, 10f, cyan, 1.3f)
                    labelView.setTextColor(textPrimary); valView.setTextColor(textPrimary)
                }
                "amber" -> {
                    seg.background = rounded(0x26FBBF24, 10f, amber, 1.3f)
                    labelView.setTextColor(amber); valView.setTextColor(amber)
                }
                "mint" -> {
                    seg.background = rounded(0x229AF4E3, 10f, mint, 1.3f)
                    labelView.setTextColor(mint); valView.setTextColor(mint)
                }
                "done" -> {
                    seg.background = rounded(0x189AF4E3, 10f, 0x559AF4E3, 1f)
                    labelView.setTextColor(mint); valView.setTextColor(mint)
                }
                else -> {
                    seg.background = rounded(surface, 10f, borderDim, 1f)
                    labelView.setTextColor(textMuted); valView.setTextColor(textMuted)
                }
            }
        }

        fun showDoneCard() {
            styleSeg(segNear, segNearVal, "done", str(R.string.cw_step_done))
            styleSeg(segFar, segFarVal, "done", str(R.string.cw_step_done))
            styleSeg(segTalk, segTalkVal, "done", str(R.string.cw_step_done))
            bottomRow.visibility = GONE
            mainSlot.removeAllViews()

            val doneCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = rounded(surfaceMint, 16f, mint, 1.5f)
                setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
            }
            val doneBadge = if (memberLabel.isNotBlank()) {
                str(R.string.cw_voice_done_named, memberLabel)
            } else {
                str(R.string.cw_voice_done_generic)
            }
            doneCard.addView(makeBadge(doneBadge, mint, ink, sp = 13f))
            doneCard.addView(
                makeText(str(R.string.cw_voice_done_question), sp = 21f, bold = true, center = true).apply {
                    setPadding(0, dp(14f), 0, dp(16f))
                },
            )
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            btnRow.addView(
                makeButton(
                    str(R.string.cw_voice_add_another),
                    bg = surface2,
                    fg = textPrimary,
                    stroke = borderDim,
                    sp = 14.5f,
                    heightDp = 46f,
                ) { launchMuseOrLocal(WakeDialogMode.ADD_MEMBER) },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(46f)).apply { marginEnd = dp(12f) },
            )
            btnRow.addView(
                makeButton(
                    str(R.string.cw_voice_finish_train),
                    bg = mint,
                    fg = ink,
                    sp = 15.5f,
                    heightDp = 46f,
                ) { startTraining(modelNumber) },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(46f)),
            )
            doneCard.addView(btnRow)
            mainSlot.addView(doneCard, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        fun runLoop(initialWarn: String = "", settleMs: Long = 0L) {
            operation?.cancel()
            resumeBtn.visibility = GONE
            val currentSpeaker = library.profileOrNull(modelNumber)?.speakers?.firstOrNull { it.number == memberNumber }
                ?: return homePage()
            val steps = GuidedEnrollment.buildPlan(currentSpeaker)
            if (steps.isEmpty()) {
                showDoneCard()
                return
            }

            undoBtn.setReady(currentSpeaker.clips.isNotEmpty() || currentSpeaker.talkClips.isNotEmpty())
            undoBtn.setOnClickListener {
                operation?.cancel()
                engine.clearActiveSessionState()
                saveLibrary({ lib ->
                    lib.update(modelNumber) { p ->
                        p.updateSpeaker(memberNumber) { sp ->
                            if (sp.talkClips.isNotEmpty()) sp.dropLastTalkClip() else sp.dropLastClip()
                        }
                    }
                }) {
                    runLoop(str(R.string.cw_voice_undo_done))
                }
            }

            operation = scope.launch {
                if (settleMs > 0L) delay(settleMs)
                var pendingWarn = initialWarn
                for (step in steps) {
                    resumeBtn.visibility = GONE
                    when (step) {
                        is GuidedStep.Countdown -> {
                            exampleChip.visibility = GONE
                            warnText.visibility = GONE
                            val isFar = step.kind == CountdownKind.MOVE_FAR
                            if (isFar) {
                                styleSeg(segNear, segNearVal, "done", str(R.string.cw_step_done))
                                styleSeg(segFar, segFarVal, "amber", str(R.string.cw_step_times, GUIDED_FAR_CLIPS))
                                styleSeg(segTalk, segTalkVal, "idle", str(R.string.cw_step_times, GUIDED_TALK_CLIPS))
                                recCard.background = rounded(surfaceAmber, 16f, amber, 1.5f)
                                orb.background = oval(0x22FBBF24, amber, 4f)
                                promptTitle.setTextColor(amber)
                            } else {
                                styleSeg(segNear, segNearVal, "done", str(R.string.cw_step_done))
                                styleSeg(segFar, segFarVal, "done", str(R.string.cw_step_done))
                                styleSeg(segTalk, segTalkVal, "mint", str(R.string.cw_step_times, GUIDED_TALK_CLIPS))
                                recCard.background = rounded(surfaceMint, 16f, mint, 1.5f)
                                orb.background = oval(0x229AF4E3, mint, 4f)
                                promptTitle.setTextColor(mint)
                            }
                            WakeCuePlayer.playStepBack()
                            for (sec in step.seconds downTo 1) {
                                orbBig.text = "${sec}s"
                                orbSub.text = str(R.string.cw_orb_preparing)
                                promptTitle.text = str(
                                    if (isFar) R.string.cw_prompt_move_far else R.string.cw_prompt_switch_talk,
                                    sec,
                                )
                                warnText.visibility = VISIBLE
                                warnText.setTextColor(textMuted)
                                warnText.text = str(if (isFar) R.string.cw_prompt_move_far_sub else R.string.cw_prompt_switch_talk_sub)
                                if (sec < step.seconds) WakeCuePlayer.playTick()
                                delay(950L)
                            }
                            warnText.visibility = GONE
                        }
                        is GuidedStep.RecordNear, is GuidedStep.RecordFar -> {
                            val isNear = step is GuidedStep.RecordNear
                            val cur = if (step is GuidedStep.RecordNear) step.index else (step as GuidedStep.RecordFar).index
                            val tot = if (step is GuidedStep.RecordNear) step.total else (step as GuidedStep.RecordFar).total
                            exampleChip.visibility = GONE
                            if (isNear) {
                                styleSeg(segNear, segNearVal, "cyan", "$cur / $tot")
                                styleSeg(segFar, segFarVal, "idle", str(R.string.cw_step_times, GUIDED_FAR_CLIPS))
                                styleSeg(segTalk, segTalkVal, "idle", str(R.string.cw_step_times, GUIDED_TALK_CLIPS))
                                recCard.background = rounded(surfaceCyan, 16f, cyan, 1.5f)
                                orb.background = oval(0x2238BDF8, cyan, 4f)
                                promptTitle.setTextColor(textPrimary)
                                promptTitle.text = if (displayWakeName.isNotBlank()) {
                                    str(R.string.cw_prompt_near_named, displayWakeName)
                                } else {
                                    str(R.string.cw_prompt_near_generic)
                                }
                            } else {
                                styleSeg(segNear, segNearVal, "done", str(R.string.cw_step_done))
                                styleSeg(segFar, segFarVal, "amber", "$cur / $tot")
                                styleSeg(segTalk, segTalkVal, "idle", str(R.string.cw_step_times, GUIDED_TALK_CLIPS))
                                recCard.background = rounded(surfaceAmber, 16f, amber, 1.5f)
                                orb.background = oval(0x22FBBF24, amber, 4f)
                                promptTitle.setTextColor(amber)
                                promptTitle.text = if (displayWakeName.isNotBlank()) {
                                    str(R.string.cw_prompt_far_named, displayWakeName)
                                } else {
                                    str(R.string.cw_prompt_far_generic)
                                }
                            }
                            orbBig.text = "$cur/$tot"
                            if (pendingWarn.isNotBlank()) {
                                warnText.visibility = VISIBLE
                                warnText.setTextColor(amber)
                                warnText.text = pendingWarn
                                pendingWarn = ""
                            } else {
                                warnText.visibility = GONE
                            }

                            var captured: EnrolledUtterance? = null
                            var attempt = 0
                            while (captured == null && attempt <= GuidedEnrollment.MAX_AUTO_RETRIES_PER_STEP) {
                                orbSub.text = str(R.string.cw_orb_preparing)
                                WakeCuePlayer.playStartRecordAndSettle()
                                try {
                                    captured = engine.recordUtterance {
                                        post { orbSub.text = str(R.string.cw_orb_recording) }
                                    }
                                } catch (e: CancellationException) {
                                    if (e !is TimeoutCancellationException) throw e
                                    attempt++
                                } catch (_: Exception) {
                                    attempt++
                                }
                                if (captured == null && attempt <= GuidedEnrollment.MAX_AUTO_RETRIES_PER_STEP) {
                                    warnText.visibility = VISIBLE
                                    warnText.setTextColor(amber)
                                    warnText.text = str(R.string.cw_voice_retry)
                                    WakeCuePlayer.playRetry()
                                    delay(900L)
                                }
                            }
                            if (captured == null) {
                                warnText.visibility = VISIBLE
                                warnText.setTextColor(amber)
                                warnText.text = str(R.string.cw_voice_paused)
                                WakeCuePlayer.playRetry()
                                resumeBtn.visibility = VISIBLE
                                resumeBtn.setOnClickListener { runLoop() }
                                return@launch
                            }
                            withContext(Dispatchers.IO) {
                                engine.updateLibrary { lib ->
                                    lib.update(modelNumber) { p ->
                                        p.updateSpeaker(memberNumber) { it.appendUtterance(captured) }
                                    }
                                }
                            }
                            undoBtn.setReady(true)
                            WakeCuePlayer.playCapturedOk()
                            delay(280L)
                        }
                        is GuidedStep.RecordTalk -> {
                            styleSeg(segNear, segNearVal, "done", str(R.string.cw_step_done))
                            styleSeg(segFar, segFarVal, "done", str(R.string.cw_step_done))
                            styleSeg(segTalk, segTalkVal, "mint", "${step.index} / ${step.total}")
                            recCard.background = rounded(surfaceMint, 16f, mint, 1.5f)
                            orb.background = oval(0x229AF4E3, mint, 4f)
                            promptTitle.setTextColor(mint)
                            promptTitle.text = str(R.string.cw_prompt_talk)
                            exampleChip.visibility = VISIBLE
                            exampleChip.text = str(
                                if (step.index % 2 == 1) R.string.cw_talk_example_1 else R.string.cw_talk_example_2,
                            )
                            orbBig.text = "${step.index}/${step.total}"
                            orbSub.text = str(R.string.cw_orb_preparing)
                            if (pendingWarn.isNotBlank()) {
                                warnText.visibility = VISIBLE
                                warnText.setTextColor(amber)
                                warnText.text = pendingWarn
                                pendingWarn = ""
                            } else {
                                warnText.visibility = GONE
                            }

                            WakeCuePlayer.playStartRecordAndSettle()
                            val talkClip = try {
                                engine.recordNegativeClip {
                                    post { orbSub.text = str(R.string.cw_orb_talk_4s) }
                                }
                            } catch (e: CancellationException) {
                                if (e !is TimeoutCancellationException) throw e
                                null
                            } catch (_: Exception) {
                                null
                            }
                            if (talkClip == null) {
                                warnText.visibility = VISIBLE
                                warnText.setTextColor(amber)
                                warnText.text = str(R.string.cw_voice_paused)
                                resumeBtn.visibility = VISIBLE
                                resumeBtn.setOnClickListener { runLoop() }
                                return@launch
                            }
                            withContext(Dispatchers.IO) {
                                engine.updateLibrary { lib ->
                                    lib.update(modelNumber) { p ->
                                        p.updateSpeaker(memberNumber) { it.appendTalkClip(talkClip) }
                                    }
                                }
                            }
                            undoBtn.setReady(true)
                            WakeCuePlayer.playCapturedOk()
                            delay(280L)
                        }
                    }
                }
                WakeCuePlayer.playComplete()
                delay(350L)
                showDoneCard()
            }
        }

        runLoop(settleMs = initialSettleMs)
    }

    // -------------------------------------------------------------------------
    // Screen ③-C: Similar Phrase (4s hands-free -> auto retrain -> live test)
    // -------------------------------------------------------------------------
    private fun similarPhrasePage(modelNumber: Int, phrase: String, initialSettleMs: Long = 0L) {
        operation?.cancel()
        val body = buildScaffold(
            title = str(R.string.cw_similar_title),
            backLabel = str(R.string.cw_stop),
            onBack = {
                operation?.cancel()
                engine.clearActiveSessionState()
                homePage()
            },
            rightPill = str(R.string.cw_similar_pill),
        )

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(surfaceAmber, 16f, amber, 1.5f)
            setPadding(dp(24f), dp(20f), dp(24f), dp(20f))
        }
        val orb = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = oval(0x22FBBF24, amber, 4f)
        }
        val orbBig = makeText(str(R.string.cw_similar_pill), sp = 26f, color = amber, bold = true, center = true, maxLines = 1)
        val orbSub = makeText(str(R.string.cw_orb_preparing), sp = 12f, color = textMuted, center = true, maxLines = 1)
        orb.addView(orbBig)
        orb.addView(orbSub)

        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val prompt = if (phrase.isNotBlank()) {
            str(R.string.cw_similar_prompt_named, phrase)
        } else {
            str(R.string.cw_similar_prompt_generic)
        }
        col.addView(makeText(prompt, sp = 22f, color = amber, bold = true, maxLines = 3))
        col.addView(
            makeText(str(R.string.cw_similar_desc), sp = 13.5f, color = textMuted, maxLines = 3).apply {
                setPadding(0, dp(8f), 0, 0)
            },
        )
        card.addView(orb, LinearLayout.LayoutParams(dp(120f), dp(120f)).apply { marginEnd = dp(26f) })
        card.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        operation = scope.launch {
            if (initialSettleMs > 0L) delay(initialSettleMs)
            WakeCuePlayer.playStartRecordAndSettle()
            val clip = try {
                engine.recordNegativeClip {
                    post { orbSub.text = str(R.string.cw_orb_recording) }
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                null
            } catch (_: Exception) {
                null
            }
            if (clip == null) {
                toastRes(R.string.cw_record_failed)
                homePage()
                return@launch
            }
            withContext(Dispatchers.IO) {
                engine.updateLibrary { lib ->
                    lib.update(modelNumber) { p ->
                        p.copy(similarPhrases = (p.similarPhrases + clip).takeLast(MAX_NEGATIVE_CLIPS))
                    }
                }
            }
            WakeCuePlayer.playCapturedOk()
            delay(250L)
            startTraining(modelNumber)
        }
    }

    // -------------------------------------------------------------------------
    // Screen ③-D: Preparing / On-Device Training (~33s -> auto save -> Test)
    // -------------------------------------------------------------------------
    private fun startTraining(modelNumber: Int) {
        operation?.cancel()
        val profile = library.profileOrNull(modelNumber) ?: return homePage()
        val wakeLabel = profile.name.takeIf { it.isNotBlank() && it != str(R.string.cw_fallback_wake_name) }
        val title = if (wakeLabel != null) {
            str(R.string.cw_train_title_named, wakeLabel)
        } else {
            str(R.string.cw_train_title_generic)
        }
        val cancelBtn = makeButton(
            title = str(R.string.cw_cancel),
            bg = surface2,
            fg = textPrimary,
            stroke = borderDim,
            sp = 13f,
            heightDp = 36f,
            radiusDp = 10f,
        ) {
            operation?.cancel()
            homePage()
        }
        val body = buildScaffold(
            title = title,
            backLabel = str(R.string.cw_back),
            onBack = {
                operation?.cancel()
                homePage()
            },
            headerExtra = cancelBtn,
        )

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(surface, 16f, borderDim, 1.5f)
            setPadding(dp(26f), dp(20f), dp(26f), dp(20f))
        }
        val orb = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = oval(0x209AF4E3, mint, 4f)
        }
        val pctView = makeText("0%", sp = 30f, color = mint, bold = true, center = true, maxLines = 1)
        val remView = makeText(str(R.string.cw_train_rem, 33), sp = 12f, color = textMuted, center = true, maxLines = 1)
        orb.addView(pctView)
        orb.addView(remView)

        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            makeBadge(str(R.string.cw_train_badge), 0x2E38BDF8, 0xFF7DD3FC.toInt(), sp = 11.5f),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        val phaseView = makeText(str(R.string.cw_train_phase_1), sp = 21f, bold = true, maxLines = 2).apply {
            setPadding(0, dp(10f), 0, dp(6f))
        }
        col.addView(phaseView)
        col.addView(makeText(str(R.string.cw_train_footer), sp = 13.5f, color = textMuted, maxLines = 2))

        card.addView(orb, LinearLayout.LayoutParams(dp(128f), dp(128f)).apply { marginEnd = dp(28f) })
        card.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        operation = scope.launch {
            try {
                val candidate = engine.trainOnDevice(modelNumber = modelNumber) { pct ->
                    post {
                        pctView.text = "$pct%"
                        val rem = ((100 - pct) * 0.33f).roundToInt().coerceAtLeast(1)
                        remView.text = str(R.string.cw_train_rem, rem)
                        phaseView.text = str(
                            when {
                                pct < 45 -> R.string.cw_train_phase_1
                                pct < 82 -> R.string.cw_train_phase_2
                                else -> R.string.cw_train_phase_3
                            },
                        )
                    }
                }
                val level = profile.sensitivityLevel.coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)
                val cutoff = WakeSensitivity.thresholdForLevel(candidate.evaluation.recommendedThreshold, level)
                withContext(Dispatchers.IO) {
                    engine.updateLibrary { it.applyCandidate(candidate, cutoff, level) }
                }
                WakeCuePlayer.playComplete()
                testPage(modelNumber)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                toastRes(R.string.cw_training_failed)
                homePage()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Screen ④: Live Continuous Test & 5-Level Responsiveness
    // -------------------------------------------------------------------------
    private fun testPage(modelNumber: Int) {
        operation?.cancel()
        val initialProfile = library.profileOrNull(modelNumber) ?: return homePage()
        if (initialProfile.model == null) return homePage()
        val wakeDisplay = library.modelLabel(initialProfile.number, host.standardWakeName)
        val hasNamedWake = initialProfile.name.isNotBlank() && initialProfile.name != str(R.string.cw_fallback_wake_name)

        val body = buildScaffold(
            title = str(R.string.cw_test_title),
            backLabel = str(R.string.cw_back),
            onBack = {
                engine.stopContinuousTest()
                homePage()
            },
            rightPill = wakeDisplay,
        )

        var currentLevel = initialProfile.sensitivityLevel.coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)
        engine.trialModel = initialProfile.model
        engine.startContinuousTest(initialProfile.threshold)

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        // Left card: Continuous Live Detection Orb
        val leftCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(surface, 16f, borderDim, 1.5f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        }
        val statusBadge = makeBadge(str(R.string.cw_test_badge_idle), 0x2E38BDF8, 0xFF7DD3FC.toInt(), sp = 12f)
        val orb = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = oval(0x2238BDF8, cyan, 4f)
        }
        val orbBig = makeText(str(R.string.cw_test_orb_idle), sp = 21f, bold = true, center = true, maxLines = 1)
        val orbSub = makeText(str(R.string.cw_test_no_call), sp = 12f, color = textMuted, center = true, maxLines = 1)
        orb.addView(orbBig)
        orb.addView(orbSub)

        val promptView = makeText(
            if (hasNamedWake) str(R.string.cw_test_prompt_named, initialProfile.name) else str(R.string.cw_test_prompt_generic),
            sp = 14.5f,
            bold = true,
            center = true,
            maxLines = 2,
        )
        val subPrompt = makeText(str(R.string.cw_test_sub), sp = 11.5f, color = textMuted, center = true, maxLines = 1)

        leftCard.addView(statusBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        leftCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        leftCard.addView(orb, LinearLayout.LayoutParams(dp(120f), dp(120f)))
        leftCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        leftCard.addView(promptView)
        leftCard.addView(subPrompt, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3f) })

        // Right card: 5-Level Sensitivity Control
        val rightCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 16f, borderDim, 1.5f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        }
        val sensTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sensTop.addView(makeText(str(R.string.cw_sens_heading), sp = 15.5f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val sensNameView = makeText("", sp = 15.5f, color = mint, bold = true, maxLines = 1)
        sensTop.addView(sensNameView)
        rightCard.addView(sensTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val barsRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val barViews = List(5) { idx ->
            View(context).apply {
                background = rounded(surface2, 5f)
            }.also { v ->
                barsRow.addView(
                    v,
                    LinearLayout.LayoutParams(0, dp(12f), 1f).apply {
                        if (idx < 4) marginEnd = dp(6f)
                    },
                )
            }
        }
        rightCard.addView(barsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(10f)
            bottomMargin = dp(4f)
        })

        val scaleLabels = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scaleLabels.addView(makeText(str(R.string.cw_sens_left), sp = 11f, color = textMuted), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        scaleLabels.addView(makeText(str(R.string.cw_sens_right), sp = 11f, color = textMuted))
        rightCard.addView(scaleLabels, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val stepBtnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val minusBtn = makeButton("−", bg = surface2, fg = textPrimary, stroke = borderDim, sp = 22f, heightDp = 42f) {}
        val plusBtn = makeButton("＋", bg = surface2, fg = textPrimary, stroke = borderDim, sp = 22f, heightDp = 42f) {}
        stepBtnRow.addView(minusBtn, LinearLayout.LayoutParams(0, dp(42f), 1f).apply { marginEnd = dp(8f) })
        stepBtnRow.addView(plusBtn, LinearLayout.LayoutParams(0, dp(42f), 1f))
        rightCard.addView(stepBtnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10f) })

        val sensNoteView = makeText("", sp = 11.5f, color = textMuted, center = true, maxLines = 2).apply {
            setPadding(0, dp(8f), 0, 0)
        }
        rightCard.addView(sensNoteView)
        rightCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))

        val doneBtn = makeButton(str(R.string.cw_test_done_cta), bg = mint, fg = ink, sp = 16f, heightDp = 46f) {
            saveLibrary({ lib ->
                lib.update(modelNumber) { it.withSensitivityLevel(currentLevel) }.select(modelNumber)
            }) {
                toastRes(R.string.cw_toast_activated, wakeDisplay)
                exit()
            }
        }
        rightCard.addView(doneBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(46f)))
        rightCard.addView(
            makeText(str(R.string.cw_test_voice_note), sp = 11f, color = textMuted, center = true, maxLines = 1).apply {
                setPadding(0, dp(6f), 0, 0)
            },
        )

        row.addView(leftCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1.02f).apply { marginEnd = dp(12f) })
        row.addView(rightCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.98f))
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        fun renderHitState(hit: WakeLiveHit?) {
            val isHit = hit != null && hit.count > 0
            leftCard.background = rounded(if (isHit) surfaceMint else surface, 16f, if (isHit) mint else borderDim, 1.5f)
            statusBadge.text = str(if (isHit) R.string.cw_test_badge_hit else R.string.cw_test_badge_idle)
            statusBadge.setTextColor(if (isHit) ink else 0xFF7DD3FC.toInt())
            statusBadge.background = rounded(if (isHit) mint else 0x2E38BDF8, 99f)
            orb.background = oval(if (isHit) 0x229AF4E3 else 0x2238BDF8, if (isHit) mint else cyan, 4f)
            orbBig.text = str(if (isHit) R.string.cw_test_orb_hit else R.string.cw_test_orb_idle)
            orbBig.setTextColor(if (isHit) mint else textPrimary)
            orbSub.text = if (isHit) str(R.string.cw_test_hits, hit!!.count) else str(R.string.cw_test_no_call)
            promptView.setTextColor(if (isHit) mint else textPrimary)
            promptView.text = when {
                isHit -> str(R.string.cw_test_prompt_hit)
                hasNamedWake -> str(R.string.cw_test_prompt_named, initialProfile.name)
                else -> str(R.string.cw_test_prompt_generic)
            }
        }

        fun applyLevel(newLevel: Int) {
            currentLevel = newLevel.coerceIn(WakeSensitivity.MIN_LEVEL, WakeSensitivity.MAX_LEVEL)
            sensNameView.text = sensitivityName(currentLevel)
            sensNoteView.text = str(R.string.cw_sens_live_note, sensitivityDesc(currentLevel))
            barViews.forEachIndexed { idx, v ->
                v.background = rounded(if (idx + 1 <= currentLevel) mint else surface2, 5f)
            }
            minusBtn.setReady(currentLevel > WakeSensitivity.MIN_LEVEL)
            plusBtn.setReady(currentLevel < WakeSensitivity.MAX_LEVEL)

            val prof = library.profileOrNull(modelNumber) ?: return
            val cutoff = WakeSensitivity.thresholdForLevel(prof.recommendedThreshold, currentLevel)
            engine.startContinuousTest(cutoff)
            renderHitState(null)
            scope.launch(Dispatchers.IO) {
                runCatching { engine.updateLibrary { lib -> lib.update(modelNumber) { it.withSensitivityLevel(currentLevel) } } }
            }
        }

        barViews.forEachIndexed { idx, v -> v.setOnClickListener { applyLevel(idx + 1) } }
        minusBtn.setOnClickListener { if (currentLevel > WakeSensitivity.MIN_LEVEL) applyLevel(currentLevel - 1) }
        plusBtn.setOnClickListener { if (currentLevel < WakeSensitivity.MAX_LEVEL) applyLevel(currentLevel + 1) }

        applyLevel(currentLevel)
        var lastCount = 0
        liveHitJob = scope.launch {
            engine.liveTestHit.collectLatest { hit ->
                renderHitState(hit)
                if (hit != null && hit.count > lastCount) {
                    lastCount = hit.count
                    WakeCuePlayer.playCapturedOk()
                }
            }
        }
    }
}
