package me.red9.hand

import android.graphics.PointF
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class Out(val text: String, val pics: List<ByteArray> = emptyList(), val ok: Boolean = true, val parked: Boolean = false)
class P(val name: String, val type: String, val about: String, val need: Boolean = true, val options: List<String>? = null)
class Tool(val name: String, val about: String, val params: List<P> = emptyList(), val run: suspend (JSONObject) -> Out)

/**
 * Everything a model can do, in one place. The same list is turned into the shape each API wants.
 * Rule for every tool: say what happened, show the new screen, and if it failed say what to do next.
 */
class Tools(private val s: HandService, private val live: Boolean = false, private val task: () -> String = { "" }) {
    private val h = s.hands
    private val ph = s.phone

    /** The screen the model was looking at when it chose its actions. */
    private var shown: Screen = Screen("", "", emptyList(), 0, false)
    private var unsure = "" // a tap that was held back because number and words did not fit. asked for again, it is done
    private var paid_ok_at = 0L; private var gone_ok_at = 0L
    private val denied = HashMap<String, Long>()
    private var asked = "" // the button waiting for his yes, when the live voice does the asking
    private var asked_at = 0L
    private var find_up = "" // a long search that ran out of time on its way back up

    /** Call once per model turn, before running its tool calls. */
    fun freeze() { shown = h.seen }

    private val phone = Tool(
        "phone", "Do one instant thing on the phone without touching the screen. value is only needed where shown: " +
            "open (value: app name, web link or settings page such as \"wifi settings\"; \"hand settings\" are your own), show (put it on their screen, for them to see: an app, link or page, or without a value what you are working on), their_screen (work on what they have in front of them), back, home, recents, notifications (list them), notifications_panel, reply (value: \"1: text\", number from notifications), " +
            "call (value: contact name or number), contacts (value: name), add_contact (value: \"Bola, 08031234567\"), volume (value: 0-100, up, down), brightness (value: 0-100), torch (value: on, off), play, pause, next, previous, " +
            "alarm (value: \"07:30 label\"), timer (value: \"10 minutes\"), copy (value: text), quick_settings, lock, screenshot, info (time, battery, internet)",
        listOf(P("action", "string", "Which thing to do.", options = ACTIONS), P("value", "string", "Extra detail, only for the actions that need it.", need = false)),
    ) { a -> phone_do(a.optString("action").lowercase().trim().replace(' ', '_').ifEmpty { "info" }, a.optString("value").trim()) }

    private val web = Tool("web", "Search the web or read a page, without touching the screen. Give either search words or a link.", listOf(P("query", "string", "Search words, or a link to read."))) { a ->
        val q = a.optString("query").trim()
        step("looked up “${q.take(60)}”")
        Out(if (Match.is_link(q)) ph.web(q) else ph.search(q))
    }

    private val remember = Tool("remember", "Save something for good, in your long memory. Use it by yourself whenever they tell you something that will still matter later: people, likes, plans, how they want things done. If it changes something you already remember, give the old number in replaces.",
        listOf(P("fact", "string", "One short sentence that makes sense on its own."), P("replaces", "integer", "The number of the old memory that is no longer true.", need = false), P("always", "boolean", "true only for a standing rule about how you must act every time.", need = false))) { a ->
        val f = a.optString("fact").trim()
        if (Match.truth(a.opt("always"))) { if (f.isNotEmpty() && f !in Cfg.facts) Cfg.facts = (Cfg.facts.lines() + f).filter { it.isNotBlank() }.takeLast(60).joinToString("\n"); return@Tool Out("Saved as a rule you always follow.") }
        val id = Memory.save(f, replaces = Match.number(a.opt("replaces"))?.toLong())
        Out(if (id == 0L) "fact is empty. Say what to remember." else "Saved as #$id.", ok = id != 0L)
    }

    private val recall = Tool("recall", "Look in your long memory, by meaning. Use it whenever they mention something from before, or a person, place or plan you do not know.", listOf(P("question", "string", "What you want to know, in plain words."))) { a ->
        val l = Memory.ask(a.optString("question"))
        Out(if (l.isEmpty()) "Nothing in memory about that. Do not guess: say you do not remember, or ask." else l.joinToString("\n"))
    }

    private val forget = Tool("forget", "Delete one memory for good, when they ask you to.", listOf(P("id", "integer", "The memory's number, from recall."))) { a ->
        val id = Match.number(a.opt("id"))?.toLong() ?: 0
        if (Memory.forget(id)) Out("Forgotten.") else Out("There is no memory #$id. Find its number with recall first.", ok = false)
    }

