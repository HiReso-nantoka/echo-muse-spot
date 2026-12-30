package jp.nuits.echomuse.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.R
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.WakeTest
import jp.nuits.echomuse.wake.Candidate
import jp.nuits.echomuse.wake.LocalEndpoint
import jp.nuits.echomuse.wake.Speaker
import jp.nuits.echomuse.wake.TrainingEvent
import jp.nuits.echomuse.wake.TrainingServer
import jp.nuits.echomuse.wake.WakeLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet4Address
import java.util.Locale

/** The settings overlay uses the same fixed 960 x 480 panel as the clock. */
@android.annotation.SuppressLint("ViewConstructor") // Only instantiated by MainActivity, never from XML.
internal class FamilyWakePanel(context: Context, private val scope: CoroutineScope) : FrameLayout(context) {
    private val runtime = EchoMuseRuntime
    private val family get() = runtime.familyWake
    private val library get() = family.store.library
    private val mint = 0xFF9AF4E3.toInt()
    private val muted = 0xFFD6E4F9.toInt()
    private var server: TrainingServer? = null
    private var operation: Job? = null
    private var dialog: AlertDialog? = null
    private var back: () -> Unit = ::exit
    private var testUpdate: ((WakeTest?) -> Unit)? = null

    init {
        visibility = GONE
        isClickable = true
        setBackgroundColor(0xFF0B1123.toInt())
    }

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun notice(id: Int) = Toast.makeText(context, id, Toast.LENGTH_LONG).show()
    private fun panelColor(color: Int) = GradientDrawable().apply { cornerRadius = 22f; setColor(color) }
    private fun put(v: View, x: Int, y: Int, w: Int, h: Int) =
        addView(v, LayoutParams(w, h).apply { leftMargin = x; topMargin = y })

