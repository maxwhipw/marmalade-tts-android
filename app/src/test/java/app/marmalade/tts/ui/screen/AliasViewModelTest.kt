package app.marmalade.tts.ui.screen

import androidx.lifecycle.SavedStateHandle
import app.marmalade.tts.data.BuiltinEffects
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.EngineAliasUpkeep
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.PrimaryPointers
import app.marmalade.tts.data.RetiredKokoro
import app.marmalade.tts.data.RetiredVoiceOrigin
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.VoiceLatencySource
import app.marmalade.tts.data.VoicePathResolver
import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.lang.LangDetector
import app.marmalade.tts.perf.DeviceProbe
import app.marmalade.tts.perf.SpeedGuess
import app.marmalade.tts.service.AliasNotices
import app.marmalade.tts.util.MainDispatcherRule
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

// -----------------------------------------------------------------------------
// Data flow under test
// -----------------------------------------------------------------------------
//   AliasViewModelTest
//     │
//     ├── seeds FakeAliasDao with initial aliases (or empty)
//     ├── constructs AliasViewModel(aliasDao, voiceDao)
//     ├── drives the editor through openEditor / onEditor*Change / save
//     └── asserts on:
//          ├── editorState (name/voiceId/effect/error/isOpen) snapshots
//          ├── FakeAliasDao.upsertedAliases (what got persisted)
//          └── FakeAliasDao.deletedIds    (what got removed)
//
// No Android runtime — pure JVM. MainDispatcherRule swaps Dispatchers.Main
// for UnconfinedTestDispatcher so viewModelScope.launch in save()/delete()
// resolves synchronously inside runTest.
// -----------------------------------------------------------------------------