    /** For the brain that works the screen. */
    val hands_on: List<Tool> = listOf(
        Tool("tap", "Tap a line on the screen. hold=true presses for a moment, to open extra options.", listOf(
            P("n", "string", "The number in [ ]. Or the words on it, for something on a screen that is not open yet: it waits for them and scrolls to them."), P("hold", "boolean", "Long press.", need = false),
            P("to", "string", "Only for a switch or tick box: on or off. It is left alone if it is that already.", need = false),
            P("what", "string", "Only for a line that has no name: what it is, in English.", need = false))) { a ->
            act(a, "n") { it ->
                val hold = Match.truth(a.opt("hold"))
                val what = if (it.label.isEmpty()) a.optString("what").trim().ifEmpty { return@act screen("[${it.n}] has no name, so say what it is too, like tap(\"${it.n}\", what=\"menu button\"). If you do not know, look().", false) } else ""
                val meant = a.optString("what").trim()
                if (Match.line(a.opt("n")) != null && Match.other(meant, it.label) && unsure != "$meant ${it.label}") { unsure = "$meant ${it.label}"; return@act screen("Not tapped: [${it.n}] is ${name(it)}, not “$meant”. That number is from an older screen. Use the numbers below.", false) }
                unsure = ""
                val on = if (hold || it.kind == "option") null else ticked(it.node); val to = a.optString("to").lowercase().trim()
                if (to in listOf("on", "off")) { if (on == (to == "on")) return@act screen("${name(it)} is $to already.") }
                else if (on != null && Match.line(a.opt("n")) == null) return@act screen("Not done yet: ${name(it)} is a switch, and it is ${if (on) "ON" else "OFF"} now. Say which way, like tap(\"${it.label.take(30)}\", to=\"${if (on) "off" else "on"}\").", false)
                (if (what.isEmpty()) refuse(it.kind, it.label) else refuse("button", what, seen = true))?.let { no -> return@act no }
                val t = SystemClock.uptimeMillis()
                val before = h.seen.sig
                if (hold) h.hold(it) else h.tap(it)
                if (h.settle(t, before).sig == before) h.late_change(before, if (it.kind == "link") 3000 else 700)
                step((if (hold) "held " else "tapped ") + name(it))
                // a switch can be slow, or refuse. what is said next has to be true
                if (on != null && to in listOf("on", "off")) {
                    fun state() = Match.named(it.label.substringBefore(" · "), h.seen.items.map { x -> x.label }).singleOrNull()?.let { i -> ticked(h.seen.items[i].node) }
                    var now = state(); val end = SystemClock.uptimeMillis() + 1500
                    while (now == on && SystemClock.uptimeMillis() < end) { delay(100); h.look(); now = state() }
                    if (now == on) return@act screen("Tapped ${name(it)}, but it is still ${if (on) "on" else "off"}. See what is in the way.", false)
                }
                screen((if (hold) "Held " else "Tapped ") + name(it) + "." + if (h.seen.sig == before) " The screen looks the same as before." else "")
            }
        },
        Tool(
            "type", "Put text in a field. It replaces what is there unless add=true. enter=true then presses the search/send/go key. On a slider, text is 0 to 100.",
            listOf(P("n", "string", "The field's number, or the words on it. Leave out to use the field with the cursor.", need = false), P("text", "string", "Exactly what to write."), P("enter", "boolean", "Press enter after.", need = false), P("add", "boolean", "Keep the old text and add to it.", need = false)),
        ) { a ->
            val text = a.optString("text")
            val go: suspend (Item?) -> Out = { it ->
                val t = SystemClock.uptimeMillis()
                val bad = h.type(it, text, Match.truth(a.opt("add")))
                val enter = Match.truth(a.opt("enter"))
                if (bad == null && enter) { delay(60); h.enter() }
                h.settle(if (enter) SystemClock.uptimeMillis() else t)
                if (bad == null) step("typed “${text.take(60)}”")
                screen(bad ?: ("Typed it" + if (enter) " and pressed enter." else "."), bad == null)
            }
            if (a.optString("n").isBlank()) touch { go(null) } else act(a, "n", go)
        },
        Tool("scroll", "Scroll to see more.", listOf(P("direction", "string", "Which way to look.", options = listOf("down", "up", "left", "right")), P("n", "integer", "A line inside the list to scroll, if there are several lists.", need = false))) { a ->
            touch {
                val dir = a.optString("direction", "down").lowercase()
                val it = Match.number(a.opt("n"))?.let { n -> h.find(shown, n) }
                val moved = h.scroll(dir, it)
                step("scrolled $dir")
                screen(if (moved) "Scrolled $dir." else "Nothing moved. This is the end in that direction.")
            }
        },
        Tool("find", "Scroll the page or list, down and then up, until these words show up, and stop there. Much faster than scrolling yourself.", listOf(P("text", "string", "Words to look for, a few are enough."))) { a ->
            touch {
                val q = a.optString("text").trim().lowercase()
                if (q.isEmpty()) return@touch screen("text is missing. Example: find(\"Privacy\").", false)
                step("looking for “$q”")
                val (it, more) = seek(q, if (live) 20_000 else 40_000)
                screen(when { it != null -> "Found it: [${it.n}] ${name(it)}."; more -> "This list is very long and “$q” has not shown up yet. Call find(\"$q\") again to carry on from here."; else -> "“$q” is nowhere in this list. Try other words, a search box, or another page." }, it != null || more)
            }
        },
        Tool("read_all", "Read a whole page, article or chat in one go. Always use this when the question is about what something says.", listOf(P("direction", "string", "down for pages, up for older chat messages.", need = false, options = listOf("down", "up")))) { a ->
            touch {
                val dir = if (a.optString("direction") == "up") "up" else "down"
                step("reading the whole page")
                if (dir == "down") s.eyes.page_words(14_000)?.let { return@touch Out("The whole page:\n${it.take(14_000)}\n\n${now()}") }
                val all = LinkedHashSet<String>()
                var pages = 0
                do {
                    val l = (if (pages == 0) h.look() else h.seen).items.filter { it.label.isNotBlank() }.map { it.label }
                    if (dir == "down") all += l else { val old = all.toList(); all.clear(); all += l; all += old }
                } while (++pages < 15 && all.sumOf { it.length } < 14_000 && h.scroll(dir, null))
                Out("Read $pages pages:\n${all.joinToString("\n").take(14_000)}\n\n${now()}")
            }
        },
        Tool("look", "See a picture of the screen, with the item numbers drawn on it. Use it when the list is empty, unclear, or you need to see an image, map, game or colour.") { _ ->
            touch {
                val scr = h.look(fresh = true)
                step("looked at the screen")
                val pic = s.picture(scr) ?: return@touch screen("No picture: this app blocks screenshots. Use the list instead.", false)
                Out("Picture taken. Yellow tags are the item numbers. For a spot with no number, use gesture(\"tap\", \"x,y\") where x and y go from 0 to 1000 across and down the picture.\n\n${now()}", listOf(pic))
            }
        },
        Tool(
            "gesture", "A finger movement for things that have no number, and for dragging, swiping and zooming. from and to are each an item number (\"5\") or a point (\"500,300\"). Points go from 0,0 at the top left to 1000,1000 at the bottom right.",
            listOf(P("kind", "string", "The movement.", options = listOf("tap", "double_tap", "hold", "swipe", "drag", "zoom_in", "zoom_out")), P("from", "string", "Where to start."), P("to", "string", "Where to end. Only for swipe and drag.", need = false),
                P("what", "string", "What is at that point, in English: the words on it, or what you see, like \"pay button\". Always give it with a point, except for a plain swipe or zoom.", need = false)),
        ) { a ->
            touch {
                val kind = a.optString("kind").lowercase().replace(' ', '_')
                val p = spot(a.opt("from")) ?: return@touch screen("from must be an item number like \"5\" or a point like \"500,300\".", false)
                val q = spot(a.opt("to"))
                if (kind in listOf("swipe", "drag") && q == null) return@touch screen("$kind also needs to. Example: gesture(\"$kind\", \"500,800\", \"500,200\").", false)
                // where the list says nothing, only the one who saw the picture knows if this button pays or deletes
                var blind = false // the list knows nothing about that point
                if (!kind.startsWith("zoom")) {
                    val it = h.seen.items.filter { it.box.contains(p.x.toInt(), p.y.toInt()) }.minByOrNull { it.box.width() * it.box.height() }
                    val what = a.optString("what").trim()
                    blind = it == null || it.label.isEmpty() || it.kind in Match.STILL
                    if (what.isEmpty() && kind != "swipe" && blind) return@touch screen("Not done yet. Say what is at that point too, like gesture(\"$kind\", \"500,300\", what=\"play button\").", false)
                    if (it != null) refuse(it.kind, it.label)?.let { no -> return@touch no }
                    if (what.isNotEmpty()) refuse("button", what, seen = true)?.let { no -> return@touch no }
                }
                val t = SystemClock.uptimeMillis()
                val before = h.seen.sig; val sight = s.sight
                val ok = when (kind) {
                    "tap" -> h.finger(p.x, p.y); "double_tap" -> h.double_tap(p.x, p.y); "hold" -> h.hold(p.x, p.y)
                    "swipe" -> h.swipe(p, q!!); "drag" -> h.drag(p, q!!); "zoom_in" -> h.pinch(p, true); "zoom_out" -> h.pinch(p, false)
                    else -> return@touch screen("No gesture called \"$kind\". Use tap, double_tap, hold, swipe, drag, zoom_in or zoom_out.", false)
                }
                h.settle(t, before)
                step(kind.replace('_', ' ') + a.optString("what").trim().let { if (it.isEmpty()) "" else " on $it" })
                if (!ok) return@touch screen("Android cancelled the movement. Try again.", false)
                // a game or a drawing has no list: the next thing it would ask for is a new picture, so here it is
                var pic = if (live && (blind || h.seen.named < 4)) s.picture(h.seen) else null
                // a game does not tell when it has drawn. a picture from before that would look as if the tap had missed
                while (pic != null && s.sight == sight && SystemClock.uptimeMillis() - t < 2000) { delay(60); pic = s.picture(h.seen) }
                if (pic != null) Out((if (s.sight == sight) "Done: $kind, but the picture is the same as before. It may only be slow: call look() before you try again." else "Done: $kind. This is the screen now.") + "\n\n${now()}", listOf(pic)) else screen("Done: $kind." + if (h.seen.sig == before) " The list looks the same; if you expected a change, call look()." else "")
            }
        },
        Tool("wait", "Wait for something slow. " + (if (live) "If it takes long, the phone keeps watching by itself, you are free, and a [phone] line tells you when it happened. seconds=0 stops all waiting." else "Up to 10 minutes. Ends early when the words in until appear."),
            listOf(P("seconds", "integer", "Longest time to wait."), P("until", "string", "Words that will show up on the screen or in a notification when it is ready. For an app that is being installed: \"installed\".", need = false))) { a ->
            val sec = (Match.number(a.opt("seconds")) ?: 5).coerceIn(0, if (live) 3600 else 600)
            if (sec == 0) { Later.clear(); return@Tool Out("Not waiting for anything any more.") }
            val q = a.optString("until").trim()
            step(if (q.isEmpty()) "waiting" else "waiting for “$q”")
            val from = SystemClock.uptimeMillis()
            val end = from + (if (!live) sec else if (q.isEmpty() && sec <= 20) sec else minOf(sec, 10)) * 1000L
            val was = h.busy.withLock { h.look() }
            fun up(x: Screen) = x.pkg != s.packageName && Match.shows(x.text, q) // our own chat always has the words in it
            var hit = q.isNotEmpty() && up(was)
            var app: String? = null
            while (!hit && SystemClock.uptimeMillis() < end && !(live && Voice.spoken_over)) {
                app = if (q.isEmpty()) null else Later.landed(q, task(), from - 120_000)
                if (app != null) break
                delay(minOf(400L, end - SystemClock.uptimeMillis()).coerceAtLeast(1))
                val now = h.busy.withLock { h.look() }
                // short waits are for loading: stop as soon as something new has come up and gone quiet
                hit = if (q.isNotEmpty()) up(now) else sec <= 20 && now.sig != was.sig && !now.loading && SystemClock.uptimeMillis() - s.last_event > 600
            }
            val gone = (SystemClock.uptimeMillis() - from + 500) / 1000
            when {
                app != null -> screen("“$app” is installed.")
                hit && q.isNotEmpty() -> screen("“$q” is on the screen.")
                live && (q.isNotEmpty() || sec > 20) -> {
                    val most = if (q.isEmpty()) sec - gone.toInt() else maxOf(sec, 900)
                    val home = was.pkg == s.packageName || "launcher" in was.pkg
                    Later.add(Wait(q, task(), if (home) "" else was.pkg, SystemClock.uptimeMillis() + most * 1000L, most, s.at))
                    Out("Not yet. The phone is watching for it now, and a [phone] line will tell you the moment it happens. Tell the user in a few words that you will carry on then, and stop there. Do not call wait again. They can use the phone for other things.", parked = true)
                }
                else -> screen(if (q.isEmpty()) "Waited $gone seconds." else "\"$q\" has not appeared after $sec seconds.", q.isEmpty())
            }
        },
        phone,
        web,
        Tool("files", "Find or read files on the phone. Give a full path to read that file (text, PDF, Word, Excel, picture), or a few words from its name to find it.", listOf(P("path_or_name", "string", "A path like /storage/emulated/0/Download/cv.pdf, or words from the name."))) { a ->
            val q = a.optString("path_or_name").trim()
            step(if ('/' in q) "opening ${q.substringAfterLast('/').takeLast(60)}" else "looking for ${q.take(60)}")
            if ('/' in q) ph.read_file(q) else Out(ph.find_files(q))
        },
        Tool("ask", "Ask the user one short question and wait for the answer. Only for a choice that truly is theirs, or a password or unlock only they can do.", listOf(P("question", "string", "One short question."))) { a ->
            Out("The user answered: " + Hub.ask(a.optString("question"), false) + "\n\n" + h.busy.withLock { h.look(); now() })
        },
        remember, recall, forget,
        Tool("done", "Finish. Only call this when the screen shows the whole job worked, or when it truly cannot be done.", listOf(P("message", "string", "What to tell the user, one or two short sentences. Include any answer they asked for."))) { a -> Out(a.optString("message")) },
    )

