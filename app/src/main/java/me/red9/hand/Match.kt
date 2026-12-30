package me.red9.hand

/** Small pure helpers that forgive sloppy input. All of these are unit tested. */
object Match {
    fun is_link(w: String) = !w.contains(' ') && (Regex("^[a-z][a-z0-9+.\\-]*:(//)?\\S+", RegexOption.IGNORE_CASE).matches(w) || Regex("^[\\w\\-]+(\\.[\\w\\-]+)*\\.(com|org|net|io|ai|me|dev|app|co|ng|gov|edu|tv|info|xyz|uk|us|gg|be|ly)(/\\S*)?$", RegexOption.IGNORE_CASE).matches(w))

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun score(q: String, name: String): Int {
        val a = norm(q); val b = norm(name)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 100
        if (b.startsWith(a) || a.startsWith(b) && b.length > 2) return 85 - kotlin.math.abs(a.length - b.length).coerceAtMost(20)
        if (name.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).any { it.isNotEmpty() && it == a }) return 80
        if (b.contains(a) && a.length > 2 || a.contains(b) && b.length > 3) return 65
        val d = distance(a, b)
        val limit = maxOf(a.length, b.length)
        return if (d <= limit / 4) 70 - d * 5 else (40 * (limit - d)) / limit
    }

    /** The app meant by a spoken name, or null when nothing is close enough. */
    fun best(q: String, names: List<String>): String? {
        val q2 = q.replace(Regex("\\b(the|my|app|application)\\b", RegexOption.IGNORE_CASE), "").trim().ifEmpty { q }
        return names.maxByOrNull { score(q2, it) }?.takeIf { score(q2, it) >= 55 }
    }

    fun near(q: String, names: List<String>, n: Int) = names.sortedByDescending { score(q, it) }.take(n)

    private fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    fun clock(v: String): Triple<Int, Int, String>? {
        val m = Regex("(\\d{1,2})(?:[:.](\\d{2}))?(?:\\s*([ap])\\.?\\s?m(?![a-z])\\.?)?", RegexOption.IGNORE_CASE).find(v) ?: return null
        var h = m.groupValues[1].toInt(); val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        val ap = m.groupValues[3].lowercase()
        if (ap == "p" && h < 12) h += 12
        if (ap == "a" && h == 12) h = 0
        if (h > 23 || min > 59) return null
        return Triple(h, min, (v.removeRange(m.range)).trim(' ', ',', '-', ':'))
    }

    /** NAME=value lines. A lone gemini key is known by its shape. */
    fun keys(t: String): Map<String, String> {
        val got = Regex("(?m)^\\s*([A-Za-z_]+)\\s*[=:]\\s*(\\S.*?)\\s*$").findAll(t).associate { it.groupValues[1].uppercase() to it.groupValues[2].trim('"', '\'') }.filterKeys { it.endsWith("_KEY") || it.startsWith("BRAIN_") || it == "OWNER" }
        val lone = t.trim()
        return if (got.isEmpty() && Regex("(AIza|AQ\\.)[\\w.-]{20,}").matches(lone)) mapOf("GEMINI_KEY" to lone) else got
    }

    /** "Bola, 0803 123 4567" or "Bola 0803..." -> name and number. */
    fun contact(v: String): Pair<String, String>? {
        val n = Regex("\\+?\\d[\\d ()-]{2,}").findAll(v).lastOrNull() ?: return null
        val name = v.removeRange(n.range).trim(' ', ',', ':', ';', '-', '"')
        return if (name.isEmpty()) null else name to n.value.trim()
    }

    fun seconds(v: String): Int? {
        fun of(n: String, unit: Int) = n.toDouble() * unit
        val t = Regex("(\\d+(?:\\.\\d+)?)\\s*(h|hrs?|hours?|m|mins?|minutes?|s|secs?|seconds?)(?![a-z])", RegexOption.IGNORE_CASE).findAll(v)
            .sumOf { of(it.groupValues[1], when (it.groupValues[2].lowercase()[0]) { 'h' -> 3600; 's' -> 1; else -> 60 }) }
            .let { if (it > 0) it else of(Regex("\\d+(?:\\.\\d+)?").find(v)?.value ?: "0", 60) } // a bare number means minutes
        return t.toInt().takeIf { it in 1..86_400 }
    }

    fun plain(html: String): String = html
        .replace(Regex("(?is)<(script|style|noscript|svg|head)\\b.*?</\\1>"), " ")
        .replace(Regex("(?i)<(br|/p|/div|/li|/tr|/h\\d)[^>]*>"), "\n").replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace(Regex("&#x27;|&#39;|&apos;"), "'")
        .replace(Regex("[ \\t\\u00a0]+"), " ").replace(Regex("\\s*\\n\\s*"), "\n").trim()

    private val MONEY = Regex("\\b(pay|pay now|send money|transfer|withdraw|buy|buy now|purchase|place order|order now|check ?out|subscribe|donate|place bet|top ?up|confirm (payment|transfer|order|purchase))\\b", RegexOption.IGNORE_CASE)
    /** Kinds that do nothing when tapped. */
    val STILL = listOf("text", "heading", "image", "row")

    /** Shops write only the price on the button that pays. */
    private val PRICE = Regex("(from|only|for|get)?\\s*([$€£₦¥₹]\\s*\\d[\\d.,]*|\\d[\\d.,]*\\s*([$€£₦¥₹]|usd|eur|gbp|ngn|naira|dollars?))\\s*(/.*)?", RegexOption.IGNORE_CASE)
    private val GONE = Regex("\\b(delete|erase|uninstall|remove|wipe|reset|clear (all|data|storage|history)|log ?out|sign ?out|deactivate|close account|move\\b.{0,20} to (the )?(trash|bin)|empty (the )?(recycle )?(trash|bin))\\b", RegexOption.IGNORE_CASE)

    /**
     * Should Ed be asked before this tap? 'm' money, 'd' losing something, null for no.
     * Deleting is fine without asking when his own words already told us to.
     * seen: not the words on it, but how someone who saw a picture of it describes it.
     */
    fun risk(kind: String, label: String, task: String, seen: Boolean = false): Char? {
        if (kind in STILL || kind == "field" || label.length > 60 && !seen) return null
        if (MONEY.containsMatchIn(label) || kind != "item" && PRICE.matches(label.trim()) || seen && PRICE.containsMatchIn(label) && "button" in label.lowercase()) return 'm'
        if (GONE.containsMatchIn(label) && !Regex("\\b(delet|eras|uninstall|remov|wip|reset|clear|log ?out|sign ?out|deactivat|clos|unsubscrib|clean|get rid|trash|bin\\b|throw|empty)", RegexOption.IGNORE_CASE).containsMatchIn(task)) return 'd'
        return null
    }

    /** Did he agree? Null when it is neither a yes nor a no. He says "okay" while thinking, so alone in a long sentence it does not count. */
    fun yes(t: String): Boolean? {
        val w = t.lowercase().replace('’', '\'')
        fun has(r: String) = Regex("\\b($r)\\b").containsMatchIn(w)
        return when {
            has("no|nope|nah|not|don't|dont|do not|stop|wait|cancel|never|leave it|hold on") -> false
            has("yes|yea|yeah|yep|yup|go ahead|do it|confirm|confirmed|approve|approved|please do|proceed|delete it|pay it|remove it") -> true
            has("y|ok|okay|sure|alright|go on|go|correct|fine") && w.trim().split(Regex("\\s+")).size <= 4 -> true
            else -> null
        }
    }

    /** Nothing but "stop": whatever is going on ends at once, without waiting for anyone to think about it. */
    fun halt(t: String) = WORD.findAll(t.lowercase()).map { it.value }.toList().let { w -> w.any(STOP::contains) && w.all { it in STOP || it in AROUND } }
    private val STOP = setOf("stop", "wait", "cancel", "hold", "hang", "quit", "no", "nevermind", "mind", "pause", "enough")
    private val AROUND = "please now ok okay hey hand just it that this there all of everything never on oh uh um so then actually don't don t doing".split(' ').toSet()

    /** Our own voice, back in through the microphone: these words, in this order, are in what we said. One in four may be misheard. */
    fun echo(words: String, said: String): Boolean {
        val w = WORD.findAll(words.lowercase()).map { it.value }.toList(); val s = WORD.findAll(said.lowercase()).map { it.value }.toList()
        return w.isNotEmpty() && (0..s.size - w.size).any { i -> w.indices.count { w[it] == s[i + it] } * 4 >= w.size * 3 }
    }

    /** Where the first whole sentence ends, 0 when there is none yet. Very short ones wait for more, so "Dr. " is not read as one. */
    fun sentence_end(t: CharSequence): Int = Regex("[.!?…][\"')”’]*\\s+|\\n+").findAll(t).firstOrNull { it.range.last >= 15 || '\n' in it.value }?.let { it.range.last + 1 } ?: 0

    /** Written marks that sound wrong when read out. */
    fun spoken(t: String) = t.replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1").replace(Regex("(?m)^\\s*(#+|[-*•]|\\d+\\.)\\s+"), "").replace(Regex("\\*+|`+|__"), "").replace(Regex("\\s+"), " ").trim()

    /** How many ms of silence end their turn, for a voice that wants a number and not Phonic's word for it. */
    fun patience(w: String) = when (w) { "eager" -> 400; "relaxed" -> 1200; "measured" -> 1500; "patient" -> 2000; "very_patient" -> 3000; else -> 900 }

    /** gemini-3.8-live and up know "behavior"; older ones refuse the call when they see it. */
    fun newer_live(model: String) = (Regex("gemini-(\\d+(?:\\.\\d+)?)-live").find(model)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) >= 3.8

    /** It promised another step ("let me…") instead of saying how it went. */
    fun midway(t: String) = Regex("\\b(let me(?! know)|let's|i'll|i will|now i|one sec|one moment|hold on|hang on|going to|gonna|next|checking|looking)\\b[^.!?]*[.!?…]*\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(t.trim().takeLast(160))

    /** It says what it is about to tap, but the line with that number is something else: a number from an older screen. */
    fun other(what: String, label: String): Boolean {
        fun words(t: String) = WORD.findAll(t.lowercase()).map { it.value }.filter { it.length > 1 && it !in PLAIN }.toList()
        val w = words(what); val l = words(label)
        return w.isNotEmpty() && l.isNotEmpty() && w.none { a -> l.any { b -> a.startsWith(b.take(4)) && b.startsWith(a.take(4)) } }
    }
    private val PLAIN = "the an to of in on at for and or button icon key link tab menu item row field option box list first second next more".split(' ').toSet()

    /** Are these words on the screen, as whole words and not on a button that is still greyed out? */
    fun shows(screen: String, words: String): Boolean {
        val r = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(words.trim().trim('"')) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        return screen.lines().any { "greyed out" !in it && r.containsMatchIn(it) }
    }

    private val INSTALL = Regex("\\b(install\\w*|download\\w*|play store|open|ready|finish\\w*|complete\\w*|done)\\b", RegexOption.IGNORE_CASE)

    /** Which of these waits (words, job) an app landing on the phone ends. One that names the app wins over one that only says "installed". */
    fun waits_for(app: String, update: Boolean, waits: List<Pair<String, String>>): List<Int> {
        fun named(t: String) = norm(app).let { it.length > 1 && it in norm(t) }
        val mine = waits.indices.filter { named(waits[it].first) }.ifEmpty { waits.indices.filter { INSTALL.containsMatchIn(waits[it].first) && named(waits[it].second) } }
        return mine.ifEmpty { if (update) emptyList() else waits.indices.filter { INSTALL.containsMatchIn(waits[it].first) && Regex("install|download|play store", RegexOption.IGNORE_CASE).containsMatchIn(waits[it].first + waits[it].second) } }
    }

    /** "go on", "ok continue": these words only make sense together with the job before them. */
    fun go_on(t: String) = Regex("(?:\\W*(?:ok|okay|yes|yeah|please|now|so|and|then|just|it|go on|go ahead|go|continue|carry on|keep going|proceed|resume|finish|do it|next))+\\W*", RegexOption.IGNORE_CASE).matches(t)

    private val SMALL = "a about an and are as at be by can did do does for from get had has have how i in is it its me my name of on or our should that the their there these this to use using was we were what when where which who why will with would you your they them their".split(' ').toSet()
    private val WORD = Regex("[\\p{L}\\p{N}]+") // made once: on Android making it takes longer than using it
    fun words(t: String) = WORD.findAll(t.lowercase()).map { it.value }.filter { it !in SMALL }.toSet()

    /** Android has several names for one app's private folder: /data/data/<app>, /data/user/0/<app>, and through /proc. */
    fun own(path: String, app: String) = path.startsWith("/proc/") || path.startsWith("/data/") && path.split('/').contains(app)

    /** A line's number, however it is written: 5, "5", "[5]", "line 5". Null when it is words, like "Display 5G". */
    fun line(v: Any?): Int? = if (v is Number) v.toInt() else LINE.matchEntire(v?.toString().orEmpty())?.groupValues?.get(1)?.toInt()
    private val LINE = Regex("\\W*(?:line |item )?(\\d{1,4})(?:\\.0)?\\W*", RegexOption.IGNORE_CASE)

    /** Which of these labels the words mean. A whole match beats a first word, which beats a word in the middle; only the best kind is given. */
    fun named(words: String, labels: List<String>): List<Int> {
        fun tidy(t: String) = t.replace(GAP, " ").trim(' ', '"', '“', '”', '\'', '.', '…').lowercase()
        val q = tidy(words)
        if (q.isEmpty()) return emptyList()
        fun rank(l: String): Int {
            val t = tidy(l); val at = t.indexOf(q)
            if (at < 0) return 0
            val end = at + q.length
            val whole = (end == t.length || !t[end].isLetterOrDigit()) && (at == 0 || !t[at - 1].isLetterOrDigit())
            return when { t == q -> 5; !whole -> 1; at == 0 && t.startsWith(" · ", end) -> 4; at == 0 -> 3; else -> 2 }
        }
        val r = labels.map(::rank); val top = r.maxOrNull() ?: 0
        return if (top == 0) emptyList() else r.indices.filter { r[it] == top }
    }
    private val GAP = Regex("\\s+")

    /**
     * Small things the phone can do the moment they are asked for, with nobody thinking about it: what phone(...) should do.
     * Only when the whole sentence is exactly that. Anything more, or anything unsure, is null and goes to the mind.
     */
    fun at_once(text: String, apps: () -> List<String>): Pair<String, String>? {
        val t = bare(text)
        AT_ONCE.firstNotNullOfOrNull { (r, act, value) -> r.matchEntire(t)?.let { act to value(it.groupValues) } }?.let { return if (it.first == "volume" || it.first == "brightness") it.takeIf { (_, v) -> (v.toIntOrNull() ?: 0) <= 100 } else it }
        return Regex("$OPEN(.+?)(?: app)?").matchEntire(t)?.let { app(it.groupValues[1], apps) }?.let { "open" to it }
    }

    /** The same for several of them in one sentence: "open settings and tell me how much storage is left". All must be small, or none is done like this. */
    fun all_at_once(text: String, apps: () -> List<String>): List<Pair<String, String>>? {
        at_once(text, apps)?.let { return listOf(it) }
        val parts = opening(text).split(AND).filter(String::isNotBlank)
        return if (parts.size !in 2..4) null else parts.map { at_once(it, apps) ?: return null }
    }
    private val AND = Regex("\\s*,\\s*(?:and |then )*|\\s+(?:and then|and|then)\\s+")

    /** Without the politeness around it. */
    private fun bare(text: String): String {
        var t = text.lowercase().replace('’', '\'').replace(NOISE, " ").replace(GAP, " ").trim(' ', '.', '!', '?', ',')
        while (true) { val was = t; t = t.replace(BEFORE, "").replace(AFTER, "").trim(' ', '.', '!', '?', ','); if (t == was) return t }
    }
    private fun opening(text: String): String { var t = text.lowercase().replace('’', '\'').trim(); while (true) { val was = t; t = t.replace(BEFORE, "").trimStart(' ', ','); if (t == was) return t } }

    /** What a request is known by, see [Ways]. Null when it means more than its words say: it hangs on the talk before it, on the screen, or on the day. */
    fun same_again(text: String): String? = bare(text).takeIf { t -> t.length in 6..160 && ' ' in t && !HANGS.containsMatchIn(t) }
    private val HANGS = Regex("\\b(it|its|it's|that|that's|this|these|those|them|they|he|him|his|she|her|here|there|again|same|other|another|one|ones|instead|also|too|more|next|last|latest|first|new|newest|recent|today|today's|tonight|tomorrow|yesterday|now|later|soon|morning|afternoon|evening|week|weekend|(mon|tues|wednes|thurs|fri|satur|sun)days?|yes|no|not|don't|stop)\\b")

    /** Words on a button that may be pressed again without a new look at it. */
    fun harmless(words: String) = risk("button", words, "", true) == null && !COMMITS.containsMatchIn(words)
    private val COMMITS = Regex("\\b(send|post|share|submit|confirm|call|dial|install|update|allow|accept|agree|like|follow|unfollow|order|book|reply|publish|join|connect|pair|save|done|ok|yes|continue|start|block|report|sign|log|apply|invite|request)\\b", RegexOption.IGNORE_CASE)

    /** "Turn on dark mode": the page of the settings, the name of the switch there, and on or off. */
    fun switch(t: String): Triple<String, String, String>? {
        val m = SWITCH.matchEntire(t)?.groupValues ?: return null
        val to = (m[1] + m[4]).ifEmpty { if (m[5] == "enable") "on" else "off" }
        return SWITCHES[m[2] + m[3] + m[6]]?.let { (page, name) -> Triple(page, name, to) }
    }
    private val SWITCH = Regex("(?:turn|switch|put) (on|off) (?:the |my )?(.+)|(?:turn|switch|put) (?:the |my )?(.+) (on|off)|(enable|disable) (?:the |my )?(.+)")
    private val SWITCHES = mapOf("dark theme" to ("display settings" to "Dark theme"), "dark mode" to ("display settings" to "Dark theme"))

    private const val OPEN = "(?:open|launch|start)(?: up)? (?:the |my )?"

    /** Exactly one app, or a page of the settings, by its name. */
    private fun app(t: String, apps: () -> List<String>): String? =
        if (t == "settings" || t.endsWith("settings") && t.removeSuffix(" settings").removeSuffix(" page") in Phone.SETTINGS) t
        else apps().filter { it.equals(t, true) || it.equals("$t app", true) }.singleOrNull()

    /** "Open WhatsApp and tell mum I'm late": WhatsApp, which can be on its way before the rest is even said. */
    fun first_app(text: String, apps: () -> List<String>): String? {
        return FIRST.matchAt(opening(text), 0)?.let { app(it.groupValues[1], apps) }
    }
    private val FIRST = Regex("$OPEN([^,.!?]+?)(?: app)?(?:,| and| then| to)(?:\\s|$)")
    private val NOISE = Regex("[,;]|:(?!\\d)|\\b(uh|um|uhm|erm)\\b")
    private val BEFORE = Regex("^(hey|hi|ok|okay|yo|hand|please|just|now|and|then|can you|could you|would you|will you|i want you to|quickly|go ahead and|tell me|let me know)[\\s,]+")
    private val AFTER = Regex("\\s+(please|now|for me|thanks|thank you|quickly|real quick|right now|again)$")
    private val AT_ONCE: List<Triple<Regex, String, (List<String>) -> String>> = run {
        val light = "(?:the |my )?(?:torch|flash ?light|flash|torch ?light)"
        val sound = "(?:the |my )?(?:phone |media |music )?(?:volume|sound)"
        val song = "(?:the |this |my )?(?:music|song|track|video|audio|podcast)"
        fun of(r: String, act: String, v: (List<String>) -> String = { "" }) = Triple(Regex(r), act, v)
        listOf(
            of("(?:turn|switch|put) (on|off) $light|(?:turn|switch|put) $light (on|off)|$light (on|off)", "torch") { it.drop(1).first(String::isNotEmpty) },
            of("(?:turn |put )?$sound (up|down)|(?:turn|put) (up|down) $sound", "volume") { it.drop(1).first(String::isNotEmpty) },
            of("(?:raise|increase) $sound|louder|make it louder", "volume") { "up" }, of("(?:lower|reduce|decrease) $sound|quieter|make it quieter", "volume") { "down" },
            of("(?:set |turn |put )?$sound (?:up |down )?(?:to |at )?(\\d{1,3})(?: ?%| percent)?", "volume") { it[1] }, of("(?:set |turn |put )?$sound (?:up )?(?:to )?(?:the )?(?:full|max|maximum)|(?:full|max|maximum) volume", "volume") { "max" },
            of("mute|mute $sound|mute (?:the |my )?phone", "volume") { "mute" },
            of("(?:set |turn |put )?(?:the |my )?(?:screen )?brightness (?:up |down )?(?:to |at )?(\\d{1,3})(?: ?%| percent)?", "brightness") { it[1] }, of("(?:set |turn |put )?(?:the |my )?(?:screen )?brightness (?:up )?(?:to )?(?:the )?(?:full|max|maximum)|(?:full|max|maximum) brightness", "brightness") { "100" },
            of("go home|home|(?:go to |show )?(?:the |my )?home screen", "home"), of("go back|back", "back"), of("(?:show |open )?(?:the |my )?recent apps|recents", "recents"),
            of("(?:switch|change) (?:to )?(?:the |my )?(?:other |next )?claude(?: code)?(?: account| login)?", "claude_account"),
            of("lock (?:the |my )?(?:phone|screen)", "lock"), of("(?:take a |take )?(?:screenshot|screen shot)", "screenshot"),
            of("pause|pause $song|stop $song", "pause"), of("resume|play|resume $song|unpause", "play"),
            of("next|(?:play (?:the )?)?next (?:song|track|one|video)|skip|skip (?:the |this )?(?:song|track|one)", "next"), of("(?:play (?:the )?)?(?:previous|last) (?:song|track|one|video)", "previous"),
            of("(?:set |start )?(?:a |the )?timer (?:for )?(\\d+ (?:hours?|minutes?|mins?|seconds?|secs?)(?:(?: and)? \\d+ (?:minutes?|mins?|seconds?|secs?))?)|(?:set |start )?(?:a )?(\\d+)[ -](hour|minute|second) timer", "timer") { it[1].ifEmpty { "${it[2]} ${it[3]}s" } },
            // only with am or pm: 7:30 alone could be either
            of("(?:set |create )?(?:an |the |my )?alarm (?:for |at )?(\\d{1,2}(?:[:.]\\d{2})? ?[ap]\\.?m\\.?)|wake me (?:up )?at (\\d{1,2}(?:[:.]\\d{2})? ?[ap]\\.?m\\.?)", "alarm") { it.drop(1).first(String::isNotEmpty) },
            of("what time is it|what's the time|what is the time|the time", "time"), of("what's the date|what is the date|what day is it|what's today's date|what is today's date|what is today|what day is today", "date"),
            of("(?:how much|what is|what's) (?:the |my )?(?:free |phone )?(?:storage|space|memory space)(?: space)?(?: is| do i have| have i got)?(?: still)?(?: left| free| available| remaining)?(?: on (?:my|the) phone)?|(?:storage|space) left", "storage"),
            of("(?:when is|when's|what is|what's|what time is) (?:the |my )?next alarm", "next_alarm"),
            of("(?:what is|what's|how is|how's) (?:the |my )?battery(?: at| level| like| percentage)?|how much battery (?:do i have|is there)(?: left)?|how much battery(?: is)? left|battery(?: level| percentage)?|(?:what is|what's) (?:the |my )?(?:phone's )?battery (?:level|percentage|at)", "battery"),
        )
    }

    /** Models write numbers as 5, "5", "[5]" or 5.0. All mean 5. */
    fun number(v: Any?): Int? = when (v) { is Number -> v.toInt(); null -> null; else -> Regex("-?\\d+").find(v.toString())?.value?.toInt() }
    fun truth(v: Any?): Boolean = v == true || v is Number && v.toInt() != 0 || v?.toString()?.lowercase() in listOf("true", "yes", "on", "1")
}