/**
 * Covers the validation + persistence logic in [AliasViewModel].
 *
 * Worth testing because this class owns every user-input rule for the
 * voice-alias feature: the lowercase-alphanumeric name regex, the
 * "rename vs create" collision distinction, the scoped error-clearing,
 * and the rename-deletes-old-row branch in [AliasViewModel.save]. None
 * of those are reachable from the SpeakViewModel test surface.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AliasViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // -- Loading (#280) ----------------------------------------------------------

    @Test
    fun aliasesLoaded_isFalseUntilRoomAnswers_soTheEmptyStateDoesNotFlash() = runTest {
        // Room answers a beat after the screen subscribes; until then the
        // list is empty but not "no aliases".
        val rows = MutableSharedFlow<List<VoiceAlias>>()
        val vm = newViewModel(aliasDao = object : VoiceAliasDao by FakeAliasDao() {
            override fun getAll() = rows
        })
        backgroundScope.launch { vm.aliasesLoaded.collect {} }
        backgroundScope.launch { vm.aliases.collect {} }
        runCurrent()

        assertFalse("not loaded before Room's first answer", vm.aliasesLoaded.value)
        rows.emit(listOf(alias("heart")))
        runCurrent()
        assertTrue(vm.aliasesLoaded.value)
        assertEquals(listOf("heart"), vm.aliases.value.map { it.name })
    }

    @Test
    fun aliasesLoaded_withNoAliases_isTrue() = runTest {
        val vm = newViewModel()
        assertTrue(vm.aliasesLoaded.first { it })
        assertEquals(emptyList<VoiceAlias>(), vm.aliases.value)
    }

    // -- Name validation ------------------------------------------------------

    @Test
    fun onEditorNameChange_validName_clearsError() = runTest {
        val vm = newViewModel()
        vm.openEditor()

        // Set an invalid name first so the editor enters an error state.
        // (Validation runs in save(), not on each keystroke, so we have to
        //  poke save() to seed the error.) After the validation relaxation,
        // "@" is one of the few chars still rejected.
        vm.onEditorNameChange("narrator@home")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        vm.save()
        assertNotNull(
            "Invalid name should produce an error after save()",
            vm.editorState.first().error,
        )

        // Now switch to a valid name — the scoped clearing should drop the
        // InvalidName error (since onEditorNameChange clears name-related errors).
        vm.onEditorNameChange("narrator")
        assertNull(
            "Editing the name should clear the name-related error",
            vm.editorState.first().error,
        )
    }

    @Test
    fun onEditorNameChange_blank_setsBlankError() = runTest {
        val vm = newViewModel()
        vm.openEditor()

        // Validation triggers at save() time, not on keystrokes. To assert
        // a blank name is rejected we feed it through save() and check the
        // resulting editor error.
        vm.onEditorNameChange("   ")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val saved = vm.save()
        assertFalse("Blank name must not save", saved)
        assertNotNull(
            "Blank name should produce a non-null error",
            vm.editorState.first().error,
        )
    }

    @Test
    fun onEditorNameChange_invalidChars_setsCharError() = runTest {
        // Post-relaxation: letters (any case), digits, spaces, dashes,
        // underscores, and apostrophes are all OK. Special chars like !
        // @ # / etc. are rejected, as are strings that exceed
        // [VoiceAlias.MAX_NAME_LENGTH].
        val invalid = listOf("narrator!", "narrator@home", "narrator/voice", "x".repeat(51))
        for (bad in invalid) {
            val vm = newViewModel()
            vm.openEditor()
            vm.onEditorNameChange(bad)
            vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
            val saved = vm.save()
            assertFalse("'$bad' must not save", saved)
            assertNotNull(
                "'$bad' should produce a non-null error",
                vm.editorState.first().error,
            )
        }

        // These all match the new rule and should clear the error after
        // save(). Includes the names Max specifically called out wanting
        // to support (uppercase + spaces, e.g. "Max Warren").
        // (Note: save() also requires a voiceId; we set one to isolate
        //  the name rule from the MissingVoice rule.)
        val valid = listOf(
            "narrator", "happy-mood", "voice_1",
            "Max Warren", "O'Brien", "Narrator 2",
        )
        for (good in valid) {
            val vm = newViewModel()
            vm.openEditor()
            vm.onEditorNameChange(good)
            vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
            val saved = vm.save()
            assertTrue("'$good' should save", saved)
            // save() clears editorState on success, so error is null and the
            // editor is closed. Both prove the name passed validation.
            assertNull(
                "'$good' should not leave an error",
                vm.editorState.first().error,
            )
        }
    }

    @Test
    fun onEditorNameChange_existingAliasName_setsCollisionError() = runTest {
        val existing = alias("narrator")
        val vm = newViewModel(aliases = listOf(existing))
        // Wait for the aliases StateFlow to surface the seeded row before
        // entering the editor — save()'s collision check reads aliases.value.
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor() // create mode (existing = null)
        vm.onEditorNameChange("narrator")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val saved = vm.save()

        assertFalse("Save with colliding name must be rejected", saved)
        assertEquals(
            SaveError.NameTaken,
            vm.editorState.first().error,
        )
    }

    @Test
    fun onEditorNameChange_editingOwnAlias_doesNotCollide() = runTest {
        val existing = alias("narrator")
        val vm = newViewModel(aliases = listOf(existing))
        vm.aliases.first { it.isNotEmpty() }

        // Edit mode: opening with `existing` carves out its own name from
        // the collision check. Keeping the name the same must not collide.
        vm.openEditor(existing)
        // (voiceId is already set from the existing alias)
        val saved = vm.save()

        assertTrue("Editing own alias with unchanged name should save", saved)
        assertNull(vm.editorState.first().error)
    }

    // -- Save behaviour -------------------------------------------------------

    @Test
    fun save_create_insertsNewAlias() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao)
        vm.openEditor()
        vm.onEditorNameChange("storyteller")
        vm.pick("pocket-tts-en-v2026_04:ramone")
        vm.onEditorSpeedChange(1.25f)
        vm.onEditorEffectChange(BuiltinEffects.CAVE_ID)

        val saved = vm.save()
        assertTrue(saved)

        assertEquals(1, aliasDao.upsertedAliases.size)
        val row = aliasDao.upsertedAliases.single()
        assertEquals("storyteller", row.name)
        assertEquals(PocketVoiceCatalog.ENGINE, row.engine)
        assertEquals("pocket-tts-en-v2026_04:ramone", row.voiceId)
        assertEquals(1.25f, row.speed, 0.0f)
        // E-G: the picker writes effectId directly; effectPreset is the retired
        // legacy column, now always "NONE".
        assertEquals(BuiltinEffects.CAVE_ID, row.effectId)
        assertEquals("NONE", row.effectPreset)
    }

    @Test
    fun save_create_blockedByError_doesNotInsert() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao)
        vm.openEditor()
        // Invalid: `@` is one of the few characters still rejected after
        // the validation relaxation (which now accepts uppercase + spaces).
        vm.onEditorNameChange("Invalid@Name")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)

        val saved = vm.save()
        assertFalse(saved)

        // No persistence side effect, and the editor stays open with the
        // error populated so the user can fix the field.
        assertTrue(
            "No upsert should fire on validation failure",
            aliasDao.upsertedAliases.isEmpty(),
        )
        assertTrue(
            "No delete should fire on validation failure",
            aliasDao.deletedIds.isEmpty(),
        )
        val state = vm.editorState.first()
        assertTrue("Editor should stay open after failed save", state.isOpen)
        assertNotNull(state.error)
    }

    @Test
    fun save_renameOfExisting_updatesInPlaceKeepingTheId() = runTest {
        val existing = alias("narrator")
        val aliasDao = FakeAliasDao(initial = listOf(existing))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(existing) // edit mode for "narrator"
        vm.onEditorNameChange("storyteller")
        vm.pick("pocket-tts-en-v2026_04:ramone")
        vm.onEditorEffectChange(BuiltinEffects.TELEPHONE_ID)
        vm.onEditorSpeedChange(0.9f)

        val saved = vm.save()
        assertTrue(saved)

        // A rename is one UPDATE now. Nothing is deleted, and the id is
        // preserved — which is what keeps per-app routing, other aliases'
        // fallbacks and the primary pointer attached across the rename.
        assertEquals(
            "A rename must not delete anything",
            emptyList<String>(),
            aliasDao.deletedIds,
        )
        assertEquals(
            "The row keeps its identity across a rename",
            existing.id,
            aliasDao.upsertedAliases.single().id,
        )
        assertEquals(
            "Exactly one row survives",
            listOf("storyteller"),
            aliasDao.getAll().first().map { it.name },
        )
        val inserted = aliasDao.upsertedAliases.singleOrNull { it.name == "storyteller" }
        assertNotNull(
            "A row named 'storyteller' should be upserted on rename",
            inserted,
        )
        assertEquals("pocket-tts-en-v2026_04:ramone", inserted!!.voiceId)
        assertEquals(BuiltinEffects.TELEPHONE_ID, inserted.effectId)
        assertEquals("NONE", inserted.effectPreset)
        assertEquals(0.9f, inserted.speed, 0.0f)
    }

    @Test
    fun save_clearsEditorOnSuccess() = runTest {
        val vm = newViewModel()
        vm.openEditor()
        vm.onEditorNameChange("narrator")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)

        val saved = vm.save()
        assertTrue(saved)

        val state = vm.editorState.first()
        assertFalse("Editor should be closed after successful save", state.isOpen)
        assertNull(state.error)
    }

    // -- Primary alias behaviour ----------------------------------------------

    @Test
    fun firstCreatedAlias_becomesPrimary() = runTest {
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        )
        assertEquals("Primary should start unset", PrimaryPointers(), settings.pointers.value)

        val dao = FakeAliasDao()
        val vm = newViewModel(aliasDao = dao, settings = settings)
        vm.openEditor()
        vm.onEditorNameChange("narrator")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val ok = vm.save()
        assertTrue(ok)

        assertEquals(
            "First-created alias should auto-promote to primary",
            mapOf("en" to dao.findByName("narrator")?.id),
            settings.pointers.value.byLanguage,
        )
    }

    @Test
    fun creatingSecondAlias_doesNotOverridePrimary() = runTest {
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        )
        val dao = FakeAliasDao()
        val vm = newViewModel(aliasDao = dao, settings = settings)

        // First alias — auto-promotes.
        vm.openEditor()
        vm.onEditorNameChange("narrator")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        vm.save()
        val firstId = dao.findByName("narrator")!!.id
        assertEquals(mapOf("en" to firstId), settings.pointers.value.byLanguage)

        // Second alias — primary should NOT change.
        vm.openEditor()
        vm.onEditorNameChange("storyteller")
        vm.pick("pocket-tts-en-v2026_04:ramone")
        vm.save()

        assertEquals(
            "Primary should remain on the first alias",
            mapOf("en" to firstId),
            settings.pointers.value.byLanguage,
        )
    }

    @Test
    fun deletingPrimaryAlias_promotesSuccessor() = runTest {
        // While a language has a working alias, one of them is its primary.
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-narrator")
        val vm = newViewModel(aliases = listOf(alias("narrator"), alias("storyteller")), settings = settings)
        vm.aliases.first { it.size == 2 }

        vm.delete("id-narrator")

        assertEquals(
            "Deleting the primary should promote the remaining alias",
            mapOf("en" to "id-storyteller"),
            settings.pointers.value.byLanguage,
        )
    }

    /** #319: a new alias becomes primary only of a language that had none; the others stay. */
    @Test
    fun aNewLanguagesFirstAlias_isItsPrimary_andEnglishKeepsItsOwn() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-narrator")
        val dao = FakeAliasDao(listOf(alias("early"), alias("narrator")))
        val vm = newViewModel(aliasDao = dao, settings = settings)
        vm.aliases.first { it.size == 2 }

        for (name in listOf("thorsten", "karlsson")) {
            vm.openEditor()
            vm.onEditorNameChange(name)
            vm.pickVoice(PocketLanguages.GERMAN.voices.first())
            assertTrue(vm.save())
        }

        assertEquals(
            mapOf("de" to dao.findByName("thorsten")?.id, "en" to "id-narrator"),
            settings.pointers.value.byLanguage,
        )
    }

    /**
     * #362: an alias moved underneath an open editor (a grace user's alias
     * leaving Siwis at an install) shows its new voice there, and Save keeps
     * it, with the user's own edit to another field.
     */
    @Test
    fun anAliasMovedWhileItsEditorIsOpen_savesTheNewVoiceWithTheUsersEdits() = runTest {
        val siwis = ScreenReaderGrace.SIWIS
        val kathleen = PocketVoiceCatalog.voiceId("kathleen")
        val francoise = alias("francoise", engine = siwis.substringBefore(':'), voiceId = siwis)
        val aliasDao = FakeAliasDao(initial = listOf(francoise))
        val vm = newViewModel(aliasDao = aliasDao)
        backgroundScope.launch { vm.aliases.collect {} }
        vm.aliases.first { it.size == 1 }

        vm.openEditor(francoise)
        vm.onEditorSpeedChange(1.5f)
        aliasDao.upsert(francoise.copy(engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen))
        advanceUntilIdle()
        val editor = vm.editorState.value
        assertEquals(PocketVoiceCatalog.ENGINE to kathleen, editor.engine to editor.voiceId)
        assertEquals(1.5f, editor.speed)
        assertTrue(vm.hasUnsavedEdits())

        assertTrue(vm.save())
        advanceUntilIdle()
        val saved = aliasDao.getAll().first().single()
        assertEquals(kathleen to 1.5f, saved.voiceId to saved.speed)
    }

    /** #362: a voice the user picked in the editor stays theirs when the row moves underneath. */
    @Test
    fun aVoiceTheUserPickedSurvivesAMoveUnderneath() = runTest {
        val siwis = ScreenReaderGrace.SIWIS
        val kathleen = PocketVoiceCatalog.voiceId("kathleen")
        val francoise = alias("francoise", engine = siwis.substringBefore(':'), voiceId = siwis)
        val aliasDao = FakeAliasDao(initial = listOf(francoise))
        val vm = newViewModel(aliasDao = aliasDao)
        backgroundScope.launch { vm.aliases.collect {} }
        vm.aliases.first { it.size == 1 }
        val german = PocketLanguages.GERMAN.voices.first()

        vm.openEditor(francoise)
        vm.pickVoice(german)
        aliasDao.upsert(francoise.copy(engine = PocketVoiceCatalog.ENGINE, voiceId = kathleen, name = "Renamed"))
        advanceUntilIdle()
        assertEquals(german.id, vm.editorState.value.voiceId)
        // A name the user didn't touch follows the row, and doesn't count as taken by itself.
        assertEquals("Renamed", vm.editorState.value.name)
        assertTrue(vm.save())
        advanceUntilIdle()
        val saved = aliasDao.getAll().first().single()
        assertEquals("Renamed" to german.id, saved.name to saved.voiceId)
    }

    /** #319: moved to a German voice, an alias is no English primary any more. */
    @Test
    fun movingThePrimaryToAnotherLanguagesVoice_handsItsPlaceOn() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-narrator")
        val narrator = alias("narrator")
        val vm = newViewModel(aliases = listOf(narrator, alias("storyteller")), settings = settings)
        vm.aliases.first { it.size == 2 }

        vm.openEditor(narrator)
        vm.pickVoice(PocketLanguages.GERMAN.voices.first())
        assertTrue(vm.save())

        assertEquals(mapOf("de" to "id-narrator", "en" to "id-storyteller"), settings.pointers.value.byLanguage)
    }

    @Test
    fun deletingAnAlias_freesItsAppsToBeRoutedElsewhere() = runTest {
        // GitHub #32, which regressed once: after deleting an alias, Maps
        // showed "Routed to <uuid> — un-route it there first" in every other
        // alias's routing sheet and couldn't be ticked, with no card left to
        // un-route it from.
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator"), alias("doomed")))
        val mappings = FakeAppAliasMappingDao(
            listOf(
                AppAliasMapping("com.maps", "id-doomed", "Maps", 0L),
                AppAliasMapping("com.moon.reader", "id-narrator", "Moon+", 0L),
            ),
            aliases = aliasDao,
        )
        val vm = newViewModel(aliasDao = aliasDao, mappingDao = mappings)
        val routing = AppRoutingViewModel(
            mappingDao = mappings,
            aliasDao = aliasDao,
            appsProvider = FakeInstalledAppsProvider(listOf(InstalledApp("com.maps", "Maps"))),
            aliasNotices = AliasNotices.NONE,
        )
        vm.aliases.first { it.size == 2 }

        vm.delete("id-doomed")

        assertEquals(listOf("id-doomed"), mappings.released)
        assertEquals(listOf("com.moon.reader"), mappings.getAll().first().map { it.packageName })
        routing.mappings.first { it.size == 1 }
        routing.openSheet("id-narrator", "narrator")
        routing.toggle("com.maps")
        routing.saveRouting()
        assertEquals(
            "id-narrator",
            mappings.getAll().first().single { it.packageName == "com.maps" }.aliasId,
        )
    }

    /**
     * #357, Max 2026-12-06 (revised q22): no alias is locked; "whenever an
     * installed engine ends up with no alias (its last alias deleted, or
     * switched to another engine's or a cloud voice), the app automatically
     * recreates a default alias for that engine".
     */
    @Test
    fun deletingAnEnginesLastAlias_makesItAFreshOneAtOnce_theLanguagesPrimary() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator", voiceId = PocketVoiceCatalog.voiceId("kathleen"), speed = 1.5f)))
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-narrator")
        val engine = fakeEngineAliases(aliasDao, FakeDao(PocketVoiceCatalog.voices))
        val vm = newViewModel(aliasDao = aliasDao, settings = settings, engineAliasUpkeep = engine.upkeep)
        vm.aliases.first { it.isNotEmpty() }
        // The delete confirmation says a new one will be made, naming the engine.
        assertEquals(mapOf("id-narrator" to "Pocket TTS English"), vm.lastOnEngine.first { it.isNotEmpty() })

        vm.delete("id-narrator")

        assertEquals(listOf("id-narrator"), aliasDao.deletedIds)
        val fresh = aliasDao.getAll().first().single()
        assertEquals(
            listOf(PocketVoiceCatalog.voices.sortedWith(app.marmalade.tts.data.EngineAliases.voiceOrder(listOf(java.util.Locale.US))).first().id, 1.0f),
            listOf(fresh.voiceId, fresh.speed),
        )
        assertEquals(mapOf("en" to fresh.id), settings.pointers.value.byLanguage)
    }

    @Test
    fun anAliasBesideAnotherOnItsEngine_isntItsLast() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator"), alias("storyteller"), alias("nova", engine = CloudApiVoiceCatalog.ENGINE, voiceId = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova"))))
        val engine = fakeEngineAliases(aliasDao, FakeDao(PocketVoiceCatalog.voices))
        val vm = newViewModel(aliasDao = aliasDao, engineAliasUpkeep = engine.upkeep)
        vm.aliases.first { it.size == 3 }
        assertEquals(emptyMap<String, String>(), vm.lastOnEngine.value)
        aliasDao.delete("id-storyteller")
        assertEquals(mapOf("id-narrator" to "Pocket TTS English"), vm.lastOnEngine.first { it.isNotEmpty() })
    }

    @Test
    fun movingAnEnginesLastAlias_toACloudVoice_givesTheEngineAFreshOne() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator")))
        val engine = fakeEngineAliases(aliasDao, FakeDao(PocketVoiceCatalog.voices))
        val vm = newViewModel(aliasDao = aliasDao, engineAliasUpkeep = engine.upkeep)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(vm.aliases.value.single())
        vm.pick(CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova"))
        assertTrue(vm.save())

        val all = aliasDao.getAll().first { it.size == 2 }
        assertEquals(CloudApiVoiceCatalog.ENGINE, all.single { it.id == "id-narrator" }.engine)
        assertEquals(PocketVoiceCatalog.ENGINE, all.single { it.id != "id-narrator" }.engine)
    }

    /**
     * #357, Max 2026-12-06: "aliases that have their engine removed are left
     * with no voice, and users can delete the alias", the app's last one too.
     */
    @Test
    fun anAliasWhoseEngineWasRemoved_canBeDeleted_evenTheAppsLastAlias() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator")))
        val vm = newViewModel(aliasDao = aliasDao, emptyVoiceCheck = { EmptyVoice.NotDownloaded(PocketVoiceCatalog.ENGINE) })
        vm.aliases.first { it.isNotEmpty() }

        vm.delete("id-narrator")

        assertEquals(listOf("id-narrator"), aliasDao.deletedIds)
    }

    @Test
    fun theAppsLastCloudAlias_canBeDeleted() = runTest {
        val nova = alias("nova", engine = CloudApiVoiceCatalog.ENGINE, voiceId = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova"))
        val aliasDao = FakeAliasDao(initial = listOf(nova))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliases.first { it.isNotEmpty() }

        vm.delete("id-nova")

        assertEquals(listOf("id-nova"), aliasDao.deletedIds)
    }

    @Test
    fun deletingNonPrimaryAlias_preservesPrimaryPointer() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-narrator")
        val vm = newViewModel(aliases = listOf(alias("narrator"), alias("storyteller")), settings = settings)
        vm.aliases.first { it.size == 2 }

        vm.delete("id-storyteller")

        assertEquals(mapOf("en" to "id-narrator"), settings.pointers.value.byLanguage)
    }

    @Test
    fun setPrimary_changesOnlyThatLanguage() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-narrator")
        val vm = newViewModel(
            aliases = listOf(alias("narrator"), german("thorsten"), alias("storyteller"), german("karlsson")),
            settings = settings,
        )
        vm.aliases.first { it.size == 4 }

        vm.setPrimary("id-storyteller", "en", on = true)
        assertEquals(mapOf("de" to "id-thorsten", "en" to "id-storyteller"), settings.pointers.value.byLanguage)

        vm.setPrimary("id-karlsson", "de", on = true)
        assertEquals(mapOf("de" to "id-karlsson", "en" to "id-storyteller"), settings.pointers.value.byLanguage)
    }

    private fun german(name: String) =
        alias(name, engine = PocketLanguages.GERMAN.engine, voiceId = PocketLanguages.GERMAN.defaultVoiceId)

    /** A cloud alias on a voice that speaks many languages; it speaks one (Max 2026-12-03 22:00), the phone's unless given another. */
    private val cloudAlias get() = alias("sky", engine = CLOUD_VOICE.engine, voiceId = "${CLOUD_VOICE.engine}:openai:gpt-4o-mini-tts:alloy")

    /**
     * Max approved it 2026-12-03: an on-device primary's switch can't be
     * turned off ("Make another alias primary instead"); a cloud one's can,
     * when another alias takes over. Changed by his ruling of 22:00, one
     * language per alias: a cloud alias has one switch, for its language,
     * not one per language of the user's.
     */
    @Test
    fun primarySwitches_lockWhatCannotBeTurnedOff() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.pointers.value = app.marmalade.tts.data.PrimaryPointers(oneLanguage = true)
        val narrator = alias("narrator")
        val sky = cloudAlias.withLanguage("de")
        val vm = newViewModel(
            aliases = listOf(narrator, sky, german("thorsten")),
            settings = settings,
        )
        vm.aliases.first { it.size == 3 }

        vm.openEditor(narrator)
        assertEquals(listOf(PrimarySwitch("en", on = true, locked = true)), vm.editorVoice.first { it.primarySwitches.isNotEmpty() }.primarySwitches)

        vm.openEditor(sky)
        assertEquals(listOf(PrimarySwitch("de", on = false)), vm.editorVoice.first { it.primarySwitches.isNotEmpty() }.primarySwitches)
        vm.setPrimary("id-sky", "de", on = true)
        assertEquals(mapOf("de" to "id-sky", "en" to "id-narrator"), settings.pointers.value.byLanguage)
        assertEquals(
            listOf(PrimarySwitch("de", on = true, locked = false)),
            vm.editorVoice.first { it.primarySwitches.any { s -> s.on } }.primarySwitches,
        )
        // Off: German goes back to the alias that speaks it.
        vm.setPrimary("id-sky", "de", on = false)
        assertEquals(mapOf("de" to "id-thorsten", "en" to "id-narrator"), settings.pointers.value.byLanguage)
    }

    /** A new cloud alias speaks its voice's language, else the phone's; Save makes it primary when the language has none (Max 2026-12-03; default kept, Max 2026-12-04 on #325 L6). */
    @Test
    fun aNewCloudAlias_getsALanguage_andSaveMakesItPrimaryWhereThereIsNone() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        val aliasDao = FakeAliasDao(listOf(alias("narrator")))
        val vm = newViewModel(aliasDao = aliasDao, settings = settings)
        vm.aliases.first { it.isNotEmpty() }
        vm.primaries.first { it.byLanguage.isNotEmpty() }
        val alloy = CLOUD_VOICE.copy(id = "${CLOUD_VOICE.engine}:openai:gpt-4o-mini-tts:alloy")

        vm.openEditor()
        vm.onEditorNameChange("nova")
        vm.pickVoice(alloy)
        assertEquals("en", vm.editorState.value.language)
        assertEquals("English has a primary: off", false, vm.editorState.value.primaryOnSave)
        assertEquals(listOf(PrimarySwitch("en", on = false, pending = true)), vm.editorVoice.first { it.primarySwitches.isNotEmpty() }.primarySwitches)

        vm.onEditorLanguageChange("de")
        assertEquals(listOf(PrimarySwitch("de", on = true, pending = true)), vm.editorVoice.first { it.primarySwitches.any { s -> s.language == "de" } }.primarySwitches)
        assertTrue(vm.save())
        val saved = settings.pointers.first { it.byLanguage?.containsKey("de") == true }
        val nova = aliasDao.findByName("nova")!!
        assertEquals("de", nova.cloudLanguage)
        assertEquals(nova.id, saved.byLanguage!!["de"])
        assertEquals("id-narrator", saved.byLanguage!!["en"])
    }

    /** The offline fallback lists only on-device aliases of the alias's language (Max 2026-12-03; default kept, Max 2026-12-04 on #325 L6); another language's goes back to Automatic. */
    @Test
    fun theFallbackPicker_listsOnlyTheAliasesLanguage() = runTest {
        val narrator = alias("narrator")
        val sky = cloudAlias.copy(fallbackAliasId = "id-narrator")
        val vm = newViewModel(aliases = listOf(narrator, german("thorsten"), sky))
        vm.aliases.first { it.size == 3 }
        vm.openEditor(sky)
        assertEquals(listOf("id-narrator"), vm.fallbackCandidates().map { it.id })
        vm.onEditorLanguageChange("de")
        assertEquals(listOf("id-thorsten"), vm.fallbackCandidates().map { it.id })
        assertNull(vm.editorState.value.fallbackAliasId)
    }

    /** "Copy for another language": an unsaved new alias with the same voice, speed, effect and pause (Max 2026-12-03). */
    @Test
    fun copyForAnotherLanguage_opensTheCopyUnsaved() = runTest {
        java.util.Locale.setDefault(java.util.Locale.US)
        val aliasDao = FakeAliasDao(listOf(alias("narrator"), cloudAlias.copy(speed = 1.4f, effectId = "builtin:cave", fallbackAliasId = "id-narrator")))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliases.first { it.size == 2 }
        vm.openEditor(aliasDao.findById("id-sky")!!)
        vm.copyForLanguage("ja")
        val copy = vm.editorState.value
        assertEquals(listOf(true, "sky · Japanese", "ja", 1.4f, "builtin:cave", null), listOf(copy.isNew, copy.name, copy.language, copy.speed, copy.effectId, copy.fallbackAliasId))
        assertEquals(cloudAlias.voiceId, copy.voiceId)
        assertTrue("leaving it asks first", vm.hasUnsavedEdits())
        assertTrue(vm.save())
        assertEquals("ja", aliasDao.getAll().first { it.size == 3 }.single { it.name == "sky · Japanese" }.cloudLanguage)
    }

    /**
     * #325 review M2: English's on-device primary moved to a cloud voice,
     * its pending "Primary for English" switch turned off, then saved: it is
     * no longer English's primary, so English text never reaches the
     * provider against the switch (Max 2026-12-03 21:53).
     */
    @Test
    fun aPendingSwitchSavedOff_removesTheCloudAliasPointer() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        val aliasDao = FakeAliasDao(listOf(alias("narrator")))
        val vm = newViewModel(aliasDao = aliasDao, settings = settings)
        vm.aliases.first { it.isNotEmpty() }
        vm.primaries.first { it.byLanguage.isNotEmpty() }
        vm.openEditor(aliasDao.findById("id-narrator")!!)
        vm.pickVoice(CLOUD_VOICE)
        assertEquals(listOf(PrimarySwitch("en", on = true, pending = true)), vm.editorVoice.first { it.primarySwitches.any { s -> s.pending } }.primarySwitches)
        vm.setPrimary("id-narrator", "en", on = false)
        assertTrue(vm.save())
        advanceUntilIdle()
        assertTrue(aliasDao.findById("id-narrator")!!.cloudLanguage == "en")
        assertNull(settings.pointers.value.byLanguage?.get("en"))
    }

    /** #325 review M3: a cloud primary given another voice, same language: its pending switch shows it on, as it is. */
    @Test
    fun aCloudPrimaryWhoseVoiceChanges_showsItsSwitchOn() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.pointers.value = PrimaryPointers(mapOf("en" to "id-sky"), oneLanguage = true)
        val aliasDao = FakeAliasDao(listOf(alias("narrator"), cloudAlias.withLanguage("en")))
        val vm = newViewModel(aliasDao = aliasDao, settings = settings)
        vm.aliases.first { it.size == 2 }
        vm.primaries.first { it.byLanguage["en"]?.id == "id-sky" }
        vm.openEditor(aliasDao.findById("id-sky")!!)
        vm.pickVoice(CLOUD_VOICE) // af_sky, after alloy: another voice, still English
        assertEquals(listOf(PrimarySwitch("en", on = true, pending = true)), vm.editorVoice.first { it.primarySwitches.any { s -> s.pending } }.primarySwitches)
        assertTrue(vm.save())
        advanceUntilIdle()
        assertEquals("id-sky", settings.pointers.value.byLanguage?.get("en"))
    }

    /**
     * #325 review N3: an all-cloud user's cloud primary given another voice:
     * its pending switch can't be turned off (nothing else could speak), so
     * it shows locked on, as the saved one does.
     */
    @Test
    fun aPendingSwitchThatCannotBeTurnedOff_showsLockedOn() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.pointers.value = PrimaryPointers(mapOf("en" to "id-sky"), oneLanguage = true)
        val aliasDao = FakeAliasDao(listOf(cloudAlias.withLanguage("en")))
        val vm = newViewModel(
            aliasDao = aliasDao,
            settings = settings,
            emptyVoiceCheck = { if (!it.startsWith(CLOUD_VOICE.engine)) EmptyVoice.NoVoice else null },
        )
        vm.aliases.first { it.isNotEmpty() }
        vm.primaries.first { it.byLanguage["en"]?.id == "id-sky" }
        vm.openEditor(aliasDao.findById("id-sky")!!)
        vm.pickVoice(CLOUD_VOICE)
        assertEquals(listOf(PrimarySwitch("en", on = true, locked = true, pending = true)), vm.editorVoice.first { it.primarySwitches.any { s -> s.pending } }.primarySwitches)
    }

    /** #325 review L3: picking another cloud voice keeps a kept fallback of another language. */
    @Test
    fun anotherCloudVoice_keepsAKeptFallback() = runTest {
        val sky = cloudAlias.withLanguage("en").copy(fallbackAliasId = "id-thorsten")
        val vm = newViewModel(aliases = listOf(alias("narrator"), german("thorsten"), sky))
        vm.aliases.first { it.size == 3 }
        vm.openEditor(sky)
        vm.pickVoice(CLOUD_VOICE)
        assertEquals("id-thorsten", vm.editorState.value.fallbackAliasId)
    }

    /** #325 review L2: "Copy for another language" with unsaved edits asks first (the editor's "Discard changes?"). */
    @Test
    fun copyForAnotherLanguage_withUnsavedEdits_asksFirst() = runTest {
        val aliasDao = FakeAliasDao(listOf(alias("narrator"), cloudAlias))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliases.first { it.size == 2 }
        vm.openEditor(aliasDao.findById("id-sky")!!)
        vm.onEditorSpeedChange(1.2f)
        assertFalse(vm.copyForLanguage("ja"))
        assertEquals("id-sky", vm.editorState.value.editingId)
        assertTrue(vm.copyForLanguage("ja", discard = true))
        assertTrue(vm.editorState.value.isNew)
    }

    /** #325 review L3: a stored fallback of another language still shows, never "Automatic" while it is used. */
    @Test
    fun theFallbackPicker_showsAStoredFallbackOfAnotherLanguage() = runTest {
        val sky = cloudAlias.withLanguage("en").copy(fallbackAliasId = "id-thorsten")
        val vm = newViewModel(aliases = listOf(alias("narrator"), german("thorsten"), sky))
        vm.aliases.first { it.size == 3 }
        vm.openEditor(sky)
        assertEquals("id-thorsten", vm.editorState.value.fallbackAliasId)
        assertTrue(vm.fallbackCandidates().any { it.id == "id-thorsten" })
    }

    /**
     * #325 review L7: a screen-reader grace user's alias that start-up moved
     * to Siwis is still English's primary; its card's chip names English, as
     * its switch does, not Siwis's French.
     */
    @Test
    fun aMovedSiwisPrimary_chipNamesTheLanguageItIsPrimaryFor() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.pointers.value = PrimaryPointers(mapOf("en" to "id-siwis"), oneLanguage = true)
        val siwis = alias("siwis", engine = app.marmalade.tts.data.ScreenReaderGrace.SIWIS.substringBefore(':'), voiceId = app.marmalade.tts.data.ScreenReaderGrace.SIWIS)
        val vm = newViewModel(aliases = listOf(siwis), settings = settings)
        vm.primaries.first { it.byLanguage["en"]?.id == "id-siwis" }
        // Before the fix it stays "fr": the timeout fails the test rather than hanging it.
        kotlinx.coroutines.withTimeout(5_000) { vm.aliasLanguages.first { it["id-siwis"] == "en" } }
    }

    /** A cloud primary can be turned off unless nothing else on the phone can speak (review M2). */
    @Test
    fun aCloudPrimary_isLockedOnlyWhenNothingElseCanSpeak() = runTest {
        for (nothingElse in listOf(true, false)) {
            val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
            settings.setOldPrimary("id-sky")
            val vm = newViewModel(
                aliases = listOf(cloudAlias),
                settings = settings,
                emptyVoiceCheck = { if (nothingElse && !it.startsWith(CLOUD_VOICE.engine)) EmptyVoice.NoVoice else null },
            )
            vm.aliases.first { it.isNotEmpty() }
            vm.openEditor(cloudAlias)
            val switches = vm.editorVoice.first { it.primarySwitches.isNotEmpty() }.primarySwitches
            assertEquals(listOf(PrimarySwitch("en", on = true, locked = nothingElse)), switches)
            vm.setPrimary("id-sky", "en", on = false)
            assertEquals(if (nothingElse) "id-sky" else null, vm.primaries.first { (it.byLanguage["en"] != null) == nothingElse && it.ordered.isNotEmpty() }.byLanguage["en"]?.id)
        }
    }

    @Test
    fun renamingPrimaryAlias_leavesThePointerAlone() = runTest {
        // This used to assert the pointer was rewritten to the new NAME.
        // Since the pointer holds an id, a rename is invisible to it — and
        // that is the whole point: nothing has to remember to retarget, so
        // nothing can forget to.
        val existing = alias("narrator")
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        )
        val dao = FakeAliasDao(initial = listOf(existing))
        settings.setOldPrimary(existing.id)
        val vm = newViewModel(aliasDao = dao, settings = settings)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(existing)
        vm.onEditorNameChange("storyteller")
        vm.save()

        assertEquals(
            "The primary pointer is an id and a rename must not disturb it",
            mapOf("en" to existing.id),
            settings.pointers.value.byLanguage,
        )
        assertEquals(
            "...and it still resolves to the alias, under its new label",
            "storyteller",
            dao.findById(existing.id)?.name,
        )
    }

    // -- Aliases whose voice can't speak (#294) ---------------------------------

    /** Hindi's voices are hidden in 2.0.0: an alias still on a 1.3.x Kokoro Hindi voice can't speak. */
    private val hindi = "kokoro-direct-v1_0:hf_alpha"
    private val hiddenHindi = EmptyVoiceCheck { if (it == hindi) EmptyVoice.HiddenLanguage("hi") else null }

    @Test
    fun emptyVoices_namesEachAliasThatCannotSpeak_andWhy() = runTest {
        val vm = newViewModel(
            aliases = listOf(alias("priya", voiceId = hindi), alias("alba")),
            emptyVoiceCheck = hiddenHindi,
        )
        assertEquals(
            mapOf("id-priya" to EmptyVoice.HiddenLanguage("hi")),
            vm.emptyVoices.first { it.isNotEmpty() },
        )
        assertEquals(EmptyVoice.HiddenLanguage("hi"), vm.emptyVoiceFor(hindi))
        assertNull(vm.emptyVoiceFor(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID))
        assertNull("nothing picked yet is no voice to judge", vm.emptyVoiceFor(""))
    }

    /** Records what [AliasNotices] was told (#302 review F10). */
    private class RecordingAliasNotices : AliasNotices {
        val fixed = mutableListOf<String>()
        val unrouted = mutableListOf<String>()
        override fun fixedOrDeleted(aliasId: String) { fixed += aliasId }
        override fun unrouted(aliasId: String) { unrouted += aliasId }
    }

    /** #302 review F10: saving an alias with a voice that speaks takes its notices down; one still empty keeps them. */
    @Test
    fun saveWithAWorkingVoiceTellsTheNotices_saveStillEmptyDoesNot() = runTest {
        val notices = RecordingAliasNotices()
        val priya = alias("priya", voiceId = hindi)
        val vm = newViewModel(aliases = listOf(alias("alba"), priya), emptyVoiceCheck = hiddenHindi, aliasNotices = notices)
        vm.aliases.first { it.size == 2 }

        vm.openEditor(priya)
        vm.onEditorSpeedChange(1.5f)
        assertTrue(vm.save())
        assertEquals("still on hidden Hindi", emptyList<String>(), notices.fixed)

        vm.openEditor(priya)
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertTrue(vm.save())
        assertEquals(listOf("id-priya"), notices.fixed)
    }

    /** #302 review F10: deleting an alias takes its notices down. */
    @Test
    fun deleteTellsTheNotices() = runTest {
        val notices = RecordingAliasNotices()
        val vm = newViewModel(aliases = listOf(alias("alba"), alias("priya", voiceId = hindi)), aliasNotices = notices, emptyVoiceCheck = hiddenHindi)
        vm.aliases.first { it.size == 2 }
        vm.delete("id-priya")
        assertEquals(listOf("id-priya"), notices.fixed)
    }

    @Test
    fun setPrimary_isRefusedForAnAliasWhoseVoiceCannotSpeak() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-alba")
        val vm = newViewModel(
            aliases = listOf(alias("alba"), alias("priya", voiceId = hindi), alias("reading")),
            settings = settings,
            emptyVoiceCheck = hiddenHindi,
        )
        vm.aliases.first { it.size == 3 }

        vm.setPrimary("id-priya", "en", on = true)
        assertEquals("id-alba", vm.primaries.first { it.byLanguage.isNotEmpty() }.byLanguage["en"]?.id)

        vm.setPrimary("id-reading", "en", on = true)
        assertEquals("a speaking alias still can be", mapOf("en" to "id-reading"), settings.pointers.value.byLanguage)
    }

    @Test
    fun theEditorOffersThePrimarySwitchOnlyForASavedSpeakingAlias() = runTest {
        val priya = alias("priya", voiceId = hindi)
        val reading = alias("reading")
        val vm = newViewModel(aliases = listOf(alias("alba"), priya, reading), emptyVoiceCheck = hiddenHindi)
        vm.aliases.first { it.size == 3 }
        vm.primaries.first { it.byLanguage.isNotEmpty() }
        suspend fun switches() = vm.editorVoice.first().primarySwitches

        vm.openEditor(priya)
        assertEquals(emptyList<PrimarySwitch>(), switches())
        // Picking a working voice isn't enough until it is saved.
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertEquals(emptyList<PrimarySwitch>(), switches())

        vm.openEditor(reading)
        assertEquals(listOf(PrimarySwitch("en", on = false)), vm.editorVoice.first { it.primarySwitches.isNotEmpty() }.primarySwitches)
        // An unsaved voice change hides it: its language may not be the saved one.
        vm.pickVoice(PocketLanguages.GERMAN.voices.first())
        assertEquals(emptyList<PrimarySwitch>(), vm.editorVoice.first { it.primarySwitches.isEmpty() }.primarySwitches)
        vm.openEditor(null)
        assertEquals(emptyList<PrimarySwitch>(), switches())
    }

    @Test
    fun deletingThePrimary_promotesTheFirstSpeakingAlias_skippingOnesThatCannotSpeak() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-alba")
        val vm = newViewModel(
            aliases = listOf(alias("alba"), alias("priya", voiceId = hindi), alias("reading")),
            settings = settings,
            emptyVoiceCheck = hiddenHindi,
        )
        vm.aliases.first { it.size == 3 }

        vm.delete("id-alba")

        assertEquals(mapOf("en" to "id-reading"), settings.pointers.value.byLanguage)
    }

    @Test
    fun deletingThePrimary_withOnlyAliasesThatCannotSpeakLeft_leavesNoPrimary() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.setOldPrimary("id-alba")
        val vm = newViewModel(
            aliases = listOf(alias("alba"), alias("priya", voiceId = hindi)),
            settings = settings,
            emptyVoiceCheck = hiddenHindi,
        )
        vm.aliases.first { it.size == 2 }

        vm.delete("id-alba")

        assertEquals(emptyMap<String, String>(), settings.pointers.value.byLanguage)
    }

    @Test
    fun savingAnAliasThatCannotSpeak_withNoPrimary_doesNotPromoteIt() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        val priya = alias("priya", voiceId = hindi)
        val vm = newViewModel(aliases = listOf(priya), settings = settings, emptyVoiceCheck = hiddenHindi)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(priya)
        vm.onEditorNameChange("hindi")
        assertTrue(vm.save())

        assertEquals(emptyMap<String, String>(), settings.pointers.value.byLanguage)
    }

    @Test
    fun savingAFixedAlias_withNoPrimary_promotesIt() = runTest {
        // The recovery path: no primary (every alias was empty), the user picks a working voice and saves.
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        val priya = alias("priya", voiceId = hindi)
        val vm = newViewModel(aliases = listOf(priya), settings = settings, emptyVoiceCheck = hiddenHindi)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(priya)
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertTrue(vm.save())

        assertEquals(mapOf("en" to "id-priya"), settings.pointers.value.byLanguage)
    }

    @Test
    fun editorVoice_givesTheNoteAndThePrimarySwitchTogether_andFollowsAnInstall() = runTest {
        // A voice that can't speak until its engine arrives (NotDownloaded), then can.
        var downloaded = false
        val french = PocketLanguages.FRENCH.voiceId("estelle")
        val check = EmptyVoiceCheck { if (it == french && !downloaded) EmptyVoice.NotDownloaded(PocketLanguages.FRENCH.engine) else null }
        val signal = EngineFilesSignal()
        val story = alias("story", engine = PocketLanguages.FRENCH.engine, voiceId = french)
        val vm = newViewModel(aliases = listOf(alias("alba"), story), emptyVoiceCheck = check, engineFiles = signal)
        vm.aliases.first { it.size == 2 }

        vm.openEditor(story)
        assertEquals(
            EditorVoice(EmptyVoice.NotDownloaded(PocketLanguages.FRENCH.engine), emptyList()),
            vm.editorVoice.first { it.empty != null },
        )
        assertEquals(mapOf("id-story" to EmptyVoice.NotDownloaded(PocketLanguages.FRENCH.engine)), vm.emptyVoices.first { it.isNotEmpty() })

        // The download finishes while the editor is open: both clear together, with no refresh().
        downloaded = true
        signal.changed()
        assertEquals(
            EditorVoice(empty = null, listOf(PrimarySwitch("fr", on = true, locked = true))),
            vm.editorVoice.first { it.empty == null && it.primarySwitches.isNotEmpty() },
        )
        assertEquals(emptyMap<String, EmptyVoice>(), vm.emptyVoices.first { it.isEmpty() })
    }

    // -- Delete behaviour -----------------------------------------------------

    @Test
    fun delete_removesByName() = runTest {
        val aliasDao = FakeAliasDao(initial = listOf(alias("narrator"), alias("storyteller")))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliases.first { it.size == 2 }

        vm.delete("narrator")

        assertTrue(
            "delete() should reach the DAO with the given name",
            aliasDao.deletedIds.contains("narrator"),
        )
    }

    // -- Voice picker --------------------------------------------------------

    @Test
    fun openVoicePicker_landsAtTheTopLevel() = runTest {
        // Editing an alias that already has a voice: the picker must still open
        // at the source list (top level), not inside that voice's engine.
        val existing = alias("narrator")
        val vm = newViewModel(aliases = listOf(existing))
        vm.aliases.first { it.isNotEmpty() }
        vm.openEditor(existing)

        vm.openVoicePicker()

        val picker = vm.pickerState.first()
        assertTrue("picker should be open", picker.isOpen)
        assertNull("opens at the source list, not inside an engine", picker.source)
        assertNull(picker.model)
    }

    // -- Voice preview in the picker (#86) -------------------------------------

    private val kathleen = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.voiceId("kathleen") }
    private val ramone = PocketVoiceCatalog.voices.first { it.id == PocketVoiceCatalog.voiceId("ramone") }

    /** The picker sheet's row for [voiceId], tapped. */
    private fun AliasViewModel.pick(voiceId: String) = pickVoice(
        VoiceMeta(
            id = voiceId, engine = voiceId.substringBefore(':'), displayName = voiceId.substringAfter(':'),
            languageCode = "en-US", sampleRate = 24_000, gender = null,
        ),
    )

    /** A VM with the editor and picker open and a player whose samples play until stopped. */
    private fun previewingViewModel(player: RecordingPlayer): AliasViewModel {
        player.holdUntilCancel = true
        return newViewModel(player = player).apply {
            openEditor(null)
            openVoicePicker()
        }
    }

    @Test
    fun preview_speaksThePhraseInThatVoice_andShowsItPlaying() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)

        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")

        assertEquals(PreviewState.Playing(kathleen.id), vm.previewState.value)
        val call = player.calls.single()
        assertEquals(kathleen.id, call.voiceId)
        assertEquals("Hello, I'm Kathleen.", call.text)
        assertFalse("a preview must not pick the voice", vm.editorState.value.voiceId == kathleen.id)
        assertTrue("the picker stays open", vm.pickerState.value.isOpen)
    }

    @Test
    fun preview_startingAnotherVoiceStopsTheFirst() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)

        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")
        val cancelsBefore = player.cancelCount
        vm.togglePreview(ramone, "Hello, I'm Ramone.")

        assertEquals(PreviewState.Playing(ramone.id), vm.previewState.value)
        assertTrue("Kathleen's sample is cancelled", player.cancelCount > cancelsBefore)
        assertEquals(listOf(kathleen.id, ramone.id), player.calls.map { it.voiceId })
    }

    @Test
    fun preview_aSecondTapOnThePlayingVoiceStopsIt() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)

        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")
        val cancelsBefore = player.cancelCount
        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")

        assertEquals(PreviewState.Idle, vm.previewState.value)
        assertEquals(cancelsBefore + 1, player.cancelCount)
        assertEquals("the stop tap speaks nothing", 1, player.calls.size)
    }

    @Test
    fun preview_pickingAVoiceStopsIt() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)
        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")
        val cancelsBefore = player.cancelCount

        vm.pickVoice(ramone)

        assertEquals(PreviewState.Idle, vm.previewState.value)
        assertEquals(cancelsBefore + 1, player.cancelCount)
    }

    @Test
    fun preview_dismissingThePickerStopsIt() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)
        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")

        vm.dismissVoicePicker()

        assertEquals(PreviewState.Idle, vm.previewState.value)
    }

    @Test
    fun preview_backingOutOfThePickerStopsIt_butBackingUpALevelDoesNot() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)
        vm.selectPickerSource("Pocket TTS")
        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")

        vm.pickerBack() // up to the source list: still in the sheet
        assertEquals(PreviewState.Playing(kathleen.id), vm.previewState.value)

        vm.pickerBack() // out of the sheet
        assertFalse(vm.pickerState.value.isOpen)
        assertEquals(PreviewState.Idle, vm.previewState.value)
    }

    @Test
    fun preview_closingTheEditorStopsIt() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)
        vm.togglePreview(kathleen, "Hello, I'm Kathleen.")

        vm.dismissEditor()

        assertEquals(PreviewState.Idle, vm.previewState.value)
    }

    @Test
    fun preview_stoppingWithNothingPlayingLeavesThePlayerAlone() = runTest {
        // cancel() stops the player's in-flight request, which with no preview
        // playing is someone else's (a Speak-screen read).
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)

        vm.dismissVoicePicker()
        vm.dismissEditor()

        assertEquals(0, player.cancelCount)
    }

    @Test
    fun preview_cloudVoicesGetNone() = runTest {
        val player = RecordingPlayer()
        val vm = previewingViewModel(player)

        assertFalse(vm.canPreview(CLOUD_VOICE))
        assertTrue(vm.canPreview(kathleen))
        vm.togglePreview(CLOUD_VOICE, "Hello, I'm af_sky.")

        assertTrue("nothing may reach a provider", player.calls.isEmpty())
        assertEquals(PreviewState.Idle, vm.previewState.value)
    }

    // -- Effect / engine change ----------------------------------------------

    @Test
    fun onEditorEffectChange_updatesEditorState() = runTest {
        val vm = newViewModel()
        vm.openEditor()

        vm.onEditorEffectChange(BuiltinEffects.CAVE_ID)
        assertEquals(BuiltinEffects.CAVE_ID, vm.editorState.first().effectId)
    }

    // -- phonemization language (alpha.10.L / F7; gone from the editor, #235) --

    @Test
    fun save_phonemizationLanguageDefaultsToNull() = runTest {
        // A newly created alias carries null, the voice's own language: the
        // editor has no phonemization field since #235.
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao)
        vm.openEditor()
        vm.onEditorNameChange("plain")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)

        vm.save()
        assertNull(aliasDao.upsertedAliases.single().phonemizationLanguage)
    }

    @Test
    fun save_dropsAnOlderAliasPhonemizationLanguage() = runTest {
        // No engine acts on one any more: Kitten, which read auto-detect,
        // left in #235 (Kokoro, which read the others, in #209). An alias
        // saved by an older build carries it until its next save, which
        // writes null rather than keep it for later reads to ignore.
        for (language in listOf(LangDetector.AUTO, "ja", "en-us")) {
            val existing = alias("narrator", phonemizationLanguage = language)
            val aliasDao = FakeAliasDao(initial = listOf(existing))
            val vm = newViewModel(aliasDao = aliasDao)
            vm.aliases.first { it.isNotEmpty() }
            vm.openEditor(existing)
            vm.onEditorSpeedChange(1.25f)

            assertTrue(language, vm.save())
            assertNull(language, aliasDao.upsertedAliases.single().phonemizationLanguage)
        }
    }

    // -- Unsaved edits (issue #131) ----------------------------------------------

    @Test
    fun `an untouched editor has no unsaved edits, new or existing`() = runTest {
        val existing = alias("narrator", speed = 1.2f, phonemizationLanguage = "en-us")
        val vm = newViewModel(aliases = listOf(existing))
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor()
        assertFalse("a fresh editor closes silently", vm.hasUnsavedEdits())
        vm.dismissEditor()
        vm.openEditor(existing)
        assertFalse("an opened alias closes silently", vm.hasUnsavedEdits())
    }

    @Test
    fun `any field edit is unsaved, and undoing it is not`() = runTest {
        val existing = alias("narrator")
        val vm = newViewModel(aliases = listOf(existing))
        vm.aliases.first { it.isNotEmpty() }
        vm.openEditor(existing)

        vm.onEditorSpeedChange(1.5f)
        assertTrue("a speed change asks before closing", vm.hasUnsavedEdits())
        vm.onEditorSpeedChange(1.0f)
        assertFalse("back to how it opened", vm.hasUnsavedEdits())

        vm.onEditorNameChange("reader")
        assertTrue(vm.hasUnsavedEdits())
        vm.onEditorNameChange("narrator")
        vm.onEditorSentencePauseChange(SentencePause.LONG)
        assertTrue(vm.hasUnsavedEdits())
    }

    @Test
    fun `a new alias with a name or a voice has unsaved edits`() = runTest {
        val vm = newViewModel()
        vm.openEditor()
        vm.onEditorNameChange("bedtime")
        assertTrue(vm.hasUnsavedEdits())

        vm.dismissEditor()
        vm.openEditor()
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertTrue(vm.hasUnsavedEdits())
    }

    @Test
    fun `a save error alone is not an unsaved edit`() = runTest {
        val vm = newViewModel()
        vm.openEditor()
        assertFalse(vm.save())
        assertNotNull(vm.editorState.first().error)
        assertFalse(vm.hasUnsavedEdits())
    }

    @Test
    fun `nothing is unsaved once the editor is saved or dismissed`() = runTest {
        val vm = newViewModel()
        vm.openEditor()
        vm.onEditorNameChange("bedtime")
        vm.pick(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertTrue(vm.save())
        assertFalse(vm.hasUnsavedEdits())

        vm.openEditor()
        vm.onEditorNameChange("other")
        vm.dismissEditor()
        assertFalse(vm.hasUnsavedEdits())
    }

    // -- Expressiveness (issue #36; unused since #232) ---------------------------

    @Test
    fun `saving an alias drops the expressiveness it was saved with`() = runTest {
        // #232: each Pocket voice is locked to one temperature, nothing reads
        // the alias's old slider value, so a save normalizes it away.
        val existing = alias(
            "lively",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = PocketVoiceCatalog.DEFAULT_VOICE_ID,
            expressiveness = 0.7f,
        )
        val aliasDao = FakeAliasDao(listOf(existing))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(existing)
        vm.onEditorNameChange("calmer")
        assertTrue(vm.save())
        assertNull(aliasDao.upsertedAliases.single().expressiveness)
    }

    // -- Pause between sentences (issue #96) ------------------------------------

    @Test
    fun `opening an alias loads its pause between sentences`() = runTest {
        val existing = alias("reader", sentencePauseMs = 500)
        val vm = newViewModel(aliases = listOf(existing))
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(existing)
        assertEquals(SentencePause.MEDIUM, vm.editorState.first().sentencePause)
    }

    @Test
    fun `save persists the pause, and a new alias starts at Natural`() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao)
        vm.openEditor()
        assertEquals(SentencePause.NATURAL, vm.editorState.first().sentencePause)
        vm.onEditorNameChange("bedtime")
        vm.pick(PocketLanguages.FRENCH.voiceId("estelle"))
        vm.onEditorSentencePauseChange(SentencePause.LONG)

        assertTrue(vm.save())
        assertEquals(1000, aliasDao.upsertedAliases.single().sentencePauseMs)
    }

    @Test
    fun `save drops the pause for a cloud voice`() = runTest {
        val aliasDao = FakeAliasDao()
        val vm = newViewModel(aliasDao = aliasDao)
        vm.openEditor()
        vm.onEditorNameChange("cloudy")
        vm.onEditorSentencePauseChange(SentencePause.SHORT)
        vm.pick(CLOUD_VOICE.id)

        assertTrue(vm.save())
        assertEquals(0, aliasDao.upsertedAliases.single().sentencePauseMs)
    }

    // -- promotion keeps routing (#319) ---------------------------------------

    /** Was: promotion released the apps. A route is for the whole app, a primary only for one language. */
    @Test
    fun setPrimary_keepsTheAppsRoutedToThatAlias() = runTest {
        val mappings = FakeAppAliasMappingDao(
            listOf(AppAliasMapping("com.moon.reader", "id-narrator", null, 0L), AppAliasMapping("com.spotify.music", "id-robot", null, 0L)),
        )
        val vm = newViewModel(aliases = listOf(alias("narrator"), alias("robot")), mappingDao = mappings)

        vm.setPrimary("id-narrator", "en", on = true)

        assertEquals(emptyList<String>(), mappings.released)
        assertEquals(2, mappings.getAll().first().size)
    }

    @Test
    fun renamingThePrimary_keepsRoutingIntact() = runTest {
        // A rename is not a promotion. Releasing here would silently throw
        // away routing the user never touched.
        val mappings = FakeAppAliasMappingDao(
            listOf(AppAliasMapping("com.spotify.music", "id-robot", null, 0L)),
        )
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val existing = alias("narrator")
        settings.setOldPrimary(existing.id)
        val vm = newViewModel(
            aliases = listOf(existing),
            mappingDao = mappings,
            settings = settings,
        )

        vm.openEditor(existing)
        vm.onEditorNameChange("storyteller")
        assertTrue(vm.save())

        assertEquals(mapOf("en" to existing.id), settings.pointers.value.byLanguage)
        assertEquals(
            "A rename must not drop anyone's routing",
            emptyList<String>(),
            mappings.released,
        )
    }

    @Test
    fun renaming_keepsPerAppRoutingAttached() = runTest {
        // Max's report: rename an alias and its routed apps vanish from the
        // card, while the picker still insists they are "routed by" the old
        // name. Cause was the name being the primary key — a rename was a
        // delete plus an insert, so every mapping was left naming a row that
        // no longer existed. Nothing observable should change here.
        val existing = alias("narrator")
        val mappings = FakeAppAliasMappingDao(
            listOf(
                AppAliasMapping("com.moon.reader", existing.id, null, 0L),
                AppAliasMapping("org.signal", existing.id, null, 0L),
            ),
        )
        val dao = FakeAliasDao(initial = listOf(existing))
        val vm = newViewModel(aliasDao = dao, mappingDao = mappings)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor(existing)
        vm.onEditorNameChange("storyteller")
        assertTrue(vm.save())

        val rows = mappings.getAll().first()
        assertEquals(
            "Both apps stay routed across the rename",
            listOf("com.moon.reader", "org.signal"),
            rows.map { it.packageName }.sorted(),
        )
        assertEquals(
            "...and still point at the same alias",
            listOf(existing.id, existing.id),
            rows.map { it.aliasId },
        )
        assertEquals(
            "which now answers to the new label",
            "storyteller",
            dao.findById(existing.id)?.name,
        )
    }

    @Test
    fun renaming_keepsAnotherAliasesFallbackAttached() = runTest {
        // The symptom nobody hit yet: a cloud alias's fallback pointer was
        // also name-keyed, so renaming the fallback target silently broke
        // the only thing standing between a network failure and silence.
        val target = alias("backup")
        val cloud = alias("gradium").copy(fallbackAliasId = target.id)
        val dao = FakeAliasDao(initial = listOf(target, cloud))
        val vm = newViewModel(aliasDao = dao)
        vm.aliases.first { it.size == 2 }

        vm.openEditor(target)
        vm.onEditorNameChange("emergency")
        assertTrue(vm.save())

        assertEquals(
            "The fallback still resolves after its target was renamed",
            "emergency",
            dao.findById(dao.findByName("gradium")!!.fallbackAliasId!!)?.name,
        )
    }

    // -- Cloud offline fallback (ids, not names) --------------------------------

    /** #319: a new cloud pick leaves the fallback on "Automatic"; was: the primary's id was filled in. */
    @Test
    fun pickingCloudVoice_leavesTheFallbackAutomatic() = runTest {
        val dao = FakeAliasDao(initial = listOf(alias("backup")))
        val vm = newViewModel(aliasDao = dao)
        vm.aliases.first { it.isNotEmpty() }

        vm.openEditor()
        vm.onEditorNameChange("gradium")
        vm.pickVoice(CLOUD_VOICE)

        assertNull(vm.editorState.first().fallbackAliasId)
        assertTrue(vm.save())
        assertNull(dao.findByName("gradium")!!.fallbackAliasId)
    }

    @Test
    fun fallbackPickerChoice_isStoredAsTheCandidatesId() = runTest {
        val backup = alias("backup")
        val other = alias("other")
        val dao = FakeAliasDao(initial = listOf(backup, other))
        val vm = newViewModel(aliasDao = dao)
        vm.aliases.first { it.size == 2 }

        vm.openEditor()
        vm.onEditorNameChange("gradium")
        vm.pickVoice(CLOUD_VOICE)
        // What FallbackPicker's menu item does for the chosen candidate.
        val chosen = vm.fallbackCandidates().single { it.name == "other" }
        vm.onEditorFallbackChange(chosen.id)
        assertTrue(vm.save())

        assertEquals(other.id, dao.findByName("gradium")!!.fallbackAliasId)
    }

    @Test
    fun editingCloudAlias_keepsItsFallbackAcrossAnUnrelatedSave() = runTest {
        // openEditor didn't copy the fallback, so saving any edit (here the
        // speed) nulled it.
        val backup = alias("backup")
        val cloud = alias("gradium", engine = CLOUD_VOICE.engine, voiceId = CLOUD_VOICE.id)
            .copy(fallbackAliasId = backup.id)
        val dao = FakeAliasDao(initial = listOf(backup, cloud))
        val vm = newViewModel(aliasDao = dao)
        vm.aliases.first { it.size == 2 }

        vm.openEditor(cloud)
        vm.onEditorSpeedChange(1.2f)
        assertTrue(vm.save())

        assertEquals(backup.id, dao.findById(cloud.id)?.fallbackAliasId)
    }

    @Test
    fun editingCloudAlias_upgradesALegacyNameValuedFallbackToAnId() = runTest {
        // Rows saved by the name-storing picker hold "backup", not its id.
        val backup = alias("backup")
        val cloud = alias("gradium", engine = CLOUD_VOICE.engine, voiceId = CLOUD_VOICE.id)
            .copy(fallbackAliasId = "backup")
        val dao = FakeAliasDao(initial = listOf(backup, cloud))
        val vm = newViewModel(aliasDao = dao)
        vm.aliases.first { it.size == 2 }

        vm.openEditor(cloud)
        assertEquals(backup.id, vm.editorState.first().fallbackAliasId)
        assertTrue(vm.save())

        assertEquals(backup.id, dao.findById(cloud.id)?.fallbackAliasId)
    }

    @Test
    fun fallbackCandidates_excludeTheAliasBeingEdited_evenMidRename() = runTest {
        val backup = alias("backup")
        val other = alias("other")
        val vm = newViewModel(aliases = listOf(backup, other))
        vm.aliases.first { it.size == 2 }

        vm.openEditor(backup)
        vm.onEditorNameChange("renamed")

        assertEquals(listOf(other.id), vm.fallbackCandidates().map { it.id })
    }

    /** #346 q14: an offline fallback speaks too, so an alias with no voice isn't offered as one. */
    @Test
    fun fallbackCandidates_leaveOutAnAliasWithNoVoice_unlessItIsTheOneInUse() = runTest {
        val gone = alias("gone", voiceId = "${PocketVoiceCatalog.ENGINE}:nobody")
        val other = alias("other")
        val vm = newViewModel(
            aliases = listOf(gone, other),
            emptyVoiceCheck = { if (it == gone.voiceId) EmptyVoice.NoVoice else null },
        )
        vm.emptyVoices.first { it.isNotEmpty() }

        assertEquals(listOf(other.id), vm.fallbackCandidates().map { it.id })
        assertEquals("the picker still names the fallback in use", listOf(gone.id, other.id), vm.fallbackCandidates(keep = gone.id).map { it.id })
    }

    // -- helpers --------------------------------------------------------------

    /**
     * Build a ViewModel with a FakeAliasDao. Pass `aliases` to seed initial
     * rows, or pass a constructed `aliasDao` to inspect upsert/delete
     * recorder lists after the action. Passing both is an error in tests —
     * seed via the DAO directly when you need both.
     */
    // -- Speed-up perf warning (RTF-aware editor slider) ----------------------

    @Test
    fun `speed warning uses the static fallback with no RTF signal only while guessing`() = runTest {
        // Editor engine = Pocket, slider speed 1.5, no probe and no measured
        // RTF → the static 1.35 rule fires while SpeedGuess is on; off (#145)
        // nothing warns before the engine has been used.
        val vm = newViewModel()
        vm.openEditor(alias(name = "fast", speed = 1.5f))

        assertEquals(SpeedGuess.ENABLED, vm.showSpeedWarning.first())
    }

    @Test
    fun `speed warning stays off below the static threshold with no RTF signal`() = runTest {
        val vm = newViewModel()
        vm.openEditor(alias(name = "slow", speed = 1.2f))

        assertFalse(vm.showSpeedWarning.first())
    }

    @Test
    fun `measured RTF fires the editor warning below the static threshold`() = runTest {
        // Slider speed 1.0 — the static rule stays silent. A measured Pocket
        // RTF of 0.9 pushes effective RTF past 0.6, so the warning fires on
        // measurement.
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        )
        settings.setEngineRtfForTest(PocketVoiceCatalog.ENGINE, 0.9)
        val vm = newViewModel(settings = settings)
        vm.openEditor(alias(name = "onex", speed = 1.0f))

        assertTrue(vm.showSpeedWarning.first())
    }

    /** #449 8-11: Android closed the app in the background with the editor open. */
    @Test
    fun `an unsaved alias is back after the app was closed in the background, and still asks before it is lost`() = runTest {
        val dao = FakeAliasDao(initial = listOf(alias(name = "narrator", speed = 1.0f)))
        val saved = SavedStateHandle()
        val before = newViewModel(aliasDao = dao, savedState = saved)
        before.openEditor(dao.getAll().value.single())
        before.onEditorNameChange("Night reader")
        before.onEditorSpeedChange(1.5f)
        before.onEditorSentencePauseChange(SentencePause.LONG)

        val after = newViewModel(aliasDao = dao, savedState = saved)

        assertEquals(before.editorState.value, after.editorState.value)
        assertTrue(after.hasUnsavedEdits())
        assertTrue(after.save())
        val row = dao.getAll().value.single()
        assertEquals("Night reader" to 1.5f, row.name to row.speed)
        // Closed: nothing left to bring back.
        assertFalse(newViewModel(aliasDao = dao, savedState = saved).editorState.value.isOpen)
    }

    /** #449 8-11: saved before Room's first answer after the restore, it is still the same alias. */
    @Test
    fun `a restored edit saved before the aliases have loaded changes its own row`() = runTest {
        val dao = FakeAliasDao(initial = listOf(alias(name = "narrator", speed = 1.0f).copy(createdAt = 7L)))
        val saved = SavedStateHandle()
        val row = dao.getAll().value.single()
        newViewModel(aliasDao = dao, savedState = saved).apply {
            openEditor(row)
            onEditorSpeedChange(1.5f)
        }

        val notLoaded = object : VoiceAliasDao by dao {
            override fun getAll() = MutableStateFlow(emptyList<VoiceAlias>())
        }
        assertTrue(newViewModel(aliasDao = notLoaded, savedState = saved).save())

        assertEquals(listOf(row.copy(speed = 1.5f)), dao.getAll().value)
    }

    /** #449 8-11: the same moment for a cloud alias that is its language's primary: it stays that. */
    @Test
    fun `a restored cloud primary saved before the aliases have loaded stays primary`() = runTest {
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, initialOnboarded = true)
        settings.pointers.value = app.marmalade.tts.data.PrimaryPointers(oneLanguage = true)
        val sky = cloudAlias.withLanguage("de")
        val dao = FakeAliasDao(initial = listOf(alias("narrator"), sky, german("thorsten")))
        val saved = SavedStateHandle()
        newViewModel(aliasDao = dao, settings = settings, savedState = saved).apply {
            aliases.first { it.size == 3 }
            setPrimary(sky.id, "de", on = true)
            openEditor(sky)
            onEditorSpeedChange(1.5f)
        }
        assertEquals(sky.id, settings.pointers.value.byLanguage!!["de"])

        val notLoaded = object : VoiceAliasDao by dao {
            override fun getAll() = MutableStateFlow(emptyList<VoiceAlias>())
        }
        assertTrue(newViewModel(aliasDao = notLoaded, primariesDao = dao, settings = settings, savedState = saved).save())

        assertEquals(1.5f, dao.findById(sky.id)!!.speed)
        assertEquals(sky.id, settings.pointers.value.byLanguage!!["de"])
    }

    /** #449 8-9: a cloud voice's figure is the network's; a build before this one may have stored it. */
    @Test
    fun `a cloud alias never warns about the phone's speed`() = runTest {
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        )
        settings.setEngineRtfForTest(CloudApiVoiceCatalog.ENGINE, 0.9)
        val vm = newViewModel(settings = settings)
        vm.openEditor(
            alias(name = "nova", speed = 2.0f).copy(
                engine = CloudApiVoiceCatalog.ENGINE,
                voiceId = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova"),
            ),
        )

        assertFalse(vm.showSpeedWarning.first())
    }

    @Test
    fun `predicted RTF fires the editor warning when no measured value exists only while guessing`() = runTest {
        // Probe measures Kitten at 1.5 RTF (the probe's unit) → predicted
        // Pocket RTF 1.5 × its cost (1.70) ≈ 2.55; no measured value stored,
        // so while SpeedGuess is on the warning runs on the prediction. Off
        // (#145), it doesn't.
        val vm = newViewModel(
            deviceProbe = FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 1.5, computeScore = null)),
        )
        vm.openEditor(alias(name = "onex", speed = 1.0f))

        assertEquals(SpeedGuess.ENABLED, vm.showSpeedWarning.first())
    }

    @Test
    fun `clearing a stale measured RTF hands the warning back to the prediction`() = runTest {
        // The probe predicts Pocket at 0.3 × 1.70 = 0.51 (no warning at 1.0), but a stale
        // measured 0.9 says otherwise. Once an update drops the measurement,
        // the prediction decides again (or, with SpeedGuess off, nothing warns).
        val settings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        )
        settings.setEngineRtfForTest(PocketVoiceCatalog.ENGINE, 0.9)
        val vm = newViewModel(
            settings = settings,
            deviceProbe = FakeDeviceProbe(DeviceProbe(measuredKittenRtf = 0.3, computeScore = null)),
        )
        vm.openEditor(alias(name = "onex", speed = 1.0f))
        assertTrue(vm.showSpeedWarning.first())

        settings.clearEngineRtf(PocketVoiceCatalog.ENGINE)

        assertFalse(vm.showSpeedWarning.first())
    }

    @Test
    fun `an empty alias's was names the voice it had, not a replacement it never heard, and nothing for an unknown voice (#299)`() = runTest {
        val vm = newViewModel()
        val siwis = RetiredKokoro.voiceId("ff_siwis")
        val estelle = PocketLanguages.FRENCH.voiceId("estelle")
        val origins = mapOf("a1" to RetiredVoiceOrigin("a1", siwis, estelle))
        assertEquals("Siwis", vm.wasVoiceName("a1", estelle, origins))
        // The editor's alias id is null for a new alias, and another alias has no record.
        assertEquals("Estelle", vm.wasVoiceName(null, estelle, origins))
        assertEquals("Estelle", vm.wasVoiceName("a2", estelle, origins))
        // A record for a voice the alias no longer has says nothing.
        assertEquals("Alba", vm.wasVoiceName("a1", PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, origins))
        // A hidden language's Kokoro voice stays on the alias (#264): its own name.
        assertEquals("Alpha", vm.wasVoiceName("a3", RetiredKokoro.voiceId("hf_alpha"), origins))
        // A voice this build has no name for: no "was" line rather than a tidied id.
        assertNull(vm.wasVoiceName("a4", "piper-v1:en_US-amy-medium", origins))
        // Before the record is read: no line, rather than "was Estelle" for a moment.
        assertNull(vm.wasVoiceName("a1", estelle, null))
    }

    private fun newViewModel(
        aliasDao: VoiceAliasDao? = null,
        aliases: List<VoiceAlias> = emptyList(),
        /** What the primaries read, when it isn't [aliasDao]. */
        primariesDao: VoiceAliasDao? = null,
        settings: FakeSettings = FakeSettings(
            initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
            initialOnboarded = true,
        ),
        mappingDao: FakeAppAliasMappingDao = FakeAppAliasMappingDao(),
        deviceProbe: FakeDeviceProbe = FakeDeviceProbe(),
        player: RecordingPlayer = RecordingPlayer(),
        emptyVoiceCheck: EmptyVoiceCheck = EmptyVoiceCheck.NONE,
        engineFiles: EngineFilesSignal = EngineFilesSignal(),
        aliasNotices: AliasNotices = AliasNotices.NONE,
        /** #357's fresh alias for an engine left with none: none by default. */
        engineAliasUpkeep: EngineAliasUpkeep = EngineAliasUpkeep.NONE,
        savedState: SavedStateHandle = SavedStateHandle(),
    ): AliasViewModel {
        require(aliasDao == null || aliases.isEmpty()) {
            "Pass either aliasDao or aliases, not both"
        }
        val dao = aliasDao ?: FakeAliasDao(initial = aliases)
        val voiceDao = FakeDao(voices = PocketVoiceCatalog.voices)
        return AliasViewModel(
            aliasDao = dao,
            mappingDao = mappingDao,
            primaryAliases = fakePrimaryAliases(
                settings, primariesDao ?: dao, mappingDao, voiceDao, engineFiles, works = { emptyVoiceCheck.of(it) == null },
            ),
            voiceDao = voiceDao,
            settings = settings,
            installer = AliasFakeInstaller(),
            // No cloud providers configured — on-device voices resolve
            // entirely from EngineCatalog, which is what these tests use.
            voicePaths = VoicePathResolver { null },
            deviceProbe = deviceProbe,
            latencySource = VoiceLatencySource { flowOf(emptyMap()) },
            effectDao = FakeEffectDao(),
            synthesizer = player,
            emptyVoiceCheck = emptyVoiceCheck,
            engineAliasUpkeep = engineAliasUpkeep,
            engineFiles = engineFiles,
            aliasNotices = aliasNotices,
            savedState = savedState,
            // The test dispatcher, not the real IO: emptyVoices' and editorVoice's
            // sharing runs on it, so their stop timers can't fire after the test (#314).
            io = mainDispatcherRule.dispatcher,
        )
    }

    private fun alias(
        name: String,
        engine: String = PocketVoiceCatalog.ENGINE,
        voiceId: String = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        speed: Float = 1.0f,
        effectPreset: String = "NONE",
        createdAt: Long = 0L,
        phonemizationLanguage: String? = null,
        expressiveness: Float? = null,
        sentencePauseMs: Int = 0,
    ): VoiceAlias = VoiceAlias(
        name = name,
        // Stable, derived id: the fixtures are keyed by name for
        // readability, but the code under test must key on the id.
        id = "id-$name",
        engine = engine,
        voiceId = voiceId,
        speed = speed,
        effectPreset = effectPreset,
        createdAt = createdAt,
        phonemizationLanguage = phonemizationLanguage,
        expressiveness = expressiveness,
        sentencePauseMs = sentencePauseMs,
    )
}

