package app.marmalade.tts.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.ui.components.MarmaladeListItem
import app.marmalade.tts.ui.theme.depth

// -----------------------------------------------------------------------------
// Advanced settings — a leaf detail screen off Settings (nav bar hidden).
//
// Home of the knobs a first-run user shouldn't meet: the developer-engines
// toggle and (debug builds) the benchmark. Moved out of the main Settings
// page 2026-07-27 per Max — the main page keeps the everyday choices
// (appearance, system TTS, keepalive) and one "Advanced" row pointing here.
// The ONNX thread-count chips lived here until #157: threads are always auto
// now (EngineThreads), and Settings hides the row when this screen would be
// empty (the Play release build).
// -----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedSettingsScreen(
    onBack: () -> Unit,
    /** Null outside debug builds — the Benchmark row is hidden then. */
    onNavigateToBenchmark: (() -> Unit)? = null,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val showDeveloperEngines by viewModel.showDeveloperEngines.collectAsStateWithLifecycle()

    Scaffold(
        // Nested-Scaffold inset handoff — see SpeakScreen for the full note.
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        stringResource(R.string.settings_advanced),
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.settings_back),
                        )
                    }
                },
                windowInsets = WindowInsets(0),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
        ) {
            // Nothing for it to reveal in the Play build — see
            // EngineCatalog.developerModeRevealsAnything.
            val showDeveloperSection = EngineCatalog.developerModeRevealsAnything()
            if (showDeveloperSection) {
                DeveloperEnginesSection(
                    checked = showDeveloperEngines,
                    onCheckedChange = viewModel::setShowDeveloperEngines,
                )
            }

            if (onNavigateToBenchmark != null) {
                if (showDeveloperSection) HorizontalDivider(color = MaterialTheme.depth.line)
                BenchmarkSection(onClick = onNavigateToBenchmark)
            }
        }
    }
}

/**
 * Opt-in toggle for developer-only engines (the Pocket TTS clean-reference
 * build) and unreleased voice packs. Shown in debug and release builds alike
 * so an interested user can reveal them — the default differs (on in debug,
 * off in release), wired through
 * [app.marmalade.tts.data.SettingsRepository.showDeveloperEngines]. Not shown
 * at all in the Play build, where it would reveal nothing.
 */
@Composable
private fun DeveloperEnginesSection(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SectionHeader(stringResource(R.string.settings_developer))

    MarmaladeListItem(
        modifier = Modifier.toggleable(
            value = checked,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
        headlineContent = { Text(stringResource(R.string.settings_show_developer_engines)) },
        supportingContent = {
            Text(text = stringResource(R.string.settings_show_developer_engines_desc))
        },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = null)
        },
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.depth.page,
            trailingIconColor = MaterialTheme.depth.faint,
        ),
    )
}

/**
 * Debug-only entry point to the benchmark surface. Only shown when
 * `BuildConfig.DEBUG` (gated by AppRoot passing a non-null lambda).
 * Release builds never render this section.
 */
@Composable
private fun BenchmarkSection(onClick: () -> Unit) {
    SectionHeader(stringResource(R.string.settings_debug))

    MarmaladeListItem(
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick),
        headlineContent = { Text(stringResource(R.string.settings_benchmark)) },
        supportingContent = {
            Text(text = stringResource(R.string.settings_benchmark_desc))
        },
        trailingContent = {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
            )
        },
        colors = ListItemDefaults.colors(
            containerColor = MaterialTheme.depth.page,
            trailingIconColor = MaterialTheme.depth.faint,
        ),
    )
}

// Same local copy LicensesScreen keeps — SectionHeader is file-private
// per screen rather than shared, so screens stay self-contained. Orange in
// both modes: Max kept the orange section titles (#83 lab, C and L).
@Composable
private fun SectionHeader(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .semantics { heading() }
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 16.dp,
                bottom = 4.dp,
            ),
    )
}
