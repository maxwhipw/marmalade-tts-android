package app.marmalade.tts.service

import android.content.Context
import android.util.Log
import app.marmalade.tts.audio.EffectBlock
import app.marmalade.tts.audio.EffectResolver
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.SentencePause
import app.marmalade.tts.data.PocketVoiceCatalog
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.VoiceSamples
import app.marmalade.tts.data.db.VoiceAlias
import app.marmalade.tts.data.canSpeakOnDisk
import app.marmalade.tts.data.liveVoiceId
import app.marmalade.tts.engine.EngineRegistry
import app.marmalade.tts.engine.GraceWarning
import app.marmalade.tts.lang.LanguageRoute
import app.marmalade.tts.lang.LanguageVoiceSelector
import app.marmalade.tts.lang.UtteranceLanguage
import app.marmalade.tts.lang.VoiceChoice
import app.marmalade.tts.playback.NoVoiceException
import app.marmalade.tts.playback.OneShotVoice
import app.marmalade.tts.playback.PreparedSegment
import app.marmalade.tts.playback.ResolveTarget
import app.marmalade.tts.playback.ResolvedVoice
import app.marmalade.tts.playback.SegmentPreparer
import app.marmalade.tts.playback.SessionResolver
import app.marmalade.tts.preprocessing.EmojiProsody
import app.marmalade.tts.preprocessing.EngineProfiles
import app.marmalade.tts.preprocessing.Preprocessor
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Turns what a session asked for into the voice the engine is given — once
 * per session, off the Narrator's loop (Room, DataStore and language
 * detection are I/O). The rules are the ones MarmaladeSynthService applied
 * per request before the Narrator:
 *
 *  - an article: its [VoiceChoice] (picked by the reader once per article)
 *    → the alias's voice, effect chain, phonemizer language and speed; an
 *    installed voice no alias uses is spoken dry at 1.0x with the engine's
 *    own language detection. An alias deleted mid-read falls back to the
 *    primary ([TtsRouter.resolveAlias]). The session speed replaces the
 *    alias's speed separately (the Narrator's live tempo), so the rest of the
 *    alias still applies;
 *  - a one-shot: an explicit voice as given (Speak screen, previews);
 *    otherwise the primary alias, or — shared text — the
 *    voice that speaks its language ([LanguageVoiceSelector]);
 *  - no alias at all: the caller's own extras ([OneShotVoice.Routed.fallback])
 *    or the default voice (English Pocket's Alba);
 *  - [VoiceChoice.None] (nothing can speak, #368): [NoVoiceException], which
 *    the Narrator reports as a missing engine.
 *
 * Unknown engines narrow to English Pocket ([EngineRegistry.knownEngineOrDefault]).
 */
@Singleton
class NarratorResolver internal constructor(
    /** Alias by id, else the primary (per-app routing never applies in-app). */
    private val aliasFor: suspend (aliasId: String?) -> VoiceAlias?,
    private val blocksFor: suspend (effectId: String?) -> List<EffectBlock>,
    /** The language-aware choice for shared text. */
    private val shareChoice: suspend (text: String) -> VoiceChoice,
    private val rulesFor: suspend (engine: String) -> Set<String>,
    /** The language of a whole text spoken in a voice ([ResolvedVoice.textLanguage]). */
    private val textLanguage: (text: String, voice: ResolvedVoice) -> String? = { _, _ -> null },
    /** A retired voice's replacement on this install, else the voice itself ([liveVoiceId], #171). */
    private val liveVoice: (voiceId: String) -> String = { it },
    /** Whether [voiceId]'s engine (and pack or Pocket voice files) is installed: a preview's sample plays only then (#204). */
    private val installed: (voiceId: String) -> Boolean = { true },
    /** The asset of [voiceId]'s audition sample saying [text], or null ([VoiceSamples.find], #204). */
    private val sampleFor: suspend (voiceId: String, text: String) -> String? = { _, _ -> null },
) : SessionResolver {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        router: TtsRouter,
        effects: EffectResolver,
        languageVoices: LanguageVoiceSelector,
        settings: SettingsRepository,
        route: LanguageRoute,
        engines: EngineRegistry,
        samples: VoiceSamples,
    ) : this(
        aliasFor = { id -> router.resolveAlias(id) },
        blocksFor = effects::blocksFor,
        shareChoice = { text -> languageVoices.select(text, subject = "share", logTag = SHARE_VOICE_TAG) },
        rulesFor = { engine -> settings.enabledRules(engine).first() },
        textLanguage = { text, voice ->
            route.utteranceLanguage(
                text.take(TEXT_SAMPLE_CHARS),
                route.priorFor(voice.engine, voice.phonemizationLanguage),
            )
        },
        liveVoice = { id -> liveVoiceId(id, context.filesDir) },
        installed = { id ->
            canSpeakOnDisk(context.filesDir, id) && engines.find(EngineRegistry.engineNameFor(id))?.isInstalled() == true
        },
        sampleFor = samples::find,
    )

    override suspend fun resolve(target: ResolveTarget): ResolvedVoice {
        val named = when (target) {
            is ResolveTarget.Article -> routed(target.choice, fallback = null)
            is ResolveTarget.OneShot -> when (val v = target.request.voice) {
                is OneShotVoice.Explicit -> explicit(v)
                is OneShotVoice.Routed -> routed(v.choice, v.fallback)
                is OneShotVoice.LanguageAware -> routed(shareChoice(target.request.text), v.fallback)
            }
        }
        // A voice its catalog retired (an alias start-up hasn't moved yet, a
        // caller naming it) speaks its replacement, on another engine for
        // Kokoro's (#171).
        val live = liveVoice(named.voiceId)
        val base = if (live == named.voiceId) named else named.copy(voiceId = live, engine = EngineRegistry.engineNameFor(live))
        val engine = EngineRegistry.knownEngineOrDefault(base.engine)
        if (engine != base.engine) Log.w(TAG, "Engine '${base.engine}' not supported — using $engine")
        val text = when (target) {
            is ResolveTarget.Article -> target.sampleText
            is ResolveTarget.OneShot -> target.request.text
        }
        // A preview's sample stands in for the engine only for the voice asked
        // for (not a retired one's replacement), and only where the engine
        // would speak: otherwise it renders live and a missing engine is
        // reported as before samples (#204).
        val preview = (target as? ResolveTarget.OneShot)?.request?.voice as? OneShotVoice.Explicit
        val sample = if (preview?.preview == true && live == named.voiceId && installed(live)) sampleFor(live, text) else null
        val resolved = base.copy(
            sample = sample,
            engine = engine,
            cloud = engine == CloudApiVoiceCatalog.ENGINE,
            rules = rulesFor(engine),
            sentencePauseMs = if (SentencePause.appliesTo(engine)) base.sentencePauseMs else 0,
        )
        return resolved.copy(textLanguage = textLanguage(text, resolved))
    }

    private suspend fun routed(choice: VoiceChoice, fallback: OneShotVoice.Explicit?): ResolvedVoice {
        if (choice is VoiceChoice.Installed) return installed(choice)
        // Nothing can speak (#368): fail as a missing engine, never try the default voice.
        if (choice == VoiceChoice.None) throw NoVoiceException()
        val alias = aliasFor((choice as? VoiceChoice.Alias)?.aliasId)
            ?: return explicit(fallback ?: DEFAULT_VOICE)
        return ResolvedVoice(
            engine = alias.engine,
            voiceId = alias.voiceId,
            effectBlocks = blocksFor(alias.effectId),
            phonemizationLanguage = alias.readingLanguage,
            aliasSpeed = alias.speed,
            cloud = false,
            rules = emptySet(),
            sentencePauseMs = alias.sentencePauseMs,
        )
    }

    companion object {
        private const val TAG = "NarratorResolver"

        /** Logcat tag for the share route's per-text voice decision. */
        private const val SHARE_VOICE_TAG = "ShareVoice"

        /** How much of a one-shot's text decides its language: the reader's article sample. */
        private const val TEXT_SAMPLE_CHARS = 2_000

        /** No alias and no caller extras: what the service always spoke then. */
        internal val DEFAULT_VOICE = OneShotVoice.Explicit(voiceId = PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)

        /** Exactly the voice named, with its own chain, language and speed. */
        internal fun explicit(v: OneShotVoice.Explicit) = ResolvedVoice(
            engine = v.engine ?: EngineRegistry.engineNameFor(v.voiceId),
            voiceId = v.voiceId,
            effectBlocks = v.effectBlocks,
            phonemizationLanguage = v.phonemizationLanguage,
            aliasSpeed = v.speed,
            cloud = false,
            rules = emptySet(),
            sentencePauseMs = v.sentencePauseMs,
        )

        /** An installed voice no alias uses: that voice, dry, at 1.0x, the engine's own language detection. */
        internal fun installed(choice: VoiceChoice.Installed) = ResolvedVoice(
            engine = choice.engine,
            voiceId = choice.voiceId,
            effectBlocks = emptyList(),
            phonemizationLanguage = null,
            aliasSpeed = 1f,
            cloud = false,
            rules = emptySet(),
        )
    }
}

/**
 * Per-segment text preparation, in the render job: the canonical order of
 * [app.marmalade.tts.audio.runSynthesisPipeline] — emotion from the raw text
 * (the emoji are the signal), then [Preprocessor.prepare]: the user's
 * preprocessing rules, the emoji strip and the script filter (#295). The phonemizer language is resolved per segment
 * ([UtteranceLanguage]), so a mixed-language page follows its paragraphs,
 * and a non-English segment on a VITS pack keeps only the
 * language-neutral rules ([EngineProfiles.forUtterance], #136, #138).
 */
@Singleton
class NarratorPreparer @Inject constructor(
    private val preprocessor: Preprocessor,
    private val languageRoute: LanguageRoute,
) : SegmentPreparer {

    override suspend fun prepare(text: String, voice: ResolvedVoice): PreparedSegment {
        val emotion = EmojiProsody.detect(text).emotion
        val language = UtteranceLanguage.resolve(
            route = languageRoute,
            engineName = voice.engine,
            voiceId = voice.voiceId,
            stored = voice.phonemizationLanguage,
            text = text,
            base = voice.textLanguage,
        )
        // A cloud voice's rules follow the text's language (review B M9); Siwis's the one she reads (review C M2).
        val rulesLanguage =
            if (voice.engine == CloudApiVoiceCatalog.ENGINE) voice.textLanguage
            else GraceWarning.rulesLanguage(languageRoute, voice.voiceId, text, language)
        val rules = EngineProfiles.forUtterance(voice.engine, voice.voiceId, voice.rules, rulesLanguage)
        // A segment the voice can't read at all is blank: silence, and the next one plays (#295).
        return PreparedSegment(preprocessor.prepare(text, rules, voice.engine, voice.voiceId).text, language, emotion)
    }
}
