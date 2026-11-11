package app.marmalade.tts.engine.pocket

/**
 * The read-only init states every Pocket engine in the process shares (#181).
 *
 * Each chunk's flow_lm and mimi state starts from an init [PocketStates]
 * that ORT only reads ([PocketStateCarry.bindSlots]), and every Pocket
 * language bundle declares the same manifests. The slots are direct
 * ByteBuffers, which ART allocates ON THE JAVA HEAP (a non-movable array),
 * not in native memory: flow_lm's six KV caches at a voice-sized 448 rows
 * are 22 MB and mimi's rings 2.7 MB, so each loaded language engine used to
 * add ~25 MB to a 256 MB heap cap, and Kitten plus nine Pocket engines ran
 * out (#176). Sharing makes it ~25 MB for all of them.
 *
 * Reference-counted per engine: [acquire] at load or at a new cache length,
 * [release] in the engine's release. The last release drops the buffers.
 * A tensor still bound over a slot keeps its buffer alive on its own, so a
 * release never pulls memory from under a running chunk.
 */
class PocketInitStates {
    private class Entry(val states: PocketStates) {
        var users = 0
    }

    private val entries = HashMap<String, Entry>()

    /** The shared init states for [manifest], made on first use. */
    @Synchronized
    fun acquire(manifest: List<PocketBundle.StateSpec>): PocketStates {
        val entry = entries.getOrPut(keyOf(manifest)) { Entry(initStates(manifest)) }
        entry.users++
        return entry.states
    }

    /** One user of [states] (from [acquire]) is done with them. */
    @Synchronized
    fun release(states: PocketStates) {
        val key = entries.entries.firstOrNull { it.value.states === states }?.key ?: return
        val entry = entries.getValue(key)
        if (--entry.users <= 0) entries.remove(key)
    }

    /** Distinct state sets held now (tests, logs). */
    @get:Synchronized
    val size: Int get() = entries.size

    companion object {
        /** The process-wide pool the Pocket engines share. */
        val shared = PocketInitStates()

        /** Two manifests share states iff every slot matches in name, type, fill and shape. */
        internal fun keyOf(manifest: List<PocketBundle.StateSpec>): String =
            manifest.joinToString("|") { "${it.inputName}:${it.dtype}:${it.fill}:${it.shape.joinToString("x")}" }
    }
}
