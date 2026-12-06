package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.data.db.VoiceMetaDao
import app.marmalade.tts.engine.pocket.PocketVoiceFiles
import java.io.File
import kotlinx.coroutines.flow.first

/**
 * [voiceId] (`engine:key`) moved onto its engine's replacement in [retired]
 * (retired engine → replacement, same voice keys), or null when its engine
 * isn't retired.
 */
internal fun retiredVoiceReplacement(voiceId: String, retired: Map<String, String>): String? {
    val engine = voiceId.substringBefore(':', missingDelimiterValue = "")
    val target = retired[engine] ?: return null
    return target + voiceId.substring(engine.length)
}

/**
 * Move everything that points at a retired engine onto its replacement
 * (issue #13 "E": the debug build's `kokoro-stream-dev` became
 * KokoroDirect's own render, and a test phone's primary alias and default
 * voice pointed at it; Kitten Mini onto Kitten's same eight voices, which
 * [RetiredKitten] then moves on). Aliases move with
 * [VoiceAliasDao.repointEngine] and keep their ids, so the primary alias,
 * per-app routes and fallback pointers follow them; the default voice moves
 * the same way; the retired engine's voice rows go, so nothing offers a
 * voice no engine can speak. Idempotent (a second run finds nothing to
 * move) and a no-op for an empty [retired].
 */
internal suspend fun migrateRetiredEngines(
    retired: Map<String, String>,
    aliases: VoiceAliasDao,
    voices: VoiceMetaDao,
    settings: SettingsRepository,
) {
    if (retired.isEmpty()) return
    for ((engine, replacement) in retired) aliases.repointEngine(engine, replacement)
    retiredVoiceReplacement(settings.defaultVoiceId.first(), retired)?.let { settings.setDefaultVoiceId(it) }
    for (engine in retired.keys) voices.deleteByEngine(engine)
}

/**
 * Where a retired voice goes: [target], the voice chosen for it, or, when
 * this install can't speak that, the first of [fallbacks] it can (#171).
 * When nothing in the chain can speak, the target stands until its download
 * (the 2.0.0 upgrade flow's setup, #268; after a later update the
 * voices-changed card, #170, names it, and the Engines tab has it, #270).
 * There is no last resort
 * any more: Kitten was the one engine every install was expected to have,
 * and it is gone (#235), so an install with no engine has no voice until
 * the user downloads one, and the system voice speaks meanwhile.
 */
data class Retirement(val target: String, val fallbacks: List<String> = emptyList()) {
    /** The voice to use on an install where [canSpeak] tells which voices have their files. */
    fun resolve(canSpeak: (voiceId: String) -> Boolean): String =
        (listOf(target) + fallbacks).firstOrNull(canSpeak) ?: target
}

/**
 * Where a retired voice of [gender] goes on the Pocket [engine] of its
 * language (Max, 2026-11-27, #269: no per-voice replacement table): the
 * engine's default for that gender, the first of
 * [PocketLanguages.fallbackKeysFor] (English: women Kathleen, men Alba;
 * another language its first native of the gender, else its default, never a
 * man's voice for a woman while it has a woman, #198). No fallbacks: since
 * #241 a download speaks every voice its engine offers or (before v35) none,
 * so another voice of the same engine never speaks where the target can't.
 * An install that can't speak it keeps the target until that download
 * ([Retirement]).
 */
internal fun genderRetirement(engine: String, gender: String?): Retirement =
    Retirement("$engine:${PocketLanguages.fallbackKeysFor(engine, gender).first()}")

/**
 * A Pocket retirement on [target]'s engine: that engine's default voice is
 * the fallback (#160: a v21 English Pocket has only Alba and Javert and
 * speaks a missing voice as Alba, #44, so the alias, the moves record and the
 * sound agree), but a woman's never a man's (#198,
 * [PocketLanguages.fallbackKeysFor]): a VCTK woman whose install can't speak
 * Kathleen takes the next English woman, and with none waits on Kathleen.
 */
