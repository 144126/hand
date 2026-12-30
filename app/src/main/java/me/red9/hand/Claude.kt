package me.red9.hand

import android.os.Environment
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * Claude Code itself, running on this phone and signed in as the user.
 * It is Anthropic's own program, downloaded from them and never changed. It is made for Linux, and Android is Linux
 * underneath, so it needs only two things from us: the small loader every Linux has (libmusl.so, started in its place
 * because Android runs no program an app has downloaded), and a way to look up internet names (Door).
 */
object Claude {
    /** Tried and tested with hand. A newer one comes with a newer hand. */
    private const val VERSION = "2.1.358"
    private class Make(val name: String, val sum: String)
    private val make = when (android.os.Build.SUPPORTED_ABIS.firstOrNull()) {
        "arm64-v8a" -> Make("linux-arm64-musl", "a2230d0f55f27861ab333ed08f6ca78b995e67e7834e4de0f19c07c3f909ae96")
        "x86_64" -> Make("linux-x64-musl", "ef4c574a90b1cfe128cd39f4a607567fad10312e130db64057e9a60ed3c4c3ac")
        else -> null
    }

    private val dir by lazy { File(Hub.dir, "claude") }
    private val home get() = File(dir, Cfg.claude_who)
    private val bin: File? get() = dir.listFiles { f -> f.name[0].isDigit() }?.maxByOrNull { it.lastModified() }

    /** False on the few phones that only run 32-bit apps. */
    val fits = make != null
    val here get() = bin != null
    val signed get() = signed(home)
    val on get() = Cfg.claude && signed && here && System.currentTimeMillis() > off_until

    /** The plan ran out: until then the live voice thinks for itself. */
    var off_until: Long get() = outs[Cfg.claude_who] ?: 0; set(v) { outs[Cfg.claude_who] = v }
    private val outs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // ---- getting it ----

    /** What setting up is busy with or stuck on, for the settings page. */
    val state = MutableStateFlow("")
    private var job: Job? = null

    @Synchronized fun fetch() {
        val m = make ?: return
        if (job?.isActive == true) return
        state.value = "starting"
        job = Hub.scope.launch(Dispatchers.IO) {
            state.value = try {
                dir.mkdirs()
                if (dir.usableSpace < 620L shl 20) throw IOException("not enough room. it needs 600 mb free while it unpacks, and 350 mb after")
                val part = File(dir, "part")
                download("https://registry.npmjs.org/@anthropic-ai/claude-code-${m.name}/-/claude-code-${m.name}-$VERSION.tgz", part)
                unpack(part, m.sum)
                val said = command("--version").redirectErrorStream(true).start().run { inputStream.bufferedReader().readText().trim().also { waitFor() } }
                if (VERSION !in said) { bin?.delete(); throw IOException("this phone would not run it (${said.takeLast(160).ifEmpty { "no answer" }})") }
                dir.listFiles()?.filter { it.name[0].isDigit() && it.name != VERSION }?.forEach { it.delete() }
                ""
            } catch (e: IOException) { "stopped: ${e.message}. tap to carry on." }
        }
    }

    /** Carries on where it was, however often the line drops. */
    private suspend fun download(url: String, to: File) {
        var fails = 0
        while (true) {
            val from = to.length()
            try {
                Hub.http.newCall(Request.Builder().url(url).header("Accept-Encoding", "identity").header("Range", "bytes=$from-").build()).execute().use { r ->
                    if (r.code == 416) return // nothing left to get
                    if (!r.isSuccessful) throw IOException("the download server said ${r.code}")
                    val body = r.body!!; val all = body.contentLength() + if (r.code == 206) from else 0
                    FileOutputStream(to, r.code == 206).use { out ->
                        val b = ByteArray(1 shl 16); val s = body.byteStream(); var at = all - body.contentLength()
                        while (true) { currentCoroutineContext().ensureActive(); val n = s.read(b); if (n < 0) break; out.write(b, 0, n); at += n; state.value = "downloading, ${at * 100 / all}% of ${all shr 20} mb" }
                    }
                }
                return
            } catch (e: IOException) {
                if (to.length() > from) fails = 0
                if (++fails > 20) throw e
                state.value = "waiting for the internet"; delay(3000)
            }
        }
    }

    private fun unpack(tgz: File, sum: String) {
        state.value = "unpacking"
        val new = File(dir, "new")
        val d = MessageDigest.getInstance("SHA-256")
        try {
            DataInputStream(GZIPInputStream(tgz.inputStream().buffered(1 shl 16), 1 shl 16)).use { s ->
                val head = ByteArray(512); val b = ByteArray(1 shl 16)
                while (true) {
                    s.readFully(head)
                    val name = String(head, 0, 100).substringBefore('\u0000')
                    var left = String(head, 124, 12).trim(' ', '\u0000').toLong(8)
                    val pad = (512 - left % 512) % 512
                    if (name == "package/claude") {
                        new.outputStream().use { o -> while (left > 0) { val n = s.read(b, 0, minOf(left, b.size.toLong()).toInt()); if (n < 0) throw EOFException(); o.write(b, 0, n); d.update(b, 0, n); left -= n } }
                        break
                    }
                    s.readFully(ByteArray((left + pad).toInt()))
                }
            }
            if (d.digest().joinToString("") { "%02x".format(it) } != sum) throw IOException("the file is not the one anthropic made")
        } catch (e: Exception) { new.delete(); tgz.delete(); throw if (e is IOException) e else IOException(e.message) }
        new.renameTo(File(dir, VERSION)); tgz.delete()
    }

    // ---- the accounts. each has a home folder of its own, so none can disturb the sign-in of another ----

    class Login(val id: String, val name: String, val off_until: Long)
    private fun signed(at: File) = File(at, ".claude/.credentials.json").exists()
    private fun mail(at: File) = runCatching { JSONObject(File(at, ".claude.json").readText()).getJSONObject("oauthAccount").getString("emailAddress") }.getOrDefault("")
    fun logins(): List<Login> = dir.listFiles { f -> f.name.startsWith("home") && signed(f) }.orEmpty().sortedBy { it.name }.mapIndexed { i, f -> Login(f.name, mail(f).ifEmpty { "account ${i + 1}" }, outs[f.name] ?: 0) }

