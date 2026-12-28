package app.marmalade.tts.data

import java.io.File

/**
 * `scripts/voice-library/voices.json`: the voices decided on for the app (key to
 * the sha256 of the voice's recording) and the ones kept out of the build. The
 * tests hold the app's own lists against it.
 */
internal object VoiceListFile {

    /** Unit tests run in the app module's directory. */
    private val text = File("../scripts/voice-library/voices.json").readText()

    private fun hashes(section: String): Map<String, String> =
        Regex(""""([a-z0-9_]+)": "([0-9a-f]{64})"""")
            .findAll(text.substringAfter("\"$section\": {").substringBefore("}"))
            .associate { it.groupValues[1] to it.groupValues[2] }

    val sourceCommit: String = text.substringAfter("\"source_commit\": \"").substringBefore("\"")

    /** The consented library's voices. */
    val library: Map<String, String> = hashes("library")

    /** The app's own voices from before the library (Alba, the Japanese and Hindi ones). */
    val kept: Map<String, String> = hashes("kept")

    /** Voices whose recordings must not ship in any form (#203). */
    val withheld: Set<String> = Regex(""""([a-z0-9_]+)"""")
        .findAll(text.substringAfter("\"withheld\": [").substringBefore("]"))
        .mapTo(HashSet()) { it.groupValues[1] }

    init {
        check(library.isNotEmpty() && kept.isNotEmpty() && withheld.isNotEmpty() && sourceCommit.length == 7) { "voices.json didn't parse" }
    }
}
