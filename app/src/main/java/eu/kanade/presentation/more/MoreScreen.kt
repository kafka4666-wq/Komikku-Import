package eu.kanade.presentation.more

import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.ImageSearch
import androidx.compose.material.icons.outlined.GetApp
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.NewReleases
import androidx.compose.material.icons.outlined.QueryStats
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import eu.kanade.domain.ui.KomikkuCustomisationPreferences
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.more.DownloadQueueState
import eu.kanade.tachiyomi.util.CrashLogUtil
import eu.kanade.tachiyomi.util.system.openInBrowser
import exh.pref.DelegateSourcePreferences
import exh.source.ExhPreferences
import kotlinx.coroutines.launch
import tachiyomi.core.common.Constants
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.i18n.MR
import tachiyomi.i18n.kmk.KMR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.TextButton
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
fun MoreScreen(
    downloadQueueStateProvider: () -> DownloadQueueState,
    downloadedOnly: Boolean,
    onDownloadedOnlyChange: (Boolean) -> Unit,
    incognitoMode: Boolean,
    onIncognitoModeChange: (Boolean) -> Unit,
    // SY -->
    showNavUpdates: Boolean,
    showNavHistory: Boolean,
    // SY <--
    onClickDownloadQueue: () -> Unit,
    onClickCategories: () -> Unit,
    onClickStats: () -> Unit,
    onClickDataAndStorage: () -> Unit,
    onClickSettings: () -> Unit,
    onClickAbout: () -> Unit,
    onClickBookRepair: () -> Unit = {},
    onClickBatchAdd: () -> Unit,
    onClickNhentaiDateImport: () -> Unit,
    onClickBatchImage: () -> Unit,
    onClickReverseSearch: () -> Unit,
    onClickScreenLookup: () -> Unit,
    onClickUpdates: () -> Unit,
    onClickHistory: () -> Unit,
    onClickLibrary: () -> Unit,
    onClickFeatureHub: () -> Unit,
    onClickTreasury: () -> Unit = {},
    onClickTagLibrary: () -> Unit = {},
    onClickLibraryCompanion: () -> Unit = {},
    // KMK -->
    onClickLibraryUpdateErrors: () -> Unit,
    // KMK <--
    onClickQuickTitleSearch: () -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    // SY -->
    val exhPreferences = remember { Injekt.get<ExhPreferences>() }
    val delegateSourcePreferences = remember { Injekt.get<DelegateSourcePreferences>() }
    // SY <--
    val customisation = remember { KomikkuCustomisationPreferences(Injekt.get<PreferenceStore>()) }
    val showCustomDashboard = customisation.dashboardEnabled().get()
    val showContinueBrowsing = customisation.continueBrowsing().get()
    val dashboardCards = customisation.dashboardCardOrder().get().split(',').map(String::trim)

    Scaffold(containerColor = Color.Transparent) { contentPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
        KodamiTreasuryBackdrop(Modifier.fillMaxSize())
        ScrollbarLazyColumn(
            // KMK: use contentPadding as preferable padding for ScrollbarLazyColumn when not using stickyHeader
            contentPadding = contentPadding,
        ) {
            item {
                LogoHeader()
            }
            item {
                KodamiProfileCard(
                    modifier = Modifier.padding(
                        horizontal = MaterialTheme.padding.medium,
                        vertical = MaterialTheme.padding.small,
                    ),
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Komikku Action Center",
                    subtitle = "Clipboard import, recovery, recipes, cleanup, reports, and reading tools",
                    icon = Icons.Outlined.LibraryBooks,
                    onPreferenceClick = onClickFeatureHub,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Tag Library",
                    subtitle = "Find books by source or personal tag, review covers, and remove selected books",
                    icon = Icons.Outlined.Search,
                    onPreferenceClick = onClickTagLibrary,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Book Repair",
                    subtitle = "Find books with missing covers or incomplete source data and refresh only those books",
                    icon = Icons.Outlined.ImageSearch,
                    onPreferenceClick = onClickBookRepair,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Library Companion",
                    subtitle = "Personal lists, reading queue, notes, goals, backups, storage review, and more",
                    icon = Icons.Outlined.LibraryBooks,
                    onPreferenceClick = onClickLibraryCompanion,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Treasury",
                    subtitle = "Themes, background effects, profile cosmetics, and manga options — all available now",
                    icon = Icons.Outlined.LibraryBooks,
                    onPreferenceClick = onClickTreasury,
                )
            }
            if (showCustomDashboard) {
                item {
                    Text(
                        text = "Komikku Dashboard",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(
                            horizontal = MaterialTheme.padding.medium,
                            vertical = MaterialTheme.padding.small,
                        ),
                    )
                }
                dashboardCards.forEach { card ->
                    item {
                        when (card) {
                            "library" -> TextPreferenceWidget(
                                title = "Library",
                                subtitle = "Open your scalable library view",
                                icon = Icons.Outlined.Storage,
                                onPreferenceClick = onClickLibrary,
                            )
                            "downloads" -> TextPreferenceWidget(
                                title = "Downloads",
                                subtitle = "View the download queue and per-item controls",
                                icon = Icons.Outlined.GetApp,
                                onPreferenceClick = onClickDownloadQueue,
                            )
                            "imports" -> TextPreferenceWidget(
                                title = "Imports",
                                subtitle = "Open batch and Nhentai import management",
                                icon = Icons.AutoMirrored.Outlined.PlaylistAdd,
                                onPreferenceClick = onClickBatchAdd,
                            )
                            "sync" -> TextPreferenceWidget(
                                title = "Sync and storage",
                                subtitle = "Review storage and synchronization settings",
                                icon = Icons.Outlined.CloudOff,
                                onPreferenceClick = onClickDataAndStorage,
                            )
                            "recent" -> TextPreferenceWidget(
                                title = "Recent activity",
                                subtitle = "Continue from recently opened manga",
                                icon = Icons.Outlined.History,
                                onPreferenceClick = onClickHistory,
                            )
                        }
                    }
                }
                item { HorizontalDivider() }
            }
            if (showContinueBrowsing) {
                item {
                    TextPreferenceWidget(
                        title = "Continue browsing",
                        subtitle = "Open recently viewed manga without scanning the full library",
                        icon = Icons.Outlined.History,
                        onPreferenceClick = onClickHistory,
                    )
                }
            }
            item {
                SwitchPreferenceWidget(
                    title = stringResource(MR.strings.label_downloaded_only),
                    subtitle = stringResource(MR.strings.downloaded_only_summary),
                    icon = Icons.Outlined.CloudOff,
                    checked = downloadedOnly,
                    onCheckedChanged = onDownloadedOnlyChange,
                )
            }
            item {
                SwitchPreferenceWidget(
                    title = stringResource(MR.strings.pref_incognito_mode),
                    subtitle = stringResource(MR.strings.pref_incognito_mode_summary),
                    // KMK -->
                    icon = rememberAnimatedVectorPainter(
                        AnimatedImageVector.animatedVectorResource(R.drawable.anim_incognito),
                        incognitoMode,
                    ),
                    // KMK <--
                    checked = incognitoMode,
                    onCheckedChanged = onIncognitoModeChange,
                )
            }

            item { HorizontalDivider() }

            // SY -->
            if (!showNavUpdates) {
                item {
                    TextPreferenceWidget(
                        title = stringResource(MR.strings.label_recent_updates),
                        icon = Icons.Outlined.NewReleases,
                        onPreferenceClick = onClickUpdates,
                    )
                }
            }
            if (!showNavHistory) {
                item {
                    TextPreferenceWidget(
                        title = stringResource(MR.strings.label_recent_manga),
                        icon = Icons.Outlined.History,
                        onPreferenceClick = onClickHistory,
                    )
                }
            }
            // SY <--

            item {
                val downloadQueueState = downloadQueueStateProvider()
                TextPreferenceWidget(
                    title = stringResource(MR.strings.label_download_queue),
                    subtitle = when (downloadQueueState) {
                        DownloadQueueState.Stopped -> null
                        is DownloadQueueState.Paused -> {
                            val pending = downloadQueueState.pending
                            if (pending == 0) {
                                stringResource(MR.strings.paused)
                            } else {
                                "${stringResource(MR.strings.paused)} • ${
                                    pluralStringResource(
                                        MR.plurals.download_queue_summary,
                                        count = pending,
                                        pending,
                                    )
                                }"
                            }
                        }
                        is DownloadQueueState.Downloading -> {
                            val pending = downloadQueueState.pending
                            pluralStringResource(MR.plurals.download_queue_summary, count = pending, pending)
                        }
                    },
                    icon = Icons.Outlined.GetApp,
                    onPreferenceClick = onClickDownloadQueue,
                )
            }
            item {
                TextPreferenceWidget(
                    title = stringResource(MR.strings.categories),
                    icon = Icons.AutoMirrored.Outlined.Label,
                    onPreferenceClick = onClickCategories,
                )
            }
            item {
                TextPreferenceWidget(
                    title = stringResource(MR.strings.label_stats),
                    icon = Icons.Outlined.QueryStats,
                    onPreferenceClick = onClickStats,
                )
            }
            // KMK -->
            item {
                TextPreferenceWidget(
                    title = stringResource(KMR.strings.option_label_library_update_errors),
                    icon = Icons.Outlined.NewReleases,
                    onPreferenceClick = onClickLibraryUpdateErrors,
                )
            }
            // KMK <--
            item {
                TextPreferenceWidget(
                    title = stringResource(MR.strings.label_data_storage),
                    icon = Icons.Outlined.Storage,
                    onPreferenceClick = onClickDataAndStorage,
                )
            }
            // SY -->
            if (exhPreferences.isHentaiEnabled().get() || delegateSourcePreferences.delegateSources().get()) {
                item {
                    TextPreferenceWidget(
                        title = stringResource(SYMR.strings.eh_batch_add),
                        icon = Icons.AutoMirrored.Outlined.PlaylistAdd,
                        onPreferenceClick = onClickBatchAdd,
                    )
                }
                item {
                    TextPreferenceWidget(
                        title = "Nhentai Book Import",
                        icon = Icons.Outlined.CalendarMonth,
                        onPreferenceClick = onClickNhentaiDateImport,
                    )
                }
            }
            // SY <--

            item {
                TextPreferenceWidget(
                    title = "Quick Title Search",
                    subtitle = "Choose a TXT/CSV list and search enabled sources without opening Batch Add",
                    icon = Icons.Outlined.Search,
                    onPreferenceClick = onClickQuickTitleSearch,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Batch Image",
                    subtitle = "Scan screenshots for doujin titles, artists, nhentai codes, and links",
                    icon = Icons.Outlined.ImageSearch,
                    onPreferenceClick = onClickBatchImage,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Reverse Search",
                    subtitle = "Reverse-search every image in an album and add confident doujin matches",
                    icon = Icons.Outlined.ImageSearch,
                    onPreferenceClick = onClickReverseSearch,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Screen Lookup",
                    subtitle = "Capture another app and OCR its text with a floating button",
                    icon = Icons.Outlined.Search,
                    onPreferenceClick = onClickScreenLookup,
                )
            }

            item { HorizontalDivider() }

            item {
                TextPreferenceWidget(
                    title = stringResource(MR.strings.label_settings),
                    icon = Icons.Outlined.Settings,
                    onPreferenceClick = onClickSettings,
                )
            }
            item {
                TextPreferenceWidget(
                    title = stringResource(MR.strings.pref_category_about),
                    icon = Icons.Outlined.Info,
                    onPreferenceClick = onClickAbout,
                )
            }
            item {
                TextPreferenceWidget(
                    title = "Share crash and restart diagnostics",
                    subtitle = "Export the last saved exception, Android process-exit reason, and recent error logs",
                    icon = Icons.Outlined.Info,
                    onPreferenceClick = {
                        coroutineScope.launch { CrashLogUtil(context).dumpLogs() }
                    },
                )
            }
            item {
                TextPreferenceWidget(
                    title = stringResource(MR.strings.label_help),
                    icon = Icons.AutoMirrored.Outlined.HelpOutline,
                    onPreferenceClick = { uriHandler.openUri(Constants.URL_HELP) },
                )
            }
            // KMK -->
            item {
                Sponsor()
            }
            // KMK <--
        }
        }
    }
}

// KMK -->
@Composable
fun Sponsor() {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = MaterialTheme.padding.medium),
        horizontalArrangement = Arrangement.Center,
    ) {
        TextButton(
            onClick = { context.openInBrowser(Constants.SPONSOR) },
            modifier = Modifier
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                    shape = MaterialTheme.shapes.small,
                ),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = stringResource(KMR.strings.sponsor_me),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(KMR.strings.sponsor_me),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@PreviewLightDark
@Composable
private fun SponsorPreview() {
    TachiyomiPreviewTheme {
        Surface(
            modifier = Modifier
                .fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 0.dp,
        ) {
            Sponsor()
        }
    }
}
// KMK <--
