package app.marmalade.tts.preprocessing

import androidx.annotation.StringRes

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   PreprocessingRules.ALL ──► PreprocessingRule
//                                 │ name           — stable storage key (DataStore)
//                                 │ descriptionRes — the switch's supporting text
//                                 │ transform      — String -> String (pure)
//
//   Preprocessor.apply(text, enabledRules)
//      └── for r in PreprocessingRules.ALL:
//              if r.name in enabledRules: text = r.transform(text)
// -----------------------------------------------------------------------------

/**
 * A single named text-preprocessing transformation.
 *
 * Stable [name] is what we persist (per-engine enabled-rule set in DataStore)
 * and what the CLI uses for the same rule — keeping these in lock-step means a
 * user moving between platforms sees the same toggle keys.
 *
 * [descriptionRes] is the supporting text of the rule's switch on an engine's
 * Configure screen, in `strings_preprocessing.xml` for all 8 locales (#130A),
 * named `preprocessing_rule_<name>_desc` (PreprocessingRuleDescriptionsTest
 * pins both). Keep it concise: one short sentence with a tiny example where it
 * helps. An example shows what the rule really outputs, so a rule that writes
 * English words keeps an English example in every locale.
 *
 * [transform] is a pure function `String -> String`. Implementations should
 * never throw on normal input — if a rule can't safely handle a value, return
 * the input unchanged.
 */
data class PreprocessingRule(
    val name: String,
    @StringRes val descriptionRes: Int,
    val transform: (String) -> String,
)
