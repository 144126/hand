package me.red9.hand

import java.io.File

/**
 * Ways of working the user wrote down, each a folder with a SKILL.md, the same as on a computer. Claude Code reads them by itself,
 * as a plugin: with its own settings folder it would bring some twenty others along, and pay for them with every message.
 * The live voices see the names, and read one with the skill tool.
 */
object Skills {
    class Skill(val id: String, val name: String, val about: String, val file: File)

    val dir get() = File(Hub.dir, "skills")
    private val home get() = File(dir, "skills")

    fun all(): List<Skill> = home.listFiles().orEmpty().map { File(it, "SKILL.md") }.filter(File::exists).sortedBy { it.path }.map { f ->
        val head = f.readText().let { if (it.startsWith("---")) it.substringAfter("---").substringBefore("\n---") else "" }
        fun of(k: String) = Regex("(?ms)^$k:\\s*(.+?)(?=^[\\w-]+:|\\z)").find(head)?.groupValues?.get(1)?.replace(Regex("^[>|]-?\\s*"), "")?.replace(Regex("\\s+"), " ")?.trim()?.trim('"', '\'').orEmpty()
        f.parentFile!!.name.let { id -> Skill(id, of("name").ifEmpty { id }, of("description"), f) }
    }

    /** Changes when any of them does. */
    fun stamp() = home.walk().filter(File::isFile).sumOf { it.lastModified() / 1000 + it.length() }.toString()

    fun new(): Skill {
        val id = generateSequence(1) { it + 1 }.map { if (it == 1) "my-skill" else "my-skill-$it" }.first { !File(home, it).exists() }
        File(home, id).mkdirs(); File(home, "$id/SKILL.md").writeText("---\nname: $id\ndescription: what it does, and when to use it\n---\n\nwhat to do, step by step\n")
        return all().first { it.id == id }
    }
    fun delete(s: Skill) = s.file.parentFile!!.deleteRecursively()

    /** For Claude Code. Null when there are none. */
    fun plugin(): String? {
        if (all().isEmpty()) return null
        File(dir, ".claude-plugin").mkdirs(); File(dir, ".claude-plugin/plugin.json").writeText("""{"name":"my","version":"1.0.0"}""")
        return dir.path
    }

    /** For the live voices. */
    fun prompt() = all().let { if (it.isEmpty()) "" else "SKILLS\nWays of working they wrote down. When they name one, or one fits, call skill(name) first and do what it says.\n" + it.joinToString("\n") { s -> "- ${s.name}: ${s.about.take(500)}" } }

    fun read(name: String, file: String): String? {
        val s = all().let { l -> l.firstOrNull { it.name.equals(name, true) || it.id.equals(name, true) } ?: l.singleOrNull { Match.shows(it.name.replace('-', ' '), name.replace('-', ' ')) } } ?: return null
        val at = s.file.parentFile!!
        val f = if (file.isEmpty()) s.file else File(at, file).canonicalFile.takeIf { it.path.startsWith(at.canonicalPath + "/") && it.isFile } ?: return null
        val more = at.walk().filter { it.isFile && it != s.file }.joinToString { it.relativeTo(at).path }
        return f.readText().take(14_000) + if (file.isEmpty() && more.isNotEmpty()) "\n\nMore files in this skill: $more. Read one with skill(name, file)." else ""
    }
}
