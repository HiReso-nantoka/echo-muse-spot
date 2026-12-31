package jp.nuits.echomuse.customwake

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt

enum class CustomWakeTestKind {
    WAKE_WORD,
    FALSE_TRIGGER,
}

data class CustomWakeTestSnapshot(
    val threshold: Int,
    val kind: CustomWakeTestKind,
    val running: Boolean = true,
    val settling: Boolean = false,
    val failed: Boolean = false,
    val detected: Boolean = false,
    val peakScore: Float = 0f,
    val peakMean: Float = 0f,
    val means: List<Float> = emptyList(),
) {
    val passed: Boolean
        get() = !running && !failed && detected == (kind == CustomWakeTestKind.WAKE_WORD)
}

/** Dual-check tracker requiring both wake-word detection and false-trigger rejection at the same threshold. */
class CustomWakeChecks(val threshold: Int) {
    var wakeWord: CustomWakeTestSnapshot? = null
        private set
    var falseTrigger: CustomWakeTestSnapshot? = null
        private set

    val passed: Boolean
        get() = wakeWord?.passed == true && falseTrigger?.passed == true

    fun record(snapshot: CustomWakeTestSnapshot?) {
        if (snapshot == null || snapshot.running || snapshot.threshold != threshold) return
        when (snapshot.kind) {
            CustomWakeTestKind.WAKE_WORD -> wakeWord = snapshot
            CustomWakeTestKind.FALSE_TRIGGER -> falseTrigger = snapshot
        }
    }
}

interface CustomWakeHost {
    val standardWakeName: String
    fun beginTuningSession(): Boolean
    fun endTuningSession()
    fun startLiveTest(threshold: Int, kind: CustomWakeTestKind)
    fun clearLiveTest()
}

/**
 * Responsive, drop-in Android View for managing custom wake words, hands-free guided enrollment,
 * on-device 3-model ensemble training, and live 3-second dual verification.
 */
