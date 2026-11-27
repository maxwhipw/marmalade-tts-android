package app.marmalade.tts.install

import app.marmalade.tts.data.VitsVoiceCatalog
import app.marmalade.tts.engine.vits.VitsDirectEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the voice-pack catalog the same way [EngineCatalogTest] pins engines:
 * a stray edit to a URL, hash or size is the difference between a working
 * install and a download that fails after 18 MB, and none of it is covered by
 * a compile check.
 *
 * Plain JVM — no resources, no `org.json`.
 */
class VoicePackCatalogTest {

    private val ENGINE = VoicePackCatalog.VITS_MARMALADE_ENGINE

    @Test
    fun catalogContainsExactlyTheShippedPacks() {
        assertEquals(
            listOf(
                "uk-ukrainian_tts-medium",
                "zh-chaowen-medium",
            ),
            VoicePackCatalog.all.map { it.id },
        )
    }

    @Test
    fun theEspeakPacksAndJennyAreGone() {
        // #235: the espeak-mode packs left with espeak, and Jenny (Dioco) with
        // them. Their ids survive only as retirements (VitsVoiceCatalog).
        for (id in VitsVoiceCatalog.ENGINE_RETIRED_PACK_IDS) {
            assertNull("$id must not be in the catalog", VoicePackCatalog.byId(id))
            assertTrue(id in VitsVoiceCatalog.RETIRED_PACK_IDS)
        }
        assertTrue(VitsVoiceCatalog.JENNY_PACK_ID in VitsVoiceCatalog.ENGINE_RETIRED_PACK_IDS)
        assertTrue("uk-lada-x_low" in VitsVoiceCatalog.ENGINE_RETIRED_PACK_IDS)
    }

    @Test
    fun aSingleSpeakerPackKeepsItsBarePackIdAsTheVoiceKey() {
        // Non-negotiable: user aliases store the voice id, and single-speaker
        // ids shipped bare (`uk-lada-x_low`, Jenny). A `#0` suffix would
        // orphan every one of them.
        val chaowen = VoicePackCatalog.ZH_CHAOWEN_MEDIUM
        assertEquals(1, chaowen.voices.size)
        assertEquals("zh-chaowen-medium", chaowen.voices.single().voiceKey)
        assertEquals(0, chaowen.voices.single().sid)
        assertEquals(chaowen.displayName, chaowen.voices.single().displayName)
        // …and the suffixed form is NOT a synonym for it.
        assertNull(VoicePackCatalog.voiceByKey(ENGINE, "zh-chaowen-medium#0"))
    }

    @Test
    fun aMultiSpeakerPackKeysEachSpeakerByItsSid() {
        val ukrainian = VoicePackCatalog.UK_UKRAINIAN_TTS_MEDIUM
        assertEquals(
            listOf(
                "uk-ukrainian_tts-medium#0",
                "uk-ukrainian_tts-medium#1",
                "uk-ukrainian_tts-medium#2",
            ),
            ukrainian.voices.map { it.voiceKey },
        )
        // Each voice must carry its pack's language + rate, not the default.
        for (voice in ukrainian.voices) {
            assertEquals("uk-UA", voice.languageCode)
            assertEquals(22_050, voice.sampleRate)
        }
    }

    @Test
    fun voiceKeysRoundTripToTheirPackAndSpeaker() {
        for (voice in VoicePackCatalog.voicesForEngine(ENGINE)) {
            assertEquals(voice, VoicePackCatalog.voiceByKey(ENGINE, voice.voiceKey))
        }
        // The named Ukrainian speakers, by the sids the checkpoint actually
        // uses (VitsPackConfigTest pins these against the real config).
        val mykyta = VoicePackCatalog.voiceByKey(ENGINE, "uk-ukrainian_tts-medium#1")!!
        assertEquals("uk-ukrainian_tts-medium", mykyta.packId)
        assertEquals(1, mykyta.sid)
        assertEquals("Mykyta (Ukrainian)", mykyta.displayName)
        // The corpus documents no gender, so none is guessed from the name.
        assertNull(mykyta.gender)
        assertEquals("Tetiana (Ukrainian)", VoicePackCatalog.voiceByKey(ENGINE, "uk-ukrainian_tts-medium#2")!!.displayName)
    }

