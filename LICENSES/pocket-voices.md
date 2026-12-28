# Shared Pocket voices

Generated in-house from data-curator's voice
library at `821d4a4`; don't edit by hand.

Pocket engines speak with these voices. A voice is a short reference recording
of the speaker, encoded by Pocket's Mimi encoder into a latent; the app (APK)
carries every voice's latent (`assets/pocket-voices/latents.bin`, since #203),
and each language turns it into its own voice embedding with its speaker
projection. Earlier engine downloads (before engines release v35) carried each
voice's embedding (`voice_cache/<key>.emb`) instead. A latent or embedding
decodes back to a recognisable copy of the recording, so it is under the
recording's licence. Full licence texts: [full-texts/](full-texts/).

Each voice below is offered only by the Pocket engine of the language its
recording is in (#259); one whose language has no Pocket engine is offered
nowhere for now, but its latent ships, so its licence applies. Kept voices
are marked * (see [pocket-tts.md](pocket-tts.md)).

| Key | Name | Speaker's language | Licence | Credit | Source | Changes | Recording sha256 |
|---|---|---|---|---|---|---|---|
| `dimitar` | Dimitar | bg-BG | CC0 1.0 | Dimitar, OHF-Voice voice-datasets (Home Assistant / Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `483b57492e93f933…` |
| `kerstin` | Kerstin | de-DE | CC0 1.0 | Kerstin (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/rhasspy/dataset-voice-kerstin |  | `9c0c3b7daac4ad4a…` |
| `thorsten` | Thorsten | de-DE | CC0 1.0 | Thorsten-Voice (Thorsten Müller) | https://huggingface.co/datasets/Thorsten-Voice/TV-44kHz-Full |  | `2365427b59a7a67c…` |
| `brokenhypocrite` | BrokenHypocrite (shown as Ethan) | en-US | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `7c42da3f2fd56dde…` |
| `dwp` | dwp (shown as Mitch) | en | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `6545645cf1213447…` |
| `kathleen` | Kathleen | en-US | CC0 1.0 | Kathleen (Rhasspy / Open Home Foundation voice-datasets) | https://github.com/rhasspy/dataset-voice-kathleen |  | `fdf24600a96b869c…` |
| `ramone` | floyd2026 (shown as Lukas) | en-DE | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `8d1912fbd91b1464…` |
| `robert` | robert | en-US | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `c739a72248d1531b…` |
| `sp46` | Sp46 (shown as Toby) | en | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `d5b5f95e6568409d…` |
| `youfied` | Youfied (shown as Tyler) | en-US | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `45b06e84b5f6b1e8…` |
| `chujus` | Chujus | es | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `51c3c734f12a07e4…` |
| `zerocool` | Zerocool (shown as Javier) | es | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `a7c8f417a25c5508…` |
| `2181` | 2181 (shown as Julien) | fr | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `2b07bd2f27b9c38e…` |
| `erick` | Erick | fr-FR | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `8bea75eddd65801f…` |
| `estelle` | Estelle | fr-FR | CC0 1.0 | Estelle, Kyutai tts-voices (unmute-prod-website) | https://huggingface.co/kyutai/tts-voices/tree/main/unmute-prod-website |  | `014fdb34fb5b7816…` |
| `anna` | Anna | hu-HU | CC0 1.0 | Anna, OHF-Voice voice-datasets (Home Assistant / Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `8cac57743bdfe992…` |
| `berta` | Berta | hu-HU | CC0 1.0 | Berta, OHF-Voice voice-datasets (Home Assistant / Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `b3101f689fbe5a00…` |
| `imre` | Imre | hu-HU | CC0 1.0 | Imre, OHF-Voice voice-datasets (Home Assistant / Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `2af107c05ee2b9a2…` |
| `paola` | Paola | it-IT | CC0 1.0 | Paola Persico, Voice-Dataset-Italian (OHF-Voice) | https://huggingface.co/datasets/paolapersico1/Voice-Dataset-Italian |  | `c7c4cea746bedeee…` |
| `chitwan` | Chitwan | ne-NP | CC0 1.0 | Chitwan, OHF-Voice voice-datasets (Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `253f2c8a4c21d504…` |
| `alex` | Alex | nl-NL | CC0 1.0 | Alex (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/OHF-Voice/voice-datasets |  | `dd8a26b48460ac91…` |
| `nathalie` | Nathalie | nl-BE | CC0 1.0 | Nathalie (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/rhasspy/dataset-voice-nathalie |  | `be3f89779ac9ec08…` |
| `darkman` | Darkman | pl-PL | CC0 1.0 | darkman (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/OHF-Voice/voice-datasets |  | `f09e848cb149d0e4…` |
| `gosia` | Gosia | pl-PL | CC0 1.0 | Gosia (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/OHF-Voice/voice-datasets |  | `de7ce41a840edc2e…` |
| `cadu` | Cadu | pt-BR | CC0 1.0 | Cadu, OHF-Voice voice-datasets (Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `4ee148a9210f600c…` |
| `mihai` | Mihai | ro-RO | CC0 1.0 | Mihai, OHF-Voice voice-datasets (Open Home Foundation) | https://github.com/OHF-Voice/voice-datasets |  | `d30b25523a8e42f6…` |
| `amazon_box` | Amazon Box | ru | CC0 1.0 | Unmute voice donation (Kyutai) | https://huggingface.co/kyutai/tts-voices/tree/main/voice-donations |  | `9c4affbb70ec8985…` |
| `denis` | Denis | ru-RU | CC0 1.0 | Denis (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/OHF-Voice/voice-datasets |  | `eb29e427d2d7c014…` |
| `dmitri` | Dmitri | ru-RU | CC0 1.0 | Dmitri (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/OHF-Voice/voice-datasets |  | `67be190898d4cf74…` |
| `lili` | Lili | sk-SK | CC0 1.0 | Lili (Home Assistant / Open Home Foundation voice-datasets) | https://github.com/OHF-Voice/voice-datasets |  | `cda1d212e8523a2a…` |
| `alba` | Alba * | en | CC BY 4.0 | Alba MacKenna | https://opengameart.org/content/voice-pack%E2%94%82casual-voice-lines | Clip trimmed, level-adjusted, resampled to 24 kHz and re-encoded by Marmalade. | `46264e83cb99115c…` |
| `kurage` | Kurage (黄琴海月) * | ja-JP | CC BY 4.0 | 黄琴海月 ITAコーパス読み上げ音声 (れぷりかどーる, CV 黄鏡博人) | https://replicadoll.studio.site/terms-of-service/corpus | Clip joined from two lines, trimmed, resampled to 24 kHz and re-encoded by Marmalade. | `65918105dc264fb1…` |
| `mahiro` | Mahiro (黄琴まひろ) * | ja-JP | CC BY 4.0 | 黄琴まひろ MANAコーパス読み上げ音声 (れぷりかどーる, CV 黄鏡博人) | https://replicadoll.studio.site/terms-of-service/corpus | Clip joined from six lines, trimmed, level-adjusted, resampled to 24 kHz and re-encoded by Marmalade. | `b86cb70283572960…` |
| `ei` | Ei (黄琴影) * | ja-JP | CC BY 4.0 | 黄琴影 MANAコーパス読み上げ音声 (れぷりかどーる, CV 黄鏡博人) | https://replicadoll.studio.site/terms-of-service/corpus | Clip joined from five lines, trimmed, level-adjusted, resampled to 24 kHz and re-encoded by Marmalade. | `bee2ff2a9b1718c1…` |
