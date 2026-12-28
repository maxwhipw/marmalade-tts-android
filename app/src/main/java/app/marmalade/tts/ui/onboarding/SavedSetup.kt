package app.marmalade.tts.ui.onboarding

import android.os.Bundle

/**
 * What setup needs to go on after Android killed the app in the background
 * (#390): the system-settings steps send the user out of the app, and a phone
 * short of memory may kill it meanwhile. [OnboardingViewModel] saves it in its
 * SavedStateHandle. What the phone itself knows (engines on disk, aliases,
 * permissions) isn't here: the ViewModel and the steps read it again.
 */
internal data class SavedSetup(
    val step: OnboardingStep,
    /** Setup in upgrader mode ([OnboardingViewModel.startUpgrade]). */
    val upgrader: Boolean,
    /** The ticked engines, and those the user ticked or unticked themselves. */
    val selected: Set<String>,
    val toggled: Set<String>,
    /** The recommended engines [selected] was ticked by; null before the phone check answered. */
    val recommended: List<String>?,
    /** The step the voice step's Back returns to. */
    val voiceStepFrom: OnboardingStep,
    /** The step setup went on from without a voice (#145), null when it didn't. */
    val withoutVoiceFrom: OnboardingStep?,
    /** The voice the user tapped in the voice step. */
    val pickedVoiceId: String?,
) {
    fun toBundle() = Bundle().apply {
        putString(STEP, step.name)
        putBoolean(UPGRADER, upgrader)
        putStringArrayList(SELECTED, ArrayList(selected))
        putStringArrayList(TOGGLED, ArrayList(toggled))
        putStringArrayList(RECOMMENDED, recommended?.let { ArrayList(it) })
        putString(VOICE_STEP_FROM, voiceStepFrom.name)
        putString(WITHOUT_VOICE_FROM, withoutVoiceFrom?.name)
        putString(PICKED_VOICE, pickedVoiceId)
    }

    companion object {
        /** Its key in the SavedStateHandle. */
        const val KEY = "setup"

        private const val STEP = "step"
        private const val UPGRADER = "upgrader"
        private const val SELECTED = "selected"
        private const val TOGGLED = "toggled"
        private const val RECOMMENDED = "recommended"
        private const val VOICE_STEP_FROM = "voice_step_from"
        private const val WITHOUT_VOICE_FROM = "without_voice_from"
        private const val PICKED_VOICE = "picked_voice"

        /** Null for an empty [bundle] (setup was done), or a step this version doesn't have. */
        fun from(bundle: Bundle): SavedSetup? {
            return SavedSetup(
                step = bundle.step(STEP) ?: return null,
                upgrader = bundle.getBoolean(UPGRADER),
                selected = bundle.getStringArrayList(SELECTED).orEmpty().toSet(),
                toggled = bundle.getStringArrayList(TOGGLED).orEmpty().toSet(),
                recommended = bundle.getStringArrayList(RECOMMENDED),
                voiceStepFrom = bundle.step(VOICE_STEP_FROM) ?: return null,
                withoutVoiceFrom = bundle.step(WITHOUT_VOICE_FROM),
                pickedVoiceId = bundle.getString(PICKED_VOICE),
            )
        }

        /** Steps are stored by name: an update may come between the save and the restore. */
        private fun Bundle.step(key: String): OnboardingStep? =
            getString(key)?.let { name -> OnboardingStep.entries.firstOrNull { it.name == name } }
    }
}
