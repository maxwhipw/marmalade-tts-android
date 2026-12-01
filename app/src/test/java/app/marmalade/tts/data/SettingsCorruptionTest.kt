package app.marmalade.tts.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** #312 L7: a damaged settings file starts over empty instead of failing every read. */
class SettingsCorruptionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `an unreadable settings file reads as empty settings and takes writes again`() = runTest {
        val file = File(tempFolder.newFolder(), "marmalade_settings.preferences_pb")
        file.writeBytes(byteArrayOf(0x0a, 0x7f, 0x01, 0x02, 0x03)) // a truncated protobuf field
        val job = Job()
        val store = PreferenceDataStoreFactory.create(
            corruptionHandler = SettingsCorruptionHandler,
            scope = CoroutineScope(job + Dispatchers.IO),
        ) { file }

        assertTrue(store.data.first().asMap().isEmpty())
        val onboarded = booleanPreferencesKey("onboarded")
        store.edit { it[onboarded] = true }
        assertEquals(true, store.data.first()[onboarded])
        job.cancelAndJoin()
    }
}