    /** Another account goes on from here, also in the middle of a call or a job. The new one is told what was said before. */
    @Synchronized fun use(id: String) {
        if (id == Cfg.claude_who || !signed(File(dir, id))) return
        Cfg.claude_who = id; Cfg.claude_session = ""; Cfg.claude_at = ""; Cfg.claude = true; Cfg.helper = false
        halt(); OwnEars.moved()
        Hub.scope.launch(Dispatchers.IO) { Voice.swap(); warm() }
    }
    /** The one after this in the list. Its name, or null when there is no other. */
    fun next(): String? { val l = logins(); val n = l.getOrNull((l.indexOfFirst { it.id == Cfg.claude_who } + 1) % maxOf(1, l.size))?.takeIf { it.id != Cfg.claude_who } ?: return null; use(n.id); return n.name }

    /** Only this sign-in goes, claude code itself and the other accounts stay. */
    @Synchronized fun sign_out() {
        if (job?.isActive == true) return
        signing?.destroy(); signing = null; halt(); OwnEars.moved(); state.value = "signing out"
        val old = home
        job = Hub.scope.launch(Dispatchers.IO) {
            runCatching { command("auth", "logout", at = old).redirectErrorStream(true).start().run { outputStream.close(); if (!waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) destroy() } }
            old.deleteRecursively(); outs.remove(old.name); Cfg.claude_session = ""; Cfg.claude_at = ""
            Cfg.claude_who = logins().firstOrNull()?.id ?: "home"; state.value = ""
        }
    }

    /** Takes it off the phone, sign-in and all. */
    @Synchronized fun remove() { job?.cancel(); halt(); OwnEars.moved(); Cfg.claude = false; Cfg.claude_session = ""; Cfg.claude_who = "home"; dir.deleteRecursively(); state.value = "" }

    fun command(vararg a: String, at: File = home): ProcessBuilder {
        val lib = HandService.it?.applicationInfo?.nativeLibraryDir ?: App.it.applicationInfo.nativeLibraryDir
        val tmp = File(dir, "tmp").apply { mkdirs() }; at.mkdirs(); val work = File(dir, "work").apply { mkdirs() }
        val shim = File(lib, "libshim.so").takeIf { it.exists() }?.let { listOf("--preload", it.path) }.orEmpty()
        val how = mapOf("CLAUDE_CODE_MAX_RETRIES" to "3", "CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS" to "1", "CLAUDE_CODE_MCP_AUTO_BACKGROUND_MS" to "0", "CLAUDE_CODE_DISABLE_ARTIFACT" to "1", "CLAUDE_CODE_DISABLE_AUTO_MEMORY" to "1", "DISABLE_UPDATES" to "1",
            // no copies of files it changes, no made-up titles for talks nobody sees; and its small jobs, like reading a web page, go to sonnet too
            "CLAUDE_CODE_DISABLE_FILE_CHECKPOINTING" to "1", "CLAUDE_CODE_DISABLE_BUNDLED_SKILLS" to "1", "CLAUDE_CODE_DISABLE_TERMINAL_TITLE" to "1", "ANTHROPIC_DEFAULT_HAIKU_MODEL" to "claude-sonnet-5-6")
        // test builds: a claude on the computer, reached through adb reverse, so no sign-in has to be on the test phone
        if (BuildConfig.DEBUG && File(dir, "far").exists()) return ProcessBuilder("/system/bin/sh", "-c", "(printf '%s\\n' \"$1\"; cat) | toybox nc 127.0.0.1 7788", "far", JSONObject().put("args", JSONArray(a.toList())).put("env", JSONObject(how)).toString()).directory(work)
        return ProcessBuilder(listOf("$lib/libmusl.so") + shim + (bin?.path ?: throw IOException("claude code is not on this phone")) + a).directory(work).apply {
            environment().putAll(how + mapOf("HOME" to at.path, "TMPDIR" to tmp.path, "CLAUDE_CODE_TMPDIR" to tmp.path, "TZ" to java.util.TimeZone.getDefault().id, "LANG" to "C.UTF-8",
                "HTTPS_PROXY" to Door.url, "HTTP_PROXY" to Door.url, "CLAUDE_CODE_PROXY_RESOLVES_HOSTS" to "1"))
        }
    }

    // ---- its ears, see OwnEars ----

    /** Where the second one lives: an empty folder it trusts, with a "rec" program in it (also under the name "sox") that gives it hand's sound. */
    fun ears_dir(): File {
        val d = File(dir, "ears").apply { mkdirs() }.canonicalFile; home.mkdirs() // the name claude code will know it by
        // it asks for both names before it will record, though it only ever records with rec
        for (n in arrayOf("rec", "sox")) File(d, n).let { it.delete(); android.system.Os.symlink(File(App.it.applicationInfo.nativeLibraryDir, "librec.so").path, it.path) }
        // it has been welcomed already: nobody is there to press enter on its first screens
        val f = File(home, ".claude.json"); val c = runCatching { JSONObject(f.readText()) }.getOrElse { JSONObject() }
        val all = c.optJSONObject("projects") ?: JSONObject().also { c.put("projects", it) }
        val here = all.optJSONObject(d.path) ?: JSONObject().also { all.put(d.path, it) }
        if (!c.optBoolean("hasCompletedOnboarding") || !here.optBoolean("hasTrustDialogAccepted")) {
            c.put("hasCompletedOnboarding", true).put("theme", c.optString("theme", "dark")); here.put("hasTrustDialogAccepted", true)
            val new = File(home, ".claude.json.hand"); new.writeText(c.toString()); new.renameTo(f)
        }
        return d
    }

    fun ears_command(d: File, mic: File): Pair<List<String>, Map<String, String>> {
        val b = command("--ax-screen-reader", "--model", "sonnet", "--effort", "low", "--setting-sources", "", "--tools", "", "--no-chrome", "--permission-mode", "manual", "--strict-mcp-config", "--mcp-config", """{"mcpServers":{}}""",
            // nothing said here is ever sent off from here, not even by accident
            "--settings", """{"voice":{"enabled":true,"mode":"tap"},"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","command":"exit 2"}]}]}}""")
        if (BuildConfig.DEBUG && File(dir, "far").exists()) b.command().let { // the same, on the computer
            it[2] = "stty raw -echo; (cat \"\$HAND_MIC\" | toybox nc 127.0.0.1 7789) & (printf '%s\\n' \"$1\"; cat) | toybox nc 127.0.0.1 7788"
            it[4] = JSONObject(it[4]).put("ears", true).toString()
        }
        b.environment().putAll(mapOf("PATH" to "${d.path}:/system/bin", "HAND_MIC" to mic.path, "TERM" to "xterm-256color"))
        return b.command() to b.environment()
    }

