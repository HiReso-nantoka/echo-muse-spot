package jp.nuits.echomuse.customwake

import android.annotation.SuppressLint
import android.content.Context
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
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Screen ② (Muse 対話確認): Full-screen view rendered while a Muse voice call is confirming
 * wake-word settings one question at a time, lighting up confirmed items in real time before
 * handing off to local hands-free recording.
 */
@SuppressLint("ViewConstructor")
class WakeDialogView(
    context: Context,
    private val onCancel: () -> Unit,
) : FrameLayout(context) {

    private val bgDark = 0xFF0A1022.toInt()
    private val surface = 0xFF141F38.toInt()
    private val surface2 = 0xFF1D2D4F.toInt()
    private val surfaceCyan = 0xFF112640.toInt()
    private val surfaceMint = 0xFF132D2E.toInt()
    private val borderDim = 0xFF2A3E63.toInt()
    private val textPrimary = 0xFFF3F7FF.toInt()
    private val textMuted = 0xFFA2B5D4.toInt()
    private val mint = 0xFF9AF4E3.toInt()
    private val cyan = 0xFF38BDF8.toInt()

    private val titleView: TextView
    private val phaseBadge: TextView
    private val speechScroll: ScrollView
    private val speechView: TextView
    private val slot1Box: LinearLayout
    private val slot1Status: TextView
    private val slot1Value: TextView
    private val slot2Box: LinearLayout
    private val slot2Label: TextView
    private val slot2Status: TextView
    private val slot2Value: TextView

    private var lastSpeech = ""

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun rounded(color: Int, radiusDp: Float = 16f, strokeColor: Int = 0, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeDp > 0f && strokeColor != 0) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }

    private fun makeText(
        value: String,
        sp: Float = 14f,
        color: Int = textPrimary,
        bold: Boolean = false,
        maxLines: Int = 3,
    ) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        includeFontPadding = false
        if (bold) typeface = Typeface.DEFAULT_BOLD
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        visibility = GONE
        isClickable = true
        background = rounded(bgDark, 0f, cyan, 2.5f)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(14f))
        }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cancelBtn = TextView(context).apply {
            text = "← ${str(R.string.cw_stop)}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(textPrimary)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = rounded(surface2, 10f, borderDim, 1.2f)
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            setOnClickListener { onCancel() }
        }
        titleView = makeText(str(R.string.cw_dialog_title_new), sp = 20f, bold = true, maxLines = 1).apply {
            setPadding(dp(12f), 0, dp(8f), 0)
        }
        val pill = TextView(context).apply {
            text = str(R.string.cw_dialog_pill)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(0xFF7DD3FC.toInt())
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            background = rounded(0x2838BDF8, 99f, cyan, 1.2f)
            setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
        }
        header.addView(cancelBtn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(38f)))
        header.addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(pill)
        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10f) })

        // Body: 2 cards side by side
        val body = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        // Left: Live Muse speech card
        val leftCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surfaceCyan, 16f, cyan, 1.5f)
            setPadding(dp(18f), dp(14f), dp(18f), dp(14f))
        }
        val leftTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val museBadge = TextView(context).apply {
            text = str(R.string.cw_dialog_muse_badge)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0xFF7DD3FC.toInt())
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            background = rounded(0x2E38BDF8, 99f)
            setPadding(dp(10f), dp(3f), dp(10f), dp(3f))
        }
        phaseBadge = makeText("", sp = 12f, color = mint, bold = true, maxLines = 1).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        leftTop.addView(museBadge)
        leftTop.addView(phaseBadge, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        leftCard.addView(leftTop, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        speechView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            setTextColor(textPrimary)
            typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(0f, 1.35f)
            gravity = Gravity.CENTER_VERTICAL
        }
        speechScroll = ScrollView(context).apply {
            isFillViewport = true
            isScrollbarFadingEnabled = true
            addView(speechView, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        leftCard.addView(
            speechScroll,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(10f)
                bottomMargin = dp(8f)
            },
        )
        leftCard.addView(makeText(str(R.string.cw_dialog_left_footer), sp = 11.5f, color = textMuted, maxLines = 2))

        // Right: Live Confirmed Items card
        val rightCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 16f, borderDim, 1.5f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        }
        rightCard.addView(
            makeText(str(R.string.cw_dialog_confirmed_heading), sp = 12.5f, color = textPrimary, bold = true, maxLines = 1)
                .apply { setPadding(0, 0, 0, dp(10f)) },
        )

        fun buildSlotBox(labelText: String): Triple<LinearLayout, TextView, Pair<TextView, TextView>> {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(surface2, 12f, borderDim, 1.2f)
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            }
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val lbl = makeText(labelText, sp = 11.5f, color = textMuted, bold = true, maxLines = 1)
            val st = makeText("", sp = 11.5f, color = textMuted, bold = true, maxLines = 1)
            top.addView(lbl, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            top.addView(st)
            val valView = makeText("", sp = 20f, color = textMuted, bold = true, maxLines = 1).apply {
                setPadding(0, dp(4f), 0, 0)
            }
            box.addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            box.addView(valView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return Triple(box, lbl, st to valView)
        }

        val (b1, _, sv1) = buildSlotBox(str(R.string.cw_dialog_slot_wake))
        slot1Box = b1
        slot1Status = sv1.first
        slot1Value = sv1.second

        val (b2, l2, sv2) = buildSlotBox(str(R.string.cw_dialog_slot_first_member))
        slot2Box = b2
        slot2Label = l2
        slot2Status = sv2.first
        slot2Value = sv2.second

        rightCard.addView(slot1Box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10f) })
        rightCard.addView(slot2Box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        rightCard.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        rightCard.addView(
            makeText(str(R.string.cw_dialog_right_footer), sp = 11.5f, color = textMuted, maxLines = 2).apply {
                gravity = Gravity.CENTER
            },
        )

        body.addView(leftCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 1.15f).apply { marginEnd = dp(12f) })
        body.addView(rightCard, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.85f))
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        addView(root, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun render(draft: WakeDialogDraft, transcriptText: String, phaseText: String) {
        titleView.text = str(
            when (draft.mode) {
                WakeDialogMode.NEW -> R.string.cw_dialog_title_new
                WakeDialogMode.ADD_MEMBER -> R.string.cw_dialog_title_add
                WakeDialogMode.TROUBLESHOOT -> R.string.cw_dialog_title_trouble
            },
        )
        phaseBadge.text = phaseText

        val displaySpeech = transcriptText.trim().ifBlank {
            when (draft.mode) {
                WakeDialogMode.NEW -> str(R.string.cw_dialog_default_new)
                WakeDialogMode.ADD_MEMBER -> str(
                    R.string.cw_dialog_default_add,
                    draft.wakeName.ifBlank { str(R.string.cw_fallback_wake_name) },
                )
                WakeDialogMode.TROUBLESHOOT -> str(R.string.cw_dialog_default_trouble)
            }
        }
        if (displaySpeech != lastSpeech) {
            lastSpeech = displaySpeech
            speechView.text = displaySpeech
            speechScroll.post { speechScroll.fullScroll(View.FOCUS_DOWN) }
        }

        // Slot 1: Wake word
        val hasWake = draft.wakeName.isNotBlank()
        slot1Box.background = rounded(
            if (hasWake) surfaceMint else surface2,
            12f,
            if (hasWake) mint else borderDim,
            1.3f,
        )
        slot1Status.text = str(if (hasWake) R.string.cw_dialog_status_confirmed else R.string.cw_dialog_status_asking)
        slot1Status.setTextColor(if (hasWake) mint else textMuted)
        slot1Value.text = if (hasWake) draft.wakeName else str(R.string.cw_dialog_pending_value)
        slot1Value.setTextColor(if (hasWake) mint else textMuted)

        // Slot 2: Member name or Troubleshoot detail (mirrors 一問一答!)
        slot2Label.text = str(
            when (draft.mode) {
                WakeDialogMode.NEW -> R.string.cw_dialog_slot_first_member
                WakeDialogMode.ADD_MEMBER -> R.string.cw_dialog_slot_add_member
                WakeDialogMode.TROUBLESHOOT -> R.string.cw_dialog_slot_trouble
            },
        )
        val slot2Text = if (draft.mode == WakeDialogMode.TROUBLESHOOT) {
            draft.detail.ifBlank { draft.memberName }
        } else {
            draft.memberName
        }
        val hasSlot2 = slot2Text.isNotBlank()
        slot2Box.background = rounded(
            if (hasSlot2) surfaceMint else surface2,
            12f,
            if (hasSlot2) mint else borderDim,
            1.3f,
        )
        slot2Status.text = str(
            when {
                hasSlot2 -> R.string.cw_dialog_status_confirmed
                !hasWake && draft.mode == WakeDialogMode.NEW -> R.string.cw_dialog_status_next
                else -> R.string.cw_dialog_status_asking
            },
        )
        slot2Status.setTextColor(if (hasSlot2) mint else textMuted)
        slot2Value.text = if (hasSlot2) slot2Text else str(R.string.cw_dialog_pending_value)
        slot2Value.setTextColor(if (hasSlot2) mint else textMuted)
    }
}
