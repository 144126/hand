package me.red9.hand

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlin.coroutines.resume

/** The fingers. Each action waits for the screen to calm down, so what comes back is always the new screen. */
class Hands(private val s: HandService, private val eyes: Eyes) {
    /** One pair of hands: the call and a running task never touch the screen at the same time. */
    val busy = Mutex()

    @Volatile var seen: Screen = Screen("", "", emptyList(), 0, false)
        private set

    /** fresh: do not trust Android's saved copy of the screen. Slower, for when nothing seems to have changed. */
    fun look(fresh: Boolean = false): Screen { if (fresh) s.clearCache(); return eyes.read().also { seen = it } }

    /** Nothing changed yet: give a slow page or app a little longer before saying so. */
    suspend fun late_change(before: Int, most: Long): Screen {
        val end = SystemClock.uptimeMillis() + most
        while (seen.sig == before && SystemClock.uptimeMillis() < end) { delay(120); look() }
        return if (seen.sig == before) look(fresh = true) else settle(SystemClock.uptimeMillis())
    }

    /** Waits for an app to really be in front, however slowly it starts. */
    suspend fun there(target: String?, before: String, since: Long, most: Long = 8000) {
        while (true) {
            val now = s.top_root()?.packageName?.toString()
            val spent = SystemClock.uptimeMillis() - since
            if (now != null && now == target && (now != before || s.last_window >= since || spent > 900)) break
            if (now != null && now != before && now != target && spent > (if (target == null) 60 else 2500)) break // something else came up first, like a chooser
            if (spent > most) break
            delay(20)
        }
        if (BuildConfig.DEBUG) android.util.Log.i("hand", "hands: there after ${SystemClock.uptimeMillis() - since} ms")
    }

    suspend fun arrive(target: String?, before: String, since: Long, most: Long = 8000): Screen { there(target, before, since, most); return settle(since) }

    /**
     * Waits until the app stops changing, then reads. Fast when nothing happens, patient when a page opens.
     * Some apps never go quiet: there it is enough that three looks in a row show the same, as long as it is not [old].
     */
    suspend fun settle(since: Long, old: Int = 0): Screen {
        val from = SystemClock.uptimeMillis()
        var same = 0; var next = from + 60
        while (true) {
            val now = SystemClock.uptimeMillis()
            val spent = now - since
            val moved = s.last_event >= since
            val opened = s.last_window >= since
            val quiet = now - maxOf(s.last_event, since)
            if (moved && quiet >= (if (opened) 200 else 110)) break
            if (!moved && spent >= 380) break
            if (spent >= (if (opened) 2500 else 1000)) break // videos and animations never go quiet
            if (moved && now >= next) {
                // a glance only: in the middle of a move a real look can take seconds
                val was = seen.sig; val scr = eyes.read(now + 120)?.also { seen = it }
                same = if (scr != null && scr.sig == was && scr.sig != old && scr.named >= 3 && !scr.loading) same + 1 else 0
                if (same == 2) break
                next = SystemClock.uptimeMillis() + if (scr == null) 200 else 60
            }
            delay(15)
        }
        val calm = SystemClock.uptimeMillis()
        var scr = look()
        while ((scr.named < 3 || scr.loading && scr.named < 8) && SystemClock.uptimeMillis() - calm < 2100) { delay(100); scr = look() }
        if (BuildConfig.DEBUG) android.util.Log.i("hand", "hands: calm after ${calm - from} ms, read after ${SystemClock.uptimeMillis() - from} ms")
        return scr
    }

