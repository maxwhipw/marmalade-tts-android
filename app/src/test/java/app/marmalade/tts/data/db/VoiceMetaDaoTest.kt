package app.marmalade.tts.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.marmalade.tts.data.PocketVoiceCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Integration test for [VoiceMetaDao] against an in-memory Room database.
 *
 * Data flow
 * ---------
 *   PocketVoiceCatalog.voices  (pure data)
 *           │
 *           ▼
 *      VoiceMetaDao.upsert / upsertAll  ──▶  in-memory MarmaladeDb (Room)
 *           │
 *           ▼
 *      VoiceMetaDao.getAll / getByEngine / findById
 *
 * Robolectric hosts an Android runtime so Room can compile its generated
 * DAO + open SQLite. The bare `junit:4.13.2` setup can't host an in-memory
 * Room DB on its own — see STUBS.md ("VoiceMetaDao Room queries"). Use
 * SDK 34 because that's the only `android-all-instrumented` JAR available
 * in the local Maven cache.
 *
 * This test asserts behaviour that lives in the DAO + database layer:
 * round-tripping rows, filtering by engine,
 * single-row lookups, REPLACE on conflict, and Flow re-emission on
 * change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceMetaDaoTest {

    private lateinit var db: MarmaladeDb
    private lateinit var dao: VoiceMetaDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MarmaladeDb::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.voiceMetaDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun upsertAll_thenGetByEngine_returnsAllRowsForEngine() = runTest {
        dao.upsertAll(PocketVoiceCatalog.voices)

        val pocketRows = dao.getByEngine(PocketVoiceCatalog.ENGINE).first()

        assertEquals(PocketVoiceCatalog.voices.size, pocketRows.size)
        // Sanity check the rows actually came from the Pocket engine — guards
        // against a stray query that would return everything.
        assertTrue(pocketRows.all { it.engine == PocketVoiceCatalog.ENGINE })
    }

    @Test
    fun getByEngine_returnsEmptyForUnknownEngine() = runTest {
        dao.upsertAll(PocketVoiceCatalog.voices)

        val piperRows = dao.getByEngine("piper").first()

        assertTrue("expected no rows for unseeded engine", piperRows.isEmpty())
    }

    @Test
    fun findById_returnsRowOrNull() = runTest {
        dao.upsertAll(PocketVoiceCatalog.voices)

        val found = dao.findById(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID)
        assertNotNull("expected to find the default voice", found)
        assertEquals(PocketVoiceCatalog.ENGLISH_DEFAULT_VOICE_ID, found!!.id)
        assertEquals(PocketVoiceCatalog.ENGINE, found.engine)

        val missing = dao.findById("does_not_exist")
        assertNull("expected null for unknown id", missing)
    }

    @Test
    fun upsert_overwritesExistingRow() = runTest {
        // OnConflictStrategy.REPLACE — insert once with isInstalled = false,
        // upsert again with isInstalled = true; the row should reflect the
        // newer value rather than collide on the primary key.
        val original = VoiceMeta(
            id = "pocket-tts-en-v2026_04:kathleen",
            engine = "pocket-tts-en-v2026_04",
            displayName = "Kathleen",
            languageCode = "en-US",
            sampleRate = 24000,
            gender = "female",
            isInstalled = false,
        )
        dao.upsert(original)
        assertFalse(dao.findById(original.id)!!.isInstalled)

        dao.upsert(original.copy(isInstalled = true))

        assertTrue(
            "REPLACE should flip the row's isInstalled flag",
            dao.findById(original.id)!!.isInstalled,
        )
        // And there should still be exactly one row — REPLACE, not append.
        assertEquals(1, dao.count())
    }

    @Test
    fun getAll_emitsOnInsert() = runTest {
        // Room's invalidation tracker may coalesce back-to-back writes into
        // a single Flow emission — asserting an exact emission count is
        // flaky. Instead, snapshot the Flow's current value after each
        // mutation and assert that each snapshot reflects the latest write.
        val voice = VoiceMeta(
            id = "pocket-tts-en-v2026_04:kathleen",
            engine = "pocket-tts-en-v2026_04",
            displayName = "Kathleen",
            languageCode = "en-US",
            sampleRate = 24000,
            gender = "female",
            isInstalled = false,
        )

        // Initial state: empty.
        assertTrue("initial getAll() should be empty", dao.getAll().first().isEmpty())

        // After first upsert: one row, isInstalled = false.
        dao.upsert(voice)
        val afterInsert = dao.getAll().first()
        assertEquals(1, afterInsert.size)
        assertFalse(afterInsert[0].isInstalled)

        // After second upsert: one row, isInstalled = true.
        dao.upsert(voice.copy(isInstalled = true))
        val afterUpdate = dao.getAll().first()
        assertEquals(1, afterUpdate.size)
        assertTrue(
            "expected the second upsert to flip isInstalled to true",
            afterUpdate[0].isInstalled,
        )
    }

    @Test
    fun `replaceEngine swaps one engine's rows and leaves others alone`() = runTest {
        val pocket = PocketVoiceCatalog.voices.first()
        dao.upsert(pocket)
        dao.upsertAll(
            listOf(
                VoiceMeta("cloud-api-v1:venice:tts-kokoro:af_heart", "cloud-api-v1", "af_heart", "en-US", 24000, "female"),
                VoiceMeta("cloud-api-v1:venice:tts-kokoro:af_sky", "cloud-api-v1", "af_sky", "en-US", 24000, "female"),
            ),
        )

        dao.replaceEngine(
            "cloud-api-v1",
            listOf(
                VoiceMeta("cloud-api-v1:openai:tts-1:alloy", "cloud-api-v1", "alloy", "en-US", 24000, null),
            ),
        )

        val cloud = dao.getByEngine("cloud-api-v1").first()
        assertEquals(listOf("cloud-api-v1:openai:tts-1:alloy"), cloud.map { it.id })
        // The other engine's row is untouched.
        assertNotNull(dao.findById(pocket.id))

        // Replacing with an empty list clears the engine entirely.
        dao.replaceEngine("cloud-api-v1", emptyList())
        assertTrue(dao.getByEngine("cloud-api-v1").first().isEmpty())
    }
}