@SuppressLint("ViewConstructor")
class CustomWakeView(
    context: Context,
    private val scope: CoroutineScope,
    private val engine: WakeEngine,
    private val host: CustomWakeHost,
) : FrameLayout(context) {

    private val bgDark = 0xFF0B1123.toInt()
    private val panelBg = 0xFF1A2742.toInt()
    private val rowBg = 0xFF243757.toInt()
    private val btnBg = 0xFF394E71.toInt()
    private val mint = 0xFF9AF4E3.toInt()
    private val amber = 0xFFFFCF87.toInt()
    private val ink = 0xFF072E36.toInt()
    private val muted = 0xFFD6E4F9.toInt()

    private var editingNumber: Int? = null
    private val library: WakeLibrary get() = engine.store.library
    private val editingProfile: WakeProfile get() = library.profile(checkNotNull(editingNumber))

    private var operation: Job? = null
    private var dialog: AlertDialog? = null
    private var backAction: () -> Unit = ::exit
    private var liveTestRenderer: ((CustomWakeTestSnapshot?) -> Unit)? = null

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(bgDark)
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

    private fun isWideScreen(): Boolean = resources.configuration.screenWidthDp >= 540

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun toast(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()

    private fun rounded(color: Int, radiusDp: Float = 14f, strokeColor: Int = 0, strokeDp: Float = 0f) =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeDp > 0f) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }

    private fun View.setReady(ready: Boolean) {
        isEnabled = ready
        alpha = if (ready) 1f else 0.42f
    }

    private fun makeText(
        value: String,
        sp: Float = 16f,
        color: Int = Color.WHITE,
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

    private fun makeButton(
        title: String,
        primary: Boolean = false,
        sp: Float = 15.5f,
        heightDp: Float = 44f,
        onClick: () -> Unit,
    ) = TextView(context).apply {
        text = title
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(if (primary) ink else Color.WHITE)
        background = rounded(if (primary) mint else btnBg, 14f)
        minHeight = dp(heightDp)
        setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
        setOnClickListener { onClick() }
    }

    private fun makeProgressBar(maxVal: Int = 100, current: Int = 0): ProgressBar =
        ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = maxVal
            progress = current
            val track = rounded(btnBg, 6f)
            val fill = ClipDrawable(rounded(mint, 6f), Gravity.START, ClipDrawable.HORIZONTAL)
            progressDrawable = LayerDrawable(arrayOf(track, fill)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
        }

    private fun buildScaffold(
        title: String,
        onBack: () -> Unit,
        headerActions: LinearLayout.() -> Unit = {},
    ): LinearLayout {
        liveTestRenderer = null
        backAction = onBack
        removeAllViews()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = makeButton("", heightDp = 42f) { goBack() }.apply {
            contentDescription = str(R.string.cw_back)
            val icon = context.getDrawable(R.drawable.cw_ic_back)!!.mutate()
            icon.setTint(Color.WHITE)
            val s = dp(24f)
            icon.setBounds(0, 0, s, s)
            setCompoundDrawables(icon, null, null, null)
            setPadding(dp(10f), 0, dp(10f), 0)
        }
        header.addView(backBtn, LinearLayout.LayoutParams(dp(46f), dp(42f)))

        val titleView = makeText(title, sp = 20f, bold = true, maxLines = 1).apply {
            setPadding(dp(12f), 0, dp(8f), 0)
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.headerActions()

        root.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(8f)
        })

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
            toast(R.string.cw_unavailable)
            return
        }
        if (engine.store.loadFailed) {
            recoveryPage()
            return
        }
        editingNumber = library.activeNumber ?: library.profiles.firstOrNull()?.number
        if (adjustActiveSensitivity && library.activeNumber != null) {
            editingNumber = library.activeNumber
            testPage(candidate = null)
        } else {
            listPage()
        }
    }

    fun renderLiveTest(snapshot: CustomWakeTestSnapshot?) {
        liveTestRenderer?.invoke(snapshot)
    }

    fun goBack() = backAction()

    fun exit() {
        if (visibility != VISIBLE) return
        visibility = GONE
        liveTestRenderer = null
        dialog?.dismiss()
        dialog = null
        operation?.cancel()
        operation = null
        engine.clearActiveSessionState()
        scope.launch { engine.releaseAugmentResources() }
        host.clearLiveTest()
        host.endTuningSession()
        removeAllViews()
    }

    private fun confirmDelete(message: String, positiveRes: Int = R.string.cw_delete, action: () -> Unit) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage(message)
            .setNegativeButton(R.string.cw_cancel, null)
            .setPositiveButton(positiveRes) { _, _ -> action() }
            .show()
    }

    private fun promptRename(titleRes: Int, initial: String, allowBlank: Boolean, onConfirm: (String) -> Unit) {
        dialog?.dismiss()
        val input = EditText(context).apply {
            setText(initial)
            hint = str(R.string.cw_rename_hint)
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(40))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setSelection(text.length)
        }
        val box = FrameLayout(context).apply {
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(input, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val alert = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(titleRes)
            .setView(box)
            .setNegativeButton(R.string.cw_cancel, null)
            .setPositiveButton(R.string.cw_save, null)
            .show()
        dialog = alert
        alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val cleaned = try {
                input.text.toString().checkedWakeLabel()
            } catch (_: IllegalArgumentException) {
                return@setOnClickListener
            }
            if (!allowBlank && cleaned.isBlank()) return@setOnClickListener
            alert.dismiss()
            onConfirm(cleaned)
        }
    }

    private fun persist(write: () -> Unit, done: () -> Unit) {
        if (visibility != VISIBLE) return
        operation?.cancel()
        operation = scope.launch {
            try {
                withContext(Dispatchers.IO) { write() }
                if (visibility == VISIBLE) done()
            } catch (_: IOException) {
                toast(R.string.cw_save_failed)
                if (engine.store.loadFailed) recoveryPage() else listPage()
            }
        }
    }

    private fun saveLibrary(change: (WakeLibrary) -> WakeLibrary, done: () -> Unit) =
        persist({ engine.updateLibrary(change) }, done)

    private fun saveProfile(change: (WakeProfile) -> WakeProfile, done: () -> Unit) {
        val num = checkNotNull(editingNumber)
        saveLibrary({ it.update(num, change) }, done)
    }

    private fun WakeProfile.displayLabel(overrideName: String = name): String =
        library.modelLabel(number, host.standardWakeName, overrideName)

    private fun Speaker.displayLabel(profile: WakeProfile = editingProfile): String =
        profile.memberLabel(this) { str(R.string.cw_member_default, it) }

    private fun recoveryPage() {
        val body = buildScaffold(str(R.string.cw_title), ::exit)
        body.gravity = Gravity.CENTER
        body.addView(makeText(str(R.string.cw_data_error), sp = 22f, color = mint, bold = true, center = true))
        body.addView(
            makeText(str(R.string.cw_data_help), sp = 16f, color = muted, center = true, maxLines = 5).apply {
                setPadding(dp(24f), dp(14f), dp(24f), dp(22f))
            },
        )
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        actions.addView(
            makeButton(str(R.string.cw_cancel), primary = true) { exit() },
            LinearLayout.LayoutParams(dp(190f), dp(46f)).apply { marginEnd = dp(16f) },
        )
        actions.addView(
            makeButton(str(R.string.cw_reset)) {
                confirmDelete(str(R.string.cw_reset_confirm, host.standardWakeName)) {
                    persist(engine::resetUnreadableLibrary, ::exit)
                }
            },
            LinearLayout.LayoutParams(dp(210f), dp(46f)),
        )
        body.addView(actions)
    }

    private fun LinearLayout.addSelectableRow(
        title: String,
        badge: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(if (selected) mint else rowBg, 12f)
            minimumHeight = dp(42f)
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            setOnClickListener { onClick() }
        }
        row.addView(
            makeText(
                value = title,
                sp = 16f,
                color = if (selected) ink else Color.WHITE,
                bold = selected,
                maxLines = 1,
            ),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        if (badge.isNotEmpty()) {
            row.addView(
                makeText(
                    value = badge,
                    sp = 13.5f,
                    color = if (selected) ink else mint,
                    bold = selected,
                    maxLines = 1,
                ).apply { setPadding(dp(8f), 0, 0, 0) },
            )
        }
        addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(5f)
        })
    }

    private fun listPage() {
        engine.clearActiveSessionState()
        host.clearLiveTest()
        val all = library
        val selectedNum = editingNumber?.takeIf { num -> all.profiles.any { it.number == num } }
        editingNumber = selectedNum
        val selectedProfile = selectedNum?.let(all::profile)
        val stdName = host.standardWakeName

        val body = buildScaffold(str(R.string.cw_title), ::exit) {
            addView(
                makeButton(str(R.string.cw_add_model), primary = all.profiles.isEmpty(), heightDp = 42f) {
                    val nextId = all.nextModel
                    val defaultName = str(R.string.cw_model_default, nextId)
                    saveLibrary({ it.addModel(defaultName) }) {
                        editingNumber = nextId
                        listPage()
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(42f)).apply { marginEnd = dp(8f) },
            )
            addView(
                makeButton(
                    str(R.string.cw_add_member),
                    primary = selectedProfile?.speakers?.isEmpty() == true,
                    heightDp = 42f,
                ) {
                    if (selectedProfile != null) {
                        val memberNum = selectedProfile.nextMember
                        saveProfile({ it.addSpeaker() }) { memberPage(memberNum) }
                    }
                }.apply { setReady(selectedProfile != null) },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(42f)),
            )
        }

        val columns = LinearLayout(context).apply {
            orientation = if (isWideScreen()) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        body.addView(columns, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Left pane: Model list & model actions
        val leftPane = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panelBg, 14f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }
        val activeName = all.active?.displayLabel() ?: stdName
        leftPane.addView(
            makeText(str(R.string.cw_current, activeName), sp = 14.5f, color = mint, bold = true, maxLines = 1).apply {
                setPadding(dp(4f), 0, dp(4f), dp(6f))
            },
        )
        val modelList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        modelList.addSelectableRow(stdName, "", selectedNum == null) {
            editingNumber = null
            listPage()
        }
        for (p in all.profiles) {
            val detail = if (p.model == null) str(R.string.cw_untrained) else str(R.string.cw_trained)
            modelList.addSelectableRow(p.displayLabel(), detail, selectedNum == p.number) {
                editingNumber = p.number
                listPage()
            }
        }
        val modelScroll = ScrollView(context).apply {
            isScrollbarFadingEnabled = false
            addView(modelList)
        }
        leftPane.addView(modelScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val leftActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, 0)
        }
        val canUse = selectedNum != all.activeNumber && (selectedProfile == null || selectedProfile.model != null)
        leftActions.addView(
            makeButton(str(R.string.cw_use), primary = canUse, sp = 13.5f, heightDp = 38f) {
                saveLibrary({ it.select(selectedNum) }, ::listPage)
            }.apply { setReady(canUse) },
            LinearLayout.LayoutParams(0, dp(38f), 1f).apply { marginEnd = dp(5f) },
        )
        leftActions.addView(
            makeButton(str(R.string.cw_rename), sp = 13.5f, heightDp = 38f) {
                val p = selectedProfile ?: return@makeButton
                promptRename(R.string.cw_rename_model_title, p.name, allowBlank = false) { newName ->
                    saveLibrary({ it.renameModel(p.number, newName) }, ::listPage)
                }
            }.apply { setReady(selectedProfile != null) },
            LinearLayout.LayoutParams(0, dp(38f), 1f).apply { marginEnd = dp(5f) },
        )
        leftActions.addView(
            makeButton(str(R.string.cw_remove_model), sp = 13.5f, heightDp = 38f) {
                val p = selectedProfile ?: return@makeButton
                val msg = if (selectedNum == all.activeNumber) {
                    str(R.string.cw_remove_active_confirm, p.displayLabel(), stdName)
                } else {
                    str(R.string.cw_remove_model_confirm, p.displayLabel())
                }
                confirmDelete(msg) {
                    saveLibrary({ it.removeModel(p.number) }) {
                        editingNumber = library.activeNumber
                        listPage()
                    }
                }
            }.apply { setReady(selectedProfile != null) },
            LinearLayout.LayoutParams(0, dp(38f), 1f),
        )
        leftPane.addView(leftActions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Right pane: Members, shared household sounds, similar phrases, and On-Device Train
        val rightPane = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panelBg, 14f)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }

        if (isWideScreen()) {
            columns.addView(leftPane, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.42f).apply {
                marginEnd = dp(10f)
            })
            columns.addView(rightPane, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.58f))
        } else {
            columns.addView(leftPane, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.46f).apply {
                bottomMargin = dp(8f)
            })
            columns.addView(rightPane, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.54f))
        }

        if (selectedProfile == null) {
            val empty = all.profiles.isEmpty()
            val infoBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            infoBox.addView(
                makeText(
                    str(if (empty) R.string.cw_none_title else R.string.cw_choose_title),
                    sp = 18f,
                    color = mint,
                    bold = true,
                ),
            )
            infoBox.addView(
                makeText(
                    str(if (empty) R.string.cw_none_help else R.string.cw_choose_help),
                    sp = 14.5f,
                    color = muted,
                    maxLines = 5,
                ).apply { setPadding(0, dp(8f), 0, dp(12f)) },
            )
            rightPane.addView(infoBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            rightPane.addView(
                makeButton(str(R.string.cw_sounds_btn, all.householdSounds.size), heightDp = 40f) {
                    negativeSamplesPage(isHousehold = true)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, dp(40f)),
            )
            return
        }

        if (selectedProfile.speakers.isEmpty()) {
            val emptyBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            emptyBox.addView(
                makeText(
                    str(R.string.cw_empty_members_title, selectedProfile.displayLabel()),
                    sp = 18f,
                    color = mint,
                    bold = true,
                ),
            )
            emptyBox.addView(
                makeText(str(R.string.cw_empty_members_help), sp = 14.5f, color = muted, maxLines = 4).apply {
                    setPadding(0, dp(6f), 0, 0)
                },
            )
            rightPane.addView(emptyBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        } else {
            val memberList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            for (member in selectedProfile.speakers) {
                val summary = if (member.talkClips.isNotEmpty()) {
                    str(R.string.cw_member_summary, member.clips.size, member.talkClips.size)
                } else {
                    str(R.string.cw_member_clips_only, member.clips.size)
                }
                memberList.addSelectableRow(member.displayLabel(selectedProfile), summary) {
                    memberPage(member.number)
                }
            }
            val memberScroll = ScrollView(context).apply {
                isScrollbarFadingEnabled = false
                addView(memberList)
            }
            rightPane.addView(memberScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }

        val negRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        negRow.addView(
            makeButton(str(R.string.cw_sounds_btn, all.householdSounds.size), sp = 13.5f, heightDp = 38f) {
                negativeSamplesPage(isHousehold = true)
            },
            LinearLayout.LayoutParams(0, dp(38f), 1f).apply { marginEnd = dp(6f) },
        )
        negRow.addView(
            makeButton(str(R.string.cw_similar_btn, selectedProfile.similarPhrases.size), sp = 13.5f, heightDp = 38f) {
                negativeSamplesPage(isHousehold = false)
            },
            LinearLayout.LayoutParams(0, dp(38f), 1f),
        )
        rightPane.addView(negRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val canTrain = all.canTrain(selectedProfile)
        val hasTrainedModel = selectedProfile.model != null
        if (!canTrain) {
            rightPane.addView(
                makeText(str(R.string.cw_requirements), sp = 12.5f, color = muted, maxLines = 2).apply {
                    setPadding(dp(2f), 0, dp(2f), dp(4f))
                },
            )
        }
        val trainRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        if (hasTrainedModel) {
            trainRow.addView(
                makeButton(str(R.string.cw_sensitivity_btn), sp = 14f, heightDp = 42f) {
                    testPage(candidate = null)
                },
                LinearLayout.LayoutParams(0, dp(42f), 0.44f).apply { marginEnd = dp(6f) },
            )
        }
        val trainLabel = str(if (hasTrainedModel) R.string.cw_retrain_btn else R.string.cw_train_btn)
        trainRow.addView(
            makeButton(trainLabel, primary = canTrain, sp = 15f, heightDp = 42f) {
                startOnDeviceTraining()
            }.apply { setReady(canTrain) },
            LinearLayout.LayoutParams(0, dp(42f), if (hasTrainedModel) 0.56f else 1f),
        )
        rightPane.addView(trainRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun memberPage(memberNumber: Int) {
        operation?.cancel()
        val profile = editingProfile
        val speaker = profile.speakers.firstOrNull { it.number == memberNumber } ?: return listPage()
        val label = speaker.displayLabel(profile)

        val body = buildScaffold("$label · ${profile.displayLabel()}", ::listPage) {
            addView(
                makeButton(str(R.string.cw_rename), sp = 14f, heightDp = 40f) {
                    promptRename(R.string.cw_rename_member_title, speaker.alias, allowBlank = true) { newAlias ->
                        saveProfile({ it.renameSpeaker(memberNumber, newAlias) }) { memberPage(memberNumber) }
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(40f)).apply { marginEnd = dp(8f) },
            )
            addView(
                makeButton(str(R.string.cw_remove_member), sp = 14f, heightDp = 40f) {
                    confirmDelete(str(R.string.cw_remove_member_confirm, label)) {
                        saveProfile({ it.removeSpeaker(memberNumber) }, ::listPage)
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(40f)),
            )
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panelBg, 14f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        }
        val variantCount = speaker.augmentedClips.sumOf { it.size }
        card.addView(
            makeText(
                str(R.string.cw_member_status, speaker.clips.size, variantCount, speaker.talkClips.size),
                sp = 17f,
                color = mint,
                bold = true,
                maxLines = 2,
            ),
        )
        val statusText = makeText(str(R.string.cw_guided_hint), sp = 14f, color = muted, maxLines = 3).apply {
            setPadding(0, dp(8f), 0, dp(12f))
        }
        card.addView(statusText)

        val remainingGuided = GuidedEnrollment.remainingGuidedClips(speaker)
        val guidedTitle = if (speaker.clips.isEmpty() && speaker.talkClips.isEmpty()) {
            str(R.string.cw_guided_start_full)
        } else if (remainingGuided > 0) {
            str(R.string.cw_guided_start_remaining, remainingGuided)
        } else {
            str(R.string.cw_guided_start_full)
        }
        val guidedBtn = makeButton(
            title = guidedTitle,
            primary = remainingGuided > 0,
            sp = 16f,
            heightDp = 46f,
        ) {
            if (remainingGuided == 0) {
                // Reset this member's clips only if restarting a full 10-clip guided pass when already full
                saveProfile({ p -> p.updateSpeaker(memberNumber) { it.clearClips() } }) {
                    runGuidedFlow(memberNumber)
                }
            } else {
                runGuidedFlow(memberNumber)
            }
        }
        card.addView(guidedBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(46f)))
        body.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(8f) })

        // Manual single-clip controls + Done
        val manualRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val addWakeBtn = makeButton(str(R.string.cw_record_one_wake), sp = 13.5f, heightDp = 40f) {
            recordSingleMemberClip(memberNumber, isTalk = false, statusView = statusText)
        }.apply { setReady(speaker.clips.size < MAX_SPEAKER_CLIPS) }

        val addTalkBtn = makeButton(str(R.string.cw_record_one_talk), sp = 13.5f, heightDp = 40f) {
            recordSingleMemberClip(memberNumber, isTalk = true, statusView = statusText)
        }.apply { setReady(speaker.talkClips.size < MAX_TALK_CLIPS) }

        val undoBtn = makeButton(
            str(if (speaker.clips.isNotEmpty()) R.string.cw_undo_wake else R.string.cw_undo_talk),
            sp = 13.5f,
            heightDp = 40f,
        ) {
            saveProfile({ p ->
                p.updateSpeaker(memberNumber) { sp ->
                    if (sp.clips.isNotEmpty()) sp.dropLastClip() else sp.dropLastTalkClip()
                }
            }) { memberPage(memberNumber) }
        }.apply { setReady(speaker.clips.isNotEmpty() || speaker.talkClips.isNotEmpty()) }

        val doneBtn = makeButton(
            str(R.string.cw_back_to_list),
            primary = speaker.clips.size >= MIN_SPEAKER_CLIPS && remainingGuided == 0,
            sp = 14f,
            heightDp = 40f,
        ) { listPage() }

        manualRow.addView(addWakeBtn, LinearLayout.LayoutParams(0, dp(40f), 1.15f).apply { marginEnd = dp(6f) })
        manualRow.addView(addTalkBtn, LinearLayout.LayoutParams(0, dp(40f), 1.15f).apply { marginEnd = dp(6f) })
        manualRow.addView(undoBtn, LinearLayout.LayoutParams(0, dp(40f), 1.0f).apply { marginEnd = dp(6f) })
        manualRow.addView(doneBtn, LinearLayout.LayoutParams(0, dp(40f), 0.85f))
        body.addView(manualRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun recordSingleMemberClip(memberNumber: Int, isTalk: Boolean, statusView: TextView) {
        operation?.cancel()
        statusView.setTextColor(mint)
        statusView.text = str(R.string.cw_preparing)
        backAction = {
            operation?.cancel()
            engine.clearActiveSessionState()
            memberPage(memberNumber)
        }
        operation = scope.launch {
            try {
                if (isTalk) {
                    val clip = engine.recordNegativeClip {
                        post { statusView.text = str(R.string.cw_recording_other) }
                    }
                    withContext(Dispatchers.IO) {
                        val num = checkNotNull(editingNumber)
                        engine.updateLibrary { lib ->
                            lib.update(num) { p -> p.updateSpeaker(memberNumber) { it.appendTalkClip(clip) } }
                        }
                    }
                } else {
                    val utt = engine.recordUtterance {
                        post { statusView.text = str(R.string.cw_recording_wake) }
                    }
                    withContext(Dispatchers.IO) {
                        val num = checkNotNull(editingNumber)
                        engine.updateLibrary { lib ->
                            lib.update(num) { p -> p.updateSpeaker(memberNumber) { it.appendUtterance(utt) } }
                        }
                    }
                }
                memberPage(memberNumber)
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) {
                    toast(R.string.cw_record_failed)
                    memberPage(memberNumber)
                } else {
                    throw e
                }
            } catch (_: Exception) {
                toast(R.string.cw_record_failed)
                memberPage(memberNumber)
            }
        }
    }

    private fun runGuidedFlow(memberNumber: Int) {
        operation?.cancel()
        val profile = editingProfile
        val speaker = profile.speakers.firstOrNull { it.number == memberNumber } ?: return listPage()
        val steps = GuidedEnrollment.buildPlan(speaker)
        if (steps.isEmpty()) return memberPage(memberNumber)
        val wakePhrase = profile.name
        val memberLabel = speaker.displayLabel(profile)

        val body = buildScaffold("$memberLabel · ${profile.displayLabel()}", {
            operation?.cancel()
            engine.clearActiveSessionState()
            memberPage(memberNumber)
        })

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(panelBg, 16f)
            setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
        }
        val stepBadge = makeText("", sp = 24f, color = mint, bold = true, center = true, maxLines = 1)
        val bar = makeProgressBar(maxVal = steps.size, current = 0)
        val promptView = makeText("", sp = 20f, color = Color.WHITE, bold = true, center = true, maxLines = 3).apply {
            setPadding(dp(8f), dp(14f), dp(8f), dp(12f))
        }
        val subStatus = makeText("", sp = 15.5f, color = amber, bold = true, center = true, maxLines = 2)
        val resumeBtn = makeButton(str(R.string.cw_guided_resume), primary = true, sp = 16f, heightDp = 46f) {}.apply {
            visibility = GONE
        }

        panel.addView(stepBadge, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(10f)).apply { topMargin = dp(10f) })
        panel.addView(promptView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        panel.addView(subStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(resumeBtn, LinearLayout.LayoutParams(dp(240f), dp(46f)).apply { topMargin = dp(10f) })
        body.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        fun launchFromStep(startIdx: Int) {
            resumeBtn.visibility = GONE
            subStatus.text = ""
            operation = scope.launch {
                val modelNum = checkNotNull(editingNumber)
                var idx = startIdx
                while (idx < steps.size) {
                    bar.progress = idx
                    when (val step = steps[idx]) {
                        is GuidedStep.Countdown -> {
                            subStatus.text = ""
                            WakeCuePlayer.playStepBack()
                            for (sec in step.seconds downTo 1) {
                                if (step.kind == CountdownKind.MOVE_FAR) {
                                    stepBadge.text = str(R.string.cw_guided_move_far_title, sec)
                                    promptView.text = str(R.string.cw_guided_move_far_body)
                                } else {
                                    stepBadge.text = str(R.string.cw_guided_switch_talk_title, sec)
                                    promptView.text = str(R.string.cw_guided_switch_talk_body)
                                }
                                if (sec < step.seconds) WakeCuePlayer.playTick()
                                delay(950L)
                            }
                            idx++
                        }
                        is GuidedStep.RecordNear, is GuidedStep.RecordFar -> {
                            val isNear = step is GuidedStep.RecordNear
                            val cur = if (step is GuidedStep.RecordNear) step.index else (step as GuidedStep.RecordFar).index
                            val tot = if (step is GuidedStep.RecordNear) step.total else (step as GuidedStep.RecordFar).total
                            stepBadge.text = str(
                                if (isNear) R.string.cw_guided_step_near else R.string.cw_guided_step_far,
                                cur,
                                tot,
                            )
                            promptView.text = str(
                                if (isNear) R.string.cw_guided_prompt_near else R.string.cw_guided_prompt_far,
                                wakePhrase,
                            )
                            var captured: EnrolledUtterance? = null
                            var attempt = 0
                            while (captured == null && attempt <= GuidedEnrollment.MAX_AUTO_RETRIES_PER_STEP) {
                                subStatus.setTextColor(mint)
                                subStatus.text = str(R.string.cw_preparing)
                                WakeCuePlayer.playStartRecordAndSettle()
                                try {
                                    captured = engine.recordUtterance {
                                        post {
                                            subStatus.setTextColor(mint)
                                            subStatus.text = str(R.string.cw_recording_wake)
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    if (e !is TimeoutCancellationException) throw e
                                    attempt++
                                } catch (_: Exception) {
                                    attempt++
                                }
                                if (captured == null && attempt <= GuidedEnrollment.MAX_AUTO_RETRIES_PER_STEP) {
                                    subStatus.setTextColor(amber)
                                    subStatus.text = str(R.string.cw_guided_retry)
                                    WakeCuePlayer.playRetry()
                                    delay(900L)
                                }
                            }
                            if (captured == null) {
                                subStatus.setTextColor(amber)
                                subStatus.text = str(R.string.cw_guided_paused)
                                WakeCuePlayer.playRetry()
                                val retryAt = idx
                                resumeBtn.visibility = VISIBLE
                                resumeBtn.setOnClickListener { launchFromStep(retryAt) }
                                return@launch
                            }
                            withContext(Dispatchers.IO) {
                                engine.updateLibrary { lib ->
                                    lib.update(modelNum) { p -> p.updateSpeaker(memberNumber) { it.appendUtterance(captured) } }
                                }
                            }
                            WakeCuePlayer.playCapturedOk()
                            delay(280L)
                            idx++
                        }
                        is GuidedStep.RecordTalk -> {
                            stepBadge.text = str(R.string.cw_guided_step_talk, step.index, step.total)
                            promptView.text = str(R.string.cw_guided_prompt_talk, wakePhrase)
                            subStatus.setTextColor(mint)
                            subStatus.text = str(R.string.cw_preparing)
                            WakeCuePlayer.playStartRecordAndSettle()
                            val talkClip = try {
                                engine.recordNegativeClip {
                                    post {
                                        subStatus.setTextColor(mint)
                                        subStatus.text = str(R.string.cw_recording_other)
                                    }
                                }
                            } catch (e: CancellationException) {
                                if (e !is TimeoutCancellationException) throw e
                                null
                            } catch (_: Exception) {
                                null
                            }
                            if (talkClip == null) {
                                subStatus.setTextColor(amber)
                                subStatus.text = str(R.string.cw_guided_paused)
                                val retryAt = idx
                                resumeBtn.visibility = VISIBLE
                                resumeBtn.setOnClickListener { launchFromStep(retryAt) }
                                return@launch
                            }
                            withContext(Dispatchers.IO) {
                                engine.updateLibrary { lib ->
                                    lib.update(modelNum) { p -> p.updateSpeaker(memberNumber) { it.appendTalkClip(talkClip) } }
                                }
                            }
                            WakeCuePlayer.playCapturedOk()
                            delay(280L)
                            idx++
                        }
                    }
                }
                bar.progress = steps.size
                stepBadge.text = str(R.string.cw_guided_done)
                promptView.text = ""
                subStatus.text = ""
                WakeCuePlayer.playComplete()
                delay(600L)
                memberPage(memberNumber)
            }
        }

        launchFromStep(0)
    }

    private fun negativeSamplesPage(isHousehold: Boolean) {
        operation?.cancel()
        val clips = if (isHousehold) library.householdSounds else editingProfile.similarPhrases
        val pageTitle = if (isHousehold) {
            str(R.string.cw_sounds_title)
        } else {
            "${str(R.string.cw_similar_title)} · ${editingProfile.displayLabel()}"
        }
        val goal = if (isHousehold) MIN_HOUSEHOLD_SOUNDS else 0

        fun updateClips(change: (List<String>) -> List<String>, done: () -> Unit) {
            if (isHousehold) {
                saveLibrary({ it.copy(householdSounds = change(it.householdSounds)) }, done)
            } else {
                saveProfile({ it.copy(similarPhrases = change(it.similarPhrases)) }, done)
            }
        }

        val body = buildScaffold(pageTitle, ::listPage) {
            addView(
                makeButton(str(R.string.cw_clear_all), sp = 14f, heightDp = 40f) {
                    val msg = if (isHousehold) {
                        str(R.string.cw_clear_sounds_confirm)
                    } else {
                        str(R.string.cw_remove_member_confirm, str(R.string.cw_similar_title))
                    }
                    confirmDelete(msg) { updateClips({ emptyList() }, ::listPage) }
                }.apply { setReady(clips.isNotEmpty()) },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(40f)),
            )
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(panelBg, 14f)
            setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
        }
        val intro = if (isHousehold) {
            str(R.string.cw_sounds_intro)
        } else {
            str(R.string.cw_similar_intro, editingProfile.name)
        }
        card.addView(makeText(intro, sp = 15.5f, color = muted, center = true, maxLines = 3))

        val countLabel = if (goal > 0 && clips.size <= goal) {
            str(R.string.cw_clips_progress, clips.size, goal)
        } else {
            str(R.string.cw_clips_count, clips.size)
        }
        card.addView(
            makeText(countLabel, sp = 28f, color = mint, bold = true, center = true, maxLines = 1).apply {
                setPadding(0, dp(12f), 0, dp(8f))
            },
        )
        if (goal > 0) {
            card.addView(
                makeProgressBar(maxVal = goal, current = clips.size.coerceAtMost(goal)),
                LinearLayout.LayoutParams(dp(240f), dp(8f)).apply { bottomMargin = dp(10f) },
            )
        }
        val statusText = makeText("", sp = 15.5f, color = mint, bold = true, center = true, maxLines = 2)
        card.addView(statusText)
        body.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(8f) })

        val bottomRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val undoBtn = makeButton(str(R.string.cw_undo_wake), sp = 14f, heightDp = 44f) {
            updateClips({ it.dropLast(1) }) { negativeSamplesPage(isHousehold) }
        }.apply { setReady(clips.isNotEmpty()) }

        val enough = clips.isNotEmpty() && clips.size >= goal
        val recordBtn = makeButton(str(R.string.cw_record_4s), primary = !enough, sp = 15.5f, heightDp = 44f) {
            statusText.text = str(R.string.cw_preparing)
            backAction = {
                operation?.cancel()
                engine.clearActiveSessionState()
                listPage()
            }
            operation = scope.launch {
                try {
                    val clip = engine.recordNegativeClip {
                        post { statusText.text = str(R.string.cw_recording_other) }
                    }
                    updateClips({ it + clip }) { negativeSamplesPage(isHousehold) }
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    toast(R.string.cw_record_failed)
                    negativeSamplesPage(isHousehold)
                } catch (_: Exception) {
                    toast(R.string.cw_record_failed)
                    negativeSamplesPage(isHousehold)
                }
            }
        }.apply { setReady(clips.size < MAX_NEGATIVE_CLIPS) }

        val doneBtn = makeButton(str(R.string.cw_back_to_list), primary = enough, sp = 14.5f, heightDp = 44f) {
            listPage()
        }

        bottomRow.addView(undoBtn, LinearLayout.LayoutParams(0, dp(44f), 0.9f).apply { marginEnd = dp(8f) })
        bottomRow.addView(recordBtn, LinearLayout.LayoutParams(0, dp(44f), 1.3f).apply { marginEnd = dp(8f) })
        bottomRow.addView(doneBtn, LinearLayout.LayoutParams(0, dp(44f), 0.9f))
        body.addView(bottomRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun startOnDeviceTraining() {
        operation?.cancel()
        val profile = editingProfile
        val cancelTraining = {
            operation?.cancel()
            listPage()
        }
        val body = buildScaffold(str(R.string.cw_training_title, profile.displayLabel()), cancelTraining)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded(panelBg, 16f)
            setPadding(dp(24f), dp(20f), dp(24f), dp(20f))
        }
        val progressText = makeText(str(R.string.cw_training_progress, 0), sp = 22f, color = mint, bold = true, center = true)
        val progressBar = makeProgressBar(maxVal = 100, current = 0)
        val detailText = makeText(str(R.string.cw_training_detail), sp = 15f, color = muted, center = true, maxLines = 3).apply {
            setPadding(0, dp(14f), 0, dp(20f))
        }
        val cancelBtn = makeButton(str(R.string.cw_cancel), heightDp = 44f) { cancelTraining() }

        panel.addView(progressText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(progressBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(12f)).apply { topMargin = dp(14f) })
        panel.addView(detailText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(cancelBtn, LinearLayout.LayoutParams(dp(200f), dp(44f)))
        body.addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val modelNum = profile.number
        operation = scope.launch {
            try {
                val candidate = engine.trainOnDevice(modelNumber = modelNum) { pct ->
                    post {
                        progressBar.progress = pct
                        progressText.text = str(R.string.cw_training_progress, pct)
                    }
                }
                testPage(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(R.string.cw_training_failed)
                listPage()
            }
        }
    }

    private fun testPage(candidate: TrainedCandidate?) {
        operation?.cancel()
        val profile = editingProfile
        val model = candidate?.model ?: profile.model ?: return exit()
        val preview = candidate != null
        var pendingName = candidate?.name ?: profile.name
        var checks = CustomWakeChecks(if (preview) model.threshold else profile.threshold)
        val onCancel = if (preview) ::listPage else ::exit

        fun pageHeading() = str(
            if (preview) R.string.cw_preview_title else R.string.cw_adjust_title,
            profile.displayLabel(pendingName),
        )

        val body = buildScaffold(pageHeading(), onCancel) {
            addView(
                makeButton(str(R.string.cw_rename), sp = 14f, heightDp = 40f) {
                    promptRename(R.string.cw_rename_model_title, pendingName, allowBlank = false) { updated ->
                        pendingName = updated
                        val updatedCand = candidate?.copy(name = updated)
                        if (updatedCand == null) {
                            saveLibrary({ it.renameModel(profile.number, updated) }) { testPage(null) }
                        } else {
                            testPage(updatedCand)
                        }
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, dp(40f)),
            )
        }
        engine.trialModel = model
        host.clearLiveTest()

        val columns = LinearLayout(context).apply {
            orientation = if (isWideScreen()) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        body.addView(columns, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = dp(8f) })

        // Left pane: Two live 3-second test buttons + guidance/CV summary
        val left = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panelBg, 14f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }

        val callRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val callBtn = makeButton(str(R.string.cw_call_test), primary = true, sp = 15f, heightDp = 44f) {
            host.startLiveTest(checks.threshold, CustomWakeTestKind.WAKE_WORD)
        }
        val callStatus = makeText(str(R.string.cw_status_untested), sp = 14.5f, color = muted, bold = true, center = true, maxLines = 1)
        callRow.addView(callBtn, LinearLayout.LayoutParams(0, dp(44f), 0.62f).apply { marginEnd = dp(8f) })
        callRow.addView(callStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.38f))
        left.addView(callRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8f) })

        val otherRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val otherBtn = makeButton(str(R.string.cw_other_test), sp = 15f, heightDp = 44f) {
            host.startLiveTest(checks.threshold, CustomWakeTestKind.FALSE_TRIGGER)
        }
        val otherStatus = makeText(str(R.string.cw_status_untested), sp = 14.5f, color = muted, bold = true, center = true, maxLines = 1)
        otherRow.addView(otherBtn, LinearLayout.LayoutParams(0, dp(44f), 0.62f).apply { marginEnd = dp(8f) })
        otherRow.addView(otherStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.38f))
        left.addView(otherRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8f) })

        if (candidate != null) {
            val ev = candidate.evaluation
            left.addView(
                makeText(
                    str(
                        R.string.cw_cv_summary,
                        (ev.minSpeakerHit * 100f).roundToInt(),
                        (ev.householdMax * 100f).roundToInt(),
                        (ev.genericMax * 100f).roundToInt(),
                    ),
                    sp = 12.5f,
                    color = mint,
                    bold = true,
                    maxLines = 1,
                ).apply { setPadding(0, 0, 0, dp(4f)) },
            )
            val warnRes = when (ev.qualityWarning) {
                QualityWarning.LOW_SPEAKER_HIT -> R.string.cw_warn_low_hit
                QualityWarning.HIGH_FALSE_TRIGGER_RISK -> R.string.cw_warn_false_risk
                null -> null
            }
            if (warnRes != null) {
                left.addView(
                    makeText(str(warnRes), sp = 12.5f, color = amber, maxLines = 2).apply {
                        setPadding(0, 0, 0, dp(4f))
                    },
                )
            }
        }

        val hintView = makeText(str(R.string.cw_hint_prompt), sp = 13.5f, color = muted, maxLines = 3)
        left.addView(hintView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Right pane: Score curve chart + pair score + threshold +/- controls
        val right = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(panelBg, 14f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        val chart = WakeScoreChartView(context)
        right.addView(chart, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val scoreView = makeText(str(R.string.cw_score_label, "—"), sp = 13.5f, color = muted, center = true, maxLines = 1).apply {
            setPadding(0, dp(4f), 0, dp(6f))
        }
        right.addView(scoreView)

        val threshRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        threshRow.addView(
            makeText(str(R.string.cw_threshold_label), sp = 14.5f, color = Color.WHITE, bold = true).apply {
                setPadding(0, 0, dp(10f), 0)
            },
        )
        val valueView = makeText("", sp = 18f, color = mint, bold = true, center = true, maxLines = 1)
        fun adjustThreshold(delta: Int) {
            checks = CustomWakeChecks((checks.threshold + delta).coerceIn(5, 99))
            host.clearLiveTest()
            renderLiveTest(null)
        }
        val minusBtn = makeButton("−", sp = 18f, heightDp = 40f) { adjustThreshold(-1) }.apply {
            contentDescription = str(R.string.cw_decrease)
        }
        val plusBtn = makeButton("+", sp = 18f, heightDp = 40f) { adjustThreshold(1) }.apply {
            contentDescription = str(R.string.cw_increase)
        }
        threshRow.addView(minusBtn, LinearLayout.LayoutParams(dp(48f), dp(40f)))
        threshRow.addView(valueView, LinearLayout.LayoutParams(dp(74f), WRAP_CONTENT))
        threshRow.addView(plusBtn, LinearLayout.LayoutParams(dp(48f), dp(40f)))
        right.addView(threshRow)

        if (isWideScreen()) {
            columns.addView(left, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.48f).apply { marginEnd = dp(10f) })
            columns.addView(right, LinearLayout.LayoutParams(0, MATCH_PARENT, 0.52f))
        } else {
            columns.addView(left, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.50f).apply { bottomMargin = dp(8f) })
            columns.addView(right, LinearLayout.LayoutParams(MATCH_PARENT, 0, 0.50f))
        }

        // Bottom bar: Discard/Cancel & Apply/Save
        val bottomRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val discardBtn = makeButton(str(if (preview) R.string.cw_discard else R.string.cw_cancel), heightDp = 44f) {
            onCancel()
        }
        val applyBtn = makeButton(
            str(if (preview) R.string.cw_apply else R.string.cw_save),
            primary = true,
            heightDp = 44f,
        ) {
            val cutoff = checks.threshold
            if (candidate != null) {
                val finalCand = candidate.copy(name = pendingName)
                saveLibrary({ it.applyCandidate(finalCand, cutoff) }, ::exit)
            } else {
                saveProfile({ it.copy(name = pendingName, threshold = cutoff) }, ::exit)
            }
        }
        bottomRow.addView(discardBtn, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(12f) })
        bottomRow.addView(applyBtn, LinearLayout.LayoutParams(0, dp(44f), 1f))
        body.addView(bottomRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        liveTestRenderer = { trial ->
            val cutoff = checks.threshold
            checks.record(trial)
            val busy = trial?.running == true
            val settling = busy && trial?.settling == true

            fun updateBadge(view: TextView, kind: CustomWakeTestKind, result: CustomWakeTestSnapshot?) {
                val runningThis = busy && trial?.kind == kind
                val ok = result?.passed == true
                view.setText(
                    when {
                        runningThis && settling -> R.string.cw_status_preparing
                        runningThis -> R.string.cw_status_testing
                        result == null -> R.string.cw_status_untested
                        result.failed -> R.string.cw_status_interrupted
                        ok -> R.string.cw_status_passed
                        result.detected -> R.string.cw_status_false_hit
                        else -> R.string.cw_status_missed
                    },
                )
                view.setTextColor(
                    when {
                        runningThis || result == null -> muted
                        ok -> mint
                        else -> amber
                    },
                )
            }

            updateBadge(callStatus, CustomWakeTestKind.WAKE_WORD, checks.wakeWord)
            updateBadge(otherStatus, CustomWakeTestKind.FALSE_TRIGGER, checks.falseTrigger)

            hintView.setText(
                when {
                    busy && settling -> R.string.cw_hint_prepare
                    busy && trial?.kind == CustomWakeTestKind.FALSE_TRIGGER -> R.string.cw_hint_speak_other
                    busy -> R.string.cw_hint_speak_wake
                    trial?.failed == true -> R.string.cw_hint_failed
                    checks.falseTrigger?.detected == true -> R.string.cw_hint_false_hit
                    checks.wakeWord?.detected == false -> R.string.cw_hint_missed
                    checks.passed && preview -> R.string.cw_hint_ready_apply
                    checks.passed -> R.string.cw_hint_ready_save
                    checks.wakeWord != null -> R.string.cw_hint_speak_other
                    else -> R.string.cw_hint_prompt
                },
            )
            val shownScore = trial?.takeUnless { busy || it.failed }?.let {
                String.format(Locale.ROOT, "%.3f", it.peakMean)
            } ?: "—"
            scoreView.text = str(R.string.cw_score_label, shownScore)
            chart.show(trial?.means.orEmpty(), trial?.threshold ?: cutoff)
            valueView.text = String.format(Locale.ROOT, "%.2f", cutoff / 100f)

            minusBtn.setReady(!busy && cutoff > 5)
            plusBtn.setReady(!busy && cutoff < 99)
            callBtn.setReady(!busy)
            otherBtn.setReady(!busy)
            discardBtn.setReady(!busy)
            applyBtn.setReady(!busy && checks.passed)
        }
        renderLiveTest(null)
    }
}
