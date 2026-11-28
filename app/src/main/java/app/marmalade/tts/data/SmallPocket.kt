package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.engine.pocket.PocketVoiceLatentsData
import app.marmalade.tts.install.SpeedTier

/**
 * Small Pocket (#219): one of Kyutai's small English Pocket models (pocket-tts
 * 4.x, `english_{18m,7m,2m}_2026-10`), the planned replacement for Kitten in
 * 1.4.0 (Max, 2026-11-16). Developer mode only for now, and F-Droid only, so
 * the Play build doesn't change; the name and the size are Max's to settle
 * (Kitten's voices map by gender since #269: women to Kathleen, men to Alba).
 *
 * The production [app.marmalade.tts.engine.PocketEngine] runs it. Everything a
 * size changes is in its download's `bundle.json` (width, the flow head's
 * conditioning width, pocket-tts 4.x's stop rule, the decoder's state layout)
 * and graphs, so the size is one value here, [SIZE], picking a download from
 * [SIZES]; sideloading another size's download works with no change at all.
 * Downloads are built by `scripts/voice-library/build_small_bundles.py`.
 *
 * Voices: English Pocket's shared voices (the APK's latents times the
 * download's `speaker_proj.npy`, #203), same keys under this engine's ids.
 * The download carries no voice encoder and the engine never runs one
 * (Max on #174: Kyutai left cloning out of the small models).
 */
object SmallPocket {

    /** The engine id: catalog name, voice-id prefix and directory. One for every size, so aliases survive a size change. */
    const val ENGINE = "pocket-tts-en-small"

    /**
     * One size's download. [file] goes up on the engines release
     * [app.marmalade.tts.install.PocketBundleReleases.TAG] with the other
     * Pocket bundles; **not uploaded**, so the download 404s until Max says
     * yes. [speedTier] follows #174's Pixel 6a render RTF (app threads,
     * 64-bit): 18M 0.28, 7M 0.20, 2M 0.10 (Kitten 0.15, Pocket 0.48).
     */
    data class Size(
        val key: String,
        val label: String,
        val file: String,
        val sha256: String,
        val sizeBytes: Long,
        val installedSizeBytes: Long,
        val speedTier: SpeedTier,
    )

    /** From build_small_bundles.py's sizes.json (2026-11-16 build, staged, not uploaded). */
    val SIZES: Map<String, Size> = listOf(
        Size(
            "18m", "18M", "pocket-tts-en-small-18m-v2026_11.tar.gz",
            "e0803d58e0030d14681565560021d872a9ec625ca0cacb179cf81203c7f51b61", 30_351_530L, 36_769_626L,
            SpeedTier.FAST,
        ),
        Size(
            "7m", "7M", "pocket-tts-en-small-7m-v2026_11.tar.gz",
            "a6aaed05f5e3772529e67f193fcf41321751b2f69726e6c85b378d6a9343b553", 25_722_498L, 29_294_514L,
            SpeedTier.FASTEST,
        ),
        Size(
            "2m", "2M", "pocket-tts-en-small-2m-v2026_11.tar.gz",
            "84e59ed75a54ff44b4a91e914f6b1c092f1fee6f20d2665710cfcba44b3cd998", 7_313_822L, 8_926_402L,
            SpeedTier.FASTEST,
        ),
    ).associateBy { it.key }

    /** The size the catalog downloads: 7M until Max picks by ear (#212's lab). The one value a size change touches. */
    const val SIZE: String = "7m"

    val size: Size get() = SIZES.getValue(SIZE)

    fun voiceId(key: String): String = "$ENGINE:$key"

    /**
     * English Pocket's offered voices that have a shared latent in the APK
     * (the only voices this engine can speak: its downloads carry none), under
     * this engine's ids, in English Pocket's order.
     */
    val voices: List<VoiceMeta> = PocketVoiceCatalog.voices
        .filter { it.id.substringAfter(':') in PocketVoiceLatentsData.voices }
        .map { v -> v.copy(id = voiceId(v.id.substringAfter(':')), engine = ENGINE) }

    /**
     * English Pocket's retired voices (`marius`, the VCTK three, voices that
     * left the library, voices of other languages, #259) under this engine's
     * ids, onto the same replacements here.
     */
    val retiredVoices: Map<String, String> =
        (PocketVoiceCatalog.retiredVoices + SharedVoices.ownLanguageRetirements + SharedVoices.retiredVoices)
            .filterKeys { it.startsWith("${PocketVoiceCatalog.ENGINE}:") }
            .entries.associate { (from, to) -> voiceId(from.substringAfter(':')) to voiceId(to.substringAfter(':')) }
}

