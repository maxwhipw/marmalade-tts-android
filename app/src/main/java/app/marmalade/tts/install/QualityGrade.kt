package app.marmalade.tts.install

/**
 * How good a voice pack sounds, on one **linear** scale.
 *
 * The only thing that separates the packs is how clean the
 * training audio was, since they all run through the same VITS graph.
 * A corpus recorded in ordinary meeting rooms sounds like it (the Norwegian
 * NVCC pack did, before #160 dropped it); the Swedish NST voice is a
 * professional actor in a studio. Ranking those
 * honestly is the point, so this scale is ordered and [meterFill] is a rank.
 *
 * Shown wherever a pack or one of its voices is offered: the pack-management
 * rows on the engine's Configure screen carry the meter plus the word. Max's
 * rule: "we ship honestly", so a rough pack says so rather than shipping with
 * a silent asterisk. The engines had a grade too, on their cards, from #78
 * until #315.
 *
 * **Grades are Max's-ear-owned.** They come from
 * listening, not from a checkpoint's `qualityTier` string (which is
 * upstream's *training* tier — `x_low`/`medium`/`high` — and says nothing
 * about the corpus). An agent must never change a grade: it is a listening
 * judgement, and the only way to revise it is for Max to listen again.
 *
 * @property meterFill How many of the four meter segments render filled, which
 *                     doubles as the colour key (4 = green, 3 = light green,
 *                     2 = amber, 1 = red: `meterFillColor` in
 *                     `ui/components/QualityMeter.kt`).
 */
enum class QualityGrade(val meterFill: Int) {
    /** Studio-clean source audio, no audible artefacts. */
    EXCELLENT(4),

    /** Clean and pleasant; minor artefacts a critical listener would notice. */
    GOOD(3),

    /** Understandable and usable, clearly below the good packs. */
    BASIC(2),

    /**
     * Rough source recordings — room noise, inconsistent level. Shipped
     * because something is better than nothing for a language with no other
     * option, and labelled plainly so nobody downloads it expecting studio
     * audio.
     */
    ROUGH(1),
}
