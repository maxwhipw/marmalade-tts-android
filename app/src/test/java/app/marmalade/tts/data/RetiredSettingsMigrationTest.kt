package app.marmalade.tts.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** #157: the retired manual thread count is dropped on the first start after the update. */
class RetiredSettingsMigrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val threads = intPreferencesKey("intra_op_threads")
    private val theme = stringPreferencesKey("theme_mode")

    @Test
    fun `a stored thread count is cleared on the first start after the update`() = runTest {
        val file = File(tempFolder.newFolder(), "settings.preferences_pb")

        // The old build: a manual value of 6 next to an unrelated setting.
        val oldJob = Job()
        val old = PreferenceDataStoreFactory.create(scope = CoroutineScope(oldJob + Dispatchers.IO)) { file }
        old.edit {
            it[threads] = 6
            it[theme] = "dark"
        }
        oldJob.cancelAndJoin()

        // The new build opens the same file with the migration.
        val newJob = Job()
        val updated = PreferenceDataStoreFactory.create(
            migrations = listOf(RetiredSettingsMigration),
            scope = CoroutineScope(newJob + Dispatchers.IO),
        ) { file }
        val prefs = updated.data.first()
        newJob.cancelAndJoin()

        assertNull(prefs[threads])
        assertEquals("dark", prefs[theme])

        // Written back to disk, not just hidden from this one read.
        val laterJob = Job()
        val later = PreferenceDataStoreFactory.create(scope = CoroutineScope(laterJob + Dispatchers.IO)) { file }
        assertNull(later.data.first()[threads])
        laterJob.cancelAndJoin()
    }

    @Test
    fun `the built-in voice's seeded flag goes too (#308)`() = runTest {
        val seeded = booleanPreferencesKey("baked_default_seeded")
        val before = preferencesOf(seeded to true, theme to "dark")
        assertTrue(RetiredSettingsMigration.shouldMigrate(before))
        val after = RetiredSettingsMigration.migrate(before)
        assertNull(after[seeded])
        assertEquals("dark", after[theme])
    }

    @Test
    fun `nothing to migrate once the key is gone`() = runTest {
        assertFalse(RetiredSettingsMigration.shouldMigrate(preferencesOf(theme to "dark")))
    }
}