internal fun pocketRetirement(target: String): Retirement {
    val engine = target.substringBefore(':')
    val gender = SharedVoices.byKey(target.substringAfter(':'))?.gender
    return Retirement(target, PocketLanguages.fallbackKeysFor(engine, gender).map { "$engine:$it" } - target)
}

/**
 * Every catalog's retired voices (retired id → [Retirement]): what
 * [migrateRetiredVoices] applies at start, what system TTS and the in-app
 * resolver speak a voice id naming a retired voice with ([liveVoiceId]).
 * Kokoro's and Kitten's go to other engines (#171, #209, #235: both are
 * gone, their ids stay here), and so do the VITS packs that left; the rest
 * stay on their own, the shared voices that left the library (#175) and
 * those an engine stopped offering under the own-language rule (#259)
 * included.
 *
 * A retirement onto a hidden language's voice ([HiddenLanguages], #264:
 * Kokoro's Hindi and Mandarin voices onto Rasa and Chaowen) stays here, so
 * the old voice is never advertised and [liveVoiceId] still maps it onto its
 * target, whose engine isn't installed: it fails as not installed, like any
 * voice whose engine is missing. Start-up just doesn't move anything onto it
 * ([movableRetirements]).
 */
internal val allRetirements: Map<String, Retirement> =
    (
        PocketVoiceCatalog.retiredVoices + SmallPocket.retiredVoices +
            PocketLanguages.all.fold(emptyMap<String, String>()) { acc, language -> acc + language.retiredVoices } +
            SharedVoices.ownLanguageRetirements + SharedVoices.retiredVoices
        ).mapValues { (_, to) -> pocketRetirement(to) } +
        VitsVoiceCatalog.retiredVoices.mapValues { (_, to) -> Retirement(to) } +
        RetiredKokoro.retirements +
        RetiredKitten.retirements

/**
 * The [allRetirements] start-up applies ([migrateRetiredVoices]): all but those
 * onto a hidden language's voice ([HiddenLanguages], #264), so nothing moves
 * onto a voice no list offers and the voices-changed card never names one. A
 * 1.3.x alias on a Kokoro Hindi or Mandarin voice keeps that voice, which
 * speaks nowhere (not installed); the next start after its language returns
 * moves it, card and all.
 */
internal val movableRetirements: Map<String, Retirement> =
    allRetirements.filterValues { !HiddenLanguages.hidesVoice(it.target) }

/**
 * Delete the Pocket voice rows their engine no longer offers (#175: a voice
 * that left the library, say a donor withdrew; one that never had a
 * retirement). The reseed only upserts, so
 * without this a dropped voice stayed listed, without a credit, and a phone
 * whose download still has its embedding kept speaking it. [retired] ids
 * stay: [migrateRetiredVoices] deletes them once their aliases have moved.
 * Runs with the reseed.
 */
internal suspend fun pruneWithdrawnPocketVoices(voices: VoiceMetaDao, retired: Set<String> = allRetirements.keys) {
    for (engine in SharedVoices.engines + SmallPocket.ENGINE) {
        val offered = PocketVoiceFiles.offeredKeys(engine)
        voices.getByEngine(engine).first()
            .filter { row -> row.id.substringAfter(':') !in offered && row.id !in retired }
            .forEach { voices.deleteById(it.id) }
    }
}

/** Each retired voice's [Retirement.target], whatever the install: the voices chosen for them. */
internal val allRetiredVoices: Map<String, String> = allRetirements.mapValues { it.value.target }

/** [allRetiredVoices] of [movableRetirements]: the intended voices start-up records. */
internal val movableRetiredVoices: Map<String, String> = movableRetirements.mapValues { it.value.target }

