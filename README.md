# hand

An Android app that uses your phone for you. You talk to it like a phone call, or type, and it taps, types, scrolls, reads and swipes in any app while you do something else.

- **Live call over every app.** Tap the floating button and talk. It answers out loud, does the job in the background and tells you when it is done. You can interrupt it, add to a job, or say stop.
- **Two minds.** A fast voice (Gemini Live or Phonic) does the talking. A second model that sees the screen (any OpenAI-compatible server, SubQ by default) does the tapping and the long jobs, so the talking never stalls.
- **Floating button.** Tap for talk, mute, type, attach, words and stop. Hold to start or end a call. Drag it anywhere.
- **Its words, one line high.** Beside the button. Scrolls by itself, drag to read back, tap for more lines, or turn it off.
- **Pictures and files.** Attach them from anywhere, or share them to hand from another app.
- **Asks first** before paying or deleting something you did not ask it to delete.

## How it works

```
your voice ⇄ Gemini Live / Phonic ──do_task──▶ Worker (SubQ) ──▶ Hands ──▶ any app
                    ▲                              ▲              │
                    └──── [task finished] ─────────┴── Eyes ◀─────┘
```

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
| `Worker.kt` | the loop that does whole jobs |
| `Voice.kt` | the call: microphone, speaker, Gemini and Phonic |
| `Orb.kt` | everything that floats |
| `MainActivity.kt`, `Ui.kt` | the app itself, and its look |

Plain Kotlin and Android views. The only libraries are OkHttp and coroutines. The app is under 1 MB.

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
