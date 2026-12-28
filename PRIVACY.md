# Privacy Policy — Marmalade TTS

_Last updated: 2026-12-26_

**In short:** Marmalade has no server and collects nothing about you: no
analytics, no tracking, no ads, no accounts. On-device voices work offline,
and the text they read stays on your phone. The app goes online only when
you ask it to: to download a voice, to read a web page you share, or to
send text to a cloud voice provider, if you set one up, which then handles
it under its own privacy policy.

## What stays on your phone

- **Your settings and voice choices**: aliases, effect presets and which
  apps use which alias, in app-private storage.
- **Text read by an on-device voice** is turned into speech on the phone
  and never sent anywhere.
- **Your cloud API keys** are stored encrypted, with a key held by
  Android's Keystore. They are sent only to the provider they belong to.
- **Backups:** nothing goes into Android's cloud backup. Android's
  phone-to-phone transfer can copy your settings and aliases to a new
  phone, but never your API keys.
- **The playback notification:** while Marmalade reads aloud itself (the
  Speak screen, reader mode, shared text), its notification shows the first
  40 characters of the text, only while it plays and the phone is unlocked.
  Paused, or on the lock screen, it shows only its status, such as
  "Speaking" or "Paused".

## Cloud voice providers (optional)

Marmalade can also speak through third-party cloud providers, currently
**Venice AI** and **OpenAI**. No text is sent until you open Cloud voices,
accept the disclaimer, add your own API key for a provider and choose one of
its voices. Adding an API key contacts the provider to get a list of
supported voices.

**When a cloud voice speaks, the app sends that provider, over HTTPS:**

- **The text to be spoken**, in full.
- The voice, model, speed and audio format.
- Your API key for that provider.

To list the voices, the app also asks the provider which models and voices
your account can use.

**That data is handled by the provider under its own privacy policy and
terms, not this one**: what it logs, how long it keeps it, and whether it
trains models on it. Please read them before you use a cloud voice:

- Venice AI — <https://venice.ai/legal/privacy> and <https://venice.ai/legal/tos>
- OpenAI — <https://openai.com/policies/privacy-policy> and <https://openai.com/policies/terms-of-use>

**We are not affiliated with or endorsed by these providers.** Marmalade
connects to them with your key and your account. Their names and trademarks
are used only to identify the service you are connecting to. We receive nothing from
them, can't see how you use them, and can't ask them to delete data for
you: ask the provider.

**Which text goes to a cloud voice.** Only text you chose a cloud voice
for: a language whose primary alias is a cloud voice, an app you set to
one, a cloud voice you pick in Marmalade, or a cloud alias another app
picks from its own voice list. That includes what those apps ask Android to
speak: your ebooks, your messages, what a screen reader reads. A cloud voice
never stands in for an on-device voice. If you want nothing to leave your
phone, use only on-device voices. The app labels cloud voices wherever they
appear.

## Watermark

