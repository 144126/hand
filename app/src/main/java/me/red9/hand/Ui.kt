package me.red9.hand

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListPopupWindow
import android.widget.TextView

/** The whole look: soft black and white, steps of grey, round corners by role. Red only ends a call or deletes. One place for every size and colour. */
object Ui {
    const val INK = 0xFF000000.toInt()
    const val PAPER = 0xFFFFFFFF.toInt()
    const val RAISED = 0xFF1C1C1E.toInt() // panels
    const val LIFT = 0xFF2C2C2E.toInt() // fields and second-choice buttons
    const val QUIET = 0xFFA6A6A6.toInt() // 8.6:1 on black
    const val EDGE = 0xFF5C5C5C.toInt() // only for what floats over other apps
    const val RED = 0xFFD70015.toInt() // 5.4:1 under white

    // corner sizes by role; a box inside a box takes the outer one less the padding
    const val PILL = 999
    const val PANEL = 24
    const val FIELD = 16

    fun dp(c: Context, v: Number) = (v.toFloat() * c.resources.displayMetrics.density + 0.5f).toInt()

    /** A rounded box. Android never rounds past half the shorter side, so PILL makes the ends full circles. */
    fun round(c: Context, fill: Int, radius: Int = FIELD, edge: Int = 0) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(c, radius).toFloat(); if (edge != 0) setStroke(dp(c, 1), edge)
    }

    fun text(c: Context, s: CharSequence, size: Number = 16, color: Int = PAPER, bold: Boolean = false) = TextView(c).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
        if (size.toFloat() >= 20) letterSpacing = -0.02f
        setLineSpacing(0f, if (size.toFloat() >= 20) 1.05f else 1.2f)
        includeFontPadding = false
    }

    fun button(c: Context, label: String, strong: Boolean = true, tap: () -> Unit) = text(c, label, 16, if (strong) INK else PAPER, true).apply {
        gravity = Gravity.CENTER; minHeight = dp(c, 52)
        setPadding(dp(c, 20), dp(c, 12), dp(c, 20), dp(c, 12))
        background = round(c, if (strong) PAPER else LIFT, PILL)
        pressable(tap)
    }

    fun icon(c: Context, res: Int, about: String, tap: () -> Unit) = ImageView(c).apply {
        setImageResource(res); imageTintList = ColorStateList.valueOf(PAPER); contentDescription = about
        scaleType = ImageView.ScaleType.CENTER; minimumWidth = dp(c, 48); minimumHeight = dp(c, 48)
        pressable(tap)
    }

    /** Answers the finger at once: shrinks a little on touch, then acts. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    fun View.pressable(tap: () -> Unit) {
        isClickable = true; isFocusable = true
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(v: View, i: android.view.accessibility.AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(v, i); i.className = "android.widget.Button" }
        }
        setOnClickListener { tap() }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
    }

    fun field(c: Context, hint: String, value: String = "", secret: Boolean = false, lines: Int = 1) = EditText(c).apply {
        setText(value); this.hint = hint; contentDescription = hint
        setTextColor(PAPER); setHintTextColor(QUIET); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        background = round(c, LIFT); minHeight = dp(c, 48)
        setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12))
        inputType = InputType.TYPE_CLASS_TEXT or when { secret -> InputType.TYPE_TEXT_VARIATION_PASSWORD; lines > 1 -> InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; else -> 0 }
        maxLines = maxOf(1, lines)
        textCursorDrawable = GradientDrawable().apply { setColor(PAPER); setSize(dp(c, 2), dp(c, 20)) }
    }

    /** One thing out of a list. id is what is saved, name is what he reads. */
    class Option(val id: String, val name: String, val about: String = "")

    /** A box that drops its list down when tapped. Options may arrive later, from the internet. */
    class Choice(c: Context, private val label: String, private var value: String, var options: List<Option>, private val save: (String) -> Unit) : LinearLayout(c) {
        private val now = text(c, "", 16)
        init {
            gravity = Gravity.CENTER_VERTICAL; background = round(c, LIFT); minimumHeight = dp(c, 52); setPadding(dp(c, 14), dp(c, 8), dp(c, 10), dp(c, 8))
            addView(now.at(0, weight = 1f)); addView(ImageView(c).apply { setImageResource(R.drawable.ic_down); imageTintList = ColorStateList.valueOf(PAPER) }.at(dp(c, 24), dp(c, 24), start = 8))
            pressable(::drop); show()
        }
        fun show() { val o = options.firstOrNull { it.id.equals(value, true) }; now.text = o?.name ?: value; contentDescription = "$label: ${now.text}" }
        private fun drop() {
            // what is saved stays in the list, even if the service no longer names it
            val all = if (value.isEmpty() || options.any { it.id.equals(value, true) }) options else listOf(Option(value, value)) + options
            val pop = ListPopupWindow(context)
            pop.anchorView = this; pop.isModal = true; pop.setBackgroundDrawable(round(context, INK, edge = EDGE).apply { val p = dp(context, 6); setPadding(p, p, p, p) }); pop.verticalOffset = dp(context, 4)
            pop.height = if (all.size > 6) dp(context, 380) else ViewGroup.LayoutParams.WRAP_CONTENT
            pop.setAdapter(object : ArrayAdapter<Option>(context, 0, all) {
                override fun getView(i: Int, old: View?, p: ViewGroup): View {
                    val o = all[i]; val on = o.id.equals(value, true); val ink = if (on) INK else PAPER
                    return column(context, text(context, o.name, 16, ink, on)).apply {
                        if (o.about.isNotEmpty()) addView(text(context, o.about, 13, if (on) INK else QUIET).at(top = 3))
                        gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(context, 52); setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10)); if (on) background = round(context, PAPER, FIELD - 6)
                    }
                }
            })
            pop.setOnItemClickListener { _, _, i, _ -> value = all[i].id; save(value); show(); pop.dismiss() }
            pop.show()
            pop.listView?.apply { divider = null; setSelection(all.indexOfFirst { it.id.equals(value, true) }.coerceAtLeast(0)) }
        }
    }

    /** Enter sends. Long text still wraps onto more lines. */
    fun sends(f: EditText, go: () -> Unit) {
        f.imeOptions = EditorInfo.IME_ACTION_SEND
        f.setRawInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        f.addTextChangedListener(object : android.text.TextWatcher { // the first letters mean a question is coming
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) { if (n > 0) Claude.ready() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, n: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        f.setOnEditorActionListener { _, a, e -> if (a == EditorInfo.IME_ACTION_SEND || e?.action == KeyEvent.ACTION_DOWN) { go(); true } else e != null }
    }

    fun column(c: Context, vararg v: View) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; v.forEach(::addView) }
    fun row(c: Context, vararg v: View) = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; v.forEach(::addView) }

    fun <T : View> T.at(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f, top: Int = 0, start: Int = 0, bottom: Int = 0, end: Int = 0): T {
        layoutParams = LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(context, start), dp(context, top), dp(context, end), dp(context, bottom)) }
        return this
    }

    /** A round on/off switch. */
    class Toggle(c: Context, var on: Boolean, about: String, private val change: (Boolean) -> Unit) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        init {
            contentDescription = about
            pressable { flip(!on); change(on) }
        }
        fun flip(v: Boolean) { on = v; stateDescription = if (v) "on" else "off"; invalidate() }
        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(dp(context, 64), dp(context, 48))
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val t = dp(context, 8).toFloat(); val b = height - t; val r = (b - t) / 2
            p.color = if (on) PAPER else OFF; c.drawRoundRect(0f, t, w, b, r, r, p)
            p.color = if (on) INK else PAPER; c.drawCircle(if (on) w - r else r, t + r, r - dp(context, 3), p)
        }
        private companion object { const val OFF = 0xFF48484A.toInt() }
    }

    /**
     * The mark: four fingers that are also sound bars.
     * Black with white bars = listening. White with black bars = hand is talking.
     */
    class Mark(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val now = FloatArray(4) { REST[it] }
        private var t = 0f
        init { contentDescription = "hand" }

        override fun onDraw(c: Canvas) {
            val call = Hub.call.value
            val working = Hub.task.value.isNotEmpty()
            val talking = call == Call.SPEAKING
            val w = width.toFloat(); val h = height.toFloat(); val line = w * 0.035f
            p.style = Paint.Style.FILL; p.color = if (talking) PAPER else INK; c.drawCircle(w / 2, h / 2, (w - line) / 2, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = line; p.color = if (talking) INK else PAPER; c.drawCircle(w / 2, h / 2, (w - line) / 2, p)
            p.style = Paint.Style.FILL

            t += 0.09f
            val live = call != Call.OFF || working
            val lv = Hub.level
            val left = w * 0.24f; val bw = w * 0.1f; val gap = w * 0.04f; val base = h * 0.74f; val tall = h * 0.5f
            for (i in 0..3) {
                val wave = (kotlin.math.sin(t * 2 + i * 0.9f) + 1) / 2
                val aim = when {
                    !live -> REST[i]
                    Hub.muted.value && call == Call.LISTENING -> 0.12f
                    call == Call.SPEAKING || call == Call.LISTENING && !working -> 0.22f + (lv * (1.5f - 0.25f * kotlin.math.abs(i - 1.5f))).coerceAtMost(0.78f) + 0.06f * wave
                    else -> 0.25f + 0.6f * wave
                }
                now[i] += (aim - now[i]) * 0.35f
                val x = left + i * (bw + gap); val top = base - bw * 1.5f - (tall - bw * 1.5f) * now[i].coerceIn(0f, 1f) // never so short that a finger turns into a dot
                c.drawRoundRect(x, top, x + bw, base, bw / 2, bw / 2, p)
            }
            if (Hub.muted.value && call != Call.OFF) { p.style = Paint.Style.STROKE; p.strokeWidth = w * 0.05f; p.strokeCap = Paint.Cap.ROUND; c.drawLine(w * 0.22f, h * 0.24f, w * 0.78f, h * 0.8f, p); p.style = Paint.Style.FILL }
            if (live && isShown) postInvalidateDelayed(33) // about 30 a second while alive, nothing at all when idle
        }
        private companion object { val REST = floatArrayOf(0.62f, 1f, 0.86f, 0.5f) }
    }
}
