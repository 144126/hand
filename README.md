# hand

An Android app that uses your phone for you. You talk to it like a phone call, or type, and it taps, types, scrolls, reads and swipes in any app while you do something else.

- **Live call over every app.** Tap the floating button and talk. It answers out loud, does the job in the background and tells you when it is done. You can interrupt it, add to a job, or say stop.
- **One mind.** Phonic 1.1 does the talking and the tapping. Gemini Live takes over by itself if Phonic drops or runs out of credit. A second model for the screen work is there as a switch, off by default.
- **Or Claude Code thinks.** Signed in with your own Claude plan, running right here on the phone, no computer needed. Phonic is then only its ears and mouth.
- **Floating button.** Tap for talk, mute, type, attach, words and stop. Hold to start or end a call. Drag it anywhere.
- **Its words, one line high.** Beside the button. Scrolls by itself, drag to read back, tap for more lines, or turn it off.
- **Pictures and files.** Attach them from anywhere, or share them to hand from another app.
- **One long talk.** Hang up, drop, restart or change the voice: the next call carries on from the last word.
- **Waits by itself.** For an install, a download or a reply it keeps watching while you do other things, then finishes the job, even with the call off.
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
| `Tools.kt` | the one list of tools, in the shape each API wants |
| `Past.kt` | the whole talk, word for word, given to each new line |
| `Later.kt` | watches for slow things and wakes the job up again |
| `Memory.kt`, `Near.kt`, `Leaf.kt` | long memory: the notes in SQLite, what they mean in a flat file of 804 bytes a note, and the 17 MB model that works the meaning out |
| `Voice.kt` | the call and the job: microphone, speaker, Phonic and Gemini, one step after another |
| `Claude.kt` | Claude Code on the phone: getting it, signing in, running it, and the live voice made of it and Phonic |
| `Worker.kt` | the second model, only when it is switched on |
| `Orb.kt` | everything that floats |
| `MainActivity.kt`, `Ui.kt` | the app itself, and its look |

Plain Kotlin and Android views. The only libraries are OkHttp and coroutines. The app is about 16 MB, nearly all of it the memory model.

**Claude Code on the phone.** Anthropic makes no Android build, but its Linux build runs as it is: Android is Linux underneath. `Claude.kt` downloads it from Anthropic's own npm package when you ask for it (165 MB, 350 MB unpacked), checks it against Anthropic's fingerprint, and never changes it. It is not part of this app. Four things make it work:

- Android refuses to start a program that an app has downloaded, but it does let an installed program load one. So the app carries `libmusl.so`, the loader every small Linux has (musl 1.2.5 from Alpine 3.22, MIT, licence in `assets/musl-licence.txt`), and starts Claude Code through it.
- Android has no `/etc/resolv.conf`, so Claude Code cannot look names up. `Door` is a tiny proxy on the phone, behind a password made at each start, that does it the Android way and passes the sealed bytes on.
- Android blocks a few Linux calls. Claude Code copes with that by itself on ARM phones. On Intel-type devices (the emulator, Chromebooks) `shim/shim.c` turns the old calls into their newer twins.
- Everything goes over one pipe: your words in, its words out, and hand's own tools as an MCP server on that same pipe. No port is open for them.

It signs in on Claude's own page in your browser; the sign-in is kept by Claude Code in hand's private folder. Phonic gets a prompt that keeps it silent and one tool, `pass_on`, that it calls whenever you have spoken; each sentence Claude writes goes to Phonic's `say`, which reads it word for word. Sound that hand did not ask for is dropped. To the rest of the app this is one more live voice (`Thinker`), so the money and delete check, waiting, stopping and typed jobs are the same code. If your plan runs out or Claude cannot be reached, Phonic or Gemini takes the job over. Unused, it stays up for ten minutes, then gives its memory back.

**Staying one call.** Phonic keeps a broken line for about 30 seconds and Gemini a finished one for two hours, so inside that hand picks up the very same session. After that the new line gets `Past.kt`: every word both of you said, every step and its result. Only old screens are left out.

**Memory model.** [mdbr-leaf-ir](https://huggingface.co/MongoDB/mdbr-leaf-ir) by MongoDB, Apache-2.0, packed by `tools/leaf.py` and run in plain Kotlin. On 24 questions over 300 real notes it put the right one first 14 times (EmbeddingNandi-450M, 279 MB: 17; EmbeddingGemma-300M, 197 MB: 15; blink-8M, 8 MB: 7).

## Get it

[fdroid.red9.me/hand](https://fdroid.red9.me/hand). Through F-Droid, updates come by themselves. Most real phones still block the accessibility switch until you allow it once, see "First run" below. `~/i/fdroid/publish` puts a new version there.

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
- It cannot get past a PIN, a fingerprint or an app that blocks screen readers. It asks you to do that part.
- Test builds listen for `adb shell am broadcast -n me.red9.hand/.Poke --es say "turn the torch on"`. Release builds do not.
