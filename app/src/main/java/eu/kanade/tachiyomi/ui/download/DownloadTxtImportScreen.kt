package eu.kanade.tachiyomi.ui.download

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.ui.LibraryCompanionStore
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import exh.source.ExhPreferences
import exh.ui.batchadd.BatchImportJob
import exh.ui.batchadd.BatchLinkParser
import exh.ui.batchadd.BatchTitleSearchScreen
import exh.ui.batchadd.TitleSearchSpeedPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.presentation.core.components.material.Button
import tachiyomi.presentation.core.components.material.Scaffold
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException

object DownloadTxtImportScreen : Screen() {
    @Suppress("unused")
    private fun readResolve(): Any = DownloadTxtImportScreen

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val exhPreferences = remember { Injekt.get<ExhPreferences>() }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }

        val linkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            scope.launch {
                busy = true
                message = null
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?: throw IOException("The selected file could not be opened.")
                        val links = BatchLinkParser.parse(text, exhPreferences.enableExhentai().get())
                        if (links.isEmpty()) throw IOException("No supported links were found. Use one source link per line.")
                        BatchImportJob.startDownloadImport(context.applicationContext, links)
                        links.size
                    }
                }
                busy = false
                result.onSuccess { count ->
                    navigator.pop()
                }.onFailure { error ->
                    message = error.message ?: "Could not read the selected link file."
                }
            }
        }

        val titlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            scope.launch {
                busy = true
                message = null
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val isEmpty = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { it.read() == -1 } ?: true
                    }.getOrDefault(true)
                }
                busy = false
                if (isEmpty) {
                    message = "The selected title file is empty or could not be read."
                    return@launch
                }
                val profile = LibraryCompanionStore.activeImportProfile(context)
                navigator.push(
                    BatchTitleSearchScreen(
                        inputUriString = uri.toString(),
                        speedPresetName = TitleSearchSpeedPreset.FAST.name,
                        autoImport = true,
                        profileSourceIds = profile?.sourceIds?.toSet()?.takeIf { it.isNotEmpty() },
                        matchThreshold = profile?.matchThreshold ?: 0,
                        strongOnly = profile?.strongOnly ?: false,
                        queueForDownload = true,
                    ),
                )
            }
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = "Queue books from TXT",
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .padding(paddingValues)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Choose a text file containing one source link per line or one book title per line. Links are resolved directly. Titles are searched across the selected sources and the best eligible match is added automatically.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    "Books already in your library are not refreshed; their saved chapters are queued. Books not in your library are added first, then their available chapters are queued. Chapters already downloaded or queued are skipped.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(4.dp))
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    onClick = { linkPicker.launch(arrayOf("text/plain", "text/csv", "text/*")) },
                ) {
                    Text(if (busy) "Reading file…" else "Import links from TXT")
                }
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    onClick = { titlePicker.launch(arrayOf("text/plain", "text/csv", "text/*")) },
                ) {
                    Text("Find titles and queue downloads")
                }
                message?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