    val TALK = arrayOf("-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose")
    fun asks(id: String, what: JSONObject) = JSONObject().put("type", "control_request").put("request_id", id).put("request", what).toString() + "\n"

    /** Claude Code makes the link and waits for the browser itself. We only open the page, on claude's own site. With one account signed in already, this adds another. */
    @Synchronized fun sign_in(open: (String) -> Unit) {
        signing?.destroy()
        val at = if (signed) File(dir, "home-${System.currentTimeMillis()}") else home
        dir.listFiles { f -> f.name.startsWith("home") && f != home && !signed(f) }?.forEach { it.deleteRecursively() } // tries that came to nothing
        state.value = "opening your browser"
        Hub.scope.launch(Dispatchers.IO) {
            val p = try { command(*TALK, at = at).redirectErrorStream(true).start() } catch (e: IOException) { state.value = "stopped: ${e.message}"; return@launch }
            signing = p
            val limit = launch { delay(10 * 60_000); p.destroy() }
            try {
                val w = p.outputStream.bufferedWriter()
                fun ask(id: String, what: JSONObject) { w.write(asks(id, what)); w.flush() }
                ask("a", JSONObject().put("subtype", "initialize"))
                ask("b", JSONObject().put("subtype", "claude_authenticate").put("loginWithClaudeAi", true))
                var why = "it stopped too early"
                for (l in p.inputStream.bufferedReader().lineSequence()) {
                    val r = runCatching { JSONObject(l) }.getOrNull()?.takeIf { it.optString("type") == "control_response" }?.getJSONObject("response") ?: continue
                    if (r.optString("subtype") == "error") { why = r.optString("error"); if (r.optString("request_id") != "a") break }
                    if (r.optString("request_id") == "b") { open(r.getJSONObject("response").getString("automaticUrl")); state.value = "waiting for you to sign in"; ask("c", JSONObject().put("subtype", "claude_oauth_wait_for_completion")) }
                    if (r.optString("request_id") == "c") break
                }
                if (p !== signing) return@launch // a newer try is on
                if (signed(at)) {
                    dir.listFiles { f -> f.name.startsWith("home") && f != at && mail(f).let { it.isNotEmpty() && it == mail(at) } }?.forEach { outs.remove(it.name); it.deleteRecursively() } // the same one again
                    Cfg.claude = true; Cfg.helper = false; outs.remove(at.name); if (at != home) use(at.name)
                }
                state.value = if (signed(at)) "" else "not signed in: $why. tap to try again."
            } catch (e: IOException) { if (p === signing) state.value = if (signed(at)) "" else "not signed in: ${e.message}. tap to try again." }
            finally { limit.cancel(); p.destroy() }
        }
    }
    @Volatile private var signing: Process? = null

    // ---- keeping it running ----

    /** One running Claude Code. It stays up between calls for a while, because starting takes seconds and answering does not. */
    class Run(val p: Process, val made: String, val resumed: Boolean) {
        private val pen = LinkedBlockingQueue<String>()
        val unread = ArrayDeque<String>() // written, but not begun on
        @Volatile var busy = false
        @Volatile var working = false // has used a tool in this turn, so it is not only talking
        @Volatile var turn = 0
        @Volatile var planned = 0 // how many of the phone's tools it has called for in this turn
        @Volatile var begun = 0 // and how many of them have started
        @Volatile var began = false
        @Volatile var goal = false
        @Volatile var did = false // a step since the last look at the goal
        @Volatile var vain = 0 // looks at the goal with no step in between
        @Volatile var size = 0 // how much it is holding in mind, in tokens
        init { thread(name = "to claude") { runCatching { val w = p.outputStream; while (true) { w.write(pen.take().toByteArray()); if (pen.isEmpty()) w.flush() } } } }
        fun write(s: String) { pen.add(s) }
        fun say(s: String) { synchronized(unread) { unread.addLast(s) }; busy = true; write(s) }
    }

    @Volatile private var run: Run? = null
    @Volatile private var line: Thinker? = null
    private var rest: Job? = null

    /** They are about to ask something: a line to Claude is dialled already, so the question does not wait for it. */
    fun ready() { if (on) { Door.ready(); Memory.ready() } }

    /** Has it up before the first words arrive. */
    fun warm() { ready(); if (on && Thinker.own && App.it.hasPerm(android.Manifest.permission.RECORD_AUDIO)) OwnEars.warm(); if (on) Hub.scope.launch(Dispatchers.IO) { runCatching { start() }; if (line == null) idle() } }

    fun join(l: Thinker): Run { rest?.cancel(); line = l; return start() }
    fun leave(l: Thinker) {
        if (line !== l) return
        line = null
        val r = run ?: return
        if (r.busy) stop()
        Cfg.claude_at = System.currentTimeMillis().toString()
        if (r.size > 90_000) forget() else idle() // a long memory is slow and eats the plan: the next one starts from what was said, word for word
    }
    private fun idle() { rest?.cancel(); rest = Hub.scope.launch { delay(10 * 60_000); if (line == null) halt() } }

    /** The next one starts without this talk. */
    fun forget() { Cfg.claude_session = ""; Cfg.claude_at = ""; halt() }
    @Synchronized private fun halt() { val r = run; run = null; r?.p?.destroy() }

    /** Ends what it is doing at once. It stays up and remembers. */
    fun stop() { val r = run ?: return; r.write(asks("stop-${SystemClock.uptimeMillis()}", JSONObject().put("subtype", "interrupt").put("cancel_queued", true))); if (r.goal) { r.goal = false; r.say(user("/goal clear")) } }
    private fun user(t: String) = JSONObject().put("type", "user").put("message", JSONObject().put("role", "user").put("content", t)).toString() + "\n"

