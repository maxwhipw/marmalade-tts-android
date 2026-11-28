package app.marmalade.tts.ui.whatsnew

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes

/**
 * When the "What's new" pop-up shows (#41).
 *
 * It shows once per release that has notes: the first time the app opens
 * after updating to it. The last notes version the user dismissed lives in
 * [app.marmalade.tts.data.SettingsRepository.whatsNewSeenVersion].
 *
 * A release may have no notes: [CURRENT_NOTES] is `null`, nothing pops up,
 * nothing is recorded, and Settings hides its "What's new" row (#273). 1.4.0
 * is such a release: its upgrade walkthrough (#268) tells users what
 * changed, and the 1.2 notes it would otherwise have re-shown named voices
 * that are gone.
 *
 * To ship notes for a release:
 * 1. Add a title string and an items string-array to `strings_whats_new.xml`
 *    in every `res/values*` folder (all 8 locales; public text, so Max signs
 *    off the final wording). 1.2's were `whats_new_title` and
 *    `whats_new_items` ("What's new in Marmalade 1.2" and four bullets).
 * 2. Set [CURRENT_NOTES] to `Notes(version, R.string.…, R.array.…)`, with
 *    that release's versionCode without the ABI digit as the version.
 *
 * A patch with nothing new leaves the notes alone: whoever dismissed them
 * isn't shown them again. A release whose notes would be stale sets
 * [CURRENT_NOTES] back to `null` and deletes those strings. The "Got it"
 * button and the Settings row's strings stay in the file between releases.
 */
object WhatsNew {

    /**
     * One release's notes. [version] is that release's versionCode without
     * the ABI digit (1.2.0 = 10_020_000; see the scheme in
     * app/build.gradle.kts), a constant rather than `BuildConfig.VERSION_CODE`
     * so per-ABI builds and patch releases don't re-show the same notes.
     */
    data class Notes(
        val version: Int,
        @StringRes val title: Int,
        @ArrayRes val items: Int,
    )

    /** This release's notes, or `null` for a release that has none. */
    val CURRENT_NOTES: Notes? = null

    enum class Decision {
        /** An existing user who hasn't dismissed these notes yet. */
        Show,

        /**
         * A fresh install: the notes describe changes it never lived
         * through. Record them as seen without showing them.
         */
        MarkSeen,

        /** Already seen, or this release has no notes. */
        None,
    }

    /**
     * Decide at app start. [seenVersion] is the stored value (`null` before
     * 1.2, which never wrote it); [onboarded] is the onboarding flag as this
     * launch found it. A 1.1.0 user has finished onboarding but has no stored
     * version, which is how an update is told apart from a fresh install.
     * With no [notesVersion] there is nothing to show or record.
     */
    fun decide(
        seenVersion: Int?,
        onboarded: Boolean,
        notesVersion: Int? = CURRENT_NOTES?.version,
    ): Decision =
        when {
            notesVersion == null -> Decision.None
            seenVersion != null && seenVersion >= notesVersion -> Decision.None
            !onboarded -> Decision.MarkSeen
            else -> Decision.Show
        }
}
