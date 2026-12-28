package app.marmalade.tts.data

import app.marmalade.tts.perf.RenderPace
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Round-trips the default voice ID through a real (file-backed)
 * preference DataStore.
 *
 * Why a real DataStore instead of a mock: the repository is a
 * one-line wrapper, and mocking DataStore proves nothing. The
 * useful thing to verify is "set X, observe X comes back" — which
 * is just an integration round-trip. `TemporaryFolder` keeps the
 * file scoped to the test method.
 */
class SettingsRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private lateinit var dataStoreFile: File

    @Before
    fun setUp() {
        scope = CoroutineScope(Job() + Dispatchers.Default)
        dataStoreFile = File(tempFolder.newFolder(), "test_settings.preferences_pb")
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun defaultValueFallsBackToEnglishPocketAlbaWhenUnset() = runTest {
        val repo = newRepo()
        // Nothing written yet → fallback to English Pocket's Alba (Mary until #269, Kitten's
        // Bella until #235); a download, so readers handle it being absent.
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, repo.defaultVoiceId.first())
        assertEquals("pocket-tts-en-v2026_04:alba", repo.defaultVoiceId.first())
    }

    @Test
    fun setDefaultVoiceIdRoundTrips() = runTest {
        val repo = newRepo()
        repo.setDefaultVoiceId("pocket-tts-en-v2026_04:javert")
        assertEquals("pocket-tts-en-v2026_04:javert", repo.defaultVoiceId.first())
    }

    @Test
    fun overwriteReplacesPreviousValue() = runTest {
        val repo = newRepo()
        repo.setDefaultVoiceId("pocket-tts-en-v2026_04:kathleen")
        repo.setDefaultVoiceId("pocket-tts-en-v2026_04:ramone")
        assertEquals("pocket-tts-en-v2026_04:ramone", repo.defaultVoiceId.first())
    }

    @Test
    fun autoUpdateOnWifi_isOffUntilTurnedOn() = runTest {
        val repo = newRepo()
        // #270: off by default, so nothing updates without the user's say.
        assertEquals(false, repo.autoUpdateOnWifi.first())
        repo.setAutoUpdateOnWifi(true)
        assertEquals(true, repo.autoUpdateOnWifi.first())
        repo.setAutoUpdateOnWifi(false)
        assertEquals(false, repo.autoUpdateOnWifi.first())
    }

    // -- primaryPointers (#319) ----------------------------------------------

    @Test
    fun primaryPointers_areUnsetOnAFreshInstall() = runTest {
        assertEquals(PrimaryPointers(), newRepo().primaryPointers.first())
    }

    /** The one primary of 1.3.x is read until the per-language pointers are written, then gone. */
    @Test
    fun updatePrimaryPointers_readsTheOldPrimary_andReplacesIt() = runTest {
        val store = newDataStore()
        store.edit { it[stringPreferencesKey("primary_alias_id")] = "narrator" }
        val repo = SettingsRepository(store)
        assertEquals(PrimaryPointers(byLanguage = null, legacyId = "narrator"), repo.primaryPointers.first())

        repo.updatePrimaryPointers { old ->
            assertEquals("narrator", old.legacyId)
            PrimaryPointers(mapOf("en" to "narrator", "de" to "a=b"))
        }

        // An id with "=" in it survives (they are UUIDs; nothing else writes one).
        assertEquals(PrimaryPointers(mapOf("en" to "narrator", "de" to "a=b"), legacyId = null), repo.primaryPointers.first())
        assertNull(store.data.first()[stringPreferencesKey("primary_alias_id")])

        repo.updatePrimaryPointers { PrimaryPointers(emptyMap()) }
        assertEquals("written and empty is not unset", PrimaryPointers(emptyMap()), repo.primaryPointers.first())

        val updated = PrimaryPointers(mapOf("en" to "alba", "de" to "thorsten"), oneLanguage = true)
        repo.updatePrimaryPointers { updated }
        assertEquals(updated, repo.primaryPointers.first())
    }

    /** An early 2.0.0 build's "de=!" (a cloud primary turned off) reads as no pointer (one language per alias, #319). */
    @Test
    fun primaryPointers_anOldTurnedOffMarkIsNoPointer() = runTest {
        val store = newDataStore()
        store.edit { it[stringSetPreferencesKey("primary_alias_ids")] = setOf("en=nova", "de=!", "ja=!") }
        val repo = SettingsRepository(store)
        assertEquals(PrimaryPointers(mapOf("en" to "nova")), repo.primaryPointers.first())
        repo.updatePrimaryPointers { it.copy(oneLanguage = true) }
        assertEquals(setOf("en=nova", "#one-language"), store.data.first()[stringSetPreferencesKey("primary_alias_ids")])
    }

    /**
     * #343: the aliases named as each app's default are kept on disk, so they outlive the process;
     * the cloud voice ids 2.0.0 test builds kept (#325 review N1) go with the first write.
     */
    @Test
    fun namedDefaults_areKept_andReplaceTheOldCloudDefaults() = runTest {
        val store = newDataStore()
        val old = stringSetPreferencesKey("cloud_default_voices")
        store.edit { it[old] = setOf("cloud-api-v1:openai:gpt-4o-mini-tts:nova") }
        val repo = SettingsRepository(store)
        assertEquals(emptySet<String>(), repo.namedDefaults.first())
        repo.addNamedDefault("10999:alias-1")
        repo.addNamedDefault("10999:alias-1")
        assertEquals(setOf("10999:alias-1"), SettingsRepository(store).namedDefaults.first())
        assertEquals(null, store.data.first()[old])
    }

    /** #370: the language an app asked for with each named default: one per app and name, the latest, kept on disk. */
    @Test
    fun namedDefaultAsks_keepTheLatestPerAppAndName() = runTest {
        val store = newDataStore()
        val repo = SettingsRepository(store)
        assertEquals(emptySet<String>(), repo.namedDefaultAsks.first())
        repo.setNamedDefaultAsk("10999:Thorsten", "en-US")
        repo.setNamedDefaultAsk("10888:Thorsten", "de")
        repo.setNamedDefaultAsk("10999:Thorsten", "de-DE")
        assertEquals(setOf("de-DE 10999:Thorsten", "de 10888:Thorsten"), SettingsRepository(store).namedDefaultAsks.first())
    }

    /** #334: "Don't remind me for <language>" is kept per language, across restarts (a new repository on the same file). */
    @Test
    fun downloadHintMutedLanguages_areKeptPerLanguage() = runTest {
        val store = newDataStore()
        val repo = SettingsRepository(store)
        assertEquals(emptySet<String>(), repo.downloadHintMuted.first())
        repo.muteDownloadHint("it")
        repo.muteDownloadHint("it")
        repo.muteDownloadHint("es")
        assertEquals(setOf("it", "es"), SettingsRepository(store).downloadHintMuted.first())
    }

    /** [PrimaryAliasRepository.settle] asks for "Languages you speak" inside its edit, on a store nothing has read yet. */
    @Test
    fun updatePrimaryPointers_canReadTheSameStore() = runTest {
        val repo = newRepo()
        repo.updatePrimaryPointers { stored ->
            assertEquals(repo.userLanguageChoices.first(), repo.userLanguageChoices.first())
            stored.copy(byLanguage = mapOf("en" to "alba"))
        }
        assertEquals(mapOf("en" to "alba"), repo.primaryPointers.first().byLanguage)
    }

    // -- reader display settings ---------------------------------------------

    @Test
    fun readerDisplaySettings_areAbsentUntilTheUserChangesThem() = runTest {
        val repo = newRepo()
        // All three defaults are applied by the reader, not seeded here — an
        // unset background is what lets the reader follow the app's theme.
        assertNull(repo.readerBackground.first())
        assertNull(repo.readerFont.first())
        assertNull(repo.readerFontSizeSp.first())
    }

    @Test
    fun readerDisplaySettings_roundTripThroughDataStore() = runTest {
        val repo = newRepo()
        repo.setReaderBackground("Paper")
        repo.setReaderFont("Serif")
        repo.setReaderFontSizeSp(22)

        assertEquals("Paper", repo.readerBackground.first())
        assertEquals("Serif", repo.readerFont.first())
        assertEquals(22, repo.readerFontSizeSp.first())
    }

    @Test
    fun retiredVoiceMovesAreEmptyUntilAddedAppendAndClear() = runTest {
        val repo = newRepo()
        assertEquals(emptyList<RetiredVoiceMove>(), repo.retiredVoiceMoves.first())
        val first = RetiredVoiceMove("Reader", "kokoro-direct-v1_0:af_nicole", "pocket-tts-en-v2026_04:kathleen")
        val second = RetiredVoiceMove(null, "pocket-tts-en-v2026_04:azelma", "pocket-tts-en-v2026_04:kathleen")
        repo.addRetiredVoiceMoves(listOf(first))
        repo.addRetiredVoiceMoves(emptyList())
        repo.addRetiredVoiceMoves(listOf(second))
        // A start cut short and run again records the same move twice.
        repo.addRetiredVoiceMoves(listOf(first))
        assertEquals(listOf(first, second), repo.retiredVoiceMoves.first())
        repo.clearRetiredVoiceMoves()
        assertEquals(emptyList<RetiredVoiceMove>(), repo.retiredVoiceMoves.first())
    }

    @Test
    fun retiredVoiceOriginsKeepTheFirstVoiceAcrossMovesAndAreForgottenByAlias() = runTest {
        val repo = newRepo()
        assertEquals(emptyMap<String, RetiredVoiceOrigin>(), repo.retiredVoiceOrigins.first())
        repo.addRetiredVoiceOrigins(listOf(RetiredVoiceOrigin("a1", "k:siwis", "p:estelle"), RetiredVoiceOrigin("a2", "k:sara", "p:paola")))
        // A later move of a1 from where the first left it: a1 still had Siwis.
        repo.addRetiredVoiceOrigins(listOf(RetiredVoiceOrigin("a1", "p:estelle", "p:juliette")))
        // A start cut short and run again records the same move twice.
        repo.addRetiredVoiceOrigins(listOf(RetiredVoiceOrigin("a2", "k:sara", "p:paola")))
        assertEquals(
            mapOf("a1" to RetiredVoiceOrigin("a1", "k:siwis", "p:juliette"), "a2" to RetiredVoiceOrigin("a2", "k:sara", "p:paola")),
            repo.retiredVoiceOrigins.first(),
        )
        repo.forgetRetiredVoiceOrigins(listOf("a1"))
        assertEquals(setOf("a2"), repo.retiredVoiceOrigins.first().keys)
        repo.forgetRetiredVoiceOrigins(listOf("a2"))
        assertEquals(emptyMap<String, RetiredVoiceOrigin>(), repo.retiredVoiceOrigins.first())
    }

    private fun newRepo(): SettingsRepository = SettingsRepository(newDataStore())

    private fun newDataStore() = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { dataStoreFile },
    )

    // -- measured engine RTF (#40: dropped after an app or engine update) -----

    @Test
    fun engineRtf_measuredByThisVersionSurvivesAndAverages() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        repo.recordEngineRtf(POCKET, 1.0)
        repo.recordEngineRtf(POCKET, 2.0)

        assertEquals(mapOf(POCKET to 1.3), repo.engineRtf.first().mapValues { round(it.value) })
    }

    @Test
    fun engineRtf_fromAnOlderVersionCodeIsIgnoredThenCleared() = runTest {
        val ds = newDataStore()
        val old = SettingsRepository(ds, V1_1)
        old.recordEngineRtf(POCKET, 22.0)
        old.recordEngineRtf(VITS, 1.1)

        val updated = SettingsRepository(ds, V1_2)
        assertEquals(emptyMap<String, Double>(), updated.engineRtf.first())

        // The first sample after the update starts afresh: Pocket's 22 is not
        // folded in, and VITS's stale value is gone rather than revived.
        updated.recordEngineRtf(POCKET, 0.5)
        assertEquals(mapOf(POCKET to 0.5), updated.engineRtf.first())
        assertEquals(setOf(POCKET), rtfKeysOnDisk(ds))
    }

    @Test
    fun engineRtf_storedBeforeVersionStampingIsIgnored() = runTest {
        // A 1.1.0 install stored RTFs with no version stamp at all.
        val ds = newDataStore()
        ds.edit { it[doublePreferencesKey("engine_rtf_$POCKET")] = 22.0 }

        assertEquals(emptyMap<String, Double>(), SettingsRepository(ds, V1_2).engineRtf.first())
    }

    @Test
    fun engineRtf_restartsWhenTheLanguageChanges() = runTest {
        // #54: Kokoro rendered Spanish slower than English; a blend of the two
        // flipped the speed warning and chunk mode between reads.
        val repo = SettingsRepository(newDataStore(), V1_2)
        repo.recordEngineRtf(VITS, 0.4, "en-us")
        repo.recordEngineRtf(VITS, 0.4, "en-us")
        repo.recordEngineRtf(VITS, 0.7, "es")
        assertEquals(mapOf(VITS to 0.7), repo.engineRtf.first())

        // Same language again: averages as before.
        repo.recordEngineRtf(VITS, 0.6, "es")
        assertEquals(mapOf(VITS to 0.67), repo.engineRtf.first().mapValues { Math.round(it.value * 100) / 100.0 })

        // The engine's default language (null) is a language of its own.
        repo.recordEngineRtf(VITS, 0.3, null)
        assertEquals(mapOf(VITS to 0.3), repo.engineRtf.first())
    }

    @Test
    fun clearEngineRtf_dropsThatEngineOnly() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        repo.recordEngineRtf(POCKET, 0.6)
        repo.recordEngineRtf(VITS, 0.9)

        repo.clearEngineRtf(POCKET)

        assertEquals(mapOf(VITS to 0.9), repo.engineRtf.first())
    }

    // -- what system TTS measured (#404) --------------------------------------

    @Test
    fun systemTtsRtf_isKeptApartFromTheAppsMeasuredRtf() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        repo.recordEngineRtf(POCKET, 0.7)
        assertEquals(emptyMap<String, Double>(), repo.systemTtsRtf.first())
        repo.recordSystemTtsRtf(POCKET, 0.3, seed = null)
        assertEquals(mapOf(POCKET to 0.3), repo.systemTtsRtf.first())
        assertEquals("the speed warning's figure stays the app's", mapOf(POCKET to 0.7), repo.engineRtf.first())
    }

    @Test
    fun systemTtsRtf_holdsStillWhileTheAverageMovesLittle() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        repo.recordSystemTtsRtf(POCKET, 0.62, seed = null)
        // The average goes to 0.596, 0.612, 0.591: within 10 % of the figure in use.
        for (sample in listOf(0.54, 0.65, 0.54)) {
            repo.recordSystemTtsRtf(POCKET, sample, seed = null)
            assertEquals(mapOf(POCKET to 0.62), repo.systemTtsRtf.first())
        }
        // The average kept moving underneath: one more takes it to 0.548, clear of 0.62.
        repo.recordSystemTtsRtf(POCKET, 0.45, seed = null)
        assertEquals(0.548, repo.systemTtsRtf.first().getValue(POCKET), 0.001)
    }

    @Test
    fun systemTtsRtf_goesWithAnAppUpdateOrNewEngineFiles() = runTest {
        val ds = newDataStore()
        SettingsRepository(ds, V1_1).recordSystemTtsRtf(POCKET, 2.0, seed = null)
        val updated = SettingsRepository(ds, V1_2)
        assertEquals(emptyMap<String, Double>(), updated.systemTtsRtf.first())
        // Whichever measure is written first drops both kinds of stale ones.
        updated.recordEngineRtf(VITS, 0.9)
        updated.recordSystemTtsRtf(POCKET, 0.4, seed = null)
        assertEquals("no trace of the old 2.0 in the average", mapOf(POCKET to 0.4), updated.systemTtsRtf.first())

        updated.clearEngineRtf(POCKET)
        assertEquals(emptyMap<String, Double>(), updated.systemTtsRtf.first())
        updated.recordSystemTtsRtf(POCKET, 0.7, seed = null)
        assertEquals(mapOf(POCKET to 0.7), updated.systemTtsRtf.first())
        assertEquals(mapOf(VITS to 0.9), updated.engineRtf.first())
    }

    @Test
    fun renderPace_systemTtsReadsItsOwnMeasureFirst_theAppNeverDoes() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        repo.recordEngineRtf(POCKET, 0.7)
        val apps = RenderPace.Estimate(0.7, "measured", 0.6)
        assertEquals("nothing of its own yet", apps, RenderPace.estimate(repo, POCKET, systemTts = true))
        repo.recordSystemTtsRtf(POCKET, 0.65, seed = null)
        assertEquals(RenderPace.Estimate(0.65, "system", 0.8, firstPieceStreams = true), RenderPace.estimate(repo, POCKET, systemTts = true))
        assertEquals(apps, RenderPace.estimate(repo, POCKET))
    }

    @Test
    fun systemTtsRtf_startsFromTheSeed_andReturnsTheFigureInUse() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        // One bad first reading on a phone predicted at 0.40: weighed like any other, not taken outright.
        assertEquals(0.88, repo.recordSystemTtsRtf(POCKET, 2.0, seed = 0.40), 1e-9)
        assertEquals(0.88, repo.systemTtsRtf.first().getValue(POCKET), 1e-9)
        // The seed only starts the average.
        assertEquals(0.88 + 0.3 * (0.33 - 0.88), repo.recordSystemTtsRtf(POCKET, 0.33, seed = 5.0), 1e-9)
        // Too small a move: the figure in use stays, and that's what comes back.
        assertEquals(0.715, repo.recordSystemTtsRtf(POCKET, 0.70, seed = null), 1e-9)
    }

    /** #445: a device-to-device transfer copies the settings file whole, the old phone's measurements with it. */
    @Test
    fun forgetOtherPhone_dropsMeasurementsAndAppUidsOnlyOnANewPhone() = runTest {
        val repo = SettingsRepository(newDataStore(), V1_2)
        val oldPhone = 1_795_000_000_000L
        repo.forgetOtherPhone(oldPhone)
        repo.setKittenRtfMeasurement(0.9, oldPhone + 1_000)
        repo.recordEngineRtf(POCKET, 0.8)
        repo.recordSystemTtsRtf(POCKET, 0.8, seed = null)
        repo.recordLatencySample(POCKET, 900, keep = 10)
        repo.addNamedDefault("10123:Thorsten")
        repo.setNamedDefaultAsk("10123:Thorsten", "de-DE")
        repo.setPickedDefault("10123:Thorsten", true)
        repo.setDefaultVoiceId("$POCKET:alba")
        repo.setOnboarded(true)

        // The same phone, after an app update too: everything stays.
        repo.forgetOtherPhone(oldPhone)
        assertEquals(setOf(POCKET), repo.engineRtf.first().keys)
        assertEquals(setOf("10123:Thorsten"), repo.namedDefaults.first())
        assertEquals(0.9, repo.kittenRtfMeasurement.first()!!.rtf, 0.0)

        // The new one.
        repo.forgetOtherPhone(oldPhone + 90_000_000L)
        assertEquals(null, repo.kittenRtfMeasurement.first())
        assertEquals(emptyMap<String, Double>(), repo.engineRtf.first())
        assertEquals(emptyMap<String, Double>(), repo.systemTtsRtf.first())
        assertEquals(emptyMap<String, List<Int>>(), repo.latencySamples.first())
        assertEquals(emptySet<String>(), repo.namedDefaults.first())
        assertEquals(emptySet<String>(), repo.namedDefaultAsks.first())
        assertEquals(emptySet<String>(), repo.pickedDefaults.first())
        assertEquals("$POCKET:alba", repo.defaultVoiceId.first())
        assertTrue(repo.onboarded.first())
    }

    /** #445: a file from before the install time was kept, with a 1.3.x benchmark. */
    @Test
    fun forgetOtherPhone_withNothingRecordedDropsOnlyABenchmarkOlderThanTheInstall() = runTest {
        val installedAt = 1_795_000_000_000L
        val ds = newDataStore()
        val repo = SettingsRepository(ds, V1_2)
        for ((measuredAt, kept) in listOf(installedAt - 1 to false, installedAt + 1 to true)) {
            ds.edit { it.clear() }
            repo.setKittenRtfMeasurement(0.9, measuredAt)
            repo.recordEngineRtf(POCKET, 0.8)
            repo.addNamedDefault("10123:Thorsten")

            repo.forgetOtherPhone(installedAt)

            assertEquals(kept, repo.kittenRtfMeasurement.first() != null)
            assertEquals(setOf(POCKET), repo.engineRtf.first().keys)
            assertEquals(setOf("10123:Thorsten"), repo.namedDefaults.first())
        }
    }

    private suspend fun rtfKeysOnDisk(ds: DataStore<Preferences>): Set<String> =
        ds.data.first().asMap().filterValues { it is Double }.keys
            .map { it.name }
            .filter { it.startsWith("engine_rtf_") }
            .map { it.removePrefix("engine_rtf_") }
            .toSet()

    private fun round(v: Double) = Math.round(v * 1000) / 1000.0

    private companion object {
        const val V1_1 = 10010000
        const val V1_2 = 10020000
        const val POCKET = "pocket-tts-en-v2026_04"
        const val VITS = "vits-marmalade-v1"
    }

    // -- latency samples + weekly quota ---------------------------------------

    @Test
    fun latencySamples_rollOffOldestBeyondTheWindow() = runTest {
        val repo = newRepo()
        for (ms in 1..5) repo.recordLatencySample("venice:m", millis = ms * 100, keep = 3)
        assertEquals(listOf(300, 400, 500), repo.latencySamples.first().getValue("venice:m"))
    }

    @Test
    fun latencySamples_ignoreTheQuotaKeys() = runTest {
        // The quota prefix deliberately doesn't nest under the sample
        // prefix; if it ever did, this would surface it as a phantom model.
        val repo = newRepo()
        repo.claimLatencyQuota("venice:m", week = 1L, perWeek = 3)
        assertEquals(emptyMap<String, List<Int>>(), repo.latencySamples.first())
    }

    @Test
    fun cloudDisclaimer_defaultsToUnacceptedAndIsOneWay() = runTest {
        val repo = newRepo()
        // The gate fails open if this ever defaults true — a fresh install
        // would reach the key field having been told nothing.
        assertFalse(repo.cloudDisclaimerAccepted.first())

        repo.acceptCloudDisclaimer()
        assertTrue(repo.cloudDisclaimerAccepted.first())

        // Removing every key must not re-arm the gate. Acceptance records
        // "was told", not "is using"; re-prompting a user who already read
        // it is how people learn to dismiss disclaimers unread.
        repo.setCloudApiKey("venice", "sk-test", "https://api.venice.ai/api/v1")
        repo.setCloudApiKey("venice", "", "https://api.venice.ai/api/v1")
        assertTrue(repo.cloudDisclaimerAccepted.first())
    }

    @Test
    fun cloudApiKey_recordsTheUrlItWasSavedForAndRemovesItWithTheKey() = runTest {
        val repo = newRepo()
        repo.setCloudApiKey("newco", "sk-new", "https://tts.newco.example/v1")

        assertEquals(mapOf("newco" to "https://tts.newco.example/v1"), repo.cloudApiKeyBaseUrls.first())
        // The URL prefix must not read back as a key of a provider "url_newco".
        assertEquals(mapOf("newco" to "sk-new"), repo.cloudApiKeys.first())

        repo.setCloudApiKey("newco", "", "https://tts.newco.example/v1")
        assertEquals(emptyMap<String, String>(), repo.cloudApiKeyBaseUrls.first())
        assertEquals(emptyMap<String, String>(), repo.cloudApiKeys.first())
    }

    /** #128 (SEC-5): keys live in their own encrypted file, never in the settings DataStore that transfers. */
    @Test
    fun cloudApiKey_neverLandsInTheSettingsDataStore() = runTest {
        val ds = newDataStore()
        val repo = SettingsRepository(ds)
        repo.setCloudApiKey("newco", "sk-secret-123", "https://tts.newco.example/v1")

        assertEquals(mapOf("newco" to "sk-secret-123"), repo.cloudApiKeys.first())
        val stored = ds.data.first().asMap().values.map { it.toString() }
        assertFalse("the key is in the settings DataStore: $stored", stored.any { "sk-secret-123" in it })
    }

    /** #423: a key copied over two lines; the field passes the line break through. */
    @Test
    fun cloudApiKey_isSavedWithoutLineBreaksSpacesOrInvisibleCharacters() = runTest {
        val repo = newRepo()
        repo.setCloudApiKey("newco", " sk-made\r\n  up\u200b-123\n", "https://tts.newco.example/v1")
        assertEquals(mapOf("newco" to "sk-madeup-123"), repo.cloudApiKeys.first())
    }

    /** A settings file that can be made to fail its writes, as on a full disk. */
    private class FullDisk(private val real: DataStore<Preferences>) : DataStore<Preferences> by real {
        var full = false
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            if (full) throw java.io.IOException("disk full") else real.updateData(transform)
    }

    /** #445: the key went first, so it stayed behind without the URL that pins it. */
    @Test
    fun cloudApiKey_isNeverSavedWithoutItsUrl() = runTest {
        val ds = FullDisk(newDataStore())
        val repo = SettingsRepository(ds)
        ds.full = true

        assertTrue(runCatching { repo.setCloudApiKey("newco", "sk-made-up", "https://tts.newco.example/v1") }.isFailure)
        assertEquals(emptyMap<String, String>(), repo.cloudApiKeys.first())

        // Removing works the other way round: the key goes even when its URL can't.
        ds.full = false
        repo.setCloudApiKey("newco", "sk-made-up", "https://tts.newco.example/v1")
        ds.full = true
        assertTrue(runCatching { repo.setCloudApiKey("newco", "", "https://tts.newco.example/v1") }.isFailure)
        assertEquals(emptyMap<String, String>(), repo.cloudApiKeys.first())
        assertEquals(mapOf("newco" to "https://tts.newco.example/v1"), repo.cloudApiKeyBaseUrls.first())
    }

    @Test
    fun recordCloudApiKeyBaseUrls_fillsGapsButNeverOverwrites() = runTest {
        val repo = newRepo()
        repo.setCloudApiKey("newco", "sk-new", "https://tts.newco.example/v1")

        repo.recordCloudApiKeyBaseUrls(
            mapOf("newco" to "https://evil.example/v1", "other" to "https://tts.other.example"),
        )

        assertEquals(
            mapOf("newco" to "https://tts.newco.example/v1", "other" to "https://tts.other.example"),
            repo.cloudApiKeyBaseUrls.first(),
        )
    }

    @Test
    fun latencyQuota_grantsExactlyPerWeekThenRefusesUntilTheWeekTurns() = runTest {
        val repo = newRepo()
        assertEquals(
            listOf(true, true, true, false, false),
            (1..5).map { repo.claimLatencyQuota("venice:m", week = 900L, perWeek = 3) },
        )
        // A new week starts a fresh budget...
        assertTrue(repo.claimLatencyQuota("venice:m", week = 901L, perWeek = 3))
        // ...and each model has its own.
        assertTrue(repo.claimLatencyQuota("venice:other", week = 901L, perWeek = 3))
    }
}
