package exh.ui.batchadd

import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Build
import android.os.PowerManager
import android.content.pm.ServiceInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.work.CoroutineWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.NetworkType
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cafe.adriel.voyager.navigator.LocalNavigator
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.domain.ui.KomikkuExtendedFeatureStore
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import exh.log.xLogE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import tachiyomi.core.common.util.QuerySanitizer.sanitize
import mihon.domain.manga.model.toDomainManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.presentation.core.components.material.Scaffold
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import android.util.AtomicFile
import android.util.Base64
import coil3.compose.AsyncImage

internal data class TitleSearchSessionManifest(
    val sessionId: String,
    val titleFilePath: String,
    val sourceIds: Set<Long>?,
    val speedPresetName: String,
    val autoImport: Boolean,
    val uniqueWorkName: String,
    val outputTreeUri: String? = null,
    val matchThreshold: Int = 0,
    val strongOnly: Boolean = false,
    val queueForDownload: Boolean = false,
) {
    fun serialize(): String {
        return listOf(
            sessionId,
            titleFilePath,
            sourceIds?.sorted()?.joinToString(",") ?: "*",
            speedPresetName,
            autoImport.toString(),
            uniqueWorkName,
            outputTreeUri.orEmpty(),
            matchThreshold.toString(),
            strongOnly.toString(),
            queueForDownload.toString(),
        ).joinToString("\n") { java.net.URLEncoder.encode(it, Charsets.UTF_8.name()) }
    }

    companion object {
        fun parse(value: String): TitleSearchSessionManifest? = runCatching {
            val fields = value.lineSequence().map { java.net.URLDecoder.decode(it, Charsets.UTF_8.name()) }.toList()
            require(fields.size in 6..10)
            TitleSearchSessionManifest(
                sessionId = fields[0],
                titleFilePath = fields[1],
                sourceIds = if (fields[2] == "*") null else fields[2].split(',').filter(String::isNotBlank).map(String::toLong).toSet(),
                speedPresetName = fields[3],
                autoImport = fields[4].toBooleanStrict(),
                uniqueWorkName = fields[5],
                outputTreeUri = fields.getOrNull(6)?.ifBlank { null },
                matchThreshold = fields.getOrNull(7)?.toIntOrNull()?.coerceIn(0, 100) ?: 0,
                strongOnly = fields.getOrNull(8)?.toBooleanStrictOrNull() ?: false,
                queueForDownload = fields.getOrNull(9)?.toBooleanStrictOrNull() ?: false,
            )
        }.getOrNull()
    }
}

internal data class TitleSearchDurableProgress(
    val completedTitles: Int,
    val visitedTitles: Int,
    val totalTitles: Int,
)

private class SourceHealthMetrics {
    val succeeded = AtomicInteger()
    val failed = AtomicInteger()
    val totalLatencyMs = AtomicLong()
    @Volatile var lastError: String = ""

    fun record(success: Boolean, latencyMs: Long, error: String? = null) {
        if (success) succeeded.incrementAndGet() else {
            failed.incrementAndGet()
            lastError = error.orEmpty().take(180)
        }
        totalLatencyMs.addAndGet(latencyMs.coerceAtLeast(0L))
    }
}