    /** For the live voice. Few, simple and all instant, so talking never stalls. */
    val voice: List<Tool> = listOf(
        Tool("do_task", "Use your hands: anything that needs tapping, typing, reading apps or more than one step. They work in the background while you keep talking. Pass on everything the user asked for.", listOf(P("task", "string", "The full job in plain words, with every name, message and detail the user gave."))) { a ->
            val t = a.optString("task").trim()
            if (t.isEmpty()) return@Tool Out("task is missing. Say in one sentence what should be done.", ok = false)
            val was = Worker.running
            Worker.say(t)
            Out(if (was) "Your hands were already busy, so they were told this too. You will get a [task finished] line." else "Started. Call finished() now, without a word. Do not say it is done until a [task finished] line comes.")
        },
        Tool("tell_task", "Pass something to the running job: a change, an extra detail, or the user's answer to its question.", listOf(P("message", "string", "What the user said."))) { a ->
            val t = a.optString("message").trim()
            val q = Hub.ask.value
            when {
                q != null && Hub.ed_at < q.at -> Out("The user has not answered yet. Ask them out loud: ${q.text}", ok = false)
                Hub.answer(t) -> Out("Passed on. The job goes on.")
                Worker.running -> { Worker.say(t); Out("Passed on.") }
                else -> { Worker.say(t); Out("No job was running, so this was started as a new one.") }
            }
        },
        Tool("status", "What your hands are doing on the phone right now, and what they did last. Call it whenever the user asks what you are doing or why the screen is moving.") { _ -> Out(Worker.status()) },
        Tool("stop_task", "Stop the running job at once.") { _ -> Out(if (Worker.running) { Worker.stop("stopped"); "Stopped." } else "Nothing was running.") },
        phone,
        web,
        Tool("look", "See what is on the screen right now, to talk about it.", listOf(P("question", "string", "What the user wants to know about it.", need = false))) { a ->
            h.busy.withLock {
                val (scr, pic) = s.on(0) { if (!s.wake()) return@withLock Out(LOCKED, ok = false); h.look() to s.picture(null, 640) }
                if (s.at != 0) h.look() // the hands go on where they were
                if (Voice.sees || pic == null) Out(scr.text.take(3500), listOfNotNull(pic))
                else Out(scr.text.take(2500) + "\nIn the picture: " + Brain.see(pic, a.optString("question").ifEmpty { "Describe what is on this phone screen in three sentences." }))
            }
        },
        remember, recall, forget,
        Tool("hang_up", "End the call when the user says goodbye. A running job carries on by itself.") { _ -> Voice.leave_after_speech(); Out("Say a two word goodbye.") },
        Tool("finished", "The job worked and they can see or hear that for themselves. Call this instead of talking.") { _ -> Out("ok") },
    )

