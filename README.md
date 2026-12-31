# hand

An Android app that uses your phone for you. You talk to it like a phone call, or type, and it taps, types, scrolls, reads and swipes in any app while you do something else.

- **Live call over every app.** Tap the floating button and talk. It answers out loud, does the job and stays silent when you can see that it worked. It talks when you asked something or when it did not work. You can interrupt it, add to a job, or say stop.
- **One mind.** Phonic 1.1 does the talking and the tapping. Gemini Live takes over by itself if Phonic drops or runs out of credit. A second model for the screen work is there as a switch, off by default.
- **Or Claude Code thinks.** Signed in with your own Claude plan, running right here on the phone, no computer needed. Its own dictation hears you and a small voice on the phone (Phonon) answers, so it needs no key at all.
- **Out of your way.** It works on a hidden screen of its own, while you use another app or with the phone locked. Say "show me" to see it. Needs a computer with adb, once after each restart of the phone; without that it uses your screen.
- **Small things at once.** Torch, volume, brightness, timers, alarms, music, time, battery and opening an app happen the moment you ask, with no AI in between.
- **Floating button.** Tap for talk, mute, type, attach, words and stop. Hold to start or end a call. Drag it anywhere.
- **Its words, one line high.** Beside the button. Scrolls by itself, drag to read back, tap for more lines, or turn it off.
- **Pictures and files.** Attach them from anywhere, or share them to hand from another app.
- **One long talk.** Hang up, drop, restart or change the voice: the next call carries on from the last word.
- **Waits by itself.** For an install, a download or a reply it keeps watching while you do other things, then finishes the job, even with the call off.
- **Again and again, or until it is done.** "Every ten minutes, look if…" repeats a job, also while the phone sleeps. "Set a goal and don't stop until…" keeps it going until that is true or only you can take away what is in the way.
- **Skills.** Ways of working you write down once, in the app. Every voice uses them.
- **Your computer can ask too.** Claude Code, Codex, T3 Code or any other AI app sends it jobs, pictures and files: "tell hand to post this".
- **Remembers.** It saves what matters, finds it by meaning, and corrects itself. All on the phone.
- **Sees and uses its own app** like any other, settings included.
- **Asks first** before paying or deleting something you did not ask it to delete.

## How it works

```
you, by voice or typing ⇄ Phonic / Gemini Live ──tap(3)──▶ Hands ──▶ any app
                                   ▲                                  │
                                   └──── what happened, new screen ◀── Eyes
```

One mind does it all: the live voice hears you, sees the screen list and presses the buttons itself. In our tests that beat voice plus a second model (5 to 12 s against 50 s and still lost, on the same small job), and the voice always knows what its hands are doing.

- Typed words go to the same voice as if you had said them. With no call on, the line opens without sound and closes when the job is done.
- Hang up in the middle and the job carries on, microphone off.
- Speak while it works and the service drops the step it was waiting for. `Voice.cut` tells it what really happened, so it does not do it twice.
- `Cfg.helper` ("who thinks: another ai" in settings) brings back the older split: the voice hands jobs to `Worker.kt` and any OpenAI-compatible server.

The screen is read from Android's accessibility tree, not from pictures, and handed to the model as a short numbered list:

```
APP: Contacts
[1] field "First name" (empty)
[2] field "Phone" = "0803…" — cursor is here
[3] button "Delete" (beside "Phone")
```

So a model only has to say `tap(3)`. Every tool answers with what happened, the new screen, and what to do if it failed. That keeps small models on track. A picture is taken only when the list is not enough.