class BatchTitleSearchScreen(
    private val inputUriString: String,
    private val existingJobId: String? = null,
    private val speedPresetName: String = TitleSearchSpeedPreset.FAST.name,
    private val autoImport: Boolean = false,
    private val profileSourceIds: Set<Long>? = null,
    private val matchThreshold: Int = 0,
    private val strongOnly: Boolean = false,
    private val queueForDownload: Boolean = false,
) : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.current
        val manager = remember { context.applicationContext.workManager }
        val titleSearchScope = rememberCoroutineScope()
        val speedPreset = TitleSearchSpeedPreset.fromName(speedPresetName)
        var jobId by rememberSaveable(inputUriString, existingJobId, queueForDownload) {
            mutableStateOf(existingJobId ?: inputUriString.takeIf(String::isBlank)?.let { BatchTitleSearchWorker.savedJobId(context.applicationContext) })
        }
        var sourceSelectionConfirmed by rememberSaveable(inputUriString, existingJobId, profileSourceIds) {
            mutableStateOf(inputUriString.isBlank() || existingJobId != null || !profileSourceIds.isNullOrEmpty())
        }
        var selectedSourceIds by remember(inputUriString, existingJobId, profileSourceIds) { mutableStateOf(profileSourceIds.orEmpty()) }
        val sourceManager = remember { Injekt.get<SourceManager>() }
        val availableSources = remember {
            sourceManager.getVisibleSources()
                .filterIsInstance<HttpSource>()
                .filter { it.lang.equals("en", ignoreCase = true) || it.lang.equals("all", ignoreCase = true) }
                .sortedBy { it.name.lowercase() }
        }
        LaunchedEffect(inputUriString, existingJobId, profileSourceIds, availableSources) {
            if (inputUriString.isBlank() || existingJobId != null || profileSourceIds == null) return@LaunchedEffect
            val validIds = profileSourceIds intersect availableSources.mapTo(hashSetOf()) { it.id }
            selectedSourceIds = validIds
            sourceSelectionConfirmed = validIds.isNotEmpty()
        }
        var info by remember { mutableStateOf<WorkInfo?>(null) }
        var results by remember { mutableStateOf<List<TitleSearchCandidate>>(emptyList()) }
        var inputTitles by remember { mutableStateOf<List<String>>(emptyList()) }
        var importInfo by remember { mutableStateOf<WorkInfo?>(null) }
        var failureExportInfo by remember(jobId) { mutableStateOf<WorkInfo?>(null) }
        var importedRows by remember { mutableStateOf<List<AutoImportedTitleResult>>(emptyList()) }
        var searchResultsLoaded by remember(jobId) { mutableStateOf(false) }
        var manualRetryWorkId by remember(jobId) {
            mutableStateOf(jobId?.let { BatchTitleSearchWorker.savedManualRetryWorkIds(context, it).lastOrNull() })
        }
        var manualRetryInfo by remember { mutableStateOf<WorkInfo?>(null) }
        var manualRetryAttempts by remember(jobId) { mutableStateOf<Map<String, TitleImportAttempt>>(emptyMap()) }
        var fallbackImportWorkId by remember(jobId) {
            mutableStateOf(jobId?.let { BatchTitleSearchWorker.savedAutoImportWorkId(context, it) })
        }
        val selected = remember { mutableStateListOf<String>() }
        var selectedTab by rememberSaveable { mutableIntStateOf(0) }
        val inputUri = remember(inputUriString) { Uri.parse(inputUriString) }
        var outputTreeUriString by rememberSaveable(inputUriString, existingJobId) { mutableStateOf<String?>(null) }
        var outputFolderAccessError by rememberSaveable(inputUriString, existingJobId) { mutableStateOf<String?>(null) }
        val outputFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
                    .onSuccess {
                        outputFolderAccessError = null
                        outputTreeUriString = uri.toString()
                    }
                    .onFailure {
                        outputFolderAccessError = "Folder write access could not be retained. Choose the folder again and allow access."
                    }
            }
        }

        LaunchedEffect(jobId, autoImport, queueForDownload) {
            if (autoImport) jobId?.let { BatchTitleSearchWorker.saveAutoImportRequested(context.applicationContext, it, true) }
            if (queueForDownload) jobId?.let { BatchTitleSearchWorker.saveQueueForDownloadRequested(context.applicationContext, it, true) }
        }
        LaunchedEffect(jobId) {
            val searchWorkId = jobId ?: return@LaunchedEffect
            BatchTitleSearchWorker.savedManualRetryWorkIds(context.applicationContext, searchWorkId).forEach { savedId ->
                val importId = runCatching { UUID.fromString(savedId) }.getOrNull() ?: return@forEach
                val finished = manager.getWorkInfoByIdFlow(importId).first { it == null || it.state.isFinished } ?: return@forEach
                if (finished.state == WorkInfo.State.SUCCEEDED) {
                    val path = finished.outputData.getString(BatchImportJob.KEY_TITLE_IMPORT_RESULTS_FILE)
                    val attempts = withContext(Dispatchers.IO) { readTitleImportAttempts(path) }
                    manualRetryAttempts = manualRetryAttempts + attempts
                }
            }
        }
        LaunchedEffect(manualRetryWorkId) {
            val importId = manualRetryWorkId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: return@LaunchedEffect
            var attemptsLoaded = false
            manager.getWorkInfoByIdFlow(importId).collect { workInfo ->
                manualRetryInfo = workInfo
                if (!attemptsLoaded && workInfo?.state?.isFinished == true) {
                    attemptsLoaded = true
                    if (workInfo.state == WorkInfo.State.SUCCEEDED) {
                        val path = workInfo.outputData.getString(BatchImportJob.KEY_TITLE_IMPORT_RESULTS_FILE)
                        val attempts = withContext(Dispatchers.IO) { readTitleImportAttempts(path) }
                        manualRetryAttempts = manualRetryAttempts + attempts
                    }
                }
            }
        }
        LaunchedEffect(inputUriString, existingJobId, speedPresetName, sourceSelectionConfirmed, selectedSourceIds, outputTreeUriString, matchThreshold, strongOnly, queueForDownload) {
            if (jobId != null) return@LaunchedEffect
            if (inputUriString.isBlank() || (!queueForDownload && outputTreeUriString.isNullOrBlank()) || !sourceSelectionConfirmed || selectedSourceIds.isEmpty()) return@LaunchedEffect
            runCatching { context.contentResolver.takePersistableUriPermission(inputUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            jobId = BatchTitleSearchWorker.enqueue(
                context.applicationContext,
                inputUri,
                selectedSourceIds,
                speedPreset,
                autoImport = autoImport,
                outputTreeUri = outputTreeUriString?.let(Uri::parse),
                matchThreshold = matchThreshold,
                strongOnly = strongOnly,
                queueForDownload = queueForDownload,
            ).toString()
        }
        LaunchedEffect(jobId) {
            val id = jobId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return@LaunchedEffect
            manager.getWorkInfoByIdFlow(id).collect { workInfo ->
                info = workInfo
                if (workInfo?.state?.isFinished == true) {
                    val resultPath = workInfo.outputData.getString(BatchTitleSearchWorker.KEY_RESULT_FILE)
                        ?: BatchTitleSearchWorker.partialResultsPath(context, id.toString())
                    results = withContext(Dispatchers.IO) {
                        BatchTitleSearchWorker.readResults(context, resultPath)
                    }
                    inputTitles = withContext(Dispatchers.IO) {
                        BatchTitleSearchWorker.readInputTitles(
                            context,
                            workInfo.outputData.getString(BatchTitleSearchWorker.KEY_TITLES_RESULT_FILE),
                        )
                    }
                    searchResultsLoaded = true
                }
            }
        }
        LaunchedEffect(jobId, info) {
            val previousWorkId = jobId ?: return@LaunchedEffect
            if (info != null) return@LaunchedEffect
            delay(2_000)
            if (info == null) {
                val recovered = BatchTitleSearchWorker.resume(context.applicationContext, previousWorkId)
                if (recovered != null && recovered.toString() != previousWorkId) jobId = recovered.toString()
            }
        }
        val autoImportRequested = autoImport ||
            queueForDownload ||
            jobId?.let { BatchTitleSearchWorker.isAutoImportRequested(context, it) } == true ||
            info?.progress?.getBoolean(BatchTitleSearchWorker.KEY_AUTO_IMPORT, false) == true ||
            info?.outputData?.getBoolean(BatchTitleSearchWorker.KEY_AUTO_IMPORT, false) == true ||
            fallbackImportWorkId != null
        val queueForDownloadRequested = queueForDownload ||
            jobId?.let { BatchTitleSearchWorker.isQueueForDownloadRequested(context, it) } == true
        val importWorkId = info?.outputData?.getString(BatchTitleSearchWorker.KEY_IMPORT_WORK_ID) ?: fallbackImportWorkId
        val failureExportRequired = jobId?.let { BatchTitleSearchWorker.hasFailureExportDestination(context, it) } == true
        LaunchedEffect(jobId, importWorkId, fallbackImportWorkId, info?.state, results, inputTitles, autoImportRequested) {
            if (!autoImportRequested || info?.state != WorkInfo.State.SUCCEEDED) return@LaunchedEffect
            var resolvedImportWorkId = importWorkId
            val searchWorkId = jobId
            if (resolvedImportWorkId == null && searchResultsLoaded && results.isNotEmpty() && searchWorkId != null) {
                val urls = TitleSearchCandidateDeduplicator.bestPerInputWithProfile(results, matchThreshold, strongOnly)
                    .map { it.url }.distinctBy(::canonicalImportUrl)
                if (urls.isNotEmpty()) {
                    val started = withContext(Dispatchers.IO) {
                        BatchImportJob.startTitleMatches(
                            context.applicationContext,
                            urls,
                            titleSearchWorkId = searchWorkId,
                            queueForDownload = queueForDownloadRequested,
                        )
                    }
                    resolvedImportWorkId = started.toString()
                    BatchTitleSearchWorker.saveAutoImportWorkId(context.applicationContext, searchWorkId, resolvedImportWorkId)
                    fallbackImportWorkId = resolvedImportWorkId
                }
            }
            val importId = resolvedImportWorkId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (importId == null) {
                importInfo = null
                val terminalFailures = withContext(Dispatchers.IO) {
                    searchWorkId?.let { BatchTitleSearchWorker.terminalSourceFailureTitles(context.applicationContext, it) }.orEmpty()
                }
                importedRows = buildAutomaticTitleResults(inputTitles, results, emptyMap(), terminalFailures, matchThreshold, strongOnly)
                return@LaunchedEffect
            }
            manager.getWorkInfoByIdFlow(importId).collect { importWork ->
                importInfo = importWork
                if (importWork?.state?.isFinished == true) {
                    val resultFile = importWork.outputData.getString(BatchImportJob.KEY_TITLE_IMPORT_RESULTS_FILE)
                        ?: File(context.filesDir, "batch-title-import-results-$importId.tsv").absolutePath
                    val (attempts, terminalFailures) = withContext(Dispatchers.IO) {
                        readTitleImportAttempts(resultFile) to
                            searchWorkId?.let { BatchTitleSearchWorker.terminalSourceFailureTitles(context.applicationContext, it) }.orEmpty()
                    }
                    importedRows = buildAutomaticTitleResults(inputTitles, results, attempts, terminalFailures, matchThreshold, strongOnly)
                }
            }
        }
        LaunchedEffect(jobId, info?.state, importInfo?.state, importWorkId, failureExportRequired) {
            val searchWorkId = jobId ?: return@LaunchedEffect
            if (!failureExportRequired || info?.state != WorkInfo.State.SUCCEEDED) return@LaunchedEffect
            if (importWorkId != null && importInfo?.state?.isFinished != true) return@LaunchedEffect
            repeat(60) {
                val exportId = BatchTitleSearchWorker.savedFailureExportWorkId(context, searchWorkId)
                val uuid = exportId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (uuid != null) {
                    manager.getWorkInfoByIdFlow(uuid).collect { failureExportInfo = it }
                    return@LaunchedEffect
                }
                delay(500)
            }
        }
        LaunchedEffect(jobId, info?.state, autoImportRequested) {
            if (autoImportRequested) return@LaunchedEffect
            if (info?.state != WorkInfo.State.RUNNING && info?.state != WorkInfo.State.ENQUEUED) return@LaunchedEffect
            val id = jobId ?: return@LaunchedEffect
            val path = BatchTitleSearchWorker.partialResultsPath(context, id)
            while (true) {
                val nextResults = withContext(Dispatchers.IO) {
                    BatchTitleSearchWorker.readResults(context, path)
                }
                if (nextResults.size != results.size) results = nextResults
                delay(4_000)
            }
        }
        var durableProgress by remember(jobId) { mutableStateOf<TitleSearchDurableProgress?>(null) }
        LaunchedEffect(jobId, info?.state) {
            val currentWorkId = jobId ?: return@LaunchedEffect
            durableProgress = withContext(Dispatchers.IO) {
                BatchTitleSearchWorker.checkpointProgress(context.applicationContext, currentWorkId)
            }
        }
        val running = info?.state == WorkInfo.State.RUNNING || info?.state == WorkInfo.State.ENQUEUED
        val progress = info?.progress
        // Finalized counts include titles with a match, all source checks answered,
        // or source checks that failed once and will not be retried.
        val progressCompleted = progress?.getInt(BatchTitleSearchWorker.KEY_COMPLETED, -1) ?: -1
        val progressVisited = progress?.getInt(BatchTitleSearchWorker.KEY_VISITED, -1) ?: -1
        val progressTotal = progress?.getInt(BatchTitleSearchWorker.KEY_TOTAL, -1) ?: -1
        val completed = progressCompleted.takeIf { it >= 0 } ?: durableProgress?.completedTitles ?: 0
        val visited = progressVisited.takeIf { it >= 0 } ?: durableProgress?.visitedTitles ?: 0
        val total = progressTotal.takeIf { it >= 0 } ?: durableProgress?.totalTitles ?: 0
        val found = progress?.getInt(BatchTitleSearchWorker.KEY_FOUND, results.size) ?: results.size
        val foundStrong = progress?.getInt(
            BatchTitleSearchWorker.KEY_FOUND_STRONG,
            results.count { TitleMatchQuality.isStrong(it) },
        ) ?: results.count { TitleMatchQuality.isStrong(it) }
        val foundWeak = progress?.getInt(
            BatchTitleSearchWorker.KEY_FOUND_WEAK,
            results.count { !TitleMatchQuality.isStrong(it) },
        ) ?: results.count { !TitleMatchQuality.isStrong(it) }
        val etaSeconds = progress?.getInt(BatchTitleSearchWorker.KEY_ETA_SECONDS, -1) ?: -1
        val importRunning = progress?.getBoolean(BatchTitleSearchWorker.KEY_BACKGROUND_IMPORT_ACTIVE, false) == true
        val activeSpeedPreset = progress?.getString(BatchTitleSearchWorker.KEY_SPEED_PRESET)
            ?.let { TitleSearchSpeedPreset.fromName(it) } ?: speedPreset
        val canResume = jobId?.let { BatchTitleSearchWorker.canResume(context, it) } == true
        val recoveringProgress = running && canResume && durableProgress == null
        var lastRetryFailure by remember(jobId) { mutableStateOf<String?>(null) }
        LaunchedEffect(jobId, info?.state, info?.runAttemptCount) {
            lastRetryFailure = jobId?.let { BatchTitleSearchWorker.lastRetryFailure(context, it) }
        }
        var paused by remember(jobId) { mutableStateOf(false) }
        LaunchedEffect(jobId, info?.state) {
            val currentJobId = jobId ?: run {
                paused = false
                return@LaunchedEffect
            }
            while (isActive) {
                paused = BatchTitleSearchWorker.isPaused(context, currentJobId)
                if (info?.state?.isFinished == true) break
                delay(500)
            }
        }

        val strongResults = remember(results) { results.filter { TitleMatchQuality.isStrong(it) } }
        val weakResults = remember(results) { results.filter { !TitleMatchQuality.isStrong(it) } }
        val visibleResults = if (selectedTab == 0) strongResults else weakResults
        val searchFinished = info?.state?.isFinished == true
        val searchSucceeded = info?.state == WorkInfo.State.SUCCEEDED
        val fallbackImportPending = autoImportRequested && searchSucceeded && searchResultsLoaded && importWorkId == null &&
            (results.isNotEmpty() || (inputTitles.isNotEmpty() && importedRows.isEmpty()))
        val autoImportPending = autoImportRequested && searchSucceeded &&
            (!searchResultsLoaded || (importWorkId != null && importInfo?.state?.isFinished != true) || fallbackImportPending)
        val autoImportComplete = autoImportRequested && searchSucceeded && searchResultsLoaded &&
            (importWorkId == null || importInfo?.state?.isFinished == true) && !fallbackImportPending
        val displayedImportRows = remember(importedRows, results, manualRetryAttempts) {
            applyManualTitleImportAttempts(importedRows, results, manualRetryAttempts)
        }
        val visibleImportRows = if (selectedTab == 0) displayedImportRows.filter { it.added } else displayedImportRows.filterNot { it.added }
        val retryableRows = visibleImportRows.filter { !it.added && it.candidate != null }
        val retryableCandidateIds = retryableRows.mapNotNull { it.candidate?.id }.toSet()
        val selectedRetryUrls = retryableRows.mapNotNull { row ->
            row.candidate?.takeIf { it.id in selected }?.url
        }.distinctBy(::canonicalImportUrl)
        val manualRetryRunning = manualRetryWorkId != null && (
            manualRetryInfo == null ||
                manualRetryInfo?.state == WorkInfo.State.RUNNING ||
                manualRetryInfo?.state == WorkInfo.State.ENQUEUED
            )
        val selectedUrls = results.filter { it.id in selected }.map { it.url }.distinct()

        Scaffold(topBar = { scroll ->
            AppBar(
                title = when {
                    autoImportComplete -> "Title search results"
                    queueForDownloadRequested -> "Find titles and queue downloads"
                    else -> "Find titles in enabled sources"
                },
                navigateUp = { navigator?.pop() },
                scrollBehavior = scroll,
            )
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                val selectingOutputFolder = inputUriString.isNotBlank() && existingJobId == null && jobId == null &&
                    outputTreeUriString.isNullOrBlank() && !queueForDownload
                val selectingSources = inputUriString.isNotBlank() && existingJobId == null && jobId == null && !selectingOutputFolder && !sourceSelectionConfirmed
                if (selectingOutputFolder) {
                    Text(
                        "To create the failed-title TXT beside your input file, choose the same folder that contains the TXT you selected. Android requires explicit folder permission for creating a sibling file.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                    outputFolderAccessError?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp)) }
                    Button(
                        onClick = { outputFolderPicker.launch(null) },
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) { Text("Choose the input file’s folder") }
                }
                if (selectingSources) {
                    Text(
                        "Choose the installed sources to search. Selecting fewer sources reduces data use, time, and device load.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(onClick = { selectedSourceIds = availableSources.map { it.id }.toSet() }) {
                            Text("Select all")
                        }
                        TextButton(onClick = { selectedSourceIds = emptySet() }) {
                            Text("Clear")
                        }
                        Text(
                            "${selectedSourceIds.size}/${availableSources.size}",
                            modifier = Modifier.weight(1f),
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        )
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) {
                        items(availableSources, key = { it.id }) { source ->
                            val checked = source.id in selectedSourceIds
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { value ->
                                        selectedSourceIds = if (value) selectedSourceIds + source.id else selectedSourceIds - source.id
                                    },
                                )
                                Column {
                                    Text(source.name, style = MaterialTheme.typography.bodyLarge)
                                    Text(source.lang.toString(), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    Button(
                        enabled = selectedSourceIds.isNotEmpty(),
                        onClick = { sourceSelectionConfirmed = true },
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        Text("Start search with ${selectedSourceIds.size} source${if (selectedSourceIds.size == 1) "" else "s"}")
                    }
                }
                if (!selectingSources && running) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Searching the selected sources with the ${activeSpeedPreset.label} preset. Results stay grouped by input title, and matches appear below as titles are resolved.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (importRunning) {
                            Text("A library addition is also running. Search is using reduced concurrency so both jobs can keep progressing.", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator()
                            Text(
                                when {
                                    recoveringProgress -> "Restoring saved title-search progress…"
                                    total > 0 -> "Visited $visited/$total title inputs · $completed finalized"
                                    else -> "Searching enabled sources…"
                                },
                            )
                        }
                        if (total > 0 && !recoveringProgress) LinearProgressIndicator(progress = { completed.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                        Text("Found $found matches · Strong $foundStrong · Weak $foundWeak", style = MaterialTheme.typography.titleSmall)
                        if (info?.state == WorkInfo.State.ENQUEUED && !lastRetryFailure.isNullOrBlank()) {
                            Text(
                                "The search worker hit a storage or internal error; WorkManager will resume from saved per-source checkpoints. Attempt ${info?.runAttemptCount ?: 1}. Details: $lastRetryFailure",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (etaSeconds >= 0 && completed < total) {
                            Text("Estimated time remaining: ${formatTitleSearchEta(etaSeconds)}", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!canResume) {
                                Text("This search predates durable pause/resume. Let it finish or cancel it.", modifier = Modifier.weight(1f))
                            } else if (!paused) {
                                Button(onClick = { BatchTitleSearchWorker.setPaused(context, true, jobId) }) { Text("Pause") }
                            } else {
                                Text("Pausing safely…", modifier = Modifier.weight(1f))
                            }
                            TextButton(onClick = { jobId?.let { BatchTitleSearchWorker.clearSavedJob(context, it); manager.cancelWorkById(UUID.fromString(it)) } }) { Text("Cancel") }
                        }
                        if (paused) Text("Paused · completed title checkpoints are saved", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (!selectingSources && autoImportComplete) {
                    if (failureExportRequired) {
                        val exportStatus = when (failureExportInfo?.state) {
                            WorkInfo.State.SUCCEEDED -> "Failed-title TXT saved beside the selected input file (${failureExportInfo?.outputData?.getInt(BatchTitleFailureExportWorker.KEY_FAILED_COUNT, 0) ?: 0} not added)."
                            WorkInfo.State.FAILED -> "The search finished, but the failed-title TXT could not be saved: ${failureExportInfo?.outputData?.getString(BatchTitleFailureExportWorker.KEY_ERROR) ?: "folder access failed"}"
                            else -> "The failed-title TXT is being saved beside the selected input file…"
                        }
                        Text(exportStatus, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                    TabRow(selectedTabIndex = selectedTab) {
                        Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Added (${displayedImportRows.count { it.added }})") })
                        Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Not added (${displayedImportRows.count { !it.added }})") })
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item {
                            Text(
                                if (selectedTab == 0) "Best available matches successfully added to your library."
                                else "Select failed matches below to retry adding those saved titles. This retries the library add only; it does not search any sources again. Titles with no saved match cannot be retried here.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (selectedTab == 1 && retryableRows.isNotEmpty()) {
                            item(key = "not-added-retry-actions") {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(
                                            onClick = {
                                                if (retryableCandidateIds.all { it in selected }) {
                                                    selected.removeAll(retryableCandidateIds)
                                                } else {
                                                    retryableCandidateIds.forEach { if (it !in selected) selected.add(it) }
                                                }
                                            },
                                        ) { Text("Select all retryable") }
                                        TextButton(onClick = { selected.removeAll(retryableCandidateIds) }) {
                                            Text("Clear selection")
                                        }
                                    }
                                    Button(
                                        enabled = selectedRetryUrls.isNotEmpty() && !manualRetryRunning,
                                        onClick = {
                                            val searchWorkId = jobId ?: return@Button
                                            val retryCandidates = retryableRows.mapNotNull { it.candidate }.filter { it.id in selected }
                                            val urls = retryCandidates.map { it.url }.distinctBy(::canonicalImportUrl)
                                            if (urls.isNotEmpty()) {
                                                val importId = BatchImportJob.startTitleMatches(
                                                    context.applicationContext,
                                                    urls,
                                                    queueForDownload = queueForDownloadRequested,
                                                )
                                                BatchTitleSearchWorker.saveManualRetryWorkId(context.applicationContext, searchWorkId, importId.toString())
                                                manualRetryInfo = null
                                                manualRetryWorkId = importId.toString()
                                                selected.removeAll(retryCandidates.map { it.id }.toSet())
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text("Retry selected adds (${selectedRetryUrls.size})") }
                                    if (manualRetryRunning) {
                                        val retryProgress = manualRetryInfo?.progress
                                        val done = retryProgress?.getInt(BatchImportJob.KEY_COMPLETED, 0) ?: 0
                                        val total = retryProgress?.getInt(BatchImportJob.KEY_TOTAL, 0) ?: 0
                                        if (total > 0) LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                                        Text(if (total > 0) "Retrying selected adds: $done/$total" else "Preparing selected additions…", style = MaterialTheme.typography.bodySmall)
                                    } else if (manualRetryInfo?.state == WorkInfo.State.FAILED) {
                                        Text("The selected retry did not complete. You can select the failed matches and retry again.", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        if (visibleImportRows.isEmpty()) {
                            item {
                                val emptyMessage = when {
                                    importedRows.isEmpty() -> "No input titles were provided."
                                    selectedTab == 0 -> "No titles were added."
                                    else -> "All input titles were added."
                                }
                                Text(emptyMessage, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        items(visibleImportRows, key = { it.inputTitle.lowercase() }) { row ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val candidate = row.candidate
                                if (candidate != null) {
                                    CandidateCard(
                                        candidate = candidate,
                                        checked = !row.added && candidate.id in selected,
                                        onCheckedChange = { checked ->
                                            if (!row.added && checked) {
                                                if (candidate.id !in selected) selected.add(candidate.id)
                                            } else {
                                                selected.remove(candidate.id)
                                            }
                                        },
                                        showCheckbox = !row.added && selectedTab == 1,
                                    )
                                } else {
                                    Card(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(row.inputTitle, style = MaterialTheme.typography.titleSmall)
                                            Text(row.detail ?: "No saved match is available to retry.", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                                if (!row.added && candidate != null && !row.detail.isNullOrBlank()) {
                                    Text(row.detail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp))
                                }
                            }
                        }
                    }
                } else if (!selectingSources && autoImportPending) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (queueForDownloadRequested) {
                                "Search complete. Adding the best eligible match per title, then queueing its available chapters."
                            } else {
                                "Search complete. Adding the best strong match per title, or the best weak match when no strong match exists."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val importProgress = importInfo?.progress
                        val done = importProgress?.getInt(BatchImportJob.KEY_COMPLETED, 0) ?: 0
                        val total = importProgress?.getInt(BatchImportJob.KEY_TOTAL, 0) ?: 0
                        if (total > 0) LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                        Text(if (total > 0) "Adding titles: $done/$total" else "Preparing library additions…", style = MaterialTheme.typography.bodySmall)
                    }
                } else if (!selectingSources && results.isNotEmpty() && !autoImportRequested) {
                    TabRow(selectedTabIndex = selectedTab) {
                        Tab(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            text = { Text("Strong (${strongResults.size})") },
                        )
                        Tab(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            text = { Text("Weak (${weakResults.size})") },
                        )
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item {
                            Text(
                                if (selectedTab == 0) {
                                    "Strong matches: exact or close title hits. Prefer these for bulk add."
                                } else {
                                    "Weak matches: looser search hits kept for manual review. They stay available but are not pre-selected by “best per title”."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "${visibleResults.size} on this tab · ${selected.size} selected overall",
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        val ids = visibleResults.map { it.id }
                                        if (ids.all { it in selected }) {
                                            selected.removeAll(ids.toSet())
                                        } else {
                                            ids.forEach { id -> if (id !in selected) selected.add(id) }
                                        }
                                    },
                                ) { Text("Select all on tab") }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        selected.clear()
                                        val candidates = if (selectedTab == 0) strongResults else weakResults
                                        TitleSearchCandidateDeduplicator.bestPerInput(candidates).forEach { selected.add(it.id) }
                                    },
                                ) {
                                    Text(if (selectedTab == 0) "Select best strong per title" else "Select closest weak per title")
                                }
                                TextButton(onClick = { selected.clear() }) { Text("Clear selection") }
                            }
                            Button(
                                enabled = selectedUrls.isNotEmpty(),
                                onClick = {
                                    BatchImportJob.startTitleMatches(context.applicationContext, selectedUrls)
                                    navigator?.pop()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Add selected confirmed titles (${selectedUrls.size})") }
                        }
                        items(visibleResults, key = { it.id }) { candidate ->
                            CandidateCard(
                                candidate = candidate,
                                checked = candidate.id in selected,
                                onCheckedChange = { checked ->
                                    if (checked) selected.add(candidate.id) else selected.remove(candidate.id)
                                },
                            )
                        }
                    }
                } else if (!selectingSources && autoImportRequested && searchSucceeded && !autoImportComplete) {
                    Text(
                        if (failureExportRequired && (importWorkId == null || importInfo?.state?.isFinished == true)) {
                            "Creating the failed-title TXT and preparing search results…"
                        } else {
                            "Preparing title search results…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                } else if (!selectingSources && !running && info?.state?.isFinished == true) {
                    val failed = info?.state == WorkInfo.State.FAILED
                    val failureDetail = info?.outputData?.getString(BatchTitleSearchWorker.KEY_FAILURE_REASON)
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            when {
                                paused -> "Search paused. Completed title checkpoints and the original input/settings are saved."
                                failed -> "Title search stopped before completing. Only fully searched titles are checkpointed; no titles were automatically added from this incomplete run."
                                info?.state == WorkInfo.State.CANCELLED -> "Title search was cancelled. Completed title checkpoints are saved."
                                else -> "No matching titles were found across the enabled installed sources."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (failed && !failureDetail.isNullOrBlank()) Text(failureDetail, style = MaterialTheme.typography.bodySmall)
                        if (canResume && (paused || failed || info?.state == WorkInfo.State.CANCELLED)) {
                            Button(
                                onClick = {
                                    val previousWorkId = jobId ?: return@Button
                                    titleSearchScope.launch {
                                        val resumed = BatchTitleSearchWorker.resume(context.applicationContext, previousWorkId)
                                        if (resumed != null) jobId = resumed.toString()
                                    }
                                },
                            ) { Text("Resume from last completed title") }
                        } else if (!canResume && (failed || info?.state == WorkInfo.State.CANCELLED)) {
                            Text(
                                "This search was started by an older build without a saved session. Re-select its TXT to safely start a new search; future searches can resume from saved checkpoints.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                } else if (!selectingSources && !running) {
                    Text(
                        "Preparing title search…",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CandidateCard(
    candidate: TitleSearchCandidate,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    showCheckbox: Boolean = true,
) {
    Card(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(8.dp)) {
            if (showCheckbox) Checkbox(checked = checked, onCheckedChange = onCheckedChange)
            AsyncImage(
                model = candidate.thumbnailUrl,
                contentDescription = candidate.matchedTitle,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(64.dp),
            )
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(candidate.matchedTitle, style = MaterialTheme.typography.titleSmall)
                Text("${candidate.sourceName} · from: ${candidate.inputTitle}", style = MaterialTheme.typography.bodySmall)
                Text(candidate.url, style = MaterialTheme.typography.labelSmall)
                if (TitleMatchQuality.isExact(candidate)) {
                    Text("Exact title", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                } else if (TitleMatchQuality.isStrong(candidate)) {
                    Text("Strong match", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

data class AutoImportedTitleResult(
    val inputTitle: String,
    val candidate: TitleSearchCandidate?,
    val added: Boolean,
    val detail: String?,
)

internal data class TitleImportAttempt(val added: Boolean, val detail: String?)

private fun readTitleImportAttempts(path: String?): Map<String, TitleImportAttempt> = runCatching {
    val file = path?.let(::File) ?: return@runCatching emptyMap()
    if (!file.isFile) return@runCatching emptyMap()
    file.readLines().mapNotNull { line ->
        val fields = line.split('\t')
        if (fields.size < 3) return@mapNotNull null
        val url = runCatching { String(Base64.decode(fields[1], Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
        val detail = runCatching { String(Base64.decode(fields[2], Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()?.ifBlank { null }
        canonicalImportUrl(url) to TitleImportAttempt(fields[0] == "ADDED", detail)
    }.toMap()
}.getOrDefault(emptyMap())

internal fun buildAutomaticTitleResults(
    inputTitles: List<String>,
    candidates: List<TitleSearchCandidate>,
    attempts: Map<String, TitleImportAttempt>,
    terminalSourceFailureTitles: Set<String> = emptySet(),
    matchThreshold: Int = 0,
    strongOnly: Boolean = false,
): List<AutoImportedTitleResult> {
    val titles = inputTitles.ifEmpty { candidates.map { it.inputTitle }.distinctBy { it.trim().lowercase() } }
    return titles.distinctBy { it.trim().lowercase() }.map { title ->
        val best = TitleSearchCandidateDeduplicator.bestPerInputWithProfile(
            candidates.filter { it.inputTitle.trim().equals(title.trim(), ignoreCase = true) },
            matchThreshold,
            strongOnly,
        ).firstOrNull()
        val attempt = best?.let { attempts[canonicalImportUrl(it.url)] }
        AutoImportedTitleResult(
            inputTitle = title,
            candidate = best,
            added = attempt?.added == true,
            detail = when {
                best == null && title.trim().lowercase() in terminalSourceFailureTitles ->
                    "No match was found in the sources that responded. One or more sources failed and were not retried, so this result may be incomplete."
                best == null -> "No matching title was found in the selected sources."
                attempt == null -> "The title was not added."
                attempt.added -> null
                else -> attempt.detail ?: "The source could not add this title."
            },
        )
    }
}

internal fun applyManualTitleImportAttempts(
    rows: List<AutoImportedTitleResult>,
    candidates: List<TitleSearchCandidate>,
    attempts: Map<String, TitleImportAttempt>,
): List<AutoImportedTitleResult> {
    if (attempts.isEmpty()) return rows
    val attemptedByInput = candidates.asSequence()
        .filter { canonicalImportUrl(it.url) in attempts }
        .groupBy { it.inputTitle.trim().lowercase() }
    return rows.map { row ->
        if (row.added) return@map row
        val attempted = attemptedByInput[row.inputTitle.trim().lowercase()].orEmpty()
        val chosen = attempted.maxWithOrNull(
            compareBy<TitleSearchCandidate> { attempts.getValue(canonicalImportUrl(it.url)).added }
                .thenBy { TitleMatchQuality.similarityScore(it) }
                .thenByDescending { it.sourceName.lowercase() },
        ) ?: return@map row
        val attempt = attempts.getValue(canonicalImportUrl(chosen.url))
        AutoImportedTitleResult(
            inputTitle = row.inputTitle,
            candidate = chosen,
            added = attempt.added,
            detail = if (attempt.added) null else attempt.detail ?: "The selected match could not be added.",
        )
    }
}

internal fun failedTitleListText(rows: List<AutoImportedTitleResult>): String {
    val failed = rows.asSequence()
        .filterNot { it.added }
        .map { it.inputTitle.trim() }
        .filter(String::isNotBlank)
        .distinctBy { it.lowercase() }
        .toList()
    return if (failed.isEmpty()) "" else failed.joinToString("\n", postfix = "\n")
}

internal fun failedTitleExportFileName(timestamp: String): String = "Komikku_failed_titles_$timestamp.txt"

class BatchTitleFailureExportWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val sessionId = inputData.getString(BatchTitleSearchWorker.KEY_SESSION_ID) ?: return@withContext Result.failure()
            val manifest = BatchTitleSearchWorker.loadManifest(applicationContext, sessionId)
                ?: return@withContext Result.failure()
            val folderTreeUri = manifest.outputTreeUri?.let(Uri::parse)
                ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "No output folder permission was saved."))
            val titles = BatchTitleSearchWorker.sessionInputTitles(applicationContext, sessionId)
            val resultPath = File(applicationContext.filesDir, "batch-title-search-$sessionId.final-results").absolutePath
            val candidates = BatchTitleSearchWorker.readResults(applicationContext, resultPath)
            val importAttempts = readTitleImportAttempts(inputData.getString(KEY_IMPORT_RESULTS_FILE))
            val terminalFailures = BatchTitleSearchWorker.terminalSourceFailureTitles(applicationContext, sessionId)
            val rows = buildAutomaticTitleResults(titles, candidates, importAttempts, terminalFailures)
            val autoImport = inputData.getBoolean(KEY_AUTO_IMPORT, manifest.autoImport)
            val failedRows = if (autoImport) rows else rows.filter { it.candidate == null }
            val contents = failedTitleListText(failedRows)

            val rootDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
                folderTreeUri,
                DocumentsContract.getTreeDocumentId(folderTreeUri),
            )
            val timestamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US)
                .format(java.util.Date())
            val outputUri = DocumentsContract.createDocument(
                applicationContext.contentResolver,
                rootDocumentUri,
                "text/plain",
                failedTitleExportFileName(timestamp),
            ) ?: throw IOException("The selected folder did not accept the failed-title TXT file.")
            applicationContext.contentResolver.openOutputStream(outputUri, "w")?.bufferedWriter(Charsets.UTF_8)?.use { it.write(contents) }
                ?: throw IOException("Could not write the failed-title TXT file.")
            Result.success(
                workDataOf(
                    KEY_FILE_URI to outputUri.toString(),
                    KEY_FAILED_COUNT to failedRows.count { !it.added },
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            xLogE("Failed-title TXT export failed", error)
            Result.failure(workDataOf(KEY_ERROR to (error.message ?: error.javaClass.simpleName)))
        }
    }

    companion object {
        const val KEY_IMPORT_RESULTS_FILE = "failure_export_import_results_file"
        const val KEY_AUTO_IMPORT = "failure_export_auto_import"
        const val KEY_FILE_URI = "failure_export_file_uri"
        const val KEY_FAILED_COUNT = "failure_export_failed_count"
        const val KEY_ERROR = "failure_export_error"
    }
}

private fun canonicalImportUrl(value: String): String = value.trim().trimEnd('/').lowercase()

data class TitleSearchCandidate(
    val id: String,
    val inputTitle: String,
    val matchedTitle: String,
    val sourceName: String,
    val url: String,
    val thumbnailUrl: String?,
)

/** Classifies search hits so the UI can split strong vs weak tabs. */
internal object TitleMatchQuality {
    fun isExact(candidate: TitleSearchCandidate): Boolean =
        candidate.matchedTitle.trim().equals(candidate.inputTitle.trim(), ignoreCase = true)

    fun isStrong(candidate: TitleSearchCandidate): Boolean {
        if (isExact(candidate)) return true
        val input = TitleSearchCandidateDeduplicator.normalize(candidate.inputTitle)
        val matched = TitleSearchCandidateDeduplicator.normalize(candidate.matchedTitle)
        if (input.isEmpty() || matched.isEmpty()) return false
        if (input == matched) return true
        if (matched.contains(input) || input.contains(matched)) return true
        val inputTokens = input.chunkedTokens()
        val matchedTokens = matched.chunkedTokens().toSet()
        if (inputTokens.isEmpty()) return false
        val hits = inputTokens.count { it in matchedTokens }
        return hits * 2 >= inputTokens.size && hits >= 2
    }

    /** Stable 0..2000 score used to choose the closest result for a required title. */
    fun similarityScore(candidate: TitleSearchCandidate): Int {
        val input = TitleSearchCandidateDeduplicator.normalize(candidate.inputTitle)
        val matched = TitleSearchCandidateDeduplicator.normalize(candidate.matchedTitle)
        if (input.isEmpty() || matched.isEmpty()) return 0
        val maxLength = maxOf(input.length, matched.length)
        val editScore = ((maxLength - levenshteinDistance(input, matched)) * 1000 / maxLength).coerceAtLeast(0)
        val inputTokens = candidate.inputTitle.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
        val matchedTokens = candidate.matchedTitle.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
            .toSet()
        val tokenScore = if (inputTokens.isEmpty()) 0 else inputTokens.count { it in matchedTokens } * 1000 / inputTokens.size
        return editScore + tokenScore
    }

    private fun levenshteinDistance(left: String, right: String): Int {
        var previous = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1)
            current[0] = i + 1
            for (j in right.indices) {
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + if (left[i] == right[j]) 0 else 1,
                )
            }
            previous = current
        }
        return previous[right.length]
    }

    private fun String.chunkedTokens(): List<String> {
        if (length < 3) return emptyList()
        return Regex("[a-z0-9]{3,}").findAll(this).map { it.value }.toList()
            .ifEmpty { listOf(this) }
    }
}

/**
 * Per-input-title collapse only: keep every unique URL for a given input title,
 * and never merge different input titles together.
 */
internal object TitleSearchCandidateDeduplicator {
    fun collapse(candidates: List<TitleSearchCandidate>): List<TitleSearchCandidate> {
        return candidates
            .groupBy { it.inputTitle.trim().lowercase() }
            .values
            .flatMap { group ->
                group
                    .distinctBy { it.url.trim().trimEnd('/').lowercase() }
                    .sortedWith(
                        compareByDescending<TitleSearchCandidate> { TitleMatchQuality.isExact(it) }
                            .thenByDescending { TitleMatchQuality.isStrong(it) }
                            .thenBy { it.sourceName.lowercase() }
                            .thenBy { it.url.lowercase() },
                    )
            }
    }

    fun bestPerInputPreferringStrong(candidates: List<TitleSearchCandidate>): List<TitleSearchCandidate> =
        candidates.groupBy { it.inputTitle.trim().lowercase() }.values.mapNotNull { group ->
            val strong = group.filter(TitleMatchQuality::isStrong)
            bestPerInput(if (strong.isNotEmpty()) strong else group).singleOrNull()
        }

    fun bestPerInputWithProfile(candidates: List<TitleSearchCandidate>, matchThreshold: Int, strongOnly: Boolean): List<TitleSearchCandidate> =
        candidates.groupBy { it.inputTitle.trim().lowercase() }.values.mapNotNull { group ->
            val eligible = group.filter { TitleMatchQuality.similarityScore(it) >= matchThreshold.coerceIn(0, 100) * 20 }
            val strong = eligible.filter(TitleMatchQuality::isStrong)
            val chosen = when {
                strong.isNotEmpty() -> strong
                strongOnly -> emptyList()
                else -> eligible
            }
            bestPerInput(chosen).singleOrNull()
        }

    fun bestPerInput(candidates: List<TitleSearchCandidate>): List<TitleSearchCandidate> {
        return candidates
            .groupBy { it.inputTitle.trim().lowercase() }
            .values
            .map { group ->
                group.minWith(
                    compareByDescending<TitleSearchCandidate> { TitleMatchQuality.isExact(it) }
                        .thenByDescending { TitleMatchQuality.isStrong(it) }
                        .thenByDescending { TitleMatchQuality.similarityScore(it) }
                        .thenBy { it.sourceName.lowercase() }
                        .thenBy { it.url.lowercase() },
                )
            }
    }

    fun normalize(value: String): String = Normalizer
        .normalize(value.replace(Regex("\\([^)]*\\)|\\[[^]]*\\]"), " "), Normalizer.Form.NFKD)
        .lowercase()
        .filter { it.isLetterOrDigit() }
}

internal object TitleSearchCheckpoint {
    private const val PREFIX = "#batch-title-search-complete:"
    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun marker(title: String): String {
        val bytes = title.toByteArray(Charsets.UTF_8)
        val encoded = StringBuilder(((bytes.size + 2) / 3) * 4)
        var index = 0
        while (index < bytes.size) {
            val first = bytes[index].toInt() and 0xff
            val second = if (index + 1 < bytes.size) bytes[index + 1].toInt() and 0xff else 0
            val third = if (index + 2 < bytes.size) bytes[index + 2].toInt() and 0xff else 0
            encoded.append(BASE64_ALPHABET[first ushr 2])
            encoded.append(BASE64_ALPHABET[((first and 0x03) shl 4) or (second ushr 4)])
            encoded.append(if (index + 1 < bytes.size) BASE64_ALPHABET[((second and 0x0f) shl 2) or (third ushr 6)] else '=')
            encoded.append(if (index + 2 < bytes.size) BASE64_ALPHABET[third and 0x3f] else '=')
            index += 3
        }
        return PREFIX + encoded
    }

    fun isMarker(line: String): Boolean = line.startsWith(PREFIX)

    fun isComplete(lines: List<String>, title: String, decodedCandidates: List<TitleSearchCandidate>): Boolean {
        val firstLine = lines.firstOrNull()
        if (firstLine != null && isMarker(firstLine)) return firstLine == marker(title)
        // Legacy checkpoints had no marker. Only accept them when a result explicitly
        // belongs to this input title; a row for another index/title must be searched.
        return decodedCandidates.any { it.inputTitle.trim().equals(title.trim(), ignoreCase = true) }
    }
}

internal object TitleSearchSourceCheckpoint {
    private const val PREFIX = "#batch-title-search-source-complete:"
    private const val FAILURE_PREFIX = "#batch-title-search-source-failure:"
    const val SOURCE_FAILURE_ATTEMPTS = 1

    fun marker(title: String, sourceId: Long): String =
        "$PREFIX$sourceId:${TitleSearchCheckpoint.marker(title).substringAfterLast(':')}"

    fun isComplete(lines: List<String>, title: String, sourceId: Long): Boolean =
        lines.firstOrNull() == marker(title, sourceId)

    fun failureMarker(title: String, sourceId: Long, attempts: Int): String =
        "$FAILURE_PREFIX$sourceId:$attempts:${TitleSearchCheckpoint.marker(title).substringAfterLast(':')}"

    fun failureAttempts(lines: List<String>, title: String, sourceId: Long): Int {
        val line = lines.firstOrNull()?.takeIf { it.startsWith(FAILURE_PREFIX) } ?: return 0
        val parts = line.removePrefix(FAILURE_PREFIX).split(':', limit = 3)
        if (parts.size != 3 || parts[0].toLongOrNull() != sourceId) return 0
        if (parts[2] != TitleSearchCheckpoint.marker(title).substringAfterLast(':')) return 0
        return parts[1].toIntOrNull()?.coerceAtLeast(0) ?: 0
    }

    // A failed source/title check is final for this run; previous persisted markers remain compatible.
    fun isTerminalFailure(attempts: Int): Boolean = attempts >= SOURCE_FAILURE_ATTEMPTS

    fun shouldFinalizeTitle(hasMatch: Boolean, allSourceChecksSettled: Boolean): Boolean =
        hasMatch || allSourceChecksSettled
}

internal data class TitleSearchConcurrencyLimits(
    val parallelTitles: Int,
    val globalSourceSearches: Int,
    val perSourceSearches: Int,
    val timeoutMillis: Long,
)

internal object TitleSearchWorkerRecoveryPolicy {
    // Worker/storage recovery is separate from source-search retries. Source failures
    // are caught and checkpointed as terminal title/source outcomes.
    fun shouldRetryWorker(error: Throwable): Boolean = error is IOException
}

internal enum class TitleSearchSpeedPreset(
    val label: String,
    val description: String,
    private val normalLimits: TitleSearchConcurrencyLimits,
    private val throttledLimits: TitleSearchConcurrencyLimits,
) {
    FAST(
        "Fast",
        "Fast while keeping the app responsive: up to 16 source requests at once.",
        TitleSearchConcurrencyLimits(2, 16, 3, 8_000L),
        TitleSearchConcurrencyLimits(1, 10, 2, 10_000L),
    ),
    BALANCED(
        "Balanced",
        "Moderate parallelism for a better balance between speed and source stability.",
        TitleSearchConcurrencyLimits(2, 12, 2, 9_000L),
        TitleSearchConcurrencyLimits(1, 8, 2, 12_000L),
    ),
    GENTLE(
        "Gentle",
        "Fewer simultaneous requests to reduce source and device load; usually slower.",
        TitleSearchConcurrencyLimits(2, 8, 1, 12_000L),
        TitleSearchConcurrencyLimits(1, 6, 1, 15_000L),
    );

    fun concurrencyLimits(throttled: Boolean): TitleSearchConcurrencyLimits =
        if (throttled) throttledLimits else normalLimits

    companion object {
        fun fromName(value: String?): TitleSearchSpeedPreset =
            values().firstOrNull { it.name == value } ?: FAST
    }
}

private fun formatTitleSearchEta(seconds: Int): String {
    val remaining = seconds.coerceAtLeast(0)
    return when {
        remaining < 60 -> "$remaining sec"
        remaining < 3_600 -> "${remaining / 60} min"
        else -> "${remaining / 3_600} hr ${(remaining % 3_600) / 60} min"
    }
}

class BatchTitleSearchWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    private val sourceManager: SourceManager = Injekt.get()
    private val sourcePreferences: eu.kanade.domain.source.service.SourcePreferences = Injekt.get()
    override suspend fun doWork(): Result {
        val workId = inputData.getString(KEY_SESSION_ID) ?: id.toString()
        clearRetryFailure(applicationContext, id.toString())
        try {
        val resultDirectory = File(applicationContext.filesDir, "batch-title-search-$workId.result-rows")
        val finalResultFile = File(applicationContext.filesDir, "batch-title-search-$workId.final-results")
        val titles = runCatching {
            inputData.getString(KEY_TITLES_FILE)?.let { File(it).readLines() }
                ?: inputData.getString(KEY_URI)?.let(Uri::parse)?.let { uri ->
                    applicationContext.contentResolver.openInputStream(uri)?.bufferedReader()?.useLines { lines -> lines.toList() }.orEmpty()
                }
                ?: emptyList()
        }.map { lines ->
            lines.map(::cleanTitle).map(String::trim).filter(String::isNotBlank).distinct()
        }.getOrElse { xLogE("Title file read failed", it); return Result.failure() }
        val enabledLanguages = sourcePreferences.enabledLanguages().get()
        val disabled = sourcePreferences.disabledSources().get()
        val requestedSourceIds = inputData.getLongArray(KEY_SOURCE_IDS)?.toSet()
        val sources = sourceManager.getVisibleSources()
            .filterIsInstance<HttpSource>()
            .filter { requestedSourceIds?.contains(it.id) ?: (it.lang in enabledLanguages && it.id.toString() !in disabled) }
        if (requestedSourceIds != null && sources.map { it.id }.toSet() != requestedSourceIds) {
            throw IllegalStateException("One or more selected sources are no longer installed. Reinstall them, then resume this search.")
        }
        if (sources.isEmpty()) throw IllegalStateException("No selected online sources are currently available.")
        if (!resultDirectory.exists() && !resultDirectory.mkdirs()) return Result.failure()
        resultDirectory.listFiles().orEmpty()
            .filter { it.name.startsWith(".") && it.name.endsWith(".tmp") }
            .forEach { it.delete() }
        fun rowFile(index: Int) = File(resultDirectory, "${index.toString().padStart(8, '0')}.row")
        fun sourceRowFile(index: Int, sourceId: Long) = sourceCheckpointFile(applicationContext, workId, index, sourceId)
        fun sourceErrorFile(index: Int, sourceId: Long) = sourceFailureFile(applicationContext, workId, index, sourceId)
        fun visitedFile(index: Int) = File(resultDirectory, "${index.toString().padStart(8, '0')}.visited")
        val completeFlags = titles.indices.map { index -> isCompletedCheckpoint(rowFile(index), titles[index]) }
        val checkpointCandidates = titles.indices
            .filter { index -> completeFlags[index] }
            .flatMap { index -> rowFile(index).readLines().filterNot(TitleSearchCheckpoint::isMarker) }
            .mapNotNull(::decode)
            .distinctBy { it.id }
        val checkpointResults = TitleSearchCandidateDeduplicator.collapse(checkpointCandidates)
        val completed = AtomicInteger(completeFlags.count { it })
        val visited = AtomicInteger(titles.indices.count { index ->
            completeFlags[index] || visitedFile(index).isFile || sources.any { source ->
                readSourceCheckpoint(sourceRowFile(index, source.id), titles[index], source.id) != null
            }
        })
        val found = AtomicInteger(checkpointResults.size)
        val foundStrong = AtomicInteger(checkpointResults.count { TitleMatchQuality.isStrong(it) })
        val foundWeak = AtomicInteger(checkpointResults.count { !TitleMatchQuality.isStrong(it) })
        val speedPreset = TitleSearchSpeedPreset.fromName(inputData.getString(KEY_SPEED_PRESET))
        val importRunning = hasActiveLibraryImport()
        val limits = searchConcurrencyLimits(speedPreset, importRunning)
        val titleSemaphore = Semaphore(limits.parallelTitles)
        val sourceSearchSemaphore = Semaphore(limits.globalSourceSearches)
        val perSourceSemaphores = sources.associate { it.id to Semaphore(limits.perSourceSearches) }
        val sourceHealth = ConcurrentHashMap<Long, SourceHealthMetrics>()
        if (!setForegroundSafely()) return Result.retry()

        suspend fun publishProgress() {
            setProgress(
                workDataOf(
                    KEY_COMPLETED to completed.get(),
                    KEY_VISITED to visited.get(),
                    KEY_TOTAL to titles.size,
                    KEY_FOUND to found.get(),
                    KEY_FOUND_STRONG to foundStrong.get(),
                    KEY_FOUND_WEAK to foundWeak.get(),
                    KEY_ETA_SECONDS to -1,
                    KEY_SPEED_PRESET to speedPreset.name,
                    KEY_AUTO_IMPORT to inputData.getBoolean(KEY_AUTO_IMPORT, false),
                    KEY_PAUSED to isPaused(applicationContext, workId),
                    KEY_BACKGROUND_IMPORT_ACTIVE to importRunning,
                ),
            )
            updateNotification(
                completed.get(),
                titles.size,
                "Visited ${visited.get()}/${titles.size} title inputs · ${completed.get()} finalized",
            )
        }

        publishProgress()
        coroutineScope {
            // A failed source/title check is checkpointed once as final. Successful
            // responses are checkpointed immediately, and other sources/titles keep
            // progressing without waiting or retrying the failed source.
            while (completed.get() < titles.size) {
                titles.indices.chunked(limits.parallelTitles).forEach { batch ->
                    batch.mapNotNull { index ->
                        val title = titles[index]
                        if (isCompletedCheckpoint(rowFile(index), title)) return@mapNotNull null
                        async(Dispatchers.IO) {
                            titleSemaphore.withPermit {
                                awaitNotPaused(workId)
                                if (visitedFile(index).createNewFile()) visited.incrementAndGet()
                                for (sourceBatch in sources.chunked(8)) {
                                    sourceBatch.map { source ->
                                        async {
                                            awaitNotPaused(workId)
                                            val sourceFile = sourceRowFile(index, source.id)
                                            if (readSourceCheckpoint(sourceFile, title, source.id) != null) return@async
                                            val errorFile = sourceErrorFile(index, source.id)
                                            if (TitleSearchSourceCheckpoint.isTerminalFailure(readSourceFailureAttempts(errorFile, title, source.id))) return@async
                                            val sourceStartedAt = System.nanoTime()
                                            val sourceCandidates = try {
                                                searchSource(
                                                    source,
                                                    title,
                                                    sourceSearchSemaphore,
                                                    perSourceSemaphores.getValue(source.id),
                                                    limits.timeoutMillis,
                                                    workId,
                                                )
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (error: Exception) {
                                                sourceHealth.getOrPut(source.id, ::SourceHealthMetrics).record(
                                                    success = false,
                                                    latencyMs = (System.nanoTime() - sourceStartedAt) / 1_000_000L,
                                                    error = error.message ?: error.javaClass.simpleName,
                                                )
                                                writeSourceFailureAttempt(errorFile, title, source.id, TitleSearchSourceCheckpoint.SOURCE_FAILURE_ATTEMPTS)
                                                xLogE("Title-search source ${source.name} failed for this title; it will not be retried", error)
                                                return@async
                                            }
                                            sourceHealth.getOrPut(source.id, ::SourceHealthMetrics).record(
                                                success = true,
                                                latencyMs = (System.nanoTime() - sourceStartedAt) / 1_000_000L,
                                            )
                                            writeSourceCheckpoint(sourceFile, title, source.id, sourceCandidates)
                                            AtomicFile(errorFile).delete()
                                        }
                                    }.awaitAll()
                                }
                                val sourceCandidates = sources.flatMap { source ->
                                    readSourceCheckpoint(sourceRowFile(index, source.id), title, source.id).orEmpty()
                                }
                                val allSourceChecksSettled = sources.all {
                                    readSourceCheckpoint(sourceRowFile(index, it.id), title, it.id) != null ||
                                        TitleSearchSourceCheckpoint.isTerminalFailure(
                                            readSourceFailureAttempts(sourceErrorFile(index, it.id), title, it.id),
                                        )
                                }

                                // If any selected source found the title, the user asked
                                // not to block/retry it just because another source failed.
                                // Otherwise keep it pending only until every source has
                                // either answered or failed once.
                                if (TitleSearchSourceCheckpoint.shouldFinalizeTitle(sourceCandidates.isNotEmpty(), allSourceChecksSettled)) {
                                    val outputFile = rowFile(index)
                                    val tempFile = File(resultDirectory, ".${outputFile.name}.tmp")
                                    val titleCandidates = TitleSearchCandidateDeduplicator.collapse(sourceCandidates)
                                    val rows = buildString {
                                        append(TitleSearchCheckpoint.marker(title))
                                        if (titleCandidates.isNotEmpty()) {
                                            append('\n')
                                            append(titleCandidates.joinToString("\n") { encode(it) })
                                        }
                                    }
                                    try {
                                        FileOutputStream(tempFile).use { stream ->
                                            stream.write(rows.toByteArray(Charsets.UTF_8))
                                            stream.fd.sync()
                                        }
                                        if (!tempFile.renameTo(outputFile)) throw IOException("Unable to commit title-search checkpoint ${outputFile.name}")
                                    } catch (error: Throwable) {
                                        tempFile.delete()
                                        throw error
                                    }
                                    completed.incrementAndGet()
                                    found.addAndGet(titleCandidates.size)
                                    foundStrong.addAndGet(titleCandidates.count { TitleMatchQuality.isStrong(it) })
                                    foundWeak.addAndGet(titleCandidates.count { !TitleMatchQuality.isStrong(it) })
                                }
                            }
                        }
                    }.awaitAll()
                    publishProgress()
                }

                if (completed.get() >= titles.size) break
                throw IOException("Some title/source checks remain incomplete after the current search pass.")
            }
        }
        sources.forEach { source ->
            val metrics = sourceHealth[source.id] ?: return@forEach
            val attempts = metrics.succeeded.get() + metrics.failed.get()
            val averageLatency = if (attempts > 0) metrics.totalLatencyMs.get() / attempts else 0L
            val failureCount = metrics.failed.get()
            KomikkuExtendedFeatureStore.recordSourceEvent(
                context = applicationContext,
                source = source.name,
                kind = if (failureCount > 0) "title-search ($failureCount failures)" else "title-search",
                success = failureCount == 0,
                latencyMs = averageLatency,
                error = metrics.lastError.takeIf { failureCount > 0 },
            )
        }
        val uniqueTitleCount = writeConsolidatedResults(resultDirectory, finalResultFile, titles)
        updateNotification(titles.size, titles.size, "Search complete · $uniqueTitleCount unique title matches")
        val autoImport = inputData.getBoolean(KEY_AUTO_IMPORT, false)
        val titlesResultFile = File(applicationContext.filesDir, "batch-title-search-$workId.titles")
        titlesResultFile.writeText(titles.joinToString("\n") { Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) })
        val importWorkId = if (autoImport) {
            val urls = TitleSearchCandidateDeduplicator.bestPerInputWithProfile(
                readResults(applicationContext, finalResultFile.absolutePath),
                inputData.getInt(KEY_MATCH_THRESHOLD, 0),
                inputData.getBoolean(KEY_STRONG_ONLY, false),
            ).map { it.url }.distinctBy(::canonicalImportUrl)
            if (urls.isEmpty()) null else runCatching {
                BatchImportJob.startTitleMatches(applicationContext, urls, titleSearchWorkId = workId).toString()
            }.onFailure { xLogE("Automatic title import could not be queued", it) }.getOrNull()
        } else null
        if (!autoImport || importWorkId == null) {
            enqueueFailureTitleExport(applicationContext, workId, importResultsPath = null, autoImport = autoImport)
        }
        clearRetryFailure(applicationContext, id.toString())
        clearSavedJob(applicationContext, id.toString())
        val output = Data.Builder()
            .putString(KEY_RESULT_FILE, finalResultFile.absolutePath)
            .putString(KEY_TITLES_RESULT_FILE, titlesResultFile.absolutePath)
            .putInt(KEY_COMPLETED, titles.size)
            .putInt(KEY_TOTAL, titles.size)
            .putBoolean(KEY_AUTO_IMPORT, autoImport)
            .apply { if (importWorkId != null) putString(KEY_IMPORT_WORK_ID, importWorkId) }
            .build()
        return Result.success(output)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            xLogE("Title search session failed before all selected sources completed", error)
            val reason = error.message?.take(500) ?: error.javaClass.simpleName
            if (TitleSearchWorkerRecoveryPolicy.shouldRetryWorker(error)) {
                saveRetryFailure(applicationContext, id.toString(), reason)
                return Result.retry()
            }
            clearRetryFailure(applicationContext, id.toString())
            return Result.failure(workDataOf(KEY_FAILURE_REASON to reason))
        }
    }

    private fun writeConsolidatedResults(resultDirectory: File, finalResultFile: File, titles: List<String>): Int {
        val validTitleKeys = titles.map { it.trim().lowercase() }.toSet()
        val candidates = resultDirectory.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".row") }
            .sortedBy { it.name }
            .flatMap { it.readLines() }
            .mapNotNull(::decode)
            .filter { it.inputTitle.trim().lowercase() in validTitleKeys }
            .distinctBy { it.id }
        val uniqueCandidates = TitleSearchCandidateDeduplicator.collapse(candidates)
        val atomicFile = AtomicFile(finalResultFile)
        val output = atomicFile.startWrite()
        try {
            val payload = uniqueCandidates.joinToString("\n") { encode(it) }
            if (payload.isNotEmpty()) output.write(payload.toByteArray(Charsets.UTF_8))
            output.fd.sync()
            atomicFile.finishWrite(output)
        } catch (error: Throwable) {
            atomicFile.failWrite(output)
            throw error
        }
        return uniqueCandidates.size
    }

    private fun hasActiveLibraryImport(): Boolean = runCatching {
        applicationContext.workManager.getWorkInfosByTag(BatchImportJob.WORK_TAG).get()
            .any { !it.state.isFinished }
    }.getOrDefault(false)

    private fun searchConcurrencyLimits(speedPreset: TitleSearchSpeedPreset, importRunning: Boolean): TitleSearchConcurrencyLimits {
        val powerManager = applicationContext.getSystemService(PowerManager::class.java)
        val powerSave = powerManager?.isPowerSaveMode == true
        val thermallyConstrained = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && runCatching {
            (powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE
        }.getOrDefault(false)
        return speedPreset.concurrencyLimits(powerSave || thermallyConstrained || importRunning)
    }

    private suspend fun searchSource(
        source: Source,
        title: String,
        globalSemaphore: Semaphore,
        sourceSemaphore: Semaphore,
        timeoutMillis: Long,
        workId: String,
    ): List<TitleSearchCandidate> =
        searchSourceOnce(source, title, globalSemaphore, sourceSemaphore, timeoutMillis, workId)

    private suspend fun searchSourceOnce(
        source: Source,
        title: String,
        globalSemaphore: Semaphore,
        sourceSemaphore: Semaphore,
        timeoutMillis: Long,
        workId: String,
    ): List<TitleSearchCandidate> {
        return try {
            awaitNotPaused(workId)
            val page = sourceSemaphore.withPermit {
                globalSemaphore.withPermit {
                    withTimeoutOrNull(timeoutMillis) {
                        source.getSearchManga(1, title.sanitize(), source.getFilterList())
                    }
                }
            } ?: throw IOException("Search timed out for ${source.name} while checking '$title'.")
            page.mangas.map { manga ->
                val local = manga.toDomainManga(source.id)
                val mangaUrl = absoluteUrl(source, manga.url)
                TitleSearchCandidate(
                    id = candidateId(title, source.id, mangaUrl),
                    inputTitle = title,
                    matchedTitle = manga.title,
                    sourceName = source.name,
                    url = mangaUrl,
                    thumbnailUrl = local.thumbnailUrl?.let { absoluteUrl(source, it) },
                )
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            throw IOException("Search failed for ${source.name} while checking '$title': ${error.message ?: error.javaClass.simpleName}", error)
        }
    }
    private suspend fun awaitNotPaused(workId: String) {
        if (isPaused(applicationContext, workId) || isStopped) throw CancellationException("Title search paused or stopped")
    }
    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        NOTIFICATION_ID,
        applicationContext.notificationBuilder(Notifications.CHANNEL_KOMIKKU_IMPORT) {
            setSmallIcon(R.drawable.ic_komikku)
            setContentTitle("Finding titles in enabled sources")
            setContentText("Searching enabled sources")
            setOngoing(true)
            setOnlyAlertOnce(true)
            setPriority(NotificationCompat.PRIORITY_LOW)
        }.build(),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )
    private fun updateNotification(completed: Int, total: Int, detail: String) {
        val openIntent = Intent(applicationContext, eu.kanade.tachiyomi.ui.main.MainActivity::class.java).apply {
            action = ACTION_OPEN_BATCH_TITLE_SEARCH
            putExtra(EXTRA_WORK_ID, id.toString())
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(applicationContext, id.hashCode(), openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        NotificationManagerCompat.from(applicationContext).notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(applicationContext, Notifications.CHANNEL_KOMIKKU_IMPORT)
                .setSmallIcon(R.drawable.ic_komikku)
                .setContentTitle("Finding titles in enabled sources")
                .setContentText(detail)
                .setProgress(total.coerceAtLeast(1), completed.coerceIn(0, total), false)
                .setOngoing(completed < total)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(openPendingIntent)
                .setAutoCancel(false)
                .addAction(R.drawable.ic_close_24dp, "Cancel", applicationContext.workManager.createCancelPendingIntent(id))
                .build(),
        )
    }
    companion object {
        const val KEY_URI = "title_uri"
        const val KEY_TITLES_FILE = "title_file"
        const val KEY_AUTO_IMPORT = "auto_import"
        const val KEY_QUEUE_FOR_DOWNLOAD = "queue_for_download"
        const val KEY_TITLES_RESULT_FILE = "titles_result_file"
        const val KEY_IMPORT_WORK_ID = "import_work_id"
        const val KEY_RESULT_FILE = "result_file"
        const val KEY_COMPLETED = "completed"
        const val KEY_TOTAL = "total"
        const val KEY_PAUSED = "paused"
        const val KEY_FOUND = "found"
        const val KEY_FOUND_STRONG = "found_strong"
        const val KEY_FOUND_WEAK = "found_weak"
        const val KEY_ETA_SECONDS = "eta_seconds"
        const val KEY_SPEED_PRESET = "speed_preset"
        const val KEY_SOURCE_IDS = "source_ids"
        const val KEY_MATCH_THRESHOLD = "match_threshold"
        const val KEY_STRONG_ONLY = "strong_only"
        const val KEY_SESSION_ID = "session_id"
        const val KEY_FAILURE_REASON = "failure_reason"
        const val KEY_BACKGROUND_IMPORT_ACTIVE = "background_import_active"
        const val KEY_VISITED = "visited_titles"
            const val NOTIFICATION_ID = -1810
        const val ACTION_OPEN_BATCH_TITLE_SEARCH = "com.manus.komikku.OPEN_BATCH_TITLE_SEARCH"
        const val EXTRA_WORK_ID = "batch_title_search_work_id"
        private const val PREFS = "batch_title_search_controls"
        private const val PAUSED = "paused"
        private const val ACTIVE_JOB_ID = "active_job_id"
        private const val WORK_SESSION_PREFIX = "work_session:"
        private const val AUTO_IMPORT_JOB_PREFIX = "auto_import_job:"
        private const val AUTO_IMPORT_REQUESTED_PREFIX = "auto_import_requested:"
        private const val QUEUE_FOR_DOWNLOAD_PREFIX = "queue_for_download:"
        private const val MANUAL_RETRY_IMPORTS_PREFIX = "manual_retry_imports:"
        private const val FAILURE_EXPORT_WORK_PREFIX = "failure_export_work:"
        private const val RETRY_FAILURE_PREFIX = "retry_failure:"
        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        private fun sessionDirectory(context: Context) = File(context.filesDir, "batch-title-search-sessions").apply { mkdirs() }
        private fun manifestFile(context: Context, sessionId: String) = File(sessionDirectory(context), "$sessionId.session")
        private fun saveManifest(context: Context, manifest: TitleSearchSessionManifest) {
            val target = manifestFile(context, manifest.sessionId)
            val atomic = AtomicFile(target)
            val stream = atomic.startWrite()
            try {
                stream.write(manifest.serialize().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
                atomic.finishWrite(stream)
            } catch (error: Throwable) {
                atomic.failWrite(stream)
                throw error
            }
        }
        internal fun loadManifest(context: Context, sessionId: String): TitleSearchSessionManifest? = runCatching {
            val file = manifestFile(context, sessionId)
            if (!file.isFile) return@runCatching null
            TitleSearchSessionManifest.parse(file.readText())
        }.getOrNull()
        internal fun sessionInputTitles(context: Context, sessionId: String): List<String> = runCatching {
            val manifest = loadManifest(context, sessionId) ?: return@runCatching emptyList()
            val file = File(manifest.titleFilePath)
            if (!file.isFile) return@runCatching emptyList()
            file.readLines().map(::cleanTitle).map(String::trim).filter(String::isNotBlank).distinct()
        }.getOrDefault(emptyList())
        fun hasFailureExportDestination(context: Context, workId: String): Boolean =
            loadManifest(context, sessionForWork(context, workId) ?: workId)?.outputTreeUri != null
        fun savedFailureExportWorkId(context: Context, workId: String): String? {
            val session = sessionForWork(context, workId) ?: workId
            return prefs(context).getString(FAILURE_EXPORT_WORK_PREFIX + session, null)
        }
        fun enqueueFailureTitleExport(
            context: Context,
            sessionId: String,
            importResultsPath: String?,
            autoImport: Boolean = true,
        ): String? {
            val manifest = loadManifest(context, sessionId) ?: return null
            if (manifest.outputTreeUri.isNullOrBlank()) return null
            val workName = "batch_title_failure_export_$sessionId"
            val prior = runCatching { context.workManager.getWorkInfosForUniqueWork(workName).get().firstOrNull() }.getOrNull()
            if (prior != null) {
                prefs(context).edit().putString(FAILURE_EXPORT_WORK_PREFIX + sessionId, prior.id.toString()).apply()
                return prior.id.toString()
            }
            val exportInput = Data.Builder()
                .putString(KEY_SESSION_ID, sessionId)
                .putBoolean(BatchTitleFailureExportWorker.KEY_AUTO_IMPORT, autoImport)
                .apply { if (importResultsPath != null) putString(BatchTitleFailureExportWorker.KEY_IMPORT_RESULTS_FILE, importResultsPath) }
                .build()
            val request = OneTimeWorkRequestBuilder<BatchTitleFailureExportWorker>()
                .setInputData(exportInput)
                .addTag("batch_title_failure_export")
                .build()
            prefs(context).edit().putString(FAILURE_EXPORT_WORK_PREFIX + sessionId, request.id.toString()).apply()
            context.workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, request)
            return request.id.toString()
        }
        private fun sessionForWork(context: Context, workId: String?): String? {
            if (workId.isNullOrBlank()) return null
            return prefs(context).getString(WORK_SESSION_PREFIX + workId, null)
                ?: workId.takeIf { loadManifest(context, it) != null }
        }
        private fun pauseKey(sessionId: String?) = "$PAUSED:${sessionId ?: "legacy"}"
        fun isPaused(context: Context, workId: String? = null): Boolean {
            val sessionId = sessionForWork(context, workId) ?: workId
            return prefs(context).getBoolean(pauseKey(sessionId), false)
        }
        fun setPaused(context: Context, value: Boolean, workId: String? = null) {
            val sessionId = sessionForWork(context, workId) ?: workId ?: return
            prefs(context).edit().putBoolean(pauseKey(sessionId), value).apply()
            if (value && workId != null) runCatching { context.workManager.cancelWorkById(UUID.fromString(workId)) }
        }
        fun savedJobId(context: Context): String? = prefs(context).getString(ACTIVE_JOB_ID, null)
        internal fun savedManifestForWork(context: Context, workId: String): TitleSearchSessionManifest? =
            loadManifest(context, sessionForWork(context, workId) ?: workId)
        fun canResume(context: Context, workId: String): Boolean = prefs(context).getString(WORK_SESSION_PREFIX + workId, null) != null
        fun lastRetryFailure(context: Context, workId: String): String? {
            val sessionId = sessionForWork(context, workId) ?: workId
            return prefs(context).getString(RETRY_FAILURE_PREFIX + sessionId, null)
        }
        private fun saveRetryFailure(context: Context, workId: String, reason: String) {
            val sessionId = sessionForWork(context, workId) ?: workId
            prefs(context).edit().putString(RETRY_FAILURE_PREFIX + sessionId, reason).apply()
        }
        private fun clearRetryFailure(context: Context, workId: String) {
            val sessionId = sessionForWork(context, workId) ?: workId
            prefs(context).edit().remove(RETRY_FAILURE_PREFIX + sessionId).apply()
        }
        fun savedAutoImportWorkId(context: Context, titleSearchWorkId: String): String? {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            return prefs(context).getString(AUTO_IMPORT_JOB_PREFIX + session, null)
        }
        fun isAutoImportRequested(context: Context, titleSearchWorkId: String): Boolean {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            return prefs(context).getBoolean(AUTO_IMPORT_REQUESTED_PREFIX + session, false)
        }
        fun saveAutoImportRequested(context: Context, titleSearchWorkId: String, requested: Boolean) {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            prefs(context).edit().putBoolean(AUTO_IMPORT_REQUESTED_PREFIX + session, requested).apply()
        }
        fun isQueueForDownloadRequested(context: Context, titleSearchWorkId: String): Boolean {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            return loadManifest(context, session)?.queueForDownload == true ||
                prefs(context).getBoolean(QUEUE_FOR_DOWNLOAD_PREFIX + session, false)
        }
        fun saveQueueForDownloadRequested(context: Context, titleSearchWorkId: String, requested: Boolean) {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            prefs(context).edit().putBoolean(QUEUE_FOR_DOWNLOAD_PREFIX + session, requested).apply()
        }
        fun saveAutoImportWorkId(context: Context, titleSearchWorkId: String, importWorkId: String) {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            prefs(context).edit().putString(AUTO_IMPORT_JOB_PREFIX + session, importWorkId).apply()
        }
        fun savedManualRetryWorkIds(context: Context, titleSearchWorkId: String): List<String> {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            return prefs(context).getString(MANUAL_RETRY_IMPORTS_PREFIX + session, null)
                ?.lineSequence()?.filter(String::isNotBlank)?.toList().orEmpty()
        }
        fun saveManualRetryWorkId(context: Context, titleSearchWorkId: String, importWorkId: String) {
            val session = sessionForWork(context, titleSearchWorkId) ?: titleSearchWorkId
            val ids = (savedManualRetryWorkIds(context, titleSearchWorkId) + importWorkId).distinct()
            prefs(context).edit().putString(MANUAL_RETRY_IMPORTS_PREFIX + session, ids.joinToString("\n")).apply()
        }
        fun activeSavedJobId(context: Context): String? {
            val value = savedJobId(context) ?: return null
            val id = runCatching { UUID.fromString(value) }.getOrNull() ?: return null
            val info = runCatching { context.workManager.getWorkInfoById(id).get() }.getOrNull()
            val recoverable = prefs(context).getString(WORK_SESSION_PREFIX + value, null) != null
            if (info == null) {
                if (recoverable) return value
                clearSavedJob(context, value)
                return null
            }
            if (!info.state.isFinished) return value
            if (info.state != WorkInfo.State.SUCCEEDED) {
                if (recoverable) return value
                clearSavedJob(context, value)
                return null
            }
            clearSavedJob(context, value)
            return null
        }
        private fun saveJobId(context: Context, workId: String, sessionId: String) {
            prefs(context).edit()
                .putString(ACTIVE_JOB_ID, workId)
                .putString(WORK_SESSION_PREFIX + workId, sessionId)
                .apply()
        }
        internal fun clearSavedJob(context: Context, workId: String) {
            if (savedJobId(context) == workId) prefs(context).edit().remove(ACTIVE_JOB_ID).apply()
        }
        fun partialResultsPath(context: Context, workId: String): String {
            val sessionId = sessionForWork(context, workId) ?: workId
            return File(context.filesDir, "batch-title-search-$sessionId.result-rows").absolutePath
        }

        private fun sourceCheckpointFile(context: Context, sessionId: String, index: Int, sourceId: Long): File =
            File(context.filesDir, "batch-title-search-$sessionId.result-rows/${index.toString().padStart(8, '0')}.$sourceId.source-row")

        private fun sourceFailureFile(context: Context, sessionId: String, index: Int, sourceId: Long): File =
            File(context.filesDir, "batch-title-search-$sessionId.result-rows/${index.toString().padStart(8, '0')}.$sourceId.source-error")

        private fun sourceCheckpointFiles(context: Context, sessionId: String, index: Int): List<File> =
            File(context.filesDir, "batch-title-search-$sessionId.result-rows").listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("${index.toString().padStart(8, '0')}.") && it.name.endsWith(".source-row") }

        private fun readSourceCheckpoint(file: File, title: String, sourceId: Long): List<TitleSearchCandidate>? = runCatching {
            if (!file.isFile) return@runCatching null
            val lines = AtomicFile(file).openRead().bufferedReader().use { it.readLines() }
            if (!TitleSearchSourceCheckpoint.isComplete(lines, title, sourceId)) return@runCatching null
            lines.drop(1).mapNotNull(::decode)
        }.getOrNull()

        private fun readSourceFailureAttempts(file: File, title: String, sourceId: Long): Int = runCatching {
            if (!file.isFile) return@runCatching 0
            val lines = AtomicFile(file).openRead().bufferedReader().use { it.readLines() }
            TitleSearchSourceCheckpoint.failureAttempts(lines, title, sourceId)
        }.getOrDefault(0)

        private fun writeSourceFailureAttempt(file: File, title: String, sourceId: Long, attempts: Int) {
            file.parentFile?.mkdirs()
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(TitleSearchSourceCheckpoint.failureMarker(title, sourceId, attempts).toByteArray(Charsets.UTF_8))
                stream.fd.sync()
                atomic.finishWrite(stream)
            } catch (error: Throwable) {
                atomic.failWrite(stream)
                throw error
            }
        }

        internal fun terminalSourceFailureTitles(context: Context, workId: String): Set<String> = runCatching {
            val sessionId = sessionForWork(context, workId) ?: return@runCatching emptySet()
            val manifest = loadManifest(context, sessionId) ?: return@runCatching emptySet()
            val titlesFile = File(manifest.titleFilePath)
            if (!titlesFile.isFile) return@runCatching emptySet()
            val titles = titlesFile.readLines().map(::cleanTitle).map(String::trim).filter(String::isNotBlank).distinct()
            val directory = File(context.filesDir, "batch-title-search-$sessionId.result-rows")
            val errorFilesByIndex = directory.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".source-error") }
                .groupBy { it.name.substringBefore('.').toIntOrNull() ?: -1 }
            titles.indices.mapNotNull { index ->
                val prefix = "${index.toString().padStart(8, '0')}."
                val hadTerminalError = errorFilesByIndex[index].orEmpty().any { file ->
                    if (!file.name.startsWith(prefix)) return@any false
                    val sourceId = file.name.removePrefix(prefix).substringBefore('.').toLongOrNull() ?: return@any false
                    if (readSourceCheckpoint(sourceCheckpointFile(context, sessionId, index, sourceId), titles[index], sourceId) != null) {
                        return@any false
                    }
                    TitleSearchSourceCheckpoint.isTerminalFailure(
                        readSourceFailureAttempts(file, titles[index], sourceId),
                    )
                }
                titles[index].trim().lowercase().takeIf { hadTerminalError }
            }.toSet()
        }.getOrDefault(emptySet())

        private fun writeSourceCheckpoint(file: File, title: String, sourceId: Long, candidates: List<TitleSearchCandidate>) {
            file.parentFile?.mkdirs()
            val payload = buildString {
                append(TitleSearchSourceCheckpoint.marker(title, sourceId))
                if (candidates.isNotEmpty()) {
                    append('\n')
                    append(candidates.joinToString("\n", transform = ::encode))
                }
            }.toByteArray(Charsets.UTF_8)
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(payload)
                stream.fd.sync()
                atomic.finishWrite(stream)
            } catch (error: Throwable) {
                atomic.failWrite(stream)
                throw error
            }
        }

        internal fun checkpointProgress(context: Context, workId: String): TitleSearchDurableProgress? = runCatching {
            val sessionId = sessionForWork(context, workId) ?: return@runCatching null
            val manifest = loadManifest(context, sessionId) ?: return@runCatching null
            val titlesFile = File(manifest.titleFilePath)
            if (!titlesFile.isFile) return@runCatching null
            val titles = titlesFile.readLines().map(::cleanTitle).map(String::trim).filter(String::isNotBlank).distinct()
            val rows = File(context.filesDir, "batch-title-search-$sessionId.result-rows")
            val completeFlags = titles.indices.map { index ->
                isCompletedCheckpoint(File(rows, "${index.toString().padStart(8, '0')}.row"), titles[index])
            }
            val visited = titles.indices.count { index ->
                completeFlags[index] || File(rows, "${index.toString().padStart(8, '0')}.visited").isFile ||
                    sourceCheckpointFiles(context, sessionId, index).any { file ->
                    val sourceId = file.name.substringAfter('.').substringBefore('.').toLongOrNull() ?: return@any false
                    readSourceCheckpoint(file, titles[index], sourceId) != null
                }
            }
            TitleSearchDurableProgress(completeFlags.count { it }, visited, titles.size)
        }.getOrNull()

        internal suspend fun enqueue(
            context: Context,
            uri: Uri,
            sourceIds: Set<Long>,
            speedPreset: TitleSearchSpeedPreset = TitleSearchSpeedPreset.FAST,
            autoImport: Boolean = false,
            outputTreeUri: Uri? = null,
            matchThreshold: Int = 0,
            strongOnly: Boolean = false,
            queueForDownload: Boolean = false,
        ): UUID = withContext(Dispatchers.IO) {
            val sessionId = UUID.randomUUID().toString()
            val titlesFile = File(context.filesDir, "batch-title-search-$sessionId.txt")
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Unable to read the selected title file.")
            input.use { source -> titlesFile.outputStream().use { output -> source.copyTo(output) } }
            val manifest = TitleSearchSessionManifest(
                sessionId = sessionId,
                titleFilePath = titlesFile.absolutePath,
                sourceIds = sourceIds,
                speedPresetName = speedPreset.name,
                autoImport = autoImport,
                uniqueWorkName = "batch_title_search_session_$sessionId",
                outputTreeUri = outputTreeUri?.toString(),
                matchThreshold = matchThreshold.coerceIn(0, 100),
                strongOnly = strongOnly,
                queueForDownload = queueForDownload,
            )
            saveManifest(context, manifest)
            enqueueManifest(context, manifest)
        }

        private suspend fun enqueueManifest(context: Context, manifest: TitleSearchSessionManifest): UUID {
            val workManager = context.workManager
            val active = runCatching {
                workManager.getWorkInfosForUniqueWork(manifest.uniqueWorkName).get().firstOrNull { !it.state.isFinished }
            }.getOrNull()
            if (active != null) {
                saveJobId(context, active.id.toString(), manifest.sessionId)
                if (manifest.autoImport) saveAutoImportRequested(context, manifest.sessionId, true)
                if (manifest.queueForDownload) saveQueueForDownloadRequested(context, manifest.sessionId, true)
                return active.id
            }
            val input = Data.Builder()
                .putString(KEY_TITLES_FILE, manifest.titleFilePath)
                .putString(KEY_SPEED_PRESET, manifest.speedPresetName)
                .putBoolean(KEY_AUTO_IMPORT, manifest.autoImport)
                .putString(KEY_SESSION_ID, manifest.sessionId)
                .putInt(KEY_MATCH_THRESHOLD, manifest.matchThreshold)
                .putBoolean(KEY_STRONG_ONLY, manifest.strongOnly)
                .putBoolean(KEY_QUEUE_FOR_DOWNLOAD, manifest.queueForDownload)
                .apply { manifest.sourceIds?.let { putLongArray(KEY_SOURCE_IDS, it.toLongArray()) } }
                .build()
            val request = OneTimeWorkRequestBuilder<BatchTitleSearchWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(input)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .addTag("batch_title_search")
                .build()
            prefs(context).edit().putBoolean(pauseKey(manifest.sessionId), false).apply()
            prefs(context).edit().putBoolean(AUTO_IMPORT_REQUESTED_PREFIX + manifest.sessionId, manifest.autoImport).apply()
            prefs(context).edit().putBoolean(QUEUE_FOR_DOWNLOAD_PREFIX + manifest.sessionId, manifest.queueForDownload).apply()
            saveJobId(context, request.id.toString(), manifest.sessionId)
            workManager.enqueueUniqueWork(manifest.uniqueWorkName, ExistingWorkPolicy.KEEP, request).result.get()
            val actual = runCatching {
                workManager.getWorkInfosForUniqueWork(manifest.uniqueWorkName).get().firstOrNull { !it.state.isFinished }
            }.getOrNull()
            val actualId = actual?.id ?: request.id
            saveJobId(context, actualId.toString(), manifest.sessionId)
            prefs(context).edit().remove("failure:${manifest.sessionId}").apply()
            return actualId
        }

        suspend fun resume(context: Context, previousWorkId: String): UUID? = withContext(Dispatchers.IO) {
            val sessionId = sessionForWork(context, previousWorkId) ?: return@withContext null
            val manifest = loadManifest(context, sessionId) ?: return@withContext null
            var active = runCatching {
                context.workManager.getWorkInfosForUniqueWork(manifest.uniqueWorkName).get().firstOrNull { !it.state.isFinished }
            }.getOrNull()
            if (active != null && !isPaused(context, sessionId)) {
                saveJobId(context, active.id.toString(), sessionId)
                return@withContext active.id
            }
            if (active != null) {
                context.workManager.cancelWorkById(active.id)
                for (attempt in 0 until 50) {
                    delay(100)
                    active = runCatching {
                        context.workManager.getWorkInfosForUniqueWork(manifest.uniqueWorkName).get().firstOrNull { !it.state.isFinished }
                    }.getOrNull()
                    if (active == null) break
                }
                active = runCatching {
                    context.workManager.getWorkInfosForUniqueWork(manifest.uniqueWorkName).get().firstOrNull { !it.state.isFinished }
                }.getOrNull()
                if (active != null && !isPaused(context, sessionId)) {
                    saveJobId(context, active.id.toString(), sessionId)
                    return@withContext active.id
                }
                if (active != null) return@withContext null
            }
            enqueueManifest(context, manifest)
        }

        fun enqueueTitles(context: Context, titles: List<String>, autoImport: Boolean = false, queueForDownload: Boolean = false): UUID {
            val sessionId = UUID.randomUUID().toString()
            val file = File(context.filesDir, "batch-title-search-$sessionId.txt")
            file.writeText(titles.joinToString("\n"))
            val manifest = TitleSearchSessionManifest(
                sessionId, file.absolutePath, null, TitleSearchSpeedPreset.FAST.name, autoImport,
                "batch_title_search_session_$sessionId",
                queueForDownload = queueForDownload,
            )
            saveManifest(context, manifest)
            val id = UUID.randomUUID()
            val request = OneTimeWorkRequestBuilder<BatchTitleSearchWorker>()
                .setId(id)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(
                    KEY_TITLES_FILE to file.absolutePath,
                    KEY_AUTO_IMPORT to autoImport,
                    KEY_QUEUE_FOR_DOWNLOAD to queueForDownload,
                    KEY_SPEED_PRESET to TitleSearchSpeedPreset.FAST.name,
                    KEY_SESSION_ID to sessionId,
                ))
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .addTag("batch_title_search")
                .build()
            prefs(context).edit()
                .putBoolean(pauseKey(sessionId), false)
                .putBoolean(AUTO_IMPORT_REQUESTED_PREFIX + sessionId, autoImport)
                .putBoolean(QUEUE_FOR_DOWNLOAD_PREFIX + sessionId, queueForDownload)
                .apply()
            saveJobId(context, id.toString(), sessionId)
            context.workManager.enqueueUniqueWork(manifest.uniqueWorkName, ExistingWorkPolicy.KEEP, request)
            return id
        }
        fun readInputTitles(context: Context, path: String?): List<String> = runCatching {
            val file = path?.let(::File) ?: return@runCatching emptyList()
            if (!file.isFile) return@runCatching emptyList()
            file.readLines().mapNotNull { line ->
                runCatching { String(Base64.decode(line, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()?.takeIf(String::isNotBlank)
            }
        }.getOrDefault(emptyList())

        fun readResults(context: Context, path: String?): List<TitleSearchCandidate> = runCatching {
            val result = path?.let(::File) ?: return@runCatching emptyList()
            val lines = if (result.isDirectory) {
                result.listFiles().orEmpty()
                    .filter { it.isFile && it.name.endsWith(".row") }
                    .sortedBy { it.name }
                    .flatMap { it.readLines() }
            } else if (result.isFile) {
                result.readLines()
            } else {
                emptyList()
            }
            TitleSearchCandidateDeduplicator.collapse(lines.mapNotNull(::decode).distinctBy { it.id })
        }.getOrDefault(emptyList())
        private fun candidateId(title: String, sourceId: Long, url: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("$title\u0000$sourceId\u0000$url".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun encode(value: TitleSearchCandidate): String = listOf(value.id, value.inputTitle, value.matchedTitle, value.sourceName, value.url, value.thumbnailUrl.orEmpty()).joinToString("\t") { Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) }
        private fun decode(line: String): TitleSearchCandidate? = runCatching { val v = line.split('\t').map { String(Base64.decode(it, Base64.DEFAULT)) }; TitleSearchCandidate(v[0], v[1], v[2], v[3], v[4], v.getOrNull(5)?.ifBlank { null }) }.getOrNull()
        private fun isCompletedCheckpoint(file: File, title: String): Boolean = runCatching {
            if (!file.isFile) return@runCatching false
            val lines = file.readLines()
            val decodedCandidates = lines.mapNotNull(::decode)
            TitleSearchCheckpoint.isComplete(lines, title, decodedCandidates)
        }.getOrDefault(false)
        private fun cleanTitle(value: String): String = value.replace(Regex("\\([^)]*\\)|\\[[^]]*\\]"), " ").replace(Regex("\\s+"), " ").trim()
        private fun absoluteUrl(source: Source, value: String): String {
            if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
            val baseUrl = (source as? HttpSource)?.baseUrl?.trimEnd('/') ?: return value
            return "$baseUrl/${value.trimStart('/')}"
        }
    }
}
