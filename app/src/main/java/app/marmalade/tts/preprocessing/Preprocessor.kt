package app.marmalade.tts.preprocessing

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   Caller (synth path)
//     │
//     │  raw text
//     ▼
//   Preprocessor.apply(text, enabledRules)
//     │
//     ├── for each rule in PreprocessingRules.ALL (CLI priority order):
//     │       if rule.name in enabledRules: text = rule.transform(text),
//     │       its very long whitespace runs shortened first
//     │
//     ├── collapse whitespace runs (newline-preserving — see below)
//     │
//     └── trim leading/trailing whitespace
//                │
//                ▼
//           normalized text  →  engine.synthesize(text, ...)
//
//   Notes:
//     - enabledRules order is irrelevant; ALL is the source of truth
//       for application order (so toggling rules in any order in
//       Settings can never break the pipeline).
//     - The whitespace collapse is unconditional but PRESERVES newline
//       structure: horizontal runs → one space, runs containing one
//       newline → "\n", runs containing 2+ newlines → "\n\n". This is a
//       deliberate divergence from the CLI's `re.sub(r"\s+", " ", ...)`:
//       the CLI splits lines BEFORE preprocessing (batch mode) so it can
//       flatten freely, whereas Android's consumers read the newline
//       structure AFTER preprocessing — TextChunker splits clauses on
//       `\n+` and paragraphs on `\n\s*\n`, and Pocket's P-AM rewrite
//       turns line breaks into sentence pauses. A flat `\s+ → " "` here
//       silently disabled all of that (audit 2026-07-11).
// -----------------------------------------------------------------------------

/**
 * Applies a configured subset of [PreprocessingRules] to a string.
 *
 * Wraps the rule catalog as an injectable singleton so the synth call
 * sites can take it through Hilt. Stateless — the only field is the
 * rules-by-name lookup, populated once at construction time.
 *
 * Hilt provides this via [app.marmalade.tts.di.AppModule.providePreprocessor].
 * The constructor is also public so JVM unit tests can build one
 * directly without going through Hilt.
 */
@Singleton
class Preprocessor @Inject constructor(
    private val rulesByName: Map<String, PreprocessingRule>,
) {

    /**
     * Run every rule in [enabledRules] against [text] in
     * [PreprocessingRules.ALL]'s catalog order, then collapse the
     * whitespace runs the rules may have left behind and trim ends.
     *
     * Rules referenced by name that aren't in the catalog are silently
     * ignored — keeps DataStore-persisted sets forward-compatible when
     * we add a rule and a previously-stored set predates it.
     *
     * @return the normalized text, ready to feed the engine.
     */
    fun apply(text: String, enabledRules: Set<String>): String {
        var out = text
        for (rule in PreprocessingRules.ALL) {
            if (rule.name in enabledRules) {
                out = rule.transform(shortenLongRuns(out))
            }
        }
        // Final whitespace collapse, newline-preserving (see the module
        // comment for why this diverges from the CLI's flat collapse).
        return collapseWhitespacePreservingNewlines(out)
    }

    /**
     * [raw] as [voiceId] of [engineName] gets it, for every path that speaks
     * (system TTS streaming, batched and offline fallback; the Narrator's
     * segments): [enabledRules], the emotion-emoji strip, and what the voice
     * can't read skipped ([ReadableText], #295). Called with the voice that
     * finally speaks, after every reroute.
     */
    fun prepare(raw: String, enabledRules: Set<String>, engineName: String, voiceId: String): PreparedText {
        val scripts = ReadableText.scriptsOf(engineName, voiceId)
            ?: return unfiltered(raw, enabledRules)
        val text = ReadableText.asciiDigits(raw, ReadableText.decimalMark(engineName, voiceId))
        // The text's own words: without markup the html rule takes out ("<b>", "&amp;").
        val own = if (HTML_RULE in enabledRules && text.any { it == '<' || it == '&' }) apply(text, setOf(HTML_RULE)) else text
        val prepared = ReadableText.of(own, unfiltered(text, enabledRules).text, scripts)
        if (prepared.skipped.isNotEmpty()) {
            // Scripts and letter counts only, never the text.
            Log.i(TAG, "skipped text $voiceId can't read: ${prepared.skipped.entries.joinToString { "${it.key}×${it.value}" }} nothingLeft=${prepared.text.isEmpty()}")
        }
        return prepared
    }

    /** [raw] with the rules applied and the emoji stripped, nothing skipped: for a voice that can't speak here, whose engine must still fail. */
    fun unfiltered(raw: String, enabledRules: Set<String>): PreparedText =
        PreparedText(EmojiProsody.stripEmojis(apply(raw, enabledRules)))

    private companion object {
        const val TAG = "Preprocessor"
        const val HTML_RULE = "html"
    }
}

/** A run of spaces, tabs and newlines longer than any real text needs. */
private val LONG_RUN = Regex("[ \\t\\n]{25,}")

/**
 * [text] with each [LONG_RUN] cut to its first and last ten characters and up
 * to four of the newlines between them, so a rule that takes a character or
 * two off an end (ampersand) still leaves the same break: none, a line or a
 * paragraph. Several rules (linebreaks, parens, heteronym) take time with the
 * square of a run's length, and they mirror the CLI's, so the runs are
 * shortened instead (#318). Before every rule: html, for one, leaves long
 * runs of its own.
 */
private fun shortenLongRuns(text: String): String =
    text.replace(LONG_RUN) { match ->
        val run = match.value
        run.take(10) + run.substring(10, run.length - 10).filter { it == '\n' }.take(4) + run.takeLast(10)
    }

/** A whole whitespace run. `\s` is the platform's (Java's on the JVM, ICU's on Android, which has the no-break space too). */
private val WHITESPACE_RUN = Regex("\\s+")

/**
 * Collapse whitespace runs while keeping the newline structure the
 * downstream chunkers/pause rewrites read: horizontal runs → one space,
 * one-newline runs → "\n", 2+-newline runs → "\n\n". Shared by
 * [Preprocessor.apply] and [EmojiProsody.stripEmojis] — both run before
 * the engine, and either one flattening newlines would silently disable
 * TextChunker's paragraph handling and Pocket's P-AM line-break pauses.
 *
 * One pass over whole runs, so the time is linear (#318): patterns looking
 * for a newline inside a run rescanned a long run of spaces from each space.
 */
internal fun collapseWhitespacePreservingNewlines(text: String): String =
    text
        .replace(WHITESPACE_RUN) { run ->
            when (run.value.count { it == '\n' }) {
                0 -> " "
                1 -> "\n"
                else -> "\n\n"
            }
        }
        .trim()
