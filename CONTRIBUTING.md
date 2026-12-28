# Contributing to Marmalade TTS

Thanks for helping. Every issue and pull request is read.

## Licence

Marmalade TTS is licensed under the Apache License 2.0 ([LICENSE](LICENSE)).
By opening a pull request you agree that your contribution is licensed under
it too (Apache-2.0 §5). Your name stays on your commits.

## Issues first

- **Bugs:** say what you did, what you expected and what happened, plus your
  phone, Android version, app version (and where you installed it: F-Droid,
  Google Play or GitHub), voice and the app that was speaking, and a logcat
  if you can. We reproduce every bug before fixing it, so steps that make it
  happen again help most. Logs can contain the text being read, so remove
  anything private first.
- **Voices and languages:** requests go in issue
  [#51](https://github.com/maxwhipw/marmalade-tts-android/issues/51). Every
  voice needs its speaker's consent, and every model a licence and
  provenance check, before it can ship.
- **Features:** open an issue before you write a lot of code, so we can agree
  on the approach first.
- **Security problems:** report them privately, not in an issue: see
  [SECURITY.md](SECURITY.md).

## Pull requests

Pull requests are welcome.

- Keep each one to a single change, with tests where the code has them
  (`./gradlew testFdroidDebugUnitTest testPlayDebugUnitTest`; clone with
  `--recurse-submodules`), and a line in [CHANGELOG.md](CHANGELOG.md) under
  Unreleased.
- New text people see in the app goes in all 8 of its languages. English is
  fine for the ones you can't translate; we'll fill them in.
- Don't copy code from other projects unless its licence is compatible with
  Apache-2.0 and you say where it came from. Code under the GPL or LGPL, or
  under a source-available licence, can't be accepted: the source code must
  stay Apache-2.0.
- The app reads aloud: it never saves audio files and never clones voices,
  and text stays on the phone unless the user sets up a cloud voice. Changes
  must keep it that way: no audio export, no voice cloning, and no
  analytics.
- We may add follow-up commits after merging yours, to fit it in with the
  rest of the app.

The GitHub repository is published from the main working copy at each
release, so a merged pull request shows up there with that release.

## Sign-off (optional)

If you can, end your commit messages with a `Signed-off-by:` line
(`git commit -s`). It certifies the [Developer Certificate of
Origin](https://developercertificate.org/): that you wrote the change, or
otherwise have the right to submit it under the Apache License 2.0.

## Code of Conduct

By taking part you agree to the [Code of Conduct](CODE_OF_CONDUCT.md).
