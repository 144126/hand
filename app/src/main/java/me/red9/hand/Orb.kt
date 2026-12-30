package me.red9.hand

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.red9.hand.Ui.at
import me.red9.hand.Ui.dp
import me.red9.hand.Ui.pressable
import kotlin.math.abs

/** The floating button and everything that opens from it. It sits over every app. */
@SuppressLint("ClickableViewAccessibility")
class Orb(private val s: HandService) {
    private val wm = s.getSystemService(WindowManager::class.java)
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val size = dp(s, 56)

    private val mark = Ui.Mark(s)
    private val mark_at = window(size, size)
    private var menu: View? = null
    private var bar: View? = null
    private var card: View? = null
    private var strip: ScrollView? = null
    private val strip_text = Ui.text(s, "", 15)
    private var strip_at: LayoutParams? = null
    private var tall = false
    private var touched_at = 0L
    private var follow = false // spoken words are coming in, so stay at the end
    private val shown = LinkedHashMap<View, LayoutParams>()

    init {
        val b = s.display_box()
        mark_at.x = Cfg.orb_x.toIntOrNull()?.coerceIn(0, b.width() - size) ?: (b.width() - size - dp(s, 6))
        mark_at.y = Cfg.orb_y.toIntOrNull()?.coerceIn(0, b.height() - size) ?: (b.height() * 2 / 5)
        mark.setOnTouchListener(Drag())
        ui.launch { combine(Hub.app_open, Hub.call, Hub.task) { open, _, _ -> open }.collect { open -> if (open || !Cfg.orb) { close_all(); drop(mark) } else { put(mark, mark_at); awake() }; mark.invalidate() } }
        ui.launch { Hub.caption.collectLatest { caption(it); if (!follow) roll(); delay(9000); if (Hub.call.value == Call.OFF && Hub.task.value.isEmpty()) hide_strip() } }
        ui.launch { combine(Hub.call, Hub.task) { c, t -> c != Call.OFF || t.isNotEmpty() }.collect { live -> if (!live && Hub.caption.value.isEmpty()) hide_strip(); if (menu != null) open_menu() } }
        ui.launch { combine(Hub.ask, Hub.app_open) { a, open -> a.takeIf { !open } }.collect(::question) }
        ui.launch { Hub.problem.collect { if (it.isNotEmpty()) caption(it) } }
    }

    fun refresh() { ui.launch { if (Cfg.orb && !Hub.app_open.value) put(mark, mark_at) else drop(mark) } }
    fun remove() { ui.cancel(); shown.keys.toList().forEach(::drop) }

    private fun window(w: Int, h: Int) = LayoutParams(w, h, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_NO_LIMITS or LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)
        .apply { gravity = Gravity.TOP or Gravity.START; layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS; setFitInsetsTypes(0) }

    /** Fails only when Android has just switched the service off under us; then there is nothing to show on. */
    private fun put(v: View, p: LayoutParams) { runCatching { if (v in shown) wm.updateViewLayout(v, p) else { wm.addView(v, p); shown[v] = p } } }
    private fun drop(v: View?) { if (v != null && shown.remove(v) != null) wm.removeView(v) }
    private fun close_all() { close_menu(); close_bar(); drop(card); card = null; hide_strip() }

    /** A job needs the screen on; a plain call does not. */
    private fun awake() {
        val on = Hub.task.value.isNotEmpty()
        val f = if (on) mark_at.flags or LayoutParams.FLAG_KEEP_SCREEN_ON else mark_at.flags and LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        if (f != mark_at.flags) { mark_at.flags = f; if (mark in shown) wm.updateViewLayout(mark, mark_at) }
    }

    // ---- staying out of the way of our own taps ----

    /** Where our own windows are right now. */
    fun areas(): List<Rect> = runCatching { shown.keys.toList().map { v -> IntArray(2).also(v::getLocationOnScreen).let { Rect(it[0], it[1], it[0] + v.width, it[1] + v.height) } } }.getOrDefault(emptyList())

