package app.marmalade.tts.ui.screen

import androidx.lifecycle.SavedStateHandle
import app.marmalade.tts.R
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectChain
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.audio.SpeechPlayer
import app.marmalade.tts.audio.SynthesizerException
import app.marmalade.tts.data.BuiltinEffects
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.EmptyVoice
import app.marmalade.tts.data.EmptyVoiceCheck
import app.marmalade.tts.data.EngineAliasUpkeep
import app.marmalade.tts.data.KittenDirectVoiceCatalog
import app.marmalade.tts.data.KokoroDirectVoiceCatalog
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.ScreenReaderGrace
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.install.EngineFilesSignal
import app.marmalade.tts.util.MainDispatcherRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import app.marmalade.tts.data.VoicePathResolver

/**
 * State-transition coverage for [SpeakViewModel].
 *
 * Worth testing because the speak() path threads multiple async layers
 * (Synthesizer → engine → audio) and the mapping from a thrown exception
 * back to a typed UI state is the kind of glue that goes wrong silently.
 *
 * Uses hand-rolled fakes (see Fakes.kt) — no mockito/mockk in the project.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpeakViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun successPath_idleToSpeakingToIdle() = runTest {
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player)
        // Wait for the currentVoice flow to resolve so speak() doesn't bail.
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Hello world")
        vm.speak()

        // UnconfinedTestDispatcher means the suspend speak() ran to
        // completion before this assertion — we should be back at Idle.
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
        assertEquals(1, player.calls.size)
        val call = player.calls.single()
        assertEquals("Hello world", call.text)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, call.voiceId)
        // Default speed / effect when no alias has been applied.
        assertEquals(1.0f, call.speed, 0.0f)
        assertEquals(emptyList<EffectBlock>(), call.effectBlocks)
    }

    @Test
    fun blankTextIsIgnored() = runTest {
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("   \n\t ")
        vm.speak()

        assertEquals(PlaybackState.Idle, vm.playbackState.value)
        assertTrue("Blank input should not reach the player", player.calls.isEmpty())
    }

    @Test
    fun modelMissingMapsToModelMissingState() = runTest {
        val player = RecordingPlayer(behaviour = {
            Result.failure(SynthesizerException.ModelMissing)
        })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Test")
        vm.speak()

        assertEquals(PlaybackState.ModelMissing, vm.playbackState.value)
    }

    @Test
    fun otherFailureMapsToErrorStateWithMessage() = runTest {
        val player = RecordingPlayer(behaviour = {
            Result.failure(SynthesizerException.SynthesisFailed(RuntimeException("boom")))
        })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Test")
        vm.speak()

        val state = vm.playbackState.value
        assertTrue("Expected Error, got $state", state is PlaybackState.Error)
        assertEquals(R.string.speak_error_synthesis_failed, (state as PlaybackState.Error).messageRes)
    }

    @Test
    fun speak_passesEffectAndSpeedFromActiveAlias() = runTest {
        val alias = VoiceAlias(
            id = "id-" + "robocop",
            name = "robocop",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:ramone",
            speed = 1.25f,
            effectPreset = "TELEPHONE",
            createdAt = 0L,
            effectId = BuiltinEffects.TELEPHONE_ID,
        )
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, aliases = listOf(alias))
        vm.currentVoice.firstNonNull()

        vm.applyAlias("id-robocop")
        // The voice swap happens via SettingsRepository.setDefaultVoiceId,
        // so wait for currentVoice to reflect the new id before speaking.
        vm.currentVoice.filter { it?.id == "pocket-tts-en-v2026_04:ramone" }.first()

        vm.onTextChanged("Affirmative")
        vm.speak()

        val call = player.calls.single()
        assertEquals("pocket-tts-en-v2026_04:ramone", call.voiceId)
        assertEquals(1.25f, call.speed, 0.0f)
        assertEquals(EffectChain.TELEPHONE_BLOCKS, call.effectBlocks)
    }

    @Test
    fun speak_passesPhonemizationLanguageFromActiveAlias() = runTest {
        // alpha.10.L: F7 plumbing — alias.phonemizationLanguage must reach
        // the engine via the speak() call. Auto (null) and explicit values
        // both round-trip.
        val alias = VoiceAlias(
            id = "id-" + "narrator-jp",
            name = "narrator-jp",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:ramone",
            speed = 1.0f,
            effectPreset = "NONE",
            createdAt = 0L,
            phonemizationLanguage = "ja",
        )
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, aliases = listOf(alias))
        vm.currentVoice.firstNonNull()

        vm.applyAlias("id-narrator-jp")
        vm.currentVoice.filter { it?.id == "pocket-tts-en-v2026_04:ramone" }.first()

        vm.onTextChanged("Konnichiwa")
        vm.speak()

        val call = player.calls.single()
        assertEquals("ja", call.phonemizationLanguage)
    }

    @Test
    fun speak_aSavedAliasExpressivenessChangesNothing() = runTest {
        // #232: each Pocket voice has one locked temperature; the alias's old value isn't read.
        val alias = VoiceAlias(
            id = "id-steady",
            name = "steady",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:ramone",
            speed = 1.0f,
            effectPreset = "NONE",
            createdAt = 0L,
            expressiveness = 0.3f,
        )
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, aliases = listOf(alias))
        vm.currentVoice.firstNonNull()

        vm.applyAlias("id-steady")
        vm.currentVoice.filter { it?.id == "pocket-tts-en-v2026_04:ramone" }.first()
        vm.onTextChanged("Hello")
        vm.speak()
        assertEquals(
            Call("Hello", "pocket-tts-en-v2026_04:ramone", 1.0f, emptyList()),
            player.calls.single(),
        )
    }

    @Test
    fun speak_phonemizationLanguageDefaultsToNullWithoutAlias() = runTest {
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Hello")
        vm.speak()

        assertNull(
            "Without an active alias, language should be null = engine decides",
            player.calls.single().phonemizationLanguage,
        )
    }

    @Test
    fun editingActiveAlias_updatesCachedEffectSpeedAndLanguage() = runTest {
        // alpha.10.M: editing the alias currently active on the Speak screen
        // must reflect live in the cached StateFlows. Pre-fix the user had
        // to re-select another alias and come back to pick up edits.
        val original = VoiceAlias(
            id = "id-" + "narrator",
            name = "narrator",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:kathleen",
            speed = 1.0f,
            effectPreset = "NONE",
            createdAt = 0L,
            phonemizationLanguage = null,
        )
        val aliasDao = FakeAliasDao(initial = listOf(original))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.currentVoice.firstNonNull()

        vm.applyAlias("id-narrator")
        vm.activeAlias.filter { it == "id-narrator" }.first()
        // Sanity: cached state matches the original alias.
        assertEquals(1.0f, vm.currentSpeed.value, 0.0f)
        assertNull(vm.currentPhonemizationLanguage.value)

        // Simulate editing the alias from the Aliases screen — same name,
        // same voiceId (so the manual-voice-change clearer doesn't fire),
        // but speed/effect/language all changed.
        val edited = original.copy(
            speed = 0.75f,
            effectPreset = "CAVE",
            effectId = BuiltinEffects.CAVE_ID,
            phonemizationLanguage = "en-gb",
        )
        aliasDao.upsert(edited)

        // The combine observer in init{} should re-apply the new snapshot.
        // Wait on the speed StateFlow rather than tail-asserting — the
        // upsert→DAO flow→combine pipeline has multiple coroutine hops.
        vm.currentSpeed.filter { it == 0.75f }.first()

        assertEquals(0.75f, vm.currentSpeed.value, 0.0f)
        assertEquals("en-gb", vm.currentPhonemizationLanguage.value)
    }

    @Test
    fun editingInactiveAlias_doesNotTouchSpeakScreenState() = runTest {
        // Symmetric guard for alpha.10.M: editing a DIFFERENT alias from
        // the one currently selected must not bleed into the cached state.
        val active = VoiceAlias(
            id = "id-" + "narrator",
            name = "narrator",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:kathleen",
            speed = 1.0f,
            effectPreset = "NONE",
            createdAt = 0L,
        )
        val other = VoiceAlias(
            id = "id-" + "robocop",
            name = "robocop",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:ramone",
            speed = 2.0f,
            effectPreset = "TELEPHONE",
            createdAt = 0L,
        )
        val aliasDao = FakeAliasDao(initial = listOf(active, other))
        val vm = newViewModel(aliasDao = aliasDao)
        vm.currentVoice.firstNonNull()

        vm.applyAlias("id-narrator")
        vm.activeAlias.filter { it == "id-narrator" }.first()

        // Edit the OTHER alias.
        aliasDao.upsert(other.copy(speed = 0.5f, effectPreset = "TELEPHONE", effectId = BuiltinEffects.TELEPHONE_ID))

        // Cached state of the active alias must remain untouched.
        // Drain pending coroutines by reading aliases once.
        vm.aliases.first { it.size == 2 }
        assertEquals(1.0f, vm.currentSpeed.value, 0.0f)
    }

    @Test
    fun applyAlias_thenManualVoiceChange_clearsEffect() = runTest {
        val alias = VoiceAlias(
            id = "id-" + "echo",
            name = "echo",
            engine = PocketVoiceCatalog.ENGINE,
            voiceId = "pocket-tts-en-v2026_04:ramone",
            speed = 0.9f,
            effectPreset = "CAVE",
            createdAt = 0L,
            effectId = BuiltinEffects.CAVE_ID,
        )
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, settings = settings, aliases = listOf(alias))
        vm.currentVoice.firstNonNull()

        vm.applyAlias("id-echo")
        // Wait for the alias to fully apply before changing voice manually.
        vm.activeAlias.filter { it == "id-echo" }.first()
        assertEquals(0.9f, vm.currentSpeed.value, 0.0f)

        // Simulate the user picking a different voice in the picker.
        settings.setDefaultVoiceId("pocket-tts-en-v2026_04:kathleen")
        vm.currentVoice.filter { it?.id == "pocket-tts-en-v2026_04:kathleen" }.first()

        // Manual voice pick should drop the alias and reset effect + speed.
        assertEquals(null, vm.activeAlias.value)
        assertEquals(1.0f, vm.currentSpeed.value, 0.0f)
    }

    @Test
    fun currentVoice_emitsOnceVoicesArrive() = runTest {
        // Pin Blocker #2: the seed race. Before the fix, currentVoice
        // resolved findById once on first defaultVoiceId emission and got
        // null (DB empty), then never re-resolved when the seed completed.
        // After the fix, combine(defaultVoiceId, voiceDao.getAll()) re-emits
        // when the catalog flow emits the seeded voices.
        val voicesFlow = MutableStateFlow<List<VoiceMeta>>(emptyList())
        val dao = MutableVoiceDao(voicesFlow)
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        val vm = SpeakViewModel(
            synthesizer = player,
            settings = settings,
            voiceDao = dao,
            aliasDao = FakeAliasDao(),
            primaryAliases = fakePrimaryAliases(settings, FakeAliasDao()),
            effectResolver = FakeEffectResolver(),
            // No cloud providers configured — every test voice is on-device.
            voicePaths = VoicePathResolver { null },
            emptyVoiceCheck = EmptyVoiceCheck.NONE,
            engineAliasUpkeep = EngineAliasUpkeep.NONE,
            engineFiles = EngineFilesSignal(),
            handPicked = HandPickedVoice(),
            savedState = SavedStateHandle(),
            io = mainDispatcherRule.dispatcher,
        )

        // Subscribe to keep WhileSubscribed hot. Initially voices is empty,
        // so currentVoice resolves to null.
        val initial = vm.currentVoice.first()
        assertNull("Expected null while catalog empty", initial)

        // Simulate the seed landing — catalog flips to non-empty.
        voicesFlow.value = PocketVoiceCatalog.voices

        // currentVoice should now resolve to the default voice's row.
        val resolved = vm.currentVoice.filter { it != null }.first()
        assertNotNull(resolved)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, resolved!!.id)
    }

    @Test
    fun onTextChanged_resetsStickyModelMissing() = runTest {
        // Pin Major #1: typing after a ModelMissing failure must reset the
        // Speak button (the UI's `enabled` predicate gates on !isModelMissing).
        val player = RecordingPlayer(behaviour = {
            Result.failure(SynthesizerException.ModelMissing)
        })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Test")
        vm.speak()
        assertEquals(PlaybackState.ModelMissing, vm.playbackState.value)

        // Typing again should unstick the state.
        vm.onTextChanged("Test more")
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
    }

    @Test
    fun onTextChanged_resetsStickyError() = runTest {
        val player = RecordingPlayer(behaviour = {
            Result.failure(SynthesizerException.SynthesisFailed(RuntimeException("boom")))
        })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Test")
        vm.speak()
        assertTrue(vm.playbackState.value is PlaybackState.Error)

        vm.onTextChanged("Test more")
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
    }

    @Test
    fun cancelReturnsToIdle() = runTest {
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.cancel()
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
        assertEquals("cancel should reach the player", 1, player.cancelCount)
    }

    @Test
    fun externalCancellation_doesNotStickOnSpeaking() = runTest {
        // Regression: Synthesizer.cancel() invoked by another screen's
        // ViewModel used to surface as a CancellationException out of
        // synthesizer.speak, silently killing the speak coroutine before
        // its terminal state write — the button stayed on "Speaking…"
        // forever. The finally backstop must return the state to Idle.
        val player = RecordingPlayer(behaviour = {
            throw CancellationException("cancelled by another screen")
        })
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Test")
        vm.speak()
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
    }

    @Test
    fun coldEngine_speakGoesLoadingThenSpeakingThenIdle() = runTest {
        // The honest-status change: tapping Speak on an engine that isn't
        // resident must say "Loading <engine>…" for as long as the model
        // load takes, not "Speaking…" while nothing is being spoken.
        lateinit var vm: SpeakViewModel
        var stateDuringSpeak: PlaybackState? = null
        val player = RecordingPlayer(behaviour = {
            stateDuringSpeak = vm.playbackState.value
            Result.success(Unit)
        })
        player.warm = false
        vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        val gate = CompletableDeferred<Unit>()
        player.preloadGate = gate
        vm.onTextChanged("Hello world")
        vm.speak()

        val loading = vm.playbackState.value
        assertTrue("Expected Loading, got $loading", loading is PlaybackState.Loading)
        assertEquals(
            "Pocket TTS English",
            (loading as PlaybackState.Loading).engineDisplayName,
        )
        assertTrue("Player must not be asked to speak mid-load", player.calls.isEmpty())

        // Model finishes loading → straight into Speaking, then Idle.
        gate.complete(Unit)
        assertEquals(PlaybackState.Speaking, stateDuringSpeak)
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
        assertEquals(1, player.calls.size)
    }

    @Test
    fun warmEngine_neverShowsLoading() = runTest {
        // A resident engine has nothing to wait for, so the Loading state
        // must not flash on its way to Speaking.
        lateinit var vm: SpeakViewModel
        var stateDuringSpeak: PlaybackState? = null
        val player = RecordingPlayer(behaviour = {
            stateDuringSpeak = vm.playbackState.value
            Result.success(Unit)
        })
        vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()
        val preloadsBeforeSpeak = player.preloadCalls.size

        vm.onTextChanged("Hello world")
        vm.speak()

        assertEquals(PlaybackState.Speaking, stateDuringSpeak)
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
        assertEquals(
            "A warm speak must not re-preload",
            preloadsBeforeSpeak,
            player.preloadCalls.size,
        )
    }

    @Test
    fun cancelDuringLoading_returnsToIdleAndOrphansTheLoad() = runTest {
        // Stop during a slow cold load must land on Idle and stay there:
        // the abandoned preload's continuation is generation-guarded, so
        // it can neither resurrect Speaking nor start a late synthesis.
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        player.warm = false
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        val gate = CompletableDeferred<Unit>()
        player.preloadGate = gate
        vm.onTextChanged("Hello world")
        vm.speak()
        assertTrue(vm.playbackState.value is PlaybackState.Loading)

        vm.cancel()
        assertEquals(PlaybackState.Idle, vm.playbackState.value)

        // The load lands after the user gave up.
        gate.complete(Unit)
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
        assertTrue("Superseded load must not synthesise", player.calls.isEmpty())
    }

    @Test
    fun coldEngine_missingModelStillMapsToModelMissing() = runTest {
        // preload returning false (engine not installed) deliberately
        // falls through to speak(), which is the single place the
        // ModelMissing verdict is produced.
        val player = RecordingPlayer(behaviour = {
            Result.failure(SynthesizerException.ModelMissing)
        })
        player.warm = false
        player.preloadResult = false
        val vm = newViewModel(player = player)
        vm.currentVoice.firstNonNull()

        vm.onTextChanged("Test")
        vm.speak()

        assertEquals(PlaybackState.ModelMissing, vm.playbackState.value)
    }

    @Test
    fun personas_graceVoicesShowTheir134Names() = runTest {
        // #278: the Speak voice row and its alias sheet showed a grace user's
        // kept voices as "kokoro-direct-v1_0 · Ff_siwis" (TalkBack read it).
        fun alias(id: String, engine: String, voiceId: String) =
            VoiceAlias(id = id, name = id, engine = engine, voiceId = voiceId, speed = 1.0f, effectPreset = "NONE", createdAt = 0L)
        val vm = newViewModel(
            aliases = listOf(
                alias("Heart", KokoroDirectVoiceCatalog.ENGINE, ScreenReaderGrace.SIWIS),
                alias("Reader", KittenDirectVoiceCatalog.ENGINE, KittenDirectVoiceCatalog.voiceId("Rosie")),
            ),
        )
        val personas = vm.personas.first { it.size == 2 }
        assertEquals(
            mapOf("Heart" to "Kokoro · Siwis", "Reader" to "Kitten TTS Nano · Rosie"),
            personas.associate { it.name to it.subtitle },
        )
    }

    // -- an alias with no voice (#346 q14) --------------------------------------

    private fun pocketAlias(name: String, voice: String) = VoiceAlias(
        id = "id-$name",
        name = name,
        engine = PocketVoiceCatalog.ENGINE,
        voiceId = "pocket-tts-en-v2026_04:$voice",
        speed = 1.0f,
        effectPreset = "NONE",
        createdAt = 0L,
    )

    @Test
    fun personas_anAliasWithNoVoiceIsMarked() = runTest {
        val gone = pocketAlias("gone", "nobody")
        val vm = newViewModel(aliases = listOf(pocketAlias("adam", "kathleen"), gone), noVoice = { setOf(gone.voiceId) })

        val personas = vm.personas.first { rows -> rows.size == 2 && rows.any { !it.hasVoice } }

        assertEquals(mapOf("adam" to true, "gone" to false), personas.associate { it.name to it.hasVoice })
    }

    @Test
    fun activeAliasLosingItsVoice_handsOverToTheMainAlias() = runTest {
        val adam = pocketAlias("adam", "kathleen")
        val fr = pocketAlias("fr", "ramone")
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        settings.setOldPrimary(adam.id)
        var noVoice = emptySet<String>()
        val vm = newViewModel(settings = settings, aliases = listOf(adam, fr), noVoice = { noVoice })
        vm.personas.first { it.size == 2 }
        vm.applyAlias(fr.id)
        vm.activeAlias.first { it == fr.id }

        // Its engine deleted on the Engines tab, then back to Speak.
        noVoice = setOf(fr.voiceId)
        vm.onScreenEntered()

        vm.activeAlias.first { it == adam.id }
        vm.currentVoice.first { it?.id == adam.voiceId }
    }

    @Test
    fun activeAliasLosingItsVoice_withNoneToTakeOver_isDropped() = runTest {
        val only = pocketAlias("only", "ramone").copy(speed = 1.5f)
        var noVoice = emptySet<String>()
        val vm = newViewModel(aliases = listOf(only), noVoice = { noVoice })
        vm.personas.first { it.size == 1 }
        vm.applyAlias(only.id)
        vm.activeAlias.first { it == only.id }

        noVoice = setOf(only.voiceId)
        vm.onScreenEntered()

        vm.activeAlias.first { it == null }
        assertEquals("the alias's speed goes with it", 1.0f, vm.currentSpeed.value, 0.0f)
    }

    /** Seen on the 6a: an English phone opened Speak on English's voiceless primary, though Japanese's could speak. */
    @Test
    fun aMainAliasWithNoVoice_givesWayToAPrimaryThatSpeaks() = runTest {
        val alba = pocketAlias("alba", "alba")
        val german = VoiceAlias(
            id = "id-german",
            name = "german",
            engine = PocketLanguages.GERMAN.engine,
            voiceId = PocketLanguages.GERMAN.engine + ":" + PocketLanguages.GERMAN.voiceKeys.first(),
            speed = 1.0f,
            effectPreset = "NONE",
            createdAt = 1L,
        )
        val vm = newViewModel(aliases = listOf(alba, german), noVoice = { setOf(alba.voiceId) })

        vm.activeAlias.first { it == german.id }
    }

    // -- nothing that can speak (#364) ------------------------------------------

    /** Seen on the 6a: no alias and no engine, and the row still named "Alba · Pocket TTS". */
    @Test
    fun noAliasAndAVoiceThatCantSpeak_rowSaysNoVoice() = runTest {
        val alba = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID
        val vm = newViewModel(noVoice = { setOf(alba) })

        val persona = vm.currentPersona.first { it != null && !it.hasVoice }!!

        assertEquals("the stored voice is still what it would try", alba, vm.currentVoice.value?.id)
        assertTrue(!persona.hasVoice)
    }

    @Test
    fun noAliasAndAVoiceThatCanSpeak_rowNamesIt() = runTest {
        val vm = newViewModel()

        val persona = vm.currentPersona.first { it != null }!!

        assertTrue(persona.hasVoice)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, persona.id)
    }

    @Test
    fun voicelessAliasDroppedWithNoneToTakeOver_rowSaysNoVoice() = runTest {
        val only = pocketAlias("only", "ramone")
        var noVoice = emptySet<String>()
        val vm = newViewModel(aliases = listOf(only), noVoice = { noVoice })
        vm.personas.first { it.size == 1 }
        vm.applyAlias(only.id)
        vm.currentPersona.first { it?.id == only.id && it.hasVoice }

        // Its engine uninstalled on the Engines tab, then back to Speak.
        noVoice = setOf(only.voiceId)
        vm.onScreenEntered()

        vm.activeAlias.first { it == null }
        vm.currentPersona.first { it != null && !it.hasVoice }
    }

    @Test
    fun speak_withNothingThatCanSpeak_doesNothing() = runTest {
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, noVoice = { setOf(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID) })
        vm.currentPersona.first { it != null && !it.hasVoice }

        vm.onTextChanged("Hello")
        vm.speak()

        assertTrue("nothing reaches the player", player.calls.isEmpty())
        assertEquals(PlaybackState.Idle, vm.playbackState.value)
    }

    @Test
    fun aHandPickedVoiceThatCantSpeak_givesWayToAPrimaryThatSpeaks() = runTest {
        val adam = pocketAlias("adam", "kathleen")
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        settings.setOldPrimary(adam.id)
        var noVoice = emptySet<String>()
        val vm = newViewModel(settings = settings, aliases = listOf(adam), noVoice = { noVoice })
        vm.activeAlias.first { it == adam.id }
        // A voice hand-picked in the picker...
        settings.setDefaultVoiceId("pocket-tts-en-v2026_04:ramone")
        vm.activeAlias.first { it == null }
        vm.currentPersona.first { it?.id == "pocket-tts-en-v2026_04:ramone" }
        // ...whose engine then goes.
        noVoice = setOf("pocket-tts-en-v2026_04:ramone")
        vm.onScreenEntered()

        vm.activeAlias.first { it == adam.id }
        vm.currentPersona.first { it?.id == adam.id && it.hasVoice }
    }

    /** Seen on the 6a: a cloud alias saved with Speak open sat in the sheet while the row said "No voice". */
    @Test
    fun noPrimaryButAnAliasThatSpeaks_rowTakesIt() = runTest {
        val cloudy = VoiceAlias(
            id = "id-cloudy",
            name = "Cloudy",
            engine = CloudApiVoiceCatalog.ENGINE,
            voiceId = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova"),
            speed = 1.0f,
            effectPreset = "NONE",
            createdAt = 0L,
        )
        val vm = newViewModel(aliases = listOf(cloudy), noVoice = { setOf(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID) })

        vm.activeAlias.first { it == cloudy.id }
        vm.currentPersona.first { it?.id == cloudy.id && it.hasVoice }
    }

    // -- the active alias, its effect or its row changes elsewhere (#437, #438) --

    /** #437: an effect edited or deleted on the Effects tab changes no alias row, so nothing told Speak. */
    @Test
    fun anEffectEditedOrDeletedElsewhere_isHeardOnTheNextSpeak() = runTest {
        val radio = pocketAlias("radio", "ramone").copy(effectId = "custom:radio")
        var stored: List<EffectBlock> = EffectChain.CAVE_BLOCKS
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(
            player = player,
            aliases = listOf(radio),
            effectResolver = object : EffectResolver {
                override suspend fun blocksFor(effectId: String?) = if (effectId == radio.effectId) stored else emptyList()
            },
        )
        vm.activeAlias.first { it == radio.id }
        vm.currentVoice.first { it?.id == radio.voiceId }
        vm.onTextChanged("Hello")
        vm.speak()

        stored = EffectChain.TELEPHONE_BLOCKS
        vm.speak()
        stored = emptyList()
        vm.speak()

        assertEquals(
            listOf(EffectChain.CAVE_BLOCKS, EffectChain.TELEPHONE_BLOCKS, emptyList()),
            player.calls.map { it.effectBlocks },
        )
    }

    /** #438: the row named the plain voice, but it still spoke at the deleted alias's speed. */
    @Test
    fun deletingTheActiveAlias_handsOverToTheOpeningAlias() = runTest {
        val adam = pocketAlias("adam", "kathleen")
        val cave = pocketAlias("cave", "ramone").copy(speed = 1.5f, effectId = BuiltinEffects.CAVE_ID, sentencePauseMs = 300)
        val settings = FakeSettings(initialId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        settings.setOldPrimary(adam.id)
        val aliasDao = FakeAliasDao(initial = listOf(adam, cave))
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, settings = settings, aliasDao = aliasDao)
        vm.personas.first { it.size == 2 }
        vm.applyAlias(cave.id)
        vm.activeAlias.first { it == cave.id }

        aliasDao.delete(cave.id)

        assertEquals(adam.id, vm.activeAlias.value)
        vm.currentVoice.first { it?.id == adam.voiceId }
        vm.onTextChanged("Hello")
        vm.speak()
        assertEquals(Call("Hello", adam.voiceId, 1.0f, emptyList()), player.calls.single())
    }

    /** #438, #357: an engine's last alias is replaced by a fresh one, which Speak takes, not a cloud alias. */
    @Test
    fun deletingAnEnginesLastAlias_takesTheFreshOne_neverACloudOne() = runTest {
        val only = pocketAlias("only", "ramone").copy(speed = 1.5f, effectId = BuiltinEffects.CAVE_ID)
        val nova = VoiceAlias(
            id = "id-nova", name = "Nova", engine = CloudApiVoiceCatalog.ENGINE,
            voiceId = CloudApiVoiceCatalog.voiceId("openai", "tts-1", "nova"),
            speed = 1.0f, effectPreset = "NONE", createdAt = 1L,
        )
        val fresh = pocketAlias("alba", "alba").copy(createdAt = 2L)
        val aliasDao = FakeAliasDao(initial = listOf(only, nova))
        val vm = newViewModel(
            aliasDao = aliasDao,
            upkeep = object : EngineAliasUpkeep by EngineAliasUpkeep.NONE {
                override suspend fun ensure() = aliasDao.upsert(fresh)
            },
        )
        vm.activeAlias.first { it == only.id }

        aliasDao.delete(only.id)

        assertEquals(fresh.id, vm.activeAlias.value)
        vm.currentVoice.first { it?.id == fresh.voiceId }
    }

    /** #438: no alias left to take over: the voice stands in, without the deleted alias's settings. */
    @Test
    fun deletingTheOnlyAlias_dropsItsSettings() = runTest {
        val only = pocketAlias("only", "ramone").copy(speed = 1.5f, effectId = BuiltinEffects.CAVE_ID)
        val aliasDao = FakeAliasDao(initial = listOf(only))
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val vm = newViewModel(player = player, aliasDao = aliasDao)
        vm.activeAlias.first { it == only.id }

        aliasDao.delete(only.id)

        assertNull(vm.activeAlias.value)
        vm.currentVoice.first { it?.id == only.voiceId }
        vm.onTextChanged("Hello")
        vm.speak()
        assertEquals(Call("Hello", only.voiceId, 1.0f, emptyList()), player.calls.single())
    }

    /** #438: at launch the list is empty until the database answers; that isn't a deleted alias. */
    @Test
    fun anAliasListThatHasntLoaded_dropsNothing() = runTest {
        val cave = pocketAlias("cave", "ramone").copy(speed = 1.5f)
        val rows = FakeAliasDao(initial = listOf(cave))
        val answer = CompletableDeferred<Unit>()
        val slow = object : VoiceAliasDao by rows {
            private var asked = 0
            // Speak's own list waits; the start-up lookups (primaries) don't.
            override fun getAll(): Flow<List<VoiceAlias>> =
                if (asked++ == 0) flow { answer.await(); emitAll(rows.getAll()) } else rows.getAll()
        }
        val vm = newViewModel(slowAliasDao = slow)

        vm.activeAlias.first { it == cave.id }
        assertEquals(1.5f, vm.currentSpeed.value, 0.0f)
        answer.complete(Unit)
        vm.personas.first { it.size == 1 }
        assertEquals(cave.id, vm.activeAlias.value)
    }

    /** #449 8-3: the alias's own voice, picked by hand: the stored voice doesn't change, the choice does. */
    @Test
    fun pickingTheAliasesOwnVoice_dropsTheAlias() = runTest {
        val cave = pocketAlias("cave", "ramone").copy(speed = 1.5f, effectId = BuiltinEffects.CAVE_ID)
        val player = RecordingPlayer(behaviour = { Result.success(Unit) })
        val handPicked = HandPickedVoice()
        val vm = newViewModel(player = player, aliases = listOf(cave), handPicked = handPicked)
        vm.activeAlias.first { it == cave.id }
        vm.currentVoice.first { it?.id == cave.voiceId }

        handPicked.picked()

        assertNull(vm.activeAlias.value)
        vm.onTextChanged("Hello")
        vm.speak()
        assertEquals(Call("Hello", cave.voiceId, 1.0f, emptyList()), player.calls.single())
    }

    /** #449 8-11: Android closed the app in the background; the same screen comes back with its text. */
    @Test
    fun typedText_isBackAfterTheAppWasClosedInTheBackground() = runTest {
        val saved = SavedStateHandle()
        newViewModel(savedState = saved).onTextChanged("A long letter")

        assertEquals("A long letter", newViewModel(savedState = saved).text.value)

        val huge = "x".repeat(SpeakViewModel.MAX_SAVED_TEXT * 3)
        val vm = newViewModel(savedState = saved)
        vm.onTextChanged(huge)
        assertEquals(huge, vm.text.value)
        assertEquals(SpeakViewModel.MAX_SAVED_TEXT, newViewModel(savedState = saved).text.value.length)
    }

    // -- helpers ---------------------------------------------------------------


    private fun newViewModel(
        player: SpeechPlayer = RecordingPlayer(behaviour = { Result.success(Unit) }),
        defaultVoiceId: String = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID,
        settings: FakeSettings = FakeSettings(initialId = defaultVoiceId),
        aliases: List<VoiceAlias> = emptyList(),
        aliasDao: FakeAliasDao? = null,
        slowAliasDao: VoiceAliasDao? = null,
        /** Voice ids that can't speak (the empty check), read at each check. */
        noVoice: () -> Set<String> = { emptySet() },
        effectResolver: EffectResolver = FakeEffectResolver(),
        upkeep: EngineAliasUpkeep = EngineAliasUpkeep.NONE,
        handPicked: HandPickedVoice = HandPickedVoice(),
        savedState: SavedStateHandle = SavedStateHandle(),
    ): SpeakViewModel {
        require(aliasDao == null || aliases.isEmpty()) {
            "Pass either aliasDao or aliases, not both"
        }
        val dao = FakeDao(voices = PocketVoiceCatalog.voices)
        val resolvedAliasDao = slowAliasDao ?: aliasDao ?: FakeAliasDao(initial = aliases)
        return SpeakViewModel(
            synthesizer = player,
            settings = settings,
            voiceDao = dao,
            aliasDao = resolvedAliasDao,
            primaryAliases = fakePrimaryAliases(settings, resolvedAliasDao, works = { it !in noVoice() }),
            effectResolver = effectResolver,
            // No cloud providers configured — every test voice is on-device.
            voicePaths = VoicePathResolver { null },
            emptyVoiceCheck = { voiceId -> EmptyVoice.NoVoice.takeIf { voiceId in noVoice() } },
            engineAliasUpkeep = upkeep,
            engineFiles = EngineFilesSignal(),
            handPicked = handPicked,
            savedState = savedState,
            io = mainDispatcherRule.dispatcher,
        )
    }

    private suspend fun <T> Flow<T?>.firstNonNull(): T =
        this.filter { it != null }.first()!!

    /**
     * VoiceMetaDao backed by a mutable `Flow<List<VoiceMeta>>`. Used by the
     * seed-race regression test to simulate the catalog being empty until
     * the application-scoped seed coroutine writes to it.
     */
    private class MutableVoiceDao(
        private val voices: MutableStateFlow<List<VoiceMeta>>,
    ) : VoiceMetaDao {
        override fun getAll(): Flow<List<VoiceMeta>> = voices
        override fun getByEngine(engine: String): Flow<List<VoiceMeta>> =
            kotlinx.coroutines.flow.flowOf(voices.value.filter { it.engine == engine })
        override suspend fun findById(id: String): VoiceMeta? =
            voices.value.firstOrNull { it.id == id }
        override suspend fun count(): Int = voices.value.size
        override suspend fun upsert(voice: VoiceMeta) {
            voices.value = voices.value.filterNot { it.id == voice.id } + voice
        }
        override suspend fun upsertAll(rows: List<VoiceMeta>) {
            val ids = rows.map { it.id }.toSet()
            voices.value = voices.value.filterNot { it.id in ids } + rows
        }
        override suspend fun deleteByEngine(engine: String) {
            voices.value = voices.value.filterNot { it.engine == engine }
        }
        override suspend fun deleteById(id: String) {
            voices.value = voices.value.filterNot { it.id == id }
        }
    }
}
