package app.marmalade.tts.ui.screen

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.data.db.VoiceMeta
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.reader.SharedUrlDetector
import app.marmalade.tts.ui.MarmaladeIcons
import app.marmalade.tts.ui.components.LiveDot
import app.marmalade.tts.ui.components.Persona
import app.marmalade.tts.ui.components.PersonaSheet
import app.marmalade.tts.ui.components.WorkingDots
import app.marmalade.tts.ui.intent.ShareIntentActivity
import app.marmalade.tts.ui.theme.LocalWordmarkColor
import app.marmalade.tts.ui.theme.MarmaladeMotion
import app.marmalade.tts.ui.theme.Wordmark
import app.marmalade.tts.ui.theme.depth
import app.marmalade.tts.ui.theme.riseIn
import app.marmalade.tts.ui.theme.softShadow

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   User types in the OutlinedTextField
//     │
//     ▼
//   SpeakViewModel.onTextChanged(value)
//     │
//     ▼
//   SpeakViewModel.text (StateFlow<String>) ──► OutlinedTextField value param
//
//   User taps "Open web reader" (the button's label while the box holds
//   only a link, #400)
//     │
//     ▼
//   ShareIntentActivity (ACTION_SEND to ourselves) ──► the reader, exactly
//   as for a shared link
//
//   User taps "Speak"
//     │
//     ▼
//   SpeakViewModel.speak()
//     │
//     ├── Synthesizer.speak(text, voiceId)
//     │     │
//     │     └── MarmaladeSynthService → the voice's engine + AudioTrack playback
//     │
//     ▼
//   SpeakViewModel.playbackState ──► mascot drawable, status text, button enable
//
//   User taps voice chip OR top-bar Voices icon
//     │
//     ▼
//   onNavigateToVoices()  ──► AppRoot routes to VoicePickerScreen
//
//   User taps an alias chip
//     │
//     ▼
//   SpeakViewModel.applyAlias(id)          (alias UUID, not display name)
//     │
//     ├── VoiceAliasDao.findById ─► alias row
//     ├── SettingsRepository.setDefaultVoiceId(alias.voiceId)
//     └── activeAlias = id  ──► the row's name + the sheet's tick
//
//   User taps a voice manually in the picker
//     │
//     ▼
//   defaultVoiceId emits a value ≠ the one applyAlias set
//     │
//     ▼
//   SpeakViewModel clears activeAlias ──► row falls back to the voice
//
//   User taps "Create alias" trailing chip
//     │
//     ▼
//   onNavigateToAliases()  ──► alias editor screen (AliasScreen)
//
//   User taps "Tap to install <engine>" when the model is missing
//     │
//     ▼
//   onNavigateToEngines()  ──► engine installer screen (EnginesScreen)
//
//   v0.1.8 note: Engines / Aliases / Settings are top-level destinations
//   on the bottom NavigationBar; the old overflow DropdownMenu in this
//   top app bar is gone. The Voices IconButton and these inline nav
//   affordances stay — they're action-in-context, not duplicate nav.
// -----------------------------------------------------------------------------

