package me.red9.hand

import android.Manifest.permission.CALL_PHONE
import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_CONTACTS
import android.Manifest.permission.RECORD_AUDIO
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.red9.hand.Ui.at
import me.red9.hand.Ui.dp
import me.red9.hand.Ui.pressable
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** The app: set up once, then a chat with a big talk button. Settings live behind the sliders icon. */
class MainActivity : Activity() {
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var root: FrameLayout
    private var home: View? = null
    private var draft: EditText? = null
    private companion object { var open = 0 }
    private var in_settings = false
    private val back = OnBackInvokedCallback { show_home() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.setDecorFitsSystemWindows(false)
        root = FrameLayout(this).apply {
            setBackgroundColor(Ui.INK)
            setOnApplyWindowInsetsListener { v, i -> i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout()).let { v.setPadding(it.left, it.top, it.right, it.bottom) }; WindowInsets.CONSUMED }
        }
        setContentView(root)
        show_home()
        if (b == null) shared(intent)
        if (b == null && intent.getBooleanExtra("settings", false)) show_settings()
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); shared(i); if (i.getBooleanExtra("settings", false) && !in_settings) show_settings() }
    // counted, because a second copy of this page starts before the first one stops
    override fun onStart() { super.onStart(); if (!BuildConfig.FDROID) Update.check(); Hub.app_open.value = ++open > 0; if (Cfg.helper) Brain.warm() else Claude.warm() }
    override fun onStop() { Hub.app_open.value = --open > 0; super.onStop() }
    override fun onResume() { super.onResume(); if (!in_settings) setup() }
    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    /** Something shared to hand from another app. */
    @Suppress("DEPRECATION")
    private fun shared(i: Intent) {
        val files = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        if (files.isNotEmpty()) PickActivity.attach(applicationContext, files)
        i.getStringExtra(Intent.EXTRA_TEXT)?.let { draft?.setText(it); draft?.setSelection(it.length) }
        draft?.requestFocus()
    }

    private fun swap(v: View) { root.removeAllViews(); root.addView(v, MATCH_PARENT, MATCH_PARENT) }

    // ---- home ----

    private lateinit var steps: LinearLayout
    private lateinit var state: TextView
    private lateinit var list: ListView

    private fun show_home() {
        if (in_settings) { in_settings = false; onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back) }
        val v = home ?: make_home().also { home = it }
        swap(v); setup()
    }

    private fun make_home(): View {
        state = Ui.text(this, "", 14, Ui.QUIET).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val head = Ui.row(this,
            Ui.column(this, Ui.text(this, "hand", 30, bold = true), state.at(top = 4)).at(0, weight = 1f),
            Ui.icon(this, R.drawable.ic_more, "settings") { show_settings() }).apply { setPadding(dp(context, 20), dp(context, 12), dp(context, 8), dp(context, 8)) }

        steps = Ui.column(this).apply { setPadding(dp(context, 20), 0, dp(context, 20), dp(context, 12)) }
        val chat = Chat()
        list = ListView(this).apply {
            adapter = chat; divider = null; selector = android.graphics.drawable.ColorDrawable(0); isStackFromBottom = true
            transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL; clipToPadding = false; setPadding(dp(context, 20), dp(context, 8), dp(context, 20), dp(context, 12))
        }
        val empty = examples()
        val middle = FrameLayout(this).apply { addView(list, MATCH_PARENT, MATCH_PARENT); addView(empty, MATCH_PARENT, WRAP_CONTENT) }

        val asking = Ui.column(this).apply { setPadding(dp(context, 20), 0, dp(context, 20), dp(context, 8)) }
        val files = Ui.text(this, "", 14, Ui.QUIET).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE; minHeight = dp(context, 48); gravity = Gravity.CENTER_VERTICAL; pressable { synchronized(Hub.attached) { Hub.attached.removeAll { !it.told } }; Hub.chat_version.value++ } }
        val field = Ui.field(this, "type to hand", lines = 5).also { draft = it }
        fun send() { val t = field.text.toString(); field.setText(""); Hub.typed(t); list.setSelection(chat.count - 1) }
        Ui.sends(field, ::send)
        val send = Ui.icon(this, R.drawable.ic_send, "send") { send() }
        val type = Ui.row(this, Ui.icon(this, R.drawable.ic_pic, "attach a picture or file") { startActivity(Intent(this, PickActivity::class.java).putExtra("in_app", true)) }, field.at(0, weight = 1f), send)
            .apply { setPadding(dp(context, 8), 0, dp(context, 8), dp(context, 8)) }

        val mark = Ui.Mark(this)
        val word = Ui.text(this, "talk", 20, Ui.INK, true)
        val hint = Ui.text(this, "", 13, Ui.INK)
        val talk = Ui.row(this, mark.at(dp(this, 44), dp(this, 44)), Ui.column(this, word, hint.at(top = 3)).at(0, weight = 1f, start = 14)).apply {
            background = Ui.round(context, Ui.PAPER, Ui.PILL); setPadding(dp(context, 14), dp(context, 12), dp(context, 16), dp(context, 12)); contentDescription = "talk"
            pressable { performHapticFeedback(HapticFeedbackConstants.CONFIRM); if (hasPerm(RECORD_AUDIO)) Voice.toggle() else requestPermissions(arrayOf(RECORD_AUDIO), 1) }
        }
        val stop = Ui.button(this, "stop job", false) { Hub.stop() }
        val mute = Ui.button(this, "mute", false) { Hub.muted.value = !Hub.muted.value }
        val foot = Ui.row(this, talk.at(0, weight = 1f), mute.at(WRAP_CONTENT, MATCH_PARENT, start = 8), stop.at(WRAP_CONTENT, MATCH_PARENT, start = 8)).apply { setPadding(dp(context, 20), dp(context, 4), dp(context, 20), dp(context, 16)) }

        ui.launch { combine(Hub.call, Hub.task, Hub.muted, Later.shown, Loops.shown) { c, t, m, _, _ -> Triple(c, t, m) }.collect { (c, t, m) ->
            val w = Later.shown.value; val again = Loops.shown.value
            state.text = when {
                t.isNotEmpty() -> "doing: $t"
                w.isNotEmpty() -> "waiting for: $w"
                c == Call.JOINING -> "joining the call"
                c == Call.SPEAKING -> "talking"
                c == Call.THINKING -> "thinking"
                c != Call.OFF -> if (m) "on a call, you are muted" else "listening"
                again.isNotEmpty() -> "again and again: $again"
                else -> resting()
            }
            word.text = if (c == Call.OFF) "talk" else "end call"
            val ink = if (c == Call.OFF) Ui.INK else Ui.PAPER; word.setTextColor(ink); hint.setTextColor(ink)
            talk.background = Ui.round(this@MainActivity, if (c == Call.OFF) Ui.PAPER else Ui.RED, Ui.PILL)
            talk.contentDescription = word.text
            hint.text = if (c == Call.OFF) "live call, works over every app" else "${Voice.using} is on the line"
            mute.visibility = if (c == Call.OFF) View.GONE else View.VISIBLE; mute.text = if (m) "unmute" else "mute"
            stop.visibility = if (t.isEmpty() && w.isEmpty() && again.isEmpty()) View.GONE else View.VISIBLE
            mark.invalidate()
        } }
        ui.launch { Hub.chat_version.collect {
            chat.update(); empty.visibility = if (chat.count == 0 && HandService.it != null) View.VISIBLE else View.GONE
            val f = synchronized(Hub.attached) { Hub.attached.filter { !it.told } }
            files.visibility = if (f.isEmpty()) View.GONE else View.VISIBLE
            files.text = "with " + f.joinToString { it.name } + "  (tap to remove)"
        } }
        ui.launch { Hub.ask.collect { a ->
            asking.removeAllViews()
            if (a != null) asking.addView(Ui.column(this@MainActivity, Ui.text(this@MainActivity, a.text, 16, bold = true),
                if (a.yes_no) Ui.row(this@MainActivity, Ui.button(this@MainActivity, "no", false) { Hub.typed("no") }.at(0, weight = 1f), Ui.button(this@MainActivity, "yes") { Hub.typed("yes") }.at(0, weight = 1f, start = 8)).at(top = 12)
                else Ui.text(this@MainActivity, "type your answer below", 14, Ui.QUIET).at(top = 6)).apply { background = Ui.round(context, Ui.RAISED, Ui.PANEL); val p = dp(context, 16); setPadding(p, p, p, p) }.at())
        } }
        val news = Ui.column(this).apply { setPadding(dp(context, 20), 0, dp(context, 20), dp(context, 12)) }
        val about = Ui.text(this, "", 14, Ui.QUIET)
        ui.launch { Update.state.collect { about.text = it.ifEmpty { "you have ${BuildConfig.VERSION_NAME}" } } }
        ui.launch { Update.new.collect { n ->
            news.removeAllViews(); (about.parent as? ViewGroup)?.removeView(about)
            if (n != null) news.addView(Ui.row(this@MainActivity, Ui.column(this@MainActivity, Ui.text(this@MainActivity, "hand ${n.name} is out", 16, bold = true), about.at(top = 3)).at(0, weight = 1f, end = 8), Ui.button(this@MainActivity, "update") { Update.go(this@MainActivity) }.at(WRAP_CONTENT))
                .apply { background = Ui.round(context, Ui.RAISED, Ui.PANEL); val p = dp(context, 12); setPadding(dp(context, 16), p, p, p) }.at())
        } }
        return Ui.column(this, head.at(), news.at(), steps.at(), middle.at(h = 0, weight = 1f), asking.at(), files.at(start = 20, end = 20), type.at(), foot.at())
    }

    private fun examples() = Ui.column(this, Ui.text(this, "try one", 14, Ui.QUIET).at(bottom = 8)).apply {
        setPadding(dp(context, 20), dp(context, 12), dp(context, 20), 0)
        for (t in listOf("turn the torch on", "read me my latest notifications", "open settings and tell me how much storage is left", "find the last pdf i downloaded and sum it up"))
            addView(Ui.text(context, t, 16).apply { background = Ui.round(context, Ui.LIFT, Ui.PILL); minHeight = dp(context, 52); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(context, 20), dp(context, 12), dp(context, 20), dp(context, 12)); pressable { Hub.typed(t) } }.at(top = 8))
    }

    private inner class Chat : BaseAdapter() {
        private var lines = emptyList<Line>()
        fun update() { lines = Hub.lines(); notifyDataSetChanged() }
        override fun getCount() = lines.size
        override fun getItem(i: Int) = lines[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getViewTypeCount() = 3
        override fun getItemViewType(i: Int) = when (lines[i].who) { 'e' -> 0; 'h' -> 1; else -> 2 }
        override fun areAllItemsEnabled() = false
        override fun isEnabled(i: Int) = false
        override fun getView(i: Int, old: View?, p: ViewGroup): View {
            val c = p.context
            val v = old ?: when (getItemViewType(i)) {
                0 -> FrameLayout(c).apply { setPadding(dp(c, 48), dp(c, 14), 0, dp(c, 4)); addView(Ui.text(c, "", 16, Ui.INK).apply { background = Ui.round(c, Ui.PAPER); setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10)) }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END)) }
                1 -> FrameLayout(c).apply { setPadding(0, dp(c, 10), dp(c, 24), dp(c, 6)); addView(Ui.text(c, "", 16)) }
                else -> FrameLayout(c).apply { setPadding(0, dp(c, 3), dp(c, 24), dp(c, 3)); addView(Ui.text(c, "", 13, Ui.QUIET)) }
            }
            val words = lines[i].text
            ((v as FrameLayout).getChildAt(0) as TextView).apply {
                text = if (getItemViewType(i) == 2) "/  $words" else words
                setOnLongClickListener { copy(words); performHapticFeedback(HapticFeedbackConstants.CONFIRM); true }
                accessibilityDelegate = COPY
            }
            return v
        }
    }

    /** Android 13 and up shows what was copied by itself, so there is nothing more to say. */
    private fun copy(t: String) = getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("hand", t))

    private val COPY = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(v: View, n: AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(v, n); n.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, "copy")) }
    }

    // ---- first run ----

    private class Step(val name: String, val why: String, val must: Boolean, val done: Boolean, val button: String = "turn on", val go: () -> Unit)

    @SuppressLint("BatteryLife")
    private fun setup() {
        val here = Uri.parse("package:$packageName")
        val all = listOf(
            Step("let hand use the screen", "turn on \"hand\" in the list that opens. if it is grey, tap help below.", true, HandService.it != null) {
                val me = ComponentName(this, HandService::class.java).flattenToString()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).putExtra(":settings:fragment_args_key", me).putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", me) }))
            },
            Step("your keys", "copy all your keys, then tap paste. they stay on this phone.", true, Cfg.ready, "paste") { paste_keys { note -> steps.findViewWithTag<TextView>("why")?.text = note } },
            Step("microphone", "so you can talk to it", true, hasPerm(RECORD_AUDIO)) { ask_for(RECORD_AUDIO) },
            Step("notifications", "so it can tell you when a job is done", false, hasPerm(POST_NOTIFICATIONS)) { ask_for(POST_NOTIFICATIONS) },
            Step("contacts and calls", "\"call mum\" works at once", false, hasPerm(READ_CONTACTS) && hasPerm(CALL_PHONE)) { ask_for(READ_CONTACTS, CALL_PHONE) },
            Step("files", "so it can find and read your files", false, Environment.isExternalStorageManager()) { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, here)) },
            Step("keep running", "stops android from killing long jobs", false, getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, here)) },
        )
        if (Hub.call.value == Call.OFF && Hub.task.value.isEmpty()) state.text = resting()
        steps.removeAllViews()
        val left = all.filter { !it.done && !(!it.must && Cfg.p.getBoolean("skip_setup", false)) }
        steps.visibility = if (left.isEmpty()) View.GONE else View.VISIBLE
        Hub.chat_version.value++
        val next = left.firstOrNull() ?: return
        // one step at a time, with progress in plain sight. what it cannot work without is big; the rest is one row
        if (!next.must) {
            val p = dp(this, 12)
            steps.addView(Ui.row(this, Ui.column(this, Ui.text(this, next.name, 16, bold = true), Ui.text(this, next.why, 14, Ui.QUIET).at(top = 3)).at(0, weight = 1f, end = 8),
                Ui.button(this, "turn on", tap = next.go).at(WRAP_CONTENT), Ui.icon(this, R.drawable.ic_shut, "skip the rest") { Cfg.p.edit().putBoolean("skip_setup", true).apply(); setup() })
                .apply { background = Ui.round(context, Ui.RAISED, Ui.PANEL); setPadding(dp(context, 16), p, dp(context, 4), p) }.at(top = 12))
            return
        }
        steps.addView(Ui.text(this, "set up: ${all.count { it.done }} of ${all.size} done", 14, Ui.QUIET).at(top = 12, bottom = 8))
        steps.addView(Ui.column(this, Ui.text(this, next.name, 20, bold = true), Ui.text(this, next.why, 16, Ui.QUIET).apply { tag = "why" }.at(top = 6), Ui.button(this, next.button, tap = next.go).at(top = 16)).apply {
            background = Ui.round(context, Ui.RAISED, Ui.PANEL); val p = dp(context, 16); setPadding(p, p, p, p)
            if (next.button == "paste") {
                addView(Ui.button(context, "type them in", false) { show_settings() }.at(top = 8))
                if (Claude.fits) addView(Ui.button(context, "use my claude plan, no keys", false) { Cfg.claude = true; Cfg.helper = false; show_settings() }.at(top = 8))
            }
            else if (HandService.it == null) addView(Ui.button(context, "help, the switch is grey", false) { help() }.at(top = 8))
        }.at())
    }

    private fun paste_keys(say: (String) -> Unit) {
        val t = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val got = Cfg.paste(t)
        when {
            got.isEmpty() -> say("no keys in what you copied. each line should look like GEMINI_KEY=abc123")
            Cfg.ready || in_settings -> { if (in_settings) show_settings("got ${got.joinToString()}.") else setup() }
            else -> say("got ${got.joinToString()}. still needed: " + listOfNotNull("GEMINI_KEY or PHONIC_KEY".takeIf { Cfg.gemini_key.isEmpty() && Cfg.phonic_key.isEmpty() }, "BRAIN_URL".takeIf { Cfg.brain_url.isEmpty() }).joinToString(" and "))
        }
    }

    private fun resting() = if (HandService.it == null) "needs one switch before it can help" else if (!Cfg.ready) "needs your keys before it can help" else "ready"

    private fun help() {
        steps.removeAllViews()
        steps.addView(Ui.column(this,
            Ui.text(this, "android blocks this switch for apps not from the play store. to allow it:", 16),
            Ui.text(this, "1.  tap the grey switch once and close the warning\n2.  tap \"open app info\" below\n3.  tap the three dots at the top right\n4.  tap \"allow restricted settings\"\n5.  come back and turn hand on", 16).at(top = 12),
            Ui.button(this, "open app info") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }.at(top = 16),
            Ui.button(this, "back", false) { setup() }.at(top = 8)).apply { background = Ui.round(context, Ui.RAISED, Ui.PANEL); val p = dp(context, 16); setPadding(p, p, p, p) }.at())
    }

    private fun ask_for(vararg p: String) {
        val stuck = p.any { !hasPerm(it) && Cfg.p.getBoolean("asked_$it", false) && !shouldShowRequestPermissionRationale(it) }
        if (stuck) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        else { Cfg.p.edit().apply { p.forEach { putBoolean("asked_$it", true) } }.apply(); requestPermissions(p, 0) }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) { setup(); if (code == 1 && hasPerm(RECORD_AUDIO)) Voice.join() }

    // ---- settings ----

    private fun show_settings(pasted: String = "") {
        in_settings = true
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        val c = this
        var col = Ui.column(c).apply { setPadding(dp(c, 20), 0, dp(c, 20), dp(c, 40)) }
        val page = col
        fun title(t: String) = col.addView(Ui.text(c, t, 20, bold = true).at(top = 32, bottom = 4))
        fun say(t: String) = col.addView(Ui.text(c, t, 14, Ui.QUIET).at(top = 4))
        fun field(name: String, value: String, secret: Boolean = false, lines: Int = 1, save: (String) -> Unit) {
            col.addView(Ui.text(c, name, 14, Ui.QUIET).at(top = 14, bottom = 6))
            col.addView(Ui.field(c, name, value, secret, lines).apply { hint = ""; addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) = Unit
                override fun afterTextChanged(s: Editable) = save(s.toString())
            }) }.at())
        }
        fun flip(name: String, why: String, on: Boolean, save: (Boolean) -> Unit) = col.addView(Ui.row(c, Ui.column(c, Ui.text(c, name), Ui.text(c, why, 14, Ui.QUIET).at(top = 3)).at(0, weight = 1f, end = 12), Ui.Toggle(c, on, name, save).apply { flip(on) }).at(top = 16))

        val note = Ui.text(c, pasted, 14, Ui.QUIET)
        col.addView(Ui.button(c, "paste all keys", false) { paste_keys { note.text = it } }.at(top = 12)); col.addView(note.at(top = 6))
        fun choice(name: String, value: String, options: List<Ui.Option>, save: (String) -> Unit) = Ui.Choice(c, name, value, options, save).also { col.addView(Ui.text(c, name, 14, Ui.QUIET).at(top = 14, bottom = 6)); col.addView(it.at()) }
        fun few(vararg o: Pair<String, String>) = o.map { (id, about) -> Ui.Option(id, id, about) }
        fun later(box: Ui.Choice, load: () -> List<Ui.Option>) = ui.launch { withContext(Dispatchers.IO) { runCatching(load).getOrNull() }?.takeIf { it.isNotEmpty() }?.let { box.options = it; box.show() } }

        title("who thinks")
        val mind = Ui.column(c); val pick = Ui.column(c); page.addView(pick.at()); page.addView(mind.at())
        var who = if (Cfg.claude) "claude" else if (Cfg.helper) "other" else ""
        fun thinker() {
            mind.removeAllViews(); col = mind
            when (who) {
                "" -> say("one mind hears, thinks, talks and uses the phone. nothing to set up.")
                "other" -> {
                    say("the live voice talks, a second ai does the screen work. any openai-style server works.")
                    field("address", Cfg.brain_url) { Cfg.brain_url = it }
                    field("key", Cfg.brain_key, true) { Cfg.brain_key = it }
                    later(choice("model", Cfg.brain_model, few("subq-savant-latest" to "")) { Cfg.brain_model = it }, Lists::brain_models)
                    choice("effort", Cfg.brain_effort, listOf(Ui.Option("", "its own default"), Ui.Option("low", "low", "fastest"), Ui.Option("medium", "medium"), Ui.Option("high", "high", "slowest"))) { Cfg.brain_effort = it }
                }
                else -> {
                    say("claude code hears you, thinks, and uses the phone. its answer is read out by a small voice that lives on this phone. if your plan runs out, the live voice takes over by itself, if you have a key for one.")
                    val busy = Claude.state.value
                    when {
                        !Claude.fits -> say("this phone only runs 32-bit apps, and claude code needs a 64-bit one.")
                        !Claude.here -> {
                            col.addView(Ui.button(c, if (busy.isEmpty()) "download claude code" else busy, busy.isEmpty()) { Claude.fetch() }.at(top = 16))
                            say("165 mb, straight from anthropic. needs 600 mb free to unpack, 350 mb after.")
                        }
                        !Claude.signed -> {
                            col.addView(Ui.button(c, busy.ifEmpty { "sign in to claude" }, busy.isEmpty()) { Claude.sign_in { url -> runOnUiThread { browse(url) } } }.at(top = 16))
                            say("your browser opens claude's own page. hand never sees your password. it takes the account that is signed in there, so for another one switch on that page first.")
                        }
                        else -> {
                            val all = Claude.logins()
                            choice("claude account", Cfg.claude_who, all.map { Ui.Option(it.id, it.name, if (it.off_until > System.currentTimeMillis()) "used up until " + java.text.SimpleDateFormat("EEE h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(it.off_until)) else "") } + Ui.Option("+", "add another account", "sign in to it, this one stays")) { if (it == "+") Claude.sign_in { url -> runOnUiThread { browse(url) } } else { Claude.use(it); thinker() } }
                            if (all.size > 1) say("\"switch claude account\", typed or said, does it too.")
                            if (busy.isNotEmpty()) { say(busy); if (busy != "signing out") { say("claude's page takes the account your browser is signed in to. for another one, switch there first."); col.addView(Ui.button(c, "open the page again") { Claude.sign_in { url -> runOnUiThread { browse(url) } } }.at(top = 12)) } } else say("ready. a change here starts with the next call.")
                            if (busy != "signing out") col.addView(Ui.button(c, "sign out of this account", false) { Voice.end(); Claude.sign_out() }.at(top = 12))
                            if (OwnEars.able) choice("ears and voice", Cfg.ears, few("claude" to "claude code hears, this phone speaks. english, no key", "phonic" to "other languages, needs a phonic key")) { Cfg.ears = it; thinker() }
                            if (OwnEars.able && Cfg.ears == "claude") choice("voice", Cfg.own_voice, Phonon.VOICES.map { Ui.Option(it, it.lowercase()) }) { Cfg.own_voice = it }.also { say("the voice is phonon by gradium, cc by-nc 4.0.") }
                            else if (Cfg.phonic_key.isEmpty()) say("to talk out loud it needs a phonic key. typing works without one.")
                            choice("claude model", Cfg.claude_model, few("sonnet" to "quick and clever", "opus" to "cleverest, slower, uses the most")) { Cfg.claude_model = it }
                            choice("claude effort", Cfg.claude_effort, few("low" to "quickest", "medium" to "", "high" to "thinks longest, slowest")) { Cfg.claude_effort = it }
                            var sure = false
                            col.addView(Ui.button(c, "remove claude code", false) { }.apply { pressable { if (!sure) { sure = true; text = "tap again. you would have to download it again"; background = Ui.round(c, Ui.RED, Ui.PILL) } else { Voice.end(); Claude.remove(); who = ""; show_settings() } } }.at(top = 16))
                        }
                    }
                }
            }
            col = page
        }
        pick.addView(Ui.Choice(c, "who thinks", who, listOf(Ui.Option("", "the live voice", "one mind does it all"), Ui.Option("claude", "claude code", "on this phone, with your own claude plan"), Ui.Option("other", "another ai", "any openai-style server"))) {
            Voice.end(); Worker.stop("stopped"); who = it; Cfg.claude = it == "claude"; Cfg.helper = it == "other"; thinker()
        }.at(top = 8))
        ui.launch { Claude.state.collect { if (in_settings && mind.isAttachedToWindow && who == "claude") thinker() } }
        thinker()

        title("live voice")
        val pair = Ui.row(c)
        fun choose() {
            pair.removeAllViews()
            for ((id, name, why) in listOf(Triple("phonic", "phonic", "best at tools, uses credits"), Triple("gemini", "gemini", "free, sees pictures"))) {
                val on = Cfg.voice == id; val ink = if (on) Ui.INK else Ui.PAPER
                pair.addView(Ui.column(c, Ui.text(c, name, 18, ink, true), Ui.text(c, why, 13, if (on) Ui.INK else Ui.QUIET).at(top = 4)).apply {
                    background = Ui.round(c, if (on) Ui.PAPER else Ui.LIFT, Ui.PANEL); setPadding(dp(c, 14), dp(c, 14), dp(c, 14), dp(c, 14)); isSelected = on
                    pressable { if (Cfg.voice != id) { Cfg.voice = id; Voice.swap() }; choose() }
                }.at(0, MATCH_PARENT, 1f, start = if (id == "gemini") 8 else 0))
            }
        }
        choose(); col.addView(pair.at(top = 8)); say("if one drops or runs out, the other takes over by itself. phonic cannot see, so your gemini key looks at pictures for it.")
        choice("waits for you", Cfg.phonic_wait, listOf("eager" to "answers at once", "standard" to "", "relaxed" to "", "measured" to "", "patient" to "lets you stop and think", "very_patient" to "waits longest").map { (id, w) -> Ui.Option(id, id.replace('_', ' '), w) }) { Cfg.phonic_wait = it }
        choice("speed", Cfg.phonic_speed, listOf("0.8", "0.9", "1", "1.1", "1.2", "1.3", "1.5").map { Ui.Option(it, "$it×") }) { Cfg.phonic_speed = it }
        field("phonic key", Cfg.phonic_key, true) { Cfg.phonic_key = it }
        choice("phonic model", Cfg.phonic_model, few("phonic-1.1" to "", "phonic-latest" to "always the newest", "phonic-1" to "", "phonic-0.5" to "")) { Cfg.phonic_model = it }
        later(choice("phonic voice", Cfg.phonic_voice, few("sabrina" to "")) { Cfg.phonic_voice = it }, Lists::phonic_voices)
        choice("phonic effort", Cfg.phonic_effort, few("high" to "best at using the phone", "standard" to "quicker")) { Cfg.phonic_effort = it }
        field("gemini key", Cfg.gemini_key, true) { Cfg.gemini_key = it }
        later(choice("gemini model", Cfg.gemini_model, few("gemini-4-live" to "", "gemini-3.8-live" to "")) { Cfg.gemini_model = it }, Lists::gemini_models)
        later(choice("gemini voice", Cfg.gemini_voice, few("Puck" to "")) { Cfg.gemini_voice = it }, Lists::gemini_voices)
        choice("gemini effort", Cfg.gemini_effort, few("minimal" to "fastest, one careful step at a time", "low" to "", "medium" to "", "high" to "thinks longest, slowest")) { Cfg.gemini_effort = it }
        say("a change here starts with the next call.")

        val checked = Ui.text(c, "", 14, Ui.QUIET)
        col.addView(Ui.button(c, "check the keys", false) { check(checked) }.at(top = 16)); col.addView(checked.at(top = 8))

        title("how it acts")
        flip("ask before paying or deleting", "it stops and waits for your yes", Cfg.guard) { Cfg.guard = it }
        flip("floating button", "tap for quick buttons, hold to talk", Cfg.orb) { Cfg.orb = it; HandService.it?.orb?.refresh() }
        flip("show its words", "one line beside the floating button", Cfg.captions) { Cfg.captions = it }

        title("about you")
        field("your name", Cfg.owner) { Cfg.owner = it }
        field("things it should always know", Cfg.facts, lines = 8) { Cfg.facts = it }

        title("skills")
        say("ways of working you wrote down. claude, phonic and gemini all use them, when you name one or when one fits.")
        val shelf = Ui.column(c); col.addView(shelf.at())
        fun shelf(open: String = "") {
            shelf.removeAllViews(); val was = col; col = shelf
            for (s in Skills.all()) {
                shelf.addView(Ui.button(c, s.name, false) { shelf(if (open == s.id) "" else s.id) }.at(top = 12))
                if (open != s.id) continue
                field("the whole skill", s.file.readText(), lines = 14) { s.file.writeText(it) }
                var gone = false
                shelf.addView(Ui.button(c, "delete this skill", false) { }.apply { pressable { if (!gone) { gone = true; text = "tap again to delete it"; background = Ui.round(c, Ui.RED, Ui.PILL) } else { Skills.delete(s); shelf() } } }.at(top = 8))
            }
            shelf.addView(Ui.button(c, "new skill", false) { shelf(Skills.new().id) }.at(top = 12)); col = was
        }
        shelf()

        title("your computer")
        say("any ai agent on your computer can give hand jobs and files, from anywhere: claude code, codex, t3 code or your own scripts. paying and deleting still wait for your yes here.")
        say(if (Far.ready) "hidden screen: on. jobs run there, so you can go on using the phone, or lock it. say \"show me\" to see one." else "hidden screen: off, so jobs use your screen. to let them run out of sight, turn on usb or wireless debugging, connect the phone to a linked computer and run there: hand background. once after each restart of the phone.")
        val desk = Ui.column(c); col.addView(desk.at())
        fun desk() {
            desk.removeAllViews(); val was = col; col = desk
            val code = Link.code.value
            if (code.isNotEmpty()) {
                col.addView(Ui.text(c, code.chunked(4).joinToString("-"), 26, bold = true).at(top = 16))
                say("works once, for ten minutes. copy the line and run it on the computer, or paste it to the ai there. it installs a small program and links it.")
                col.addView(Ui.button(c, "copy for mac or linux", true) { copy("curl -fsSL https://hand.red9.me/get | sh -s $code") }.at(top = 12))
                col.addView(Ui.button(c, "copy for windows", false) { copy("irm https://hand.red9.me/get.ps1 | iex; hand link $code") }.at(top = 8))
                col.addView(Ui.button(c, "never mind", false) { Link.stop_pairing() }.at(top = 8))
            } else {
                if (Cfg.linked.isNotEmpty()) say("linked: ${Cfg.linked}")
                col.addView(Ui.button(c, if (Cfg.linked.isEmpty()) "link a computer" else "link another computer", false) { Link.new_code() }.at(top = 12))
                var sure = false
                if (Cfg.linked.isNotEmpty()) col.addView(Ui.button(c, "unlink", false) { }.apply { pressable { if (!sure) { sure = true; text = "tap again to shut out every computer"; background = Ui.round(c, Ui.RED, Ui.PILL) } else { Link.remove(); desk() } } }.at(top = 8))
            }
            col = was
        }
        ui.launch { Link.code.collect { if (in_settings && (desk.isAttachedToWindow || desk.childCount == 0)) desk() } }

        val kept = Memory.count()
        title("memory")
        col.addView(Ui.text(c, if (kept == 0) "it saves what matters by itself. ask it what it remembers, or tell it to forget something." else "$kept memories. ask it what it remembers, or tell it to forget something.", 14, Ui.QUIET))
        var certain = false
        if (kept > 0) col.addView(Ui.button(c, "forget everything", false) { }.apply { pressable { if (!certain) { certain = true; text = "tap again to forget it all"; background = Ui.round(c, Ui.RED, Ui.PILL) } else { Memory.clear(); text = "forgotten"; certain = false; background = Ui.round(c, Ui.LIFT, Ui.PILL) } } }.at(top = 12))

        title("chat")
        col.addView(Ui.text(c, "hold any message to copy it", 14, Ui.QUIET).at(top = 4))
        col.addView(Ui.button(c, "copy the whole chat", false) { copy(Hub.lines().joinToString("\n\n") { (when (it.who) { 'e' -> "me: "; 'h' -> "hand: "; else -> "/ " }) + it.text }) }.at(top = 12))
        var sure = false
        col.addView(Ui.button(c, "clear chat", false) { }.apply { pressable { if (!sure) { sure = true; text = "tap again to clear it"; background = Ui.round(c, Ui.RED, Ui.PILL) } else { Hub.clear(); Worker.forget(); text = "cleared"; sure = false; background = Ui.round(c, Ui.LIFT, Ui.PILL) } } }.at(top = 12))

        val head = Ui.row(c, Ui.icon(c, R.drawable.ic_back, "back") { show_home() }, Ui.text(c, "settings", 24, bold = true).at(0, weight = 1f, start = 4), Ui.text(c, "saves by itself", 13, Ui.QUIET).at(WRAP_CONTENT, end = 20)).apply { setPadding(dp(c, 8), dp(c, 8), 0, dp(c, 4)) }
        swap(Ui.column(c, head.at(), ScrollView(c).apply { addView(col); isVerticalScrollBarEnabled = false }.at(h = 0, weight = 1f)))
    }

    /** In the browser, not in an app that has taken over claude's links: the sign-in has to come back here. */
    private fun browse(url: String) {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.takeIf { it != "android" }?.let(i::setPackage)
        runCatching { startActivity(i) }.onFailure { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    /** Tries each key for real and says what to do if one fails. */
    private fun check(out: TextView) = ui.launch {
        val rows = linkedMapOf("gemini" to "checking", "phonic" to "checking", "second ai" to "checking")
        fun show() { out.text = rows.entries.joinToString("\n") { "${it.key}: ${it.value}" } }
        show()
        suspend fun go(name: String, f: suspend () -> Unit) { val t = System.nanoTime(); val r = withContext(Dispatchers.IO) { runCatching { f() } }; rows[name] = r.fold({ "works, %.1f s".format((System.nanoTime() - t) / 1e9) }, { "failed. ${it.message?.take(120)}" }); show() }
        fun has(key: String) { if (key.isEmpty()) error("no key yet") }
        fun get(url: String, head: Pair<String, String>) = Hub.http.newCall(Request.Builder().url(url).header(head.first, head.second).build()).execute().use { if (!it.isSuccessful) error("check the key (${it.code})") }
        launch { go("second ai") { if (Cfg.brain_url.isEmpty()) error("no address yet"); Brain.chat(JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with: ok")), null) } }
        launch { go("gemini") { has(Cfg.gemini_key); get("https://generativelanguage.googleapis.com/v1beta/models/${Cfg.gemini_model}", "x-goog-api-key" to Cfg.gemini_key) } }
        launch { go("phonic") { has(Cfg.phonic_key); get("https://api.phonic.ai/v1/voices?model=${Cfg.phonic_model}", "Authorization" to "Bearer ${Cfg.phonic_key}") } }
    }
}

/** What each service offers right now, for the drop-down lists. */
private object Lists {
    private fun get(url: String, head: Pair<String, String>) = Hub.http.newCall(Request.Builder().url(url).header(head.first, head.second).build()).execute().use { JSONObject(it.body!!.string()) }
    private fun JSONArray.each() = (0 until length()).map(::getJSONObject)
    private const val GOOGLE = "https://generativelanguage.googleapis.com/v1beta"

    /** Only the ones made for talking. */
    fun gemini_models() = get("$GOOGLE/models?pageSize=1000", "x-goog-api-key" to Cfg.gemini_key).getJSONArray("models").each()
        .filter { m -> "bidiGenerateContent" in m.optJSONArray("supportedGenerationMethods").toString() }.map { it.getString("name").removePrefix("models/") to it.optString("displayName") }
        .filter { (id, _) -> listOf("transcribe", "translate", "robotics").none { it in id } }.map { (id, name) -> Ui.Option(id, name, id) }.reversed()

    /** Google has over two thousand. These are the English ones with a real name, the classic ones first. */
    fun gemini_voices(): List<Ui.Option> {
        val all = ArrayList<JSONObject>(); var next = ""
        do { val r = get("$GOOGLE/voices?type=prebuilt&pageSize=1000" + if (next.isEmpty()) "" else "&pageToken=$next", "x-goog-api-key" to Cfg.gemini_key); all += r.getJSONArray("voices").each(); next = r.optString("nextPageToken").ifEmpty { r.optString("next_page_token") } } while (next.isNotEmpty())
        return all.filter { v -> v.optString("language_code").startsWith("en") && v.optString("display_name").none(Char::isDigit) }.sortedBy { if (it.optString("accent") == "General American") 0 else 1 }
            .map { v -> Ui.Option(v.getString("id"), v.getString("display_name"), listOf(v.optString("gender"), v.optString("pitch").let { if (it.isEmpty()) "" else "$it pitch" }, v.optString("accent")).filter { it.isNotEmpty() }.joinToString(", ").lowercase()) }
    }

    fun phonic_voices() = get("https://api.phonic.ai/v1/voices?model=${Cfg.phonic_model}", "Authorization" to "Bearer ${Cfg.phonic_key}").getJSONArray("voices").each()
        .map { v -> Ui.Option(v.getString("id"), v.getString("name"), (listOf(v.optString("gender")) + (v.optJSONArray("style_tags")?.let { t -> (0 until t.length()).map(t::getString) } ?: emptyList())).joinToString(", ").lowercase()) }

    fun brain_models() = get(Cfg.brain_url.trimEnd('/') + "/models", "Authorization" to "Bearer ${Cfg.brain_key}").getJSONArray("data").each().map { Ui.Option(it.getString("id"), it.optString("name").ifEmpty { it.getString("id") }) }
}