/** [retirements] resolved for an install where [canSpeak] tells which voices have their files. */
internal fun resolveRetirements(
    retirements: Map<String, Retirement>,
    canSpeak: (voiceId: String) -> Boolean,
): Map<String, String> = retirements.mapValues { it.value.resolve(canSpeak) }

/**
 * Whether the install under [filesDir] has [voiceId]'s files: its engine's
 * directory, a Pocket voice's shared latent and projection as well (and its
 * engine offers it: a retired id has a latent too, #259), a VITS voice's
 * pack. Stat calls only, cheap enough per request. What [Retirement.resolve]
 * asks at start ([migrateRetiredVoices]) and per request ([liveVoiceId]).
 */
internal fun canSpeakOnDisk(filesDir: File, voiceId: String): Boolean {
    val engine = voiceId.substringBefore(':', missingDelimiterValue = "")
    val dir = File(filesDir, "engines/$engine")
    if (engine.isEmpty() || !dir.isDirectory) return false
    return when {
        PocketLanguages.isPocket(engine) || engine == SmallPocket.ENGINE ->
            voiceId.substringAfter(':').let { key -> key in PocketVoiceFiles.offeredKeys(engine) && PocketVoiceFiles.has(dir, key) }
        engine == VitsVoiceCatalog.ENGINE ->
            VitsVoiceCatalog.packIdOf(voiceId)?.let { File(dir, "packs/$it").isDirectory } == true
        else -> true
    }
}

/**
 * [voiceId], or what its [Retirement] resolves to on the install under
 * [filesDir] when it was retired: the voice system TTS and the in-app
 * resolver speak, so a client or an alias still naming a retired voice
 * (before start-up's migration has run, or a client that saved the name)
 * never reaches the retired voice's engine with it. A Kokoro voice whose
 * replacement can't speak here speaks as Siwis while a screen-reader grace
 * user keeps her (#267, [ScreenReaderGrace.graceVoiceFor]; never while she
 * isn't cleared, [ScreenReaderGrace.SIWIS_CLEARED], #272).
 */
internal fun liveVoiceId(
    voiceId: String,
    filesDir: File,
    siwisCleared: Boolean = ScreenReaderGrace.SIWIS_CLEARED,
): String {
    if (ScreenReaderGrace.isKept(filesDir, voiceId, siwisCleared)) return voiceId
    val retired = allRetirements[voiceId]?.resolve { canSpeakOnDisk(filesDir, it) }
    val grace = ScreenReaderGrace.graceVoiceFor(voiceId, siwisCleared)
    if (grace != voiceId && (retired == null || !canSpeakOnDisk(filesDir, retired)) && ScreenReaderGrace.isKept(filesDir, grace, siwisCleared)) {
        return grace
    }
    return retired ?: voiceId
}

/**
 * Whether [voiceId] is retired on the install under [filesDir]: in
 * [allRetirements] and not kept for a screen-reader user's grace period
 * ([ScreenReaderGrace.isKept], #266).
 */
internal fun isRetiredOnDisk(
    voiceId: String,
    filesDir: File,
    siwisCleared: Boolean = ScreenReaderGrace.SIWIS_CLEARED,
): Boolean = voiceId in allRetirements && !ScreenReaderGrace.isKept(filesDir, voiceId, siwisCleared)

/**
 * Move everything that points at a retired voice onto its replacement
 * (retired voice id → replacement voice id, [resolveRetirements]), the
 * voice-level twin of [migrateRetiredEngines] (issue #19: Pocket's `marius`
 * dropped for quality, replaced by `alba`). Aliases move with
 * [VoiceAliasDao.repointVoice], engine and all (#171: across engines), and
 * keep their ids, so the primary alias, per-app routes and fallback pointers
 * follow them; the default voice moves the same way; the retired voice rows
 * go, so nothing offers them. What moved is added to
 * [SettingsRepository.retiredVoiceMoves] for a one-time notice (#160), with
 * the voice chosen for it ([intended], a [Retirement.target]) when the
 * install could only take a fallback. An alias moved onto a voice
 * [canSpeak] says the install can't speak keeps a [RetiredVoiceOrigin]
 * (#299), so its empty note names the voice it had.
 * Idempotent (a second run finds nothing to move) and a no-op for an empty
 * [retired].
 */