| file | what it does |
| --- | --- |
| `Eyes.kt` | screen → numbered list |
| `Hands.kt` | tap, type, scroll, swipe, and waiting for the app to settle |
| `Phone.kt` | things that need no screen: open, call, alarm, timer, volume, files, web |
| `Far.kt` | the hidden screen, and the small helper that holds it |
| `Tools.kt` | the one list of tools, in the shape each API wants |
| `Past.kt` | the whole talk, word for word, given to each new line |
| `Later.kt` | watches for slow things and wakes the job up again |
| `Loops.kt` | jobs that repeat, kept by Android's alarms |
| `Skills.kt` | the skills, in the folder shape Claude Code reads |
| `Link.kt` | the line to a linked computer |
| `computer/` | the other end of that line: the program `hand`, a command and an MCP server in one, Go with nothing added |
| `relay/` | the small Cloudflare worker the two meet at. It also serves the program; `relay/publish` builds it for every system and puts both live |
| `Memory.kt`, `Near.kt`, `Leaf.kt` | long memory: the notes in SQLite, what they mean in a flat file of 804 bytes a note, and the 17 MB model that works the meaning out |
| `Voice.kt` | the call and the job: microphone, speaker, Phonic and Gemini, one step after another |
| `Claude.kt` | Claude Code on the phone: getting it, signing in, running it, and the live voice made of it and its ears |
| `Own.kt`, `native/` | the ears and mouth that need nobody else: Claude Code's dictation in a hidden terminal, and Phonon |
| `Match.kt` | small rules with no AI: what is risky to tap, what can be done at once, which line is meant |
| `Ways.kt` | the first steps of jobs that were done before |
| `Worker.kt` | the second model, only when it is switched on |
| `Update.kt` | looks for a newer hand and installs it |
| `Orb.kt` | everything that floats |
| `MainActivity.kt`, `Ui.kt` | the app itself, and its look |

Plain Kotlin and Android views. The only libraries are OkHttp and coroutines. The app is about 34 MB: the memory model, the voice, and the code that runs the voice.

**The hidden screen.** Android lets no normal app put other apps on a second screen, but it lets its own shell. So `hand background` on a computer (or any job from one, by itself) starts `FarShell` over adb: the same APK, run as the shell. It makes a virtual display with its own focus that is never locked and never takes the keyboard, opens apps on it, and presses back. It answers only hand, checked by uid, and hand answers only the shell. Everything else, reading, tapping, typing and pictures, is still the accessibility service, told which display to use (`HandService.at`).

- An app can only be in one place. If you have it open, the job is done on your screen; if you open it in the middle of a job, it moves to you and hand is told.
- Two minutes after the last step the display goes dark and nothing is drawn. The helper then costs about 60 MB and no processor time.
- When hand is updated the helper starts itself again from the new version. After a restart of the phone it has to be started again.

**Claude Code on the phone.** Anthropic makes no Android build, but its Linux build runs as it is: Android is Linux underneath. `Claude.kt` downloads it from Anthropic's own npm package when you ask for it (165 MB, 350 MB unpacked), checks it against Anthropic's fingerprint, and never changes it. It is not part of this app. Four things make it work:

- Android refuses to start a program that an app has downloaded, but it does let an installed program load one. So the app carries `libmusl.so`, the loader every small Linux has (musl 1.2.5 from Alpine 3.22, MIT, licence in `assets/musl-licence.txt`), and starts Claude Code through it.
- Android has no `/etc/resolv.conf`, so Claude Code cannot look names up. `Door` is a tiny proxy on the phone, behind a password made at each start, that does it the Android way and passes the sealed bytes on.
- Android blocks a few Linux calls. Claude Code copes with that by itself on ARM phones. On Intel-type devices (the emulator, Chromebooks) `shim/shim.c` turns the old calls into their newer twins.
- Everything goes over one pipe: your words in, its words out, and hand's own tools as an MCP server on that same pipe. No port is open for them.

It signs in on Claude's own page in your browser; the sign-in is kept by Claude Code in hand's private folder. Several accounts can be signed in, each with a home folder of its own, so switching is only starting Claude Code from another folder; the new one is told what was said before. To the rest of the app this is one more live voice (`Thinker`), so the money and delete check, waiting, stopping and typed jobs are the same code. If your plan runs out or Claude cannot be reached, Phonic or Gemini takes the job over. Unused, it stays up for ten minutes, then gives its memory back.