    /** Lets a planned finger movement pass through our windows. Returns how to undo it, or null if nothing was in the way. */
    suspend fun step_aside(xy: FloatArray): (suspend () -> Unit)? = withContext(Dispatchers.Main) {
        val pts = ArrayList<Pair<Int, Int>>()
        for (i in 0..12) { val k = i / 12f; val x2 = xy.getOrElse(2) { xy[0] }; val y2 = xy.getOrElse(3) { xy[1] }; pts += (xy[0] + (x2 - xy[0]) * k).toInt() to (xy[1] + (y2 - xy[1]) * k).toInt() }
        if (areas().none { b -> pts.any { b.contains(it.first, it.second) } }) return@withContext null
        shown.forEach { (v, p) -> p.flags = p.flags or LayoutParams.FLAG_NOT_TOUCHABLE; wm.updateViewLayout(v, p) }
        delay(80)
        suspend { withContext(Dispatchers.Main) { shown.forEach { (v, p) -> p.flags = p.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv(); wm.updateViewLayout(v, p) } } }
    }

    // ---- the button ----

    private inner class Drag : View.OnTouchListener {
        var x0 = 0f; var y0 = 0f; var px = 0; var py = 0; var moving = false; var held = false
        val slop = ViewConfiguration.get(s).scaledTouchSlop
        val hold = Runnable { held = true; mark.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); close_menu(); Voice.toggle() }
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.rawX; y0 = e.rawY; px = mark_at.x; py = mark_at.y; moving = false; held = false; v.postDelayed(hold, 450); v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(70).start() }
                MotionEvent.ACTION_MOVE -> {
                    if (!moving && (abs(e.rawX - x0) > slop || abs(e.rawY - y0) > slop) && !held) { moving = true; v.removeCallbacks(hold); close_menu(); hide_strip() }
                    if (moving) { val b = s.display_box(); mark_at.x = (px + e.rawX - x0).toInt().coerceIn(0, b.width() - size); mark_at.y = (py + e.rawY - y0).toInt().coerceIn(dp(s, 24), b.height() - size - dp(s, 24)); wm.updateViewLayout(mark, mark_at) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(hold); v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                    if (moving) { val b = s.display_box(); val m = dp(s, 6); mark_at.x = if (mark_at.x + size / 2 < b.width() / 2) m else b.width() - size - m; wm.updateViewLayout(mark, mark_at); Cfg.orb_x = mark_at.x.toString(); Cfg.orb_y = mark_at.y.toString(); if (live()) caption(Hub.caption.value) }
                    else if (!held && e.actionMasked == MotionEvent.ACTION_UP) { mark.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); if (menu != null) close_menu() else if (bar != null) close_bar() else open_menu() }
                }
            }
            return true
        }
    }

    private fun live() = Hub.call.value != Call.OFF || Hub.task.value.isNotEmpty()
    private fun right_side() = mark_at.x + size / 2 > s.display_box().width() / 2

    // ---- quick buttons ----

    private fun close_menu() { drop(menu); menu = null }

    private fun open_menu() {
        close_menu()
        if (Cfg.helper) Brain.warm() else Claude.warm()
        val calling = Hub.call.value != Call.OFF
        val busy = Hub.task.value.isNotEmpty()
        fun cell(res: Int, label: String, strong: Boolean = false, red: Boolean = false, tap: () -> Unit) = LinearLayout(s).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; contentDescription = label
            background = Ui.round(s, if (red) Ui.RED else if (strong) Ui.PAPER else Ui.LIFT)
            val ink = if (strong && !red) Ui.INK else Ui.PAPER
            addView(ImageView(s).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(ink) }, dp(s, 24), dp(s, 24))
            addView(Ui.text(s, label, 12, ink).at(LayoutParams.WRAP_CONTENT, top = 4))
            pressable(tap)
        }
        val talk = if (calling) cell(R.drawable.ic_end, "end", red = true) { close_menu(); Voice.hang_up() } else cell(R.drawable.ic_talk, "talk", true) { close_menu(); Voice.join() }
        val mute = cell(R.drawable.ic_mute, if (Hub.muted.value) "unmute" else "mute") { Hub.muted.value = !Hub.muted.value; mark.invalidate(); close_menu() }.apply { if (!calling) { alpha = 0.45f; isEnabled = false } }
        val keys = cell(R.drawable.ic_keys, "type") { close_menu(); open_bar() }
        val pic = cell(R.drawable.ic_pic, "attach") { close_menu(); pick() }
        val words = cell(R.drawable.ic_words, if (Cfg.captions) "words off" else "words on") { Cfg.captions = !Cfg.captions; close_menu(); if (Cfg.captions) caption(Hub.caption.value.ifEmpty { "words are on" }) else hide_strip() }
        val last = if (busy) cell(R.drawable.ic_stop, "stop job", true) { close_menu(); Hub.stop() } else cell(R.drawable.ic_app, "open app") { close_menu(); s.startActivity(Intent(s, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        val w = dp(s, 72); val h = dp(s, 64); val g = 4
        fun line(vararg v: View) = Ui.row(s, *v.mapIndexed { i, x -> x.at(w, h, start = if (i == 0) 0 else g) }.toTypedArray())
        val pad = dp(s, Ui.PANEL - Ui.FIELD)
        val box = Ui.column(s, line(talk, mute, keys), line(pic, words, last).at(LayoutParams.WRAP_CONTENT, top = g)).apply { background = Ui.round(s, Ui.INK, Ui.PANEL, Ui.EDGE); setPadding(pad, pad, pad, pad) }
        val bw = w * 3 + dp(s, g) * 2 + pad * 2; val bh = h * 2 + dp(s, g) + pad * 2
        val d = s.display_box()
        val p = window(bw, bh).apply {
            x = if (right_side()) mark_at.x - bw - dp(s, 6) else mark_at.x + size + dp(s, 6)
            y = (mark_at.y + size / 2 - bh / 2).coerceIn(dp(s, 32), d.height() - bh - dp(s, 32))
            flags = flags or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        box.setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_OUTSIDE && !Rect(mark_at.x, mark_at.y, mark_at.x + size, mark_at.y + size).contains(e.rawX.toInt(), e.rawY.toInt())) box.post { close_menu() }; false }
        menu = box; put(box, p)
        box.alpha = 0f; box.translationX = dp(s, if (right_side()) 10 else -10).toFloat(); box.animate().alpha(1f).translationX(0f).setDuration(120).start()
    }

    private fun pick() = s.startActivity(Intent(s, PickActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))

    // ---- typing ----

    fun close_bar() { bar?.let { s.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }; drop(bar); bar = null }

    fun open_bar() {
        close_bar()
        val f = Ui.field(s, if (Hub.ask.value != null) "your answer" else "tell hand what to do", lines = 4)
        fun go() { val t = f.text.toString(); close_bar(); Hub.typed(t) }
        Ui.sends(f, ::go)
        f.setOnKeyListener { _, k, _ -> if (k == KeyEvent.KEYCODE_BACK) { close_bar(); true } else false }
        val files = synchronized(Hub.attached) { Hub.attached.filter { !it.told } }
        val line = Ui.row(s, Ui.icon(s, R.drawable.ic_pic, "attach a picture or file") { close_bar(); pick() }, f.at(0, weight = 1f, start = 4, end = 4), Ui.icon(s, R.drawable.ic_send, "send") { go() })
        val box = Ui.column(s).apply {
            if (files.isNotEmpty()) addView(Ui.text(s, "with " + files.joinToString { it.name }, 13, Ui.QUIET).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }.at(start = 12, top = 4, bottom = 6))
            addView(line); val g = dp(s, 8); val p = dp(s, Ui.PANEL - Ui.FIELD)
            background = InsetDrawable(Ui.round(s, Ui.INK, Ui.PANEL, Ui.EDGE), g, 0, g, g); setPadding(g + p, p, g + p, g + p)
        }
        val p = window(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
            flags = LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or LayoutParams.FLAG_LAYOUT_IN_SCREEN
            softInputMode = LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
        }
        bar = box; put(box, p)
        f.requestFocus()
        f.postDelayed({ s.getSystemService(InputMethodManager::class.java).showSoftInput(f, 0) }, 80)
    }

    // ---- hand's words, one line high ----

    private fun hide_strip() { drop(strip) }

    private fun caption(t: String) {
        if (t.isBlank() || !Cfg.captions || Hub.app_open.value) return
        val sv = strip ?: ScrollView(s).apply {
            isVerticalScrollBarEnabled = false; background = Ui.round(s, Ui.INK, Ui.FIELD, Ui.EDGE)
            setPadding(dp(s, 12), dp(s, 8), dp(s, 12), dp(s, 8))
            addView(strip_text)
            var y0 = 0f
            setOnTouchListener { _, e -> // drag to read back, tap for more lines
                touched_at = SystemClock.uptimeMillis()
                if (e.action == MotionEvent.ACTION_DOWN) y0 = e.rawY
                if (e.action == MotionEvent.ACTION_UP && abs(e.rawY - y0) < dp(s, 6)) { tall = !tall; place_strip() }
                false
            }
            strip = this
        }
        val old = strip_text.text.toString()
        if (old != t) { follow = old.isNotEmpty() && t.startsWith(old); strip_text.text = t; if (!follow) sv.scrollTo(0, 0) }
        if (sv !in shown || tall) place_strip()
        if (follow && SystemClock.uptimeMillis() - touched_at > 4000) sv.post { sv.smoothScrollTo(0, strip_text.height) }
    }

    /** Words that arrive all at once roll by a line at a time, at reading speed. Spoken words just keep up with the voice. */
    private suspend fun roll() {
        val sv = strip ?: return
        delay(300)
        while (sv in shown && sv.canScrollVertically(1)) { delay(1700); if (SystemClock.uptimeMillis() - touched_at > 4000) sv.smoothScrollBy(0, strip_text.lineHeight) }
    }

    private fun place_strip() {
        val sv = strip ?: return
        val one = strip_text.lineHeight
        val gap = dp(s, 6)
        val w = s.display_box().width() - size - gap * 4
        strip_text.measure(View.MeasureSpec.makeMeasureSpec(w - dp(s, 24), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val h = one * (if (tall) strip_text.lineCount.coerceIn(1, 5) else 1) + dp(s, 16)
        val p = strip_at ?: window(0, 0).also { strip_at = it }
        p.width = w; p.height = h
        p.x = if (right_side()) gap else mark_at.x + size + gap
        p.y = (mark_at.y + (size - (one + dp(s, 16))) / 2).coerceAtMost(s.display_box().height() - h - dp(s, 32))
        put(sv, p)
    }

    // ---- a question only Ed can answer ----

    private fun question(a: Ask?) {
        drop(card); card = null
        if (a == null) return
        val born = SystemClock.uptimeMillis()
        fun say(t: String) { if (SystemClock.uptimeMillis() - born < 500 || Hub.self) return; drop(card); card = null; Hub.typed(t) } // a tap meant for the app under it must not count as an answer
        val go = if (a.yes_no) Ui.row(s, Ui.button(s, "no", false) { say("no") }.at(0, weight = 1f), Ui.button(s, "yes") { say("yes") }.at(0, weight = 1f, start = 8))
        else Ui.row(s, Ui.button(s, "stop job", false) { Hub.stop() }.at(0, weight = 1f), Ui.button(s, "answer") { open_bar() }.at(0, weight = 1f, start = 8))
        val box = Ui.column(s, Ui.text(s, a.text, 18, bold = true).apply { maxLines = 8 }, go.at(top = 16)).apply { background = Ui.round(s, Ui.INK, Ui.PANEL, Ui.EDGE); val p = dp(s, 18); setPadding(p, p, p, p) }
        card = box
        put(box, window(s.display_box().width() - dp(s, 24), LayoutParams.WRAP_CONTENT).apply { gravity = (if (bar == null) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL; y = dp(s, 12); // never on top of what he is typing
            setFitInsetsTypes(WindowInsets.Type.systemBars()) })
        box.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }
}
