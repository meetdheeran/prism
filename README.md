# Prism

A free, Siri-style assistant that gives you control of your phone and a new way to customise it: a Liquid-Glass assistant, control center and Dynamic Island for Android 12, built for a OnePlus 7. Kotlin + Jetpack Compose, no root, bring your own AI key (Gemini, Groq or Claude).

**Releases:** `v1.0` is the first complete build (assistant, control center, island, reminders, writing tools). `v2.0` adds the iOS-27 lens looks, the glass icon and Claude. `v3.0` adds the Nothing look, the always-on display, a free Gemini key setup and the split island.

**New on `main` since v3.0:** the island moved into the notch. It can show several things at once, answers questions right there, and makes widgets for [Morse](https://github.com/meetdheeran/morse), a Nothing-style launcher.

- **Works without internet, to a point**: plain commands are understood on the phone itself, with no key and no connection, and run instantly when you are online too
  - `call dad`, `call dad on speaker`, `put it on speaker`, `speaker off`, `hang up`, `answer`
  - `send a text saying when will you arrive to the party to my friend Rahul`, `text mom I'm on my way`
  - `open Spotify`, `set a timer for 5 minutes`, `set an alarm for 7 am`, `flashlight on`, `pause the music`, `next song`
  - Calls are placed and texts are sent by Prism itself once you turn on **Phone** and **SMS** in Permissions (a text is shown for one tap first; switch that off in Settings > Without internet). Without those switches it opens the dialer or a draft instead
  - Voice works offline when the phone has an offline speech pack; typing always works
  - **Nicknames**: `macha is saved as Karthik`, then `call macha`. Family words already work (`call dad` finds "Appa")
  - **Lists and follow-ups**: `send mom the grocery list` and Prism asks "What's on the grocery list?"; the next thing you say is the message
  - **Music, Bluetooth, switches**: `play Blinding Lights on Spotify`, `connect to my headphones`, `bluetooth on`, `wifi off`, `volume up`, `mute`
  - **WhatsApp** is the default for messages (say `by SMS` for a normal text, or change it in Settings > Hands-free). Prism opens the chat and presses Send itself (accessibility switch, unlocked phone); WhatsApp holds the message until you are back online. A normal text with no signal is kept and sent when signal returns
  - **"Hey Prism" in your pocket** (Settings > Hands-free, off by default): an offline wake word that listens with the screen off, then answers out loud and asks yes or no before sending. Costs battery; the first build downloads its 40 MB model
  - **Unlock by itself** (off by default): with your PIN saved (encrypted, on the phone only) Prism wakes the phone, unlocks, finishes the request and locks again. Anyone who can say the wake word near the phone can then make it act, so it is your call
  - Anything else (questions, the screen, the web) still needs a connection, and Prism says so
- Chat with **Gemini**, **Groq** or **Claude** using your own key (stored in the Android Keystore, never shown again)
- Voice in/out, conversation mode, phone actions via tools (apps, alarms, reminders, calendar, music, toggles)
- **Screen / photo / document understanding**, text-selection writing tools, share target
- **Dynamic Island in the notch**: with Prism's accessibility switch on, a black tab grows out of the camera cutout, above the status bar, so tapping it never opens the notification shade
  - Music, calls, timers, downloads and charging can be live at once: swipe sideways to switch, pull down to open the app
  - Tap during music for a wide music card
  - Hold to ask a question; the short answer shows right in the island
  - Tap a call for Mute, Speaker and Hang up; a timer for its Pause / +1 min buttons; a route for the next turn and arrival time
  - Hold a message as it slides out to answer it: quick replies, or say it and check it before it goes
  - "Send this to Mom?" is asked right in the island, with the message shown
  - Dots while an app uses the camera or mic, pops for Silent / Vibrate / Do Not Disturb, and an output switch on the music card
  - Shows Morse's face check
- **Always-on display** with album art and charging dots
- **Control center** over any app, with an OpenGL refraction backdrop
- Editable **memory** and history, all on the phone
- Optional **Shizuku** for the switches Android reserves for the system

Build: `.\gradlew.bat assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`. After a reboot run `tools\shizuku-start.ps1` with the phone plugged in. `tools\keep-awake.ps1` keeps the laptop and a plugged-in phone awake until you press Ctrl+C.

## Screenshots

Taken on the OnePlus 7 with the current build, everything shown working.

| Home (Nothing look) | Chat with Claude | Same chat, Glass look |
|---|---|---|
| ![](docs/screenshots/01-home.png) | ![](docs/screenshots/02-chat.png) | ![](docs/screenshots/03-glass-look.png) |

| Settings: look, signal colour, glyphs | The island in the notch (charging) |
|---|---|
| ![](docs/screenshots/04-settings.png) | ![](docs/screenshots/05-island-notch.png) |
