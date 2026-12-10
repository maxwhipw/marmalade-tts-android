package app.marmalade.tts.data

import app.marmalade.tts.data.db.VoiceAliasDao
import kotlinx.coroutines.flow.first

/**
 * Shipped voices Max renamed after users already had aliases named after them (#385): voice key -> the name
 * the voice showed before. Ramone has shipped since 1.x; Max named him Lukas for 2.0.0 (2026-12-09). #381's
 * renames aren't here: those voices are new in 2.0.0, so no alias was named after them.
 */
internal val RENAMED_VOICES: Map<String, String> = mapOf("ramone" to "Ramone")

/**
 * Once per renamed voice ([RENAMED_VOICES]): a Pocket alias on it that still has the name the app gave it
 * (the old name, " 2" etc. allowed) takes the voice's new name ("Ramone" -> "Lukas"), unique among the
 * aliases. Any other name is the user's and stays. Only once, so an alias the user later names "Ramone"
 * keeps that name.
 */
internal suspend fun renameAutoNamedAliases(
    aliases: VoiceAliasDao,
    settings: SettingsRepository,
    renamed: Map<String, String> = RENAMED_VOICES,
) {
    val due = renamed - settings.voiceRenamesApplied.first()
    if (due.isEmpty()) return
    val all = aliases.getAll().first()
    val taken = all.mapTo(HashSet()) { it.name }
    for (alias in all) {
        val engine = alias.voiceId.substringBefore(':')
        if (!PocketLanguages.isPocket(engine) && engine != SmallPocket.ENGINE) continue
        val key = alias.voiceId.substringAfter(':')
        val old = due[key] ?: continue
        val suffix = Regex("${Regex.escape(old)}( [0-9]+)?").matchEntire(alias.name)?.groupValues?.get(1) ?: continue
        val new = SharedVoices.byKey(key)?.displayName ?: continue
        taken -= alias.name
        val name = (new + suffix).takeIf { it !in taken }
            ?: generateSequence(2) { it + 1 }.map { "$new $it" }.first { it !in taken }
        taken += name
        aliases.upsert(alias.copy(name = name))
    }
    settings.addVoiceRenamesApplied(due.keys)
}
