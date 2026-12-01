package app.marmalade.tts.ui.screen

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.marmalade.tts.data.db.AppAliasMapping
import app.marmalade.tts.data.db.AppAliasMappingDao
import app.marmalade.tts.data.db.VoiceAliasDao
import app.marmalade.tts.service.AliasNotices
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// -----------------------------------------------------------------------------
// Data flow
// -----------------------------------------------------------------------------
//   AliasScreen (routing strip on each alias card + AppRoutingSheet)
//     │
//     ├── mappings  ◄────── AppRoutingViewModel.mappings
//     │                        ▲  Flow — AppAliasMappingDao.getAll() minus rows
//     │                        │  naming a deleted alias, grouped by aliasId
//     │                        │  to render each card's strip.
//     │
//     ├── installedApps ◄── AppRoutingViewModel.installedApps
//     │                        ▲  one-shot InstalledAppsProvider.load(), fired
//     │                        │  when the sheet opens (PackageManager on IO).
//     │
//     ├── sheetState ◄────── AppRoutingViewModel.sheetState
//     │                        ▲  MutableStateFlow — which alias the sheet is
//     │                        │  scoped to + the ticked package set.
//     │
//     └── actions
//          ├── openSheet(aliasId)    — loads apps, seeds ticks from `mappings`
//          ├── toggle(packageName)   — tick/untick (Pro-gated on tick only)
//          └── saveRouting()         — diffs ticks against the alias's current
//                                      rows: upsert additions, delete removals
//
// Routing is stored app-first (packageName is the PK, one alias per app) but
// presented alias-first. The inversion lives here: `mappings` is grouped by
// alias for display, and [AppRoutingViewModel.saveRouting] translates an
// alias-scoped tick set back into per-package upserts and deletes.
//
// `aliasId` references VoiceAlias.id but is NOT a foreign key — see
// AppAliasMapping kdoc. Deleting an alias releases its apps; rows an older
// version left behind are purged when this ViewModel starts, and until then
// they're filtered out of `mappings`, so such an app reads as unrouted
// (GitHub #32: the sheet showed it owned by a raw id and wouldn't tick it).
// -----------------------------------------------------------------------------

/**
 * One row from the launcher-visible app roster.
 *
 * @property packageName  PK / lookup key — feeds into [AppAliasMapping.packageName].
 * @property displayName  Cached `applicationInfo.loadLabel(pm).toString()`.
 * @property icon         Resolved Drawable for the launcher icon. Loaded on
 *                        the IO dispatcher alongside the label so the LazyColumn
 *                        in the sheet doesn't have to do PackageManager work
 *                        per-row during fling. May be null if the package
 *                        has no resolvable icon — fall back to a placeholder.
 */
data class InstalledApp(
    val packageName: String,
    val displayName: String,
    val icon: Drawable?,
)

/**
 * Supplies the launchable-app roster. An interface so [AppRoutingViewModel]
 * stays a pure-JVM unit under test — only the production implementation needs
 * a real [PackageManager].
 */
interface InstalledAppsProvider {
    suspend fun load(): List<InstalledApp>
}

/**
 * Real roster: every installed app with a launcher intent.
 *
 * Apps without a launch intent (telephony stubs, media providers with no UI)
 * are dropped since the user has no way to invoke TTS from them. Marmalade
 * itself is dropped too — routing TTS through the app that performs it is
 * nonsensical.
 *
 * `PackageManager.MATCH_*` flags: we use the default `0`.
 * `MATCH_UNINSTALLED_PACKAGES` would include packages the user disabled —
 * undesirable here. On Android 11+, enumerating non-system apps needs a
 * `<queries>` element or `QUERY_ALL_PACKAGES`; AndroidManifest.xml carries a
 * minimal `<queries><intent>` block scoped to launchable apps — the same set
 * this filters to.
 */
