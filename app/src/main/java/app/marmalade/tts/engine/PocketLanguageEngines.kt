package app.marmalade.tts.engine

import android.content.Context
import app.marmalade.tts.data.PocketLanguages
import app.marmalade.tts.data.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One [PocketEngine] per Pocket language (#68, [PocketLanguages]), in catalog
 * order. A holder rather than six bindings: they differ only in the engine
 * name, and [EngineRegistry] is the one place that hands them out by name.
 * An engine holds nothing until its first load.
 */
@Singleton
class PocketLanguageEngines @Inject constructor(
    @ApplicationContext ctx: Context,
    settingsRepository: SettingsRepository,
) {
    val all: List<PocketEngine> = PocketLanguages.all.map { PocketEngine(ctx, settingsRepository, it.engine) }
}