internal suspend fun migrateRetiredVoices(
    retired: Map<String, String>,
    aliases: VoiceAliasDao,
    voices: VoiceMetaDao,
    settings: SettingsRepository,
    intended: Map<String, String> = emptyMap(),
    canSpeak: (voiceId: String) -> Boolean = { true },
) {
    if (retired.isEmpty()) return
    fun move(alias: String?, from: String, to: String) =
        RetiredVoiceMove(alias, from, to, intended[from]?.takeIf { it != to })
    val defaultVoice = settings.defaultVoiceId.first()
    val all = aliases.getAll().first()
    val moved = all.mapNotNull { alias ->
        retired[alias.voiceId]?.let { move(alias.name, alias.voiceId, it) }
    } + listOfNotNull(retired[defaultVoice]?.let { move(null, defaultVoice, it) })
    // Recorded before anything moves: a start cut short after the moves would
    // lose the record for good (the next start finds nothing to move), while
    // one cut short before them only records the same moves again, which
    // addRetiredVoiceMoves drops.
    settings.addRetiredVoiceMoves(moved)
    settings.addRetiredVoiceOrigins(
        all.mapNotNull { alias ->
            retired[alias.voiceId]?.takeIf { !canSpeak(it) }?.let { RetiredVoiceOrigin(alias.id, alias.voiceId, it) }
        },
    )
    // Only what this install holds: the map has hundreds of ids since #259,
    // and a write per id on every start would be a write per id for nothing.
    val used = all.mapTo(HashSet()) { it.voiceId }
    for ((from, to) in retired) if (from in used) aliases.repointVoice(from, to, engineOf(to))
    retired[defaultVoice]?.let { settings.setDefaultVoiceId(it) }
    val rows = voices.getAll().first().mapTo(HashSet()) { it.id }
    for (from in retired.keys) if (from in rows) voices.deleteById(from)
}

/**
 * Finish the moves that could only take a fallback (#171), from
 * [SettingsRepository.pendingRetiredVoicePromotions]: once the install can
 * speak a move's [RetiredVoiceMove.intended] voice (the user downloaded
 * Pocket), the alias still on the fallback, or the default voice, goes to
 * it, and the card's record says so for that move only. An alias the user
 * has since pointed elsewhere, or deleted, stays as it is, and the move is
 * settled either way. Runs every start, after [migrateRetiredVoices], and
 * after every engine or pack install ([app.marmalade.tts.install.EngineFilesChanged]),
 * so a download from the card or the Engines screen applies at once.
 * Idempotent.
 */
internal suspend fun promoteRetiredVoiceFallbacks(
    canSpeak: (voiceId: String) -> Boolean,
    aliases: VoiceAliasDao,
    settings: SettingsRepository,
) {
    // Never onto a hidden language's voice (#264), even when a test build left its download: it stays pending.
    val ready = settings.pendingRetiredVoicePromotions.first()
        .filter { move -> move.intended?.let { canSpeak(it) && !HiddenLanguages.hidesVoice(it) } == true }
    if (ready.isEmpty()) return
    val all = aliases.getAll().first()
    val defaultVoice = settings.defaultVoiceId.first()
    val applied = ready.filter { move ->
        val target = move.intended!!
        if (move.aliasName == null) {
            (defaultVoice == move.to).also { onFallback -> if (onFallback) settings.setDefaultVoiceId(target) }
        } else {
            val alias = all.firstOrNull { it.name == move.aliasName && it.voiceId == move.to }
            alias?.also { aliases.upsert(it.copy(voiceId = target, engine = engineOf(target))) } != null
        }
    }
    settings.finishRetiredVoicePromotions(done = ready, applied = applied)
}

