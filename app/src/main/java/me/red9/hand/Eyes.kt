package me.red9.hand

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** One thing on the screen a model can point at by number. */
class Item(val n: Int, val kind: String, val label: String, val box: Rect, val node: AccessibilityNodeInfo?, val key: String)

class Screen(val pkg: String, val text: String, val items: List<Item>, val named: Int, val loading: Boolean) {
    val sig = text.hashCode()
}

/** What the formatter needs from a node, so the wording can be tested without a phone. */
class Bit(
    val kind: String, val words: String, val state: String, val id: String, val box: Rect,
    val act: Boolean, val scrolls: String, val node: AccessibilityNodeInfo?, val kids: List<Bit>,
    val value: String? = null,
)

/**
 * Turns the screen into a short numbered list:
 *   [4] item "Mummy · ok thank you · 9:41 PM"
 * One number per line, and that number is all a model ever needs to act.
 */
class Eyes(private val s: HandService) {

    private class Walk(val full: Rect, val ours: List<Rect>, val end: Long) { var count = 0; var hidden = 0; var loading = false; var late = false }

    // every question to an app that is drawing waits for its next frame. so it is asked for many parts at a time, and may not break off
    private val MANY = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST or AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE

    fun read(): Screen = read(Long.MAX_VALUE)!!

