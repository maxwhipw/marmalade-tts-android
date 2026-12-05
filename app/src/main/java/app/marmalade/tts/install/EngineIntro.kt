package app.marmalade.tts.install

import androidx.annotation.StringRes
import app.marmalade.tts.BuildConfig
import app.marmalade.tts.data.HiddenLanguages
import app.marmalade.tts.data.SharedVoices
import app.marmalade.tts.data.SmallPocket
import app.marmalade.tts.engine.pocket.PocketVoiceFiles

/**
 * What an engine's card, its install and details dialogs and its engine page
 * say about it ([EngineDescriptor.intro]).
 */
sealed interface EngineIntro {

    /** A one-line tagline on the card; a paragraph in the dialogs and on the page. */
    data class Pitch(@StringRes val taglineRes: Int, @StringRes val descriptionRes: Int) : EngineIntro

    /**
     * One credit line, followed by the engine's voice count ([EngineVoiceCount]),
     * in all four places (#301, Max 2026-12-05: the Pocket engines make no
     * claim about what they speak or how well, just who made the model).
     */
    data class Credit(@StringRes val creditRes: Int) : EngineIntro
}

/**
 * How many voices a user of this build is offered on a Pocket engine (#301):
 * what its voice list shows, computed from the catalog so it never goes stale.
 * [PocketVoiceFiles.offeredKeys] is the same set the pickers and system TTS
 * list from, so it already leaves out withheld voices
 * ([app.marmalade.tts.data.VoiceLibraryData.withheld]), voices of other
 * languages and German's held-back ones ([SharedVoices.offers]). On top of
 * that, an engine this build never lists offers none: an `fdroidOnly` engine
 * on Play and a hidden language's ([HiddenLanguages]). It counts what the
 * catalog offers, not what is downloaded: a v35+ download speaks every voice
 * its engine offers (#241).
 */
object EngineVoiceCount {

    /** [offeredKeys] is for tests; the default is the catalog. */
    fun of(
        engine: EngineDescriptor,
        flavor: String = BuildConfig.FLAVOR,
        offeredKeys: (String) -> Set<String> = PocketVoiceFiles::offeredKeys,
    ): Int {
        require(engine.name == SmallPocket.ENGINE || engine.name in SharedVoices.engines) {
            "${engine.name} is not a Pocket engine"
        }
        if (flavor == "play" && engine.fdroidOnly) return 0
        if (HiddenLanguages.hidesEngine(engine.name)) return 0
        return offeredKeys(engine.name).size
    }
}
