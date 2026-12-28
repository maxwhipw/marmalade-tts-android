# Changelog

All notable changes to **marmalade-tts-android** will be documented here.
This project follows [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [2.0.1] - 2026-12-28

### Added

- Paste a link into the Speak box and the button reads "Open web reader":
  tap it to open the page in the reader, as sharing the link does (#400).
  Text with anything besides the one link is spoken as before.

### Changed

- Marmalade's own source code is now licensed under the Apache License 2.0
  instead of MIT (#402). Releases up to and including 2.0.0 stay MIT.
  Apache-2.0 grants no rights to the project's name or logo. The in-app
  licence screen shows the Apache-2.0 text for the app and its
  language-detection table. The app you install is still GPL-3.0-or-later,
  because it includes espeak-ng for the voices screen-reader users keep.

### Fixed

- Updating from 1.3.x while TalkBack is itself being updated or restarted no
  longer deletes the Kitten or Kokoro voice it speaks with (#422).
- "Keep engine loaded: Always" comes back after a restart for screen-reader
  users who still speak with Kitten or Kokoro (#446).
- Japanese, Chinese, Korean or Thai text written right after a web address
  is read instead of dropped with the address (#457).
- Setup goes on at the step it was on when Android closed the app in the
  background, instead of starting over at the welcome screen (#390).
- The web reader reads whole sentences on pages that don't mark their
  paragraphs as such. It left out linked and bold words there, which could
  turn a sentence into its opposite (#409).
- The web reader reads pages that older site software wraps in one big form
  (#431), pages with a quote mark in a hidden image's address (#448),
  definition lists, and text in old table layouts (#436).
- An article that opens with a list, such as a recipe's ingredients, or with
  a line ending in a colon, no longer loses its first lines (#435).
- Links that end in punctuation or hold an apostrophe open the right page
  in the web reader (#433).
- Sharing a link again after it failed to load tries again (#432).
- The web reader's voice and speed controls work on an article paused for
  more than 30 minutes (#434).
- The web reader's error and confirmation screens scroll, so their buttons
  stay reachable with large text in landscape (#448).
- Reading no longer stops for good at a paragraph the voice has nothing to say
  for, such as a "***" scene break or a line of only emoji: it goes on with
  the next one. Previous steps back over such a paragraph too (#408).
- Starting a very long paragraph again after more than a minute of it no
  longer leaves the reader silent (#415).
- A shared text with nothing to say in it, queued behind another, no longer
  blocks everything shared after it (#416).
- Speak, a preview, another share or Play in the web reader starts right away
  when a shared text is paused, instead of waiting silently behind it: the
  paused one is stopped (#418).
- A share paused for 30 minutes no longer sets off the one queued behind it:
  both are stopped (#417).
- A paused read's notification goes away after 30 minutes even if the phone
  slept meanwhile: when the screen next comes on (#444).
- A cloud voice reading a paragraph or text of more than 1,000 characters no
  longer, very rarely, falls silent partway without an error (#459). Since
  1.3.4.
- The watermark checker (`tools/watermark/check.py`) recognises Marmalade's
  audio when its start was cut off or playback jumped in it, instead of
  calling it someone else's (#460).
- After a shared text interrupts a long paragraph, the article goes on at the
  sentence it was in, not at the paragraph's start (#420). A cloud voice still
  starts the paragraph again, unless it is a very long one.
- Stop on the Speak screen stops the read again after an effect was previewed
  meanwhile (#421).
- English reads "42 Elm St." as "Elm street" and "Mulholland Dr. is" as
  "drive"; "St. Louis" and "Dr. Smith" stay as they were (#396).
- English reads ".5 mg" as "point five mg", not "five mg", and "$.50" as
  fifty cents (#429).
- English reads a currency sign after the amount ("50 €") (#412).
- English reads a minus before a number, versions such as "14.0.1",
  "1,000th" and "US$100", and keeps the full stop after a web address. An
  address in angle brackets is no longer skipped (#447).
- Text with hard line breaks no longer gets a sentence end before a line that
  starts with an accented letter, nor a second full stop after 。 (#430).
- English reads a time, date, price or e-mail address right next to a Japanese,
  Chinese or other non-Latin letter ("12:00、" in "昼食は12:00、"), and e-mail
  addresses with an accented name (#455).
- A very long number in a text no longer holds up speech for seconds (#456).
- The web reader reads posts on Google's blogs, where it found only the
  comments or a few words (#453).
- French, Italian, Spanish, Portuguese and Dutch read "n° 5" as "number five",
  and Italian, Spanish and Portuguese "1° maggio" as the first of May, not as
  degrees (#411).
- German no longer reads a number at the end of a line or sentence as an
  ordinal ("Er ist 45. Sie ist 43.") (#426).
- German reads "$9.99" as nine dollars and ninety-nine cents, not 999 dollars,
  and keeps the full stop after a price (#427).
- German reads dates with a two-digit year ("24.12.25"), "1234,56" and "1 €"
  properly (#447).
- A cloud API key pasted with a line break in it no longer closes the app, and
  no longer reaches the phone's log: line breaks and spaces are left out when
  the key is saved (#423).
- A voice download the server or a network in between cuts short with an
  ordinary close is tried again by itself, like any dropped connection, instead
  of only saying "Install failed" (#425).
- Updating from 1.3.x on a nearly full phone no longer gets stuck in setup:
  when the space its replacement lacks is held by the old Pocket download,
  which 2.0.0 can't speak with, that download is deleted first (#424).
- Two voice downloads started together on a nearly full phone no longer both
  fail for lack of space: the one that doesn't fit says so before it starts
  (#446).
- Setup's notification step notices when notifications were turned on in
  Android's settings meanwhile (#446).
- The Speak screen uses an effect as it is now after it was edited or deleted
  on the Effects tab, not its old version (#437).
- Deleting the alias in use on Speak no longer leaves its speed and effect on
  the plain voice: Speak goes to the alias it opens with (#438).
- Picking a voice directly on Speak works when it's the voice the current
  alias already uses: the alias's speed and effect go (#449).
- Save and Cancel stay on screen when choosing an alias's apps in landscape,
  with large text or with the keyboard up (#439), and the install and API-key
  dialogs scroll (#449).
- Text typed on Speak and unsaved aliases and effects are still there after
  Android closed the app in the background (#449).
- An alias saved while a voice download finishes can no longer be replaced by
  the alias made for that download (#445).
- The install, uninstall and delete-alias questions stay open when the phone
  is rotated (#449).
- A notification about an engine or an alias opens the right page even when
  another page of that tab was open (#449).
- A cloud alias no longer warns that the phone may be too slow for its speed
  (#449).
- TalkBack says which effect an alias has in the effect list, and reads out
  a failed effect preview (#449).
- In the web reader, nothing sits under the navigation buttons in landscape
  any more (#452).
- Italian and Brazilian Portuguese call the Settings tab and its page by the
  same name, and the Japanese hint for alias names says any letters are
  allowed (#449).
- Pause, and unplugging headphones, silence what is being heard: with two
  shared texts and an article waiting they could pause the wrong one (#476).
- Headphones unplugged during a call no longer let the read go on over the
  loudspeaker when the call ends (#479).
- Choosing the voice that already reads an article keeps it for that article
  even if another alias becomes the primary before you press Play (#483).
- The text being read no longer shows on the lock screen when the phone locks
  behind a screensaver (#477).
- One emoji such as 😍 or 😭 no longer holds back everything an app or screen
  reader asked to be read until the whole of it was ready: speech starts as
  soon as it does without the emoji (#120).
- A cloud voice paused in the middle of a paragraph goes on after a long pause
  or a change of network, instead of stopping with an error (#414).
- A voice chosen for an app is also used where the app has an Android user id
  that apps can share (#442).
- Pocket voices need far less memory while they load on 32-bit phones, where
  the app could run out of its share and fail to load them (#413).
- An on-device voice picked in another app's own voice list is used even when a
  cloud voice is the language's primary, so the text stays on the phone (#465).
- A cloud provider's voice list or reply that is far too large or never ends
  no longer crashes or blocks speech; the stand-in voice reads instead (#469,
  #473, #475, #484).
- An update of the cloud provider list can no longer remove a built-in provider
  or add one under its name (#466).
- Kitten and Kokoro no longer crash on control characters or extremely long
  runs of unpunctuated text (#464).

## [2.0.0] - 2026-12-10

Pocket TTS becomes the engine for every language, each voice on the engine
of its own language. Kokoro, Kokoro German and Kitten are gone (screen-reader
users who speak with them keep them until they install the new engine for
that language), and speech made
on the phone carries a watermark. Under a
stricter consent check (#214), a voice ships only when its speaker's own
words or signed donor terms name voice reproduction; voices still under
review aren't in this version.
Hindi and Chinese are held back for now (#264): Hindi waits for more
consented voices and a better model, and Chinese, hidden in this build, for
research into consented Chinese voices. The developer-mode Ukrainian voice
pack is held back too (#307).

### Added
- **Setup's downloads can be cancelled** (#346), as on the Engines tab.
  Cancelling deletes what was downloaded; with nothing left downloading,
  setup goes back to the engine choice, to pick again or skip.
- **A grace period for screen-reader users on Kitten or Kokoro** (#266, #342). If a
  screen reader (TalkBack or another that explores by touch, not Select to
  Speak) is on when this version starts while Kitten or Kokoro is still on the
  phone, and an alias, the default voice or the voice it speaks for
  one of the phone's languages is a Kitten or Kokoro voice whose language has no
  Pocket TTS engine on the phone yet that this version can speak with (a
  Pocket download from 1.3.x needs its update first), that voice keeps
  working instead of moving to Pocket. A screen-reader user none of whose
  voices can speak after the update (a Pocket voice from 1.3.x whose download
  needs its update) keeps Kitten's Bella the same way, until one of their
  voices speaks again (#302). Kokoro speaks only as Siwis, its one
  voice recorded with consent for speech synthesis (#267): every other Kokoro
  voice is off, and a grace user's aliases and default voice on one move to
  Siwis. Kokoro German's one voice, Thorsten, whose recordings are
  consented, stays Thorsten. A kept voice shows the name 1.3.4 gave it, such
  as "Kokoro · Siwis" (#278); an alias she speaks for stays in its own
  voice's language, in the app and for other apps (#359). Siwis reads English, Spanish, Italian, Portuguese, German and
  Japanese in that language, with a French accent. Before its speech, at most once every ten minutes, it says
  that Marmalade TTS has updated, that a Pocket voice needs installing in the app,
  and that Kokoro and Kitten will be removed soon, in the voice's language
  where the app is translated (#287). Nothing else changes for
  these users, and nobody can newly download Kitten or Kokoro. A kept voice
  ends once a Pocket TTS engine for its language can speak (an alias Siwis
  speaks for ends with its own voice's language, and moves to that Pocket's
  default voice for its old voice's gender: English women to Kathleen, men to
  Alba), or once nothing uses it: from then on its speech comes
  from the new voice, and its files are deleted at the next start. Without a
  screen reader on, Kitten and Kokoro are deleted at the update's first start.
  A later release removes the grace period. To keep these engines
  working, this version still contains espeak-ng (GPL-3.0-or-later) and Open
  JTalk, so the app as distributed is GPL-3.0-or-later, as 1.3.x was; the
  source code stays MIT.
- **After the update from 1.3.x, one notification, "Marmalade TTS major
  update"** (#267, #268), for everyone who updates, screen-reader grace users
  included. Tapping it opens the upgrade intro (below); it downloads nothing,
  and it goes once a Pocket engine is installed. A fresh install doesn't get
  it. A later update that finds no Pocket TTS posts #267's notification
  instead, whose tap opens the Engines tab (#270). Once the upgrade's setup
  reaches "Update completed", an app asking for a language whose Pocket TTS isn't
  installed yet gets the same notification offering that language's
  download; until then the "major update" notification stays (#287).
  Until the upgrade's setup is done, an app that asks Marmalade to speak
  brings the notification back, with its sound, if it was swiped away; while
  it shows, nothing more is posted (#302). With a screen reader on it isn't
  posted again that way. Until then it also comes back, silently, every 12
  hours, for as long as no Pocket TTS engine can speak (#342).
- **An upgrade intro, then setup** (#268). On the first launch after the
  update from 1.3.x (or from the notification), one screen says what happened:
  some previously included speakers didn't agree to having their voices
  synthesized, and for others consent couldn't be confirmed, so the new
  engine comes with consented voices; a link opens a 2:30 YouTube video about the update. Continue leads into the app's setup: choose and
  download the new engine (the update re-downloads a 1.3.x Pocket TTS; this
  step can't be skipped, and Back returns to the intro). Setup doesn't ask
  for a voice: aliases keep the voices the update gave them until you change
  them (#290). The battery, notification and system-voice steps show only if
  one is still missing. Then "Update completed" says aliases on a removed
  voice may have been set to a default voice, and Next opens the alias list
  to review them. Until setup reaches "Update completed", which needs the new
  engine downloaded, the intro opens again on each launch. A screen-reader grace user is told that Marmalade keeps their
  existing voice for now, with a reminder every ten minutes, and that a coming
  update removes it.
- **Aliases with no working voice are marked** (#294). An alias whose voice
  can't speak on the phone (its language, such as Hindi or Chinese, isn't
  available in this release, its voice is no longer offered, or its engine
  isn't downloaded) shows a note on its card and in its editor saying why,
  with "Pick a voice" (or "Download", which opens that engine on the Engines
  tab, when its engine isn't downloaded) and "Remove", and a dot on the
  Aliases tab. Such an
  alias can't be made primary, and setup or deleting the primary never makes
  it primary. Other apps that saved its voice are told the voice isn't
  available, so they fall back instead of believing it works.
- **An alias with no working voice gets a stand-in** (#302, #319). When the
  alias another app reaches can't speak, the request is spoken, always on the
  phone, by: that alias's own offline fallback, if it has one that speaks the
  language; the language's primary alias, or your first other alias that
  speaks it; an installed voice of the language (a screen-reader user's kept
  Kitten voice counts); another on-device primary alias that can read the
  letters; or, for a screen-reader user who kept a Kitten or Kokoro voice,
  that voice, with its accent. Text in a language with no voice of its own is
  read by one voice, short lines and long, with its own accent (#370): the
  main alias of the phone's language, else of the phone's other languages in
  order, else the first main alias in your list, a voice whose language uses
  the same alphabet first, never a cloud voice. It's also the voice other apps
  are told reads that language. A
  silent notification says which voice spoke for which alias, at most once
  every six hours; tapping it
  opens that alias to pick a voice. When nothing can stand in, the request
  fails as before and a notification with sound says the
  alias has no voice, once at a time (once per alias with a screen reader
  on, until the alias works again); tapping it opens the alias. When the
  alias's engine just isn't downloaded, both offer "Download", as its card
  does, which opens that engine on the Engines tab (#354). Both go
  away once the alias is given a working voice, deleted or loses the app's
  route.
- **Pocket TTS speaks seven more languages** (GitHub #30, #172): seven new
  downloads on the Engines screen. German, French, Spanish, Portuguese,
  Italian and Dutch are each Kyutai's Pocket model trained on that language.
  Japanese is a Pocket model trained by takuma104 and brings voices of its
  own (Mahiro, Kurage, Ei). Numbers (a minus sign included),
  times, dates, prices, temperatures and percentages are read in the
  engine's own language, and a phone number or a number with a leading zero
  ("007") digit by digit (#306) (Japanese reads digits itself, and a clock
  time like 18:30 as 18時30分, #186); English words in Japanese text are spelled out letter by letter. Apps that ask for one of
  these languages get its Pocket voice. In French and Portuguese, a one- or two-word sentence before another
  ("Bonjour.", "Cuidado!") is read on its own: read together with the next
  sentence, French voices often skipped it and Portuguese voices often stopped
  right after it (#195).
- **Kathleen, a new English Pocket voice** (#269): a native U.S. English
  speaker who recorded her voice for speech synthesis (Rhasspy / Open Home
  Foundation voice-datasets, CC0). She is English's default voice for women:
  an English alias, default voice or app request on a retired woman's voice
  moves to her, and Alba stays the default for men and for anyone who hasn't
  chosen a voice.
- **Five more English Pocket voices** (#283): men's voices from volunteers
  who donated them to Kyutai's Unmute Voice Donation Project (CC0; thank
  you). Each speaks at the expressiveness picked by ear as closest to its
  speaker. English's default voices stay Kathleen and Alba.
- **Human names for voices published under a nickname or a code** (#381):
  English Ethan, Mitch, Toby and Tyler, French Julien, and Spanish
  Javier. The licence screen credits each by the name its
  recording was published under, e.g. "Sp46 (shown as Toby)".
- **Ramone is now called Lukas** (#385). The licence screen credits him as
  "floyd2026 (shown as Lukas)", the name his recording was published under.
  An alias the app named "Ramone" is renamed "Lukas"; an alias you named
  yourself keeps its name.
- **Kurage reads from a new reference recording** (#269): two lines of her
  ITA corpus recitation, in place of the MANA corpus lines (picked by ear
  among five references).
- **A new German engine trained on Thorsten's voice** (#261): Pocket TTS
  German is now Kyutai's German model fine-tuned on Thorsten Müller's
  Thorsten-Voice recordings (CC0), with German CML-TTS readings mixed in to
  keep it general, and offers only the Thorsten voice for now; the other
  German voices come later. An alias on another German voice moves to
  Thorsten. The download is about 96 MB.
- **Japanese voices sound more like their speakers** (#275): Pocket TTS
  Japanese is now takuma104's model fine-tuned by Marmalade on Japanese voice
  recordings (Kikoto, 松風, FM44, 波音リツ and ルナイトネイル's ITA corpus
  readings), with the base model reading public-domain Aozora Bunko text to
  keep it general. Not every voice it learned from is offered: 2.0.0's
  Japanese voices are Mahiro, Kurage and Ei. The download is about
  95 MB.
- **Each voice in its own language** (#175, #259): English Pocket and the
  seven Pocket languages draw on one set of consented voices, and each voice
  is offered only by the engine of the language it was recorded in, so it
  sounds like the person who gave it; which of them ship is decided by the
  consent check (#214) before release. Rita, a Spanish speaker, leaves
  English Pocket: an alias or default voice on English Pocket's Rita now uses
  Kathleen (Spanish Pocket doesn't offer her in this version either, #385).
  Each language's default voice is one of its own speakers; Japanese's is
  Mahiro (#269), Spanish's Javier (#385).
  An older download keeps working and lists only the voices it has. The three VCTK
  files that older downloads still carried unused are gone. The 21 voices
  donated to Kyutai's Unmute project use Kyutai's enhanced versions of their
  recordings (#187).
- **Speech made on the phone carries a watermark** (#163): every on-device
  voice marks its audio with Meta's AudioSeal, a quiet signal meant to be
  inaudible that a detector can find again, even after MP3 or Opus
  compression or a phone call. It is a fixed code meaning "made by Marmalade
  TTS", the same on every phone, and carries nothing about you or your device.
  It is added as the very last step, after speed and effects, for other apps
  (system TTS) and in the app (reader, Speak, previews). Cloud voices aren't
  marked. The marker runs on the phone, offline, on a thread of its own; the
  APK grows by about 30 MB. At fast speeds where the app already warns that a
  voice can't keep up, the pause before a sentence can be longer than before
  so that no
  sentence stops in the middle, and in the app a speed change is heard about
  half a second later. `tools/watermark/check.py` checks an audio file for
  the watermark with Meta's official detector (#211).
- **Engine downloads can be cancelled**: a downloading engine card (and a
  voice pack row) has a Cancel button, also offered to TalkBack as an action
  on the card. Cancelling deletes what was downloaded so far and puts the card
  back to Install; cancelling an update keeps the version you have.
- **Code is skipped instead of read aloud**: a new `code` text rule, on by
  default for every voice, silently drops fenced code blocks and inline
  code that looks like a shell command, a file path or a URL, so a voice
  assistant no longer reads out a whole command. Plain words in backticks
  are still read. If you changed an engine's text rules before, switch
  `code` on in its rules list or tap Reset to defaults.
- **"Languages you speak"**: setup and the Engines tab show which languages
  the engine list is for ("Languages you speak: English · Change"). The list
  starts from the app's language, your system languages and your keyboards'
  languages. Change opens one screen with a search field above one list:
  your languages first, then every other language the app has engines for.
  Tick a language to add it, untick it to drop it again (one always stays
  ticked); your system languages aren't touched. Seeing your keyboards'
  languages needs no new permission. Keyboards that don't share their languages, such as FUTO
  Keyboard, are covered by ticking the language here.
- **The alias editor asks before throwing edits away**: closing it with
  unsaved changes (swipe down, a tap outside it, or Back) asks "Discard
  changes?". With nothing changed it closes as before.
- **Nothing downloads without your tap** (#270): downloads start only in
  setup, on the Engines tab, or as automatic updates you have turned on.
  Speak offers no download, and no notification downloads anything. An
  update that leaves the phone without a voice posts one notification naming
  the Pocket TTS voice for your phone's language (English where Pocket has
  no model for it) and its size; tapping it opens the Engines tab (#235). The
  update from 1.3.x posts the "major update" one instead (#268).
  Until a voice is downloaded, Marmalade can't speak, and neither can a
  screen reader that uses it as its engine.
- **Automatic updates on Wi-Fi, off by default** (#270): a switch in
  Settings (Updates) and on setup's engine step. When it's on, the engines
  and voice packs you have already downloaded update by themselves, only on
  Wi-Fi that reaches the internet (not one still at its sign-in page), never
  on mobile data, roaming or a metered hotspot; it never downloads anything
  new (#307). When it's off, an update waits until you tap Update. Tapping
  Update while the same update is running by itself waits for it instead of
  downloading it a second time, and losing Wi-Fi stops only the automatic
  update, not your tap (#307). To tell Wi-Fi from mobile data, the app now asks for the
  "view network connections" permission (ACCESS_NETWORK_STATE), granted at
  install with no prompt; it reads nothing else about the network.

### Changed
- **The voice list shows a voice's gender as a word only** (#381): no man
  or woman symbol beside the name, and "Male" and "Female" start with a
  capital letter.
- **The privacy policy is shorter, with a summary on top** (#375), and
  covers what 2.0.0 changes: the watermark, encrypted API keys that stay out
  of backups and phone-to-phone transfers, what the playback notification
  shows, automatic updates, the reader's checks on links, and the new
  notices. It no longer mentions a stored history: the app keeps none.
- **Setup's downloads are cards like the Engines tab's** (#367): each names
  its language first, with the engine under it, shows a progress bar that is
  visible in the light theme too, and ends with an Installed badge, or with
  the reason it failed and Retry. The size line no longer ends with the
  download's file name, and the Cancel button looks the same here and on the
  Engines tab. The Wi-Fi switch on the engine step now reads "Update
  automatically on Wi-Fi", on one line.
- **Every downloaded engine has an alias of its own** (#357). Downloading an
  engine, in setup or on the Engines tab, makes an alias for it, named after
  its first voice, unless one of your aliases already uses it, and it becomes
  that language's primary if the language had none. Engines already on the
  phone get theirs when the app first starts after the update, before it is
  opened, so other apps see their languages. Any alias can be deleted or
  given another voice; when that leaves a downloaded engine with no alias,
  a fresh one is made for it at once, and deleting an engine's last alias
  says so first. An uninstalled engine's aliases stay,
  with no voice, until you delete them or pick a new voice. Setup's "Pick a voice" now sets the voice of the
  alias the download made (an alias you made or changed yourself is left as
  it is, and a new one is made beside it), and its "Finish setup" button is
  gone.
- **Setup no longer asks screen-reader users to make Marmalade the system
  voice before they have a voice to speak with** (#356). With TalkBack (or
  another screen reader) on and no voice downloaded, setup ends before that
  step, so the phone's own voice keeps reading.
- **An alias with no voice can't be picked to speak with** (#346). On the
  Speak screen and in the reader, an alias whose engine isn't downloaded, or
  whose voice is gone, shows "No voice" and can't be tapped, and a cloud
  alias's offline fallback list leaves it out. If the alias Speak was using
  loses its voice, Speak goes back to your main alias.
- **A number from 1000 to 1899 is read as a year only after "in", "since",
  "year" or "years", or as a decade** (#347): "1234" is "one thousand two
  hundred thirty-four", "in 1850" is "in eighteen fifty", "the 1890s" is "the
  eighteen nineties". It was read as a year after more words ("by", "of",
  "from" …) and alone on its line. Dates with a month name and years marked
  AD or BC still read as years, and so does every 1900-2099 that did.
- **The reader asks websites for the phone's languages** (#347), in the order
  set in Android's language settings, as a browser does, instead of always
  asking for English.
- **The reader forgets an article 30 minutes after reading stops, finishes or
  pauses** (#347). Its text was kept in memory until another article
  replaced it. Reopening the reader within the 30 minutes carries on where
  it was; after that the page loads again.
- **A download whose connection drops tries again by itself** (#349): up to
  three more times, a few seconds apart, picking up where it stopped, before it
  shows Failed. When it still can't connect, the card and setup say "Couldn't
  reach the download server. Check your connection and try again." instead of
  "Install failed".
- **Each Pocket TTS engine credits who made it, with its voice count** (#301,
  #371), in place of its tagline and description: "Text to speech engine by
  Kyutai with 4 voices" on its card, under "Pocket TTS", and "Pocket TTS, a
  text to speech engine by Kyutai with 4 voices" in its install and details
  dialogs and on its page. Japanese reads "Pocket TTS, a text to speech
  engine by Kyutai, fine-tuned for Japanese by takuma104 and Marmalade, with
  4 voices", and German "…by Kyutai, fine-tuned for German by Marmalade, with
  1 voice" (#376).
  The count is the number of voices the engine offers.
- **A voice skips the letters it can't read** (#295). An English voice used
  to make noise out of Hindi, Russian or Japanese letters. Now a voice on the
  phone leaves out letters of a script it doesn't read and speaks the rest;
  when it can read none of a text, or only punctuation is left, it stays
  quiet and the app is told the speech finished, with no error. Greek letters
  used as symbols ("20 μg", "10 kΩ") still reach the voice. Digits of
  other scripts (४२, ٤٢) are read as numbers. The same goes for the reader
  and Speak. Cloud voices, and the Kitten and Kokoro voices a screen-reader
  user keeps, get the whole text as before. Apps are still told that Hindi
  and Chinese aren't supported.
- **A silent notification when an app's text couldn't be read at all**
  (#295), at most once every six hours. It names the language when the text
  makes it clear (a clear paragraph in Latin letters too, #354), and offers
  the download if Marmalade has a voice for it. A cloud provider's voices
  don't count as a voice for it unless an alias uses one. It doesn't contain
  the text.
- **A silent hint when you're reading a language you have no voice for**
  (#334, #339). A clear paragraph in a language Marmalade recognises (English,
  Spanish, French, German, Italian, Portuguese, Dutch or Japanese) is read by
  the voice you have, accent and all, and if Marmalade has voices for that
  language, a silent notification offers them, at most once every six hours.
  Its "Don't remind me" button turns it off for that language. A foreign
  word inside a sentence doesn't trigger it, and it doesn't contain the text.
- **Simpler engine cards** (#315), on the Engines tab and in setup: the title is
  the engine's language, in the phone's language, with the engine's name under
  it; "Recommended" sits at the end of that line when it fits; the text takes
  the card's full width; and the buttons are icons (download, uninstall,
  configure, cancel) next to "Show more", which TalkBack reads with the
  language ("Install Italian"). The Speed and Quality meters are gone from the
  engines (voice packs keep their quality grade). Developer engines keep their
  name as the title.
- **Each language has its own primary alias** (#319, #314). Text in a language
  is read by that language's primary: in other apps, the reader and shared
  text. With one alias per language there is nothing to choose: an alias that
  is alone in its language is its primary. With several, the editor has a
  star toggle, "Primary for German", instead of the "Make primary" button, and
  each alias's language shows on its card, and a primary's card has a star
  on its "all unrouted apps" line. Updating keeps what you had: an on-device primary stays
  primary for its own language, and the other languages start with the first
  alias in the list.
- **Every alias speaks one language, cloud aliases too** (#319). A cloud
  alias's editor has a Language row and "Copy for another language", which
  opens a copy with the same voice, speed and effect for the language you
  pick. Updating turns a cloud alias that was primary for several languages
  into one alias per language ("Nova · German", "Nova · Japanese"), each the
  primary of its language, so what you hear stays the same; apps routed to it
  stay on the original.
- **How another app's request finds its voice** (#319). The text decides the
  language. If that isn't clear, the language the app asks for counts when
  there is a voice for it, then the phone's language. Letters count too: Latin
  text never goes to a Japanese primary when there's an English one. With no
  alias for the language, an installed voice of it reads the text. This holds
  for every alias, not only one set to detect the language.
- **An app with its own alias keeps it, except for text clearly in another
  language** (#319). A longer text in a language the alias doesn't speak goes to
  that language's primary or an installed voice of it; short or unclear
  text stays, and so does everything when nothing speaks the language, unless
  the alias is a cloud one (#327, above). Text of
  an app with an on-device alias never goes to a cloud alias this way: your
  first on-device alias of the language reads it, or an installed voice.
- **A cloud voice is never a fallback** (#317, #325). Other apps' text goes to
  a cloud alias only if the app is routed to it, the app picked that voice by
  name, or the text is in a language the cloud alias is primary for (short or
  unclear text counts as the language the app asks for, else the phone's). Text
  in a language no voice on the phone speaks, and letters no voice reads, never
  go to a cloud voice: they stay quiet, with the "couldn't read some text"
  notification. The same goes for the reader and shared text, which a cloud
  primary no longer reads in a language you have no voice for.
- **A screen reader asking for a language with no voice hears a short line**
  (#327). When nothing in a screen reader's text can be read here (a language
  no voice speaks, or letters no voice reads), the voice of the phone's
  language says "TalkBack requested a language with no voice set up" (the
  screen reader's own name, in that voice's language, German and Dutch voices
  included) instead of staying
  silent. With no voice for the phone's language, your first primary says it
  in its own language, on-device before cloud. A cloud voice is sent only that
  line, never your text. The screen reader still gets no error, and the
  "couldn't read some text" notification shows as before. Other apps, and
  Select to Speak on its own, are unchanged.
- **An app routed to a cloud alias no longer has it read a language no voice
  speaks** (#327). Text clearly in such a language stays quiet, with the
  "couldn't read some text" notification (a screen reader hears the line
  above). An app routed to an on-device alias is unchanged.
- **Short text in another alphabet is never taken for the routed alias's
  language** (#335). Text written only in letters a language never uses
  (Russian or Korean letters for English, say), however short, goes to a
  voice of the language those letters are for, if you have one. Otherwise an
  app routed to a cloud alias stays quiet with the "couldn't read some text"
  notification (a screen reader hears the line above). Short text in Latin
  letters, such as a name, stays with the app's alias as before.
- **A screen reader hears when a language's online voice can't be reached**
  (#335). When the text's language has a cloud voice that is offline or
  fails, and no voice on the phone can read the text's letters (Japanese text
  with only an English voice, say), a screen reader hears "TalkBack requested
  a language whose online voice isn't available" (in the speaking voice's
  language) instead of silence. A voice that can read the letters reads the
  text as before, with its accent if it's another language's. When the cloud
  voice failed while online, the silent notification says "<alias> couldn't
  speak". Other apps are unchanged.
- **A cloud alias's language counts as supported** (#328). An app that asks
  whether a language is available, or sets it, is told yes for a language a
  cloud alias is primary for, such as a cloud alias set to Hindi, when its
  provider has a key. That alias then reads the app's text in that language,
  short text included, and Android's text-to-speech settings list the
  language too.
- **A new install that finished setup with no voice** gets the "voice not
  installed" notification when an app asks it to speak (#317). Until now only
  updated installs did.
- **Pocket voices are equally loud, and louder** (#228, #233, #285). Each
  voice used to keep the level of the recording it was made from, so
  switching voices could jump in volume by up to 17 dB, and a few loud
  voices were clipped (distorted). Each voice now gets its own volume on
  each Pocket language, measured from its renders at the expressiveness it
  speaks at (#284) and set so that what you hear, after the limiter that
  turns the loudest moments down for a few milliseconds so nothing clips,
  is the same level for every voice: all voices on all Pocket languages
  within about 0.2 dB of each other, at about the level of YouTube and
  Spotify (−15 LUFS).
  A voice's preview in the voice lists now plays at that same level too
  (#330): most previews were quieter than the voice's speech, some by more
  than 10 dB.
- **The Text preprocessing switches are explained in your language** (#130):
  the description under each switch on an engine's Configure screen comes in
  each of the app's languages instead of always English. Its examples stay
  in English where the rule writes English words.
- **Thorsten sounds clearer** (#237): his Pocket voice is now made from a
  full-quality recording of him (44.1 kHz, from his own Thorsten-Voice
  release) instead of a duller 22 kHz one, and on Pocket German he gets a
  little extra treble (+3.5 dB above 3 kHz). He plays at the same loudness
  as the other voices.
- **Thorsten sounds more like himself** (#255): his Pocket voice is now made
  from a different recording of him, two sentences from his 2022
  Thorsten-Voice release (13 s), picked by listening. He keeps the extra
  treble on Pocket German and plays at the same loudness as the other voices.
- **Pocket voices come with the app, and Pocket downloads are about 50 MB
  smaller** (#203): every Pocket voice now ships inside the app as one small
  file shared by all Pocket languages (about 1.1 MB for all of them), and
  a language's download carries only the part of its model that turns those
  into its voices. English Pocket's download goes from 118 MB to 91 MB, German's is 96 MB (#261), and
  the language downloads are 88 to 91 MB. A new or changed
  voice comes with an app update and never needs a new download. Nothing is
  computed on the phone before a voice first speaks, and Pocket no longer
  loads its voice encoder. A Pocket download from an earlier version doesn't
  speak until you update it (#241, below): the Engines screen offers the
  update, and if it was your only voice, a notification says the app needs
  a voice and opens the Engines tab. The licence screen
  and `LICENSES/pocket-voices.md` give each voice's public source and the
  changes made to its recording.
- **Pocket voices keep more of their recordings' clarity** (#229): a voice
  recording that isn't at 24 kHz (almost every library voice: the Kyutai
  donors are 32 kHz) is now converted to 24 kHz with a proper windowed-sinc
  filter before Pocket learns the voice from it. The old conversion averaged
  or straight-line interpolated samples, which took 1 to 5 dB off the
  recording between 6 and 10 kHz and folded sound above 12 kHz back into the
  voice. The built-in voices were rebuilt with it.
- **Voice previews start at once** (#204): the app now includes a short
  recording of every voice saying its preview line (about 0.3 MB for all of them),
  made by the app itself and watermarked like all on-device speech. Previewing
  a voice whose engine is installed plays the recording instead of loading
  the engine. Voices without one (developer-mode voices) preview as before.
- **The app now always picks the number of ONNX threads itself**: the thread
  setting is gone from Advanced settings, and a number chosen there earlier is
  cleared on update. Tests showed more threads rarely make speech faster,
  because the phone's slower cores hold every step back. Advanced settings
  no longer appears in the Google Play build, which had nothing else on that
  screen.
- **The app no longer includes a built-in voice; setup downloads one for
  your language** (GitHub #40): setup recommends and downloads the engine
  for each language on your phone, so the app is about 46 MB smaller.
- **Engines are recommended by your languages** (GitHub #30): setup and the
  Engines screen now recommend an engine for each language in your phone's
  language list, one that speaks it natively, so a German speaker is offered
  Pocket German rather than an English-only engine.
  Recommended engines and the ones you have come first, then the other
  engines for your languages. Engines for other languages wait behind "Show
  more engines", so any engine can still be reached; the engines you have and
  the one you use are always listed directly. If no engine speaks one of
  your languages yet, the screen says so; if none speaks any of them, it lists
  the English engines. Apps that ask for a language are still answered by any
  engine you have installed for it.
- **Setup can always be skipped**: the download step always offers Skip, so
  you can get into the app without an internet connection (or before moving
  your voices over from another phone) and download a voice later. Skipping
  with no voice finishes setup and opens the Engines tab; if every download
  fails, the voice step offers Skip too. Until a voice is installed, reader
  mode says which engine it needs instead of "Synthesis failed".
- **No more guessed speed warnings**: setup and the Engines screen no longer
  label engines "May be slow on this device" or pick the recommended engine
  from a guess at your phone's speed, and the speed warning in the alias
  editor and the reader appears only once a voice has actually been used on
  your phone. For English, setup recommends Pocket TTS.
- **Your cloud API keys are stored encrypted and stay on this phone**: they
  move to their own file, encrypted with a key in Android's secure key store,
  the first time the app starts. Moving to a new phone with Android's
  phone-to-phone transfer now carries your settings, aliases, effects and
  engines, but not the keys: enter them again on the new phone. Cloud backup
  stays off.
- **Links other apps send ask before loading**: when an app (rather than your
  own share) hands Marmalade a link, it shows the site's name and asks "Read
  this page?", and fetches nothing until you tap Read. Your own shares still
  load straight away.
- **Reader mode never opens links to your phone or home network**: no link,
  whether you shared it or an app sent it, can reach your phone itself or
  your home network, not even through a redirect. Any app can send
  Marmalade's share target a link, and Android can't tell that from your own
  share.
- **Tracking tags are removed from links before they load**: `utm_source`,
  `fbclid`, `gclid` and similar parameters are dropped from every page reader
  mode fetches.
- **The lock screen no longer shows what is being read**: the "Speaking"
  notification quotes the first 40 characters of the text only while it plays
  and the phone is unlocked. Paused, it says "Paused"; on the lock screen, the
  notification and the media player say just "Speaking".
- **Expressiveness is no longer a setting** (#232): each voice now speaks at
  the level picked by ear as closest to its speaker. A value saved on an
  alias is no longer used.

- **The release build's GitHub Actions are pinned to exact commits** (#344),
  each with its version tag beside it, so a moved tag can't change what builds
  and signs a release.
- **Other apps see your aliases, not voices** (#343). An app that lists
  Marmalade's voices, such as a reader with a voice picker, shows your aliases
  by their own names, and a language counts as available only through an
  alias that speaks it. An app that picks an alias speaks with it (its speed
  and effect too); a voice saved by an older version, or an alias since
  renamed or deleted, falls back to the alias the app is set to, else the
  language's primary alias.
- **"Voice not installed" appears only when an app tries to speak** (#343),
  not when it merely checks whether a language is available.
- **A voice whose engine fails to load hands over to another voice** (#343),
  as a failed online voice does: the alias the app is set to, else the
  language's primary alias, with the same notice.

### Removed
- **The greyed-out language field on English Pocket TTS aliases** (#346),
  which only said the engine speaks English.
- **Voices whose consent is still being reviewed aren't in this version**
  (#274), nor are voices whose copy didn't sound enough like their speaker
  in listening tests (#276, #385). An alias, default voice or app request on one moves to another
  voice of the same language and gender, or the language's default where it
  has none (Cadu for Portuguese, Javier for Spanish women, Alex for Dutch men,
  Mahiro for Japanese men).
- **The app can't make a voice from a recording** (#241). Pocket speaks only
  the voices that ship inside the app, made in advance from recordings their
  speakers agreed to give; the app holds no voice encoder and no code that
  turns audio into a voice, and it no longer downloads one. Pocket downloads
  from before this version carried an encoder and voice recordings, so the
  app no longer uses them: each one shows as an update to take before that
  language speaks again, and its voice encoder is deleted on the first start
  after the update. The developer-mode "Pocket TTS Clean" engine
  (F-Droid only), which made its voices from recordings on the phone, is
  gone; aliases on it move to English Pocket TTS's same voices, and its
  download is deleted on the first start after the update.
- **Kitten is gone** (#235): we couldn't confirm where its voices come from or
  whether their speakers agreed, so it is no longer offered or downloaded. Aliases,
  the default voice and apps that ask for a Kitten voice by name move to
  English Pocket TTS: Kitten's women's voices to Kathleen, its men's to Alba
  (#269). Kitten's Bella, 1.3.x's default for anyone who never picked a
  voice, moves to Kathleen too. Without English Pocket on the phone they wait
  for it (setup and the Engines tab download it). Kitten's download and the
  pronunciation data the app kept for it are deleted on the first start after
  the update. Screen-reader users who speak with it keep it for now (see
  "A grace period for screen-reader users").
- **The Jenny (Dioco) voice pack and the developer-mode Ukrainian Lada,
  Icelandic, Swedish and Kazakh packs are gone** (#235): they needed
  espeak-ng too. Jenny (Dioco) moves to Pocket's Kathleen, and the rest to
  the app's default voice, Pocket's Alba (#269); Lada stays as she is, and
  doesn't speak, because the other Ukrainian pack is held back too (#307);
  their downloads are deleted on the first start after the update.
- **Kokoro and Kokoro German are gone** (#160, #171, #209): Pocket TTS now
  speaks every language they had voices for. Aliases, the default voice and
  apps that ask for a Kokoro voice by name move to the Pocket engine of the
  same language, to its default voice for their gender (#269): English women
  to Kathleen, English men to Alba, Japanese women to Mahiro; French Siwis
  and Kokoro German's Thorsten to the same speakers on Pocket; a language
  with no voice of that gender yet gives its default. Until that engine is on
  the phone they wait for it. Kokoro's Hindi and Chinese
  voices have no replacement in this release (#264): an alias or default
  voice on one stays as it is, and doesn't speak, until a voice for its
  language arrives.
  English's default voice, for anyone who hasn't chosen one, is Alba.
  Kokoro's downloads (about 300 MB, and about 170 MB for Kokoro German) are
  deleted on the first start after the update. Bulgarian, which only Kokoro
  read (with an accent), is no longer offered on the phone. Screen-reader
  users who speak with Kokoro keep it for now (see "A grace period for
  screen-reader users").
- **Pocket's Azelma, Eponine and Fantine are no longer offered** (#160):
  they come from the VCTK recordings, whose speakers weren't asked about
  becoming app voices. Aliases, the default voice and apps that asked for one
  of them move to Kathleen on English Pocket, and to the engine's first woman
  on another language's (its default where it has none).
- **The Norwegian voice pack (developer mode) is gone** (#160), for the same
  reason; a downloaded copy is deleted, and its voices move to the app's
  default voice, Pocket's Alba.
- **Pocket's Mary and Stephen are gone** (#269): neither is offered any more,
  and the app no longer carries them. Aliases, the default voice and apps
  that ask for one by name move to Kathleen (Mary) and Alba (Stephen).
- **The "What's new in Marmalade 1.2" pop-up is gone** (#273): it no longer
  shows after the update, and Settings → About has no "What's new" row in
  this version. The upgrade intro and "Update completed" screens tell you what
  changed instead.
- **No voice under a share-alike licence** (#253): a voice made from a
  recording licensed CC BY-SA would carry that licence into the speech it
  makes, so none ships. That takes out six voices added after 1.3.4 and never
  released: Camille, Jessica and Pierre (French), Anil and Simla (Malayalam)
  and ARTUR (Slovenian). A default voice or alias set to one of them on a
  test build speaks with its engine's default voice.

### Fixed
- **Pocket TTS's English voices no longer all say "English (US)"** (#382).
  Each row names its speaker's own English where the app has a name for it
  ("English (UK)" for Midlands Bedfordshire Dialect), and plain "English"
  otherwise.
- **Speak's voice sheet opens all the way** (#366): with four or more aliases
  it opened half way, and "New alias" was hidden under the navigation bar.
- **Speak no longer names a voice that can't speak** (#364). With no
  alias and no engine on the phone, it showed "Alba · Pocket TTS". It now
  says "No voice", the Speak button is off, and "Tap to install a TTS
  engine" (opens the Engines tab) shows at once.
- **The reader and shared text no longer try a voice that can't speak**
  (#368). With no engine on the phone, or only an alias whose engine was
  removed, a shared article tried that voice and said "Pocket TTS engine not
  installed", and the alias showed as the one reading. The reader now offers
  "Tap to install a TTS engine" (opens the Engines tab) at once and its Play
  button is off, and a shared text's notification says the same and opens
  Engines when tapped. An alias whose engine is gone hands the article to
  another alias that can speak, as Speak does.
- **"Engine stays loaded" shows only after an engine on the phone has
  spoken** (#369). It showed after a request that failed because no engine
  was installed, and after a cloud voice, though nothing was loaded.
- **TalkBack reads the app more clearly** (#352). Screen titles, the cloud
  terms' sections, cloud provider names and an article's section titles are
  headings. Mode, Color, Keep engine loaded and the reader's font are read
  as radio buttons ("1 of 3"), not check boxes. The uninstall and install
  dialogs name the language, like the button that opens them ("Uninstall
  English?"), and cancelling the uninstall dialog puts focus back on its
  button. The alias editor's voice and effect fields and its sliders, the
  effect editor's sliders and the alias cards' app line are read once, not
  twice. Settings rows that open a page or a link are read as buttons, and
  each effect card is one stop plus its buttons. The reader's contents
  entries are no longer read as tabs. The Effects tab's help text no longer
  mentions an Edit button that built-in effects don't have.
- **The reader opens Wikipedia articles that failed with "The site refused
  the request"** (#358). Wikipedia and the other Wikimedia sites now get the
  app's name and a link to its GitHub page as its User-Agent instead of a
  browser's; other sites are unchanged.
- **Play during a phone call shows paused instead of playing with no sound**
  (#347). The read waits, paused, and starts when the call ends, as a read
  interrupted by a call already did.
- **Error messages are in the app's language** (#340). Speak, the effect
  previews, the cloud provider cards and the engine cards showed an English
  technical message whenever there was one.
- **Built-in effect names are in the app's language on the Aliases screen**
  (#340), on the alias cards and in the editor's effect list, which is now
  sorted by those names.
- **The color choices in Settings (System, Midnight, Forest, Berry) are in
  the app's language** (#340).
- **The in-app privacy policy shows italics without asterisks**, and its
  SECURITY.md link opens (#340).
- **TalkBack says "Downloading" once instead of reading the byte count over
  and over** while an engine or voice pack downloads (#340).
- **Setup's first steps scroll when they don't fit** (#340), in landscape or
  with large text, so "Get started" and "Install selected" stay reachable.
- **A quick double tap on a back arrow no longer leaves an empty screen**
  (#340).
- **Text with "ſ" or "İ" in it no longer fails to speak** (#340) on voices with the
  respelling rule (VITS, the grace period's Kitten and Kokoro).
- **Number and abbreviation reading** (#340): "$0.00" reads "0 dollars", a time with
  seconds ("1:05:30") or no real time ("25:99") is no longer read as a clock
  time, "Ms." reads "miz", and "etc.", "ft.", "lb." or "oz." ending a sentence
  keeps the pause before the next one.
- **A very long paste with the phone's storage full no longer crashes Speak**
  (#318); it shows an error instead.
- **An uninstalled app can be unticked in an alias's app list** (#318). The
  alias still counted it, but the list didn't show it.
- **A cloud provider's card no longer says "syncing voices" when nothing is
  syncing** (#318). With no voices after a failed sync it says 0 voices.
- **"Read text as-is" shows only when there is text to read** (#318). After a
  tap on the playing article's notification it could show and do nothing.
- **A refused Save in the alias or effect editor shows why** (#318): it
  scrolls to the error, and a screen reader says it.
- **Saving a cloud voice key with the phone's storage full no longer crashes
  the app** (#318); the provider's card shows the error.
- **Text with a very long run of spaces or blank lines no longer stalls before
  it's read** (#318).
- **The licence line of the Pocket languages from Kyutai** (German, French,
  Spanish, Portuguese, Italian, Dutch) said their voices are "CC0 / CC-BY-4.0",
  English's line; every one of their voices is CC0, and now it says so (#301).
- **TalkBack keeps talking while the reader has an article playing or paused
  on the same Pocket TTS voice** (#309). While the reader's article was
  paused, or had read far enough ahead, the screen reader on the same engine
  said nothing until the article went on, and updating or removing that
  engine hung. Now the article and the screen reader take turns, a sentence
  or two at a time.
- **Unplugging headphones or losing a Bluetooth headset pauses the read**
  (#309). It used to carry on aloud through the phone's speaker.
- **Budget phones whose cores all run at one speed are no longer rated
  faster than a Pixel 6a** (#309), such as phones with a Snapdragon 450. On
  them Pocket TTS could stutter mid-sentence, because Marmalade didn't split
  speech into sentence-sized pieces where they needed it.
- **Play during a phone call no longer leaves the article's old audio
  queued** (#309). The reader couldn't play then, but the next Play, after the
  call, first played what was left of the old buffer and then jumped back. It
  now starts the paragraph again right away.
- **An interrupted download resumes after the app restarts** (#313). A
  download stopped because the app closed, or because the phone stopped it in
  the background, kept what it had fetched only until the app next started;
  the next tap now carries on from there. A partial download is kept for a
  week. An automatic update the phone cut off in the background no longer
  shows an error on the Engines screen: it's tried again later and carries
  on from where it stopped, as does one stopped because Wi-Fi was lost.
- **Dutch text is read by the Dutch voice** (#311). With automatic language
  on, the reader, shared text and system text-to-speech didn't know Dutch:
  Dutch text went to an English voice, or, when German Pocket TTS was
  installed, sometimes to the German one. A Dutch voice or a Dutch phone now
  keeps Dutch text in Dutch; text clearly in another language still switches.
- **Codes and long numbers are read digit by digit in English** (#311). A
  number starting with 0 ("Your code is 048213", a ZIP code like "02134",
  "007") or longer than nine digits without thousands commas was read as a
  quantity ("forty-eight thousand two hundred thirteen"), so a one-time
  code was heard wrong.
- **"$1.5B", "$50M", "£2bn" and "$10k" are read as amounts** (#311): English
  read "$1.5B" as "one dollar and fifty cents B". A K, M, B, T, bn, mn or tn
  right after an amount now reads as thousand, million, billion or trillion
  ("one point five billion dollars").
- **Pocket TTS Spanish, Italian and Dutch no longer read prices and decimals
  as clock times** (#311). A number written with a dot ("$12.50", "3.25%",
  "1.50 metros") was read as a time ("doce y cincuenta"). A dotted time is now
  read as one only next to a time word ("a las 10.15", "alle 10.30", "om
  10.30", "10.30 horas").
- **English slash dates follow the date and the phone's region** (#311).
  Every date was read month first, so on a UK, Indian or Australian phone
  "05/12/2025" was "May twelfth" and "25/12/2025" "twenty-five/twelve/2025".
  A part over 12 now decides the order; otherwise a phone outside the US (and
  the few other places that write the month first) reads the day first ("the
  fifth of December 2025"). A date neither order can read is left as written.
- **More symbols are skipped instead of read as noise** (#311): ⏰ ⌛ ⏳ ⏩,
  arrows such as ⬅ and ↩, ‼ ⁉ ™ © ® ℹ, and enclosed letters such as 🆕 and 🆗,
  common in notifications.
- **A cloud alias's "Offline fallback" works in every case** (#319, #317). It
  failed when the two voices had different sample rates, and with none picked
  nobody spoke. Nothing picked now says "Automatic": your first on-device
  alias that speaks the language, then an installed voice of it, and in a
  language no on-device voice speaks, an on-device alias anyway. With no network the fallback
  speaks at once instead of after a timeout, and nothing is posted; when the
  provider refuses (key, credit, limits, its servers), the silent
  notification says "Cloud voice for <alias> failed" and who spoke instead,
  or, with nobody to speak for it, "Nothing else could read it." (#354,
  #371). An on-device voice that won't load gets the same, as "Offline voice
  for <alias> failed". Choosing a cloud voice no
  longer fills the field in by itself. In the app itself (Speak, the reader)
  there is no fallback yet.
- **An alias's offline fallback voice reads text with its own engine's
  text rules** (#306). When a voice failed and its fallback alias spoke
  instead, the fallback got the failed voice's rules: a cloud voice falling
  back to Pocket TTS German read "9:30 Uhr" as "nine thirty Uhr".
- **Settings no longer crashes when dark mode comes on** (#298). It crashed
  once when the screen was redrawn for the new theme and a row was laid out
  at zero width for a moment.
- **Setup's download step speaks to screen readers** (#281). TalkBack now
  announces the step when the downloads start and again when they end
  ("Setup complete" or "Install failed"). It used to say nothing after
  "Install selected" until the user explored the screen, however long the
  downloads took.
- **Download and install sizes are written the way Android writes them in
  your language** (#312): "45 Mo" in French rather than "45,0 MB" beside
  French text. They are also counted the way Android counts them (1 MB =
  1,000,000 bytes), so a size can read a little larger than before.
- **Settings → About's links no longer crash the app on a phone with no
  browser** (#312); they do nothing instead.
- **A full phone no longer crashes the Cloud voices screen** (#312): saving
  the downloaded provider or voice list now fails quietly instead.
- **A damaged settings file no longer crashes the app** (#312). The app
  and its speech service failed on every start until the app's data was
  cleared, which also deleted the user's aliases. Now the settings start
  over and setup runs again; aliases, app routes, effects and cloud keys
  are kept.
- **Android's "Listen to an example" reads a sentence in the voice's
  language** (#312). It used the app's language, so German Pocket read
  "Hello, this is Marmalade speaking." Languages the app has no sample for
  now get Android's own sample sentence.
- **Effect previews speak in the default voice's language** (#312). They
  read an English sentence, or one in the app's language, whatever the
  voice; a Japanese voice got "The quick brown fox…". Now they say the
  voice's own short greeting, as voice previews do.
- **Leaving the effect editor no longer stops a read** (#312). Going back
  from the editor stopped whatever was speaking, such as a text started on
  Speak; now it stops only the editor's own preview.
- **The primary alias is first in the alias list again** (#296). The list
  meant to show it first, then the aliases that route an app, but it kept
  every alias in the order it was made.
- **Every setup step now announces itself to screen readers** (#308).
  TalkBack reads each step's title when it appears (Welcome, the engines,
  the voice, battery, notifications and system default), and each title is a
  heading. Before, tapping "Get started" or Continue moved to a new step in
  silence.
- **The alias list no longer flashes "No aliases yet" while it loads**
  (#280), and "Update completed" → Next goes straight to it, without the
  Speak screen showing for a moment on the way.
- **No "recently used" notification without use** (#240). Opening the app,
  or an app update, no longer starts the 10-minute "Engine stays loaded"
  notification; it starts when the app reads something aloud. "Always"
  keeps its engine loaded after a restart as before, when an engine is
  installed.
- **On a phone whose text-to-speech language isn't English, Marmalade now
  gets that language's engine ready when it starts** (#240). It used to load
  the engine of the default English voice instead.
- **Pocket Japanese no longer runs on after the end of a sentence** (#207).
  In about 2% of sentences with voices from other languages (5% of the voice
  preview line), it went on for about 3 seconds more of near-silence,
  sometimes with a repeated word or a filler sound, before it stopped. The
  check that decides where speech ends now also accepts the way the Japanese
  model signals an end. Japanese also stops right at the end of the text
  when the model signals it only briefly (#221): in about 4 to 10% of
  sentences, depending on the text, about a second of near-silence had
  played first.
- **Pocket TTS no longer stops dead on a breath after a short sentence**
  (#223). After a sentence of up to four words ("Good morning." with a pause
  between sentences set, a short label read by a screen reader), a voice
  sometimes began a breath or a sound near full loudness, and it was cut off
  abruptly. Each piece of speech now ends with a short fade.
- **English text keeps its period at the end of the line on Hebrew, Arabic
  and Persian phones** (#161). The app isn't translated into those languages,
  so it shows English there, but its text was laid out right to left with the
  layout and sentence-final punctuation landed at the start of the line. Each
  line of text now takes its direction from its own words.
- **The app no longer crashes when several Pocket languages are used close
  together** (#181). Each Pocket language engine kept about 25 MB of the
  app's Java memory and stayed loaded for 10 minutes after it last spoke, so
  speaking in many languages within a few minutes (TalkBack on multilingual
  text, or trying out voices) ran the app out of memory. The Pocket engines
  now share that memory, at most three engines stay loaded, and the least
  recently used one is unloaded first.
- **Years before 1900 are read as years** (#191, #192): English Pocket TTS
  read "in 1850" as "in one thousand eight hundred fifty" and "1600" as "one
  thousand six hundred". A year after words like
  "in", "since", "of" or "year", after a month, before "AD", as a decade ("the
  1850s") or on a line of its own is now read the way people say it
  ("eighteen fifty", "sixteen hundred", "ten sixty-six"). Counts such as
  "1234 people" are read as numbers as before, and so is a count ending a
  sentence after "of" ("a total of 1250.", #306).
- **"$1999" is read as a price, not a year** (#192): English Pocket TTS read
  it as "nineteen ninety-nine dollars", which sounds like $19.99. An amount
  from 1900 to 2099 with a currency after it is now read as "one thousand
  nine hundred ninety-nine dollars", and so is a number written with a
  thousands comma ("1,999 people").
- **"7:05 am" is read as a time** (#188): a lowercase "am" after a time was
  read as the word "am" in English ("seven oh five am", heard as "I am") by
  Pocket TTS. The app now writes it as
  "AM", which they read as letters, and "7 pm" or "9am" without minutes reads
  as a time too ("seven PM"). "a.m." and "p.m." are unchanged.
- **Voice previews speak the voice's language** (#182): a preview used to say
  "Hello, I'm …" in the app's language, so on an English phone the Japanese
  voices read English. Each language now has its own short line, in the
  language the engine will speak.
- **Other apps no longer see the retired Kokoro voices after the update**:
  on the first start after updating, the voice list the app gives other apps
  (screen readers, system settings) could still name Kokoro's voices for a
  moment. They are never
  listed now; an app that saved one still speaks with its replacement.
  The app's own voice pickers no longer show a retired or withdrawn Pocket
  voice for a moment after an update either.
- **Setup no longer says "Setup complete" when every download failed**: the
  download step now says "Install failed" when nothing installed.
- **Retrying a failed download no longer shows the old error**: in setup,
  on the Engines screen and on an engine's page, the error could come back
  over the new download while it was running.
- **A failed download's error stays until you deal with it**: leaving and
  reopening the Engines screen, an engine's page, the voice picker or the
  alias editor used to wipe a failed download's error, its Retry and its
  "Remove download". Engines and voice packs now keep the error until you tap
  Retry, Remove download or Dismiss (shown when there's no partial download to
  remove), or uninstall. Restarting the app still clears it.
- **"R$" and "US$" read as reais and dollars**: Pocket's French, Spanish
  and Italian voices now read "R$" (and French and Italian "US$") as reais
  and dollars.
- **Chinese with a "・" in a name is no longer read as Japanese**: with
  automatic language on, "迈克尔・乔丹说" was read with Japanese rules.
- **German dates read naturally**: "am 14. März" was read "am vierzehnte
  März" (now "vierzehnten"). A date without its year ("28.02.") is read as a date
  instead of two numbers.
- **Names and borrowed words no longer switch the language**: with
  automatic language on, short English sentences with a name or a borrowed
  word in them could be read in another language ("Marco Polo traveled to
  China." in Italian, "Cappuccino time." too). Text now stays in your
  phone's language (or the one the app asks for), or in your voice's own
  language if it isn't English, unless a sentence is clearly in another
  language.
- **Low memory no longer kills a read under "Keep engine loaded: Always"**:
  when the phone runs critically low on memory, Marmalade now unloads engines
  it hasn't used for a minute, never the one speaking, instead of letting
  Android close the whole app.
- **Voices stay in the voice lists while their engine updates**: during an
  update's download the engine's voices disappeared from the voice picker,
  the alias editor and the language choice for reads and shares, though the
  old version kept working until the update finished.
- **An update cut off at its last step keeps the engine**: if the app was
  closed (or the phone ran out of battery) just as an update replaced the old
  files, the engine was gone and had to be downloaded again. The old version
  now comes back on the next start. An old version that can't be fully
  deleted no longer makes the update fail.
- **A broken update no longer removes the engine**: an update whose unpacked
  files turned out incomplete deleted the old version too. The old version now
  keeps working and the card shows the failed update.
- **Updating or removing Pocket no longer damages a voice**: a sentence
  waiting to start at that moment could delete its voice's prepared data, so
  that voice's next sentence took longer to start.
- **The speed estimate resets after an engine update even if you leave the
  screen**: an update that finished after you left the Engines screen kept
  the old version's measured speed, which drives the speed-up warning.
- **An article no longer starts reading by itself half an hour after you
  paused a shared text read over it** (#340). Both now stop, and Play picks
  the article up at its place.
- **A paragraph with an emoji starts speaking as soon as any other does**
  (#340). Its emotion's tone used to need the whole paragraph rendered
  first, a long silence for a long paragraph.
- **"Loading article…" gives up after a minute on a site that answers very
  slowly** (#340), instead of waiting until it had sent 5 MB.
- **An automatic update never cuts off speech** (#340): while the screen
  reader, the reader or Speak is using an engine, its update waits and is
  applied once the engine is free. One cut off by a dropped connection is
  tried again within 15 minutes while the phone stays on Wi-Fi.
- **Stop works while Speak is still preparing a very long text** (#340). A
  tap in that moment was missed, and the text then played anyway.

## [1.3.4] - 2026-11-07

A bug-fix release: fixes from main only, without its new features and
setup changes.

### Fixed
- **Voices read through abbreviations**: no voice breaks off or pauses after
  the period of an abbreviation, an initial or an acronym ("Fig. 3", "Dr.
  Smith", "J. R. Tolkien", "the U.S. Army") as if the sentence had ended.
  Before, a Kokoro voice could break off there, a Kitten voice took a full
  sentence pause, and a VITS voice could read "Prof." on its own.
- **Per-app routing after deleting an alias** (GitHub #32): deleting an
  alias now frees the apps that were routed to it, so they can be routed to
  another alias again. Before, the routing sheet showed such an app as
  "Routed to" a long code and wouldn't let it be ticked. Apps left stuck
  this way by earlier versions are freed when you open the Aliases tab.
- **Apps that ask for Marmalade's default voice get one**: when your primary
  alias used a voice Marmalade doesn't offer to other apps (one whose engine
  or voice pack has been removed, or a developer voice), apps asking for the
  default or current voice got nothing back, and setting the language to
  English failed, though speaking still worked. Marmalade now offers an
  installed voice as the default, and your primary alias keeps speaking.
- **Other apps see British English as fully supported**: with a British
  voice installed (Kokoro's British voices or the Jenny pack), Marmalade told
  apps it spoke English but not British English, so a voice picker that
  groups voices by country could leave it out.
- **On-device voices come first in other apps' voice lists**: once you added
  a cloud API key, apps listing Marmalade's voices saw the cloud voices
  first, so an app that takes the first voice of a language could pick one.
  On-device voices now come first. An app asking for a language's default
  voice now gets an on-device voice whenever one speaks that language, even
  when a cloud voice matches the region more closely (an on-device American
  English voice over a cloud British one for British English).
- **Stopping a cloud voice is instant**: with a cloud voice speaking for
  other apps, a stop (TalkBack sends one on almost every gesture) left the
  next sentence waiting until the cancelled request finished or timed out,
  up to a minute. A stop now ends the request at once.
- **A sentence starting while Marmalade unloads an idle voice is no longer
  cut off**: in a rare race, a Pocket sentence that began just as Marmalade
  freed the idle Pocket voice's memory stopped within a word.
- **Voices come back after the app's database is reset**: when the app had to
  rebuild its database from scratch, the voice lists stayed empty ("No voices
  available") until you cleared the app's data. Marmalade now restores its
  voice catalog on the next start.
- **A time no longer runs into the next word**: "at 9:30 tomorrow" was read
  as "nine thirtytomorrow", and "3:15 p.m. today" as "three fifteenp.m.".
- **Text with "<" and ">" in it is read whole**: "I <3 you" or "x < 5 and
  y > 3" no longer loses the words between the two signs. Only real HTML
  tags are removed, and a standalone "<3" reads "heart".
- **"#1" is read as "number one"**, not "hashtag one".
- **"C#7" reads "C sharp seven"**: a note letter followed by "#" was read
  as "Cnumber seven", and a "#" inside a word as "hashtag" ("abc#def").
  A "#" after a letter is now left alone, except after a note letter, which
  reads "sharp" (chords, and the C# and F# languages).
- **A sentence ending in "I" gets its pause**: with a pause between
  sentences set, "Neither did I. Then we left." now pauses after "I", as
  does a sentence ending in another one-letter word ("Così è."). Initials
  ("J. Smith") and "p. 12" still take none.
- **Prices with one decimal and a scale word**: "$3.5" is read as "3
  dollars and 50 cents", not "5 cents", and "$1.5 billion" as "1.5 billion
  dollars", not "1 dollar and 5 cents billion".
- **Back steps back through setup**: the phone's Back gesture or button used
  to close the app from any setup step. It now goes back one step; on the
  welcome screen it still leaves the app. While an engine is downloading,
  Back does nothing. The on-screen Back button on "Choose engines" is gone.
- **Setup is readable with Android 16's expanded dark theme** (GitHub #39):
  the screens no longer turn light behind light text when the phone's dark
  theme is set to darken every app.
- **The API key field hides your key**: the key field under Engines → Cloud
  voices is now a password field. The key is masked unless you tick "Show
  key", and the keyboard doesn't suggest it or learn it.
- **Spoken text stays out of the system log**: the Pocket engine wrote the
  start of every sentence it spoke to Android's system log, and Japanese text
  could land there when it failed to parse. Those lines now record lengths
  only.
- **Effect names in your language**: the built-in effects ("Cave",
  "Telephone" and the rest) showed in English in every language. On the
  Effects tab they now follow the app's language, and a duplicated effect is
  named "… copy" in your language too.
- **Smaller fixes**: an open dialog or sheet stays open when you rotate the
  phone, and an API key you were typing stays in its field; a cloud provider
  with one voice says "1 voice", not "1 voices"; TalkBack's heading
  navigation finds each screen's title, and it reads an effect's chips in
  full ("Low-pass, 3446 Hz" rather than "LP 3446Hz"); effect cards are
  spaced like the engine cards.
- **Licences**: the licence list now credits Apache Commons IO and Apache
  Commons Lang, which ship with Commons Compress.

## [1.3.3] - 2026-10-23

### Added
- **Pauses between sentences** (GitHub #10): an alias can add a pause after
  each sentence, set with "Pause between sentences" under Speed in the alias
  editor: Natural (as before), Short (+0.25 s), Medium (+0.5 s) or Long
  (+1 s). A paragraph break gets one and a half times as much. It works for
  every on-device voice, in the reader, in Speak, for shared text and for
  other apps that use Marmalade as their voice, and it speeds up and slows
  down with the speech. A period after an abbreviation such as "Fig." or
  "Dr." gets no pause. When the phone is busy preparing the next sentence,
  that wait counts towards the pause instead of adding to it. A single
  sentence, like a screen reader's item, has nothing to pause between, so it
  sounds the same as before.

### Changed
- **The selected tab's name is bold** in the bottom bar.
- **The Google Play version no longer links to GitHub Sponsors** from
  Settings, because Play's payment rules don't allow links to outside
  payment pages. The F-Droid and GitHub versions keep the link.

### Fixed
- **Swiping away "Loading article…" cancels the article**: on Android 14 and
  later it could be swiped away, and the article still started reading once
  it had loaded.
- **Hindi reads in whole sentences**: long Hindi text is now split at the
  danda (। and ॥), Hindi's full stop, instead of at commas or in the middle
  of a sentence, and an article's short opening Hindi sentence is no longer
  mistaken for page clutter.
- **Hindi words with ड़ or ढ़ no longer break in the middle**: Kokoro's Hindi
  voices read the sound as a full stop inside the word (बड़ा, पढ़ना).

## [1.3.2] - 2026-10-18

### Fixed
- **Voices no longer sound shaky at other speeds**: at any speed other than
  1.0×, set by another app's speech rate (for example ReadEra, Moon+ Reader
  or Android's text-to-speech settings) or in the reader, voices took on a
  fast vibrato and sounded robotic. Speeding up and slowing down now keeps
  the voice smooth.

## [1.3.1] - 2026-10-17

### Changed
- **Better with TalkBack and large text**: voice lists and the alias sheet
  say which choice is selected, engine speed meters are read out ("Speed:
  Fast"), and decorative marks are no longer read aloud. Alias chips and
  the theme mode chips wrap instead of being cut off at large font sizes,
  and the reader's background swatches are easier to tap.
- **Easier-to-read buttons in the dark Midnight and Berry themes**: their
  labels are dark on the light blue and red, where white was hard to read.

### Fixed
- **F-Droid build**: the F-Droid build of 1.3.0 did not match ours, so F-Droid
  could not publish it. The F-Droid APK no longer carries the startup
  profile that made the two builds differ, so F-Droid users get updates
  again.

## [1.3.0] - 2026-10-16

### Added
- **Hear a voice before you pick it**: in the alias editor's voice picker,
  each voice on your phone has a speaker button that speaks a short sample
  in that voice. Tap it again, pick a voice or close the picker to stop it.
  Cloud voices have no sample button, so nothing is sent to a provider
  unless you choose that voice.
- **Setup lets you hear the voices**: the last part of setup no longer asks
  you to fill in an alias form. It lists the voices on your phone, each with
  a speaker button to hear it, with one already picked for you: voices in
  your phone's language first, from the engine the phone check recommends.
  Tap "Use" and that voice becomes your first alias, named after it. Speed
  and effects are in Aliases whenever you want them.

### Changed
- **A more polished look**: cards, sheets and menus sit on soft layered
  surfaces with gentle shadows, and lists, sheets and selections move
  smoothly. Dark mode uses warmer stone greys, and secondary text and
  dividers are quieter in both modes. The navigation bar, Speak, Aliases,
  the reader, Settings and setup all get the new look; the Marmalade
  wordmark uses its font's own weight.
- **Shorter engine names**: engines are called by their short names, such
  as "Pocket TTS" and "Kokoro", across the app. An engine's version is
  still listed under About on its details screen.
- **Cleaner sliders**: the speed and expressiveness sliders no longer draw
  a row of dots along the track. They still stop at the same values, with
  a light tap at each one.
- **Voice samples on the Voices screen**: the sample button is a speaker
  that turns into a stop button while it plays, and only one voice plays at
  a time. Cloud voices no longer have one, so a sample never spends your
  provider credit.
- **Effect sliders in light mode**: the effect editor's sliders show their
  track again against the light background.
- **Background step for everyone**: setup asks everyone about running in
  the background, which keeps long reads going with the screen off. It is
  still one tap to skip.

## [1.2.0] - 2026-10-13

### Added
- **Choose who reads an article**: the reader's speed button is now a
  voice and speed button, a speaking-person icon with the speed on a small
  badge whenever it isn't 1×. Tap it to pick another of your aliases or
  another speed in one place; the play controls sit in the middle of the
  bar. The paragraph being read starts again in the new voice, and your
  pick stays for the rest of the article even if you change your primary
  alias. The speed is set with the same slider as in the alias editor. A
  new alias reads at its own speed, unless you chose a speed in the reader:
  that speed stays until you slide back to the alias's own speed.
- **"What's new" after an update**: the first time Marmalade opens after
  an update, a short pop-up lists what changed. It shows once per update
  and never on a fresh install; Settings → About → What's new opens it
  again any time.
- **Expressiveness for Pocket voices**: an alias that uses a Pocket voice
  now has an Expressiveness slider, from Steady to Lively. Steady suits a
  screen reader; Lively suits an audiobook. Each alias keeps its own
  setting, and "Reset to default" goes back to the engine's own.
- **Credits in the voice picker**: voices whose recordings come from a
  named person, donor or corpus now show who, and the licence, under
  their name (for example "Voice donor · CC0" or "Dioco · model by Bryce
  Beattie").
- **Five new Pocket voices**: Mary, Rita, Stephen, Ramone and Jenny join
  the Pocket voices in its next download. Mary, Rita, Stephen and Ramone
  are people who gave their voices to Kyutai's voice-donation project for
  anyone to use; Jenny is the Irish voice of the Jenny (Dioco) recordings.
  They appear once Pocket is updated on the Engines screen.

### Changed
- **Engine quality is a meter**: in setup and on the Engines tab, each
  engine's quality now shows as a four-segment meter like its speed,
  instead of a word. Pocket and Kokoro fill all four segments, Kitten
  three and VITS two. TalkBack reads the grade (for example "Audio
  quality: Excellent").
- **Reader contents open from the side**: the reader's table of contents
  now slides in from the right edge of the screen (the left in
  right-to-left languages) instead of rising from the bottom, opens on the
  section being read, and closes with a tap outside it, a swipe back or
  Back.
- **Pocket finishes installing sooner**: once its download is done, Pocket
  now unpacks several times faster. The download holds the same files,
  packed in a format phones unpack much faster; it grows from 100 MB to
  113 MB. A Pocket you already have needs no update: its files are the
  same.
- **No more stutter when a voice can't keep up**: when an engine can't
  render as fast as it speaks at the chosen speed (a slower phone, or a
  high speed), Marmalade now plays each sentence or clause whole once
  enough of it is ready, so any wait falls between sentences instead of
  breaking one up, including after you speed up the reader mid-article.
  Where the engine keeps up, speech starts as quickly as before. On a Pixel 6a, Kokoro at 2× through system text-to-speech now
  pauses once for about a second before a long sentence, where it used
  to stop several times inside it. The pause allows for one part of the
  sentence rendering about twice as slowly as usual, which happens now and
  then on a phone and would otherwise still break the sentence up.
- **The speed warning says what you'll hear**: it now reads "Your phone may
  have a hard time generating speech at this speed which will show as
  pauses between sentences." It shows at exactly the speeds where Marmalade
  switches to playing whole sentences, and the speed it measured for an
  engine starts over when you read in another language instead of mixing
  the two.
- **Reading in the app keeps up with the screen off**: the reader, the
  Speak screen and shared text now run on the phone's fastest cores while
  they speak, as Marmalade already did for other apps (Android 12 and
  later). On a Pixel 6a with the screen off, Kokoro renders about twice
  as fast and no longer pauses mid-sentence at normal speed, and a long
  read uses less battery per hour of listening, not more.
- **Speed estimates match**: on Android 12 and later, setup and the speed
  warning now expect every engine to render at that faster rate. On phones like the Pixel 6a, the
  speed warning no longer shows for Kokoro at normal speed (it starts just
  above 1.25×), and setup recommends Pocket on somewhat slower phones than
  before.
- **Setup lists the recommended engine first**: the engine marked
  Recommended for your phone now leads the setup list and is ticked to
  install, and the rest keep their usual order.
- **Setup waits for the phone check**: the setup engine list now appears
  once Marmalade has finished checking your phone's speed, already sorted
  with the recommended engine at the top. Until then it shows "Checking
  your phone…". If the check takes longer than 20 seconds, the list shows
  anyway.
- **The two Jenny voices have names that tell them apart**: the VITS
  Marmalade voice is now "Jenny (Dioco, VITS)" and Pocket's is "Jenny
  (Dioco)", whose credit line now reads "Dioco". Aliases using either keep
  working. Voice search names an on-device engine once instead of twice.
- **Pocket voices sound steadier by default**: Pocket now speaks at
  Kyutai's recommended setting, near the Steady end of the slider, with
  fewer slips. To get the livelier sound of earlier versions, move an
  alias's Expressiveness slider all the way to Lively.
- **Pocket uses Kyutai's September 2026 English model**, retrained to
  cope better with text that has no full stop at the end. The new Pocket
  download also sizes the model's working memory to each sentence. On a
  Pixel 6a, Pocket starts speaking sooner (about 0.37 s instead of
  0.55 s), renders about 18% faster and needs about 200 MB less memory at
  its peak. An installed Pocket offers the update on the Engines screen.
- **Pocket voices are ready on first use**: the new Pocket download carries
  every voice already prepared, so the first sentence in a voice you
  haven't used before no longer waits while the phone prepares it. On a
  Pixel 6a it starts speaking in under a second (it took up to several
  seconds) and uses about 0.4 GB of memory instead of 1.1 to 2.6 GB.
- **No pause between paragraphs**: when Marmalade reads an article or a
  long shared text, one paragraph now runs straight into the next instead
  of stopping briefly at every paragraph break.
- **Kitten starts speaking sooner**: the built-in Kitten voices now
  stream each sentence in short slices (half a second, then one, two and
  four seconds) instead of rendering the whole sentence or clause before
  the first sound. The model is Kitten Nano 0.8, cut into two parts so the
  voice part can render piece by piece. Stopping or skipping cuts the
  render in flight short, as before.
- An installed Kitten from an earlier version is replaced from the copy
  inside the app the first time the new version starts (no download),
  and installing Kitten from the Engines screen copies it from the app
  instead of downloading it.
- **Kitten plans each sentence faster, and the app is about 9 MB
  smaller**: Kitten's text-reading step now uses a small model trained
  for Marmalade (3.4 million weights instead of ALBERT's 5.8 million) that
  gives Kitten the same timing and pitch to within a few milliseconds and
  hertz. On a Pixel 6a, planning a sentence takes about 200 ms instead of
  350 ms, the first sound comes about 190 ms sooner (360 ms instead of
  550 ms), Kitten loads in about 0.6 s instead of 1.0 s, and it renders
  about 13% faster. An installed Kitten is updated from the copy inside
  the app the first time the new version starts, once (no download).
- **Kokoro starts speaking much sooner**: Kokoro voices now stream each
  sentence in short slices, the way Kitten does, instead of rendering a
  whole sentence (or a short first piece of it) before any sound. Kokoro
  also reads text with a lighter model: English with a small one trained
  for Marmalade, the other languages with a lighter copy of Kokoro's own.
  On a Pixel 6a, the wait before the first sound fell from about 2.1 s to
  about 0.8 s on everyday English sentences (the slowest sentence from
  about 8.5 s to under 4 s), from about 3.1 s to about 1 s at the start of
  long paragraphs, and from about 3.7 s to about 1.5 s in Spanish. Kokoro
  loads in about 1 s instead of 3 s and needs about 110–230 MB less memory
  at its peak. In exchange it keeps the processor busier while speaking:
  about 35–70% more processor time per minute of speech on that phone.
  This needs the updated Kokoro download (v26): an installed Kokoro keeps
  working as before and shows an update on the Engines screen.
- **Kitten uses much less memory**: about 230 MB less once loaded (on a
  Pixel 8a, about 110 MB instead of 340 MB), at the same speed.
- **Kokoro gives memory back between sentences**: about 180 MB less is
  held while reading.
- **Faster on phones with one extra-fast core**: with the screen off,
  Android often keeps apps off a phone's single fastest core, and the
  engines used to plan a thread for it anyway. They now leave it out
  when the phone has at least two other fast cores. On a Pixel 8a,
  Kitten renders about 25% faster and uses about 40% less processor
  time; Kokoro about 4% faster. The thread setting in Advanced settings
  still overrides this.
- **Kokoro German starts speaking much sooner**: the German voice
  (Thorsten) now streams each sentence in short slices instead of
  rendering it whole before any sound, and reads text with a lighter copy
  of its own text model. On a Pixel 6a with the screen off (Android 12 and
  later, where the app reads on the phone's fastest cores), the wait
  before the first sound fell from about 1.2 s to about 0.4 s, it loads in
  about 0.6 s instead of 1.7 s, and it renders about as fast as before.
  It needs up to about 130 MB less memory at its peak, and about 30% more
  processor time per minute of speech. On Android 11 and older the app
  reads on slower cores; measured on the same phone with that placement,
  the first sound also comes about three times sooner, but it renders only
  just faster than it speaks. This needs the updated Kokoro German
  download (v28): an installed Kokoro German keeps working as before and
  shows an update on the Engines screen.
- Kokoro loads about 0.7 s faster: its Mandarin dictionary now loads the
  first time a text has Chinese characters, not every time.
- **Pocket TTS starts speaking in about half a second and renders faster
  than real time**: it streams each sentence in short
  slices while it renders, decoding on a second thread, and no longer
  copies its whole voice state twice for every 80 ms of audio. On a
  Pixel 6a with the screen off, the wait before the first sound went from
  over a minute to about half a second, and a minute of speech takes
  about 36 s to render instead of about 23 minutes, almost never with a
  gap (one 0.02 s pause in 28 test sentences, none in six long
  paragraphs): it keeps a few seconds of audio ready in case the phone
  briefly slows the decoder down.
  Same model; the audio is unchanged apart from the fix
  below. Pocket also reads its voice sample once per voice instead of
  before every sentence.
- **Setup recommends Pocket on most phones**: the setup guide now marks
  Pocket TTS as Recommended on any phone fast enough to keep up with it at
  normal speed with room to spare (a Pixel 6a is), and the built-in Kitten
  on slower phones. Kokoro is still offered, just not marked Recommended.
  If you install the recommended engine during setup, your first voice
  uses it.
- **Speed bars updated** from a new test of every engine on the same phone
  (a Pixel 6a): Pocket now shows three bars instead of one, Kokoro and
  Kokoro German two instead of three; Kitten and Jenny keep four.

### Removed
- **The Pocket voice Marius**, which sounded much worse than the others.
  Voices and settings that used Marius now use Alba.
- **The Kokoro voice Sky** is no longer offered; voices and settings that
  used Sky now use Heart.

### Fixed
- **Setup in light mode**: a ticked engine card now has a deeper tint than
  the others. It used to turn the same colour as the page, so the engine you
  picked looked like the odd one out.
- **The reader follows a new primary alias**: an article already open in
  the reader kept the voice it started with after you made another alias
  primary, so coming back to it (or sharing the same link again) still
  read in the old voice. Changing the primary alias, or its voice, speed
  or effect, now moves the open article to it: the paragraph being read
  starts again in the new voice.
- **German text is recognised as German**: Marmalade's language detection
  now knows German. A German article in reader mode, or German text shared
  to Marmalade, was taken for English and read by an English voice; it now
  stays on, or moves to, a German voice such as Thorsten. With no German
  voice installed, Kokoro voices that detect each sentence's language now
  read German sentences with German pronunciation rather than English.
- **System text-to-speech hands German to Kokoro German**: an alias on a
  Kitten or Pocket voice with language detection on sent other languages
  only to a Kokoro voice of that language, and Kokoro has no German voice,
  so German stayed on the English voice. German now goes to Thorsten when
  Kokoro German is installed, the same choice reader mode and shares make.
- **System text-to-speech's language switch works for ordinary apps**: an
  alias with language detection on moved other languages to a voice of
  that language only for apps that set neither a voice nor a language.
  Android fills in the default voice for every app that sets a language,
  which is most of them, and that blocked the switch. Only an app that
  picks a different voice on purpose now keeps it.
- **No stray digits reach the voices from espeak**: espeak's dictionaries
  leave a few digits in their pronunciations, for example in the German
  "aneinander-geklebt" or in a lone Cyrillic letter such as "л" in English
  text. Marmalade now removes them for every engine; no voice has a sound
  for them.
- **Hindi voices pause at the end of a sentence**: Kokoro's Hindi voices
  ran from one sentence into the next at a danda (।), Hindi's full stop.
  It now gets the same pause as a full stop.
- **The buttons that open Android's settings land on the right page on
  every supported Android version**: "Open system TTS settings" in setup
  and "Set as system TTS engine" in Settings open Text-to-speech output,
  and "Allow background activity" in setup opens Android's prompt. Each page is checked before it opens, so no
  "Open with" chooser appears; if a phone lacks the page, or it closes at
  once, the next nearest page opens instead, ending at Settings' home. The
  old fallback for Text-to-speech, the language list, is no longer used.
- **Kokoro German no longer pauses after a short first sentence**: when a
  short sentence ("Guten Morgen.") came before a long one, Kokoro German
  rendered the whole long sentence before playing any of it, a pause of
  about 1.2 s on a Pixel 6a (up to 2 s at faster speeds). It now starts a
  long sentence with its first phrase, cut at a comma, whenever the audio
  still playing won't cover the wait. On that phone the pause is gone up
  to 1.5× speed. Kokoro voices still on a download from before v26 get the
  same fix (about 1.9 s down to about 0.4 s at normal speed); the current
  Kokoro download didn't pause there.
- **Voices stay available while an engine update waits**: when a newer
  download of an installed engine was published, its voices disappeared
  from the voice picker, the alias editor and first-run setup until the
  user took the update, and the engine page's Voices button was greyed
  out. The old download still works, so its voices now stay pickable
  until you update. A Pocket still on its previous download lists only the
  voices it has.
- **A Pocket voice missing from an older download no longer fails**: an
  app asking for one of the new Pocket voices (Mary, Rita, Stephen, Ramone
  or Jenny) by name while Pocket is still on its previous download now
  hears the default voice, Alba, instead of an error. Until Pocket is
  updated, other apps are offered only the voices it actually has.
- **Pauses follow the punctuation that ends a phrase**: when a phrase
  held a decimal number, a time or a range ("3.5 dollars, not 4",
  "10:30; then", "Seiten 10–20 lesen."), the Kokoro, Kitten and VITS
  Marmalade voices paused for the mark inside it (the point, colon or
  dash) instead of the comma, semicolon or full stop that ended it, so
  sentence-end pauses were lost. They now pause for the mark that ends the phrase.
- **German "aneinander" no longer has a stray sound**: the word reached
  the German voices with an extra unknown symbol in the middle.
- **A spaced en dash is read as a pause**: an en dash between words
  ("Hallo – wie geht's?"), common in German typing, reached the Kokoro and
  Kitten voices as an unknown symbol mid-sentence. They now pause there as
  they do at an em dash, and VITS Marmalade voices pause at either dash
  too.
- **Speed warning forgets old measurements after an update**: the warning
  for fast speeds now ignores how fast a voice ran on the previous app
  version, or before its engine was updated, so an engine that got faster
  is no longer flagged until it has been used for a while.
- **Spanish no longer reads "á" as "a acentuada"**: older Spanish books
  write the one-letter words "a", "e", "o" and "u" with an accent ("fué á
  la casa ó al campo"). On-device voices now read them as the plain words
  instead of naming the accented letter.
- **German speaks again**: since 1.1.0 the Kokoro German engine, and
  German text read by Kokoro, failed on every phone before saying anything.
- **Pocket no longer muddles part of long sentences**: in long sentences
  (the two test sentences of 7 seconds or more), about two seconds of
  audio starting half a second in was decoded slightly wrong, because
  decoding 64 frames at once overflowed the decoder's memory of recent
  audio. It now decodes in batches small enough to be exact.
- **Pocket reads long web addresses instead of failing**: a single very
  long word, such as a web address of a few hundred characters, could
  stop Pocket partway through the text with a cloned voice made from a
  long recording. Pocket now reads such a word in pieces.
- **Pocket no longer adds a stray period at line ends**: a line ending in
  a comma, a colon or a closing quote got an extra "." added, so
  `a,` then a new line read as "a,. b". Pocket now keeps the line's own
  punctuation and only adds a sentence break where there is none.
- After text you share interrupts an article, the article picks up again
  at the start of the sentence it was in (on-device voices), not partway
  through a word. With a cloud voice it picks up at the start of the
  passage it was reading (up to about 1000 characters, usually the whole
  paragraph).

## [1.1.0] - 2026-10-03

### Added
- **Reader mode**: share a web page to Marmalade and it extracts the
  article and reads it aloud — paragraph-by-paragraph playback with the
  current block highlighted and auto-scrolled, a player notification
  with transport controls that reopens the article at the position you
  left, a table of contents, a typography sheet (font size stepper,
  line width), a reading-speed sheet that starts at your alias's speed
  and changes speed live without restarting the paragraph, tap-a-paragraph
  to play from it, and junk-block filtering (site menus, related-article
  lists, infoboxes and citation markers are skipped) with an honest
  "short extraction" banner when a page resists extraction. The next
  block synthesizes while the current one plays, so paragraph gaps are
  short. Article extraction runs entirely on-device (Readability4J); the
  page is fetched once, and nothing about your reading is sent anywhere.
- **German, for real**: a native German voice engine (**Kokoro German
  v1.0**, downloadable). It speaks with Thorsten Müller's voice — the
  Thorsten-Voice dataset was recorded and donated by him specifically
  for open TTS — fine-tuned on the Kokoro architecture, quantized to
  int8 with the pitch/prosody predictors deliberately kept at full
  precision after they proved intolerant to quantization. Word-error
  rate matches the full-precision reference exactly, and two native
  speakers rated the candidate 4.5/5 and daily-usable (issue #1 — thank
  you!). Comes with an on-device German pronunciation pipeline: number,
  date and unit normalization, an override lexicon, and a German G2P
  that matches the reference phonemization.
- **German and Bulgarian partial support** on the existing Kokoro
  voices: pick the language explicitly and any Kokoro voice will speak
  de or bg — with a noticeable accent, which community reviewers called
  charming and tolerable. Honest tiering: automatic language detection
  and the system-TTS language claims still only advertise the languages
  with native support, so nothing routes to the accented tier unless
  you ask for it.
- **A new engine: VITS Marmalade** — Marmalade's own on-device runtime
  for Piper-class VITS voices, organized as per-language downloadable
  voice packs. It debuts with one English voice, **Jenny (Dioco)**: a
  ~58 MB pack of a voice Jenny recorded herself expressly for TTS,
  independently trained from scratch with permissively licensed weights
  and data (her attribution ships in the pack and the in-app licenses
  screen). It's light enough to run well on very slow devices. More
  language packs are already built and will ship as they pass community
  review.
- **Language sample pages** for community review — recorded samples of
  candidate voices (German, Ukrainian, Russian, Icelandic, Swedish,
  Kazakh, Norwegian) are published on the project's GitHub Pages so
  native speakers can grade them before anything ships. Ukrainian is
  currently held after exactly that feedback: the reviewed voices
  aren't daily-usable yet, so they stay out until they are.
- **Language-aware voices**: when your default voice doesn't speak an
  article's or a shared text's language, Marmalade reads it with an
  installed on-device voice that does. Cloud voices are never picked
  automatically.
- The **Sponsors** row in Settings now ships in both flavors.

### Changed
- **Speed is now a true time-stretch on every on-device engine.** Kokoro,
  Kitten and Pocket used to feed your speed into the model (Pocket dropped
  it entirely — issue #7); model-side speed audibly degraded articulation
  and silently saturated around 1.85–2.2× no matter what you asked for.
  Every on-device engine now renders at its natural pace and the requested
  speed is applied as a tempo stage afterwards, so 2.0× actually plays in
  half the time — on the Speak screen, the reader, and system TTS
  (screen readers included). Sentence pauses scale with the speed too.
  Cloud voices still pass your speed to the provider, which renders it.
- **Speed-aware buffering**: at high speeds the app now pre-buffers
  enough synthesized audio to avoid mid-text stalls where playback
  outruns synthesis. The alias editor and the reader's speed sheet warn
  you when a speed is likely to stutter, based on how fast the chosen
  engine actually runs on your device.
- **Kokoro starts speaking sooner.** Text is chunked by how much work
  each piece is for the model rather than by character count; long
  Chinese and Japanese sentences are cut at clause marks and played as
  each piece is ready; and when nothing is playing, a long first sentence
  starts with a short opening piece, cut at its first comma or similar
  break. A long Chinese run-on sentence that took about 30 seconds to
  start on a Pixel 8a now starts in about two.
- The themed (single-colour) app icon on Android 13+ is now a plain jar
  silhouette with the sound waves, without the cut-out face.
- The Google Play build no longer shows developer options, or voices of
  engines that are only offered on F-Droid.

### Fixed
- **Offline / hardened-Android crashes** (issue #12): opening the Cloud
  voices screen with the Network permission revoked (GrapheneOS's
  per-app toggle) crashed the app — network errors now surface
  gracefully. Sharing a URL while offline no longer crashes the reader,
  and a share speak request that the system refuses to start now
  shows an error toast instead of failing silently.
- **Word endings are no longer swallowed at high speeds** (issue #8):
  Kokoro and Kitten trimmed a fixed slice off each chunk's tail, which
  ate final consonants at 2×. The trim is now amplitude-aware — it only
  removes actual silence.
- **Text preprocessing** got a sweep of pronunciation fixes:
  thousands-separated numbers and currency amounts verbalize correctly
  ("$1,234.56" no longer reads digit-by-digit), "¥" amounts say "yen"
  (not "yens"), over-long decimals no longer half-match, scene-break
  symbol lines (asterisks, dinkuses, ■) are treated as breaks instead
  of being read out, superscript footnote markers are dropped, and
  hard-wrapped text (emails, plain-text notes) is re-joined so
  line breaks mid-sentence don't become sentence breaks. Parenthetical
  asides get a natural spoken pause, ~30 words espeak mispronounces
  ("yeah", "gauge", …) are respelled, and common heteronyms ("lead",
  "tear", …) pick the right reading from context — ported from the
  Marmalade TTS CLI so both stay in lockstep.
- Kokoro's espeak-backed languages no longer read stray language-switch
  markers aloud when a foreign word appears mid-sentence.
- The reader recognizes sentence endings before CJK closing brackets.
- The email preprocessing rule was accidentally quadratic — very long
  texts with many @-signs preprocessed slowly. Now linear.
- A cloud voice's offline fallback now actually takes over when the
  provider can't be reached. Before, the fallback was never used and you
  got an error instead of speech.
- Very long sentences with little or no punctuation are no longer cut
  off partway. They're split at a natural break instead.
- **Stop, Next and tapping a paragraph respond quickly**: cancelled
  speech stops rendering at once instead of finishing in the background,
  and Next plays the paragraph that's already prepared.
- A paused read is no longer resumed by another app's notification
  sound, and media-button Stop/Pause work even before the first audio.
  Android 13+ media controls now show a Stop button.
- Speeds above 2× no longer crash the speed stage, and the speed stage
  no longer clips the last few milliseconds of speech.
- **Cloud provider safety**: an updated provider list can no longer move
  a built-in provider's address to a different site. If that ever
  happens the app shows "Update the app to keep using it" instead of
  sending your API key to the new address. A key saved for a provider
  that comes only from the downloaded list stays tied to the address it
  was saved for.

### Removed
- The Quick Settings "Speak clipboard" tile, for now. Share text to
  Marmalade or use the system "read selection" action instead.

## [1.0.0] - 2026-08-10

### Removed
- **Kitten Mini (v0.8)** is gone. Upstream KittenML only ever published
  the mini and micro 0.8 models as dynamic-int8 ONNX exports, and on
  listening they are audibly *worse* than the fp32 Kitten Nano they were
  advertised as a step up from — and slower to synthesize as well. Kitten
  Nano is now the only Kitten engine. If you had Mini installed, the app
  moves your aliases (and per-app routes) onto the matching Nano voice —
  the same eight speakers, same names — and reclaims the ~100 MB bundle
  on next launch.

### Added
- **Cloud voices (hosted TTS)**: a new bundle-less engine that
  synthesizes over any OpenAI-compatible `/audio/speech` provider with
  true streaming (first audio ≈ one network round trip). Providers are
  described as *data* (`cloud-providers.json`, bundled + remotely
  updatable from the engines repo) and Venice's model/voice lineup is
  discovered live from its `/models?type=tts` endpoint — so new
  providers, models, or voices arrive without an app update. Configure
  per-provider API keys from the Engines tab's "Cloud voices" card
  (Configure where local engines have Install); voices appear in the
  picker/aliases only once a key is set. Ships with Venice (Kokoro) and
  OpenAI (GPT-4o mini TTS, TTS-1) descriptors.
- Per-engine voice browsing: each engine's detail page has a "Browse
  voices" entry opening the picker scoped to that engine.

### Fixed
- **Primary alias routing**: TTS clients auto-fill the request's voice
  from the engine's advertised default, and that echo outranked the
  primary alias — a Kitten primary could never fire ("keeps speaking
  Bella Kokoro"). The advertised default now follows the primary alias,
  and an auto-filled echo of it no longer beats the alias; deliberate
  per-app voice picks still win.
- Editing the alias that's active on the Speak screen now also follows a
  **voice** change immediately (speed/effect/language already re-synced);
  previously the new voice only applied after deselecting and re-tapping
  the chip.

### Changed
- Bottom navigation is now **Speak / Aliases / Effects / Engines /
  Settings**: Engines is a tab again (with its old wrench icon back;
  Effects moved to a star), and Voices left the bottom bar — it's a
  detail screen reached from Speak or from an engine's detail page.
  Settings lost its "Manage engines" row accordingly.
- **Per-app voice routing moved onto the Aliases tab.** It used to be a
  separate screen buried in Settings → "Per-app voices"; now each alias
  card shows which apps speak with it ("Used by 2 apps"), and tapping
  that strip opens an app picker scoped to that alias. The primary
  alias's card finally states the fallback rule out loud — "…and
  everything you haven't routed". Ticking an app already routed
  elsewhere shows its current alias, so re-routing is deliberate.
  Existing routes are untouched (no schema change, no migration).
- **Alias rows no longer carry edit and delete icons.** Tapping the card
  opens the editor, which is now a bottom sheet, and Delete lives inside
  it behind the same confirmation as before.
- Brand typography per marmalade-design-scheme-v0: Manrope across the
  app, and the lowercase "marmalade tts" wordmark (Fredoka 600, orange
  in light / cream in dark) on the Speak screen top bar. Both fonts are
  bundled (OFL-1.1; see `LICENSES/fonts.md` and the in-app licenses
  screen).

## [1.0.0-beta.1] — 2026-06-07

First public beta — feature-complete and production-ready; held in beta
until validated across a range of devices, then promoted to `1.0.0`.
(Continues the `0.3.0-alpha` line; see below for earlier history.)

### Changed
- Engine names dropped the internal "Direct" label — production engines are
  now **Kokoro (v1.0)**, **Kitten Nano (v0.8)**, **Kitten Mini (v0.8)**, and
  **Pocket TTS**.
- **sherpa-onnx removed entirely** (engines, catalogs, and the vendored
  AAR). Every engine now runs directly on ONNX Runtime. DB migration
  v7→v8 cleans up the old engines' voice rows; the sherpa engines live
  on in the `experimental/executorch` branch.
- **espeak-ng is now compiled from source into the APK** (pinned
  submodule, tag 1.52.0) instead of being downloaded inside engine
  bundles — Google Play forbids runtime download of executable code.
  The distributed APK is therefore a GPL-3.0-or-later combined work;
  all Marmalade source files remain MIT. Engine bundles now carry only
  models and pronunciation data.
- In-app **Open-source licenses** screen (Settings → About) with
  per-component license texts bundled in the APK.
- The alias editor only offers engines you've actually installed.

### Added
- Onboarding asks for notification permission (Android 13+) so the
  speaking / keep-warm notices can appear.
- Debug benchmark screen shows a live device-load readout (RAM / zram / CPU
  / thermal) and releases each engine between runs for honest numbers.

### Fixed
- Changing the ONNX thread count now takes effect on the next Speak
  (previously a silent no-op until the app was force-stopped).
- Cleared a stale "Tap to install" banner that lingered after switching to
  an installed engine.
- Pocket TTS: faster autoregressive decode (LSD Euler steps 4 → 1) at no
  quality cost.

## [0.3.0-alpha.12] — 2026-06-04

### Fixed
- **Pocket TTS chunk-start "bitcrush" glitch** — the long-running intermittent
  distorted-word artifact. Root cause (confirmed by a frozen-latent decode sweep):
  the exported `mimi_decoder` ONNX graph is **not window-size-invariant** — every
  batched `run()` corrupts its own leading edge, and the corruption *length* scales
  with batch size + how cold the codec state is. The P-AI graduated decode window
  merely *relocated* the seam (frame 0 → frame 8). Replaced it with **P-AL segmented
  overlap-discard**: walk the chunk in capped 64-frame batches; for each, per-frame-
  decode the first 8 frames (clean + warms the state), snapshot/restore mimi state at
  the batch boundary, and keep only the batch *interior* — so no emitted frame ever
  sits on a corrupt leading edge. Per-frame decode quality at near-batched speed.
  (`PocketEngine.runMimiDecoder`, `PocketStateManager.snapshot/restore`.)

### Added
- **Pocket preprocessing:** newline runs now become sentence breaks (P-AM), so multi-
  line / paragraph input reads with sentence pauses instead of running on. `ex.` added
  to the abbreviation rule (→ "for example"), alongside existing i.e./e.g./etc. (both
  Android + CLI).
- **Dev-only decode-strategy experiment harness** (`DECODE_EXPERIMENT`, off by default):
  dumps latents + re-decodes them under multiple window policies for diagnosing/tuning
  the mimi decoder. Root-caused the glitch above; kept for ongoing optimization work.

## [0.1.3] — 2026-05-22

### Changed
- Engine install path is now single-archive download + extraction.
  v0.1.0/0.1.1 fetched 358 files individually from Hugging Face;
  v0.1.2 mirrored those 358 to a dedicated GitHub Releases CDN;
  v0.1.3 collapses that to one tar.bz2 download (the upstream Sherpa-
  ONNX tarball, byte-identical). 358 HTTPS round-trips → 1.
  KittenEspeakDataManifest.kt + the per-file sha256 list are gone.
- New dep: org.apache.commons:commons-compress for tar.bz2 extraction.

## [0.1.0] — 2026-05-21

First shipped build (debug-signed APK on GitHub Releases). System TTS
engine provider with the Kitten engine via opt-in install, emoji prosody
layer, share-sheet target, Quick Settings tile, voice aliases, three
effect presets (cave / robot / telephone), and a foreground media
playback service for long-form text.

### Added — Engine installer + onboarding flow

- `EngineCatalog` (`app/src/main/java/app/marmalade/tts/install/EngineCatalog.kt`)
  with the static `EngineDescriptor` / `EngineFile` data model. Kitten is
  the only entry in v0.1; the catalog points each file at its HuggingFace
  mirror URL (`huggingface.co/csukuangfj/...`) and lists per-file SHA-256
  for integrity verification.
- `KittenEspeakDataManifest` — file-by-file manifest of the espeak-ng
  phonemizer data (~355 entries). Auto-generated by
  `scripts/generate-kitten-manifest.py` from a locally extracted bundle.
  v0.1 lands with a seed list of the most-critical entries; the full
  enumeration is tracked in STUBS.md.
- `EngineInstaller` — streams each catalog file via `HttpURLConnection`
  into `${filesDir}/engines/<name>.tmp/`, verifies SHA-256 incrementally,
  atomically renames into `${filesDir}/engines/<name>/`. Exposes
  per-engine `Flow<InstallState>` for the UI to render progress.
  Uninstall calls `KittenEngine.release()` first to drop the JNI handle
  before deleting model files.
- `OnboardingScreen` + `OnboardingViewModel` — three-step first-launch
  wizard (Welcome → Engine pick → Install progress). Engines are
  pre-checked when `EngineDescriptor.isRecommended` is true. Mascot
  animations across steps. "Continue" on the final step flips
  `SettingsRepository.onboarded` to true and routes to the Speak screen.
- `EnginesScreen` + `EnginesViewModel` — Settings → Engines surface
  reachable via a dropdown on the Speak screen's top bar. Per-row
  install/uninstall/retry affordances with confirmation dialogs.
  Install dialog surfaces the GPL-3.0 disclosure summary.
- `AppRoot` now gates on `SettingsRepository.onboarded` before routing
  to the regular screen graph. Adds an `Engines` route alongside
  `Speak` / `Voices`.
- `SettingsRepository` gains an `onboarded` boolean key — the documented
  trigger for the first-launch wizard.
- "Model not installed yet" copy in `SpeakScreen` and `VoicePickerScreen`
  updated to point users at Settings → Engines.
- Manifest permission `INTERNET` added with an inline comment scoping
  it to engine downloads. New `PRIVACY.md` documents the policy;
  `SECURITY.md` cross-references it.
- Unit tests:
  - `EngineCatalogTest` — pins the catalog schema (sizes sum, HTTPS
    URLs, GPL disclosure present, empty-files-list rejected).
  - `EngineInstallerTest` — spins up a loopback HTTP server, exercises
    the happy path, SHA mismatch, mid-stream HTTP error, idempotent
    reinstall, uninstall, and the three verify() outcomes.
  - `OnboardingViewModelTest` — step transitions, selection toggling,
    install-error recovery, the `finish()` → `onboarded=true` write.

### Added — Kitten TTS engine + system-TTS wiring

- `KittenEngine` (`app/src/main/java/app/marmalade/tts/engine/KittenEngine.kt`)
  wrapping Sherpa-ONNX's `OfflineTts` in Kitten mode. 24 kHz mono PCM
  output, 8 speakers, lazy load, idempotent `ensureModelLoaded()`,
  release-able. Verified against the vendored AAR's
  `OfflineTtsKittenModelConfig` / `OfflineTtsModelConfig` API surface.
- `MarmaladeTtsService` now feeds real PCM through the
  `SynthesisCallback` instead of returning silence. `@AndroidEntryPoint`,
  Hilt-injected `KittenEngine` + `VoiceMetaDao`. Voice negotiation,
  `LANG_COUNTRY_AVAILABLE` reporting for en-US, chunked
  `audioAvailable` writes capped at `callback.maxBufferSize`.
- `VoiceMeta` Room entity expanded: `id`, `engine`, `displayName`,
  `languageCode`, `sampleRate`, `gender`, `isInstalled`. DB bumped to
  v2 with `fallbackToDestructiveMigration()` (v1 had no real data).
- `VoiceMetaDao` with Flow-returning `getAll()` / `getByEngine()` and
  suspend `findById()` / `upsert()` / `upsertAll()`.
- `KittenVoiceCatalog` seeds the 8 Kitten voices (Bella, Jasper, Luna,
  Bruno, Rosie, Hugo, Kiki, Leo, all en-US, 24 kHz) into the DB on
  first launch via a `RoomDatabase.Callback.onCreate` hook.
- `AppModule` updated to provide `VoiceMetaDao` and wire the seed
  callback through a `Provider<VoiceMetaDao>` to break the cyclic dep.
- Unit tests for `KittenVoiceCatalog` (8 voices, IDs, default,
  install-state) and PCM16 little-endian encoding (endianness bugs
  here = screech instead of speech).
- Removed `engine/SherpaOnnxStub.kt` — `KittenEngine` is now the real
  compile-time proof that the AAR is wired correctly.

### Architecture — engine-as-plugin (engines install on user opt-in)

Engine model files are **not bundled in the APK**. They're downloaded
at runtime by an `EngineInstaller` (separate component, scaffolded
next) into `${filesDir}/engines/<engine>/` when the user opts in via
onboarding or Settings → Engines. The default install ships only the
CLI wrapper code + UI + Sherpa-ONNX AAR — no neural models, no
phonemizer data. This matches the CLI's `marmalade-tts install
<engine>` pattern.

Reasons for the pivot:
- **APK size.** Bundling Kitten alone would push the APK from ~115 MB
  to ~140 MB. The CLI's full engine stack would not fit at all.
- **License hygiene.** The Sherpa-ONNX AAR statically links espeak-ng
  (GPL-3.0). Shipping it by default forces a GPL-licensed APK. With
  opt-in install, the GPL'd component only lands on devices whose
  users have explicitly accepted it, and the default install posture
  stays MIT-clean. Trade-off: users must accept a one-line disclosure
  during engine install that the engine includes GPL components.
- **User choice.** Mobile users have widely varying tolerance for app
  sizes and network use. Letting them choose which engines to install
  is friendlier than forcing a 140 MB+ download for everyone.

`KittenEngine.ensureModelLoaded()` throws `EngineNotInstalledException`
(a typed subclass of `UnsupportedOperationException`) when the user
hasn't installed the engine. The UI catches this and routes to the
install flow.

The Kitten model bundle (`kitten-nano-en-v0_1-fp16` from
[sherpa-onnx tts-models](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kitten-nano-en-v0_1-fp16.tar.bz2),
Apache 2.0, NOTICE at `LICENSES/kitten-tts.md`) is the first engine to
be wired through the installer.

### Added — Initial Android project scaffold
- Gradle 8.11.1 wrapper + AGP 8.7.3, Kotlin 2.1.0, Compose BOM 2024.12.01
- Single `app` module, namespace `app.marmalade.tts`, minSdk 28, targetSdk 35
- `MarmaladeTtsApplication` with `@HiltAndroidApp`; `MainActivity` with `@AndroidEntryPoint`
- Placeholder Compose screen (mascot + app name + version)
- Marmalade-orange Material 3 theme with Material You dynamic colors (matches marmalade-android)
- Hilt DI wired; `AppModule` provides Room DB and DataStore
- `MarmaladeDb` Room database v1 (no entities — to be added with first migration)
- `marmalade_settings` Preferences DataStore
- `MarmaladeSynthService` foreground service skeleton (`foregroundServiceType="mediaPlayback"`)
- `MarmaladeTtsService` system TTS engine skeleton (registered, produces silence)
- `xml/tts_engine.xml` TTS engine descriptor
- Sherpa-ONNX AAR vendored in `app/libs/`, `OfflineTtsConfig` import verified
- 9 mascot vector drawables installed in `res/drawable/`
- Adaptive launcher icon (foreground: `mascot_happy`, background: marmalade orange)
- Manifest permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`,
  `POST_NOTIFICATIONS`, `RECORD_AUDIO` (declared; no INTERNET — on-device v0.1)
- Unit test scaffold (`ApplicationTest` passes; `androidTest/` directory present)
