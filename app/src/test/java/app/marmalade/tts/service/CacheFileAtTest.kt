package app.marmalade.tts.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
