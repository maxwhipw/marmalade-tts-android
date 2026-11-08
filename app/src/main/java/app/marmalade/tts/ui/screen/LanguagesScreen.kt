package app.marmalade.tts.ui.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.R
import app.marmalade.tts.install.EngineCatalog
import app.marmalade.tts.lang.LanguageSource
import app.marmalade.tts.lang.UserLanguage
import app.marmalade.tts.lang.UserLanguageRepository
import app.marmalade.tts.lang.UserLanguages
import app.marmalade.tts.ui.components.languageName
import app.marmalade.tts.ui.components.nativeLanguageName
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   setup's engine step ("Change") ─┐
//   Engines tab ("Change") ─────────┴─► LanguagesScreen(onDone)
//     │
//     ├── rows     ◄── UserLanguageRepository.rows (Android's signals + the
//     │                user's edits, UserLanguages.rows)
//     ├── pickable ◄── the languages the offered engines speak natively,
//     │                minus the rows
//     └── actions ──► setTicked / remove / add → the edits in DataStore;
//                     the engine lists read them back through
//                     UserLanguageRepository.languages
// -----------------------------------------------------------------------------

/** ViewModel for [LanguagesScreen]. */
@HiltViewModel
class LanguagesViewModel @Inject constructor(
    private val languages: UserLanguageRepository,
) : ViewModel() {

    val rows: StateFlow<List<UserLanguage>> = languages.rows
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Languages to add: those an offered engine speaks natively and the list lacks. */
    val pickable: StateFlow<List<String>> = rows
        .map { rows -> pickableCodes(rows.mapTo(HashSet()) { it.code }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setTicked(code: String, ticked: Boolean) {
        viewModelScope.launch { languages.setTicked(code, ticked) }
    }

    fun remove(code: String) {
        viewModelScope.launch { languages.remove(code) }
    }

    fun add(code: String) {
        viewModelScope.launch { languages.add(code) }
    }

    companion object {
        /**
         * The picker's languages (#155: only languages the app has an engine
         * for), by their own names; Latin scripts sort first.
         */
        fun pickableCodes(listed: Set<String>): List<String> =
            EngineCatalog.visibleTo(showDeveloper = false)
                .flatMap { it.languageCodes }
                .map(UserLanguages::code)
                .distinct()
                .filter { it !in listed }
                .sortedBy(::nativeLanguageName)
    }
}

/**
 * "Languages you speak" (#155, the lab's option (a), STT #103's L1 list):
 * the user's languages, prefilled from the phone and keyboards, with where
 * each came from; tick, untick, add and remove. The engine lists in setup
 * and on the Engines tab show engines for the ticked ones. Changes save as
 * they're made; Done and Back just leave. "Add a language" opens the picker
 * on the same screen.
 *
 * @param ownsInsets False under AppRoot's Scaffold, which owns the bars;
 *        true where setup hosts it full screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LanguagesScreen(
    onDone: () -> Unit,
    ownsInsets: Boolean = false,
    viewModel: LanguagesViewModel = hiltViewModel(),
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val pickable by viewModel.pickable.collectAsStateWithLifecycle()
    var picking by rememberSaveable { mutableStateOf(false) }

    BackHandler { if (picking) picking = false else onDone() }

    Scaffold(
        contentWindowInsets = if (ownsInsets) ScaffoldDefaults.contentWindowInsets else WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        stringResource(if (picking) R.string.languages_add else R.string.languages_title),
                        modifier = Modifier.semantics { heading() },
                    )
                },
                windowInsets = if (ownsInsets) TopAppBarDefaults.windowInsets else WindowInsets(0),
                navigationIcon = {
                    IconButton(onClick = { if (picking) picking = false else onDone() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.engines_back))
                    }
                },
            )
        },
        bottomBar = {
            if (!picking) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (ownsInsets) Modifier.navigationBarsPadding() else Modifier)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(onClick = onDone) { Text(stringResource(R.string.languages_done)) }
                }
            }
        },
    ) { padding ->
        if (picking) {
            LanguagePicker(
                codes = pickable,
                onPick = { code ->
                    viewModel.add(code)
                    picking = false
                },
                modifier = Modifier.padding(padding),
            )
        } else {
            LanguageList(
                rows = rows,
                canAdd = pickable.isNotEmpty(),
                onTick = viewModel::setTicked,
                onRemove = viewModel::remove,
                onAdd = { picking = true },
                modifier = Modifier.padding(padding),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguageList(
    rows: List<UserLanguage>,
    canAdd: Boolean,
    onTick: (String, Boolean) -> Unit,
    onRemove: (String) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui = LocalConfiguration.current.locales[0]
    val main = rows.firstOrNull { it.ticked }?.code
    LazyColumn(modifier.fillMaxSize()) {
        item(key = "intro") {
            Text(
                text = stringResource(R.string.languages_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 8.dp),
            )
        }
        items(rows, key = { it.code }) { row ->
            val name = languageName(row.code, ui)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = row.ticked,
                        enabled = row.canUntick,
                        role = Role.Checkbox,
                        onValueChange = { onTick(row.code, it) },
                    )
                    .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.Top,
            ) {
                // The row is the toggle; the box only shows it.
                Checkbox(checked = row.ticked, onCheckedChange = null, enabled = row.canUntick, modifier = Modifier.padding(12.dp))
                Column(
                    Modifier
                        .weight(1f)
                        .padding(top = 10.dp),
                ) {
                    Text(name, style = MaterialTheme.typography.bodyLarge)
                    val own = nativeLanguageName(row.code)
                    if (own != name) {
                        Text(own, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (row.code == main) {
                        Text(
                            stringResource(R.string.languages_main),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (LanguageSource.PHONE in row.sources) SourceTag(stringResource(R.string.languages_source_phone))
                        if (LanguageSource.KEYBOARD in row.sources) SourceTag(stringResource(R.string.languages_source_keyboard))
                        if (LanguageSource.ADDED in row.sources) SourceTag(stringResource(R.string.languages_source_added), byYou = true)
                    }
                }
                if (row.removable) {
                    IconButton(onClick = { onRemove(row.code) }) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.languages_remove, name))
                    }
                }
            }
        }
        if (canAdd) {
            item(key = "add") {
                TextButton(onClick = onAdd, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(12.dp))
                    Text(stringResource(R.string.languages_add), fontWeight = FontWeight.SemiBold)
                }
            }
        }
        item(key = "notes") {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Note(stringResource(R.string.languages_futo_note))
                Note(stringResource(R.string.languages_phone_unchanged))
            }
        }
    }
}

/** Where a language came from: Phone language, Keyboard, Added by you. */
@Composable
private fun SourceTag(text: String, byYou: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = if (byYou) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (byYou) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 9.dp, vertical = 2.dp),
    )
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * The picker: languages with an engine in this app, each in its own spelling
 * with its name in the app's language under it; the search matches either.
 */
@Composable
private fun LanguagePicker(codes: List<String>, onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    val ui = LocalConfiguration.current.locales[0]
    var query by rememberSaveable { mutableStateOf("") }
    val shown = codes.filter { code ->
        query.isBlank() || listOf(nativeLanguageName(code), languageName(code, ui)).any { it.contains(query.trim(), ignoreCase = true) }
    }
    LazyColumn(modifier.fillMaxSize()) {
        item(key = "search") {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                placeholder = { Text(stringResource(R.string.languages_search)) },
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        item(key = "group") {
            Text(
                text = stringResource(R.string.languages_picker_group),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
            )
        }
        items(shown, key = { it }) { code ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clickable { onPick(code) }
                    .padding(horizontal = 20.dp, vertical = 11.dp),
            ) {
                Text(nativeLanguageName(code), style = MaterialTheme.typography.bodyLarge)
                Text(languageName(code, ui), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}
