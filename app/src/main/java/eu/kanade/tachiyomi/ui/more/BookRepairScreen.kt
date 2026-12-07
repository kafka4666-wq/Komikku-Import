package eu.kanade.tachiyomi.ui.more

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.work.WorkInfo
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.UUID

class BookRepairScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
        val screenModel = rememberScreenModel { BookRepairScreenModel(context) }
        val state by screenModel.state.collectAsState()
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val canRetryFailedJob = state.workInfo?.state == WorkInfo.State.FAILED &&
            state.sessionId?.let {
                BookRepairJob.sessionState(context, it) in setOf(BookRepairJob.STATE_RUNNING, BookRepairJob.STATE_FAILED)
            } == true
        val jobLocked = state.repairing || state.paused || canRetryFailedJob

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Book Repair") },
                    navigationIcon = {
                        TextButton(onClick = navigator::pop) { Text("Back") }
                    },
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Scan the saved library for missing cover URLs or clearly incomplete book data. Books with both a cover URL and populated data are left alone. The scan does not contact any source.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Repair fetches details and the cover from each book’s original source only. It does not fetch chapters or change reading progress, favorites, or categories. Sources must be installed and online.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!notificationsEnabled) {
                    Text(
                        "Notifications are disabled for Komikku. Enable them in Android settings to see repair progress and notification controls; progress remains visible here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = screenModel::scan,
                        enabled = !state.scanning && !jobLocked,
                    ) {
                        Text(if (state.scanning) "Scanning…" else if (state.scanned) "Scan again" else "Scan library")
                    }
                    if (state.entries.isNotEmpty()) {
                        OutlinedButton(
                            onClick = screenModel::repair,
                            enabled = !state.scanning && !jobLocked && state.selectedIds.isNotEmpty(),
                        ) {
                            Text("Repair ${state.selectedIds.size} selected")
                        }
                    }
                }
                if (state.scanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("Checking saved book data…", style = MaterialTheme.typography.bodySmall)
                }
                state.sessionId?.let { sessionId ->
                    val workInfo = state.workInfo
                    val progress = workInfo?.let(::progressData) ?: androidx.work.Data.Builder().build()
                    val total = progress.int("total", state.total)
                    val completed = progress.int("completed", state.completed)
                    val repaired = progress.int("repaired", state.repaired)
                    val failed = progress.int("failed", state.failed)
                    val lastError = progress.string("last_error").ifBlank { state.lastError }
                    val status = when {
                        state.paused -> "Paused · safe to leave this screen"
                        workInfo?.state == WorkInfo.State.RUNNING -> "Running in the background"
                        workInfo?.state == WorkInfo.State.ENQUEUED || workInfo?.state == WorkInfo.State.BLOCKED -> "Waiting for an internet connection / worker slot"
                        workInfo?.state == WorkInfo.State.SUCCEEDED -> "Finished"
                        workInfo?.state == WorkInfo.State.FAILED -> "Stopped after a worker error"
                        workInfo?.state == WorkInfo.State.CANCELLED && BookRepairJob.sessionState(context, sessionId) == BookRepairJob.STATE_CANCELLED -> "Cancelled"
                        state.repairing -> "Starting background repair…"
                        else -> "Repair session saved"
                    }
                    Text("$status · $completed / $total · $repaired repaired · $failed failed", style = MaterialTheme.typography.bodyMedium)
                    if (total > 0 && (state.repairing || state.paused || workInfo?.state == WorkInfo.State.SUCCEEDED || canRetryFailedJob)) {
                        LinearProgressIndicator(
                            progress = { (completed.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (workInfo?.state == WorkInfo.State.RUNNING && progress.string("current_title").isNotBlank()) {
                        Text("Now repairing: ${progress.string("current_title")}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (lastError.isNotBlank() && failed > 0) {
                        Text("Latest failure: $lastError", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            state.paused -> Button(onClick = { screenModel.resume(sessionId) }) { Text("Resume") }
                            state.repairing -> Button(onClick = { screenModel.pause(sessionId) }) { Text("Pause") }
                            canRetryFailedJob -> Button(onClick = { screenModel.resume(sessionId) }) { Text("Resume remaining") }
                        }
                        if (state.repairing || state.paused || canRetryFailedJob) {
                            OutlinedButton(onClick = { screenModel.cancel(sessionId) }) { Text("Cancel") }
                        }
                    }
                }
                state.message?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                if (state.scanned && state.entries.isEmpty() && !state.scanning) {
                    Text(
                        "No missing-cover or incomplete-data books were found. No healthy books were refreshed.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (state.entries.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "${state.entries.size} found · ${state.selectedIds.size} selected",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = screenModel::selectAll, enabled = !jobLocked) { Text("Select all") }
                        TextButton(onClick = screenModel::clearSelection, enabled = !jobLocked) { Text("Clear") }
                    }
                    Text(
                        "From ${state.libraryCount} library books checked. Tap a book or its checkbox to select it; only selected books will be repaired.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(state.entries, key = { it.manga.id }) { entry ->
                            val selected = entry.manga.id in state.selectedIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selected,
                                        enabled = !jobLocked,
                                        role = Role.Checkbox,
                                        onClick = { screenModel.toggleSelection(entry.manga.id) },
                                    )
                                    .padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = selected,
                                    onCheckedChange = null,
                                    enabled = !jobLocked,
                                )
                                Column(
                                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        entry.manga.title.ifBlank { "(Untitled book)" },
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                    )
                                    Text(
                                        "${entry.sourceName} · ${entry.reason}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    entry.result?.let { result ->
                                        Text(
                                            when (result) {
                                                RepairResult.Success -> "Repaired"
                                                is RepairResult.Failure -> "Could not repair: ${result.message}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = when (result) {
                                                RepairResult.Success -> MaterialTheme.colorScheme.primary
                                                is RepairResult.Failure -> MaterialTheme.colorScheme.error
                                            },
                                            maxLines = 2,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun progressData(workInfo: WorkInfo): androidx.work.Data =
    if (workInfo.state == WorkInfo.State.SUCCEEDED) workInfo.outputData else workInfo.progress

private fun androidx.work.Data.int(key: String, fallback: Int): Int = getInt(key, fallback)
private fun androidx.work.Data.string(key: String): String = getString(key).orEmpty()

private data class RepairEntry(
    val manga: Manga,
    val sourceName: String,
    val reason: String,
    val result: RepairResult? = null,
)

private sealed interface RepairResult {
    data object Success : RepairResult
    data class Failure(val message: String) : RepairResult
}

private data class BookRepairState(
    val scanning: Boolean = false,
    val repairing: Boolean = false,
    val paused: Boolean = false,
    val scanned: Boolean = false,
    val libraryCount: Int = 0,
    val entries: List<RepairEntry> = emptyList(),
    val selectedIds: Set<Long> = emptySet(),
    val completed: Int = 0,
    val repaired: Int = 0,
    val failed: Int = 0,
    val total: Int = 0,
    val lastError: String = "",
    val sessionId: String? = null,
    val workId: String? = null,
    val workInfo: WorkInfo? = null,
    val message: String? = null,
)

internal object BookRepairRules {
    fun hasSourceDetails(manga: Manga): Boolean =
        !manga.author.isNullOrBlank() ||
            !manga.artist.isNullOrBlank() ||
            !manga.description.isNullOrBlank() ||
            !manga.genre.isNullOrEmpty()

    fun needsRepair(
        hasCoverUrl: Boolean,
        title: String,
        url: String,
        initialized: Boolean,
        hasSourceDetails: Boolean,
    ): Boolean =
        !hasCoverUrl || title.isBlank() || url.isBlank() || (!initialized && !hasSourceDetails)

    fun issue(
        hasCoverUrl: Boolean,
        title: String,
        url: String,
        initialized: Boolean,
        hasSourceDetails: Boolean,
    ): String = buildList {
        if (!hasCoverUrl) add("missing cover")
        if (title.isBlank() || url.isBlank() || (!initialized && !hasSourceDetails)) add("incomplete data")
    }.joinToString(" + ")

    fun refreshFailure(manga: Manga): String? = refreshFailure(
        hasCoverUrl = !manga.thumbnailUrl.isNullOrBlank(),
        title = manga.title,
        url = manga.url,
        initialized = manga.initialized,
        hasSourceDetails = hasSourceDetails(manga),
    )

    fun refreshFailure(
        hasCoverUrl: Boolean,
        title: String,
        url: String,
        initialized: Boolean,
        hasSourceDetails: Boolean,
    ): String? {
        val remainingFields = buildList {
            if (!hasCoverUrl) add("cover art")
            if (title.isBlank()) add("title (title updates may be disabled for favorites)")
            if (url.isBlank()) add("source URL")
            if (!initialized && !hasSourceDetails) add("source metadata")
        }
        return remainingFields.takeIf { it.isNotEmpty() }
            ?.joinToString(prefix = "Source refresh left missing: ")
    }
}

private class BookRepairScreenModel(
    private val context: Context,
    private val repository: MangaRepository = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
) : ScreenModel {
    private val mutableState = MutableStateFlow(BookRepairState())
    val state = mutableState.asStateFlow()
    private var workObserver: Job? = null

    init {
        val sessionId = BookRepairJob.savedSessionId(context)
        val workId = BookRepairJob.savedWorkId(context)
        if (sessionId != null) {
            val savedProgress = BookRepairJob.readProgress(context, sessionId)
            val sessionState = BookRepairJob.sessionState(context, sessionId)
            mutableState.value = mutableState.value.copy(
                sessionId = sessionId,
                workId = workId,
                paused = sessionState == BookRepairJob.STATE_PAUSED,
                repairing = sessionState == BookRepairJob.STATE_RUNNING,
                completed = savedProgress.completed,
                repaired = savedProgress.repaired,
                failed = savedProgress.failed,
                total = savedProgress.total,
                lastError = savedProgress.lastError,
            )
            workId?.let { observeWork(sessionId, it) }
        }
        screenModelScope.launch {
            BookRepairJob.referenceUpdates.collectLatest { reference ->
                val current = mutableState.value
                val newWorkId = reference.workId.toString()
                if (current.sessionId == reference.sessionId && current.workId != newWorkId) {
                    mutableState.value = current.copy(workId = newWorkId, repairing = true, paused = false)
                    observeWork(reference.sessionId, newWorkId)
                }
            }
        }
    }

    fun scan() {
        val current = mutableState.value
        if (current.scanning || current.repairing || current.paused) return
        mutableState.value = current.copy(scanning = true, scanned = false, entries = emptyList(), selectedIds = emptySet(), message = "Scanning saved metadata only…")
        screenModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val books = repository.getFavorites()
                    val entries = books.mapNotNull { manga ->
                        val hasSourceDetails = BookRepairRules.hasSourceDetails(manga)
                        val hasCover = !manga.thumbnailUrl.isNullOrBlank()
                        if (!BookRepairRules.needsRepair(hasCover, manga.title, manga.url, manga.initialized, hasSourceDetails)) {
                            null
                        } else {
                            RepairEntry(
                                manga = manga,
                                sourceName = runCatching { sourceManager.getOrStub(manga.source).name }
                                    .getOrDefault("Unknown source"),
                                reason = BookRepairRules.issue(hasCover, manga.title, manga.url, manga.initialized, hasSourceDetails),
                            )
                        }
                    }.sortedWith(compareBy<RepairEntry> { if (it.reason.contains("missing cover")) 0 else 1 }.thenBy { it.manga.title.lowercase() })
                    books.size to entries
                }
            }.onSuccess { (bookCount, entries) ->
                val currentState = mutableState.value
                val outcomes = currentState.sessionId?.let { BookRepairJob.readOutcomes(context, it) }.orEmpty()
                val updatedEntries = entries.map { entry ->
                    val outcome = outcomes[entry.manga.id]
                    when {
                        outcome == null -> entry
                        outcome.succeeded -> entry.copy(result = RepairResult.Success)
                        else -> entry.copy(result = RepairResult.Failure(outcome.message))
                    }
                }
                val failedIds = updatedEntries.filter { it.result is RepairResult.Failure }.mapTo(mutableSetOf()) { it.manga.id }
                mutableState.value = currentState.copy(
                    scanning = false,
                    scanned = true,
                    libraryCount = bookCount,
                    entries = updatedEntries,
                    selectedIds = failedIds,
                    message = if (entries.isEmpty()) {
                        "Scan complete: all saved books have a cover URL and enough local data."
                    } else {
                        "Scan complete. Select the books you want refreshed; only selected books will be repaired."
                    },
                )
            }.onFailure { error ->
                mutableState.value = mutableState.value.copy(
                    scanning = false,
                    scanned = true,
                    message = "Library scan failed: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    fun toggleSelection(mangaId: Long) {
        val current = mutableState.value
        if (current.scanning || current.repairing || current.paused) return
        val selectedIds = if (mangaId in current.selectedIds) current.selectedIds - mangaId else current.selectedIds + mangaId
        mutableState.value = current.copy(selectedIds = selectedIds)
    }

    fun selectAll() {
        val current = mutableState.value
        if (current.scanning || current.repairing || current.paused) return
        mutableState.value = current.copy(selectedIds = current.entries.mapTo(mutableSetOf()) { it.manga.id })
    }

    fun clearSelection() {
        val current = mutableState.value
        if (current.scanning || current.repairing || current.paused) return
        mutableState.value = current.copy(selectedIds = emptySet())
    }

    fun repair() {
        val current = mutableState.value
        val selectedIds = current.selectedIds.toList()
        if (selectedIds.isEmpty() || current.scanning || current.repairing || current.paused) return
        mutableState.value = current.copy(
            repairing = true,
            paused = false,
            completed = 0,
            repaired = 0,
            failed = 0,
            total = selectedIds.size,
            lastError = "",
            sessionId = null,
            workId = null,
            workInfo = null,
            message = "Starting foreground repair for selected books…",
        )
        screenModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { BookRepairJob.start(context, selectedIds) } }
                .onSuccess { reference ->
                    mutableState.value = mutableState.value.copy(
                        sessionId = reference.sessionId,
                        workId = reference.workId.toString(),
                        repairing = true,
                        paused = false,
                        total = selectedIds.size,
                        completed = 0,
                        repaired = 0,
                        failed = 0,
                        lastError = "",
                        message = "Repair is running as a foreground background job. You can leave this screen.",
                    )
                    observeWork(reference.sessionId, reference.workId.toString())
                }
                .onFailure { error ->
                    mutableState.value = mutableState.value.copy(
                        repairing = false,
                        message = "Could not start Book Repair: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
        }
    }

    fun pause(sessionId: String) {
        BookRepairJob.pause(context, sessionId)
        mutableState.value = mutableState.value.copy(repairing = false, paused = true, message = "Repair paused. Progress is saved; resume when ready.")
    }

    fun resume(sessionId: String) {
        screenModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { BookRepairJob.resume(context, sessionId) } }
                .onSuccess { reference ->
                    if (reference == null) {
                        mutableState.value = mutableState.value.copy(message = "This repair session can no longer be resumed. Start a new repair for the remaining books.")
                    } else {
                        mutableState.value = mutableState.value.copy(
                            sessionId = reference.sessionId,
                            workId = reference.workId.toString(),
                            repairing = true,
                            paused = false,
                            message = "Resuming from the saved per-book checkpoint…",
                        )
                        observeWork(reference.sessionId, reference.workId.toString())
                    }
                }
                .onFailure { error ->
                    mutableState.value = mutableState.value.copy(message = "Could not resume Book Repair: ${error.message ?: error.javaClass.simpleName}")
                }
        }
    }

    fun cancel(sessionId: String) {
        BookRepairJob.cancel(context, sessionId)
        mutableState.value = mutableState.value.copy(repairing = false, paused = false, message = "Repair cancelled. Completed results are kept; unfinished books were not refreshed.")
    }

    private fun observeWork(sessionId: String, workId: String) {
        val uuid = runCatching { UUID.fromString(workId) }.getOrNull() ?: return
        workObserver?.cancel()
        workObserver = screenModelScope.launch {
            context.workManager.getWorkInfoByIdFlow(uuid).collectLatest { info ->
                if (info == null) return@collectLatest
                val progress = if (info.state == WorkInfo.State.SUCCEEDED) info.outputData else info.progress
                val persistent = BookRepairJob.readProgress(context, sessionId)
                val savedState = BookRepairJob.sessionState(context, sessionId)
                val paused = savedState == BookRepairJob.STATE_PAUSED
                val active = savedState == BookRepairJob.STATE_RUNNING &&
                    (info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.BLOCKED)
                var current = mutableState.value.copy(
                    sessionId = sessionId,
                    workId = workId,
                    workInfo = info,
                    repairing = active && !paused,
                    paused = paused,
                    completed = progress.getInt("completed", persistent.completed),
                    repaired = progress.getInt("repaired", persistent.repaired),
                    failed = progress.getInt("failed", persistent.failed),
                    total = progress.getInt("total", persistent.total),
                    lastError = progress.getString("last_error")?.takeIf(String::isNotBlank) ?: persistent.lastError,
                )
                if (info.state == WorkInfo.State.SUCCEEDED || info.state == WorkInfo.State.FAILED || info.state == WorkInfo.State.CANCELLED) {
                    val outcomes = BookRepairJob.readOutcomes(context, sessionId)
                    if (current.entries.isNotEmpty()) {
                        val entries = current.entries.map { entry ->
                            when (val result = outcomes[entry.manga.id]) {
                                null -> entry
                                else -> entry.copy(result = if (result.succeeded) RepairResult.Success else RepairResult.Failure(result.message))
                            }
                        }
                        val failedIds = entries.filter { it.result is RepairResult.Failure }.mapTo(mutableSetOf()) { it.manga.id }
                        current = current.copy(entries = entries, selectedIds = failedIds)
                    }
                    if (info.state == WorkInfo.State.SUCCEEDED) {
                        current = current.copy(message = "Repair finished: ${current.repaired} refreshed, ${current.failed} failed. Failed books remain selected for retry.")
                    }
                }
                mutableState.value = current
            }
        }
    }
}