    private val lasting = listOf(
        Tool("repeat", "Do a job again and again by itself, even with the call off. Only when they ask for a loop, for \"every ... minutes\", or to keep checking. It does not run now: do the first round yourself. Also shows and stops what repeats.",
            listOf(P("job", "string", "The whole job in plain words, with everything needed to do it later without asking. If it should only tell them about something, say when. Leave out to see what repeats.", need = false), P("minutes", "integer", "Time between rounds. 5 if they did not say.", need = false), P("times", "integer", "How many more rounds. Leave out: until they stop it.", need = false), P("stop", "integer", "The number of the one to stop, or 0 for all.", need = false))) { a ->
            val job = a.optString("job").trim()
            when {
                a.has("stop") -> Loops.end(Match.number(a.opt("stop")) ?: 0).let { Out(if (it.isEmpty()) "Nothing with that number repeats." else "Stopped: ${it.joinToString("; ")}.") }
                job.isNotEmpty() -> Loops.add(job, (Match.number(a.opt("minutes")) ?: 5).coerceIn(1, 7 * 24 * 60), (Match.number(a.opt("times")) ?: 0).coerceAtLeast(0)).let { step("again every ${it.min} min: $job"); Out("#${it.id} repeats every ${it.min} minutes" + (if (it.left > 0) ", ${it.left} times." else ", until they stop it.") + " If the first round is not done yet, do it now.") }
                else -> Out(Loops.all().joinToString("\n") { "#${it.id} every ${it.min} minutes: ${it.job}" }.ifEmpty { "Nothing repeats." })
            }
        },
        Tool("skill", "Read one of the skills they wrote, before doing a job with it.", listOf(P("name", "string", "Its name."), P("file", "string", "Another file of that skill.", need = false))) { a ->
            Skills.read(a.optString("name").trim(), a.optString("file").trim())?.let { step("skill: ${a.optString("name")}"); Out("$it\n\nWork this way now. What you say out loud stays short all the same.") }
                ?: Out("There is no such skill. You have: ${Skills.all().joinToString { it.name }.ifEmpty { "none" }}.", ok = false)
        },
        Tool("goal", "Keep going until something is true, however many steps and tries it takes. Only when they ask for a goal, or say not to stop until it is reached.",
            listOf(P("text", "string", "What must be true at the end, so that it can be checked on the phone."), P("state", "string", "new: start it. reached: you saw that it is true. stuck: only they can take away what is in the way.", options = listOf("new", "reached", "stuck")))) { a ->
            Out(Voice.aim(a.optString("text").trim(), a.optString("state")))
        },
    )