    /** Null when the app is too busy to be read before end. */
    fun read(end: Long): Screen? {
        val full = s.box()
        val out = Page(full)
        var pkg = ""
        var keyboard = false
        val walk = Walk(full, if (s.at != 0) emptyList() else s.orb?.areas().orEmpty(), end)
        val covered = ArrayList<Rect>()

        for (w in s.wins()) { // top window first
            val b = Rect().also(w::getBoundsInScreen)
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> { keyboard = true; continue }
                AccessibilityWindowInfo.TYPE_APPLICATION -> if (w.isInPictureInPictureMode) continue
                AccessibilityWindowInfo.TYPE_SYSTEM -> if (s.is_bar(b, full)) continue
                else -> continue // overlays, ours included
            }
            if (covered.any { it.contains(b) }) continue
            val root = w.getRoot(MANY) ?: continue
            val name = root.packageName?.toString().orEmpty()
            val bit = build(root, walk, 0)
            if (walk.late) return null
            if (bit == null) continue
            if (pkg.isEmpty()) {
                pkg = name
                if (name == s.packageName) out.line("APP: hand (your own app: this chat, and your settings behind the settings button. Use it like any other app, but do not type to yourself in the chat.)")
                else out.line("APP: ${s.app_name(name)}" + (w.title?.takeIf { it.isNotBlank() && it.toString() != s.app_name(name) }?.let { " · $it" } ?: ""))
            } else out.line("BEHIND IT: ${s.app_name(name)}")
            out.add(bit)
            covered += b
            // a focused popup blocks what is behind it; a full window hides it
            val whole = b.width() * b.height().toLong() > full.width() * full.height() * 9L / 10
            if (whole || w.isFocused) break
        }
        if (pkg.isEmpty() && s.at != 0) out.line("Nothing is open on your hidden screen any more. If you did not close it, they have opened that app on their own screen: leave it to them and tell them how far you got. Anything else: open it again.")
        else if (pkg.isEmpty()) out.line("The screen shows nothing readable. Call look() to see a picture of it.")
        val flags = buildList {
            if (s.at != 0) add("this is your hidden screen, they do not see it") else if (s.locked()) add("PHONE IS LOCKED")
            if (keyboard) add("keyboard is open")
            s.toast()?.let { add("message shown: \"$it\"") }
        }
        return out.done(pkg, flags, walk.loading)
    }

    private fun build(n: AccessibilityNodeInfo, walk: Walk, depth: Int, web: Int = 0): Bit? { // web: how deep inside a web page, 0 for none
        if (walk.count > 1800 || depth > 70) return null
        if (walk.late || walk.end != Long.MAX_VALUE && android.os.SystemClock.uptimeMillis() > walk.end) { walk.late = true; return null }
        val box = Rect().also(n::getBoundsInScreen)
        // Only this node is skipped, never its children: some apps wrap visible boxes in a parent that says "invisible".
        // And anything wholly under our own caption or button counts as invisible too, though it is not.
        val hidden = box.isEmpty || !n.isVisibleToUser && walk.ours.none { it.contains(box) }
        if (hidden) {
            // a web page keeps all its off-screen parts in the tree. its outer wrappers can look hidden while what they hold is not; deeper down, hidden is hidden
            if (++walk.hidden > 3000 || web > 9 || web == 0 && !box.isEmpty && !Rect.intersects(box, walk.full)) return null
        } else walk.count++
        val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()
        val range = n.rangeInfo
        if (!hidden && cls == "ProgressBar" && range == null) walk.loading = true
        val kids = ArrayList<Bit>(n.childCount)
        for (i in 0 until n.childCount) n.getChild(i, MANY)?.let { build(it, walk, depth + 1, if (web > 0 || cls == "WebView") web + 1 else 0) }?.let(kids::add)
        if (hidden) return if (kids.isEmpty()) null else Bit("text", "", "", "", box, false, "", null, kids)

        val role = n.extras?.getCharSequence("AccessibilityNodeInfo.roleDescription")?.toString().orEmpty()
        val slider = range != null && (cls == "SeekBar" || n.actionList.any { it.id == android.R.id.accessibilityActionSetProgress })
        val act = n.isClickable || n.isLongClickable || n.isEditable || n.isCheckable || slider
        val kind = when {
            n.isEditable -> "field"
            slider -> "slider"
            n.isCheckable -> when { "Switch" in cls || "Toggle" in cls -> "switch"; "Radio" in cls -> "option"; else -> "checkbox" }
            role.isNotBlank() -> role.lowercase().replace(ROLE, "").replace("menu pop up", "menu")
            cls.endsWith("Button") || act && kids.any { it.kind == "button" && !it.act } -> "button"
            act -> "item"
            cls.startsWith("Image") -> "image"
            n.isHeading -> "heading"
            else -> "text"
        }
        val text = n.text?.toString()?.trim().orEmpty()
        val desc = n.contentDescription?.toString()?.trim().orEmpty()
        val hint = n.hintText?.toString()?.trim().orEmpty()
        val words: String
        var value: String? = null
        if (n.isEditable) {
            words = hint.ifEmpty { desc.ifEmpty { n.labeledBy?.text?.toString().orEmpty() } }
            value = if (n.isShowingHintText || text == hint) "" else if (n.isPassword) "•".repeat(text.length) else text
        } else words = (if (text.isNotEmpty() && desc.isNotEmpty() && desc != text && !desc.contains(text)) "$text ($desc)" else text.ifEmpty { desc })
            .ifEmpty { if (act && web == 0 && kids.none(::worded)) clipped(n) else "" }

        val state = buildList {
            if (n.isCheckable) add(if (kind == "option") (if (n.isChecked) "chosen" else "not chosen") else if (n.isChecked) "ON" else "OFF")
            if (n.isSelected) add("selected")
            if (!n.isEnabled) add("greyed out")
            if (n.isEditable && n.isFocused) add("cursor is here")
            if (cls == "Spinner" || kids.any { it.id == "Spinner" }) add("opens a list")
            if (slider && range != null) add("at ${percent(range)}%")
            n.stateDescription?.toString()?.takeIf { it.isNotBlank() && !n.isCheckable && !slider && !words.contains(it) }?.let(::add)
        }.joinToString(", ")

        val scrolls = if (!n.isScrollable) "" else {
            val ids = n.actionList.map { it.id }
            val side = android.R.id.accessibilityActionScrollRight in ids || android.R.id.accessibilityActionScrollLeft in ids
            val down = android.R.id.accessibilityActionScrollDown in ids || android.R.id.accessibilityActionScrollUp in ids
            when {
                side && !down -> "sideways"
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in ids -> "more"
                else -> "end"
            }
        }
        return Bit(kind, words, state, if (cls == "Spinner" && !act) cls else n.viewIdResourceName?.substringAfter("/").orEmpty(), box, act, scrolls, n, kids, value)
    }

    /** Every word of an open web page at once, off-screen parts included. Null when it is not a web page. */
    fun page_words(max: Int): String? {
        val web = s.top_root()?.let { first(it, 0) { n -> n.className?.endsWith("WebView") == true } } ?: return null
        val sb = StringBuilder(); var count = 0
        fun go(n: AccessibilityNodeInfo, d: Int) {
            if (sb.length > max || ++count > 9000 || d > 90) return
            val kids = n.childCount
            val t = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            if (kids == 0 && t.isNotEmpty()) { if (sb.isNotEmpty()) sb.append(if (n.isHeading || t.length > 60) '\n' else ' '); sb.append(t) }
            for (i in 0 until kids) n.getChild(i)?.let { go(it, d + 1) }
        }
        go(web, 0)
        return sb.toString().takeIf { it.length > 200 }
    }

    /** The first loaded thing with these words, even if it is far below what is showing. */
    fun locate(q: String): AccessibilityNodeInfo? = s.top_root()?.let { r ->
        first(r, 0) { n -> n.text?.toString().equals(q, true) || n.contentDescription?.toString().equals(q, true) } ?: first(r, 0) { n -> n.text?.contains(q, true) == true || n.contentDescription?.contains(q, true) == true }
    }

    private fun first(n: AccessibilityNodeInfo, d: Int, budget: IntArray = intArrayOf(9000), ok: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (budget[0]-- < 0 || d > 90) return null
        if (ok(n)) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { first(it, d + 1, budget, ok) }?.let { return it }
        return null
    }

    private fun worded(b: Bit): Boolean = b.words.isNotEmpty() || b.kids.any(::worded)

    /** A row half off the edge of a list: its words are out of sight, but it still has them. */
    private fun clipped(n: AccessibilityNodeInfo): String {
        val got = LinkedHashSet<String>()
        fun go(x: AccessibilityNodeInfo, d: Int) {
            for (i in 0 until x.childCount) { val c = x.getChild(i) ?: continue; if (got.size > 2) return; (c.text ?: c.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(got::add); if (d < 5) go(c, d + 1) }
        }
        go(n, 0)
        return got.joinToString(" · ")
    }

    private companion object { val ROLE = Regex(" (visited|\\d)$") }

    private fun percent(r: AccessibilityNodeInfo.RangeInfo) = if (r.max <= r.min) 0 else Math.round((r.current - r.min) * 100 / (r.max - r.min))
}