/**
 * A screen-reader grace user's aliases, and default voice, on Siwis leave her
 * one by one as their grace ends ([ScreenReaderGrace.siwisStandInEnds], #359):
 * each goes where the Kokoro voice it had retires, its own language's Pocket
 * by gender (one on her as herself: French's). The record of what they had
 * ([ScreenReaderGrace.SIWIS_ORIGINS_FILE]) forgets only deleted aliases
 * ([ScreenReaderGrace.pruneSiwisOrigins], #360 L1, L2). Runs every start,
 * after the grace moves and before the retirements (which would otherwise move
 * what is on her to her own, French), and after every engine install, so an
 * alias speaks its new Pocket as soon as it is there. Records no move for the
 * voices-changed card. Idempotent.
 */
internal suspend fun endSiwisStandIns(filesDir: File, aliases: VoiceAliasDao, settings: SettingsRepository) {
    val siwis = ScreenReaderGrace.SIWIS
    val all = aliases.getAll().first()
    val defaultOnHer = settings.defaultVoiceId.first() == siwis
    val onSiwis = all.filter { it.voiceId == siwis }.mapTo(HashSet()) { it.id } +
        listOfNotNull(ScreenReaderGrace.DEFAULT_ORIGIN.takeIf { defaultOnHer })
    val ends = ScreenReaderGrace.siwisStandInEnds(filesDir, onSiwis)
    val taken = all.mapTo(HashSet()) { it.name }
    for (alias in all) {
        val to = ends[alias.id] ?: continue
        val name = nameOffSiwis(alias.name, to, taken - alias.name)
        taken -= alias.name
        taken += name
        aliases.upsert(alias.copy(voiceId = to, engine = engineOf(to), name = name))
    }
    ends[ScreenReaderGrace.DEFAULT_ORIGIN]?.let { settings.setDefaultVoiceId(it) }
    val existing = all.mapTo(HashSet()) { it.id } + ScreenReaderGrace.DEFAULT_ORIGIN
    ScreenReaderGrace.pruneSiwisOrigins(filesDir) { it in existing }
}

/**
 * The name of an alias leaving Siwis for [to] (#362): one the app named after
 * her ("Siwis", or "Siwis 2" beside another: the alias it makes for each
 * language she answers for, #357) is named after its new voice, "Mahiro", or
 * "Mahiro 2" when an alias of [taken] has that; one the user named keeps it.
 */
internal fun nameOffSiwis(name: String, to: String, taken: Set<String>): String {
    if (name.replace(NUMBERED_NAME, "") != SIWIS_NAME) return name
    val voice = (PocketVoiceCatalog.voices + PocketLanguages.all.flatMap { it.voices } + KokoroDirectVoiceCatalog.voices)
        .firstOrNull { it.id == to }?.spokenName ?: return name
    return generateSequence(1) { it + 1 }.map { if (it == 1) voice else "$voice $it" }.first { it !in taken }
}

private val SIWIS_NAME: String = KokoroDirectVoiceCatalog.voices.single { it.id == ScreenReaderGrace.SIWIS }.spokenName

private val NUMBERED_NAME = Regex(" \\d+$")

private fun engineOf(voiceId: String): String = voiceId.substringBefore(':')

/**
 * The downloads of engines the app no longer has (#209: Kokoro, 306 MB, and
 * Kokoro German, 171 MB; #235: Kitten, 50 MB, and the Kitten Mini bundle
 * 1.0.0-beta.1 dropped; #241: the Pocket developer twin, 98 MB, with its
 * voice encoder). Nothing can speak with them: every voice of theirs is
 * retired ([allRetirements], [migrateRetiredEngines]), and with their
 * descriptors gone no screen lists them, so the user couldn't remove them.
 * The exception in 2.0.0 is a screen-reader user's kept Kitten or Kokoro
 * voices, whose engine stays until the grace period ends ([deletable], #266).
 */