    @Synchronized private fun start(): Run {
        val made = listOf(Cfg.claude_who, Cfg.claude_model, Cfg.claude_effort, Cfg.owner, Cfg.facts, Environment.isExternalStorageManager(), Skills.stamp()).joinToString("|")
        run?.let { if (it.p.isAlive && (it.made == made || it.busy)) return it }
        halt()
        val s = HandService.it ?: throw IOException("hand cannot use the screen yet")
        val known = Cfg.claude_session
        val mcp = JSONObject().put("mcpServers", JSONObject().put("hand", JSONObject().put("type", "sdk").put("name", "hand").put("alwaysLoad", true)))
        val skills = Skills.plugin()
        val p = command(*TALK, "--include-partial-messages", "--model", Cfg.claude_model, "--effort", Cfg.claude_effort,
            // its usual instructions are for writing code: ours are four times smaller, which the user's plan feels
            "--system-prompt", Voice.prompt_claude(), "--system-prompt-snapshot", "off", "--setting-sources", "",
            "--tools", "Read,Write,Edit,WebSearch,WebFetch,ToolSearch" + if (skills != null) ",Skill" else "", "--mcp-config", mcp.toString(), "--allowedTools", "mcp__hand", "WebSearch", "WebFetch", "Skill", "--permission-prompt-tool", "stdio", "--permission-mode", "manual",
            *(if (skills != null) arrayOf("--plugin-dir", skills, "--add-dir", skills) else emptyArray()),
            *(if (Environment.isExternalStorageManager()) arrayOf("--add-dir", Environment.getExternalStorageDirectory().path) else emptyArray()),
            *(if (known.isEmpty()) emptyArray() else arrayOf("--resume", known))).start()
        val r = Run(p, made, known.isNotEmpty())
        run = r
        r.write(asks("hello", JSONObject().put("subtype", "initialize").put("sdkMcpServers", JSONArray().put("hand"))))
        val tools = Tools.mcp(Tools(s, true).claude)
        var err = ""
        thread(name = "claude's trouble") { runCatching { p.errorStream.bufferedReader().forEachLine { if (it.isNotBlank()) { err = it; if (BuildConfig.DEBUG) Log.i("hand", "claude: ! ${it.take(300)}") } } } }
        thread(name = "from claude") {
            runCatching { p.inputStream.bufferedReader().forEachLine { l -> runCatching { got(r, tools, JSONObject(l)) }.onFailure { if (BuildConfig.DEBUG) Log.w("hand", "claude: ${l.take(200)}", it) } } }
            val code = p.waitFor()
            if (BuildConfig.DEBUG) Log.i("hand", "claude: ended ($code) $err")
            if (r === run) over(r, err.ifEmpty { "it stopped ($code)" }, code > 128)
        }
        if (BuildConfig.DEBUG) Log.i("hand", "claude: started, ${if (known.isEmpty()) "new talk" else "same talk"}")
        return r
    }

    /** It ended by itself: Android wanted the memory back (killed), or the old talk is gone. */
    private fun over(r: Run, why: String, killed: Boolean) {
        run = null
        if (!r.began && !killed) { if (r.resumed) Cfg.claude_session = "" else return line?.failed("claude code would not start: $why") ?: Unit }
        line?.restarted(synchronized(r.unread) { r.unread.toList() })
    }

    private fun got(r: Run, tools: JSONArray, m: JSONObject) {
        if (BuildConfig.DEBUG && m.optString("type") != "stream_event") Log.i("hand", "claude: < ${m.toString().take(260)}")
        val sub = m.optString("subtype")
        when (m.optString("type")) {
            "control_request" -> asked(r, tools, m.getString("request_id"), m.getJSONObject("request"))
            "control_cancel_request" -> line?.never_mind(m.optString("request_id"))
            "system" -> when (sub) {
                "init" -> { r.began = true; Cfg.claude_session = m.getString("session_id") }
                "session_state_changed" -> { r.busy = m.optString("state") != "idle"; if (!r.busy) { r.working = false; Cfg.claude_at = System.currentTimeMillis().toString()
                    val g = Voice.new_aim(); if (g != null) { r.goal = true; r.vain = 0; r.did = false; r.say(user("/goal $g")) } else { r.goal = false; line?.settle() } } }
            }
            "stream_event" -> if (m.isNull("parent_tool_use_id")) {
                val e = m.getJSONObject("event")
                when (e.optString("type")) {
                    "message_start" -> { r.turn++; r.planned = 0; r.begun = 0; synchronized(r.unread) { r.unread.clear() }; e.getJSONObject("message").optJSONObject("usage")?.let { u -> r.size = listOf("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens").sumOf { u.optInt(it) } }; line?.begins() }
                    "content_block_start" -> e.getJSONObject("content_block").let { if (it.optString("type") == "tool_use") { r.working = true; r.did = true; if (it.optString("name").startsWith("mcp__hand")) r.planned++ } }
                    "content_block_delta" -> e.getJSONObject("delta").let { if (it.optString("type") == "text_delta") line?.text(it.getString("text")) }
                    "content_block_stop" -> line?.text_over()
                }
            }
            // the goal is not reached yet and it goes on by itself. it would do so forever, even when it cannot do anything
            "user" -> if (r.goal && "Stop hook feedback" in m.toString()) { r.vain = if (r.did) 0 else r.vain + 1; r.did = false; if (r.vain > 1) stop() }
            "assistant" -> if (m.isNull("parent_tool_use_id")) m.getJSONObject("message").getJSONArray("content").let { c -> for (i in 0 until c.length()) c.getJSONObject(i).let { if (it.optString("type") == "tool_use" && !it.getString("name").startsWith("mcp__hand")) line?.other(); if (it.optString("type") == "tool_use") brief(it.getString("name"), it.optJSONObject("input") ?: JSONObject())?.let(Voice::step) } }
            "rate_limit_event" -> m.optJSONObject("rate_limit_info")?.let { if (it.optString("status") == "rejected") off_until = it.optLong("resetsAt") * 1000 }
            "result" -> if (m.optBoolean("is_error") && sub == "success") line?.failed(m.optString("result"))
        }
    }

    /** Test builds only: a line as if Claude Code had written it. */
    fun fake(l: String) { if (BuildConfig.DEBUG) run?.let { got(it, JSONArray(), JSONObject(l)) } }

    private fun answer(r: Run, id: String, what: JSONObject) = r.write(JSONObject().put("type", "control_response").put("response", JSONObject().put("subtype", "success").put("request_id", id).put("response", what)).toString() + "\n")