/** Writes the list. Kept free of Android calls apart from Rect. */
class Page(private val full: Rect) {
    private class Row(val item: Item?, val text: String, val tail: String, val act: Boolean)
    private val rows = ArrayList<Row>(90)
    private var count = 0
    private var size = 0
    private var named = 0
    private var nameless = 0
    private var more = false
    private var cut = false

    fun line(s: String) { rows += Row(null, s, "", false); size += s.length }

    /** said: what a parent line already spelled out, so its pieces are not listed again. */
    fun add(b: Bit, inside: Boolean = false, said: String = "") {
        if (size > MAX) { cut = true; return }
        if (b.scrolls == "more") more = true
        if (b.scrolls == "sideways") emit(b, "row", "", "scrolls sideways")
        if (b.act) {
            val label = if (b.kind == "field" && b.words.isNotEmpty()) b.words else join(b)
            val acts = b.kids.any(::has_act)
            val wrapper = b.kind == "item" && (label.isEmpty() && acts || label.length > 320 || b.box.height() > full.height() * 2 / 3 || label.isNotEmpty() && b.kids.any { says(it, label, true) })
            if (!wrapper) {
                emit(b, b.kind, label, b.state)
                b.kids.forEach { add(it, true) }
                return
            }
        } else if (!inside && b.words.isNotEmpty()) {
            if (b.words !in said && b.kids.none { says(it, b.words, false) }) { emit(b, b.kind, b.words, b.state); if (b.kids.isNotEmpty()) { b.kids.forEach { add(it, false, b.words) }; return } }
        }
        else if (!inside && b.kids.size > 1) { // a paragraph with links in it reads as one line, then its links
            val parts = b.kids.map(::bare).filterNot { NOTE.matches(it.words.ifEmpty { join(it) }) }
            if (parts.any { it.act } && parts.any { it.kind == "text" && it.words.isNotEmpty() } && parts.all { it.kids.none(::has_act) && (it.act && it.kind == "link" || !it.act && it.kind == "text" && it.words.isNotEmpty()) }) {
                emit(b, "text", parts.joinToString(" ") { it.words.ifEmpty { join(it) } }, "")
                parts.forEach { if (it.act) add(it) }
                return
            }
        }
        b.kids.forEach { add(it, inside, said) }
    }