Speech made with an on-device voice carries a watermark (Meta's AudioSeal),
a quiet signal meant to be inaudible that a detector can find again. It is
a fixed code meaning "made by Marmalade TTS", the same on every phone, and
carries nothing about you or your device. It is added on the phone,
offline. Cloud voices aren't marked.

## Reader mode (shared links)

When you share a link to Marmalade, it fetches that page to read the
article aloud. Nothing else starts a fetch: nothing loads in the background,
and links inside an article are never followed unless you share one.

- **Only the page you shared is contacted**: that host, and any host it
  redirects to, as a browser would. No favicon service, no image proxy, no
  link unshortener, no third-party "reader" or parsing API.
- **Text only.** The page's HTML is downloaded and the article text is
  pulled out on your phone. Images, videos, fonts, ads and trackers in the
  page are never fetched.
- **Links opened by other apps ask first.** When another app opens a link
  in Marmalade directly, rather than through Android's share menu,
  Marmalade shows the site's name and loads nothing until you tap Read.
- **No local addresses, no tracking tags.** Reader mode never opens a link,
  or follows a redirect, to your phone itself or to your home network or
  another private address, and it removes tracking tags such as
  `utm_source` and `fbclid` before loading a page.
- **Nothing is stored.** The article is held in memory only while it is
  open or being read aloud, and is gone when the app's process ends. It is
  never written to disk or kept in any history.
- **We are not told what you read.** The site sees an ordinary page
  request, the same as any visit, and handles it under its own privacy
  policy.

## Other network activity

When you tap to download an on-device engine (in setup or on the Engines
tab), the app downloads that engine's voice-model files and pronunciation
data over HTTPS from:

> **github.com/maxwhipw/marmalade-tts-android-engines** (GitHub Releases)

A download holds voice models and pronunciation data, never code that
runs. Each file is checked against a SHA-256 hash built into the app before
it is saved. Once installed, on-device engines work fully offline.

If you turn on automatic updates (Settings, off by default), an engine or
voice pack you have already downloaded is updated from the same place when
a newer version is available, only on Wi-Fi and never on mobile data.
Nothing new is ever downloaded without your tap.

Once you have opened **Engines → Cloud voices** and accepted its
disclaimer, the app fetches a small list of available cloud providers from
the same repository each time you open that screen, so a new provider can
be offered without an app update. It needs no API key.

These GitHub requests carry no information about you beyond what any HTTPS
file download does. GitHub handles them under
[GitHub's Privacy Statement](https://docs.github.com/site-policy/privacy-policies/github-general-privacy-statement).

**Reporting a bug.** Settings → Report a bug opens GitHub's new-issue page
in your browser with the app version, flavour, Android version and phone
model filled in. GitHub receives them when the page opens; nothing is posted
unless you submit the issue.

Apart from these, a page you share to reader mode, and any cloud provider
you set up, the app contacts no other server.

## Deleting your data

There is nothing on our side to delete: Marmalade has no server and no
account. Everything the app stores is in app-private storage on your phone.
Removing an API key deletes it. Uninstalling the app, or clearing its
storage in Android's app settings, removes everything. Anything a cloud
provider has kept is held by that provider, and has to be deleted through
your own account with them.

## Permissions and why they are needed

| Permission | Why Marmalade needs it |
|---|---|
| `INTERNET` | To download engines from GitHub Releases, to fetch a page you share to reader mode, and, only if you set one up, to reach your cloud voice provider. |
| `ACCESS_NETWORK_STATE` | To tell Wi-Fi from mobile data, so automatic updates (off by default) run only on Wi-Fi. Nothing about your network is sent anywhere. |
| `POST_NOTIFICATIONS` (Android 13+) | For the notice Android requires while the app speaks or keeps the engine loaded, and the app's own notices: a reminder to download a voice after an update, an offer of a voice for a language you read, and a note when another voice spoke for an alias or some text couldn't be read. These never quote the text, except the playback notice's first 40 characters described above. |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | To keep long speech playing with the screen off, with lock-screen and Bluetooth playback controls. |
| `FOREGROUND_SERVICE_SPECIAL_USE` | To keep the voice engine loaded for a while after speaking, so the next request starts fast. On by default ("Smart", 10 minutes); change it under Settings → Keep engine loaded. |
| `WAKE_LOCK` | To keep the processor awake while Marmalade reads aloud itself, so speech doesn't freeze when the screen turns off. Held only while something is speaking or waiting to, and let go when it finishes or you pause. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | To offer a prompt asking Android not to pause speech when the screen sleeps. It is optional; you can decline it. |

The app does **not** request `QUERY_ALL_PACKAGES`. When you choose which
apps use an alias, it lists only apps with a launcher icon, and that list
stays on your phone.

## Children's privacy

Marmalade collects no data from anyone, including children, and has no ads
and no in-app purchases. The optional cloud providers have their own age
and account rules.

## Changes to this policy

A changed policy is published in the app repository with a new "Last
updated" date.

## Contact

Questions about privacy can be sent to:

> **marmalade@posteo.com**

You can also report any behaviour that contradicts this policy through
the project's security disclosure process (see [SECURITY.md](SECURITY.md)).