object RetiredEngineFiles {

    val ENGINES: List<String> = RetiredKokoro.ENGINES + RetiredKitten.ENGINES + RetiredPocketDev.ENGINE

    /**
     * [ENGINES] minus [protected], the engines a screen-reader user's grace
     * period still speaks with (#266, [ScreenReaderGrace.protectedEngines]).
     */
    fun deletable(protected: Set<String>): List<String> = ENGINES - protected

    /**
     * Delete what [engines] left under [filesDir]`/engines/`: the bundle and
     * any half-finished install or moved-aside copy of it, every name
     * `<engine>` or `<engine>.…` (the installer's `.tmp`, `.archive.tmp` and
     * `.old` names). Returns the bytes freed, 0 when nothing was there: one
     * directory listing per start once it's done.
     */
    fun delete(filesDir: File, engines: List<String> = ENGINES): Long {
        val root = File(filesDir, "engines")
        val leftovers = root.listFiles { file -> engines.any { file.name == it || file.name.startsWith("$it.") } }
            ?: return 0L
        return leftovers.sumOf { dir ->
            val size = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
            if (dir.deleteRecursively()) size else 0L
        }
    }

    /**
     * The espeak-ng data tree 1.3.x unpacked from the APK for Kitten and the
     * espeak-mode VITS packs (`filesDir/espeak-ng-data`, ~19 MB). In 2.0.0
     * only a screen-reader grace user's Kitten or Kokoro reads it (#266),
     * so it goes once nobody is kept.
     */
    const val ESPEAK_DATA_DIR = "espeak-ng-data"

    /**
     * Delete the voice encoder a Pocket download from 1.3.x or earlier still
     * holds, in each of [engines]' directories: every `.onnx` file whose name
     * says `encoder`, what [PocketVoiceFiles.hasEncoder] refuses (R4 Fa L7;
     * #241, Max 2026-11-19: no cloning capability, and no encoder on the
     * phone). 2.0.0 never loads such a download (no speaker projection
     * either), so nothing else is touched: its bundle.json still names the
     * encoder, the install check still calls it unusable, and the Engines tab
     * offers its update. Returns the bytes freed, 0 once they're gone.
     */
    fun deletePocketEncoders(filesDir: File, engines: List<String>): Long =
        engines.sumOf { engine ->
            File(filesDir, "engines/$engine").listFiles { file -> file.isFile && file.name.endsWith(".onnx") && "encoder" in file.name }
                .orEmpty()
                .sumOf { encoder -> encoder.length().takeIf { encoder.delete() } ?: 0L }
        }

    /** Delete [ESPEAK_DATA_DIR] under [filesDir]; the bytes freed, 0 when it was gone already. */
    fun deleteEspeakData(filesDir: File): Long {
        val dir = File(filesDir, ESPEAK_DATA_DIR)
        if (!dir.exists()) return 0L
        val size = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        return if (dir.deleteRecursively()) size else 0L
    }
}

/**
 * One thing start-up moved off a retired voice: the alias named
 * [aliasName], or the default voice when that is null, went from voice id
 * [from] to [to]. [intended] is the voice chosen for it when the install
 * couldn't speak that one and [to] is a fallback (#171: the install
 * couldn't speak the target yet); null when [to] is the chosen
 * voice. [promoteRetiredVoiceFallbacks] moves it on once it can.
 */
