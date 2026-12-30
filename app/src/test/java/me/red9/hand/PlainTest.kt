package me.red9.hand

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainTest {
    private val apps = listOf("WhatsApp", "WhatsApp Business", "YouTube", "YouTube Music", "Settings", "Calculator", "X", "Phone", "Photos", "Gmail", "Google Maps")

    @Test fun other() {
        assertTrue(Match.other("Move to Trash", "Memory Directory Cleanup, 14h · ED · C2"))
        for ((w, l) in listOf("Move to Trash" to "Move 1 file to Trash", "link-test (1).bin file" to "link-test (1).bin · 6.00 MB", "all clear" to "all clear", "send button" to "Send", "the first button" to "Play", "" to "Play", "7" to "7", "settings icon" to "Setting")) assertFalse("$w / $l", Match.other(w, l))
    }

    @Test fun spoken_app_names_find_the_right_app() {
        for ((q, want) in listOf("whatsapp" to "WhatsApp", "whats app" to "WhatsApp", "watsapp" to "WhatsApp", "you tube" to "YouTube", "youtube music" to "YouTube Music", "the settings app" to "Settings", "maps" to "Google Maps", "x" to "X", "calculater" to "Calculator", "phone" to "Phone"))
            assertEquals(q, want, Match.best(q, apps))
        assertNull(Match.best("netflix", apps))
    }

    @Test fun slow_things_are_noticed() {
        assertTrue(Match.shows("[1] text \"x\"\n[2] button \"Open\"", "open"))
        assertFalse(Match.shows("[2] button \"Open\" — greyed out", "open")) // the play store shows it while still installing
        assertFalse(Match.shows("text \"Opening hours\"", "open"))
        fun w(app: String, vararg l: Pair<String, String>, update: Boolean = false) = Match.waits_for(app, update, l.toList())
        assertEquals(listOf(0), w("Opera", "Open" to "install opera from play store and open it"))
        assertEquals(listOf(1), w("Spotify", "installed" to "get whatsapp installed", "spotify installed" to "get spotify"))
        assertEquals(listOf(0), w("X: the app", "installed" to "get twitter"))
        assertEquals(emptyList<Int>(), w("Opera", "your order is ready" to "order food"))
        assertEquals(emptyList<Int>(), w("Chrome", "installed" to "install opera", update = true)) // the store updating things by itself
    }

    @Test fun go_on_means_the_job_before() {
        for (t in listOf("go on", "Okay, continue.", "yes go ahead", "carry on please")) assertTrue(t, Match.go_on(t))
        for (t in listOf("open mail", "go to settings", "")) assertFalse(t, Match.go_on(t))
    }

    @Test fun the_past_keeps_every_word_and_only_new_screens() {
        val m = (1..5).map { Moment('t', "tap({n:$it})", "Tapped $it.\n\nSCREEN NOW:\npage$it", 1000L * it) } + Moment('e', "do it", "", 500) + Moment('h', "all done", "", 9000)
        val t = Past.write(m, 9000 + 3 * 3600_000L, 100_000)
        assertTrue(t, t.startsWith("They said: do it\nYou did: tap({n:1}) -> Tapped 1.\n"))
        assertFalse(t, "page2" in t); assertTrue(t, "page3" in t && "page5" in t)
        assertTrue(t, t.endsWith("You said: all done\n(3 hours later)"))
        assertEquals("You said: all done\n(3 hours later)", Past.write(m, 9000 + 3 * 3600_000L, 50))
    }

    /** The numbers come from tools/leaf.py's reference run. */
    @Test fun memory_model_gives_the_right_numbers() {
        val d = java.io.File("src/main/assets"); val l = Leaf(d.resolve("leaf.bin").inputStream(), d.resolve("vocab.txt").inputStream())
        val odd = "Café Zoë's café: ₦5,000 → “ok” 東京 snake_case unbelievableness 😀!"
        assertEquals(listOf(101, 7668, 11199, 1005, 1055, 7668, 1024, 100, 1010, 2199, 1585, 1523, 7929, 1524, 1879, 1755, 7488, 1035, 2553, 23653, 2791, 100, 999, 102), l.ids(odd).toList())
        val q = l.embed("when is my sister's birthday", true)
        for ((t, want) in listOf("Ada, the user's sister, was born on 4 March." to 0.4755f, "The wifi password is on the fridge." to 0.1712f, odd to 0.1479f))
            l.embed(t, false).let { v -> assertEquals(t, want, v.indices.sumOf { (v[it] * q[it]).toDouble() }.toFloat(), 0.01f) }
    }

    @Test fun words_that_say_something() = assertEquals(setOf("sister", "zoë", "café", "5", "000", "東京", "½"), Match.words("What is my sister, Zoë, at the CAFÉ: ₦5,000 → 東京 ½?"))

    /** The bytes Claude Code 2.1.358 really wrote, from its start to the first words. */
    @Test fun words_are_read_off_the_hidden_terminal() {
        val e = "\u001b["; val g = Glass()
        g.feed("[Screen Reader Mode: on via flag]\r\n\u001b7${e}r\u001b8${e}?25h${e}?2004h${e}?2031h${e}?1004h${e}>0q${e}?u${e}c"); assertNull(g.prompt())
        g.feed("Claude Code v2.1.358\r\nmanual mode on\r\neffort: low · /effort\r\n$${e}2G"); assertEquals("", g.prompt()); assertFalse(g.has("● REC"))
        g.feed("\u001b(B\u000f${e}?2004h${e}2K${e}G● REC · tap to send\r\n$${e}2G"); assertTrue(g.has("● REC")); assertEquals("", g.prompt())
        g.feed("${e}2G\u00a0 Open${e}8G"); g.feed("${e}8G settings$e"); g.feed("17G${e}17G and${e}21G"); assertEquals("Open settings and", g.prompt())
        g.feed("${e}8G it now.${e}K"); assertEquals("Open it now.", g.prompt())
        g.feed("\u001b(B\u000f${e}?2004h${e}2K${e}1A${e}2K${e}G$${e}2G"); assertEquals("", g.prompt()); assertFalse(g.has("● REC"))
    }

    @Test fun our_own_voice_is_not_the_user() {
        val said = "You have about 4.8 gigabytes free. Do you want me to clear the cache?"
        assertTrue(Match.echo("Do you want me to", said)); assertTrue(Match.echo("you have about 4.8 gigabites free", said))
        assertFalse(Match.echo("yes please do", said)); assertFalse(Match.echo("", said)); assertFalse(Match.echo("clear it all", said))
    }

    @Test fun a_line_is_a_number_or_words() {
        for (v in listOf<Any>(5, "5", "[5]", "line 5", 5.0)) assertEquals(5, Match.line(v))
        for (v in listOf<Any?>("Display 5G", "5G", "Wi-Fi", "", null)) assertNull("$v", Match.line(v))
        val l = listOf("Display", "Display size and text", "Dark theme · Will turn on when Bedtime starts", "Send", "Send later", "Resend")
        assertEquals(listOf(0), Match.named("display", l)); assertEquals(listOf(2), Match.named("“Dark theme”", l)); assertEquals(listOf(3), Match.named("Send", l))
        assertEquals(listOf(1), Match.named("size and", l)); assertEquals(emptyList<Int>(), Match.named("Delete", l)); assertEquals(listOf(0, 1), Match.named("OK", listOf("OK", "ok", "book")))
    }

    @Test fun small_things_need_no_thinking() {
        fun a(t: String) = Match.at_once(t) { listOf("Spotify", "Maps", "Clock") }
        for ((t, want) in listOf("Hey, turn on the torch, please." to ("torch" to "on"), "switch the flashlight off" to ("torch" to "off"), "Set the volume to 40%" to ("volume" to "40"), "louder" to ("volume" to "up"), "full brightness" to ("brightness" to "100"),
            "set a timer for 10 minutes" to ("timer" to "10 minutes"), "wake me up at 7:30 am" to ("alarm" to "7:30 am"), "open Spotify" to ("open" to "Spotify"), "Open wifi settings." to ("open" to "wifi settings"), "What's the battery at?" to ("battery" to ""))) assertEquals(t, want, a(t))
        // anything more, or anything unsure, needs a mind
        for (t in listOf("turn on the torch and call mum", "set an alarm for 7:30", "open Spotify and play jazz", "open the last photo", "set the volume to 900", "don't turn on the torch", "play some jazz", "what time is it in Tokyo", "stop", "call mum")) assertNull(t, a(t))
    }

    @Test fun the_first_app_opens_while_the_rest_is_still_said() {
        val apps = { listOf("WhatsApp", "Clock", "Phone", "YouTube", "YouTube Music") }
        for ((t, app) in listOf("Open WhatsApp and tell mum I'm late" to "WhatsApp", "hey hand, can you open the clock app, then delete my alarm" to "Clock", "open settings and tell me how much storage is left" to "settings",
            "open display settings and " to "display settings", "open YouTube Music to play something" to "YouTube Music")) assertEquals(t, app, Match.first_app(t, apps))
        for (t in listOf("open whatsapp", "open whatsapp an", "don't open whatsapp and wait", "open the door and leave", "tell mum to open whatsapp and call me", "open youtube or whatsapp and wait", "")) assertNull(t, Match.first_app(t, apps))
    }

    @Test fun several_small_things_in_one_sentence() {
        val apps = { listOf("WhatsApp", "Clock", "Black and White", "Spotify") }
        assertEquals(listOf("open" to "settings", "storage" to ""), Match.all_at_once("Open settings and tell me how much storage is left.", apps))
        assertEquals(listOf("torch" to "on", "volume" to "50", "time" to ""), Match.all_at_once("hey hand, turn the torch on, set the volume to 50 and then tell me the time", apps))
        assertEquals(listOf("open" to "Black and White"), Match.all_at_once("open black and white", apps))
        for (t in listOf("switch claude account", "switch to my other claude account", "switch claude")) assertEquals(t, listOf("claude_account" to ""), Match.all_at_once(t, apps))
        for (t in listOf("how much storage do i have left", "how much space is left on my phone", "what's my storage")) assertEquals(t, listOf("storage" to ""), Match.all_at_once(t, apps))
        for (t in listOf("turn the torch on and off", "open whatsapp and tell mum i'm late", "open settings and turn on hotspot", "tell mum the time", "how much storage does whatsapp use")) assertNull(t, Match.all_at_once(t, apps))
    }

    @Test fun only_requests_that_stand_alone_are_done_again() {
        assertEquals("open youtube and go to subscriptions", Match.same_again("Hey, can you open YouTube and go to subscriptions please?"))
        for (t in listOf("turn it off", "do that again", "open the other one", "open my calendar for tomorrow", "open the latest email", "no", "yes")) assertNull(t, Match.same_again(t))
        for (l in listOf("Dark theme", "Connected devices", "Network & internet", "Subscriptions")) assertTrue(l, Match.harmless(l))
        for (l in listOf("Send", "Pay now", "Delete", "Reset options", "Follow", "Call", "Post", "$4.99")) assertFalse(l, Match.harmless(l))
        assertEquals(Triple("display settings", "Dark theme", "on"), Match.switch("turn on dark mode")); assertEquals(Triple("display settings", "Dark theme", "off"), Match.switch("turn the dark theme off")); assertNull(Match.switch("turn on the oven"))
    }

    @Test fun a_price_on_a_button_means_money() {
        for (l in listOf("$20", "₦5,000", "Get $4.99", "4.99 €", "$9.99/month", "red PAY $20 button")) assertEquals(l, 'm', Match.risk("button", l, "open the shop"))
        for (l in listOf("the big green button in the middle at the bottom of the shop page that says pay", "green $4.99 button with a coin on it")) assertEquals(l, 'm', Match.risk("button", l, "open the shop", true))
        assertNull(Match.risk("button", "picture of shoes, $20", "", true)); assertNull(Match.risk("button", "play button", "", true))
        assertNull(Match.risk("item", "$20", "")); assertNull(Match.risk("text", "$20", "")); assertNull(Match.risk("button", "20", ""))
    }

    @Test fun links_are_not_apps() {
        for (l in listOf("https://bbc.com/news", "bbc.com", "docs.google.com/x", "tel:123", "market://details?id=a")) assertTrue(l, Match.is_link(l))
        for (l in listOf("whatsapp", "google maps", "wifi settings", "x")) assertFalse(l, Match.is_link(l))
    }

    @Test fun times() {
        assertEquals(Triple(7, 30, "gym"), Match.clock("07:30 gym"))
        assertEquals(Triple(18, 5, ""), Match.clock("6:05 pm"))
        assertEquals(Triple(0, 0, ""), Match.clock("12am"))
        assertNull(Match.clock("soon"))
        assertEquals(600, Match.seconds("10 minutes")); assertEquals(5400, Match.seconds("1h 30m")); assertEquals(90, Match.seconds("90 seconds")); assertEquals(300, Match.seconds("5"))
        assertNull(Match.seconds("a while"))
    }

    @Test fun sloppy_numbers_and_switches() {
        for (v in listOf<Any>(5, 5.0, "5", "[5]", "item 5")) assertEquals(5, Match.number(v))
        assertNull(Match.number(null)); assertNull(Match.number("send"))
        assertTrue(Match.truth("true")); assertTrue(Match.truth(1)); assertFalse(Match.truth(null)); assertFalse(Match.truth("false"))
    }

    @Test fun asks_before_money_and_loss_only() {
        assertEquals('m', Match.risk("button", "Pay now", "order my usual"))
        assertEquals('m', Match.risk("button", "Transfer", "send tunde 5k"))
        assertEquals('d', Match.risk("button", "Delete chat", "tidy up my phone"))
        assertNull(Match.risk("button", "Delete", "delete the last photo"))
        for (l in listOf("Move to Trash", "Move 1 file to Trash", "Move to bin", "Empty trash")) { assertEquals(l, 'd', Match.risk("button", l, "")); assertNull(l, Match.risk("button", l, "delete that file")) }
        assertNull(Match.risk("button", "Trash", "")); assertNull(Match.risk("button", "Move to folder", ""))
        assertNull(Match.risk("button", "Send", "text mum hi"))
        assertNull(Match.risk("text", "Pay now", "x"))
        assertNull(Match.risk("button", "Play", "x")); assertNull(Match.risk("item", "Display", "x"))
    }

    @Test fun only_a_clear_yes_counts() {
        for (t in listOf("yes", "Yeah, go ahead.", "um, yes please", "ok", "okay sure", "do it", "go")) assertEquals(t, true, Match.yes(t))
        for (t in listOf("no", "nope", "don't do it", "Wait, yes, no", "yes, no stop", "okay no leave it", "do not")) assertEquals(t, false, Match.yes(t))
        for (t in listOf("", "what is that", "um okay so what does this button actually do")) assertNull(t, Match.yes(t))
    }

    @Test fun a_promise_is_not_a_result() {
        for (t in listOf("Font size is maxed out, now let me grab the Android version.", "Let me look those up real quick.", "alright... one sec...")) assertTrue(t, Match.midway(t))
        for (t in listOf("Dark theme is on and the font is at its biggest.", "I'll be honest, that did not work. The page is blocked.", "You have 4 gigabytes left.", "It is sent. Let me know if you need anything else.")) assertFalse(t, Match.midway(t))
    }

    @Test fun waiting_grows_from_eager_to_very_patient() {
        val l = listOf("eager", "standard", "relaxed", "measured", "patient", "very_patient").map(Match::patience)
        assertEquals(l.sorted().distinct(), l); assertEquals(900, Match.patience("something new"))
    }

    @Test fun only_new_live_models_get_the_new_field() { assertTrue(Match.newer_live("gemini-4-live")); assertTrue(Match.newer_live("gemini-3.8-live")); assertFalse(Match.newer_live("gemini-3.1-flash-live-preview")); assertFalse(Match.newer_live("gemini-2.5-flash-native-audio-latest")) }

    @Test fun web_pages_become_plain_text() = assertEquals("Hi & bye\nnext", Match.plain("<head><title>x</title></head><p>Hi &amp; <b>bye</b></p><script>var a=1</script><div>next</div>"))

    // ---- the screen list every model reads ----

    private val full = Rect()
    private fun bit(kind: String, words: String = "", act: Boolean = false, kids: List<Bit> = emptyList(), state: String = "", id: String = "", scrolls: String = "", value: String? = null) = Bit(kind, words, state, id, Rect(), act, scrolls, null, kids, value)
    private fun page(vararg b: Bit) = Page(full).run { b.forEach { add(it) }; done("app", emptyList(), false) }

    @Test fun a_row_is_one_line_with_its_words_joined() {
        val s = page(bit("item", act = true, kids = listOf(bit("text", "Mummy"), bit("text", "ok thank you"), bit("text", "9:41 PM"))))
        assertEquals("[1] item \"Mummy · ok thank you · 9:41 PM\"", s.text)
        assertEquals(1, s.items.size)
    }

    @Test fun buttons_inside_a_row_keep_their_own_number() {
        val s = page(bit("item", act = true, kids = listOf(bit("text", "Wi-Fi"), bit("switch", "", act = true, state = "ON", id = "switchWidget"))))
        assertEquals("[1] item \"Wi-Fi\"\n[2] switch (no name, called \"switch widget\" inside the app, top left) — ON", s.text)
    }

    @Test fun a_field_with_no_name_uses_the_label_inside_it() =
        assertEquals("[1] field \"Company\" = \"Mum\"", page(bit("field", act = true, value = "Mum", kids = listOf(bit("text", "Company")))).text)

    @Test fun a_paragraph_with_links_reads_as_one_line() {
        val s = page(bit("text", kids = listOf(bit("text", "For the song, see"), bit("link", "Eko (song)", act = true), bit("text", "or ask."))))
        assertEquals("[1] text \"For the song, see Eko (song) or ask.\"\n[2] link \"Eko (song)\"", s.text)
    }

    @Test fun fields_show_what_is_in_them() {
        assertEquals("[1] field \"Message\" (empty)", page(bit("field", "Message", act = true, value = "")).text)
        assertEquals("[1] field \"Search\" = \"cats\" — cursor is here", page(bit("field", "Search", act = true, value = "cats", state = "cursor is here")).text)
    }

    @Test fun says_when_there_is_more_below() = assertTrue(page(bit("text", scrolls = "more", kids = listOf(bit("text", "a")))).text.endsWith("(there is more: scroll down to see it)"))

    @Test fun huge_screens_are_cut() = assertTrue(page(*Array(2000) { bit("text", "line number $it with some words") }).text.length < 9400)

    @Test fun numbers_match_positions() = page(bit("button", "A", true), bit("text", "b"), bit("button", "C", true)).items.forEachIndexed { i, it -> assertEquals(i + 1, it.n) }

    @Test fun a_contact_is_a_name_and_a_number() {
        assertEquals("Bola" to "08031234567", Match.contact("Bola, 08031234567"))
        assertEquals("Aunty Ngozi 2" to "+234 803 123 4567", Match.contact("Aunty Ngozi 2: +234 803 123 4567"))
        assertEquals(null, Match.contact("Bola"))
        assertEquals(null, Match.contact("08031234567"))
    }

    @Test fun all_keys_come_in_one_paste() {
        assertEquals(mapOf("GEMINI_KEY" to "abc", "BRAIN_URL" to "https://x.y/v1", "OWNER" to "Ada L"), Match.keys("my keys\nGEMINI_KEY=abc\n BRAIN_URL = \"https://x.y/v1\" \nsdk.dir=/x\nOWNER: Ada L"))
        assertEquals(setOf("GEMINI_KEY"), Match.keys("AIza" + "x".repeat(35)).keys)
        assertEquals(0, Match.keys("https://example.com/page").size)
    }

    @Test fun labels_do_not_change_the_time() {
        assertEquals(Triple(5, 10, "market"), Match.clock("05:10 market"))
        assertEquals(Triple(7, 30, "pray"), Match.clock("7:30 pray"))
        assertEquals(Triple(19, 30, "meds"), Match.clock("7:30 p.m. meds"))
        assertEquals(Triple(6, 0, "amaka"), Match.clock("6 amaka"))
        assertEquals(600, Match.seconds("10 minutes for 2 eggs"))
        assertEquals(5400, Match.seconds("1h30m"))
        assertEquals(90, Match.seconds("1.5 min"))
        assertEquals(300, Match.seconds("5"))
        assertNull(Match.seconds("soon"))
    }

    @Test fun only_a_bare_stop_ends_things_at_once() {
        for (t in listOf("stop", "Stop!", "no, stop it", "wait wait", "hold on", "please stop now", "never mind", "Hey hand, stop.", "cancel that", "Wait, stop. Never mind that.")) assertTrue(t, Match.halt(t))
        for (t in listOf("stop at the next page", "wait for the download", "no, the other one", "cancel my order", "open the stopwatch", "do you mind", "hold the button", "")) assertFalse(t, Match.halt(t))
    }

    @Test fun sentences_are_read_out_one_by_one() {
        assertEquals(0, Match.sentence_end("You have twelve gigabytes left."))
        assertEquals(32, Match.sentence_end("You have twelve gigabytes left. That"))
        assertEquals("Dr. Bello is free at four. ".length, Match.sentence_end("Dr. Bello is free at four. Shall"))
        assertEquals(0, Match.sentence_end("It costs 3.50 now"))
        assertEquals(4, Match.sentence_end("Yes\nNext"))
    }

    @Test fun marks_are_not_read_out() {
        assertEquals("It is ready. See the page.", Match.spoken("**It is ready.** See [the page](https://x.y/z)."))
        assertEquals("One Two", Match.spoken("- One\n- Two"))
        assertEquals("Your code is snake_case", Match.spoken("Your code is `snake_case`"))
    }

    @Test fun the_private_folder_is_known_by_all_its_names() {
        for (p in listOf("/data/data/me.red9.hand/shared_prefs/hand.xml", "/data/user/0/me.red9.hand/files/x", "/data/user_de/0/me.red9.hand", "/proc/self/environ")) assertTrue(p, Match.own(p, "me.red9.hand"))
        for (p in listOf("/storage/emulated/0/Download/me.red9.hand", "/sdcard/notes.txt", "/data/local/tmp/x")) assertFalse(p, Match.own(p, "me.red9.hand"))
    }
}
