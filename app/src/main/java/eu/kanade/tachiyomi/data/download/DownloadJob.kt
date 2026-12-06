package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.asFlow
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.NetworkState
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.TimeUnit

/**
 * This worker is used to manage the downloader. The system can decide to stop the worker, in
 * which case the downloader is also stopped. It's also stopped while there's no network available.
 */
class DownloadJob(private val context: Context, workerParams: WorkerParameters) : CoroutineWorker(context, workerParams) {

    private val downloadManager: DownloadManager = Injekt.get()
    private val downloadPreferences: DownloadPreferences = Injekt.get()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = applicationContext.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(applicationContext.getString(R.string.download_notifier_downloader_title))
            setSmallIcon(android.R.drawable.stat_sys_download)
            setColor(ContextCompat.getColor(applicationContext, R.color.ic_launcher))
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.drawable.komikku))
        }.build()
        return ForegroundInfo(
            Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    override suspend fun doWork(): Result {
        try {
            if (!setForegroundSafely()) return Result.retry()
            downloadManager.awaitDownloaderQueueRestored()

            val wifiOnlyAtStart = downloadPreferences.downloadOnlyOverWifi().get()
            if (!isNetworkAllowed(applicationContext.activeNetworkState(), wifiOnlyAtStart)) {
                return Result.retry()
            }

            val started = downloadManager.downloaderStart()
            if (!started && !downloadManager.isRunning) {
                return if (downloadManager.queueState.value.isEmpty()) Result.success() else Result.retry()
            }

            while (!isStopped) {
                val wifiOnlyNow = downloadPreferences.downloadOnlyOverWifi().get()
                if (wifiOnlyNow != wifiOnlyAtStart) {
                    downloadManager.downloaderPauseForRetry()
                    start(applicationContext)
                    return Result.success()
                }

                if (!isNetworkAllowed(applicationContext.activeNetworkState(), wifiOnlyNow)) {
                    downloadManager.downloaderPauseForRetry()
                    return Result.retry()
                }

                if (!downloadManager.isRunning) {
                    val incomplete = downloadManager.queueState.value.any { it.status != Download.State.DOWNLOADED }
                    return if (incomplete && runAttemptCount < MAX_DOWNLOAD_RETRIES) Result.retry() else Result.success()
                }

                // A suspending check remains cancellable without spinning the CPU.
                delay(NETWORK_CHECK_INTERVAL_MS)
            }

            downloadManager.downloaderPauseForRetry()
            return Result.retry()
        } catch (cancelled: CancellationException) {
            downloadManager.downloaderPauseForRetry()
            throw cancelled
        } catch (error: Exception) {
            logcat(LogPriority.ERROR, error) { "Download worker interrupted; the queue will be retried" }
            downloadManager.downloaderPauseForRetry()
            return Result.retry()
        }
    }

    override fun onStopped() {
        if (downloadManager.isRunning) {
            downloadManager.downloaderPauseForRetry()
            start(applicationContext)
        }
        super.onStopped()
    }

    private fun isNetworkAllowed(state: NetworkState, requireWifi: Boolean): Boolean =
        state.isOnline && (!requireWifi || state.isWifi)

    companion object {
        private const val TAG = "Downloader"
        private const val NETWORK_CHECK_INTERVAL_MS = 500L
        private const val MAX_DOWNLOAD_RETRIES = 5

        fun start(context: Context) {
            val wifiOnly = Injekt.get<DownloadPreferences>().downloadOnlyOverWifi().get()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<DownloadJob>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }

        fun stop(context: Context) {
            WorkManager.getInstance(context)
                .cancelUniqueWork(TAG)
        }

        fun isRunning(context: Context): Boolean {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(TAG)
                .get()
                .let { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }

        fun isRunningFlow(context: Context): Flow<Boolean> {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkLiveData(TAG)
                .asFlow()
                .map { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }
    }
}
