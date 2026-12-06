package eu.kanade.tachiyomi.util.system

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

val Context.workManager: WorkManager
    get() = WorkManager.getInstance(this)

fun WorkManager.isRunning(tag: String): Boolean {
    val list = this.getWorkInfosByTag(tag).get()
    return list.any { it.state == WorkInfo.State.RUNNING }
}

/**
 * Promotes this worker to foreground execution. Returns false when Android denies promotion,
 * allowing the caller to leave its durable work queued for a WorkManager retry.
 */
suspend fun CoroutineWorker.setForegroundSafely(): Boolean {
    return try {
        setForeground(getForegroundInfo())
        delay(500)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        logcat(LogPriority.ERROR, error) { "Not allowed to set foreground job" }
        false
    }
}
