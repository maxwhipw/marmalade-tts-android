package app.marmalade.tts.ui.screen

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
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
import java.text.Collator
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   setup's engine step ("Change") ─┐
//   Engines tab ("Change") ─────────┴─► LanguagesScreen(onDone)
//     │
//     ├── rows    ◄── UserLanguageRepository.rows (Android's signals + the
//     │               user's edits, UserLanguages.rows)
//     ├── offered ◄── the languages the offered engines speak natively
//     ├── order   ◄── frozen as the screen opens (LanguagesViewModel.order),
//     │               so a row never jumps while the user is on the screen
//     └── tick ──► UserLanguageRepository.tick → the edits in DataStore;
//                  the engine lists read them back through
//                  UserLanguageRepository.languages
// -----------------------------------------------------------------------------

/** One row of the list: a language, with the user's row for it when it's one of theirs. */
data class LanguageItem(val code: String, val row: UserLanguage?)

/** ViewModel for [LanguagesScreen]. */
@HiltViewModel
class LanguagesViewModel @Inject constructor(
    private val languages: UserLanguageRepository,
) : ViewModel() {

    /** The user's rows; null until the first read. */
    val rows: StateFlow<List<UserLanguage>?> = languages.rows
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val offered: List<String> = offeredCodes()

    fun tick(code: String, ticked: Boolean) {
        viewModelScope.launch { languages.tick(code, ticked) }
    }

    companion object {
        /** The languages the offered engines speak natively (#155: only those can be added). */
        fun offeredCodes(): List<String> =
            EngineCatalog.visibleTo(showDeveloper = false)
                .flatMap { it.languageCodes }
                .map(UserLanguages::code)
                .distinct()

        /**
         * The list's order as the screen opens: the user's languages in the
         * rule's order, then every other offered language by its name in the
         * app's language.
         */
        fun order(rows: List<UserLanguage>, offered: List<String>, ui: Locale): List<String> {
            val mine = rows.map { it.code }
            val collator = Collator.getInstance(ui)
            return mine + offered.filter { it !in mine }.sortedWith(compareBy(collator) { languageName(it, ui) })
        }

        /**
         * What the list shows: the languages in [order], which was fixed when
         * the screen opened, so a row the user ticks or unticks stays where it
         * is; a language that turned up since (a new phone language) goes
         * last. [query] filters them ([matches]); the user's languages lead,
         * so their matches come first.
         */
        fun items(order: List<String>, rows: List<UserLanguage>, offered: List<String>, query: String, ui: Locale): List<LanguageItem> {
            val byCode = rows.associateBy { it.code }
            return (order + rows.map { it.code } + offered).distinct()
                .filter { (it in byCode || it in offered) && matches(it, query, ui) }
                .map { LanguageItem(it, byCode[it]) }
        }

        /** Search: the name in the app's language, the language's own spelling, or its code ("German", "Deutsch", "de"). */
        fun matches(code: String, query: String, ui: Locale): Boolean {
            val q = query.trim()
            return q.isEmpty() ||
                code.equals(q, ignoreCase = true) ||
                languageName(code, ui).contains(q, ignoreCase = true) ||
                nativeLanguageName(code).contains(q, ignoreCase = true)
        }
    }
}

/**
 * "Languages you speak" (#155, design C2 from the combined lab, Max
 * 2026-11-07): a round search field pinned above one list. The user's
 * languages lead, prefilled from the phone and keyboards and tagged with
 * where each came from; every other language the offered engines speak
 * follows. Adding is ticking; unticking a language the user added removes
 * it. The engine lists in setup and on the Engines tab show engines for the
 * ticked ones. Changes save as they're made; Done and Back just leave.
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

    BackHandler(onBack = onDone)

    Scaffold(
        contentWindowInsets = if (ownsInsets) ScaffoldDefaults.contentWindowInsets else WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(R.string.languages_title), modifier = Modifier.semantics { heading() }) },
                windowInsets = if (ownsInsets) TopAppBarDefaults.windowInsets else WindowInsets(0),
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.engines_back))
                    }
                },
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (ownsInsets) Modifier.navigationBarsPadding() else Modifier)
                    .padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.languages_phone_unchanged),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                Button(onClick = onDone) { Text(stringResource(R.string.languages_done)) }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            rows?.let { LanguageList(it, viewModel.offered, viewModel::tick) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageList(rows: List<UserLanguage>, offered: List<String>, onTick: (String, Boolean) -> Unit) {
    val ui = LocalConfiguration.current.locales[0]
    val focus = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    // Fixed when the screen opens: a row the user ticks stays put until next time.
    val order = rememberSaveable { LanguagesViewModel.order(rows, offered, ui) }
    val items = LanguagesViewModel.items(order, rows, offered, query, ui)
    val main = rows.firstOrNull { it.ticked }?.code
    val listState = rememberLazyListState()

    Surface(
        shape = SearchBarDefaults.inputFieldShape,
        color = SearchBarDefaults.colors().containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        SearchBarDefaults.InputField(
            query = query,
            onQueryChange = { query = it },
            onSearch = { focus.clearFocus() },
            expanded = false,
            onExpandedChange = {},
            placeholder = { Text(stringResource(R.string.languages_search)) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = if (query.isEmpty()) null else {
                {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.languages_search_clear))
                    }
                }
            },
        )
    }
    // No line under the search field: the list fades out where it scrolls under it.
    val fade by animateDpAsState(if (listState.canScrollBackward) 24.dp else 0.dp, label = "fade")
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .topFade(fade),
    ) {
        items(items, key = { it.code }) { item ->
            LanguageRow(
                item = item,
                isMain = item.code == main,
                ui = ui,
                onTick = { ticked ->
                    onTick(item.code, ticked)
                    if (query.isNotEmpty()) {
                        query = ""
                        focus.clearFocus()
                    }
                },
            )
        }
        if (items.isEmpty()) {
            item(key = "none") {
                Text(
                    stringResource(R.string.languages_no_match, query.trim()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                )
            }
        }
    }
}

/** Fades the content's top [height] to transparent. */
private fun Modifier.topFade(height: Dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        if (height > 0.dp) {
            drawRect(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = 0f, endY = height.toPx()),
                blendMode = BlendMode.DstIn,
            )
        }
    }

/** A language with its tick box; the user's own carry their tags. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanguageRow(item: LanguageItem, isMain: Boolean, ui: Locale, onTick: (Boolean) -> Unit) {
    val row = item.row
    val ticked = row?.ticked == true
    val enabled = row?.canUntick ?: true
    val name = languageName(item.code, ui)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = ticked, enabled = enabled, role = Role.Checkbox, onValueChange = onTick)
            .padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // The row is the toggle; the box only shows it.
        Checkbox(checked = ticked, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(12.dp))
        Column(
            Modifier
                .weight(1f)
                .padding(top = 10.dp, bottom = if (row == null) 10.dp else 0.dp),
        ) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            val own = nativeLanguageName(item.code)
            if (own != name) {
                Text(own, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (isMain) {
                Text(
                    stringResource(R.string.languages_main),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (row != null && row.sources.isNotEmpty()) {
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
