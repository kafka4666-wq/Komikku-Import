package eu.kanade.tachiyomi.ui.more

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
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
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.util.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import mihon.domain.source.interactor.UpdateMangaFromRemote
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

class BookRepairScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { BookRepairScreenModel() }
        val state by screenModel.state.collectAsState()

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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = screenModel::scan,
                        enabled = !state.scanning && !state.repairing,
                    ) {
                        Text(if (state.scanning) "Scanning…" else if (state.scanned) "Scan again" else "Scan library")
                    }
                    if (state.entries.isNotEmpty()) {
                        OutlinedButton(
                            onClick = screenModel::repair,
                            enabled = !state.scanning && !state.repairing && state.selectedIds.isNotEmpty(),
                        ) {
                            Text(if (state.repairing) "Repairing…" else "Repair ${state.selectedIds.size} selected")
                        }
                    }
                }
                if (state.scanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text("Checking saved book data…", style = MaterialTheme.typography.bodySmall)
                }
                if (state.repairing) {
                    val progress = if (state.selectedIds.isEmpty()) 0f else state.completed.toFloat() / state.selectedIds.size
                    LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "Refreshing ${state.completed} / ${state.selectedIds.size} · ${state.repaired} repaired · ${state.failed} failed",
                        style = MaterialTheme.typography.bodySmall,
                    )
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
                        TextButton(onClick = screenModel::selectAll, enabled = !state.repairing) { Text("Select all") }
                        TextButton(onClick = screenModel::clearSelection, enabled = !state.repairing) { Text("Clear") }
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
                                        enabled = !state.repairing,
                                        role = Role.Checkbox,
                                        onClick = { screenModel.toggleSelection(entry.manga.id) },
                                    )
                                    .padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = selected,
                                    onCheckedChange = null,
                                    enabled = !state.repairing,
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
    val scanned: Boolean = false,
    val libraryCount: Int = 0,
    val entries: List<RepairEntry> = emptyList(),
    val selectedIds: Set<Long> = emptySet(),
    val completed: Int = 0,
    val repaired: Int = 0,
    val failed: Int = 0,
    val message: String? = null,
)

internal object BookRepairRules {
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
}

private class BookRepairScreenModel(
    private val repository: MangaRepository = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
    private val updateMangaFromRemote: UpdateMangaFromRemote = Injekt.get(),
) : ScreenModel {
    private val mutableState = MutableStateFlow(BookRepairState())
    val state = mutableState.asStateFlow()

    fun scan() {
        if (mutableState.value.scanning || mutableState.value.repairing) return
        mutableState.value = BookRepairState(scanning = true, message = "Scanning saved metadata only…")
        screenModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val books = repository.getFavorites()
                    val entries = books.mapNotNull { manga ->
                        val hasSourceDetails = !manga.author.isNullOrBlank() ||
                            !manga.artist.isNullOrBlank() ||
                            !manga.description.isNullOrBlank() ||
                            !manga.genre.isNullOrEmpty()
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
                mutableState.value = BookRepairState(
                    scanned = true,
                    libraryCount = bookCount,
                    entries = entries,
                    message = if (entries.isEmpty()) {
                        "Scan complete: all saved books have a cover URL and enough local data."
                    } else {
                        "Scan complete. Select the books you want refreshed; only selected books will be repaired."
                    },
                )
            }.onFailure { error ->
                mutableState.value = BookRepairState(
                    scanned = true,
                    message = "Library scan failed: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    fun toggleSelection(mangaId: Long) {
        val current = mutableState.value
        if (current.scanning || current.repairing) return
        val selectedIds = if (mangaId in current.selectedIds) {
            current.selectedIds - mangaId
        } else {
            current.selectedIds + mangaId
        }
        mutableState.value = current.copy(selectedIds = selectedIds)
    }

    fun selectAll() {
        val current = mutableState.value
        if (current.scanning || current.repairing) return
        mutableState.value = current.copy(selectedIds = current.entries.mapTo(mutableSetOf()) { it.manga.id })
    }

    fun clearSelection() {
        val current = mutableState.value
        if (current.scanning || current.repairing) return
        mutableState.value = current.copy(selectedIds = emptySet())
    }

    fun repair() {
        val currentState = mutableState.value
        val selectedIds = currentState.selectedIds
        val entries = currentState.entries.filter { it.manga.id in selectedIds }
        if (entries.isEmpty() || currentState.scanning || currentState.repairing) return
        mutableState.value = mutableState.value.copy(
            repairing = true,
            completed = 0,
            repaired = 0,
            failed = 0,
            message = "Refreshing only selected books from their original sources…",
        )
        screenModelScope.launch {
            val results = arrayOfNulls<RepairResult>(entries.size)
            val sourceLimits = ConcurrentHashMap<Long, Semaphore>()
            var completed = 0
            var repaired = 0
            var failed = 0
            val globalLimit = Semaphore(4)

            entries.indices.toList().chunked(32).forEach { batch ->
                coroutineScope {
                    batch.map { index ->
                        async(Dispatchers.IO) {
                            val entry = entries[index]
                            val sourceLimit = sourceLimits.computeIfAbsent(entry.manga.source) { Semaphore(2) }
                            val outcome = try {
                                globalLimit.withPermit {
                                    sourceLimit.withPermit {
                                        val updatedManga = updateMangaFromRemote(
                                            manga = entry.manga,
                                            fetchDetails = true,
                                            fetchChapters = false,
                                            manualFetch = true,
                                        ).getOrThrow().manga
                                        when {
                                            entry.manga.url.isBlank() -> RepairResult.Failure("book has no source URL")
                                            entry.reason.contains("missing cover") && updatedManga.thumbnailUrl.isNullOrBlank() ->
                                                RepairResult.Failure("source did not return a cover")
                                            entry.manga.title.isBlank() && updatedManga.title.isBlank() ->
                                                RepairResult.Failure("source did not return a title")
                                            else -> RepairResult.Success
                                        }
                                    }
                                }
                            } catch (error: kotlinx.coroutines.CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                RepairResult.Failure((error.message ?: error.javaClass.simpleName).take(120))
                            }
                            results[index] = outcome
                            outcome
                        }
                    }.awaitAll()
                }
                val batchResults = batch.mapNotNull { results[it] }
                completed += batchResults.size
                repaired += batchResults.count { it == RepairResult.Success }
                failed += batchResults.count { it is RepairResult.Failure }
                mutableState.value = mutableState.value.copy(
                    completed = completed,
                    repaired = repaired,
                    failed = failed,
                )
            }

            val resultsById = entries.mapIndexedNotNull { index, entry ->
                results[index]?.let { entry.manga.id to it }
            }.toMap()
            val updatedEntries = mutableState.value.entries.map { entry ->
                resultsById[entry.manga.id]?.let { result -> entry.copy(result = result) } ?: entry
            }
            val failedIds = resultsById.filterValues { it is RepairResult.Failure }.keys
            mutableState.value = mutableState.value.copy(
                repairing = false,
                entries = updatedEntries,
                selectedIds = failedIds,
                completed = entries.size,
                repaired = repaired,
                failed = failed,
                message = "Repair finished: $repaired refreshed, $failed failed. Failed books remain selected for retry; chapters and reading progress were not changed.",
            )
        }
    }
}
