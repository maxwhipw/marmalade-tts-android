package app.marmalade.tts.ui.screen

import android.os.LocaleList
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.install.EngineDescriptor
import app.marmalade.tts.install.EngineInstaller
import app.marmalade.tts.install.FirstVoice
import app.marmalade.tts.install.FirstVoiceDownloads
import app.marmalade.tts.install.InstallState
import app.marmalade.tts.install.isUsableOnDisk
import app.marmalade.tts.ui.MarmaladeIcons
import app.marmalade.tts.ui.components.MarmaladeCard
import app.marmalade.tts.ui.onboarding.formatBytes
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.riseIn
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** The first-voice card's content: the engine it offers and that engine's install state. */
data class FirstVoicePromptUi(val engine: EngineDescriptor, val state: InstallState)

/**
 * Backs the first-voice card ([FirstVoice], #235): shown while no on-device
 * engine is installed, gone once one is.
 */
@HiltViewModel
class FirstVoicePromptViewModel internal constructor(
    /** An engine's install state ([EngineInstaller.state]). */
    stateOf: (engineName: String) -> Flow<InstallState>,
    private val downloads: FirstVoiceDownloads,
    systemLanguage: () -> String?,
) : ViewModel() {

    @Inject
    constructor(installer: EngineInstaller, downloads: FirstVoiceDownloads) :
        this(installer::state, downloads, { LocaleList.getDefault()[0]?.language })

    private val engine: EngineDescriptor = FirstVoice.engineFor(systemLanguage())

    /** Null while some engine is installed. */
    val ui: StateFlow<FirstVoicePromptUi?> = combine(EngineCatalog.all.map { stateOf(it.name) }) { states ->
        val byName = EngineCatalog.all.map { it.name }.zip(states.toList()).toMap()
        if (!FirstVoice.needed { byName[it]?.isUsableOnDisk == true }) {
            null
        } else {
            FirstVoicePromptUi(engine, byName[engine.name] ?: InstallState.NotInstalled)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun download() = downloads.download(engine.name)
}

/**
 * The first-voice card at the top of Speak: the phone has no voice, so
 * Marmalade can't speak; one tap downloads Pocket for the system language
 * (English where Pocket has no model for it), its size stated first. [hidden]
 * while the voices-changed card already offers a download, so the two don't
 * ask twice.
 */
@Composable
fun FirstVoicePrompt(
    hidden: Boolean,
    modifier: Modifier = Modifier,
    viewModel: FirstVoicePromptViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val shown = remember { LastFirstVoice() }
    ui?.let { shown.ui = it }
    AnimatedVisibility(visible = ui != null && !hidden, enter = riseIn(), exit = MarmaladeMotion.collapse) {
        Box(modifier) {
            (ui ?: shown.ui)?.let { FirstVoicePromptContent(it, onDownload = viewModel::download) }
        }
    }
}

private class LastFirstVoice { var ui: FirstVoicePromptUi? = null }

/** [engine]'s language named in the app's own language: "English", "anglais". */
@Composable
internal fun languageNameOf(engine: EngineDescriptor): String {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    return languageName(engine, locale)
}

internal fun languageName(engine: EngineDescriptor, inLocale: Locale): String =
    Locale.forLanguageTag(engine.languageCodes.first()).getDisplayLanguage(inLocale)

@Composable
internal fun FirstVoicePromptContent(ui: FirstVoicePromptUi, onDownload: () -> Unit) {
    val language = languageNameOf(ui.engine)
    MarmaladeCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = MarmaladeIcons.Speak,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.first_voice_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.first_voice_body, language, formatBytes(ui.engine.archive.sizeBytes)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            when (val state = ui.state) {
                is InstallState.Downloading, is InstallState.Extracting -> InstallProgress(state)
                else -> {
                    if (state is InstallState.Failed) {
                        Text(
                            text = installFailureText(state),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Button(onClick = onDownload) {
                        Text(stringResource(R.string.first_voice_download, language))
                    }
                }
            }
        }
    }
}
