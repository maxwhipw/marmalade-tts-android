# Marmalade TTS — vocabulary

The words this project uses for its own concepts, and what each one means.
Use these terms in code, docs, issues and UI text, so a user, a contributor
and an agent all mean the same thing. [REPO-MAP.md](REPO-MAP.md) says
*where* things live in the code; this file says *what they are*.

When a new concept appears, or a word starts meaning two things, add or fix
its entry here in the same change.

## Speech

- **Engine.** A text-to-speech model family the app runs on the phone:
  Pocket (English, plus one engine per Pocket language) and VITS Marmalade,
  plus cloud voices (`cloud-api-v1`). Code: `EngineDescriptor` in
  `install/EngineCatalog.kt`. The UI
  names each by its short name (`displayName`: "Pocket TTS", "Pocket TTS German");
  the version or date (`releaseName`) shows only under About on the
  engine's detail screen (#85). Nothing keys on either: code uses the id.
- **Credit line** (#301, Max 2026-12-05). What a Pocket engine says about
  itself on its card, in its install and details dialogs and on its page, in
  place of a tagline and a description: who made the model and how many
  voices this build offers on it: "Text to speech engine by Kyutai with 4
  voices" on the card, under its "Pocket TTS" line, "Pocket TTS, a text to
  speech engine by Kyutai with 4 voices" elsewhere (q21, #371). It
  claims nothing about which languages the engine speaks or how well. Code:
  `EngineIntro.Credit`, the count `EngineVoiceCount`.
- **Pocket language.** One of Kyutai's per-language Pocket models (German,
  French, Spanish, Portuguese, Italian, Dutch), shipped as its own engine,
  "Pocket TTS German" (`pocket-tts-de`) (#68). Also two **community Pocket
  languages**, Pocket models others trained in the same layout: Saryps Labs'
  Hindi (`pocket-tts-hi`) and takuma104's Japanese (`pocket-tts-ja`), each
  with **own voices** (`PocketOwnVoice`: consented presets with their own
  credits, #172). Each offers only the voices recorded in its language
  (the own-language rule); its **default voice** is its featured voice, else
  its first in rank order, an interim until Max's picks (#205). Code:
  `PocketLanguage` in `data/PocketLanguages.kt`.
  "Pocket" alone means the English one.
- **Small Pocket.** One of Kyutai's small English Pocket models (18M, 7M or
  2M parameters), run by the same Pocket engine as its own engine
  (`pocket-tts-en-small`), planned as the small English engine Kitten was
  (#219).
  **Size** means which of the three; the app downloads one, picked by
  `SmallPocket.SIZE`. Developer mode only for now; never carries a voice
  encoder. Code: `data/SmallPocket.kt`.
- **Shared voice.** A voice of the one set the Pocket engines draw from
  (#175): one consented reference recording, shipped once as a **voice
  latent** and turned into an engine's voice by that engine's speaker
  projection. Same key, name and credit wherever it is offered. The set is
  data-curator's voice library (`ready` voices), synced by
  `scripts/voice-library/sync_library.py`. Code: `SharedVoices` in
  `data/SharedVoices.kt`. "Shared" is the code's name only: in 2.0.0 each
  voice is offered by its own language's pack (below), so in prose and to Max
  say **library voice**, never "shared", and don't treat it as a drift check
  on other engines.
- **Own-language rule** (#259, Max 2026-11-23, for 2.0.0). **Each voice is
  offered only by the engine of the language its reference clip is recorded
  in** (his standing heuristic: a voice's cloning reference clip must be in
  the language of its target engine). Ramone, recorded in English with a
  German accent, is an English Pocket voice; Rita, a Spanish speaker, is
  Spanish Pocket's; a voice whose language has no Pocket engine is offered
  nowhere. Why: each voice has to clone properly, so what the app produces
  really is the consented person's voice. On another language's engine a
  voice may not clone well (a wrong accent, not sounding like them), which
  would misrepresent the person and defeat the purpose of consent. It also
  means each voice is checked on the engine it actually runs on, and each
  engine can be tuned for its own voices. A voice an engine stopped offering
  is a retired voice on that engine, moved to the engine's own voice of the
  same gender. Code: `SharedVoices.offers`, the one place **cross-language
  use** (a voice on another language's engine, with its speaker's
  **accent**, which the pickers would show) comes back after 2.0.0, per
  voice x engine with evidence from the voice roster. For that, each
  engine's order still puts **native** speakers first, then the
  **accent-region tier** (#184: Ramone's `en-DE` right after German's
  natives), then **related languages**, then the rest.
- **Held-back voice** (#261, Max 2026-11-27). A voice its own language's
  engine doesn't offer *yet*, though the own-language rule would: German
  offers only Thorsten in 2.0.0, on the engine fine-tuned on his recordings,
  and Kerstin comes later. Hidden by data, not deleted: its latent, credit
  and gains still ship, and an alias on it moves to the engine's fallback
  like a retired voice's. Code: `PocketLanguages.ONLY_VOICE_KEYS`, read by
  `SharedVoices.offers` (and the voice roster's `plan.py`, the audition
  samples' `render.py prune`).
- **Hidden language** (#264, Max 2026-11-27). A language whose on-device
  engine or voice pack the app offers nowhere for now, developer mode and
  both flavours included: Hindi (Pocket Hindi, waiting on consented voices
  and a better model) and Chinese (the Chaowen pack, until Max decides after
  data-curator's research). Hidden by data, not deleted: the engine, pack,
  records and retirement rows stay, and a retirement onto a hidden voice is
  held (an alias on a Kokoro Hindi or Mandarin voice keeps it, and speaks
  nowhere). Unlike a
  held-back voice, nothing moves. Code: `data/HiddenLanguages.kt` (one line
  per language), read by `scripts/hidden_languages.py` for release-smoke,
  `render.py prune` and the voice roster.
- **Blocked voice.** A voice data-curator marks `blocked`: it is never
  added. Every share-alike or copyleft voice is one (Max's ruling, 2026-11-21,
  #253), as are voices ruled out for other reasons (Mary, by Max on
  2026-11-18, who the labs still show, marked; the app dropped her in #269,
  with Kathleen as English's default for women). A licence that can't ship (share-alike,
  non-commercial by the commercial-use practice, or no-derivatives, #254)
  also keeps a voice off the labs. Code: `scripts/voice-library/licences.py`,
  `ShareAlikeVoicesTest`.
- **Held voice.** A voice the app already carries that data-curator doesn't
  mark `ready` (pending-max, or blocked): Max hasn't cleared it, so 2.0.0
  doesn't ship it (Max, 2026-11-27, #274: a release carries only the voices
  he has cleared). Held, not deleted: it stays in code, listed with its
  status and reason in `scripts/voice-library/config.json`'s `held`, and is
  **withheld**, so no engine offers it, no latent, sample or licence row of
  it ships, and start-up moves an alias on it to the engine's voice of the
  same gender (else its default), like a retired voice. Clearing it is a
  data flip (drop the entries, resync, rebuild the latents). A kept voice
  that isn't `ready` (FM44) is only `withheld`. New voices come in through
  that file's `add` list instead.
- **Withheld voice** (#203, #274). One switch per voice in config.json's
  `withheld` (key -> why): offered by no engine (`SharedVoices.offers`, via
  the generated `VoiceLibraryData.withheld`), no latent, no audition sample,
  no licence row. Every held voice is one; so are voices parked for other
  reasons (Jenny, Ritsu, Hindi's Rasa), and every voice whose clone Max rated
  "no" in the native-voices lab (#276), but three he cleared afterwards
  (Kathleen, Kurage, Ei).
- **Consent trail** (#276, Max 2026-11-27). Each shipped voice's link to the
  data-curator record behind it: its `record` in data-curator's 2.0.0
  release list, at a `ship` row (`VoiceLibraryData.consentRecords`), or a
  documented exception in config.json's `consent_exceptions`. data-curator
  curates the voices; the app ships exactly its list and judges no consent.
- **Grace-period bridge.** Kokoro's Siwis in 2.0.0 (Max, 2026-11-27, option
  b): she keeps speaking for screen-reader users who already have Kokoro,
  and what already named her still resolves to her, but she is never offered
  as a voice to pick (no picker lists a removed engine's voice). Pocket
  French's Siwis is a held voice.
- **Voice.** One speaker an engine can speak as, e.g. Pocket "Kathleen" or the
  VITS pack "Chaowen".
- **Locked level** (#232). How lively a Pocket voice sounds, its
  *expressiveness*: Pocket's sampling temperature, one of 0.3, 0.5, 0.7 or
  1.0. It isn't a setting: each voice is locked to the level Max picked by
  ear as closest to its speaker, the same on every Pocket engine, and a voice
  without a pick speaks at 0.3. Up to 1.3.x an alias's Expressiveness slider
  set it; the value saved on an alias is ignored now. Code: `PocketTemperature`
  and the generated `PocketVoiceTemperatureData` in `engine/pocket/`
  (`scripts/voice-roster/temperatures.py`).
- **Preview line.** The short sentence a voice preview speaks, "Hello, I'm
  Alba." or its equivalent, in the language the engine speaks with that voice,
  not the app's language (#182). Effect previews use the default voice's
  line. Code: `PreviewLines` in `data/`.
- **Retired voice.** A voice the app no longer offers, mapped to a
  replacement that speaks wherever the old id is still saved (aliases, the
  default voice, apps asking for it by name). Retired for quality (Pocket
  Marius) or for consent: a shipped voice needs its speaker's agreement to
  becoming an app voice, so voices whose speakers never agreed are retired
  (#160). A voice
  can also be retired with its whole engine (a *retired engine*). The
  replacement may be on another engine, with fallbacks for an install that
  lacks it; a move that landed on a fallback remembers its *intended*
  voice and finishes once that is downloaded. Code: `Retirement`,
  `allRetirements`, `liveVoiceId` in `data/RetiredEngines.kt`.
- **Gender default** (#269, Max 2026-11-27). Where a retired voice lands
  with no per-voice pick: its language's Pocket engine, the first voice of
  that engine of the retired voice's gender, else the engine's default.
  English: women Kathleen, men Alba (also the app's default voice). The
  *upgrade flow* (#268) is where people choose again. Code:
  `genderRetirement` (`data/RetiredEngines.kt`), `PocketLanguages.fallbackKeysFor`.
- **Retired engine.** An engine the app no longer offers, downloads or runs,
  but whose ids may still be saved on a phone: Kokoro and Kokoro German
  (#209), and Kitten with Kitten Mini (#235, which also dropped the VITS
  packs that needed espeak-ng). Each of its voices is a retired voice, moved
  to its language's *gender default* (Kokoro's Mandarin to the Chaowen
  pack), and its download is deleted on start. Code: `RetiredKokoro`,
  `RetiredKitten`, `genderRetirement` and `RetiredEngineFiles` in `data/`. Not Venice's
  hosted "tts-kokoro" cloud voices, which stay.
- **Grace period** (#266, Max 2026-11-27, 2.0.0 only; #342, 2026-12-05).
  Kitten and Kokoro voices a **grace user** keeps: a screen-reader user
  (touch exploration or a spoken-feedback service that explores by touch, so
  not Select to Speak) whose alias, default voice or system voice uses one,
  asked at every start while the engine is on disk, with no Pocket engine for
  that voice's language. Their **kept voices** stay off the retirements until
  their **replacement** (a Pocket engine that speaks for the language the voice
  served) is installed or nothing names them; speech in one starts with the
  **grace warning** at most every 10 minutes. Without a screen reader the
  engines go at the update. A kept Kokoro voice is kept as **Siwis**
  (`ff_siwis`, #267), the one Kokoro voice with consent; she reads the phone's
  language. An alias moved onto her is a **stand-in**: it keeps its old
  voice's language and leaves her for that voice's retirement when its own
  language's Pocket speaks (#359). Nobody else can get Kitten or Kokoro. Code: `ScreenReaderGrace`
  (`data/`), `GraceWarning` (`engine/`). 2.0.1 removes it.
- **Upgrade reminder** (#342, Max 2026-12-05). The "major update" notice
  again, silently, every 12 hours while the upgrade intro is due and no Pocket
  engine speaks. Code: `UpgradeReminder` (`service/`).
- **Voices-changed card.** The one-time card after an update that moved
  some of the user's voices off retired ones: which alias (or the default
  voice) now uses what, a way to choose another, and OK, which clears it
  for good (#170). When a new voice needs an engine that isn't installed it
  names it and its size, and says the Engines tab has it (no Download button
  since #270). A move off a voice whose engine left
  the app (#235) gets its own line, not the removal's consent wording.
  In no release yet: the *upgrade flow* replaces it for the update to
  2.0.0. Code: `VoiceChangeCard` in `ui/screen/`.
- **Upgrade flow** (#268, 2.0.0). What an upgrade from 1.3.x or earlier goes
  through: the upgrade notice, an intro screen, setup in *upgrader mode*,
  then "Update completed", whose Next opens the Aliases list. Not a
  "walkthrough": Max ruled out extra screens. Spec: REPO-MAP, "Upgrade
  flow". Code: `ui/upgrade/UpgradeFlow.kt`, `install/AppUpgrade.kt`.
- **Upgrader mode.** Onboarding's setup run for an upgrader: it starts at the
  engine step, has no voice step (#290: aliases keep the voices the update
  gave them, edited afterwards on the Aliases list), and shows only the
  permission steps still missing. It has no Skip: the new engine's install
  can't be skipped, and it ends at "Update completed" only with an engine
  installed (#287). Code: `OnboardingViewModel.startUpgrade`.
- **Display name / published name** (#381, Max 2026-12-08). A voice's display name is what the
  pickers, setup and its audition sample call it; its published name is the one its recording was
  published under, which the credits keep. They differ for donors published under a handle, a code or a
  description: Sp46 shows as Toby, credited "Sp46 (shown as Toby)". Neither is the voice's **key**
  (`sp46`), which never changes. Ramone, shipped since 1.x, shows as Lukas since #385 (published
  as floyd2026). Code: `SharedVoice.displayName` / `publishedName`; config.json `name_overrides` /
  `published_names` / `sort_names`; `renameAutoNamedAliases` for aliases named after a renamed voice.
- **Alias.** A user-named bundle of a voice, a speed and an effect, e.g.
  "Steady narrator". Apps and the reader speak through aliases, not raw
  voices: other apps see the aliases, each by its own name, as the engine's
  voices, and no bare voice (#343). In code it is `VoiceAlias`; the UI components call it a
  *persona* (`PersonaSheet`, `PersonaRow`). Every alias speaks **one
  language** (#319, Max 2026-12-03 22:00): an on-device alias its voice's,
  a cloud alias the one in its editor's Language row. The same cloud voice
  in another language is another alias, a **copy** ("Nova · German"), made
  by the editor's "Copy for another language" or by the one-language update
  (REPO-MAP, "Who speaks").
- **Engine alias** (#357, Max 2026-12-06). The alias each downloaded engine
  (a Pocket engine, a VITS pack, a grace engine while kept; a kept Siwis one per
  language she still answers for) always has: made
  at its install, and at start-up for engines already on the phone, named
  after its first voice (the one setup lists first), only for an engine the
  pickers offer; setup's voice step edits it while nobody has touched it.
  No alias is locked:
  when a delete or a new voice leaves a downloaded engine with none, a fresh
  one is made at once. Not a stored label, just the rule (REPO-MAP, "One
  alias per downloaded engine").
- **Primary alias** (#319, Max 2026-12-02). Each language's own: the alias that
  speaks text in that language when the app has none of its own. An alias
  alone in its language is its primary by itself. A cloud alias is one only
  where the user switched it on, and can be switched off again. The UI
  marks it with a ★ tile on the card's routing strip, beside its "all
  unrouted apps" line (#337; TalkBack: "Primary for German, …"). Setup creates the first one from the voice the user picks, named
  after it ("Alba"), #87. Code: `PrimaryAliases`, `PrimaryAliasRepository`.
- **Main alias** (#319). The alias for what carries no language (Speak's
  opening alias): the phone language's primary, else English's, else the
  first primary in the list. Not a word the UI uses. Code: `PrimaryAliases.main`.
- **Offline fallback.** The on-device alias a cloud alias names to speak for
  it in other apps when its provider can't; "Automatic" when none is picked.
  The other way round never happens: a cloud voice is never a fallback or a
  stand-in for anything (Max 2026-12-03, #325). It speaks only text in a
  language it is primary for and text of an app routed to it.
- **Empty alias** (#294, Max 2026-11-30). An alias whose voice can't speak
  on this phone: its language is hidden (a 1.3.x alias on a Kokoro Hindi or
  Mandarin voice), the build has no such voice and nothing replaces it, or
  its engine (or VITS pack) isn't downloaded. One definition,
  `emptyVoiceOf` (`data/EmptyVoice.kt`), judges the voice that would speak
  (`liveVoiceId`), so a screen-reader grace user's Kokoro aliases, which
  speak as Siwis, are not empty. An empty alias is marked (a note on its
  card and in its editor, with "Pick a voice", or "Download" when its
  engine isn't downloaded; a dot on the Aliases tab), is never made primary,
  can't be picked to speak with (Speak's sheet, the reader's dial: "No
  voice", disabled, #346; Speak's row says "No voice" when nothing in play
  can speak, #364; the reader and shared text never read with one either,
  and with no voice at all offer "Tap to install a TTS engine", #368), and
  system TTS won't load its voice for another app. #288's "voice
  missing" after an import is the same state. A system-TTS request routed
  to one is spoken by a *stand-in* (#302C, #302E, a *fall-back*, with a silent
  notice at most every 6 h), always on-device: `SpeakerResolver`'s rows a to
  e. Text in a language with no voice of its own has ONE stand-in for
  all of it, short or long, the same voice apps are told reads it (#370:
  the phone's languages' primaries first, same alphabet first). With none, the request fails and posts "<alias> has no voice" (#302B).
- **Speech attempt** (#302). A system-TTS synthesis request with text, from
  another app. What makes the speech notices come back: the upgrade notice
  while the upgrade intro is due, "<alias> has no voice", and the silent
  fall-back and "couldn't read some text" (#295) notices, and the *download hint*. In-app speech isn't one. Code: `service/SpeechNotices.kt`.
- **Download hint** (#334, Max 2026-12-05). The silent "Looks like you're
  reading Italian" notice: a clear paragraph (the 30-letter evidence rule) in
  any language the app recognises, English included (#339), with no voice for
  it, was read by a voice of another language, accent and all, and the catalog
  has that language's engine. At most every 6 h across languages; a
  per-language "Don't remind me" turns it off. Short foreign bits ("Bonjour")
  never trigger it. Code: `SpeakerResolver.downloadHint`, `service/SpeechNotices.kt`.
- **Readable text** (#295). The part of a text a voice can read: the scripts
  it reads (Latin for most, kana, Han and Latin for Japanese) and numbers.
  The rest is *skipped text*; a text with letters and none readable is
  *unread text*, which is silence, no error, and the silent "couldn't read
  some text" notice for system TTS. Decided by the text and the voice that
  finally speaks, never by the request's language. Cloud voices and the grace
  period's voices read everything. Code: `preprocessing/ReadableText.kt`.
- **No-voice line** (#327, Max 2026-12-04). What a screen reader that is on
  (a spoken-feedback accessibility service that explores by touch, so not
  Select to Speak on its own) hears instead of silence when its text is *unread text* everywhere here (or
  *Nobody* may read it): "TalkBack requested a language with no voice set up",
  the screen reader's name in it, said by the phone language's primary (else
  the first primary, on-device before cloud) in its own language, where we
  have the line in that language (the 8 app languages, German and Dutch). Never an error; the "couldn't read some
  text" notice still posts. Not when the text's language has a voice set up
  that couldn't speak this time. Code: `service/NoVoiceLine.kt`,
  `SpeakerResolver.noVoiceLine`.
- **Online-voice line** (#335 B2, Max 2026-12-05). The second spoken line:
  "TalkBack requested a language whose online voice isn't available", when
  the text's alias is a cloud voice that can't be reached (offline, or its
  call failed) and no voice on the phone can read the text's letters (one
  that can reads it, with its accent if it's another language's). Said by the
  same voices as the *no-voice line*, never the cloud voice that failed.
  Code: `NoVoiceLine.Line`, `SpeakerResolver.unavailableLine`.
- **Script veto** (#335 A, Max 2026-12-05). A script can rule a language out
  even when it can't confirm one: text with no letters of the scripts a
  language is written in, and no Latin letters, is clearly not in it, however
  short (Russian or Korean letters are never English). An app routed to an
  alias hands such text on like clearly other-language text. Latin letters
  rule nothing out. Code: `SpeakerResolver.ruledOut`,
  `ReadableText.scriptsOfLanguage`.
- **Per-app mapping.** An alias assigned to one calling app, so that app
  always speaks in it, except text clearly in a language the alias doesn't
  speak (#319). Code: `AppAliasMapping`. The whole order is in one place,
  `SpeakerResolver`'s KDoc: per-app mapping, a voice the app picked by name,
  the text's language's primary, an installed voice of it, another primary
  that reads the letters.
- **Effect.** Audio processing attached to an alias, such as pitch, reverb,
  echo or a telephone filter: built-ins, plus the user's own copies of them.
- **Pause between sentences.** Silence an alias adds after each sentence, on
  top of the voice's own pause: Natural (none), Short, Medium or Long
  (+0.25, +0.5, +1 s); a paragraph break gets 1.5× as much. Only between
  sentences, never before the first or after the last; scales with speed;
  not for cloud voices (#96, GitHub #10). Code: `data/SentencePause.kt`.
  Not the *speed warning*'s pauses, which are the phone falling behind.
- **Reference clip**. The recording a Pocket voice is read from:
  `mimi_encoder` turns it into the voice's embedding, in-house only
  (`scripts/voice-library/build_latents.py`). Clips are used as they are, and
  never ship (only what the encoder makes of them). The app carries no
  cloning capability (#241): no encoder, no code from audio to a voice; #177
  had removed the unused cloning backend.
- **Voice latent** (#203). A Pocket voice as the APK carries it: the
  reference clip through Pocket's Mimi encoder up to its last layer,
  `[frames, 32]` numbers (~16 KB a voice), the same for every language. A
  language's **speaker projection** (that last layer, `speaker_proj.npy` in
  its download, part of the model) turns it into that language's
  `[frames, 1024]` voice embedding on the phone, so nothing is encoded there
  and a voice change is an app update, never a new download. Downloads from
  before engines release v35 carry each embedding instead
  (`voice_cache/<key>.emb`, or a WAV encoded on first use). A latent decodes
  back to a recognisable copy of the clip, so it carries the recording's
  licence. Code: `PocketVoiceLatents`, `scripts/voice-library/build_latents.py`.
- **Voice roster** (#225). Every voice the app carries, each heard on every
  Pocket engine next to its reference clip, with how many words the engine
  got wrong and whether the render still sounds like that speaker (its
  **identity**: nearer its own clip than any other library voice of the same
  gender). A voice that loses its identity on an engine becomes a stranger we
  have no consent for, so cross-language offers, if they return after the
  own-language rule, follow it per voice x engine.
  Rebuilt by `scripts/voice-roster/run.sh`.
- **Clone drift** (#239). An engine pulling every clone toward its own
  average voice, so different voices start to sound alike. Measured per
  engine as **keep** (the share of the differences between voices that
  survive cloning) and **alike** (how much two different voices' clones
  resemble each other); `scripts/clone-diagnosis/pull.py`. Strongest on
  Pocket Spanish and Portuguese, whose models learned from few voices.
- **Voice gain** (#228, #233). The volume Pocket gives one voice on one
  engine, so every voice speaks at about the same loudness (−14 LUFS).
  Measured by the voice roster, never set by hand (`PocketVoiceGainData`).
  The **limiter** (`PocketLimiter`) after it keeps peaks under −1 dBTP.
- **Voice EQ** (#237). A tone fix for one voice on one engine, picked by ear
  (today Thorsten on German Pocket: +3.5 dB of treble from 3 kHz). It runs
  between the voice gain and the limiter, and the gain is measured with it
  on (`PocketVoiceEq`, mirrored in the roster's `pocketpcm.py`).
- **Expressive voice** *(planned, Forgejo #73)*. One speaker recorded in
  several emotions at several intensities, cloned by Pocket. The app switches
  between the recordings sentence by sentence to match each sentence's
  emotion. To the user it is simply a voice. Not to be confused with a voice
  pack.

- **Watermark.** The inaudible AudioSeal mark on all on-device speech (#163):
  a fixed 16-bit code meaning "made by Marmalade TTS", never a per-device or
  per-user ID. Added last, after speed and effects, on both paths (system TTS
  and the Narrator's writer); cloud voices aren't marked. It's a good-faith
  label: anyone with the public detector can check it, and a determined
  person can strip it. Say "carries the mark", never "is AI" or "is fake".
  Code: `audio/watermark/`.
- **Marking delay.** How long on-device audio waits to be marked before it
  can play, measured on the phone as it runs (`MarkingLatency`). Engines
  allow for it (`MarkingDelay`): a slice still to render counts as arriving
  that much later, so a piece they release can't run dry while its later
  slices are marked.

## Downloads

- **Engine bundle.** An engine's models and pronunciation data, downloaded
  after the user opts in into `filesDir/engines/<engine>/`. It never contains
  executable code. No engine ships inside the APK: setup downloads the
  recommended one. Pocket downloads carry no voices since
  engines release v35 (#203): the APK has them, as voice latents.
- **No built-in voice** (#112, #235, Max 2026-11-18). A fresh install has no
  voice at all; Android's own system voice covers accessibility until the
  user downloads one (English Pocket by default). Until then the TTS service
  reports `LANG_MISSING_DATA` and answers a request with
  `ERROR_NOT_INSTALLED_YET`. Replaces the 2026-08-09 rule "never un-bake
  Kitten". With Marmalade as the system engine and no voice, TalkBack is
  silent (it doesn't fall back on another engine; seen on the 6a), an
  accepted rough edge: no relay, no unasked download. So setup doesn't
  offer the system-engine step to a screen-reader user until an on-device
  voice is installed (#356, Max 2026-12-06). See **First voice**.
- **First voice** (#235). What the phone needs while no on-device engine is
  installed: setup downloads one on a fresh install; after an update, one
  notification names Pocket for the system language (English where Pocket
  has none) and opens the Engines tab. Since #270 nothing on Speak offers a
  download and the notification never downloads. `install/FirstVoice.kt`.
- **Automatic updates** (#270). Opt-in, off by default: updates of the
  engines and voice packs already downloaded, only on an unmetered network
  that isn't mobile data. Off, an update is only offered (Update). Nothing is
  ever downloaded for the first time without the user's tap, and downloads
  start only in setup, on the Engines tab, or as these updates. The switch
  is in Settings and on setup's engine step. `install/AutoUpdates.kt`.
- **Engines release.** A numbered GitHub release (v27, v28, v29 …) that hosts
  the bundles. A new one means new download URLs and checksums in the
  catalog.
- **Voice pack.** A downloadable VITS model for one language or speaker,
  e.g. the Chinese "Chaowen" pack. Code: `VoicePack` in
  `install/VoicePackCatalog.kt`. Unreleased packs (`released = false`) appear
  only in developer mode, and never in the Play build.
- **Pinyin pack.** A voice pack whose model reads pinyin syllables
  (`phoneme_type: "pinyin"`): today only the Mandarin "Chaowen" pack. Its
  text goes through Marmalade's own Mandarin front end with the pack's
  pinyin dictionary. Code: `engine/vits/MandarinPinyin.kt`.
- **User languages.** The languages the app takes the user to speak, in
  order: the app's own language, the phone's whole system language list, the
  enabled keyboards' languages, then any the user added; minus any they
  unticked; English when none. Matched on the primary language (`de-AT` is
  `de`; `iw` is `he`; Cantonese, `zh-HK`, is not Mandarin). One rule shared
  with the STT app (#155). They decide only which engines setup and the
  Engines tab list and recommend; requests from other apps are served by any
  installed engine for their language. Code: `UserLanguages` and
  `UserLanguageRepository` in `lang/`.
- **Languages you speak.** The in-app screen of the user languages: a search
  field over one list, the user languages first, then every other language
  the offered engines speak (design C2, Max 2026-11-07). Ticking adds or
  ticks a language; unticking one the user added removes it; the last
  ticked one can't be unticked. It never changes the system languages. Each
  user language says where it came from: System language, Keyboard or Added
  by you. No row is labelled the main language (Max, 2026-11-08), though the
  first ticked one still leads setup's first voice and the engine order.
  Reached from the "Languages you speak: … · Change" line above the engine
  list in setup and on the Engines tab; per app, in this app's
  DataStore. Code: `LanguagesScreen` in `ui/screen/`.
- **Recommended engine.** The engine setup and the Engines screen put first
  for one of the user languages: one that speaks it natively, then the
  fastest that keeps up on this phone (#99). The list shows the engines for
  the user languages, plus the ones installed and the active one (#155);
  when no engine speaks any of them, the English engines stand in and the
  screen says so. Every other engine waits behind "Show more", for everyone
  (Max, 2026-11-07); developer mode adds the developer engines there. Code:
  `LanguageRecommender` in `perf/`.
- **Quality grade.** How good a voice pack sounds, on one ranked
  scale: Excellent, Good, Basic, Rough. Shown as a four-segment meter;
  TalkBack reads the word. (Engines had one too, on their cards, until #315.) Grades are Max's listening judgement and
  agents never change them. Code: `QualityGrade` in `install/QualityGrade.kt`.

## Builds and distribution

- **Flavor.** `play` or `fdroid`: one app with one feature set, differing only
  in catalog visibility (see CLAUDE.md, "Distribution flavors").
- **Developer mode.** A setting that reveals diagnostic engines and unreleased
  voice packs. It is hidden in the Play build, where it would reveal nothing.
- **Test app.** A release-style build installed beside the store app for
  trying a release on a real phone: `app.marmalade.tts.rehearsal`, labelled
  "(test)", made with a local, uncommitted edit to the smoke-build settings.
  Debug builds install as `.debug` and R8 smoke builds as `.rc`. None of these
  is ever distributed.

## Playback

- **Reader.** The screen that reads a shared web article aloud, paragraph by
  paragraph (a *block*).
- **Alias dial.** The reader's control for who reads an article and how fast:
  a speaking-person icon, with the speed on a badge whenever it isn't 1×
  (#81; #67's dial showed the alias name over the speed). It opens one sheet
  with the alias list and the speed slider.
- **Speed override.** A reader speed the user set that differs from the
  reading alias's own speed. It survives alias switches until the user moves
  back to the alias's own speed. It applies to the current article only.
- **Link from another app.** A reader link that reaches `MainActivity` from
  any app other than our own share trampoline or playback notification (which
  enter through the non-exported `ReaderEntry` alias). It asks "Read this
  page?" first (#128). The opposite is **the user's own share**, which loads
  at once. Both may only fetch public hosts (#144).
- **Resting article.** An article session loaded but not being read: paused
  by the user, a permanent focus loss or navigation, stopped, finished or
  failed. One left resting for 30 minutes is forgotten, its text with it
  (#347 q19); reopening the reader fetches the page again. Paused by a
  transient focus loss (a call) isn't resting: it resumes when audio returns.
- **One-shot.** A single utterance, e.g. a "Speak" or share-sheet request, as
  opposed to an **article session** in the reader. Both run through the
  `Narrator`, and all audio plays through `MarmaladeSynthService`.
- **Preview.** A voice speaking a short sample ("Hello, I'm Alba.") from a
  picker row, so the user hears it before choosing: a speaker button that
  plays and stops, one voice at a time, in the alias editor's picker, the
  Voices screen and setup. On-device voices only: a cloud sample would cost
  money unasked (#86, #88).
- **Audition sample.** A short recording of a voice saying its preview line,
  shipped inside the APK (#204) for every voice a user is offered, so a
  preview plays at once instead of loading the engine. Rendered by the app
  itself at its defaults and watermarked (`scripts/voice-samples/`). A voice
  without one, or whose engine isn't installed, previews live. Code:
  `VoiceSamples` in `data/`, `assets/voice-samples/`.
- **RTF (real-time factor).** Seconds of compute per second of audio. Below 1
  keeps up; the app warns above 0.6 at the chosen speed. **× real time**
  is its inverse, the form user-facing text uses: an RTF of 0.33 is 3×
  real time (a minute of speech rendered in 20 s).
- **First sound.** How long after a request the first audio reaches
  Android's player: for system TTS, from `speak()` to the first chunk the
  engine hands over. **Warm** when the engine is loaded (keep-alive holds it
  10 minutes after each speak); **cold start** when the app's process had to
  start and load the model first (`scripts/release-smoke/latency.py`, #373).
- **Chunk mode.** What an engine that can't keep up switches to: it renders
  whole pieces before playing them, so the listener hears short pauses
  between sentences instead of stutter inside them.
- **Speed warning.** The note under a speed control that says this phone may
  pause between sentences at this speed. Shown only from the engine's
  measured RTF on this phone, while speed guesses are off (#145).
- **Speed guess.** A prediction of an engine's RTF on this phone before it
  has been used, from the setup probe or the CPU. Off (`perf/SpeedGuess.kt`)
  until #146 proves one accurate: no "May be slow" label, no speed-picked
  recommendation, no warning from it.
- **Top-app hold.** A silent session to our own engine that keeps the reader
  on the fast CPU cores on Android 12+. Code: `service/TopAppHold.kt`.

## Pronunciation

- **Phonemes.** The sound symbols an engine speaks from. Only the pinyin
  pack takes them (pinyin syllables); the other VITS pack reads letters
  (`phoneme_type: "text"`), and Pocket reads text directly and learned
  pronunciation itself. IPA from espeak-ng left with Kitten (#235).
- **Prior language.** The language text is taken to be in when nothing in
  it clearly says otherwise (#134): an alias's explicit language (only older
  aliases carry one since #235), else the
  voice's own when it isn't English, else the system locale's (on system
  TTS, the request's). A lone name or loanword never moves text off it.
  Code: `LanguageRoute` in `lang/`.
- **G2P (grapheme-to-phoneme).** Turning written words into phonemes.
  #235 removed espeak-ng (GPL); 2.0.0 has it back only for the
  screen-reader grace period's Kitten and Kokoro (**Grace period**), and
  2.0.1 removes it again. Otherwise only the pinyin pack converts text,
  through its dictionary. See the
  agent-wiki long-term plan for the alternatives.