/**
 * Primary screen — the user's "type something, hear it spoken" surface.
 *
 * Layout (top to bottom):
 *  - Top app bar: "marmalade tts" wordmark. No trailing action.
 *  - The one-time "voices changed" card, only after voices were removed (#170).
 *  - Mascot (~64dp) — `mascot_speaking` while a load or playback is in
 *    flight, `mascot_happy` otherwise.
 *  - OutlinedTextField, multi-line (~5 lines visible).
 *  - CurrentVoiceRow — names the persona in play; opens PersonaSheet.
 *  - "Speak" Button — disabled when text is blank or model isn't installed;
 *    "Open web reader" while the box holds only a link (#400), "Stop" while
 *    speaking.
 *  - Status line below the button mirroring the ViewModel state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeakScreen(
    onNavigateToVoices: () -> Unit,
    onNavigateToEngines: () -> Unit,
    onNavigateToAliases: () -> Unit,
    onChooseVoiceInstead: (VoiceChangeLine) -> Unit,
    viewModel: SpeakViewModel = hiltViewModel(),
) {
    val text by viewModel.text.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val currentVoice by viewModel.currentVoice.collectAsStateWithLifecycle()
    val personas by viewModel.personas.collectAsStateWithLifecycle()
    val currentPersona by viewModel.currentPersona.collectAsStateWithLifecycle()
    var sheetOpen by rememberSaveable { mutableStateOf(false) }

    // Re-entering the screen (e.g. back from Settings → Engines after an
    // install) re-probes a stuck ModelMissing banner — see the kdoc on
    // onScreenEntered for why no flow catches this case.
    LaunchedEffect(Unit) { viewModel.onScreenEntered() }

    // Loading (cold engine paging in) is Speaking's twin for every control:
    // work the user asked for is in flight, and Stop must stay reachable so
    // a slow load can be abandoned. Only the status line tells them apart.
    val isSpeaking = playbackState is PlaybackState.Speaking ||
        playbackState is PlaybackState.Loading
    val isModelMissing = playbackState is PlaybackState.ModelMissing
    // Nothing in play can speak (#364): no alias with a voice, and the stored
    // voice's engine isn't here. The row says "No voice", Speak is off, and
    // the install link shows at once instead of after a failed tap.
    val noVoice = currentPersona?.hasVoice == false

    // The bar shows the wordmark, not a title (Max, 2026-08-09), so the
    // screen names itself to TalkBack as a pane, with no visible text (#352).
    val paneName = stringResource(R.string.speak_nav_speak)
    Scaffold(
        modifier = Modifier.semantics { paneTitle = paneName },
        // Nested-Scaffold inset handoff: AppRoot's outer Scaffold already
        // consumes the status-bar inset, so this inner Scaffold and its
        // TopAppBar must opt out — otherwise the top app bar adds a second
        // status-bar's worth of padding inside itself and renders at ~2×
        // the expected height. Same pattern marmalade-android uses on every
        // per-screen Scaffold. See AppRoot.kt for the outer Scaffold.
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                // Brand wordmark per marmalade-design-scheme-v0: always
                // lowercase, Momo Trust Display 600 (synthesised: see
                // Wordmark), orange in light / cream in dark
                // (LocalWordmarkColor carries the mode-aware swap).
                title = {
                    Text(
                        text = stringResource(R.string.speak_wordmark),
                        fontFamily = Wordmark,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 22.sp,
                        color = LocalWordmarkColor.current,
                        // Brand wordmark, not a screen title — cosmetic like
                        // the mascot, so no TalkBack stop (Max, 2026-08-09).
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                },
                windowInsets = WindowInsets(0),
                // No trailing action. The voice row below reaches the picker
                // and names what it will do; an unlabelled list glyph in the
                // bar was a second route to the same place that looked like
                // a menu.
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                // Landscape (and large font scales) leave less height than the
                // column needs; without this the Speak button and status line
                // sit below the fold with no way to reach them.
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(8.dp))

            // The one-time "voices changed" card (#170), first thing after an
            // update that moved the user's voices off removed ones. Speak
            // offers no download (#270, Max 2026-11-27): setup, the Engines
            // tab and opted-in automatic updates are the only ways one starts.
            VoiceChangeCard(
                onChooseVoice = onChooseVoiceInstead,
                modifier = Modifier.padding(bottom = 16.dp),
            )

            // Small animated mascot — the drawable crossfades with playback
            // state.
            Crossfade(
                targetState = isSpeaking,
                animationSpec = MarmaladeMotion.base(),
                label = "mascot",
            ) { speaking ->
                Image(
                    painter = painterResource(
                        id = if (speaking) R.drawable.mascot_speaking else R.drawable.mascot_happy,
                    ),
                    // Decorative: the status line below says whether we're
                    // speaking, so the mascot is a redundant first swipe stop.
                    contentDescription = null,
                    modifier = Modifier.size(64.dp),
                )
            }

            Spacer(Modifier.height(16.dp))

            // The semantics description names the field's purpose for
            // TalkBack — the visible floating label alone read bare
            // (Max, 2026-08-09). TalkBack announces it as the field's
            // name, then the current value, then "edit box".
            val speakFieldCd = stringResource(R.string.speak_text_field_cd)
            OutlinedTextField(
                value = text,
                onValueChange = viewModel::onTextChanged,
                label = { Text(stringResource(R.string.speak_text_field_label)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp)
                    .semantics { contentDescription = speakFieldCd },
                minLines = 5,
                maxLines = 8,
            )

            Spacer(Modifier.height(16.dp))

            // One row naming what will be heard; tap opens the sheet. This
            // replaced a voice chip plus a wrapping row of alias chips —
            // two chip languages doing one job, whose height grew with the
            // number of personas. This row's height never changes.
            CurrentVoiceRow(
                persona = currentPersona,
                onClick = { sheetOpen = true },
            )

            Spacer(Modifier.height(16.dp))

            // While speaking, the same button becomes a Stop affordance so
            // the user can interrupt long synth + playback (Pocket Bible
            // chapter, slow chunk). When idle, requires non-blank text and
            // a present engine; while speaking it stays enabled regardless
            // so cancel is always reachable.
            // A box holding only a link opens it in the reader instead (#400),
            // which needs no engine: the reader says what's missing itself.
            val link = remember(text) { SharedUrlDetector.findBareLink(text) }
            val context = LocalContext.current
            Button(
                onClick = {
                    when {
                        isSpeaking -> viewModel.cancel()
                        link != null -> context.startActivity(ShareIntentActivity.shareOf(context, link))
                        else -> viewModel.speak()
                    }
                },
                enabled = isSpeaking || link != null ||
                    (text.isNotBlank() && !isModelMissing && !noVoice),
                modifier = Modifier.fillMaxWidth(),
            ) {
                SpeakButtonLabel(
                    when {
                        isSpeaking -> R.string.speak_button_stop
                        link != null -> R.string.speak_button_open_reader
                        else -> R.string.speak_button_speak
                    },
                )
            }

            Spacer(Modifier.height(12.dp))

            // Status line — single source of truth for "what's going on."
            // A new status rises in as the old one fades (#83). Keyed on the
            // state's kind, so a Loading for another engine or a new error
            // message updates in place rather than replaying the rise.
            // With no voice the engine isn't the stored voice's to name: any
            // engine gives the user a voice, so the link says "a TTS engine".
            val installCta = installCtaFor(currentVoice.takeUnless { noVoice })
            val statusEnter = riseIn(MarmaladeMotion.BASE_MS)
            AnimatedContent(
                targetState = if (noVoice && playbackState is PlaybackState.Idle) PlaybackState.ModelMissing else playbackState,
                transitionSpec = { statusEnter togetherWith MarmaladeMotion.fadeExit },
                contentKey = { it::class },
                label = "status",
                modifier = Modifier.fillMaxWidth(),
            ) { state ->
                Box(modifier = Modifier.fillMaxWidth()) {
                    if (state is PlaybackState.ModelMissing) {
                        // Make the missing-engine state actionable: a text button
                        // that routes the user straight to the Engines screen.
                        TextButton(
                            onClick = onNavigateToEngines,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        ) {
                            Text(
                                text = installCta,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center,
                            )
                        }
                    } else {
                        // Composed only when there is something to say: the Idle
                        // state's empty string used to leave an empty-but-focusable
                        // TalkBack target under the Speak button (Max, 2026-08-09).
                        // Appearing with liveRegion still announces the new status.
                        val status = statusText(state, installCta)
                        if (status.isNotEmpty()) {
                            StatusLine(state, status)
                        }
                    }
                }
            }
        }
    }

    if (sheetOpen) {
        PersonaSheet(
            personas = personas,
            activeId = currentPersona?.takeIf { it.hasVoice }?.id,
            onPick = viewModel::applyAlias,
            onPickVoice = onNavigateToVoices,
            onCreate = onNavigateToAliases,
            onDismiss = { sheetOpen = false },
        )
    }
}

/**
 * The Speak button's label, crossfading between its three wordings. The
 * longest one, "Open web reader", takes two lines on a narrow screen at the
 * largest font sizes, so its height is held at all times: a paste never
 * resizes the button (#400).
 */
