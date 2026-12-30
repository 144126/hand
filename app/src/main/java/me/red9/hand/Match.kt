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
    private val GONE = Regex("\\b(delete|erase|uninstall|remove|wipe|reset|clear (all|data|storage|history)|log ?out|sign ?out|deactivate|close account)\\b", RegexOption.IGNORE_CASE)

    /**
     * Should Ed be asked before this tap? 'm' money, 'd' losing something, null for no.
     * Deleting is fine without asking when his own words already told us to.
     */
    fun risk(kind: String, label: String, task: String): Char? {
        if (kind in listOf("field", "text", "heading", "image", "row") || label.length > 60) return null
        if (MONEY.containsMatchIn(label)) return 'm'
        if (GONE.containsMatchIn(label) && !Regex("\\b(delet|eras|uninstall|remov|wip|reset|clear|log ?out|sign ?out|deactivat|clos|unsubscrib|clean|get rid)", RegexOption.IGNORE_CASE).containsMatchIn(task)) return 'd'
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

    /** Where the first whole sentence ends, 0 when there is none yet. Very short ones wait for more, so "Dr. " is not read as one. */
    fun sentence_end(t: CharSequence): Int = Regex("[.!?…][\"')”’]*\\s+|\\n+").findAll(t).firstOrNull { it.range.last >= 15 || '\n' in it.value }?.let { it.range.last + 1 } ?: 0

    /** Written marks that sound wrong when read out. */
    fun spoken(t: String) = t.replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1").replace(Regex("(?m)^\\s*(#+|[-*•]|\\d+\\.)\\s+"), "").replace(Regex("\\*+|`+|__"), "").replace(Regex("\\s+"), " ").trim()

    /** gemini-3.8-live and up know "behavior"; older ones refuse the call when they see it. */
    fun newer_live(model: String) = (Regex("gemini-(\\d+(?:\\.\\d+)?)-live").find(model)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) >= 3.8

    /** It promised another step ("let me…") instead of saying how it went. */
    fun midway(t: String) = Regex("\\b(let me|let's|i'll|i will|now i|one sec|one moment|hold on|hang on|going to|gonna|next|checking|looking)\\b[^.!?]*[.!?…]*\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(t.trim().takeLast(160))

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

    /** Models write numbers as 5, "5", "[5]" or 5.0. All mean 5. */
    fun number(v: Any?): Int? = when (v) { is Number -> v.toInt(); null -> null; else -> Regex("-?\\d+").find(v.toString())?.value?.toInt() }
    fun truth(v: Any?): Boolean = v == true || v is Number && v.toInt() != 0 || v?.toString()?.lowercase() in listOf("true", "yes", "on", "1")
}
