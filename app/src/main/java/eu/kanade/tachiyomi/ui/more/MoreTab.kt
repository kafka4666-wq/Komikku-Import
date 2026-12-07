package eu.kanade.tachiyomi.ui.more

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.core.preference.asState
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.more.MoreScreen
import eu.kanade.presentation.more.KomikkuFeatureHubScreen
import eu.kanade.presentation.more.LibraryCompanionScreen
import eu.kanade.presentation.more.TagLibraryScreen
import eu.kanade.domain.ui.LibraryCompanionStore
import eu.kanade.presentation.more.settings.screen.SettingsTreasuryScreen
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.connections.discord.DiscordScreen
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.ui.category.CategoryScreen
import eu.kanade.tachiyomi.ui.download.DownloadQueueScreen
import eu.kanade.tachiyomi.ui.dictionary.ScreenLookupPermissionActivity
import eu.kanade.tachiyomi.ui.history.HistoryTab
import eu.kanade.tachiyomi.ui.library.LibraryTab
import eu.kanade.tachiyomi.ui.libraryUpdateError.LibraryUpdateErrorScreen
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.ui.stats.StatsScreen
import eu.kanade.tachiyomi.ui.updates.UpdatesTab
import exh.ui.batchadd.BatchAddScreen
import exh.ui.batchadd.BatchTitleSearchScreen
import exh.ui.batchadd.BatchTitleSearchWorker
import exh.ui.batchimage.BatchImageScreen
import exh.ui.reverse.ReverseSearchScreen
import exh.ui.nhentaidate.NhentaiDateImportScreen
import exh.ui.nhentaidate.NhentaiDateImportWorker
import exh.ui.nhentaidate.NhentaiDailyReminderWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data object MoreTab : Tab {
    private fun readResolve(): Any = MoreTab

    override val options: TabOptions
        @Composable
        get() {
            val isSelected = LocalTabNavigator.current.current.key == key
            val image = AnimatedImageVector.animatedVectorResource(R.drawable.anim_more_enter)
            return TabOptions(
                index = 5u,
                title = stringResource(MR.strings.label_more),
                icon = rememberAnimatedVectorPainter(image, isSelected),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        navigator.push(SettingsScreen())
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.current ?: return
        val tabNavigator = LocalTabNavigator.current
        val titleSearchScope = rememberCoroutineScope()
        var openingTitleSearch by remember { mutableStateOf(false) }
        var pendingImportProfile by remember { mutableStateOf<LibraryCompanionStore.ImportProfile?>(null) }
        val quickTitleSearchPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val profile = pendingImportProfile
            navigator.push(
                BatchTitleSearchScreen(
                    inputUriString = uri.toString(),
                    autoImport = true,
                    profileSourceIds = profile?.sourceIds?.toSet(),
                    matchThreshold = profile?.matchThreshold ?: 0,
                    strongOnly = profile?.strongOnly ?: false,
                ),
            )
        }
        fun openQuickTitleSearch() {
            if (openingTitleSearch) return
            openingTitleSearch = true
            titleSearchScope.launch(Dispatchers.IO) {
                val (activeJobId, activeManifest, profile) = withContext(Dispatchers.IO) {
                    val workId = BatchTitleSearchWorker.activeSavedJobId(context.applicationContext)
                    Triple(
                        workId,
                        workId?.let { BatchTitleSearchWorker.savedManifestForWork(context.applicationContext, it) },
                        LibraryCompanionStore.activeImportProfile(context.applicationContext),
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    openingTitleSearch = false
                    if (activeJobId != null) {
                        navigator.push(
                            BatchTitleSearchScreen(
                                inputUriString = "",
                                existingJobId = activeJobId,
                                speedPresetName = activeManifest?.speedPresetName ?: exh.ui.batchadd.TitleSearchSpeedPreset.FAST.name,
                                autoImport = true,
                                profileSourceIds = activeManifest?.sourceIds,
                                matchThreshold = activeManifest?.matchThreshold ?: 0,
                                strongOnly = activeManifest?.strongOnly ?: false,
                            ),
                        )
                    } else {
                        pendingImportProfile = profile
                        quickTitleSearchPicker.launch(arrayOf("text/plain", "text/csv", "text/*"))
                    }
                }
            }
        }
        val screenModel = rememberScreenModel { MoreScreenModel() }
        val downloadQueueState by screenModel.downloadQueueState.collectAsState()
        LaunchedEffect(Unit) {
            NhentaiDailyReminderWorker.schedule(context)
        }
        MoreScreen(
            downloadQueueStateProvider = { downloadQueueState },
            downloadedOnly = screenModel.downloadedOnly,
            onDownloadedOnlyChange = { screenModel.downloadedOnly = it },
            incognitoMode = screenModel.incognitoMode,
            onIncognitoModeChange = { screenModel.incognitoMode = it },
            // SY -->
            showNavUpdates = screenModel.showNavUpdates,
            showNavHistory = screenModel.showNavHistory,
            // SY <--
            onClickDownloadQueue = { navigator.push(DownloadQueueScreen) },
            onClickCategories = { navigator.push(CategoryScreen()) },
            onClickStats = { navigator.push(StatsScreen()) },
            onClickDataAndStorage = { navigator.push(SettingsScreen(SettingsScreen.Destination.DataAndStorage)) },
            onClickSettings = { navigator.push(SettingsScreen()) },
            onClickAbout = { navigator.push(SettingsScreen(SettingsScreen.Destination.About)) },
            onClickBookRepair = { navigator.push(BookRepairScreen()) },
            // SY -->
            onClickBatchAdd = { navigator.push(BatchAddScreen()) },
            onClickQuickTitleSearch = ::openQuickTitleSearch,
            onClickNhentaiDateImport = { navigator.push(NhentaiDateImportScreen()) },
            onClickBatchImage = { navigator.push(BatchImageScreen()) },
            onClickReverseSearch = { navigator.push(ReverseSearchScreen()) },
            onClickScreenLookup = {
                val intent = Intent(context, ScreenLookupPermissionActivity::class.java)
                val launched = runCatching {
                    if (intent.resolveActivity(context.packageManager) == null) {
                        false
                    } else {
                        context.startActivity(intent)
                        true
                    }
                }.getOrDefault(false)
                if (!launched) {
                    android.widget.Toast.makeText(
                        context,
                        "Screen Lookup is unavailable in this installed build. Please install the latest APK.",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            },
            onClickUpdates = { navigator.push(UpdatesTab) },
            onClickHistory = { navigator.push(HistoryTab) },
            onClickLibrary = { tabNavigator.current = LibraryTab },
            onClickFeatureHub = {
                navigator.push(KomikkuFeatureHubScreen())
            },
            onClickTreasury = { navigator.push(SettingsTreasuryScreen) },
            onClickTagLibrary = { navigator.push(TagLibraryScreen()) },
            onClickLibraryCompanion = { navigator.push(LibraryCompanionScreen()) },
            // SY <--> 
            // KMK -->
            onClickLibraryUpdateErrors = { navigator.push(LibraryUpdateErrorScreen()) },
            // KMK <--
        )

        // AM (DISCORD) -->
        LaunchedEffect(Unit) {
            with(DiscordRPCService) {
                discordScope.launchIO { setScreen(context, DiscordScreen.MORE) }
            }
        }
        // <-- AM (DISCORD)
    }
}

private class MoreScreenModel(
    private val downloadManager: DownloadManager = Injekt.get(),
    preferences: BasePreferences = Injekt.get(),
    // SY -->
    uiPreferences: UiPreferences = Injekt.get(),
    // SY <--
) : ScreenModel {

    var downloadedOnly by preferences.downloadedOnly().asState(screenModelScope)
    var incognitoMode by preferences.incognitoMode().asState(screenModelScope)

    // SY -->
    val showNavUpdates by uiPreferences.showNavUpdates().asState(screenModelScope)
    val showNavHistory by uiPreferences.showNavHistory().asState(screenModelScope)
    // SY <--

    private var _downloadQueueState: MutableStateFlow<DownloadQueueState> = MutableStateFlow(DownloadQueueState.Stopped)
    val downloadQueueState: StateFlow<DownloadQueueState> = _downloadQueueState.asStateFlow()

    init {
        // Handle running/paused status change and queue progress updating
        screenModelScope.launchIO {
            combine(
                downloadManager.isDownloaderRunning,
                downloadManager.queueState,
            ) { isRunning, downloadQueue -> Pair(isRunning, downloadQueue.size) }
                .collectLatest { (isDownloading, downloadQueueSize) ->
                    val pendingDownloadExists = downloadQueueSize != 0
                    _downloadQueueState.value = when {
                        !pendingDownloadExists -> DownloadQueueState.Stopped
                        !isDownloading -> DownloadQueueState.Paused(downloadQueueSize)
                        else -> DownloadQueueState.Downloading(downloadQueueSize)
                    }
                }
        }
    }
}

sealed interface DownloadQueueState {
    data object Stopped : DownloadQueueState
    data class Paused(val pending: Int) : DownloadQueueState
    data class Downloading(val pending: Int) : DownloadQueueState
}