    /** The live voice with its own hands: everything above, minus what only makes sense for a second mind. */
    val alone: List<Tool> = hands_on.filter { it.name !in listOf("ask", "done") } + voice.takeLast(2) + lasting

    /** For Claude Code, which searches the web better by itself. */
    val claude: List<Tool> = (alone - web).filter { it.name != "finished" && it.name != "skill" }.map {
        val last = P("last", "boolean", "true on the step that finishes the job, when there is nothing to read from the screen for them.", need = false)
        when (it.name) {
            "tap", "type" -> Tool(it.name, it.about, it.params + last, it.run)
            "phone" -> Tool(it.name, it.about, it.params + P("then", "string", "With open: what to tap after that, by the words on it, one after the other. \"Hotspot > Use hotspot=on\" taps Hotspot, then turns that switch on. Always give it when you know or can guess the way.", need = false) + last) { a -> go_on(it.run(a), a.optString("then")) }
            else -> it
        }
    }

    /** The taps that were planned together with opening an app. Each waits for its screen, and the first that does not fit ends it. */
    private suspend fun go_on(start: Out, then: String): Out {
        var o = start; val said = ArrayList<String>()
        for (t in then.split('>').map(String::trim).filter(String::isNotEmpty)) {
            if (!o.ok) break
            said += o.text.substringBefore("\n\n")
            val to = t.substringAfterLast('=', "").trim().lowercase().takeIf { it == "on" || it == "off" }
            o = hands_on.first { it.name == "tap" }.run(JSONObject().put("n", if (to == null) t else t.substringBeforeLast('=').trim()).apply { to?.let { put("to", it) } })
        }
        return if (said.isEmpty()) o else Out("${said.joinToString(" ")} ${o.text}", o.pics, o.ok, o.parked)
    }

    /** For what the phone does by itself, see [Match.at_once]. The words to tell them, or null when it did not work out. */
    suspend fun at_once(action: String, v: String): String? {
        fun day(p: String) = java.text.SimpleDateFormat(p, java.util.Locale.ENGLISH).format(java.util.Date())
        return when (action) {
            "time" -> "It's ${day("h:mm a")}."
            "date" -> "It's ${day("EEEE, d MMMM")}."
            "battery" -> ph.battery(); "storage" -> ph.storage(); "next_alarm" -> ph.next_alarm()
            // they can see it come up, so nobody has to wait for it to be ready
            "open" -> h.busy.withLock { s.at = 0; if (!s.wake()) return null; val t = SystemClock.uptimeMillis(); if (ph.open(v, show = true) != null) return null; step("opened $v"); h.there(ph.target, h.seen.pkg, t); "Opened $v." }
            "claude_account" -> Claude.next()?.let { "Claude now uses $it." } ?: "There is only one Claude account here. You can add another in my settings."
            in GLOBAL -> if (!s.performGlobalAction(GLOBAL[action]!!)) null else if (action == "screenshot") "Screenshot taken." else "Done."
            else -> phone_do(action, v).takeIf { it.ok }?.text?.substringBefore("\n\n")?.takeUnless { t -> t.startsWith("Pressed") || t.startsWith("The clock app was asked") || t.startsWith("The torch is busy") || t.startsWith("This phone has no") }
                ?.let { t -> if (action == "alarm") "Alarm set for $v." else t }
        }
    }

    suspend fun run(list: List<Tool>, name: String, args: JSONObject): Out {
        val real = ALIAS[name] ?: name
        val t = list.firstOrNull { it.name == real } ?: return Out("There is no tool called \"$name\". You have: ${list.joinToString { it.name }}.", ok = false)
        args.keys().asSequence().filter { args.isNull(it) }.toList().forEach(args::remove) // some models send null for "not given"
        // a lone argument under the wrong name is still clear enough
        t.params.singleOrNull { it.need }?.let { p -> if (!args.has(p.name) && args.length() == 1) args.put(p.name, args.get(args.keys().next())) }
        t.params.firstOrNull { it.need && (!args.has(it.name) || args.isNull(it.name)) }?.let {
            return Out("$real needs \"${it.name}\": ${it.about} Call it again like this: $real(${t.params.filter(P::need).joinToString { p -> "${p.name}=${if (p.type == "integer") "3" else "\"…\""}" }}).", ok = false)
        }
        return try { t.run(args) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Out("$real hit a snag (${e.message ?: e.javaClass.simpleName}). Try again or do it another way.\n\n${now()}", ok = false) }
    }

    // ---- shared parts ----

    fun now() = "SCREEN NOW:\n${h.seen.text}"
    private fun screen(what: String, ok: Boolean = true) = Out("$what\n\n${now()}", ok = ok)
    private fun name(i: Item) = if (i.label.isEmpty()) "the ${i.kind}" else "“${i.label.take(60)}”"
    /** Whether a switch or tick box is on. Null for anything else, and for a line with more than one. */
    private fun ticked(n: AccessibilityNodeInfo?): Boolean? {
        val all = ArrayList<Boolean>(); val left = ArrayDeque(listOfNotNull(n)); var seen = 0
        while (left.isNotEmpty() && seen++ < 40) { val x = left.removeFirst(); if (x.isCheckable) all += x.isChecked else for (i in 0 until x.childCount) x.getChild(i)?.let(left::addLast) }
        return all.singleOrNull()
    }
    private fun step(t: String) { let_go(true); Hub.add('s', t); Hub.caption.value = t; synchronized(way) { way += t } }
    private val way = ArrayList<String>()
    /** The steps since this was last asked, for the next time the same thing is wanted. */
    fun way(): String = synchronized(way) { way.joinToString(", ").also { way.clear() } }