**Its ears.** Claude Code can take dictation (`/voice`), but only in its own terminal, and only from a microphone. So hand starts a second, equally unchanged Claude Code in a terminal nobody sees (`OwnEars`, about 80 MB of its own), presses its talk key, and reads the words off its screen in the plain mode made for screen readers. The sound comes from hand: where Linux has no microphone, Claude Code starts a program called `rec`, and here that is `native/rec.c`, which passes on what hand hears. The words are never sent off there, the Claude that thinks gets them. After 40 seconds without a voice it lets go of the line, so silence costs no data.

- The far side waits for most of a second of silence before it gives the last word. It counts sound, not time, so hand sends that silence all at once: the last word comes about 0.4 s sooner.
- If hand hears its own voice come back, it knows its own words and ignores them. When someone else seems to talk, it turns itself down at once and stops when the first words are there.

**Its mouth.** [Phonon 4.5M](https://huggingface.co/gradium/phonon-4.5m-en-9voices) by Gradium, 11.5 MB, English, nine voices. **Its licence is CC BY-NC 4.0: not for commercial use.** Anyone who sells hand has to swap it, for example for phonon-31m-en (Apache-2.0, 64 MB). It runs through Gradium's `ptts` (MIT or Apache-2.0). `native/build.sh` builds it; needs Rust and the Android NDK. Phones older than about 2018 lack the arithmetic it needs, and other languages need another voice: there Phonic listens and reads out instead ("ears and voice" in settings). Phonic gets a prompt that keeps it silent and one tool, `pass_on`, that it calls whenever you have spoken; what it says by itself is dropped.

**Fast.** Every answer from Claude takes about a second, so hand saves on answers, not on milliseconds:

- Small things never go to Claude (`Match.all_at_once`): a sentence that is nothing but those, like "open settings and tell me how much storage is left".
- What was asked before in the same words is done again without asking (`Ways.kt`). Only Claude's first answer is kept, the one it gives before it sees a screen, and only when it was the same twice. The steps go through the same tools and checks as ever. Whatever sends, pays, deletes or calls someone is never repeated like this. When a step does not fit any more, or you say no, it is forgotten and Claude takes over.
- `phone("open", "network settings", then="Hotspot > Use hotspot=on", say="Your hotspot is on.")` is a whole job in one answer. Things on a screen that is not open yet are named by their words. A switch says which way it should end up, so it is never flipped the wrong way.
- No words after a job that worked. Claude answers `(quiet)`; Phonic and Gemini call `finished`, after which nothing they say is played. `last` marks the step that ends a job, so the same request can be done again without asking Claude.
- What the long memory knows about a request comes along with it, and so does the way the same job was done last time.
- The screen is asked for many parts at a time, and not at all while it is still moving: an app that is drawing answers one question per frame.
- A line to Claude is dialled the moment you start to talk or type (`Door`).
- "Open WhatsApp and tell mum …": WhatsApp starts as soon as those first words are heard, while you are still talking and Claude has yet to think (`Voice.early`).

**Goals.** Claude Code has `/goal`, where another model checks at the end of each turn if the goal is reached, so hand uses that. It does not know when to give up, so hand ends it after two checks with no step in between. For Phonic and Gemini the phone does it: it sends them back to work until they call the goal reached or stuck, 40 times at most. Repeating is the same for all three, because Claude Code's own `/loop` dies with its process.

**Skills.** Each is a `SKILL.md` in a folder. Claude Code gets the folder as a plugin, which costs almost no extra tokens; its settings folder would bring some twenty other skills along. Phonic and Gemini see the names and read one with the `skill` tool.

**The link to a computer.** Everything a job needs is in one small Go program, `hand`: `hand "what to do"` in a terminal, or `hand mcp` for AI apps without one. Any agent that can run a command can use it, whichever brain hand has: a job goes in as typed words and its end is read off the call, so Claude, Phonic, Gemini and whatever comes later need nothing of their own.

- *The way there.* The computer calls the phone straight over the wifi (port 4263) and, 200 ms later, through the relay at `hand.red9.me`. The first to answer is used. The phone keeps no line open: the relay wakes it with an empty push from Google, and it hangs up a minute after the last computer has left. A phone without Google services has to keep the line open.
- *Linking.* The code from settings has 12 letters and lives ten minutes, for one computer. It proves both ends to each other while they agree on a 256-bit key (X25519 and HMAC). `hand link` also writes a short skill for the agents on that computer.
- *What the relay sees.* Sizes and times. Every message is sealed with AES-256-GCM before it leaves, messages older than five minutes are refused, and the same one is done only once.
- *What a computer cannot do.* Paying always needs a yes on the phone. So does deleting when a computer asked for it, also with the guard turned off, and while such a question is open no job is taken from a computer.

**Phonic or Gemini, the same hand.** Both get the same tools, the same rules and the same talk so far, so they can be swapped in the middle of a call. What one of them lacks, the phone makes up for:

- Phonic cannot see. Every picture it asks for (the screen, a photo, a PDF page) is put into words first, by `gemini-flash-lite-latest` on the free Gemini key, or by the second ai when there is no such key. Buttons come with their colour and exact place, so it can tap them.
- Gemini has no setting for speed, and sends its sound hardly faster than it is spoken. The phone plays it faster while enough of it is waiting, so a long answer never stutters but is only partly quicker.
- "Waits for you" is a word for Phonic and a number of milliseconds for Gemini (`Match.patience`).
- Not the same: Gemini starts a new line with the last 45,000 letters of the talk and Phonic with 100,000, because a free Gemini key takes 65k tokens a minute. And only Phonic can listen and speak for Claude in other languages.

**Staying one call.** Phonic keeps a broken line for about 30 seconds and Gemini a finished one for two hours, so inside that hand picks up the very same session. After that the new line gets `Past.kt`: every word both of you said, every step and its result. Only old screens are left out.

**Memory model.** [mdbr-leaf-ir](https://huggingface.co/MongoDB/mdbr-leaf-ir) by MongoDB, Apache-2.0, packed by `tools/leaf.py` and run in plain Kotlin. On 24 questions over 300 real notes it put the right one first 14 times (EmbeddingNandi-450M, 279 MB: 17; EmbeddingGemma-300M, 197 MB: 15; blink-8M, 8 MB: 7).

## Get it

[fdroid.red9.me/hand](https://fdroid.red9.me/hand). Through F-Droid, updates come by themselves, but hours later. hand also looks for a new version itself each time it is opened (`Update.kt`) and installs it when you tap update. Most real phones still block the accessibility switch until you allow it once, see "First run" below. `~/i/fdroid/publish` puts a new version there.

## Build

Needs JDK 17+ and the Android SDK (platform 35). Android 13 or newer on the phone.

```sh
echo "sdk.dir=/path/to/android/sdk" > local.properties
./gradlew assembleRelease
```

A release build never has a key inside, so it is safe to publish. It is signed with the key named in `~/.config/hand/signing.properties` (`file`, `password`, `alias`), or the debug key if there is none.

First run: turn on "hand" under accessibility. If the switch is grey, tap it once and close the warning (this makes the menu item appear), open the app's info page, tap ⋮, then "allow restricted settings". Then copy your keys and tap paste:

```
GEMINI_KEY=
PHONIC_KEY=
BRAIN_URL=https://your-openai-compatible-server/v1
BRAIN_KEY=
OWNER=your name
```

One voice key and the brain are enough. The same lines in `local.properties` go into debug builds, to save typing while testing.

## Good to know

- Everything on the screen while it works goes to the model you picked. Google may use what goes through a free Gemini key to improve its products.
- It tells Android it is an accessibility tool. Without that, Android hides permission pop-ups and some other screens from it. That is fine for your own phone, but the Play Store would not accept it.
- Before a tap that pays or deletes it asks you. In apps that are only a picture, like games, it has to say what is written on the button first, and the same check runs on that. This rests on Claude reading the picture right.
- It cannot get past a PIN, a fingerprint or an app that blocks screen readers. It asks you to do that part.
- Test builds listen for `adb shell am broadcast -n me.red9.hand/.Poke --es say "turn the torch on"`. Release builds do not.
