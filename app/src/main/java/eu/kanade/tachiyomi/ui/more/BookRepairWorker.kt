package eu.kanade.tachiyomi.ui.more

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import exh.log.xLogE
import mihon.domain.source.interactor.UpdateMangaFromRemote
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Runs selected Book Repair items independently of the screen/activity lifecycle. */
class BookRepairWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    private val getManga: GetManga = Injekt.get()
    private val sourceManager: SourceManager = Injekt.get()
    private val updateMangaFromRemote: UpdateMangaFromRemote = Injekt.get()

    override suspend fun doWork(): Result {
        val sessionId = inputData.getString(BookRepairJob.KEY_SESSION_ID) ?: return Result.failure()
        fun invalidSession(): Result {
            BookRepairJob.markState(applicationContext, sessionId, BookRepairJob.STATE_FAILED)
            return Result.failure()
        }
        val idsFile = inputData.getString(BookRepairJob.KEY_IDS_FILE)?.let(::File) ?: return invalidSession()
        if (!idsFile.isFile) return invalidSession()
        val ids = runCatching { idsFile.readLines().mapNotNull(String::toLongOrNull).distinct() }
            .getOrElse { return invalidSession() }
        if (ids.isEmpty()) return invalidSession()

        val outcomesFile = BookRepairJob.outcomesFile(applicationContext, sessionId)
        outcomesFile.parentFile?.mkdirs()
        val priorOutcomes = BookRepairCheckpoint.readOutcomes(outcomesFile)
        val completed = AtomicInteger(priorOutcomes.size)
        val repaired = AtomicInteger(priorOutcomes.values.count { it.succeeded })
        val failed = AtomicInteger(priorOutcomes.values.count { !it.succeeded })
        val currentTitle = AtomicReference("")
        val sourceLimits = ConcurrentHashMap<Long, Semaphore>()
        val globalLimit = Semaphore(MAX_PARALLEL_REPAIRS)
        val outcomeLock = Mutex()
        val progressLock = Mutex()
        val processedIds = priorOutcomes.keys.toMutableSet()
        var lastError: String? = priorOutcomes.values.lastOrNull { !it.succeeded }?.message

        if (!setForegroundSafely()) return Result.retry()
        BookRepairJob.saveProgress(applicationContext, sessionId, ids.size, completed.get(), repaired.get(), failed.get(), currentTitle.get(), lastError)

        suspend fun publishProgress() = progressLock.withLock {
            val paused = BookRepairJob.sessionState(applicationContext, sessionId) == BookRepairJob.STATE_PAUSED
            val progress = workDataOf(
                KEY_TOTAL to ids.size,
                KEY_COMPLETED to completed.get(),
                KEY_REPAIRED to repaired.get(),
                KEY_FAILED to failed.get(),
                KEY_CURRENT_TITLE to currentTitle.get(),
                KEY_PAUSED to paused,
                KEY_LAST_ERROR to (lastError ?: ""),
            )
            setProgress(progress)
            applicationContext.notify(
                BookRepairJob.NOTIFICATION_ID,
                BookRepairJob.progressNotification(
                    applicationContext,
                    sessionId,
                    ids.size,
                    completed.get(),
                    repaired.get(),
                    failed.get(),
                    currentTitle.get(),
                    paused,
                ),
            )
        }

        return try {
            publishProgress()
            coroutineScope {
                BookRepairCheckpoint.pendingIds(ids, priorOutcomes).chunked(32).forEach { batch ->
                    batch.map { mangaId ->
                        async(Dispatchers.IO) {
                            BookRepairJob.awaitNotPaused(applicationContext, sessionId, this@BookRepairWorker)
                            val manga = getManga.await(mangaId)
                            val outcome = try {
                                when {
                                    manga == null -> BookRepairOutcome(false, "Book is no longer in the library")
                                    manga.url.isBlank() -> BookRepairOutcome(false, "Book has no source URL")
                                    sourceManager.get(manga.source) == null -> BookRepairOutcome(false, "Original source is not installed or available (source ID ${manga.source})")
                                    else -> repairOne(manga, sourceLimits, globalLimit, sessionId)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                BookRepairOutcome(false, (error.message ?: error.javaClass.simpleName).take(MAX_ERROR_LENGTH))
                            }

                            outcomeLock.withLock {
                                if (processedIds.add(mangaId)) {
                                    BookRepairCheckpoint.append(outcomesFile, mangaId, outcome)
                                    completed.incrementAndGet()
                                    if (outcome.succeeded) repaired.incrementAndGet() else {
                                        failed.incrementAndGet()
                                        lastError = outcome.message
                                    }
                                    currentTitle.set(manga?.title.orEmpty())
                                    BookRepairJob.saveProgress(
                                        applicationContext,
                                        sessionId,
                                        ids.size,
                                        completed.get(),
                                        repaired.get(),
                                        failed.get(),
                                        currentTitle.get(),
                                        lastError,
                                    )
                                    publishProgress()
                                }
                            }
                        }
                    }.awaitAll()
                }
            }

            BookRepairJob.markState(applicationContext, sessionId, BookRepairJob.STATE_SUCCEEDED)
            BookRepairJob.showComplete(applicationContext, sessionId, completed.get(), ids.size, repaired.get(), failed.get())
            Result.success(
                workDataOf(
                    KEY_TOTAL to ids.size,
                    KEY_COMPLETED to completed.get(),
                    KEY_REPAIRED to repaired.get(),
                    KEY_FAILED to failed.get(),
                    KEY_PAUSED to false,
                    KEY_LAST_ERROR to (lastError ?: ""),
                ),
            )
        } catch (cancelled: CancellationException) {
            if (BookRepairJob.sessionState(applicationContext, sessionId) == BookRepairJob.STATE_PAUSED) {
                BookRepairJob.showPausedNotification(applicationContext, sessionId)
            }
            throw cancelled
        } catch (error: Throwable) {
            xLogE("Book Repair worker failed", error)
            Result.retry()
        }
    }

    private suspend fun repairOne(
        manga: Manga,
        sourceLimits: ConcurrentHashMap<Long, Semaphore>,
        globalLimit: Semaphore,
        sessionId: String,
    ): BookRepairOutcome {
        val sourceLimit = sourceLimits.computeIfAbsent(manga.source) { Semaphore(MAX_PARALLEL_PER_SOURCE) }
        return globalLimit.withPermit {
            BookRepairJob.awaitNotPaused(applicationContext, sessionId, this)
            sourceLimit.withPermit {
                var outcome = BookRepairOutcome(false, "Source refresh failed")
                repeat(MAX_SOURCE_ATTEMPTS) { attempt ->
                    BookRepairJob.awaitNotPaused(applicationContext, sessionId, this@BookRepairWorker)
                    outcome = try {
                        val updatedManga = updateMangaFromRemote(
                            manga = manga,
                            fetchDetails = true,
                            fetchChapters = false,
                            // manualFetch=true can trigger chapter downloads for merged sources.
                            manualFetch = false,
                        ).getOrThrow().manga
                        val remainingIssue = BookRepairRules.refreshFailure(updatedManga)
                        if (remainingIssue == null) {
                            BookRepairOutcome(true, "Repaired")
                        } else {
                            BookRepairOutcome(false, remainingIssue)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        BookRepairOutcome(false, (error.message ?: error.cause?.message ?: error.javaClass.simpleName).take(MAX_ERROR_LENGTH))
                    }
                    if (outcome.succeeded || attempt == MAX_SOURCE_ATTEMPTS - 1 || !isTransientFailure(outcome.message)) return@withPermit outcome
                    val delayMs = if (isRateLimit(outcome.message)) RATE_LIMIT_RETRY_DELAY_MS else RETRY_DELAY_MS * (attempt + 1)
                    delay(delayMs)
                }
                outcome
            }
        }
    }

    private fun isTransientFailure(message: String): Boolean = message.lowercase().let { detail ->
        listOf(
            "429", "too many request", "rate limit", "rate-limit", "timeout", "timed out",
            "connection", "connect", "network", "socket", "reset", "refused", "unreachable",
            "unavailable", "eof", "broken pipe", "5xx", "500", "502", "503", "504", "ssl",
        ).any(detail::contains)
    }

    private fun isRateLimit(message: String): Boolean = message.lowercase().let {
        "429" in it || "too many request" in it || "rate limit" in it || "rate-limit" in it
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val sessionId = inputData.getString(BookRepairJob.KEY_SESSION_ID).orEmpty()
        val progress = BookRepairJob.readProgress(applicationContext, sessionId)
        return ForegroundInfo(
            BookRepairJob.NOTIFICATION_ID,
            BookRepairJob.progressNotification(
                applicationContext,
                sessionId,
                progress.total,
                progress.completed,
                progress.repaired,
                progress.failed,
                progress.currentTitle,
                progress.paused,
            ),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
    }

    private companion object {
        const val MAX_PARALLEL_REPAIRS = 4
        const val MAX_PARALLEL_PER_SOURCE = 2
        const val MAX_SOURCE_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 1_500L
        const val RATE_LIMIT_RETRY_DELAY_MS = 15_000L
        const val MAX_ERROR_LENGTH = 180
        const val KEY_TOTAL = "total"
        const val KEY_COMPLETED = "completed"
        const val KEY_REPAIRED = "repaired"
        const val KEY_FAILED = "failed"
        const val KEY_CURRENT_TITLE = "current_title"
        const val KEY_PAUSED = "paused"
        const val KEY_LAST_ERROR = "last_error"
    }
}

internal data class BookRepairOutcome(val succeeded: Boolean, val message: String)

/** Small, append-only outcome log doubles as the durable per-book checkpoint. */
internal object BookRepairCheckpoint {
    fun encode(mangaId: Long, outcome: BookRepairOutcome): String =
        "$mangaId\t${if (outcome.succeeded) "OK" else "FAILED"}\t${outcome.message.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').take(180)}"

    fun decode(line: String): Pair<Long, BookRepairOutcome>? {
        val fields = line.split('\t', limit = 3)
        val mangaId = fields.getOrNull(0)?.toLongOrNull() ?: return null
        val status = fields.getOrNull(1) ?: return null
        val message = fields.getOrNull(2).orEmpty()
        return when (status) {
            "OK" -> mangaId to BookRepairOutcome(true, message)
            "FAILED" -> mangaId to BookRepairOutcome(false, message)
            else -> null
        }
    }

    fun readOutcomes(file: File): Map<Long, BookRepairOutcome> = runCatching {
        if (!file.isFile) return@runCatching emptyMap()
        file.readLines().mapNotNull(::decode).associate { it }
    }.getOrDefault(emptyMap())

    fun pendingIds(ids: List<Long>, outcomes: Map<Long, BookRepairOutcome>): List<Long> =
        ids.filterNot(outcomes::containsKey)

    fun append(file: File, mangaId: Long, outcome: BookRepairOutcome) {
        file.parentFile?.mkdirs()
        file.appendText(encode(mangaId, outcome) + "\n")
    }
}

/** Persistent session/notification controls shared by the screen, receiver, and worker. */
internal object BookRepairJob {
    const val KEY_SESSION_ID = "book_repair_session_id"
    const val KEY_IDS_FILE = "book_repair_ids_file"
    const val STATE_RUNNING = "running"
    const val STATE_PAUSED = "paused"
    const val STATE_CANCELLED = "cancelled"
    const val STATE_SUCCEEDED = "succeeded"
    const val STATE_FAILED = "failed"
    const val NOTIFICATION_ID = -1814
    private const val COMPLETE_NOTIFICATION_ID = -1815
    private const val PAUSED_NOTIFICATION_ID = -1816
    private const val PREFS_NAME = "book_repair_sessions"
    private const val PREF_SESSION_ID = "session_id"
    private const val PREF_WORK_ID = "work_id"
    private const val PREF_STATE = "state"
    private const val PREF_TOTAL = "total"
    private const val PREF_COMPLETED = "completed"
    private const val PREF_REPAIRED = "repaired"
    private const val PREF_FAILED = "failed"
    private const val PREF_CURRENT_TITLE = "current_title"
    private const val PREF_LAST_ERROR = "last_error"

    data class Reference(val sessionId: String, val workId: UUID)
    private val mutableReferenceUpdates = MutableSharedFlow<Reference>(replay = 1)
    val referenceUpdates = mutableReferenceUpdates.asSharedFlow()

    data class Progress(
        val total: Int,
        val completed: Int,
        val repaired: Int,
        val failed: Int,
        val currentTitle: String,
        val lastError: String,
        val paused: Boolean,
    )

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun savedSessionId(context: Context): String? = prefs(context).getString(PREF_SESSION_ID, null)
    fun savedWorkId(context: Context): String? = prefs(context).getString(PREF_WORK_ID, null)
    fun sessionState(context: Context, sessionId: String): String? =
        prefs(context).getString("$PREF_STATE:$sessionId", null)

    fun isPaused(context: Context, sessionId: String): Boolean = sessionState(context, sessionId) == STATE_PAUSED

    fun start(context: Context, selectedIds: List<Long>): Reference {
        val appContext = context.applicationContext
        val currentSession = savedSessionId(appContext)
        if (currentSession != null && sessionState(appContext, currentSession) in setOf(STATE_RUNNING, STATE_PAUSED)) {
            val currentWork = savedWorkId(appContext)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (currentWork != null) return Reference(currentSession, currentWork)
        }
        appContext.cancelNotification(COMPLETE_NOTIFICATION_ID)
        appContext.cancelNotification(PAUSED_NOTIFICATION_ID)
        val sessionId = UUID.randomUUID().toString()
        val directory = File(appContext.filesDir, "book-repair").apply { mkdirs() }
        val idsFile = File(directory, "$sessionId.ids")
        idsFile.writeText(selectedIds.distinct().joinToString(separator = "\n", postfix = "\n"))
        outcomesFile(appContext, sessionId).delete()
        prefs(appContext).edit()
            .putString(PREF_SESSION_ID, sessionId)
            .putString("$PREF_STATE:$sessionId", STATE_RUNNING)
            .putInt("$PREF_TOTAL:$sessionId", selectedIds.distinct().size)
            .putInt("$PREF_COMPLETED:$sessionId", 0)
            .putInt("$PREF_REPAIRED:$sessionId", 0)
            .putInt("$PREF_FAILED:$sessionId", 0)
            .putString("$PREF_CURRENT_TITLE:$sessionId", "")
            .putString("$PREF_LAST_ERROR:$sessionId", "")
            .apply()
        return enqueue(appContext, sessionId, idsFile, ExistingWorkPolicy.KEEP)
    }

    fun pause(context: Context, sessionId: String) {
        val appContext = context.applicationContext
        if (savedSessionId(appContext) != sessionId || sessionState(appContext, sessionId) != STATE_RUNNING) return
        markState(appContext, sessionId, STATE_PAUSED)
        savedWorkId(appContext)?.let { runCatching { appContext.workManager.cancelWorkById(UUID.fromString(it)) } }
        showPausedNotification(appContext, sessionId)
    }

    fun resume(context: Context, sessionId: String): Reference? {
        val appContext = context.applicationContext
        if (savedSessionId(appContext) != sessionId || sessionState(appContext, sessionId) !in setOf(STATE_PAUSED, STATE_RUNNING, STATE_FAILED)) return null
        val idsFile = idsFile(appContext, sessionId)
        if (!idsFile.isFile) return null
        markState(appContext, sessionId, STATE_RUNNING)
        appContext.cancelNotification(NOTIFICATION_ID)
        appContext.cancelNotification(PAUSED_NOTIFICATION_ID)
        return enqueue(appContext, sessionId, idsFile, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    fun cancel(context: Context, sessionId: String) {
        val appContext = context.applicationContext
        if (savedSessionId(appContext) != sessionId) return
        markState(appContext, sessionId, STATE_CANCELLED)
        savedWorkId(appContext)?.let { runCatching { appContext.workManager.cancelWorkById(UUID.fromString(it)) } }
        appContext.cancelNotification(NOTIFICATION_ID)
        appContext.cancelNotification(PAUSED_NOTIFICATION_ID)
        appContext.cancelNotification(COMPLETE_NOTIFICATION_ID)
    }

    fun markState(context: Context, sessionId: String, state: String) {
        prefs(context).edit().putString("$PREF_STATE:$sessionId", state).apply()
    }

    fun saveProgress(
        context: Context,
        sessionId: String,
        total: Int,
        completed: Int,
        repaired: Int,
        failed: Int,
        currentTitle: String,
        lastError: String?,
    ) {
        prefs(context).edit()
            .putInt("$PREF_TOTAL:$sessionId", total)
            .putInt("$PREF_COMPLETED:$sessionId", completed)
            .putInt("$PREF_REPAIRED:$sessionId", repaired)
            .putInt("$PREF_FAILED:$sessionId", failed)
            .putString("$PREF_CURRENT_TITLE:$sessionId", currentTitle.take(120))
            .putString("$PREF_LAST_ERROR:$sessionId", lastError.orEmpty().take(180))
            .apply()
    }

    fun readProgress(context: Context, sessionId: String): Progress {
        val store = prefs(context)
        return Progress(
            total = store.getInt("$PREF_TOTAL:$sessionId", 0),
            completed = store.getInt("$PREF_COMPLETED:$sessionId", 0),
            repaired = store.getInt("$PREF_REPAIRED:$sessionId", 0),
            failed = store.getInt("$PREF_FAILED:$sessionId", 0),
            currentTitle = store.getString("$PREF_CURRENT_TITLE:$sessionId", "").orEmpty(),
            lastError = store.getString("$PREF_LAST_ERROR:$sessionId", "").orEmpty(),
            paused = isPaused(context, sessionId),
        )
    }

    fun readOutcomes(context: Context, sessionId: String): Map<Long, BookRepairOutcome> =
        BookRepairCheckpoint.readOutcomes(outcomesFile(context, sessionId))

    fun outcomesFile(context: Context, sessionId: String): File =
        File(File(context.applicationContext.filesDir, "book-repair"), "$sessionId.outcomes")

    fun idsFile(context: Context, sessionId: String): File =
        File(File(context.applicationContext.filesDir, "book-repair"), "$sessionId.ids")

    suspend fun awaitNotPaused(context: Context, sessionId: String, worker: CoroutineWorker) {
        while (isPaused(context, sessionId)) {
            if (worker.isStopped) throw CancellationException("Book Repair paused")
            kotlinx.coroutines.delay(PAUSE_POLL_MS)
        }
        if (worker.isStopped) throw CancellationException("Book Repair stopped")
    }

    fun progressNotification(
        context: Context,
        sessionId: String,
        total: Int,
        completed: Int,
        repaired: Int,
        failed: Int,
        currentTitle: String,
        paused: Boolean,
    ) = context.notificationBuilder(Notifications.CHANNEL_KOMIKKU_BOOK_REPAIR) {
        setSmallIcon(R.drawable.ic_komikku)
        setContentTitle(if (paused) "Book Repair paused" else "Repairing selected books")
        val detail = "${completed.coerceAtMost(total)}/$total processed · $repaired repaired · $failed failed"
        setContentText(if (currentTitle.isBlank()) detail else "$detail · ${currentTitle.take(50)}")
        setProgress(total.coerceAtLeast(1), completed.coerceIn(0, total), false)
        setOngoing(true)
        setOnlyAlertOnce(true)
        setAutoCancel(false)
        setPriority(NotificationCompat.PRIORITY_HIGH)
        if (paused) {
            addAction(R.drawable.ic_play_arrow_24dp, "Resume", NotificationReceiver.resumeBookRepairPendingBroadcast(context, sessionId))
        } else {
            addAction(R.drawable.ic_pause_24dp, "Pause", NotificationReceiver.pauseBookRepairPendingBroadcast(context, sessionId))
        }
        addAction(R.drawable.ic_close_24dp, "Cancel", NotificationReceiver.cancelBookRepairPendingBroadcast(context, sessionId))
    }.build()

    fun showPausedNotification(context: Context, sessionId: String) {
        val progress = readProgress(context, sessionId)
        context.notify(
            PAUSED_NOTIFICATION_ID,
            progressNotification(context, sessionId, progress.total, progress.completed, progress.repaired, progress.failed, progress.currentTitle, paused = true),
        )
    }

    fun showComplete(context: Context, sessionId: String, completed: Int, total: Int, repaired: Int, failed: Int) {
        context.cancelNotification(NOTIFICATION_ID)
        context.cancelNotification(PAUSED_NOTIFICATION_ID)
        val message = "$completed/$total processed · $repaired repaired · $failed failed"
        context.notificationBuilder(Notifications.CHANNEL_KOMIKKU_BOOK_REPAIR) {
            setSmallIcon(R.drawable.ic_komikku)
            setContentTitle("Book Repair complete")
            setContentText(message)
            setAutoCancel(true)
            setOnlyAlertOnce(true)
        }.also { context.notify(COMPLETE_NOTIFICATION_ID, it.build()) }
    }

    private fun enqueue(context: Context, sessionId: String, idsFile: File, policy: ExistingWorkPolicy): Reference {
        val requestId = UUID.randomUUID()
        val request = OneTimeWorkRequestBuilder<BookRepairWorker>()
            .setId(requestId)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(KEY_SESSION_ID to sessionId, KEY_IDS_FILE to idsFile.absolutePath))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        prefs(context).edit().putString(PREF_WORK_ID, requestId.toString()).apply()
        context.workManager.enqueueUniqueWork(uniqueWorkName(sessionId), policy, request)
        return Reference(sessionId, requestId).also { mutableReferenceUpdates.tryEmit(it) }
    }

    private fun uniqueWorkName(sessionId: String) = "$TAG-$sessionId"

    private const val TAG = "BookRepair"
    private const val PAUSE_POLL_MS = 500L
}