    /** Looks through wrappers that hold just one thing. */
    private fun bare(b: Bit): Bit = if (!b.act && b.words.isEmpty() && b.kids.size == 1 && b.scrolls.isEmpty()) bare(b.kids[0]) else b

    /** Something inside carries the very same words, so saying them twice helps nobody. */
    private fun says(b: Bit, words: String, act: Boolean): Boolean = (b.act || !act) && (if (b.act) join(b) else b.words) == words || b.kids.any { says(it, words, act) }

    private fun has_act(b: Bit): Boolean = b.act || b.kids.any(::has_act)

    /** A row's name is its own words plus the plain words inside it. */
    private fun join(b: Bit): String {
        val parts = LinkedHashSet<String>()
        if (b.words.isNotEmpty()) parts += b.words
        fun go(k: Bit) {
            if (k.act || parts.size > 9) return
            if (k.words.isNotEmpty() && parts.none { it.contains(k.words) }) parts += k.words
            k.kids.forEach(::go)
        }
        b.kids.forEach(::go)
        return parts.joinToString(" · ")
    }

    private fun emit(b: Bit, kind: String, label: String, state: String) {
        val clean = label.replace(SPACES, " ").trim().let { val most = if (kind == "text") 500 else 240; if (it.length > most) it.take(most) + "…" else it }
        val id = b.id.replace('_', ' ').replace(CAMEL, "$1 $2").lowercase()
        val text = when {
            clean.isNotEmpty() -> { named++; "$kind \"$clean\"" }
            kind == "row" -> kind
            else -> { if (id.isEmpty()) nameless++ else named++; "$kind (no name" + (if (id.isNotEmpty()) ", called \"$id\" inside the app" else "") + ", ${place(b.box)})" }
        }
        val tail = (b.value?.let { if (it.isEmpty()) " (empty)" else " = \"${it.take(300)}\"" } ?: "") + (if (state.isNotEmpty()) " — $state" else "")
        rows += Row(Item(++count, kind, clean.ifEmpty { id }, b.box, b.node, "${b.id}|$kind|$clean"), text, tail, b.act)
        size += text.length + tail.length + 6
    }

    private fun place(r: Rect): String {
        val x = r.centerX() * 3 / full.width().coerceAtLeast(1)
        val y = r.centerY() * 3 / full.height().coerceAtLeast(1)
        val v = arrayOf("top", "middle", "bottom")[y.coerceIn(0, 2)]
        val h = arrayOf("left", "centre", "right")[x.coerceIn(0, 2)]
        return "$v $h"
    }

    /** Five buttons all called "Delete" are no use. Say which line each one sits next to. */
    private fun beside(r: Row): String {
        val me = r.item!!
        val y = me.box.centerY()
        val by = rows.filter { it.item != null && it !== r && it.text != r.text && it.item.label.isNotEmpty() && y > it.item.box.top && y < it.item.box.bottom && it.item.box.height() < full.height() / 4 && !it.item.box.contains(me.box) && !me.box.contains(it.item.box) }
            .maxByOrNull { it.item!!.box.width() } ?: return ""
        return " (beside \"${by.item!!.label.take(40)}\")"
    }

    fun done(pkg: String, flags: List<String>, loading: Boolean): Screen {
        val twins = rows.filter { it.act }.groupingBy { it.text }.eachCount()
        val sb = StringBuilder(size + 200)
        if (flags.isNotEmpty()) sb.append("NOTE: ").append(flags.joinToString("; ")).append('\n')
        for (r in rows) {
            if (r.item != null) sb.append('[').append(r.item.n).append("] ")
            sb.append(r.text)
            if (r.act && ((twins[r.text] ?: 0) > 1 || "(no name" in r.text)) sb.append(beside(r))
            sb.append(r.tail).append('\n')
        }
        if (more || cut) sb.append("(there is more: scroll down to see it)\n")
        if (nameless > 2) sb.append("(some items have no name: call look() to see them in a picture)\n")
        if (loading) sb.append("(something is still loading)\n")
        return Screen(pkg, sb.trimEnd().toString(), rows.mapNotNull { it.item }, named, loading)
    }

    companion object {
        const val MAX = 9000
        private val NOTE = Regex("\\[(\\d+|\\w|note \\d+)]") // footnote marks
        private val SPACES = Regex("\\s+")
        private val CAMEL = Regex("([a-z])([A-Z])")
    }
}
