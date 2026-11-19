package app.marmalade.tts.perf

/**
 * The one switch for guessing an engine's speed before it has been used
 * (#145, Max 2026-11-04). Off until #146's test on the Pixel 6a proves a
 * guess accurate enough to act on.
 *
 * A guess is [EngineRecommender.predictedRtf]: the probe's stored Kitten RTF
 * (or the CPU score) times a fixed cost per engine. While this is off:
 *  - setup and the Engines screen recommend by language alone (no "May be
 *    slow", no Recommended pick from the speed model: English gets the
 *    catalog's static pick), and setup doesn't wait on the phone check
 *    ([LanguageRecommender.recommend]);
 *  - the speed-up warning (alias editor, reader) shows only from an engine's
 *    measured RTF, never before the engine has been used
 *    ([SpeedPerfWarning.shouldWarn]).
 *
 * Chunk mode is playback, not a warning, so it keeps reading the prediction
 * ([RenderPace.estimate]): an unused engine may play whole pieces without
 * the warning saying why.
 *
 * The model itself ([DeviceCapability], [EngineRecommender]) stays: #146's
 * debug harness reads it, and turning this on brings every use back as it
 * was. Each use takes the switch as a defaulted parameter, so the tests
 * still cover the guessing path.
 */
object SpeedGuess {
    const val ENABLED: Boolean = false
}
