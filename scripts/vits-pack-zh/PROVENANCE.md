# Voice pack provenance — zh-chaowen-medium (VITS Marmalade)

Verified 2026-11-10 (tts-android #173; data-curator record
`records/models/rhasspy-piper-zh-cn-chaowen.md`).

## Model weights — `model.onnx`, `model.onnx.json`, `MODEL_CARD`
- Source: rhasspy/piper-voices (Hugging Face), path
  `zh/zh_CN/chaowen/medium/`, pinned at revision
  `cf910fb59f1d79ab3b625a63993a108751c6c25d` (2026-11-09). Earlier revisions
  were fine-tuned from a different, non-commercial base and are not used.
- License: MIT (repository licence; Copyright (c) 2022 Michael Hansen).
- Training: fine-tuned from the en_US `hifi_tts_92` medium base (Hi-Fi TTS
  reader 92), with phonemes as pinyin (`phoneme_type: pinyin`) from g2pW,
  per the upstream `MODEL_CARD`. Unmodified.

## Training data
- chaowen (超文): OHF-Voice/voice-datasets, release v1.0.0
  (`zh_CN-chaowen.zip`), https://github.com/OHF-Voice/voice-datasets —
  crowdsourced TTS voice datasets collected for Home Assistant's Year of
  Voice. License: CC0. The collection asks to be cited; this is that citation.
  Consent evidence: the speaker recorded the set to become a TTS voice for
  the collection (tier B: no published individual agreement).
- Base model data: Hi-Fi TTS, NVIDIA (Bakhturina et al., "Hi-Fi Multi-Speaker
  English TTS Dataset", arXiv:2104.01497), audio from LibriVox, reader 92;
  https://openslr.org/109/. License: CC BY 4.0, attribution given here.
  Base training only: the voice in this pack is chaowen's.

## Pinyin dictionary — `pinyin-zh.txt`
Built by Marmalade's `scripts/vits-pack-zh/build_pinyin_dict.py` from:
- mozillazg/pinyin-data `pinyin.txt` at
  `fe29ad32bdf352b31a02b9936e537f575432e9a6` (MIT, Copyright (c) 2016
  mozillazg): per-character readings, merged by that project from the Unicode
  Unihan database plus manual fixes.
- mozillazg/phrase-pinyin-data `pinyin.txt` at
  `4afa3226ce53c9138b939e83c3bb294dbe0da511` (MIT, Copyright (c) 2017
  mozillazg): phrase readings. Its seed data's origin is unproven and may
  include CC-CEDICT (© MDBG, https://cc-cedict.org, CC BY-SA 4.0).
- Marmalade's own overrides (`scripts/vits-pack-zh/overrides.tsv`).

Modified: tone marks converted to numbered tones, ü written v, only the first
readable reading kept per character, readings the model can't say dropped,
phrases longer than 10 characters dropped, overrides applied. **As a
precaution the merged file is licensed CC BY-SA 4.0**
(https://creativecommons.org/licenses/by-sa/4.0/), crediting mozillazg,
Unicode and CC-CEDICT/MDBG. It is data only, kept as a separate file.

### mozillazg/pinyin-data — MIT

The MIT License (MIT)

Copyright (c) 2016 mozillazg

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

### mozillazg/phrase-pinyin-data — MIT

MIT License

Copyright (c) 2017 mozillazg

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

### Unicode Unihan — Unicode License v3

UNICODE LICENSE V3

COPYRIGHT AND PERMISSION NOTICE

Copyright © 1991-2026 Unicode, Inc.

NOTICE TO USER: Carefully read the following legal agreement. BY
DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.

Permission is hereby granted, free of charge, to any person obtaining a
copy of data files and any associated documentation (the "Data Files") or
software and any associated documentation (the "Software") to deal in the
Data Files or Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, and/or sell
copies of the Data Files or Software, and to permit persons to whom the
Data Files or Software are furnished to do so, provided that either (a)
this copyright and permission notice appear with all copies of the Data
Files or Software, or (b) this copyright and permission notice appear in
associated Documentation.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS.

IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE
BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR CONSEQUENTIAL DAMAGES,
OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THE DATA
FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.

## Runtime
Marmalade's own direct ONNX Runtime path ("VITS Marmalade") with its own
Kotlin pinyin front end (`engine/vits/MandarinPinyin.kt`). No Piper runtime
code (OHF-Voice/piper1-gpl is GPL-3.0) and no g2pW.
