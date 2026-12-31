package me.red9.hand

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Test builds only: adb shell am broadcast -n me.red9.hand/.Poke --es say "turn the torch on" */
class Poke : BroadcastReceiver() {
    private companion object { @Volatile var tools: Tools? = null; var code: ((String) -> Unit)? = null }
    override fun onReceive(c: Context, i: Intent) {
        i.getStringExtra("say")?.let { Log.i("hand", "poke say"); Hub.typed(it) }
        i.getStringExtra("speech")?.let { Voice.fake = java.io.File(Hub.dir, it).takeIf { f -> f.exists() }?.inputStream() ?: java.io.ByteArrayInputStream(ByteArray(0)); Log.i("hand", "voice: speech $it") }
        i.getStringExtra("tool")?.let { t -> Hub.scope.launch(Dispatchers.Default) { // one tool, with nobody thinking: --es tool phone --es args "{action:open,value:Clock}"
            val b = tools ?: Tools(HandService.it!!, true).also { tools = it }; b.freeze(); val a = System.nanoTime()
            val r = b.run(b.alone, t, org.json.JSONObject(i.getStringExtra("args") ?: "{}"))
            Log.i("hand", "tool: $t ${(System.nanoTime() - a) / 1_000_000} ms at=${HandService.it!!.at} ok=${r.ok} pics=${r.pics.map { it.size }}"); r.text.lines().take(40).forEach { Log.i("hand", "| $it") }
            r.pics.firstOrNull()?.let { java.io.File(Hub.dir, "tool.jpg").writeBytes(it) }
        } }
        i.getStringExtra("note")?.let { it.split('|').forEach { n -> Memory.save(n) } }
        i.getStringExtra("ask")?.let { q -> Hub.scope.launch(Dispatchers.Default) { val a = System.nanoTime(); val l = Memory.ask(q); Log.i("hand", "memory: ${(System.nanoTime() - a) / 1_000_000} ms of ${Memory.count()}\n" + l.joinToString("\n")) } }
        when (i.getStringExtra("do")) {
            "join" -> Voice.join()
            "hang" -> Voice.hang_up()
            "end" -> Voice.end()
            "stop" -> Hub.stop()
            "rest" -> Far.rest()
            "signin_here" -> Claude.sign_in { u -> Log.i("hand", "claude: comes back to port ${Regex("localhost%3A(\\d+)").find(u)?.groupValues?.get(1)}") }
            "signin" -> kotlin.concurrent.thread { // sign in from another device: the link lands in signin.txt, the code it gives comes back with --es code
                val p = Claude.command(*Claude.TALK).redirectErrorStream(true).start(); val w = p.outputStream.bufferedWriter()
                fun ask(id: String, what: org.json.JSONObject) { w.write(Claude.asks(id, what)); w.flush() }
                ask("a", org.json.JSONObject().put("subtype", "initialize")); ask("b", org.json.JSONObject().put("subtype", "claude_authenticate").put("loginWithClaudeAi", true))
                code = { t -> ask("c", org.json.JSONObject().put("subtype", "claude_oauth_callback").put("authorizationCode", t.substringBefore('#')).put("state", t.substringAfter('#'))) }
                runCatching { p.inputStream.bufferedReader().forEachLine { l ->
                    val r = org.json.JSONObject(l).optJSONObject("response") ?: return@forEachLine
                    if (r.optString("request_id") == "b") java.io.File(Hub.dir, "signin.txt").writeText(r.getJSONObject("response").getString("manualUrl"))
                    if (r.optString("request_id") == "c") { Log.i("hand", "claude: sign-in ${r.optString("subtype")} ${r.optString("error")} signed=${Claude.signed}"); p.destroy() }
                } }
            }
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
        i.getStringExtra("run")?.let { cmd -> kotlin.concurrent.thread { // a shell line, run by the app itself with the app's limits
            val a = System.nanoTime()
            val p = ProcessBuilder("/system/bin/sh", "-c", cmd).directory(c.filesDir).redirectErrorStream(true).apply { environment()["LIB"] = c.applicationInfo.nativeLibraryDir }.start()
            p.inputStream.bufferedReader().forEachLine { Log.i("run", it.take(3000)) }
            Log.i("run", "exit ${p.waitFor()} after ${(System.nanoTime() - a) / 1_000_000} ms")
        } }
        i.getStringExtra("code")?.let { code?.invoke(it.trim()) }
        if (i.getStringExtra("do") == "limit") { // as if the plan had just run out
            Claude.fake("""{"type":"rate_limit_event","rate_limit_info":{"status":"rejected","resetsAt":${System.currentTimeMillis() / 1000 + 60}}}""")
            Claude.fake("""{"type":"result","subtype":"success","is_error":true,"result":"You've hit your limit · resets 3pm"}""")
        }
        i.getStringExtra("claude")?.let { Cfg.claude = it == "1" }
        i.getStringExtra("solo")?.let { Cfg.helper = it != "1" }
        i.getStringExtra("from")?.let { Update.from = it; Update.check() }
        i.getStringExtra("voice")?.let { Cfg.voice = it }
        i.getStringExtra("link")?.let { if (it != "code") { Link.remove(); Cfg.link_at = it }; Link.new_code(); Log.i("hand", "link: code ${Link.code.value}") }
        i.getStringExtra("effort")?.let { Cfg.brain_effort = it }
        i.getStringExtra("gemini_model")?.let { Cfg.gemini_model = it }
    }
}
