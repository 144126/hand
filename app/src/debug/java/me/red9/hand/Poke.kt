package me.red9.hand

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Test builds only: adb shell am broadcast -n me.red9.hand/.Poke --es say "turn the torch on" */
class Poke : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        i.getStringExtra("say")?.let { Hub.typed(it) }
        i.getStringExtra("speech")?.let { Voice.fake = java.io.File(Hub.dir, it).takeIf { f -> f.exists() }?.inputStream() ?: java.io.ByteArrayInputStream(ByteArray(0)); Log.i("hand", "voice: speech $it") }
        i.getStringExtra("note")?.let { it.split('|').forEach { n -> Memory.save(n) } }
        i.getStringExtra("ask")?.let { q -> Hub.scope.launch(Dispatchers.Default) { val a = System.nanoTime(); val l = Memory.ask(q); Log.i("hand", "memory: ${(System.nanoTime() - a) / 1_000_000} ms of ${Memory.count()}\n" + l.joinToString("\n")) } }
        when (i.getStringExtra("do")) {
            "join" -> Voice.join()
            "hang" -> Voice.hang_up()
            "end" -> Voice.end()
            "stop" -> Hub.stop()
            "forget" -> { Worker.forget(); Hub.clear(); Gemini.handle = ""; Phonic.talk = "" }
            "tree" -> Hub.scope.launch(Dispatchers.Default) {
                fun go(n: android.view.accessibility.AccessibilityNodeInfo, d: Int) {
                    val b = android.graphics.Rect().also(n::getBoundsInScreen)
                    Log.i("hand", ".".repeat(d) + "${n.className?.toString()?.substringAfterLast('.')} t=${n.text?.take(40)} d=${n.contentDescription?.take(40)} h=${n.hintText} vis=${n.isVisibleToUser} imp=${n.isImportantForAccessibility} ed=${n.isEditable} cl=${n.isClickable} lc=${n.isLongClickable} acts=${n.actionList.joinToString("|") { it.id.toString() }} sc=${n.isScrollable} foc=${n.isFocused} lab=${n.labeledBy?.text} id=${n.viewIdResourceName} $b kids=${n.childCount}")
                    for (k in 0 until n.childCount) n.getChild(k)?.let { go(it, d + 1) } ?: Log.i("hand", ".".repeat(d + 1) + "null child $k")
                }
                HandService.it!!.windows.forEach { w -> Log.i("hand", "WINDOW type=${w.type} ${w.title} focused=${w.isFocused}"); if (w.type == 1) w.root?.let { go(it, 1) } }
            }
            "hold" -> Hub.scope.launch(Dispatchers.Default) { // --es at "words" --es how node|finger
                val h = HandService.it!!.hands; h.look()
                val it = h.seen.items.first { x -> x.label.contains(i.getStringExtra("at")!!) }
                val r = if (i.getStringExtra("how") == "node") it.node!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK) else h.press(it.box.exactCenterX(), it.box.exactCenterY(), 900)
                Log.i("hand", "hold ${i.getStringExtra("how")} on ${it.label}: $r")
            }
            "drag" -> Hub.scope.launch(Dispatchers.Default) { // --es at "x1,y1,x2,y2" in pixels
                val (a, b, c2, d) = i.getStringExtra("at")!!.split(',').map(String::toFloat)
                Log.i("hand", "drag: ${HandService.it!!.hands.drag(android.graphics.PointF(a, b), android.graphics.PointF(c2, d))}")
            }
            "read" -> Hub.scope.launch(Dispatchers.Default) {
                val h = HandService.it!!.hands
                val t = LongArray(10) { val a = System.nanoTime(); h.look(); (System.nanoTime() - a) / 1000 }
                Log.i("hand", "read us: ${t.joinToString()}")
                h.seen.text.lines().forEach { Log.i("hand", it) }
            }
        }
        i.getStringExtra("solo")?.let { Cfg.helper = it != "1" }
        i.getStringExtra("voice")?.let { Cfg.voice = it }
        i.getStringExtra("effort")?.let { Cfg.brain_effort = it }
        i.getStringExtra("gemini_model")?.let { Cfg.gemini_model = it }
    }
}
