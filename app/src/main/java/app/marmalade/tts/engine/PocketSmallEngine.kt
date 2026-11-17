package app.marmalade.tts.engine

import android.content.Context
import app.marmalade.tts.data.SettingsRepository
import app.marmalade.tts.data.SmallPocket
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Small Pocket ([SmallPocket], #219): the production [PocketEngine] over a
 * small English model's download, whatever its size (the size's differences
 * are all in its `bundle.json`). It never runs a voice encoder and won't load
 * a download that holds one.
 */
@Singleton
class PocketSmallEngine @Inject constructor(
    @ApplicationContext ctx: Context,
    settingsRepository: SettingsRepository,
) : PocketEngine(ctx, settingsRepository, SmallPocket.ENGINE, encodesVoices = false)