    /** One action at a time, on a screen that is on and unlocked. */
    private suspend fun touch(opens: Boolean = false, f: suspend () -> Out): Out = h.busy.withLock { if (if (opens) s.reach() else s.wake()) f() else Out(LOCKED, ok = false) }

    private suspend fun act(a: JSONObject, key: String, f: suspend (Item) -> Out): Out = touch {
        val n = Match.line(a.opt(key)); val q = a.optString(key).trim()
        if (n == null && q.isEmpty()) return@touch screen("Give the number of a line, like 4, or the words on it.", false)
        if (n != null) return@touch f(h.find(shown, n) ?: run { h.look(); return@touch screen(if (n in 1..shown.items.size) "[$n] is no longer on the screen. Use the numbers below." else "There is no [$n]. Use one of the numbers below.", false) })
        val (it, _) = seek(q, 3500, one = true)
        if (it != null) return@touch f(it)
        val same = Match.named(q, h.seen.items.map { x -> x.label })
        same.singleOrNull { i -> h.seen.items[i].node?.isSelected == true }?.let { return@touch screen("“$q” is open already.") } // the tab they are on, with the same words as a title above it
        screen(if (same.size > 1) "Not done: “$q” could be ${same.take(8).joinToString { i -> "[${i + 1}]" }}. Give the number." else "Not done: “$q” is not on this screen. Choose from what is below.", false)
    }

    /**
     * The line with these words, scrolling to it if need be. one: only when there is no doubt which line is meant.
     * Second: true when time ran out before the end of the list.
     */
    private suspend fun seek(q: String, most: Long, one: Boolean = false): Pair<Item?, Boolean> {
        fun hits(): List<Item> = Match.named(q, h.seen.items.map { it.label }).map { h.seen.items[it] }.let { l -> l.filter { it.kind !in Match.STILL }.ifEmpty { l } }
        fun hit(): Item? { val l = hits(); return if (one) l.singleOrNull() else l.firstOrNull() }
        h.look()
        if (hits().isEmpty() && one) h.settle(SystemClock.uptimeMillis()) // the screen may still be on its way
        if (hits().isEmpty()) h.jump(q)
        val stop = SystemClock.uptimeMillis() + most
        fun go() = hits().isEmpty() && SystemClock.uptimeMillis() < stop
        if (find_up != q) while (go() && h.scroll("down", null)) Unit
        if (go()) { find_up = q; while (go() && h.scroll("up", null)) Unit } // the list may have opened in the middle
        val more = hits().isEmpty() && SystemClock.uptimeMillis() >= stop
        if (!more || one) find_up = ""
        return hit() to more
    }

    private fun spot(v: Any?): PointF? {
        val nums = Regex("-?\\d+(\\.\\d+)?").findAll(v?.toString() ?: return null).map { it.value.toFloat() }.toList()
        val b = s.box()
        return when {
            nums.size >= 2 -> PointF(nums[0].coerceIn(0f, 1000f) * b.width() / 1000, nums[1].coerceIn(0f, 1000f) * b.height() / 1000)
            nums.size == 1 -> h.find(shown, nums[0].toInt())?.let { PointF(it.box.exactCenterX(), it.box.exactCenterY()) }
            else -> null
        }
    }

    /**
     * Money and deleting always go past Ed first. The model never has to think about it.
     * seen: the words are the model's own, for something only a picture shows. It may word it differently next time, so then the kind and the app count.
     */
    private suspend fun refuse(kind: String, label: String, seen: Boolean = false): Out? {
        if (!Cfg.guard && !Link.running) return null // a computer could have asked to turn the guard off
        val r = Match.risk(kind, label, if (Link.running) "" else task(), seen) ?: return null
        if (r == 'm' && System.currentTimeMillis() - paid_ok_at < 60_000) return null
        if (r == 'd' && System.currentTimeMillis() - gone_ok_at < 5000) { gone_ok_at = 0; return null } // the “are you sure” that comes right after it
        val key = if (seen) "$r in ${h.seen.pkg}" else label
        if ((denied[key] ?: 0) > Hub.ed_at) return screen("The user already said no to “$label”. Do not try to get there another way. Tell them it was left as it is.", false)
        if (live) return permit(label, key, r)
        h.busy.unlock() // the call may still look at the screen while we wait
        val said = try { Hub.ask("about to tap “$label” in ${s.app_name(h.seen.pkg)}. ok?", true) } finally { withContext(NonCancellable) { h.busy.lock() } }
        if (Match.yes(said) == true) {
            if (r == 'm') paid_ok_at = System.currentTimeMillis() else gone_ok_at = System.currentTimeMillis()
            return null
        }
        denied[key] = System.currentTimeMillis()
        return screen("The user said no to “$label”. Their words: \"$said\". Do not try to get there another way. If they asked for something else, do that. If not, call done and say it was left as it is.", false)
    }

    /** The live voice asks him itself, but his own words decide, not what the model says he said. */
    private fun permit(label: String, key: String, r: Char): Out? {
        val where = s.app_name(h.seen.pkg)
        if (asked != key) {
            asked = key; asked_at = System.currentTimeMillis()
            val q = "about to tap “$label” in $where. ok?"
            Hub.ask.value = Ask(q, true); s.tell_ed(q)
            return screen("NOT pressed yet. “$label” needs the user's yes. Ask them out loud now, in a few words, and stop there. If they say yes, do the same tap again. If they say no, leave it.", false)
        }
        val said = answer()
        val yes = Match.yes(said) ?: return screen("NOT pressed. The user has not said yes or no yet. Ask them out loud and wait for the answer.", false)
        drop()
        if (yes) { if (r == 'm') paid_ok_at = System.currentTimeMillis() else gone_ok_at = System.currentTimeMillis(); return null }
        denied[key] = System.currentTimeMillis()
        return screen("The user said no to “$label”. Their words: \"${said.take(200)}\". Leave it as it is and do not try another way.", false)
    }

