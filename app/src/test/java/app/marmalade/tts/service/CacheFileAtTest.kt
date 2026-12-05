package app.marmalade.tts.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** ACTION_SPEAK's text file must be one of our own cache files (#312 cleanup). */
class CacheFileAtTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun `only a file inside the cache folder is accepted`() {
        val root = tempFolder.newFolder()
        val cache = File(root, "cache").apply { mkdirs() }
        val ours = File(cache, "speak-1.txt").apply { writeText("hi") }

        assertEquals(ours.canonicalFile, MarmaladeSynthService.cacheFileAt(cache, ours.path))
        assertNull("climbs out with ..", MarmaladeSynthService.cacheFileAt(cache, "${cache.path}/../files/secret.txt"))
        assertNull("a sibling sharing the prefix", MarmaladeSynthService.cacheFileAt(cache, "${root.path}/cache2/x.txt"))
        assertNull("the folder itself", MarmaladeSynthService.cacheFileAt(cache, cache.path))
    }

    /** Fa L11: a process that died before the service read them left the user's text in the cache. */
    @Test
    fun `orphaned text and cloud audio files an hour old are swept, fresh ones and others kept`() {
        val cache = tempFolder.newFolder()
        val now = 10L * 60 * 60_000
        fun file(name: String, ageMin: Long) = File(cache, name).apply {
            writeText("x")
            setLastModified(now - ageMin * 60_000)
        }
        val oldText = file("speak-3.txt", 61)
        val oldAudio = file("cloud-audio123.bin", 90)
        val freshText = file("speak-4.txt", 1)
        val otherOld = file("image_cache.bin", 600)

        MarmaladeSynthService.sweepOrphanedTextFiles(cache, now)

        assertFalse(oldText.exists())
        assertFalse(oldAudio.exists())
        assertTrue(freshText.exists())
        assertTrue(otherOld.exists())
    }
}
