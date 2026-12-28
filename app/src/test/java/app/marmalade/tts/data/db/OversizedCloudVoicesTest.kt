package app.marmalade.tts.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.di.AppModule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #469: a voice list 2.0.0 stored that the app can't read back is gone before the first read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class) // no start-up seeding of the same file
class OversizedCloudVoicesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        context.deleteDatabase(MarmaladeDb.NAME)
    }

    private fun voice(engine: String, name: String) = VoiceMeta("$engine:$name", engine, name, "en-US", 24_000, null)

    /** What the app reads at its next start, after 2.0.0 stored [rows]. */
    private fun readAfter(rows: List<VoiceMeta>): Result<List<VoiceMeta>> = runBlocking {
        val before = Room.databaseBuilder(context, MarmaladeDb::class.java, MarmaladeDb.NAME).build()
        before.voiceMetaDao().upsertAll(rows)
        before.close()
        val db = AppModule.provideDatabase(context)
        runCatching { db.voiceMetaDao().getAll().first() }.also { db.close() }
    }

    @Test
    fun aVoiceTooLargeToReadIsGone_andTheRestStays() {
        val cloud = voice(CloudApiVoiceCatalog.ENGINE, "venice:m:v")
        val alba = voice("pocket-tts-en-v2026_04", "alba")
        val read = readAfter(listOf(cloud, alba, voice(CloudApiVoiceCatalog.ENGINE, "x".repeat(1_500_000))))
        assertEquals(setOf(cloud, alba), read.getOrThrow().toSet())
    }

    @Test
    fun endlessCloudVoicesAreGone_andTheRestStays() {
        val alba = voice("pocket-tts-en-v2026_04", "alba")
        val read = readAfter((1..6_000).map { voice(CloudApiVoiceCatalog.ENGINE, "venice:m:v$it") } + alba)
        assertEquals(listOf(alba), read.getOrThrow())
    }
}
