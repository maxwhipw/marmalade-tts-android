package app.marmalade.tts.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Room DAO for [VoiceAlias] rows.
 *
 * Mirrors [VoiceMetaDao]'s split between Flow-based observation and
 * suspend single-row lookup. The alias list is observed by the alias
 * screen and the speak-screen chip row; the suspend `findByName` is
 * used on the synthesis path (one-shot lookup before applying).
 *
 * Writes go through [upsert]: the id is the key, and the name is unique too,
 * so a REPLACE insert would delete another alias that has the name (#445).
 */
@Dao
interface VoiceAliasDao {

    @Query("SELECT * FROM voice_alias ORDER BY createdAt ASC")
    fun getAll(): Flow<List<VoiceAlias>>

    @Query("SELECT * FROM voice_alias WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): VoiceAlias?

    /**
     * Look up by display label. Still needed where the user typed or
     * picked a name (the editor's uniqueness check, CLI-style lookups) —
     * but never on the synthesis path, which resolves ids.
     */
    @Query("SELECT * FROM voice_alias WHERE name = :name LIMIT 1")
    suspend fun findByName(name: String): VoiceAlias?

    /**
     * Add [alias], or change the row with its id. When another alias has its
     * name by now (two writers at once: the user's save and an installed
     * engine's own alias), it is stored as "Name 2", so neither is lost
     * (#445 4-5). Callers check the name first; this is what holds between
     * their check and the write.
     */
    @Transaction
    suspend fun upsert(alias: VoiceAlias) {
        val row = alias.copy(name = freeName(alias))
        if (update(row) == 0) insert(row)
    }

    /** [alias]'s name, or with " 2", " 3" … when another alias has it, cut to an alias name's length. */
    private suspend fun freeName(alias: VoiceAlias): String {
        val numbered = generateSequence(2) { it + 1 }.map { " $it" }
            .map { alias.name.take(VoiceAlias.MAX_NAME_LENGTH - it.length).trimEnd() + it }
        return (sequenceOf(alias.name) + numbered)
            .first { name -> findByName(name).let { it == null || it.id == alias.id } }
    }

    /** For [upsert]. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(alias: VoiceAlias)

    /** For [upsert]: how many rows had [alias]'s id. */
    @Update
    suspend fun update(alias: VoiceAlias): Int

    @Query("DELETE FROM voice_alias WHERE id = :id")
    suspend fun delete(id: String)

    /**
     * Move every alias on [fromEngine] onto [toEngine], preserving the
     * `:VoiceName` suffix of each `voiceId`.
     *
     * Only sound when the two engines expose the same voice names — the
     * Kitten Mini → Kitten Nano retirement is the case it exists for
     * (identical 8 KittenML speakers, different acoustic model). Aliases
     * keep their id, so per-app routes and fallback pointers survive.
     */
    @Query(
        "UPDATE voice_alias SET engine = :toEngine, " +
            "voiceId = :toEngine || substr(voiceId, length(:fromEngine) + 1) " +
            "WHERE engine = :fromEngine"
    )
    suspend fun repointEngine(fromEngine: String, toEngine: String)

    /**
     * Move every alias on voice [fromVoiceId] onto [toVoiceId] of engine
     * [toEngine]: a retired voice moving onto its replacement, on its own
     * engine (Pocket's `marius` → `alba`, issue #19) or another (#171: a
     * Kokoro voice → Pocket's Kathleen). Aliases keep their id, so per-app
     * routes and fallback pointers survive.
     */
    @Query("UPDATE voice_alias SET voiceId = :toVoiceId, engine = :toEngine WHERE voiceId = :fromVoiceId")
    suspend fun repointVoice(fromVoiceId: String, toVoiceId: String, toEngine: String)
}
