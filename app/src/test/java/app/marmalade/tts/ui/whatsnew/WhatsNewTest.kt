package app.marmalade.tts.ui.whatsnew

import app.marmalade.tts.ui.whatsnew.WhatsNew.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The once-per-release rule behind the "What's new" pop-up (#41). */
class WhatsNewTest {

    // A release with notes; 1.2.0's versionCode without the ABI digit.
    private val notes = 10_020_000

    @Test
    fun freshInstall_isMarkedSeenWithoutShowing() {
        assertEquals(Decision.MarkSeen, WhatsNew.decide(seenVersion = null, onboarded = false, notesVersion = notes))
    }

    @Test
    fun userComingFrom110_seesIt() {
        // 1.1.0 never stored the key, but it finished onboarding.
        assertEquals(Decision.Show, WhatsNew.decide(seenVersion = null, onboarded = true, notesVersion = notes))
    }

    @Test
    fun afterDismissal_isNotShownAgain() {
        assertEquals(Decision.None, WhatsNew.decide(seenVersion = notes, onboarded = true, notesVersion = notes))
    }

    @Test
    fun nextNotesVersion_isShownAgain() {
        assertEquals(
            Decision.Show,
            WhatsNew.decide(seenVersion = notes, onboarded = true, notesVersion = notes + 10_000),
        )
    }

    @Test
    fun aNewerStoredVersion_isNotShown() {
        // A downgrade leaves the newer value on disk: nothing to show.
        assertEquals(
            Decision.None,
            WhatsNew.decide(seenVersion = notes + 10_000, onboarded = true, notesVersion = notes),
        )
    }

    @Test
    fun notOnboardedWithAnOlderVersion_isMarkedSeen() {
        // Onboarding replayed (debug DevStateService) under older notes: the
        // user is walked through setup, not shown release notes after it.
        assertEquals(
            Decision.MarkSeen,
            WhatsNew.decide(seenVersion = notes - 10_000, onboarded = false, notesVersion = notes),
        )
    }

    @Test
    fun noNotes_neverShowsNorRecords() {
        // #273: a release without notes. Every kind of user gets None, so
        // nothing pops up and the seen version isn't touched.
        for (seen in listOf(null, notes - 10_000, notes, notes + 10_000)) {
            for (onboarded in listOf(false, true)) {
                assertEquals(
                    "seen=$seen onboarded=$onboarded",
                    Decision.None,
                    WhatsNew.decide(seenVersion = seen, onboarded = onboarded, notesVersion = null),
                )
            }
        }
    }

    @Test
    fun release140_hasNoNotes() {
        // The upgrade walkthrough (#268) is 1.4.0's what's-new surface, and
        // the 1.2 notes named voices that are gone (#269).
        assertNull(WhatsNew.CURRENT_NOTES)
        assertEquals(Decision.None, WhatsNew.decide(seenVersion = null, onboarded = true))
    }
}