    @Test
    fun anOutOfRangeOrMalformedSpeakerSuffixResolvesToNothing() {
        // The engine turns null into a hard failure. Silently falling back to
        // speaker 0 would render a different person than the user picked.
        for (bad in listOf(
            "uk-ukrainian_tts-medium#3",
            "uk-ukrainian_tts-medium#-1",
            "uk-ukrainian_tts-medium#",
            "uk-ukrainian_tts-medium#01",
            "uk-ukrainian_tts-medium",
            "no-nvcc-medium#0", // the Norwegian pack, gone since #160
            "kk-issai-high#1", // the Kazakh pack, gone with espeak in #235
            "uk-lada-x_low", // likewise
            "not-a-pack#0",
        )) {
            assertNull("'$bad' must not resolve to a voice", VoicePackCatalog.voiceByKey(ENGINE, bad))
        }
    }

    @Test
    fun everyVoiceKeyIsUniqueAcrossTheWholeCatalog() {
        // Voice keys become Room primary keys (`<engine>:<voiceKey>`), so a
        // collision silently drops one voice at seed time.
        val keys = VoicePackCatalog.all.flatMap { pack -> pack.voices.map { it.voiceKey } }
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun everyVoiceLabelIsDistinct() {
        // Two rows with one label in the picker would be indistinguishable.
        // (The x_low Lada read "Lada (Ukrainian, small)" until #235 removed it.)
        val names = VoicePackCatalog.voicesForEngine(ENGINE).map { it.displayName }
        assertEquals("voice labels must be unique: $names", names.size, names.distinct().size)
        assertEquals(
            "Lada (Ukrainian)",
            VoicePackCatalog.voiceByKey(ENGINE, "uk-ukrainian_tts-medium#0")!!.displayName,
        )
    }

    @Test
    fun packIdsAreUnique() {
        // Two packs sharing an id would collide in the packs/ directory, so the
        // second one's download would silently overwrite the first's model.
        val ids = VoicePackCatalog.all.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
    }

    @Test
    fun everyPackDeclaresALanguageSampleRateAndNonBlankIdentity() {
        for (pack in VoicePackCatalog.all) {
            // BCP-47 "xx-YY" — the app-facing spelling VoiceMeta.languageCode
            // wants, not upstream's "xx_YY".
            assertTrue(
                "${pack.id}: languageCode '${pack.languageCode}' must be BCP-47 xx-YY",
                pack.languageCode.matches(Regex("[a-z]{2}-[A-Z]{2}")),
            )
            assertTrue("${pack.id}: blank displayName", pack.displayName.isNotBlank())
            assertTrue("${pack.id}: blank qualityTier", pack.qualityTier.isNotBlank())
            assertTrue("${pack.id}: blank sha256", pack.archive.sha256.isNotBlank())
            // The two tiers upstream publishes: x_low/low render at 16 kHz,
            // medium/high at 22.05 kHz. A mismatch means the seeded VoiceMeta
            // row lies to the system-TTS sample-rate negotiation.
            val expectedRate = if (pack.qualityTier in setOf("x_low", "low")) 16_000 else 22_050
            assertEquals(
                "${pack.id}: ${pack.qualityTier} tier should be $expectedRate Hz",
                expectedRate,
                pack.sampleRate,
            )
            assertTrue(
                "${pack.id}: gender must be male/female/null, was '${pack.gender}'",
                pack.gender in setOf(null, "male", "female"),
            )
        }
    }

    @Test
    fun everyArchiveIsTheSameReleaseTagAndNamedAfterItsPack() {
        // A stray tag in one URL is the one failure mode a sha256 can't catch
        // early: the download succeeds against the wrong asset and fails
        // verification after tens of megabytes.
        for (pack in VoicePackCatalog.all) {
            assertEquals(
                "${pack.id}: archive url must be <base>/<packId>.tar.gz",
                "https://github.com/maxwhipw/marmalade-tts-android-engines/releases/" +
                    "download/v24/${pack.id}.tar.gz",
                pack.archive.url,
            )
            assertEquals("${pack.id}/", pack.archive.archiveRoot)
        }
    }

    @Test
    fun everyShaIsDistinct() {
        // Identical hashes across two packs means a copy-paste that would make
        // one language's download install the other language's voice.
        val shas = VoicePackCatalog.all.map { it.archive.sha256 }
        assertEquals(shas.size, shas.distinct().size)
    }


    @Test
    fun everyPackTargetsAKnownEngine() {
        for (pack in VoicePackCatalog.all) {
            assertNotNull(
                "pack ${pack.id} targets unknown engine '${pack.engine}'",
                EngineCatalog.byName(pack.engine),
            )
        }
    }

    @Test
    fun theEngineNameIsSpelledTheSameEverywhere() {
        // Three copies of this string exist by design (installer package,
        // engine package, voice catalog) because the install layer must not
        // depend on the engine layer. They must agree or voices route nowhere.
        assertEquals(VoicePackCatalog.VITS_MARMALADE_ENGINE, VitsDirectEngine.ENGINE_NAME)
        assertEquals(VoicePackCatalog.VITS_MARMALADE_ENGINE, VitsVoiceCatalog.ENGINE)
    }

    @Test
    fun everyArchiveUrlIsHttpsAndEveryShaIs64HexLowercase() {
        for (pack in VoicePackCatalog.all) {
            assertTrue(
                "pack ${pack.id} archive url must be HTTPS, was '${pack.archive.url}'",
                pack.archive.url.startsWith("https://"),
            )
            val sha = pack.archive.sha256
            assertEquals("${pack.id}: sha256 must be 64 hex chars, was '$sha'", 64, sha.length)
            assertTrue(
                "${pack.id}: sha256 must be lowercase hex, was '$sha'",
                sha.all { it in '0'..'9' || it in 'a'..'f' },
            )
        }
    }

    @Test
    fun installedSizeExceedsDownloadSize() {
        // The archives are gzip-compressed, so an installedSizeBytes at or
        // below the wire size means someone copied the wrong number — and the
        // extraction progress bar would freeze short of (or race past) 100%.
        for (pack in VoicePackCatalog.all) {
            assertTrue(
                "${pack.id}: installedSizeBytes (${pack.installedSizeBytes}) should exceed " +
                    "archive size (${pack.archive.sizeBytes})",
                pack.installedSizeBytes > pack.archive.sizeBytes,
            )
        }
    }

    @Test
    fun everyArchiveRootEndsWithSlash() {
        for (pack in VoicePackCatalog.all) {
            val root = pack.archive.archiveRoot
            if (root.isNotEmpty()) {
                assertTrue("${pack.id}: archiveRoot must end with '/', was '$root'", root.endsWith("/"))
            }
        }
    }

    @Test
    fun lookupsRoundtripAndTheDefaultPackIsTheEngineDescriptorsOne() {
        for (pack in VoicePackCatalog.all) {
            assertEquals(pack, VoicePackCatalog.byId(pack.id))
        }
        assertNull(VoicePackCatalog.byId("not-a-pack"))

        val engine = EngineCatalog.byName(VoicePackCatalog.VITS_MARMALADE_ENGINE)!!
        assertEquals(
            VoicePackCatalog.defaultPackFor(engine.name)!!.id,
            engine.defaultPackId,
        )
    }

    @Test
    fun aPackIdWithAPathOrVoiceSeparatorIsRejected() {
        // The id is both a directory name and the first part of a
        // "<engine>:<packId>[#<sid>]" voice id — a '/' would escape the packs
        // dir, a ':' would split the voice id in the wrong place, and a '#'
        // would collide with the speaker suffix.
        for (bad in listOf("../evil", "uk:lada", "uk#lada")) {
            val error = runCatching {
                VoicePackCatalog.ZH_CHAOWEN_MEDIUM.copy(id = bad)
            }.exceptionOrNull()
            assertTrue(
                "expected IllegalArgumentException for id '$bad', got $error",
                error is IllegalArgumentException,
            )
        }
    }

    @Test
    fun voiceRowsMirrorThePackCatalogsFlattenedVoiceList() {
        // The seeded rows are the catalog's PackVoice list, one per speaker —
        // any divergence means a voice the engine can't resolve or a voice the
        // picker never shows.
        val voices = VoicePackCatalog.voicesForEngine(VitsVoiceCatalog.ENGINE)
        assertEquals(
            voices.map { "${VitsVoiceCatalog.ENGINE}:${it.voiceKey}" },
            VitsVoiceCatalog.voices.map { it.id },
        )
        assertEquals(voices.map { it.languageCode }, VitsVoiceCatalog.voices.map { it.languageCode })
        assertEquals(voices.map { it.sampleRate }, VitsVoiceCatalog.voices.map { it.sampleRate })
        assertEquals(voices.map { it.gender }, VitsVoiceCatalog.voices.map { it.gender })
        assertEquals(voices.map { it.displayName }, VitsVoiceCatalog.voices.map { it.displayName })
        // 3 Ukrainian + Chaowen.
        assertEquals(4, VitsVoiceCatalog.voices.size)
        assertTrue(
            "the default voice must be one of the catalog's voices",
            VitsVoiceCatalog.voices.any { it.id == VitsVoiceCatalog.DEFAULT_VOICE_ID },
        )
        // The default voice follows the default pack, the released one (Chaowen;
        // Jenny until #235). While Chinese is hidden (#264) nothing is released,
        // so it is the first pack a developer may see, never the hidden one.
        assertEquals("${VitsVoiceCatalog.ENGINE}:uk-ukrainian_tts-medium#0", VitsVoiceCatalog.DEFAULT_VOICE_ID)
    }

    @Test
    fun seededSortOrderGroupsTheVoicesByLanguage() {
        // The picker sorts a model's voices by sortOrder, so this is what keeps
        // the VITS voices from interleaving languages (the two Ukrainian packs
        // sat at opposite ends of the catalog list until #235).
        val byOrder = VitsVoiceCatalog.voices.sortedBy { it.sortOrder }
        val languageRuns = byOrder.map { it.languageCode }
            .fold(mutableListOf<String>()) { runs, code ->
                if (runs.lastOrNull() != code) runs += code
                runs
            }
        assertEquals(
            "each language must appear as ONE contiguous run: $languageRuns",
            listOf("uk-UA", "zh-CN"),
            languageRuns,
        )
        // Ranks are a dense 0..n-1 permutation — a duplicate would make two
        // rows' relative order depend on the name tiebreak instead.
        assertEquals(
            VitsVoiceCatalog.voices.indices.toList(),
            VitsVoiceCatalog.voices.map { it.sortOrder }.sorted(),
        )
        // Inside a language, catalog order is preserved (speaker order).
        assertEquals(
            listOf(
                "Lada (Ukrainian)",
                "Mykyta (Ukrainian)",
                "Tetiana (Ukrainian)",
            ),
            byOrder.filter { it.languageCode == "uk-UA" }.map { it.displayName },
        )
    }

    @Test
    fun onlyReviewedPacksAreReleasedToOrdinaryUsers() {
        // Ship only reviewed packs (Max, 2026-09-22): chaowen, Kokoro's
        // Mandarin replacement (Max, 2026-11-10, #173); Jenny (Dioco) was the
        // other until #235. The Ukrainian pack stays developer-only until Max
        // signs it off.
        val released = listOf("zh-chaowen-medium")
        assertEquals(released, VoicePackCatalog.forEngine(ENGINE).filter { it.released }.map { it.id })
        // …but Chinese is hidden for now (#264), so no list offers it.
        assertEquals(emptyList<String>(), VoicePackCatalog.releasedForEngine(ENGINE).map { it.id })
        for (pack in VoicePackCatalog.all.filter { it.id !in released }) {
            assertFalse("${pack.id} must not be released yet", pack.released)
        }
    }

    @Test
    fun installingForALanguageFetchesThatLanguagesReleasedPack() {
        // Chaowen while Chinese isn't hidden; hidden for now (#264), so none.
        assertNull(VoicePackCatalog.packFor(ENGINE, "zh"))
        // No English pack since Jenny left (#235), Cantonese isn't Mandarin,
        // and the Ukrainian pack isn't released.
        assertNull(VoicePackCatalog.packFor(ENGINE, "en"))
        assertNull(VoicePackCatalog.packFor(ENGINE, "yue"))
        assertNull(VoicePackCatalog.packFor(ENGINE, "uk"))
        // The engine card's own Install (developer mode only, while nothing is released) fetches a pack a
        // developer may see: never the hidden Chaowen.
        assertEquals("uk-ukrainian_tts-medium", VoicePackCatalog.defaultPackFor(ENGINE)?.id)
    }

    @Test
    fun everyPackDeclaresAQualityGrade() {
        // Enforced by the type, but this also pins that no pack silently
        // inherits a default: the grade is a per-pack listening judgement.
        for (pack in VoicePackCatalog.all) {
            assertTrue(
                "${pack.id}: meterFill must be 1..4",
                pack.quality.meterFill in 1..4,
            )
        }
    }
}
