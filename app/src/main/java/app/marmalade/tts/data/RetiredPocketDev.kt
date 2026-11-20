package app.marmalade.tts.data

/**
 * What is left of the Pocket developer twin, "Pocket TTS Clean"
 * (`pocket-tts-en-v2026_04-dev`), removed in #241: a perf-free port of
 * upstream Pocket for A/B diagnostics, developer mode and F-Droid only. Its
 * v10 download carried `mimi_encoder` and reference WAVs and the engine
 * encoded them on the phone, which the app no longer does (Max 2026-11-19:
 * no cloning capability is distributed), and it can't run on the shared
 * latents without a new download. Only the id stays: start-up moves anything
 * that pointed at it onto English Pocket's same voice keys
 * ([migrateRetiredEngines]) and deletes its download ([RetiredEngineFiles]).
 */
object RetiredPocketDev {

    /** The engine id, also its download directory under `engines/`. */
    const val ENGINE = "pocket-tts-en-v2026_04-dev"
}
