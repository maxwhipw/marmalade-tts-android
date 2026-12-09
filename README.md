<p align="center">
  <img src="assets/mascot_happy.png" alt="Marmalade TTS" width="170">
</p>

<h1 align="center">Marmalade TTS</h1>

<p align="center">
  <a href="https://github.com/maxwhipw/marmalade-tts">🍊 marmalade-tts — the Linux CLI this grew from</a>
</p>

<p align="center">
  <b>Fast, natural, private text-to-speech for your whole phone. Works offline.</b>
</p>

<p align="center">
  <img alt="status" src="https://img.shields.io/badge/status-2.0.0-F5A623">
  &nbsp;<img alt="source" src="https://img.shields.io/badge/source-MIT-3DA639">
  &nbsp;<img alt="binary" src="https://img.shields.io/badge/APK-GPL--3.0--or--later-blue">
  &nbsp;<img alt="privacy" src="https://img.shields.io/badge/privacy-on--device_by_default-2EA44F">
</p>

<p align="center">
  <a href="https://f-droid.org/packages/app.marmalade.tts/">
    <img alt="Get it on F-Droid" src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png" height="75">
  </a>
</p>

---

Marmalade TTS gives your phone a voice worth listening to. Set it as your
system text-to-speech engine and every app that reads aloud, from screen
readers to e-readers to chat apps, speaks through Marmalade. Android TTS is
usually a choice between Google's data-hungry default and robotic FOSS
engines; Marmalade is the missing middle: neural voices that actually sound
human, private by default.

## Features

- **Natural neural voices.** High quality voices from speakers who agreed to speech synthesis
- **Fast.** Speech responds quickly even on modest phones
- **Private by default.** Everything runs on your device
- **Optional cloud voices.** From private third parties with your own API key (Venice.ai)
- **Per app voices.** Route each app to its own voice
- **Speaks 8 languages.** Detects what language is being read.
- **Accessible.** TalkBack supported and designed to meet WCAG 2.1 AA
- **Voice effects.** 22 voice effect presets plus an editor to make your own
- **Free, open source, no ads, no accounts**

Marmalade implements Android's standard text-to-speech interface, so it is a
drop-in replacement for Google or Samsung TTS. Aliases tie a voice to speed
and effect settings; route apps to aliases and your e-reader can speak in one
voice while your chat app uses another. A foreground playback service reads
long text reliably with the screen off, with lock-screen and Bluetooth
controls, and you can share text from any app or use the system "read
selection" action.

## Screenshots

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/01-speak.png" alt="Speak screen" width="240">
  &nbsp;<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02-reader.png" alt="Reader mode" width="240">
  &nbsp;<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/06-effects.png" alt="Effect editor" width="240">
</p>

## Install

- **[F-Droid](https://f-droid.org/packages/app.marmalade.tts/)** — the
  recommended way to install: reproducible builds and automatic updates.
- **[GitHub Releases](https://github.com/maxwhipw/marmalade-tts-android/releases)** —
  grab the latest `fdroid`-flavor APK and install it.
- **[Obtainium](https://github.com/ImranR98/Obtainium)** — add
  `https://github.com/maxwhipw/marmalade-tts-android` as an app source
  and you'll get updates automatically as new versions are tagged.

After installing, enable it as the system voice under **Android
Settings → Accessibility → Text-to-speech output → Preferred engine**
(path varies slightly by device).

## Engines

Marmalade includes no built-in voice: setup downloads an engine for your
language from hostnames pinned in the catalog into app-private storage,
and from then on it speaks offline. Add or remove engines anytime from
the **Engines** tab. Cloud voices are
strictly opt-in: add your own API key for a provider (Venice.ai and
OpenAI ship in the list) and mind that only the provider you configure
ever sees your text. Details in [PRIVACY.md](PRIVACY.md).

## License

Marmalade's own source code is MIT licensed and contains no GPL code. The
published app also contains the espeak-ng phonemizer, compiled from source,
so the app you install is distributed under GPL-3.0-or-later. Engine
downloads carry models and pronunciation data only. Every third-party
license is browsable inside the app at **Settings → About → Open-source
licenses**, and in [NOTICE.md](NOTICE.md) / [LICENSES/](LICENSES/).

## Related projects

- **[marmalade-tts](https://github.com/maxwhipw/marmalade-tts)** — the Linux CLI ancestor: daemon mode, scripting-first, multi-engine.
- **[marmalade-android](https://github.com/maxwhipw/marmalade-android)** — the OpenClaw AI assistant client it shares its mascot and visual language with.
