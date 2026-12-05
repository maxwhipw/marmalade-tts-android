package app.marmalade.tts.data.db

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4 Fa L6: the database builder keeps `fallbackToDestructiveMigration()`
 * for databases from before 1.0.0-beta.1 (v10), which have no path (no 9 → 10,
 * see `AppModule`). The same fallback would silently wipe every alias, route
 * and effect if a later version shipped without its migration. Room exports
 * each version's schema under `app/schemas/` when it compiles, so the newest
 * file is the database's version: every step up to it from v10 needs its
 * migration.
 */
class MigrationChainTest {

    @Test
    fun `every version from v10 to the newest schema has its migration`() {
        val versions = File("schemas/${MarmaladeDb::class.java.name}").list().orEmpty()
            .mapNotNull { it.removeSuffix(".json").toIntOrNull() }
        assertTrue("no exported schemas found", versions.isNotEmpty())
        val steps = MIGRATIONS.associate { it.startVersion to it.endVersion }
        for (version in FIRST_WITH_A_PATH until versions.max()) {
            assertEquals("no migration from v$version", version + 1, steps[version])
        }
    }

    private companion object {
        /** 1.0.0-beta.1's database version: every install from it on keeps its data. */
        const val FIRST_WITH_A_PATH = 10
    }
}