    /** Claude Code calls: about the phone's tools, or whether it may use one of its own. */
    private fun asked(r: Run, tools: JSONArray, id: String, q: JSONObject) {
        if (q.optString("subtype") == "can_use_tool") {
            val name = q.getString("tool_name"); val input = q.optJSONObject("input") ?: JSONObject()
            Hub.scope.launch { answer(r, id, allow(id, name, input)?.let { JSONObject().put("behavior", "deny").put("message", it) } ?: JSONObject().put("behavior", "allow").put("updatedInput", input)) }
            return
        }
        val x = q.optJSONObject("message") ?: return answer(r, id, JSONObject())
        fun reply(result: JSONObject) = answer(r, id, JSONObject().put("mcp_response", JSONObject().put("jsonrpc", "2.0").put("id", x.opt("id") ?: 0).put("result", result)))
        when (x.optString("method")) {
            "initialize" -> reply(JSONObject().put("protocolVersion", x.getJSONObject("params").getString("protocolVersion")).put("capabilities", JSONObject().put("tools", JSONObject())).put("serverInfo", JSONObject().put("name", "hand").put("version", "1")))
            "tools/list" -> reply(JSONObject().put("tools", tools))
            "tools/call" -> {
                val a = x.getJSONObject("params"); val turn = r.turn; val mine = ++r.begun
                // with the next step already chosen, nobody reads the screen in between
                fun text(o: Out) = if (o.ok && o.pics.isEmpty() && r.turn == turn && r.planned > mine) o.text.substringBefore("\n\nSCREEN NOW:") else o.text
                val give = { o: Out -> reply(JSONObject().put("isError", !o.ok).put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text(o))).apply { o.pics.forEach { put(JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", Base64.encodeToString(it, Base64.NO_WRAP))) } })) }
                line?.step(id, a.getString("name"), a.optJSONObject("arguments") ?: JSONObject(), r.turn, give) ?: give(Out("The user has stopped this.", ok = false))
            }
            else -> reply(JSONObject())
        }
    }

    /** Null when it may. Looking is always fine; changing anything outside hand's own tools needs the user. */
    private suspend fun allow(id: String, name: String, input: JSONObject): String? {
        val at = input.optString("file_path").ifEmpty { null }?.let { File(dir, "work").resolve(it).canonicalPath }
        if (at != null && Match.own(at, App.it.packageName)) return "That is hand's own private folder. Leave it alone."
        if (name == "Write" && at != null && !File(at).exists()) return null // something new, nothing is lost
        if (!Cfg.guard || Regex("__(search|list|get|read|find|query|suggest|fetch)").containsMatchIn(name)) return null
        val said = line?.ask(id, "claude wants to ${brief(name, input) ?: name}. ok?") ?: return "The user is not here to say yes. Leave it."
        return if (Match.yes(said) == true) null else "The user did not say yes. Their words: \"$said\"."
    }

    /** What one of its own steps does, in a few words. Null for the phone's tools, which speak for themselves, and for what nobody needs to see. */
    fun brief(name: String, i: JSONObject): String? {
        fun cut(k: String) = i.optString(k).replace(Regex("\\s+"), " ").trim().take(120)
        return when (name) {
            "Read" -> "read ${cut("file_path").substringAfterLast('/')}"
            "Write", "Edit" -> "change ${cut("file_path").substringAfterLast('/')}"
            "WebSearch" -> "search the web for “${cut("query")}”"
            "WebFetch" -> "read ${cut("url")}"
            "ToolSearch" -> null
            "Skill" -> "use the skill ${cut("skill").removePrefix("my:")}"
            else -> if (name.startsWith("mcp__hand__")) null else name.removePrefix("mcp__").removePrefix("claude_ai_").split("__").let { (it.drop(1) + "in" + it.first()).joinToString(" ") }.replace('_', ' ').lowercase()
        }
    }
}

/**
 * The live voice when Claude does the thinking. To the rest of hand this is one voice like the others, but it is two things:
 * Claude Code, which gets every word the user says and decides everything, and the ears and mouth, which only hear and read out.
 * Typed jobs with no call use Claude alone.
 */
class Thinker(private var loud: Boolean) : Live(sees = true) {
    companion object {
        val can_talk get() = OwnEars.able || Cfg.phonic_key.isNotEmpty()
        /** Whether it needs nobody else to hear and speak. */
        val own get() = OwnEars.able && (Cfg.ears != "phonic" || Cfg.phonic_key.isEmpty())
    }
    private var own = Thinker.own
    private fun listen() { val e = if (own) OwnEars.of(this) else PhonicEars(this); ears = e; e.open() }

    override val sure = true
    override val busy get() = run?.busy == true || talks
    override val talks get() = saying != null || queue.isNotEmpty()
    override val hears get() = ready && ears?.ready == true
    private var run: Claude.Run? = null
    @Volatile private var ears: Ears? = null
    @Volatile private var closed = false
    private var fails = 0
    private var starts = 0

    // what Claude wants said, one sentence at a time: phonic drops the one it is on when the next arrives
    private val queue = ArrayDeque<String>()
    @Volatile private var saying: String? = null
    private val text = StringBuilder()
    private var hold = false // the user is talking
    private var deaf = false // the rest of an answer that was cut off
    private var cut = "" // for Claude: how much of it they heard
    private var news = "" // for Claude: what the phone did without it
    private val unsaid = ArrayDeque<String>() // cut off, maybe only by a noise

    private var behind = ""
    private var seen = ""
    private var last = "" // his latest words, in case someone else has to take over
    private var answered = true
    private var did = -1
    private val steps = java.util.concurrent.ConcurrentHashMap<String, (Out) -> Unit>()
    private class Asking(val id: String, val ask: Ask)
    @Volatile private var asking: Asking? = null

    override fun url() = ""
    override fun hello() = null
    override fun got(m: JSONObject) = Unit

    override fun open() {
        behind = Past.tell(Cfg.claude_at.toLongOrNull()?.takeIf { Cfg.claude_session.isNotEmpty() }?.plus(1) ?: 0, 40_000)
        if (loud) listen()
        Hub.scope.launch(Dispatchers.IO) {
            synchronized(Voice) { } // until Voice knows us
            try { run = Claude.join(this@Thinker) } catch (e: IOException) { return@launch failed(e.message ?: "claude code would not start") }
            up()
        }
    }

    override fun close() { if (closed) return; closed = true; ready = false; asking?.ask?.answer?.complete("no answer"); ears?.close(); ears = null; Claude.leave(this) }

    /** The call starts or ends while a job goes on. */
    @Synchronized override fun loud(on: Boolean) {
        if (loud == on) return
        loud = on
        if (on) listen()
        else { ears?.close(); ears = null; val l = listOfNotNull(saying) + queue; saying = null; queue.clear(); hold = false; l.forEach { Voice.said("$it ") }; settle() }
    }

    // ---- to Claude ----

    override fun hear(pcm: ByteArray) { ears?.hear(pcm) }
    override fun quiet() { ears?.quiet() }
    override fun stop() { plan = null; hush(); Claude.stop() }
    override fun know(text: String) = false
    override fun result(id: String, name: String, out: Out) { plan?.let { if (!out.ok || out.parked) it.bad = true; if (LAST in out.text) it.whole = true }; steps.remove(id)?.invoke(out) }

    @Synchronized private fun hush() { ears?.hush(); queue.clear(); unsaid.clear(); saying = null; text.setLength(0); hold = false; deaf = true }

    override fun say(text: String, from_ed: Boolean, pics: List<ByteArray>) {
        if (from_ed && answers(text)) return
        // the chat may have been cleared meanwhile, and the old one with it
        val r = run?.takeIf { it.p.isAlive } ?: try { Claude.join(this).also { run = it } } catch (e: IOException) { return failed(e.message ?: "claude code would not start") }
        val s = StringBuilder()
        synchronized(this) {
            if (behind.isNotEmpty()) { val b = behind.trimEnd().removeSuffix("They said: $text").trim(); behind = ""; if (b.isNotEmpty()) s.append("[phone] What was said and done before this, word for word. You remember all of it. Do not greet again and do not do finished things again.\n$b\n\n") }
            if (news.isNotEmpty()) { s.append("[phone] Done at once by the phone, without you:\n").append(news).append("\n"); news = "" }
            if (cut.isNotEmpty()) { s.append(cut).append("\n"); cut = "" }
        }
        if (from_ed) {
            val alone = pics.isEmpty() && !r.busy
            val n = notes(text); val f = Voice.fresh(); s.append(f ?: around()).append(n()); last = text; answered = false
            plan = if (alone && f == null && !placed && !facts) Plan(text) else null
        }
        s.append(text)
        val talking = r.busy && !r.working
        if (talking) hush() // it is only talking: drop that and listen. in the middle of work it hears this before its next step
        else synchronized(this) { deaf = false }
        val content = JSONArray().apply { pics.forEach { put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", Base64.encodeToString(it, Base64.NO_WRAP)))) } }.put(JSONObject().put("type", "text").put("text", s.toString()))
        r.say(JSONObject().put("type", "user").put("message", JSONObject().put("role", "user").put("content", content)).put("priority", if (talking) "now" else "next").toString() + "\n")
    }

    /** What the long memory has about this comes along by itself: looking it up would cost a whole round of thinking. */
    private fun notes(text: String): () -> String {
        facts = false
        if (Match.words(text).size < 2) return { "" }
        val t = SystemClock.uptimeMillis()
        val job = CompletableFuture.supplyAsync { Memory.ask(text, 3) }
        return {
            val l = runCatching { job.get(maxOf(1, 150 + t - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS) }.getOrDefault(emptyList()).filter { known.add(it.id) } // a slow phone does not wait: claude can still look it up
            if (BuildConfig.DEBUG) Log.i("hand", "claude: ${l.size} notes in ${SystemClock.uptimeMillis() - t} ms")
            facts = l.any { it.kind != 'a' }
            if (l.isEmpty()) "" else "[phone] From your long memory, maybe useful:\n${l.joinToString("\n")}\n\n"
        }
    }
    private val known = HashSet<Long>()
    private var placed = false // it was told what is on the screen
    private var facts = false // the last notes had more in them than old jobs

    /** The first answer to a request, on its way to [Ways]. */
    private class Plan(val words: String) { val steps = ArrayList<Pair<String, JSONObject>>(); var turn = -1; var more = false; var bad = false; var whole = false }
    @Volatile private var plan: Plan? = null
    /** Claude does something of its own, like a web search. */
    fun other() { plan?.let { if (it.turn < 0) plan = null else it.more = true } }
    private fun keep() {
        val p = plan?.takeIf { it.steps.isNotEmpty() } ?: return
        plan = null
        if (!p.bad) Ways.learn(p.words, p.steps, p.whole && !p.more)
    }

    /** Where they are, so "answer that" needs no extra step to look. Only when it is a new screen and not hand itself. */
    private fun around(): String {
        val s = HandService.it ?: return ""
        val time = java.text.SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", java.util.Locale.ENGLISH).format(java.util.Date())
        placed = false
        if (run?.working == true) return "[phone] $time\n"
        if (s.phone.opening) return "[phone] $time\n\n" // nothing to see yet. claude is not told: it would stop to look, and not plan
        // an app that is busy keeps us waiting for its answer, for seconds even
        val x = runCatching { CompletableFuture.supplyAsync { s.hands.look() }.get(200, TimeUnit.MILLISECONDS) }.getOrNull() ?: return "[phone] $time\n\n"
        val own = x.pkg == s.packageName || "launcher" in x.pkg
        placed = !own
        val t = if (own || x.sig.toString() == seen) "" else { seen = x.sig.toString(); "\nSCREEN NOW:\n${x.text.take(3500)}" }
        return "[phone] $time, in ${if (own) "no app" else s.app_name(x.pkg)}$t\n\n"
    }

    /** He has finished a sentence. */
    fun pass(words: String) {
        synchronized(this) { hold = false }
        val w = words.trim()
        if (w.isEmpty()) { synchronized(this) { queue.addAll(0, unsaid); unsaid.clear(); cut = "" }; return next() } // only a noise: carry on talking
        if (BuildConfig.DEBUG) Log.i("hand", "voice: passed on “$w”")
        fails = 0
        val working = run?.working == true
        synchronized(this) { unsaid.clear(); if (!working) queue.clear() }
        Voice.passed(working)
        if (answers(w)) return
        if (working && Match.halt(w)) { Claude.stop(); Voice.drop_step() }
        else if (Voice.at_once(w) { say(w, true, emptyList()) }) return
        say(w, true, emptyList())
    }

    /** They started to talk, or something made a noise. Be quiet at once. */
    fun cut_in() {
        ears?.hush()
        val heard = Voice.interrupted()
        synchronized(this) {
            hold = true
            val rest = listOfNotNull(saying) + queue
            if (saying != null || heard.isNotEmpty()) cut = "[phone] They spoke over you. Of your last words they heard only: “${heard.takeLast(200)}”"
            saying = null; queue.clear(); unsaid.clear(); unsaid.addAll(rest)
        }
    }

    // ---- from Claude ----

    fun begins() = synchronized(this) { deaf = false; text.setLength(0) }

    fun text(t: String) = synchronized(this) {
        if (deaf) return
        answered = true
        text.append(t)
        while (true) { val e = Match.sentence_end(text); if (e == 0) break; speak(text.substring(0, e)); text.delete(0, e) }
    }

    /** The phone did it by itself. Claude hears of it with the next words. */
    fun did(asked: String, said: String, loud: Boolean) {
        synchronized(this) { news += "They said “$asked” -> $said\n" }
        if (loud) { synchronized(this) { speak(said) }; if (!this.loud) Voice.write_down() } else Hub.add('h', said)
        settle()
    }

    fun text_over() { synchronized(this) { if (text.isNotEmpty()) speak(text.toString()); text.setLength(0) }; if (!loud) Voice.write_down() }

    private fun speak(t: String) {
        val s = Match.spoken(t)
        if (s.isEmpty() || s.trim('(', ')', '.', ' ').equals("quiet", true)) return
        if (!loud) return Voice.said("$s ")
        s.chunked(900).forEach(queue::addLast); next()
    }

    @Synchronized private fun next() {
        val e = ears
        if (hold || saying != null || e?.ready != true) return
        saying = queue.removeFirstOrNull()
        saying?.let(e::read_out) ?: settle()
    }

    /** Whether all of it is over: thinking, doing and talking. */
    fun settle() { Hub.scope.launch { if (!busy) { keep(); Voice.settled(this@Thinker) } } }

    fun step(id: String, name: String, args: JSONObject, turn: Int, give: (Out) -> Unit) {
        answered = true; steps[id] = give
        val first = turn != did; did = turn
        plan?.let { if (it.turn < 0) it.turn = turn; if (it.turn == turn) it.steps += name to JSONObject(args.toString()) else it.more = true }
        Voice.tool(this, id, name, args, first)
    }

    /** Asks out loud and on the screen. Whatever comes first counts: a tap, a typed word or a spoken one. */
    suspend fun ask(id: String, q: String): String {
        val a = Asking(id, Ask(q, true))
        asking = a; Hub.ask.value = a.ask; HandService.it?.tell_ed(q)
        if (loud) synchronized(this) { queue.addLast(q); next() } else Hub.add('h', q)
        return try { withTimeoutOrNull(5 * 60_000L) { a.ask.answer.await() } ?: "no answer" } finally { if (asking === a) asking = null; if (Hub.ask.value === a.ask) Hub.ask.value = null; HandService.it?.untell() }
    }
    private fun answers(t: String) = asking?.ask?.answer?.complete(t) == true
    fun never_mind(id: String) { asking?.takeIf { it.id == id }?.ask?.answer?.complete("stopped") }

    fun restarted(lost: List<String>) {
        if (closed) return
        if (++starts > 3) return failed("claude code keeps stopping. the phone may be short of memory")
        steps.clear()
        val was = run?.busy == true
        Hub.scope.launch(Dispatchers.IO) {
            val r = try { Claude.join(this@Thinker) } catch (e: IOException) { return@launch failed(e.message.orEmpty()) }
            run = r
            if (lost.isNotEmpty()) lost.forEach(r::say)
            else if (was && Hub.task.value.isNotEmpty()) say("[phone] You were stopped for a moment and are back. You were doing this: “${Voice.goal()}”. Look at the screen and carry on from there.", false, emptyList())
        }
    }

    /** It cannot go on: no sign-in, no plan left, no internet. The live voice takes over, words and all. */
    fun failed(why: String) {
        if (closed) return
        val t = why.lines().first().take(200)
        if (Regex("log ?in|authenticat|oauth", RegexOption.IGNORE_CASE).containsMatchIn(t)) Claude.state.value = "claude says: $t"
        Voice.give_up(this, listOf("claude"), "claude code: $t", if (answered) "" else last)
    }

    // ---- ears and mouth ----

    fun ears_ready() { if (!own) fails = 0; up(); next() } // its own ears can be up and still hear nothing: only words count
    @Synchronized private fun up() { if (!ready && run != null && (!loud || ears?.ready == true)) Hub.scope.launch { Voice.joined(this@Thinker) } }
    fun read() { synchronized(this) { saying = null }; next() }
    fun ears_lost(e: Ears, code: Int, why: String) {
        if (closed || e !== ears) return
        val was = e.ready
        e.close()
        synchronized(this) { saying?.let(queue::addFirst); saying = null; hold = false }
        if (++fails > (if (own) 1 else 5) || !was && fails > 1 && code in 400..499) {
            val t = why.ifEmpty { "error $code" }.take(160)
            if (!own || Cfg.phonic_key.isEmpty()) return Voice.give_up(this, if (own) listOf("claude") else listOf("claude", "phonic"), if (own) "claude code's ears: $t" else "phonic: $t", if (answered) "" else last)
            own = false; fails = 0; Hub.note("claude code's ears: $t. phonic listens for now.")
        }
        Hub.scope.launch { delay(if (was) 50 else 300L shl fails); if (!closed && loud && e === ears) listen() }
    }
}

/** Phonic with its own mind switched off, for phones that cannot do it themselves and for other languages. It hands over what it hears and reads out what it is given, word for word. */
class PhonicEars(private val up: Thinker) : Live(sees = false), Ears {
    private val words = StringBuffer()
    @Volatile private var mine = false // the sound coming in was asked for by us
    private var late: Job? = null
    @Volatile private var done = false // the user has stopped talking
    private var gap = ""
    private var asked_at = 0L; private var bytes = 0

    override fun url() = "https://api.phonic.ai/v1/sts/ws"
    override fun headers() = mapOf("Authorization" to "Bearer ${Cfg.phonic_key}")
    override fun lost(code: Int, reason: String) = up.ears_lost(this, code, why.ifEmpty { reason })

    override fun hello(): JSONObject = JSONObject().put("type", "config").put("model", Cfg.phonic_model).put("intelligence_level", "standard").put("turn_taking", Cfg.phonic_wait).put("audio_speed", Cfg.phonic_speed.toDoubleOrNull() ?: 1.0)
        .put("voice_id", Cfg.phonic_voice).put("input_format", "pcm_16000").put("output_format", "pcm_24000").put("websocket_timeout_sec", 300).put("no_input_end_conversation_sec", 3600).put("detect_voicemail_tone", false)
        .put("stream_ahead_of_real_time", true) // the next sentence is ready before this one ends, so there is no gap
        .put("system_prompt", "You are only the ears and the mouth of another mind. You never answer, never comment and never speak by yourself. Every single time the user says something, whatever it is, call pass_on at once, without a word. The other mind hears the user and will speak through you.")
        .put("tools", JSONArray().put(JSONObject().put("type", "custom_websocket").put("execution_mode", "sync").put("tool_call_output_timeout_ms", 30_000).put("require_speech_before_tool_call", false).put("forbid_speech_after_tool_call", true).put("allow_tool_chaining", false)
            .put("tool_schema", JSONObject().put("type", "function").put("function", JSONObject().put("name", "pass_on").put("description", "Hands what the user said to the other mind. Call it every time the user has spoken.").put("strict", true)
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray()).put("additionalProperties", false))))))

    override fun hear(pcm: ByteArray) = send(JSONObject().put("type", "audio_chunk").put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP)))
    override fun quiet() = Unit
    override fun say(text: String, from_ed: Boolean, pics: List<ByteArray>) = Unit
    override fun result(id: String, name: String, out: Out) = Unit

    override fun read_out(t: String) { mine = true; gap = " "; asked_at = SystemClock.uptimeMillis(); bytes = 0; send(JSONObject().put("type", "say").put("text", t)) }

    private fun whole() = words.trimEnd().lastOrNull() in listOf('.', '?', '!')
    private fun hand_over() { late?.cancel(); done = false; val w = words.toString(); words.setLength(0); up.pass(w) }

    override fun got(m: JSONObject) {
        if (BuildConfig.DEBUG && m.optString("type") !in listOf("audio_chunk", "input_text")) Log.i("hand", "voice: < ${m.toString().take(170)}")
        when (m.optString("type")) {
            "ready_to_start_conversation" -> { ready = true; up.ears_ready() }
            "user_started_speaking" -> { late?.cancel(); done = false; mine = false; Claude.ready(); up.cut_in() }
            "input_text" -> { Voice.heard(m.optString("text") + " "); words.append(m.optString("text")).append(' '); if (done && whole()) hand_over() }
            // the last word may come up to half a second after this. it is there once the sentence has its full stop
            "user_finished_speaking" -> { done = true; if (whole()) hand_over() else { late?.cancel(); late = Hub.scope.launch { delay(700); hand_over() } } }
            "tool_call" -> { send(JSONObject().put("type", "tool_call_output").put("tool_call_id", m.getString("tool_call_id")).put("output", JSONObject().put("result", "passed on"))); if (words.isNotBlank()) hand_over() }
            "audio_chunk" -> if (mine) { if (BuildConfig.DEBUG) { if (bytes == 0) Log.i("hand", "voice: first sound after ${SystemClock.uptimeMillis() - asked_at} ms"); bytes += m.optString("audio").length * 3 / 4 }; val w = m.optString("text"); Voice.speak(m.optString("audio"), if (w.isEmpty()) "" else gap + w); if (w.isNotEmpty()) gap = "" }
            "assistant_finished_speaking" -> if (mine) { mine = false; if (BuildConfig.DEBUG) Log.i("hand", "voice: ${bytes / 48} ms of sound came in ${SystemClock.uptimeMillis() - asked_at} ms"); up.read() }
            "error" -> why = m.optJSONObject("error")?.optString("message") ?: m.optString("error")
        }
    }
}

/**
 * Claude Code finds no list of name servers on Android, so its traffic goes through here: hand looks the name up the
 * Android way, joins the two ends and passes the sealed bytes along. Only this phone can reach it, and only with the word.
 */
private object Door {
    private val word = ByteArray(18).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private val door by lazy {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { d -> thread(name = "door", isDaemon = true) { while (true) { val s = d.accept(); thread(isDaemon = true) { runCatching { let_in(s) }; runCatching { s.close() } } } } }
    }
    val url get() = "http://hand:$word@127.0.0.1:${door.localPort}"

    // Claude Code hangs up after ten quiet seconds, so most questions start with dialling. This has one line dialled before it asks.
    private const val HOME = "api.anthropic.com"
    private var spare: Socket? = null
    private var since = 0L

    fun ready() { if (take(false) == null) thread(isDaemon = true) { runCatching { val s = dial(HOME, 443); synchronized(this) { spare?.close(); spare = s; since = SystemClock.uptimeMillis() } } } }

    /** The far side drops a silent line after fifteen seconds. */
    @Synchronized private fun take(out: Boolean): Socket? = spare?.takeIf { SystemClock.uptimeMillis() - since < 12_000 }.also { if (out) spare = null }

    private fun dial(host: String, port: Int) = Socket().apply { try { connect(InetSocketAddress(host, port), 10_000); tcpNoDelay = true } catch (e: IOException) { close(); throw e } }

    private fun let_in(s: Socket) {
        s.soTimeout = 15_000
        val i = s.getInputStream(); val o = s.getOutputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) { val c = i.read(); if (c < 0 || head.length > 8000) return; head.append(c.toChar()) }
        fun no(why: String) = o.write("HTTP/1.1 $why\r\nContent-Length: 0\r\n\r\n".toByteArray())
        val pass = "Basic " + Base64.encodeToString("hand:$word".toByteArray(), Base64.NO_WRAP)
        if (head.lines().none { it.startsWith("proxy-authorization:", true) && it.substringAfter(':').trim() == pass }) return no("407 Who are you")
        val (host, port) = Regex("^CONNECT \\[?([^\\s\\]]+)]?:(\\d+) ").find(head)?.destructured ?: return no("405 Only sealed lines")
        val far = (if (host == HOME) take(true) else null) ?: try { dial(host, port.toInt()) } catch (e: IOException) { return no("502 Not reachable") }
        far.use {
            s.soTimeout = 0; s.tcpNoDelay = true
            o.write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            thread(isDaemon = true) { runCatching { i.copyTo(far.getOutputStream()) }; runCatching { far.shutdownOutput() } }
            runCatching { far.getInputStream().copyTo(o) }
        }
    }
}
