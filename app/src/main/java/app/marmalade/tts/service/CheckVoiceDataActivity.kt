package app.marmalade.tts.service

import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.activity.ComponentActivity
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PrimaryAliasRepository
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.allRetirements
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.data.isRetiredOnDisk
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.PocketEngine
import app.marmalade.tts.engine.PocketLanguageEngines
import app.marmalade.tts.engine.api.CloudApiEngine
import app.marmalade.tts.engine.vits.VitsDirectEngine
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Android invokes this activity (via the `CHECK_TTS_DATA` intent) to
 * confirm voice data is present before listing Marmalade in the system
 * TTS picker. Without it, the framework logs
 * `voice data integrity check failed` and hides the engine.
 *
 * No UI — themed `@android:style/Theme.NoDisplay` and finished from
 * [onCreate]. We report each catalog voice's language in the engine's
 * `lang-COUNTRY-VARIANT` ISO-639-3 form (Android's
 * `Locale.getISO3Language()` shape, the same convention every published
 * TTS engine uses). A voice is available exactly when
 * [MarmaladeTtsService.advertisableVoices] says so — the filter the
 * service's own negotiation callbacks use, so this report and
 * `onGetVoices` can't disagree (they did: VITS was missing here, so a
 * device whose only engine was a VITS pack reported nothing available).
 * Settings gates its Play-example button
 * and Language picker on the default locale appearing in
 * `EXTRA_AVAILABLE_VOICES`, so an empty available list greys both out.
 * When no engine is installed we still return `CHECK_VOICE_DATA_PASS`
 * with an empty available list — that's enough for the framework to
 * enumerate us; the user can then install engines through Marmalade.
 * A keyed cloud primary's language counts as available too, as in
 * `onIsLanguageAvailable` ([CloudLanguageVoices.of], #328 re-check F3).
 */
@AndroidEntryPoint
class CheckVoiceDataActivity : ComponentActivity() {

    @Inject lateinit var voiceDao: VoiceMetaDao

    @Inject lateinit var pocket: PocketEngine
    @Inject lateinit var pocketLanguages: PocketLanguageEngines
    @Inject lateinit var vits: VitsDirectEngine
    @Inject lateinit var cloudApi: CloudApiEngine
    @Inject lateinit var engines: EngineRegistry
    @Inject lateinit var primaryAliases: PrimaryAliasRepository
    @Inject lateinit var settings: SettingsRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Runs blocking on the main thread because the contract requires
        // a synchronous setResult+finish. The DAO read is a single
        // indexed query against a tiny table (≤ ~80 rows) and each
        // install probe is a handful of stat calls, so the cost is well
        // under the ANR threshold.
        // Single snapshot of the Flow is sufficient — we're firing once
        // per CHECK_TTS_DATA dispatch, not subscribing.
        val voices = runBlocking { voiceDao.getAll().first() }
        val (available, unavailable) =
            classifyVoices(
                voices, ::isEngineInstalled, ::installedPocketVoices, { vits.installedPackIds() },
                isRetired = { isRetiredOnDisk(it, filesDir) },
                cloudLanguages = ::cloudLanguages,
            )

        val data = Intent().apply {
            putStringArrayListExtra(
                TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES,
                available,
            )
            putStringArrayListExtra(
                TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES,
                unavailable,
            )
        }

        Log.d(
            TAG,
            "CHECK_TTS_DATA: available=$available unavailable=$unavailable",
        )

        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, data)
        finish()
    }

    /**
     * The languages keyed cloud primaries add to [advertised]
     * ([CloudLanguageVoices.of]); a failed read is none. The keys come from
     * the Keystore here (this activity answers once, blocking anyway); while
     * it can't be read, any key stored counts, as the service does on the
     * main thread.
     */
    private fun cloudLanguages(advertised: List<VoiceMeta>): List<String> = runCatching {
        val primaries = runBlocking { primaryAliases.now() }
        val keys = runCatching { runBlocking { settings.cloudApiKeysNow() }.filterValues(String::isNotBlank).keys }.getOrNull()
        val any = keys == null && settings.anyCloudApiKeyStored()
        CloudLanguageVoices.of(primaries, { keys?.contains(it) ?: any }, advertised).map { it.languageCode }
    }.getOrElse {
        Log.w(TAG, "couldn't read the cloud primaries' languages", it)
        emptyList()
    }

    /** A Pocket engine's built-in voices on disk; see [MarmaladeTtsService.advertisableVoices]. */
    private fun installedPocketVoices(engine: String): Set<String> =
        (if (engine == pocket.engineName) pocket else pocketLanguages.all.firstOrNull { it.engineName == engine })
            ?.installedVoiceKeys().orEmpty()

    /**
     * On-disk install state per engine. VITS is absent on purpose: its
     * voices are judged per pack by [MarmaladeTtsService.advertisableVoices].
     * Developer-only rows (Pocket dev) and unknown engines are never
     * advertised.
     */
    private fun isEngineInstalled(engineName: String): Boolean = when (engineName) {
        PocketVoiceCatalog.ENGINE -> pocket.isInstalled()
        CloudApiVoiceCatalog.ENGINE -> cloudApi.isInstalled()
        // A screen-reader user's kept Kitten or Kokoro voice (#266); everyone
        // else's are retired, so [isRetiredOnDisk] keeps them out anyway.
        in ScreenReaderGrace.ENGINES -> engines.find(engineName)?.isInstalled() == true
        else -> pocketLanguages.all.firstOrNull { it.engineName == engineName }?.isInstalled() == true
    }

    companion object {
        private const val TAG = "MarmaladeTts.CheckData"

        /**
         * Split the catalog into available/unavailable language tags by
         * whether [MarmaladeTtsService.advertisableVoices] lets each voice
         * through; everything else (engine or pack not installed, an
         * unreleased pack, developer-only rows) counts as unavailable, except a
         * [HiddenLanguages] voice, which is in neither list (#264: Android
         * would offer an unavailable language as installable). A language
         * [cloudLanguages] adds to the advertised voices is available too
         * (#328). Pure so the classification is unit-testable without
         * Robolectric.
         */
        internal fun classifyVoices(
            voices: List<VoiceMeta>,
            isEngineInstalled: (String) -> Boolean,
            installedPocketVoices: (engine: String) -> Collection<String>,
            installedVitsPacks: () -> Collection<String>,
            isRetired: (voiceId: String) -> Boolean = { it in allRetirements },
            cloudLanguages: (advertised: List<VoiceMeta>) -> Collection<String> = { emptyList() },
        ): Pair<ArrayList<String>, ArrayList<String>> {
            val advertisedVoices = MarmaladeTtsService
                .advertisableVoices(voices, isEngineInstalled, installedPocketVoices, installedVitsPacks, isRetired)
            val advertised = advertisedVoices.mapTo(HashSet()) { it.id }
            val available = ArrayList<String>()
            val unavailable = ArrayList<String>()
            for (v in voices) {
                val tag = TtsLocales.bcp47ToTtsTag(v.languageCode) ?: continue
                if (v.id !in advertised && HiddenLanguages.hides(v.languageCode)) continue
                if (v.id in advertised) {
                    // A grace user's Siwis counts for every language she reads (#267).
                    for (language in ScreenReaderGrace.languagesOf(v)) {
                        TtsLocales.bcp47ToTtsTag(language)?.let { if (!available.contains(it)) available.add(it) }
                    }
                } else {
                    if (!unavailable.contains(tag) && !available.contains(tag)) {
                        unavailable.add(tag)
                    }
                }
            }
            for (language in cloudLanguages(advertisedVoices)) {
                TtsLocales.bcp47ToTtsTag(language)?.let { if (!available.contains(it)) available.add(it) }
            }
            // A language can be reported by both an installed and an
            // uninstalled engine — available wins, drop the duplicate.
            unavailable.removeAll(available)

            // English is the engine's baseline language even when nothing
            // is installed — declare it so the picker can list us
            // pre-install.
            if (available.isEmpty() && !unavailable.contains("eng-USA")) {
                unavailable.add("eng-USA")
            }
            return available to unavailable
        }
    }
}
