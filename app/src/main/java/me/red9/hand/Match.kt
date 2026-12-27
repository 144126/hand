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

    /** Models write numbers as 5, "5", "[5]" or 5.0. All mean 5. */
    fun number(v: Any?): Int? = when (v) { is Number -> v.toInt(); null -> null; else -> Regex("-?\\d+").find(v.toString())?.value?.toInt() }
    fun truth(v: Any?): Boolean = v == true || v is Number && v.toInt() != 0 || v?.toString()?.lowercase() in listOf("true", "yes", "on", "1")
}