    /** A scroll is over when the list itself stops moving, whatever else the app is animating. */
    private suspend fun settle_scroll(since: Long): Screen {
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (s.last_scroll >= since && now - s.last_scroll >= 90) break
            if (s.last_scroll < since && now - since >= 380 || now - since > 3000) break
            delay(15)
        }
        return look().let { if (it.loading && it.named < 8) settle(SystemClock.uptimeMillis()) else it }
    }

    /** Finds the same thing again if the screen moved since the model saw it. */
    fun find(from: Screen, n: Int): Item? {
        val it = from.items.getOrNull(n - 1) ?: return null
        val node = it.node ?: return null
        if (node.refresh() && node.isVisibleToUser) {
            val box = Rect().also(node::getBoundsInScreen)
            return Item(it.n, it.kind, it.label, box, node, it.key)
        }
        return look().items.filter { x -> x.key == it.key }.minByOrNull { x -> kotlin.math.abs(x.box.centerY() - it.box.centerY()) }
    }

    suspend fun tap(it: Item) {
        val t = SystemClock.uptimeMillis()
        var n: AccessibilityNodeInfo? = it.node
        while (n != null && !n.isClickable) n = n.parent?.takeIf { p -> Rect().also(p::getBoundsInScreen).let { b -> b.height() < it.box.height() * 4 } }
        if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            // some apps accept a click and ignore it; only a real finger works there
            while (SystemClock.uptimeMillis() - t < 350) { if (s.last_event >= t) return; delay(20) }
            if (!it.node!!.refresh()) return
        }
        finger(it.box.exactCenterX(), it.box.exactCenterY())
    }

    suspend fun hold(it: Item): Boolean = hold(it.box.exactCenterX(), it.box.exactCenterY(), it.node)

    /** Some lists take a long press only as an action, some only from a finger, and some offer the action without saying they are long-clickable. */
    suspend fun hold(x: Float, y: Float, at: AccessibilityNodeInfo? = null): Boolean {
        fun can(n: AccessibilityNodeInfo) = n.isLongClickable || n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }
        val n = at ?: seen.items.filter { it.node != null && it.box.contains(x.toInt(), y.toInt()) && can(it.node) }.minByOrNull { it.box.width() * it.box.height() }?.node
        if (n != null && can(n) && n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
        return press(x, y, 650)
    }

    suspend fun finger(x: Float, y: Float) = press(x, y, 20)
    suspend fun press(x: Float, y: Float, ms: Long) = play(listOf(stroke(x, y, x, y, 0, ms)), x, y)

    suspend fun double_tap(x: Float, y: Float) = play(listOf(stroke(x, y, x, y, 0, 20), stroke(x, y, x, y, 120, 20)), x, y)

    suspend fun swipe(a: PointF, b: PointF, ms: Long = 260) = play(listOf(stroke(a.x, a.y, b.x, b.y, 0, ms)), a.x, a.y, b.x, b.y)

    /** Press until the app picks the thing up, move, rest a moment so the drop spot notices, let go. */
    suspend fun drag(a: PointF, b: PointF): Boolean {
        val far = floatArrayOf(a.x, a.y, b.x, b.y)
        val down = stroke(a.x, a.y, a.x, a.y, 0, 20, more = true)
        if (!play(listOf(down), *far)) return false
        delay(900) // android ends a still stroke at once, whatever its length, but the finger stays down until the next one
        val move = down.continueStroke(line(a.x, a.y, b.x, b.y), 0, 700, true)
        if (!play(listOf(move), *far)) return false
        return play(listOf(move.continueStroke(line(b.x, b.y, b.x, b.y), 0, 300, false)), *far)
    }

    suspend fun pinch(c: PointF, out: Boolean): Boolean {
        val r = s.box().width() * 0.35f
        val q = r * 0.2f
        val (from, to) = if (out) q to r else r to q
        return play(listOf(stroke(c.x - from, c.y, c.x - to, c.y, 0, 350), stroke(c.x + from, c.y, c.x + to, c.y, 0, 350)), c.x, c.y)
    }

    private fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, at: Long, ms: Long, more: Boolean = false) = StrokeDescription(line(x1, y1, x2, y2), at, ms, more)

    /** Kept on the screen: android refuses a movement that leaves it. */
    private fun line(x1: Float, y1: Float, x2: Float, y2: Float): Path {
        val b = s.box()
        fun fx(v: Float) = v.coerceIn(1f, b.width() - 2f)
        fun fy(v: Float) = v.coerceIn(1f, b.height() - 2f)
        return Path().apply { moveTo(fx(x1), fy(y1)); if (x1 != x2 || y1 != y2) lineTo(fx(x2), fy(y2)) }
    }

    private suspend fun play(strokes: List<StrokeDescription>, vararg xy: Float): Boolean {
        val back = if (s.at != 0) null else s.orb?.step_aside(xy) // our own button must never catch the tap
        val ok = suspendCancellableCoroutine { c ->
            val g = GestureDescription.Builder().setDisplayId(s.at).apply { strokes.forEach(::addStroke) }.build()
            val cb = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
                override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
            }
            if (!s.dispatchGesture(g, cb, s.main)) c.resume(false)
        }
        back?.invoke()
        return ok
    }

    /** Puts text in a field, three ways, checking each one really worked. */
    suspend fun type(target: Item?, text: String, add: Boolean): String? {
        var node = target?.node ?: s.focused_field()
        for (i in 1..12) { if (node != null) break; delay(100); node = s.focused_field() } // a search box may still be opening
        if (node == null) return "No field has the cursor. Give the number of a field: type(n, text)."
        if (target != null && target.kind == "slider") {
            val v = Regex("-?[0-9.]+").find(text)?.value?.toFloatOrNull() ?: return "For a slider, text must be a number from 0 to 100."
            val r = node.rangeInfo ?: return "That slider is gone."
            val ok = node.performAction(android.R.id.accessibilityActionSetProgress, Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, r.min + (r.max - r.min) * v.coerceIn(0f, 100f) / 100) })
            return if (ok) null else "The slider did not move. Use gesture(\"swipe\") along it."
        }
        val field = if (node.isEditable) node else {
            // search bars are often a button that opens the real field
            tap(target!!)
            settle(SystemClock.uptimeMillis())
            s.focused_field() ?: return "[${target.n}] is not a text field and none opened when it was tapped. Pick a line that says \"field\"."
        }
        if (!field.isFocused) { field.performAction(AccessibilityNodeInfo.ACTION_FOCUS); field.performAction(AccessibilityNodeInfo.ACTION_CLICK); delay(80); field.refresh() }
        val old = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val want = if (add) old + text else text
        fun landed(): Boolean {
            field.refresh()
            val now = field.text?.toString().orEmpty()
            return field.isPassword && now.length >= text.length || want.isEmpty() && (now.isEmpty() || field.isShowingHintText) || want.isNotEmpty() && squash(now).contains(squash(want).take(60))
        }
        field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, want) })
        for (i in 1..4) { if (landed()) return null; delay(60) }
        s.inputMethod?.currentInputConnection?.let { c ->
            if (!add) { val len = (field.text?.length ?: 0); if (len > 0) { c.setSelection(0, len); c.deleteSurroundingText(0, 0) } }
            c.commitText(text, 1, null)
            for (i in 1..5) { delay(60); if (landed()) return null }
        }
        s.copy(text)
        field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        for (i in 1..4) { delay(60); if (landed()) return null }
        return "The text may not have gone in. Check the field on the new screen before going on."
    }

    /** Boxes tidy what goes in: 08031234567 becomes 0803 123 4567, 5000 becomes 5,000. Compare only what was really typed. */
    private fun squash(t: String) = t.filter(Char::isLetterOrDigit).ifEmpty { t.filterNot(Char::isWhitespace) }

    /** Enter, search, send or go: whatever the keyboard's action key would do. */
    fun enter(): Boolean {
        val f = s.focused_field()
        if (f != null && f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return true
        val c = s.inputMethod?.currentInputConnection ?: return false
        c.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        c.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        return true
    }

    /** Jumps straight to something the app has loaded but not shown yet. No use for lists that load as they scroll. */
    suspend fun jump(q: String): Boolean {
        val n = eyes.locate(q) ?: return false
        val t = SystemClock.uptimeMillis()
        if (!n.performAction(android.R.id.accessibilityActionShowOnScreen)) return false
        settle_scroll(t)
        return true
    }

    /** Scrolls the given list, or the biggest one. Returns false at the end. */
    suspend fun scroll(dir: String, target: Item?): Boolean {
        val before = seen.sig
        val side = dir == "left" || dir == "right"
        val node = target?.node?.let { up_to_scroller(it) } ?: biggest_scroller(side)
        val t = SystemClock.uptimeMillis()
        val action = when (dir) {
            "up" -> listOf(android.R.id.accessibilityActionScrollUp, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "left" -> listOf(android.R.id.accessibilityActionScrollLeft, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            "right" -> listOf(android.R.id.accessibilityActionScrollRight, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            else -> listOf(android.R.id.accessibilityActionScrollDown, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        val able = node?.actionList?.map { it.id }.orEmpty()
        val done = node != null && action.any { it in able && node.performAction(it) }
        if (done) { settle_scroll(t); if (seen.sig != before) return true }
        val b = node?.let { Rect().also(it::getBoundsInScreen) } ?: s.box().let { Rect(0, it.height() / 5, it.width(), it.height() * 4 / 5) }
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val dx = b.width() * 0.32f; val dy = b.height() * 0.32f
        val t2 = SystemClock.uptimeMillis()
        when (dir) {
            "up" -> swipe(PointF(cx, cy - dy), PointF(cx, cy + dy))
            "left" -> swipe(PointF(cx - dx, cy), PointF(cx + dx, cy))
            "right" -> swipe(PointF(cx + dx, cy), PointF(cx - dx, cy))
            else -> swipe(PointF(cx, cy + dy), PointF(cx, cy - dy))
        }
        settle_scroll(t2)
        return seen.sig != before
    }

    private fun up_to_scroller(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var x: AccessibilityNodeInfo? = n
        while (x != null && !x.isScrollable) x = x.parent
        return x
    }

    private fun biggest_scroller(side: Boolean): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var size = 0L
        fun go(n: AccessibilityNodeInfo, d: Int) {
            if (d > 60) return
            if (n.isScrollable && n.isVisibleToUser) {
                val ids = n.actionList.map { it.id }
                val is_side = (android.R.id.accessibilityActionScrollLeft in ids || android.R.id.accessibilityActionScrollRight in ids) &&
                    android.R.id.accessibilityActionScrollDown !in ids && android.R.id.accessibilityActionScrollUp !in ids
                val b = Rect().also(n::getBoundsInScreen)
                val a = b.width() * b.height().toLong()
                if (is_side == side && a > size) { best = n; size = a }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { go(it, d + 1) }
        }
        s.top_root()?.let { go(it, 0) }
        return best
    }
}
