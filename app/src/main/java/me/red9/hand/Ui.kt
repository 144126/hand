package me.red9.hand

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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

/** The whole look: black, white, straight lines, cut corners. One place for every size and colour. */
object Ui {
    const val INK = 0xFF000000.toInt()
    const val PAPER = 0xFFFFFFFF.toInt()
    const val RAISED = 0xFF161616.toInt()
    const val LIFT = 0xFF262626.toInt()
    const val QUIET = 0xFFA6A6A6.toInt() // 8.6:1 on black
    const val EDGE = 0xFF5C5C5C.toInt()

    fun dp(c: Context, v: Number) = (v.toFloat() * c.resources.displayMetrics.density + 0.5f).toInt()

    /** A box with its top-right and bottom-left corners cut off. */
    class Cut(private val fill: Int, private val edge: Int = 0, private val cut: Float, private val line: Float = 0f) : Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        override fun draw(c: Canvas) {
            val b = bounds; val i = line / 2
            path.rewind()
            path.moveTo(b.left + i, b.top + i); path.lineTo(b.right - cut, b.top + i); path.lineTo(b.right - i, b.top + cut)
            path.lineTo(b.right - i, b.bottom - i); path.lineTo(b.left + cut, b.bottom - i); path.lineTo(b.left + i, b.bottom - cut); path.close()
            p.style = Paint.Style.FILL; p.color = fill; c.drawPath(path, p)
            if (edge != 0) { p.style = Paint.Style.STROKE; p.strokeWidth = line; p.color = edge; c.drawPath(path, p) }
        }
        override fun setAlpha(a: Int) = Unit
        override fun setColorFilter(f: ColorFilter?) = Unit
        @Deprecated("needed by Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun cut(c: Context, fill: Int, edge: Int = 0, size: Number = 10) = Cut(fill, edge, dp(c, size).toFloat(), if (edge == 0) 0f else dp(c, 1.5).toFloat())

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
        background = if (strong) cut(c, PAPER) else cut(c, RAISED, EDGE)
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
        background = cut(c, LIFT); minHeight = dp(c, 48)
        setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12))
        inputType = InputType.TYPE_CLASS_TEXT or when { secret -> InputType.TYPE_TEXT_VARIATION_PASSWORD; lines > 1 -> InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; else -> 0 }
        maxLines = maxOf(1, lines)
        textCursorDrawable = android.graphics.drawable.GradientDrawable().apply { setColor(PAPER); setSize(dp(c, 2), dp(c, 20)) }
    }

    /** One thing out of a list. id is what is saved, name is what he reads. */
    class Option(val id: String, val name: String, val about: String = "")

    /** A box that drops its list down when tapped. Options may arrive later, from the internet. */
    class Choice(c: Context, private val label: String, private var value: String, var options: List<Option>, private val save: (String) -> Unit) : LinearLayout(c) {
        private val now = text(c, "", 16)
        init {
            gravity = Gravity.CENTER_VERTICAL; background = cut(c, LIFT); minimumHeight = dp(c, 52); setPadding(dp(c, 14), dp(c, 8), dp(c, 10), dp(c, 8))
            addView(now.at(0, weight = 1f)); addView(ImageView(c).apply { setImageResource(R.drawable.ic_down); imageTintList = ColorStateList.valueOf(PAPER) }.at(dp(c, 24), dp(c, 24), start = 8))
            pressable(::drop); show()
        }
        fun show() { val o = options.firstOrNull { it.id.equals(value, true) }; now.text = o?.name ?: value; contentDescription = "$label: ${now.text}" }
        private fun drop() {
            // what is saved stays in the list, even if the service no longer names it
            val all = if (value.isEmpty() || options.any { it.id.equals(value, true) }) options else listOf(Option(value, value)) + options
            val pop = ListPopupWindow(context)
            pop.anchorView = this; pop.isModal = true; pop.setBackgroundDrawable(cut(context, INK, PAPER, 12)); pop.verticalOffset = dp(context, 4)
            pop.height = if (all.size > 6) dp(context, 380) else ViewGroup.LayoutParams.WRAP_CONTENT
            pop.setAdapter(object : ArrayAdapter<Option>(context, 0, all) {
                override fun getView(i: Int, old: View?, p: ViewGroup): View {
                    val o = all[i]; val on = o.id.equals(value, true); val ink = if (on) INK else PAPER
                    return column(context, text(context, o.name, 16, ink, on)).apply {
                        if (o.about.isNotEmpty()) addView(text(context, o.about, 13, if (on) INK else QUIET).at(top = 3))
                        gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(context, 52); setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10)); if (on) setBackgroundColor(PAPER)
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
        f.setOnEditorActionListener { _, a, e -> if (a == EditorInfo.IME_ACTION_SEND || e?.action == KeyEvent.ACTION_DOWN) { go(); true } else e != null }
    }

    fun column(c: Context, vararg v: View) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; v.forEach(::addView) }
    fun row(c: Context, vararg v: View) = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; v.forEach(::addView) }

    fun <T : View> T.at(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f, top: Int = 0, start: Int = 0, bottom: Int = 0, end: Int = 0): T {
        layoutParams = LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(context, start), dp(context, top), dp(context, end), dp(context, bottom)) }
        return this
    }

    /** A slanted on/off switch that also says which it is. */
    class Toggle(c: Context, var on: Boolean, about: String, private val change: (Boolean) -> Unit) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
        private val path = Path()
        init {
            contentDescription = about
            pressable { flip(!on); change(on) }
        }
        fun flip(v: Boolean) { on = v; stateDescription = if (v) "on" else "off"; invalidate() }
        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(dp(context, 64), dp(context, 48))
        override fun onDraw(c: Canvas) {
            val s = dp(context, 8).toFloat(); val t = dp(context, 10).toFloat(); val b = height - t; val w = width.toFloat()
            fun slant(l: Float, r: Float) { path.rewind(); path.moveTo(l + s, t); path.lineTo(r, t); path.lineTo(r - s, b); path.lineTo(l, b); path.close() }
            slant(1f, w - 1); p.color = if (on) PAPER else LIFT; p.style = Paint.Style.FILL; c.drawPath(path, p)
            val k = dp(context, 24).toFloat(); val g = dp(context, 4).toFloat()
            path.rewind()
            val l = if (on) w - k - g else g
            path.moveTo(l + s * 0.7f, t + g); path.lineTo(l + k, t + g); path.lineTo(l + k - s * 0.7f, b - g); path.lineTo(l, b - g); path.close()
            p.color = if (on) INK else QUIET; c.drawPath(path, p)
            p.textSize = dp(context, 11).toFloat(); p.color = if (on) INK else PAPER
            c.drawText(if (on) "on" else "off", if (on) dp(context, 12).toFloat() else w - dp(context, 28), height / 2f + p.textSize * 0.35f, p)
        }
    }

    /**
     * The mark: four fingers that are also sound bars.
     * Black with white bars = listening. White with black bars = hand is talking.
     */
    class Mark(c: Context) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val now = FloatArray(4) { REST[it] }
        private var t = 0f
        init { contentDescription = "hand" }

        override fun onDraw(c: Canvas) {
            val call = Hub.call.value
            val working = Hub.task.value.isNotEmpty()
            val talking = call == Call.SPEAKING
            val w = width.toFloat(); val h = height.toFloat(); val k = w * 0.2f; val o = w * 0.02f
            path.rewind(); path.moveTo(o, o); path.lineTo(w - k, o); path.lineTo(w - o, k); path.lineTo(w - o, h - o); path.lineTo(k, h - o); path.lineTo(o, h - k); path.close()
            p.style = Paint.Style.FILL; p.color = if (talking) PAPER else INK; c.drawPath(path, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = w * 0.035f; p.color = if (talking) INK else PAPER; c.drawPath(path, p)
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
                val x = left + i * (bw + gap); val top = base - tall * now[i].coerceIn(0.08f, 1f)
                path.rewind(); path.moveTo(x, base); path.lineTo(x, top + bw * 0.6f); path.lineTo(x + bw, top); path.lineTo(x + bw, base); path.close()
                c.drawPath(path, p)
            }
            if (Hub.muted.value && call != Call.OFF) { p.style = Paint.Style.STROKE; p.strokeWidth = w * 0.05f; c.drawLine(w * 0.22f, h * 0.24f, w * 0.78f, h * 0.8f, p); p.style = Paint.Style.FILL }
            if (live && isShown) postInvalidateDelayed(33) // about 30 a second while alive, nothing at all when idle
        }
        private companion object { val REST = floatArrayOf(0.62f, 1f, 0.86f, 0.5f) }
    }
}
