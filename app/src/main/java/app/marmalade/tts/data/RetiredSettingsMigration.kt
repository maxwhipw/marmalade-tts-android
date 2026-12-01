package app.marmalade.tts.data

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey

/**
 * Drops settings a release retired, so a value nobody can see or change any
 * more doesn't keep steering the app. DataStore runs it before the first read
 * on every start, and it only writes while a retired key is still present, so
 * in effect it runs once per install.
 *
 * - `intra_op_threads` (#157): the manual ONNX thread count. Threads are
 *   always auto now ([app.marmalade.tts.engine.EngineThreads]).
 * - `baked_default_seeded`: whether the built-in Kitten voice had been set
 *   as the default; nothing has read it since the APK stopped carrying a
 *   voice (#112).
 */
internal object RetiredSettingsMigration : DataMigration<Preferences> {

    private val retiredKeys: List<Preferences.Key<*>> = listOf(
        intPreferencesKey("intra_op_threads"),
        booleanPreferencesKey("baked_default_seeded"),
    )

    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        retiredKeys.any { it in currentData }

    override suspend fun migrate(currentData: Preferences): Preferences =
        currentData.toMutablePreferences().apply { retiredKeys.forEach { remove(it) } }.toPreferences()

    override suspend fun cleanUp() = Unit
}