@Singleton
class PackageManagerAppsProvider @Inject constructor(
    private val app: Application,
) : InstalledAppsProvider {

    override suspend fun load(): List<InstalledApp> = withContext(Dispatchers.IO) {
        val pm = app.packageManager
        pm.getInstalledApplications(0)
            .asSequence()
            .filter { info ->
                info.packageName != app.packageName &&
                    pm.getLaunchIntentForPackage(info.packageName) != null
            }
            .map { info -> info.toInstalledApp(pm) }
            .sortedBy { it.displayName.lowercase() }
            .toList()
    }

    private fun ApplicationInfo.toInstalledApp(pm: PackageManager): InstalledApp {
        // loadLabel falls back to the package name if no label is set;
        // never returns null per the framework contract.
        val label = loadLabel(pm).toString()
        val icon = try {
            pm.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        return InstalledApp(packageName = packageName, displayName = label, icon = icon)
    }
}

/**
 * Working state of the per-alias routing sheet.
 *
 * [selected] is the full tick set for [aliasId] — seeded from the saved
 * mappings when the sheet opens and diffed against them on save, so a sheet
 * that is opened and cancelled writes nothing.
 */
data class RoutingSheetState(
    val isOpen: Boolean = false,
    val aliasId: String = "",
    /**
     * Display label for [aliasId]. Carried alongside the id rather than
     * looked up, because this sheet is the one place that has to *show*
     * an alias — rendering the id would put a UUID in front of the user.
     */
    val aliasName: String = "",
    val selected: Set<String> = emptySet(),
    val query: String = "",
    /**
     * Only the apps already routed here may be unticked; none can be added
     * (#294: the alias's voice can't speak, and no new app may be routed to
     * a silent alias).
     */
    val removeOnly: Boolean = false,
    /** The apps routed here when the sheet opened: what [removeOnly] lets the user untick. */
    val routedOnOpen: Set<String> = emptySet(),
)

/**
 * Backs the routing half of [AliasScreen]: the "Used by N apps" strip on each
 * alias card and the app-picker sheet behind it.
 *
 * Deliberately separate from [AliasViewModel] rather than merged into it.
 * Routing needs the PackageManager roster; aliases don't, and keeping them
 * apart leaves [AliasViewModel] free of it. The screen holds two
 * `hiltViewModel()` handles.
 */
@HiltViewModel
class AppRoutingViewModel @Inject constructor(
    private val mappingDao: AppAliasMappingDao,
    private val aliasDao: VoiceAliasDao,
    private val appsProvider: InstalledAppsProvider,
    private val aliasNotices: AliasNotices,
) : ViewModel() {

    /**
     * id → display name, for the sheet's "Currently used by X" subtitle.
     *
     * The mapping rows only carry ids now, so the one place that reports
     * which *other* alias owns an app needs a way back to a label.
     */
    val aliasNames: StateFlow<Map<String, String>> = aliasDao.getAll()
        .map { rows -> rows.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Clock indirection for tests — same idiom as [AliasViewModel]. */
    internal var now: () -> Long = { System.currentTimeMillis() }

    /**
     * The saved routes, minus any naming an alias that no longer exists:
     * such an app is unrouted (the router ignores the row too), so it must
     * not show as owned by a missing alias in the sheet.
     */
    val mappings: StateFlow<List<AppAliasMapping>> =
        combine(mappingDao.getAll(), aliasDao.getAll()) { rows, aliases ->
            val live = aliases.mapTo(HashSet()) { it.id }
            rows.filter { it.aliasId in live }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList(),
        )

    private val _installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())

    /**
     * Launchable apps — populated lazily by [openSheet]. Empty until the
     * first load completes, which the sheet renders as "Loading apps…".
     */
    val installedApps: StateFlow<List<InstalledApp>> = _installedApps.asStateFlow()

    private val _sheetState = MutableStateFlow(RoutingSheetState())
    val sheetState: StateFlow<RoutingSheetState> = _sheetState.asStateFlow()

    init {
        // Rows an older version left behind when it deleted an alias.
        viewModelScope.launch { mappingDao.deleteOrphans() }
    }

    /**
     * Open the routing sheet for [aliasId], ticking the apps already routed
     * there.
     *
     * Not Pro-gated: free users can open the sheet, see which apps are routed
     * where, and untick rows. Only *adding* a route is gated (see [toggle]).
     * That preserves the pre-existing rule that a refunded user can always
     * clean up mappings they made while subscribed, and it puts the paywall at
     * the moment of intent rather than on the door.
     */
    fun openSheet(aliasId: String, aliasName: String, removeOnly: Boolean = false) {
        loadInstalledApps()
        val routed = mappings.value
            .filter { it.aliasId == aliasId }
            .map { it.packageName }
            .toSet()
        _sheetState.value = RoutingSheetState(
            isOpen = true,
            aliasId = aliasId,
            aliasName = aliasName,
            selected = routed,
            removeOnly = removeOnly,
            routedOnOpen = routed,
        )
    }

    fun dismissSheet() {
        _sheetState.value = RoutingSheetState()
    }

    fun onQueryChange(query: String) {
        _sheetState.value = _sheetState.value.copy(query = query)
    }

    /** Tick or untick [packageName]; a [RoutingSheetState.removeOnly] sheet ticks only what it opened with. */
    fun toggle(packageName: String) {
        val state = _sheetState.value
        if (state.removeOnly && packageName !in state.routedOnOpen) return
        _sheetState.value =
            if (packageName in state.selected) {
                state.copy(selected = state.selected - packageName)
            } else {
                state.copy(selected = state.selected + packageName)
            }
    }

    /**
     * Persist the sheet's tick set for its alias, then close.
     *
     * Newly ticked apps are upserted to this alias; unticked apps that
     * belonged to it are deleted. Rows owned by other aliases are never
     * touched — the sheet disables those rows rather than letting a tick
     * steal them, so an app is only ever selectable from the one alias that
     * owns it (packageName is the PK). The upsert is still a PK-replace, so
     * the invariant holds even if a route is added by some other path.
     */
    fun saveRouting() {
        val state = _sheetState.value
        val aliasId = state.aliasId
        val current = mappings.value
        val previous = current
            .filter { it.aliasId == aliasId }
            .map { it.packageName }
            .toSet()

        val selected = state.selected

        val added = selected - previous
        val removed = previous - selected
        val roster = _installedApps.value

        viewModelScope.launch {
            for (packageName in added) {
                mappingDao.upsert(
                    AppAliasMapping(
                        packageName = packageName,
                        aliasId = aliasId,
                        displayName = roster
                            .firstOrNull { it.packageName == packageName }
                            ?.displayName,
                        // Preserve the original timestamp when an app moves
                        // between aliases so list order stays stable.
                        createdAt = current
                            .firstOrNull { it.packageName == packageName }
                            ?.createdAt
                            ?: now(),
                    ),
                )
            }
            for (packageName in removed) {
                mappingDao.delete(packageName)
            }
            // An app no longer asks this alias to speak (#302 review F10).
            if (removed.isNotEmpty()) aliasNotices.unrouted(aliasId)
        }
        _sheetState.value = RoutingSheetState()
    }

    private fun loadInstalledApps() {
        viewModelScope.launch {
            _installedApps.value = appsProvider.load()
        }
    }

    private companion object {
        // Same 5s grace period as the other ViewModels — keeps state warm
        // across config changes without leaking observers.
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