    private fun caption(value: String, size: Int, x: Int, y: Int, w: Int, h: Int,
                        color: Int = Color.WHITE, left: Boolean = false) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
        includeFontPadding = false
        gravity = if (left) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
        setTextColor(color)
        if (size >= 24) typeface = Typeface.DEFAULT_BOLD
        maxLines = if (h > size * 2.6) 3 else 1
        ellipsize = TextUtils.TruncateAt.END
        put(this, x, y, w, h)
    }

    private fun button(title: String, x: Int, y: Int, w: Int, primary: Boolean = false,
                       click: () -> Unit) = caption(title, 21, x, y, w, 56).apply {
        typeface = Typeface.DEFAULT_BOLD
        background = panelColor(if (primary) mint else 0xFF394E71.toInt())
        if (primary) setTextColor(0xFF072E36.toInt())
        setPadding(12, 0, 12, 0)
        setOnClickListener { click() }
    }

    private fun View.enable(ready: Boolean) {
        isEnabled = ready
        alpha = if (ready) 1f else 0.43f
    }

    private fun page(title: String, previous: () -> Unit) {
        testUpdate = null
        back = previous
        removeAllViews()
        button("", 32, 12, 60) { goBack() }.apply {
            contentDescription = text(R.string.tune_back)
            val icon = context.getDrawable(R.drawable.ic_back)!!.mutate()
            icon.setTint(Color.WHITE)
            icon.setBounds(0, 0, 34, 34)
            setCompoundDrawables(icon, null, null, null)
        }
        caption(title, 29, 112, 10, 620, 60, left = true)
    }

    fun open(adjust: Boolean = false) {
        visibility = VISIBLE
        if (!runtime.beginWakeTuning()) {
            visibility = GONE
            notice(R.string.tune_unavailable)
            return
        }
        if (adjust && library.active != null) test(null) else list()
    }

    fun render(request: WakeTest?) { testUpdate?.invoke(request) }
    fun goBack() = back()

    fun exit() {
        if (visibility != VISIBLE) return
        visibility = GONE
        testUpdate = null
        dialog?.dismiss()
        operation?.cancel()
        stopServer()
        runtime.clearFamilyTest()
        runtime.endWakeTuning()
        removeAllViews()
    }

    private fun confirm(message: String, action: () -> Unit) {
        dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setMessage(message)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.wake_delete) { _, _ -> action() }
            .show()
    }

    private fun save(change: (WakeLibrary) -> WakeLibrary, done: () -> Unit) {
        if (visibility != VISIBLE) return
        testUpdate = null
        back = {}
        removeAllViews()
        caption("…", 36, 0, 160, 960, 120, mint)
        operation = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    family.store.update(change)
                    runtime.refreshFamilySettings()
                }
                done()
            } catch (_: IOException) {
                notice(R.string.wake_save_failed)
                list()
            }
        }
    }

    private fun Speaker.label() = alias.ifBlank { text(R.string.wake_member, number) }

    private fun list() {
        stopServer()
        page(text(R.string.wake_manage), ::exit)
        runtime.clearFamilyTest()
        val data = library
        put(View(context).apply { background = panelColor(0xFF233554.toInt()) }, 24, 84, 350, 295)
        caption(text(R.string.wake_current), 22, 44, 96, 310, 44, mint, true)
        button(text(R.string.wake_default), 44, 150, 310, !data.selected) {
            if (data.selected) save({ it.copy(selected = false) }, ::list)
        }
        if (data.model != null) {
            button(data.model.name, 44, 218, 310, data.selected) {
                if (!data.selected) save({ it.copy(selected = true) }, ::list)
            }
            button(text(R.string.wake_remove_model), 44, 304, 310) {
                confirm(text(R.string.wake_remove_model_confirm)) {
                    save({ it.copy(model = null, selected = false) }, ::list)
                }
            }
        } else caption(text(R.string.wake_none), 20, 46, 222, 305, 128, muted, true)

        button(text(R.string.wake_add), 654, 12, 282, data.speakers.isEmpty()) {
            save(WakeLibrary::addSpeaker) { samples(data.next) }
        }
        val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply { addView(rows); isScrollbarFadingEnabled = false }
        put(scroll, 400, 84, 536, 230)
        if (data.speakers.isEmpty()) {
            caption(text(R.string.wake_register), 26, 400, 124, 536, 60, mint)
            caption(text(R.string.wake_empty), 20, 400, 182, 536, 78, muted)
        }
        for (member in data.speakers) {
            val count = member.clips.size
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = panelColor(0xFF243757.toInt())
                setPadding(20, 0, 24, 0)
                setOnClickListener { samples(member.number) }
            }
            fun cell(value: String, color: Int) = TextView(context).apply {
                text = value
                setTextColor(color)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, 21f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(cell(member.label(), Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(cell(text(R.string.wake_clips, count) + "   ›", if (count >= 5) mint else muted))
            rows.addView(row, LinearLayout.LayoutParams(-1, 52).apply { bottomMargin = 5 })
        }
        val count = data.negatives.size
        button(text(R.string.wake_negative) + "   " + text(R.string.wake_clips, count) + "   ›", 400, 323, 536) {
            samples(null)
        }
        caption(text(R.string.wake_requirements), 18, 36, 388, 606, 80, muted, true)
        button(text(R.string.wake_train), 660, 399, 276, true, ::connect).enable(data.ready)
    }

    private fun samples(number: Int?) {
        val speaker = number?.let { id -> library.speakers.first { it.number == id } }
        val clips = speaker?.clips ?: library.negatives
        val name = speaker?.label() ?: text(R.string.wake_negative)
        val goal = if (number == null) 3 else 5
        page(name, ::list)
        val remove = if (number == null) R.string.wake_clear else R.string.wake_remove_member
        button(text(remove), 700, 12, 236) {
            confirm(text(R.string.wake_remove_confirm, name)) {
                save({ data ->
                    if (number == null) data.copy(negatives = emptyList())
                    else data.copy(speakers = data.speakers.filterNot { it.number == number })
                }, ::list)
            }
        }.enable(number != null || clips.isNotEmpty())
        caption(text(when {
            number == null -> R.string.wake_other_intro
            clips.isEmpty() -> R.string.wake_intro
            else -> R.string.wake_vary
        }),
            23, 80, 88, 800, 94, muted)
        val progress = text(R.string.wake_examples, clips.size, goal)
        caption(if (clips.size <= goal) progress else text(R.string.wake_clips, clips.size),
            42, 100, 178, 760, 74, mint)
        for (i in 0 until goal) {
            val color = if (i < clips.size) mint else 0xFF394E71.toInt()
            put(View(context).apply { background = panelColor(color) },
                480 - goal * 38 + 4 + i * 76, 263, 68, 9)
        }
        val status = caption(if (clips.size >= goal) text(R.string.wake_enough) else "",
            22, 40, 292, 880, 72, mint)
        button(text(R.string.wake_undo), 40, 387, 242) {
            save({ it.changeClips(number) { old -> old.dropLast(1) } }) { samples(number) }
        }.apply { enable(clips.isNotEmpty()) }
        button(text(R.string.wake_finish), 682, 387, 238, clips.size >= goal, ::list)
        val record = button(text(R.string.wake_record, if (number == null) 4 else 3), 302, 387, 360,
            clips.size < goal) {
            // The first view is Back. Keep it usable to cancel a recording.
            for (i in 1 until childCount) getChildAt(i).takeIf { it.isClickable }?.enable(false)
            status.setText(R.string.wake_preparing)
            operation = scope.launch {
                val clip = try {
                    family.record(number == null) {
                        launch {
                            status.setText(if (number == null) R.string.wake_listening else R.string.wake_recording)
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    notice(R.string.wake_stopped)
                    samples(number)
                    return@launch
                }
                save({ it.changeClips(number) { old -> old + clip } }) { samples(number) }
            }
        }
        record.enable(clips.size < if (number == null) 20 else 8)
        back = {
            operation?.cancel()
            list()
        }
    }

    private fun wifi(): LocalEndpoint? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return null
        if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        val link = cm.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && it.address.isSiteLocalAddress
        } ?: return null
        return LocalEndpoint(link.address as Inet4Address, link.prefixLength)
    }

    private fun stopServer() {
        val old = server
        server = null
        old?.close()
    }

    private fun connect() {
        val endpoint = wifi() ?: return notice(R.string.wake_wifi)
        lateinit var listener: TrainingServer
        listener = TrainingServer(endpoint, library, family.load) { event ->
            post { if (server === listener) handle(event) }
        }
        server = listener
        page(text(R.string.wake_connect), ::list)
        scope.launch {
            try {
                listener.serve()
            } catch (_: IOException) {
                if (server === listener) {
                    notice(R.string.wake_server_error)
                    list()
                }
            }
        }
    }

    private fun handle(event: TrainingEvent) {
        page(text(R.string.wake_connect), ::list)
        when (event) {
            is TrainingEvent.Listening -> {
                caption(text(R.string.wake_open), 23, 48, 104, 864, 64)
                caption(event.url, 45, 20, 172, 920, 88, mint)
                caption(text(R.string.wake_trusted), 19, 96, 270, 768, 88, muted)
            }
            is TrainingEvent.Request -> {
                caption(text(R.string.wake_peer, event.peer), 25, 50, 96, 860, 68)
                caption(event.code.chunked(3).joinToString(" "), 52, 20, 170, 920, 94, mint)
                caption(text(R.string.wake_confirm), 21, 84, 268, 792, 92, muted)
                button(text(R.string.wake_deny), 204, 386, 262) { server?.decide(event, false) }
                button(text(R.string.wake_allow), 494, 386, 262, true) { server?.decide(event, true) }
                return
            }
            TrainingEvent.Connected -> {
                caption(text(R.string.wake_connected), 38, 56, 136, 848, 90, mint)
                caption(text(R.string.wake_wait), 23, 88, 232, 784, 100, muted)
            }
            is TrainingEvent.Received -> {
                stopServer()
                test(event.candidate)
                return
            }
            TrainingEvent.Expired -> {
                notice(R.string.wake_expired)
                list()
                return
            }
        }
        button(text(R.string.wake_close), 326, 386, 308, click = ::list)
    }

    private fun test(candidate: Candidate?) {
        val model = candidate?.model ?: library.active ?: return exit()
        val preview = candidate != null
        var cutoff = if (preview) model.threshold else library.threshold
        val cancel = if (preview) ::list else ::exit
        page(text(if (preview) R.string.wake_preview else R.string.settings_row_sensitivity), cancel)
        family.trial = model
        caption(model.name, 27, 32, 88, 414, 60, mint)
        val status = caption("", 23, 32, 153, 414, 70)
        val hint = if (preview) R.string.wake_preview_prompt else R.string.wake_custom_help
        val info = caption(text(hint), 19, 54, 218, 370, 112, muted)
        val chart = WakeScoreChart(context)
        put(chart, 486, 116, 424, 132)
        val score = caption("", 19, 466, 248, 464, 46, muted)
        caption(text(R.string.tune_threshold), 20, 458, 303, 190, 56)
        val value = caption("", 24, 715, 302, 108, 56, mint)
        fun adjust(delta: Int) {
            cutoff = (cutoff + delta).coerceIn(5, 99)
            render(runtime.state.value.wakeTest)
        }
        val minus = button("−", 652, 302, 62) { adjust(-1) }
        val plus = button("+", 824, 302, 62) { adjust(1) }
        minus.contentDescription = text(R.string.tune_decrease)
        plus.contentDescription = text(R.string.tune_increase)
        val run = button(text(R.string.tune_start), 302, 389, 356, true) { runtime.startWakeTest(cutoff) }
        button(text(if (preview) R.string.wake_discard else R.string.dialog_cancel), 40, 389, 238, click = cancel)
        val apply = button(text(if (preview) R.string.wake_apply else R.string.tune_save), 682, 389, 238, true) {
            save({ data -> candidate?.let { data.applyCandidate(it, cutoff) } ?: data.copy(threshold = cutoff) }, ::exit)
        }
        testUpdate = { trial ->
            val busy = trial?.running == true
            info.setText(when {
                trial?.failed == true -> R.string.tune_failed_hint
                trial?.detected == true && trial.threshold == cutoff && preview -> R.string.wake_confirm_apply
                trial?.detected == false && !busy -> R.string.wake_custom_help
                else -> hint
            })
            status.text = when {
                busy -> text(R.string.wake_testing, model.name)
                trial == null -> text(R.string.tune_ready)
                trial.failed -> text(R.string.tune_failed)
                trial.threshold != cutoff -> text(R.string.tune_changed)
                trial.detected -> text(R.string.tune_hit)
                else -> text(R.string.tune_miss)
            }
            score.text = text(R.string.wake_decision,
                trial?.takeUnless { busy || it.failed }?.let { String.format(Locale.ROOT, "%.3f", it.peakMean) } ?: "—")
            chart.show(trial?.means.orEmpty(), trial?.threshold ?: cutoff)
            value.text = String.format(Locale.ROOT, "%.2f", cutoff / 100f)
            minus.enable(!busy && cutoff > 5)
            plus.enable(!busy && cutoff < 99)
            run.enable(!busy)
            run.setText(if (trial == null) R.string.tune_start else if (busy) R.string.tune_testing else R.string.tune_retry)
            apply.enable(!busy && (!preview || trial?.detected == true && trial.threshold == cutoff && !trial.failed))
        }
        render(null)
    }
}