/**
 * Test double for [EngineInstaller] — stubs out file I/O + HTTP so the VM's
 * init-time `verify()` probe over the catalog resolves without touching disk.
 * The alias-editor tests don't assert on the engine *picker* (they exercise
 * save/validation), so it reports a sensible installed set and is otherwise
 * inert. Mirrors VoicePickerViewModelTest's PickerFakeInstaller (private to
 * that file, hence the duplicate).
 */
/** A cloud voice row; [VoicePathResolver] recognises it from the id alone. */
private val CLOUD_VOICE = VoiceMeta(
    id = CloudApiVoiceCatalog.voiceId("venice", "tts-kokoro", "af_sky"),
    engine = CloudApiVoiceCatalog.ENGINE,
    displayName = "af_sky",
    languageCode = "en-US",
    sampleRate = 24_000,
    gender = null,
)

internal class AliasFakeInstaller(
    private val installedEngines: Set<String> = setOf(PocketVoiceCatalog.ENGINE),
) : EngineInstaller(
    filesDir = { java.io.File("/tmp/aliasvm-test-unused") },
    engineHandle = { /* no-op release */ },
    httpFetcher = { _ -> throw java.io.IOException("not used in this test") },
) {
    override suspend fun verify(engineName: String): InstallState =
        if (engineName in installedEngines) InstallState.Installed else InstallState.NotInstalled

    /** A complete English Pocket download when Pocket is installed. */
    override suspend fun pocketVoiceKeys(): Set<String> =
        if (PocketVoiceCatalog.ENGINE in installedEngines) {
            PocketVoiceCatalog.voices.mapTo(HashSet()) { it.id.substringAfter(':') }
        } else {
            emptySet()
        }
}
