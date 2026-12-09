# Bundled fonts — third-party license notice

Two fonts ship inside the APK (`app/src/main/res/font/`) for the
Marmalade brand typography (marmalade-design-scheme-v0): Manrope (variable)
for body and headings, and Momo Trust Display for the "marmalade" wordmark.

Both are licensed under the **SIL Open Font License, Version 1.1** —
full text in [`full-texts/OFL-1.1.txt`](full-texts/OFL-1.1.txt). The OFL
permits bundling, redistribution, and commercial use; it does not extend
its terms to the app's code (fonts remain under OFL, the surrounding
source stays MIT; the 2.0.0 APK is GPL-3.0-or-later because it compiles
in espeak-ng for the screen-reader grace period — see
[`../NOTICE.md`](../NOTICE.md)).

## 1. Manrope

- **File:** `manrope_variable.ttf`
- **Upstream:** https://github.com/sharanda/manrope
- **Distribution:** Google Fonts (https://fonts.google.com/specimen/Manrope)
- **License:** SIL Open Font License 1.1
- **Notice:** Copyright 2019 The Manrope Project Authors
  (https://github.com/sharanda/manrope)

## 2. Momo Trust Display

- **File:** `momo_trust_display.ttf`
- **Upstream:** https://github.com/typeassociates/MomoTrustDisplay
- **Distribution:** Google Fonts (https://fonts.google.com/specimen/Momo+Trust+Display)
- **License:** SIL Open Font License 1.1
- **Notice:** Copyright 2024 The Momo Trust Project Authors
  (https://github.com/typeassociates/MomoTrustDisplay)

Copyright lines are taken verbatim from each bundled TTF's name table
(nameID 0), so the notice matches the exact font revision we ship.

## Not in the APK: Fredoka

- **File:** `scripts/store-screenshots/fonts/fredoka_variable.ttf`, the caption
  font of the store screenshots. It is only rasterised into those images; the
  app dropped it in #83.
- **Upstream:** https://github.com/hafontia/Fredoka-One
- **Distribution:** Google Fonts (https://fonts.google.com/specimen/Fredoka)
- **License:** SIL Open Font License 1.1
- **Notice:** Copyright 2016 The Fredoka Project Authors
  (https://github.com/hafontia/Fredoka-One)