data class RetiredVoiceMove(
    val aliasName: String?,
    val from: String,
    val to: String,
    val intended: String? = null,
) {
    internal companion object {
        // Control characters no alias name or voice id contains: one record
        // per move, three fields each (an empty name is the default voice),
        // and a fourth, [intended], only when set, so a record written
        // before #171 reads the same.
        private const val RECORD = '\u001E'
        private const val FIELD = '\u001F'

        fun encode(moves: List<RetiredVoiceMove>): String =
            moves.joinToString(RECORD.toString()) { move ->
                (listOf(move.aliasName.orEmpty(), move.from, move.to) + listOfNotNull(move.intended))
                    .joinToString(FIELD.toString())
            }

        fun decode(stored: String?): List<RetiredVoiceMove> =
            stored.orEmpty().split(RECORD).mapNotNull { record ->
                val fields = record.split(FIELD)
                if (fields.size !in 3..4) return@mapNotNull null
                RetiredVoiceMove(fields[0].ifEmpty { null }, fields[1], fields[2], fields.getOrNull(3))
            }
    }
}

/**
 * The voice an alias had before start-up moved it, retirement by
 * retirement, onto [to], a voice this install couldn't speak (#299): the
 * user never heard [to], so the alias's empty note says "was" [from]
 * ([voiceTheAliasHad]), not "was" [to]. Kept apart from
 * [SettingsRepository.retiredVoiceMoves], which the voices-changed card and
 * the 2.0.0 upgrade flow clear, so it outlives them. Recorded by
 * [migrateRetiredVoices], dropped by [pruneRetiredVoiceOrigins].
 */
data class RetiredVoiceOrigin(val aliasId: String, val from: String, val to: String) {
    internal companion object {
        // RetiredVoiceMove's separators: no alias id or voice id contains them.
        private const val RECORD = '\u001E'
        private const val FIELD = '\u001F'

        fun encode(origins: Collection<RetiredVoiceOrigin>): String =
            origins.joinToString(RECORD.toString()) { listOf(it.aliasId, it.from, it.to).joinToString(FIELD.toString()) }

        fun decode(stored: String?): List<RetiredVoiceOrigin> =
            stored.orEmpty().split(RECORD).mapNotNull { record ->
                record.split(FIELD).takeIf { it.size == 3 }?.let { RetiredVoiceOrigin(it[0], it[1], it[2]) }
            }

        /**
         * [stored] (by alias id) with [origins] recorded, one per alias. A
         * second move of the same alias keeps the first voice: moved A → B,
         * then B → C, it had A.
         */
        fun merge(stored: Map<String, RetiredVoiceOrigin>, origins: List<RetiredVoiceOrigin>): Map<String, RetiredVoiceOrigin> =
            origins.fold(stored) { acc, origin ->
                val earlier = acc[origin.aliasId]?.takeIf { it.to == origin.from }
                acc + (origin.aliasId to (earlier?.let { origin.copy(from = it.from) } ?: origin))
            }
    }
}

/**
 * The voice alias [aliasId] had when its voice is [voiceId] (#299): the one
 * start-up moved it off when that move landed on a voice the install
 * couldn't speak ([RetiredVoiceOrigin]), else [voiceId] itself. What the
 * empty note's "was" line names.
 */
fun voiceTheAliasHad(aliasId: String?, voiceId: String, origins: Map<String, RetiredVoiceOrigin>): String =
    origins[aliasId]?.takeIf { it.to == voiceId }?.from ?: voiceId

/**
 * Forget the [RetiredVoiceOrigin]s that no longer say anything (#299): the
 * alias is gone, or now has another voice, or its voice can speak, so the
 * user has heard it and an empty note later rightly names it. Runs every
 * start, after the moves.
 */
internal suspend fun pruneRetiredVoiceOrigins(
    canSpeak: (voiceId: String) -> Boolean,
    aliases: VoiceAliasDao,
    settings: SettingsRepository,
) {
    val origins = settings.retiredVoiceOrigins.first()
    if (origins.isEmpty()) return
    val voiceOf = aliases.getAll().first().associate { it.id to it.voiceId }
    val stale = origins.values.filter { voiceOf[it.aliasId] != it.to || canSpeak(it.to) }
    if (stale.isNotEmpty()) settings.forgetRetiredVoiceOrigins(stale.map { it.aliasId })
}