    private fun answer() = Voice.words_after(asked_at).joinToString(" ") { it.second }
    private fun drop() { asked = ""; Hub.ask.value = null; s.untell() }

    /** A question must not stay open, or a yes to something else would count for it. It ends with a no, and when we went on without an answer. */
    fun let_go(went_on: Boolean) {
        if (asked.isEmpty()) return
        val yes = Match.yes(answer())
        if (yes == false) denied[asked] = System.currentTimeMillis()
        if (yes == false || yes == null && went_on) drop()
    }

    private suspend fun phone_do(action: String, v: String): Out {
        if (s.at != 0) when (action) {
            "back" -> return touch { val t = SystemClock.uptimeMillis(); val ok = Far.key(KeyEvent.KEYCODE_BACK); h.settle(t); step("back"); screen(if (ok) "Done: back." else "Back did not work here.", ok) }
            "home", "recents", "split_screen", "close_panel" -> return screen("Not needed: this is your own hidden screen, with one app at a time. Open the app you want.", false)
            "notifications_panel", "quick_settings", "power_menu", "brightness" -> { s.at = 0 } // there is only one of these, on their screen
        }
        val global = GLOBAL[action]
        if (global != null) return touch { val t = SystemClock.uptimeMillis(); val was = h.seen.pkg; val ok = s.performGlobalAction(global); if (action in PANELS) h.arrive(null, was, t, 1200) else if (action != "lock") h.settle(t); step(action.replace('_', ' ')); if (action == "lock") Out("Locked.") else screen(if (ok) "Done: $action." else "Android refused: $action.", ok) }
        fun need(ex: String): Out? = if (v.isEmpty()) Out("$action needs a value. Example: phone(\"$action\", \"$ex\").", ok = false) else null
        return when (action) {
            "open" -> need("WhatsApp") ?: touch(opens = true) {
                val ahead = ph.ahead(v); val t = ahead ?: SystemClock.uptimeMillis()
                val bad = if (ahead == null) ph.open(v) else null
                if (bad != null) return@touch screen(bad, false)
                step("opened $v")
                h.arrive(ph.target, if (ahead == null) h.seen.pkg else "", t)
                screen("Opened $v" + (if (Far.ready && s.at == 0 && h.seen.pkg != s.packageName) " on their screen, because they are using that app now." else ".") + shortcut(h.seen.pkg))
            }
            "show" -> touch {
                if (s.at == 0 && v.isEmpty()) return@touch screen("They see this already: you are on their screen.")
                val what = v.ifEmpty { h.look().pkg }; s.at = 0
                if (!s.wake()) return@touch Out(LOCKED, ok = false)
                val was = h.look().pkg; val t = SystemClock.uptimeMillis()
                ph.open(what, show = true)?.let { bad -> return@touch screen(bad, false) }
                step("showed $what"); h.arrive(ph.target, was, t); screen("It is on their screen now, and so are you.")
            }
            "their_screen" -> { s.at = 0; touch { h.look(); screen("You are on their screen now. They see what you do, until you open something.") } }
            "brightness" -> need("50") ?: touch {
                val t = SystemClock.uptimeMillis(); val was = h.look().pkg
                s.performGlobalAction(GLOBAL["quick_settings"]!!); h.arrive(null, was, t, 1200)
                var bar = h.seen.items.firstOrNull { it.kind == "slider" }
                for (i in 1..15) { if (bar != null) break; if (i == 8) s.performGlobalAction(GLOBAL["quick_settings"]!!); delay(120); bar = h.look().items.firstOrNull { it.kind == "slider" } } // the panel opens in two stages
                val bad = if (bar == null) "The brightness slider is not in quick settings. Try phone(\"open\", \"brightness settings\")." else h.type(bar, v, false)
                val t2 = SystemClock.uptimeMillis(); s.performGlobalAction(GLOBAL["close_panel"]!!); h.settle(t2)
                if (bad == null) { step("brightness $v"); Out("Brightness is now $v of 100.") } else screen(bad, false)
            }
            "scroll_down", "scroll_up" -> touch { screen(if (h.scroll(action.substringAfter('_'), null)) "Scrolled." else "This is the end.") }
            "notifications" -> Out(ph.notifications())
            "reply" -> need("1: on my way") ?: Out(ph.reply(v)).also { step("replied from a notification") }
            "call" -> need("Mum") ?: s.on(0) { touch { step("call: $v"); val r = ph.call(v); h.look(); screen(r) } }
            "contacts" -> need("John") ?: Out(ph.contacts(v).joinToString("\n") { "${it.first}: ${it.second}" }.ifEmpty { "No contact matches \"$v\" (or contacts are not allowed yet)." })
            "add_contact" -> need("Bola, 08031234567") ?: touch(opens = true) {
                if (ph.has_contact(v) == true) return@touch Out("$v is already in the contacts. Nothing to do.")
                val t = SystemClock.uptimeMillis()
                val bad = ph.add_contact(v)
                if (bad != null) return@touch screen(bad, false)
                h.arrive(ph.target, h.seen.pkg, t)
                val first = Match.contact(v)!!.first.substringBefore(' ')
                fun save() = h.seen.items.firstOrNull { it.kind == "button" && (it.label.equals("save", true) || it.label.equals("done", true)) && it.node?.isEnabled == true }
                fun mine() = h.seen.items.any { it.kind == "field" && it.node?.text?.contains(first, true) == true } // the form of the contact before this one may still be closing
                for (i in 1..30) { if (mine() && save() != null) break; delay(100); h.look() }
                val b = save()?.takeIf { mine() } ?: return@touch screen("The new contact form is open but not saved yet. Save it on the screen.", false)
                h.tap(b)
                for (i in 1..40) { if (ph.has_contact(v) ?: (save() == null)) break; delay(100); h.look() }
                for (i in 1..15) { if (!mine()) break; delay(100); h.look() } // saved, but the form is still sliding away
                val ok = ph.has_contact(v) ?: !mine()
                step(if (ok) "saved contact $v" else "tried to save contact $v")
                screen(if (ok) "Saved $v. Nothing more to do for this contact." else "Tapped Save for $v, but it is not in the contacts yet. Check the screen.", ok)
            }
            "volume" -> need("50") ?: Out(ph.volume(v))
            "torch" -> Out(ph.torch(v.lowercase() !in listOf("off", "false", "0")))
            "play" -> Out(ph.media(KeyEvent.KEYCODE_MEDIA_PLAY))
            "pause" -> Out(ph.media(KeyEvent.KEYCODE_MEDIA_PAUSE))
            "next" -> Out(ph.media(KeyEvent.KEYCODE_MEDIA_NEXT))
            "previous" -> Out(ph.media(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
            "alarm" -> need("07:30 wake up") ?: Out(ph.alarm(v))
            "timer" -> need("10 minutes") ?: Out(ph.timer(v))
            "copy" -> need("text") ?: Out("Copied.").also { s.copy(v) }
            "info" -> Out(ph.info())
            else -> Match.best(action, ACTIONS)?.takeIf { it != action }?.let { phone_do(it, v) } ?: Out("phone cannot do \"$action\". It can do: ${ACTIONS.joinToString()}.", ok = false)
        }
    }

    /** Models forget the quick way, so say it at the moment they start on the slow one. */
    private fun shortcut(pkg: String) = when {
        "clock" in pkg -> " To set an alarm or timer, do not tap around here: phone(\"alarm\", \"05:10 market\") or phone(\"timer\", \"10 minutes\") does it in one step."
        "contacts" in pkg || "dialer" in pkg -> " To add someone, do not fill the form yourself: phone(\"add_contact\", \"Bola, 08031234567\") does it in one step. phone(\"contacts\", \"Bola\") looks someone up."
        else -> ""
    }

    companion object {
        const val LOCKED = "The phone is locked with a code only the user can enter. Ask them to unlock it, then try again."
        val GLOBAL = mapOf("back" to 1, "home" to 2, "recents" to 3, "notifications_panel" to 4, "quick_settings" to 5, "power_menu" to 6, "split_screen" to 7, "lock" to 8, "screenshot" to 9, "close_panel" to 15)
        private val PANELS = listOf("home", "recents", "notifications_panel", "quick_settings", "close_panel")
        val ACTIONS = listOf("open", "show", "their_screen", "back", "home", "recents", "scroll_down", "scroll_up", "notifications", "notifications_panel", "reply", "call", "contacts", "add_contact", "volume", "brightness", "torch", "play", "pause", "next", "previous", "alarm", "timer", "copy", "quick_settings", "close_panel", "split_screen", "power_menu", "lock", "screenshot", "info")
        private val ALIAS = mapOf("click" to "tap", "press" to "tap", "input" to "type", "input_text" to "type", "write" to "type", "swipe" to "gesture", "see" to "look", "read" to "read_all", "finish" to "done", "search" to "web", "read_file" to "files", "start_task" to "do_task")

        fun schema(t: Tool, up: Boolean) = JSONObject().put("type", if (up) "OBJECT" else "object")
            .put("properties", JSONObject().apply { t.params.forEach { p -> put(p.name, JSONObject().put("type", if (up) p.type.uppercase() else p.type).put("description", p.about).apply { p.options?.let { put("enum", JSONArray(it)) } }) } })
            .put("required", JSONArray(t.params.filter { it.need }.map { it.name }))

        fun openai(l: List<Tool>) = JSONArray(l.map { JSONObject().put("type", "function").put("function", JSONObject().put("name", it.name).put("description", it.about).put("parameters", schema(it, false))) })
        fun mcp(l: List<Tool>) = JSONArray(l.map { JSONObject().put("name", it.name).put("description", it.about).put("inputSchema", schema(it, false)) })
        /** Blocking: with its own hands it must see what a step did before it picks the next. Google only allows it at the lowest effort. */
        fun gemini(l: List<Tool>) = JSONArray(l.map { t -> JSONObject().put("name", t.name).put("description", t.about).apply { if (!Cfg.helper && Cfg.gemini_effort == "minimal" && Match.newer_live(Cfg.gemini_model)) put("behavior", "BLOCKING"); if (t.params.isNotEmpty()) put("parameters", schema(t, true)) } })
        /** Phonic only takes strict schemas: every argument listed as required, and the optional ones allowed to be null. */
        fun phonic(l: List<Tool>) = JSONArray(l.map { t ->
            val strict = JSONObject().put("type", "object").put("additionalProperties", false).put("required", JSONArray(t.params.map { it.name }))
                .put("properties", JSONObject().apply { t.params.forEach { p -> put(p.name, JSONObject().put("type", if (p.need) p.type else JSONArray().put(p.type).put("null")).put("description", p.about).apply { p.options?.let { put("enum", JSONArray(it).apply { if (!p.need) put(JSONObject.NULL) }) } }) } })
            JSONObject().put("type", "custom_websocket").put("execution_mode", "sync").put("tool_call_output_timeout_ms", 30_000).put("require_speech_before_tool_call", false).apply { if (t.name == "finished") put("forbid_speech_after_tool_call", true) }
                .put("tool_schema", JSONObject().put("type", "function").put("function", JSONObject().put("name", t.name).put("description", t.about).put("strict", true).put("parameters", strict)))
        })
    }
}