@Composable
private fun SpeakButtonLabel(@StringRes label: Int) {
    Box(contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.speak_button_open_reader),
            textAlign = TextAlign.Center,
            // Only holds the height: not drawn, not in the accessibility tree.
            modifier = Modifier
                .fillMaxWidth()
                .alpha(0f)
                .clearAndSetSemantics {},
        )
        Crossfade(
            targetState = label,
            animationSpec = MarmaladeMotion.base(),
            label = "speakLabel",
        ) { shown ->
            Text(
                text = stringResource(shown),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * One status message, centred. Speaking leads with a pulsing live dot and a
 * cold engine load with the working dots; both are decoration, so only the
 * text carries semantics (and the live region that announces it).
 */
@Composable
private fun StatusLine(state: PlaybackState, status: String) {
    val color = when (state) {
        is PlaybackState.Error -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The marks are the lab's peach running dot (tertiary: peach in
        // dark, deep amber in light), small beside the text.
        when (state) {
            is PlaybackState.Speaking -> {
                LiveDot()
                Spacer(Modifier.width(8.dp))
            }
            is PlaybackState.Loading -> {
                WorkingDots(dotSize = 5.dp, announce = false)
                Spacer(Modifier.width(8.dp))
            }
            else -> Unit
        }
        Text(
            text = status,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .weight(1f, fill = false)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/**
 * The single control that names the current persona and opens the picker.
 *
 * 56 dp, one tap target, reads left to right: who, then what they sound
 * like, then whether it needs the network. Fixed height regardless of how
 * many personas exist — the property the chip row did not have.
 *
 * It sits on the raised step of the surface ramp (#83): the highest fill,
 * a hairline edge and the soft card shadow, so it reads as the one thing on
 * the page you can pick up.
 */
@Composable
private fun CurrentVoiceRow(
    persona: Persona?,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    val depth = MaterialTheme.depth
    Surface(
        onClick = onClick,
        shape = shape,
        color = depth.raised,
        border = BorderStroke(1.dp, depth.line2),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .softShadow(depth.cardShadow, shape),
    ) {
        Row(
            // fillMaxWidth, not fillMaxSize: the Surface's height is now a
            // minimum, so a filling Row would stretch to the whole column.
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A speaker, not a person avatar: an avatar implies personas
            // can carry an image (they can't) and says nothing about what
            // the row does. No colored circle behind it either.
            Icon(
                imageVector = MarmaladeIcons.Speak,
                contentDescription = null,
                tint = depth.faint,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    // Null only on the very first frame, before either flow
                    // has emitted. An em dash beats an empty row jumping.
                    // A voice that can't speak isn't named (#364): the alias
                    // cards' and the sheet's "No voice" stands in.
                    text = when {
                        persona == null -> stringResource(R.string.speak_persona_unresolved)
                        !persona.hasVoice -> stringResource(R.string.alias_empty_no_voice)
                        else -> persona.name
                    },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (persona != null && persona.hasVoice) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = persona.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (persona.isCloud) {
                            Spacer(Modifier.width(5.dp))
                            CloudMark()
                        }
                    }
                }
            }
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = stringResource(R.string.speak_change_voice),
                tint = depth.faint,
            )
        }
    }
}

/**
 * The cloud glyph. One composable so the Speak row and the Aliases
 * screen's "Cloud" chip cannot drift into meaning different things.
 */
@Composable
fun CloudMark(
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    /** Null where neighbouring text already says "Cloud". */
    contentDescription: String? = stringResource(R.string.speak_cloud_voice_desc),
) {
    Icon(
        imageVector = MarmaladeIcons.Cloud,
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(14.dp),
    )
}

// Idle says nothing. "Ready" was permanent furniture that carried no
// information — the enabled Speak button already says the app is ready,
// and a line that never changes stops being read, which costs the states
// that DO matter their glance value. The Box keeps its height reserved so
// nothing below shifts when a real message arrives.
@Composable
private fun statusText(state: PlaybackState, installCta: String): String = when (state) {
    is PlaybackState.Idle -> ""
    is PlaybackState.Loading -> stringResource(R.string.speak_status_loading, state.engineDisplayName)
    is PlaybackState.Speaking -> stringResource(R.string.speak_status_speaking)
    is PlaybackState.ModelMissing -> installCta
    is PlaybackState.Error -> stringResource(state.messageRes)
}

/**
 * Build the "Tap to install <engine>" call-to-action for the model-missing
 * state. Resolves the engine from the currently-selected voice via
 * [EngineCatalog] so the copy stays correct when the user switches between
 * engines' voices. Falls back to a neutral "a TTS engine" label
 * when no voice is resolved yet (initial-load flicker) or the engine
 * isn't in the catalog (would be a bug, but the neutral copy is safe).
 */
@Composable
private fun installCtaFor(voice: VoiceMeta?): String {
    // The missing engine with its language ("Pocket TTS English", #370).
    val displayName = voice?.engine
        ?.let { EngineCatalog.byName(it)?.fullName }
    return if (displayName != null) {
        stringResource(R.string.speak_install_cta_engine, displayName)
    } else {
        stringResource(R.string.speak_install_cta_generic)
    }
}
