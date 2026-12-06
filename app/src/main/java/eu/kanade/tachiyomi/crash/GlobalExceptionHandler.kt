package eu.kanade.tachiyomi.crash

import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class GlobalExceptionHandler private constructor(
    private val applicationContext: Context,
    private val defaultHandler: Thread.UncaughtExceptionHandler,
    private val activityToBeLaunched: Class<*>,
) : Thread.UncaughtExceptionHandler {

    object ThrowableSerializer : KSerializer<Throwable> {
        override val descriptor: SerialDescriptor =
            PrimitiveSerialDescriptor("Throwable", PrimitiveKind.STRING)

        override fun deserialize(decoder: Decoder): Throwable =
            Throwable(message = decoder.decodeString())

        override fun serialize(encoder: Encoder, value: Throwable) =
            encoder.encodeString(formatThrowable(value))
    }

    override fun uncaughtException(thread: Thread, exception: Throwable) {
        // OkHttp has a known worker-only invariant failure on some Android 16/device
        // combinations. The affected worker is disposable; do not terminate the whole
        // application for this isolated TaskRunner thread. All other exceptions keep
        // the normal crash-reporting path below.
        if (isIsolatedOkHttpTaskRunnerFailure(thread, exception)) {
            try {
                logcat(priority = LogPriority.ERROR, throwable = exception) { "Isolated OkHttp TaskRunner failure; preserving diagnostics while keeping the app process alive." }
            } catch (_: Throwable) {
                // Never turn defensive crash handling into another crash.
            }
            try {
                persistCrashReport(thread, exception, "Handled OkHttp TaskRunner worker failure; app process kept alive")
            } catch (_: Throwable) {
                // Crash-report storage must never turn a recoverable worker failure into process death.
            }
            return
        }

        // Crash reporting must never become a second crash, especially when the
        // original failure is an OutOfMemoryError during synchronization.
        try {
            if (exception is OutOfMemoryError) {
                logcat(LogPriority.ERROR) { "Uncaught OutOfMemoryError; crash details were bounded." }
            } else {
                logcat(priority = LogPriority.ERROR, throwable = exception)
            }
        } catch (_: Throwable) {
            // Ignore logging failures while the process is already failing.
        }
        try {
            persistCrashReport(thread, exception)
        } catch (_: Throwable) {
            // Crash-report storage must not prevent the standard crash handling path.
        }
        try {
            launchActivity(applicationContext, activityToBeLaunched, exception)
        } catch (_: Throwable) {
            // Fall through to Android's default crash handling.
        }
        defaultHandler.uncaughtException(thread, exception)
    }

    private fun persistCrashReport(
        thread: Thread,
        exception: Throwable,
        classification: String = "Uncaught fatal exception",
    ) {
        var atomicFile: AtomicFile? = null
        var output: FileOutputStream? = null
        try {
            val reportFile = AtomicFile(File(applicationContext.filesDir, CRASH_REPORT_FILENAME))
            atomicFile = reportFile
            output = reportFile.startWrite()
            val header = "$classification\nCaptured at epochMillis=${System.currentTimeMillis()}\nThread=${thread.name.take(MAX_THREAD_NAME_LENGTH)}\n"
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(formatThrowable(exception).toByteArray(Charsets.UTF_8))
            output.fd.sync()
            reportFile.finishWrite(output)
        } catch (error: Throwable) {
            val reportFile = atomicFile
            val reportOutput = output
            if (reportFile != null && reportOutput != null) {
                try {
                    reportFile.failWrite(reportOutput)
                } catch (_: Throwable) {
                }
            }
            try {
                logcat(LogPriority.ERROR, error) { "Could not persist fatal crash report" }
            } catch (_: Throwable) {
            }
        }
    }

    private fun isIsolatedOkHttpTaskRunnerFailure(thread: Thread, exception: Throwable): Boolean {
        if (!thread.name.contains("OkHttp", ignoreCase = true)) return false
        return exception.stackTrace.any { frame ->
            frame.className == "okhttp3.internal.concurrent.TaskRunner" &&
                frame.methodName == "afterRun"
        }
    }

    private fun launchActivity(
        applicationContext: Context,
        activity: Class<*>,
        exception: Throwable,
    ) {
        val intent = Intent(applicationContext, activity).apply {
            putExtra(INTENT_EXTRA, Json.encodeToString(ThrowableSerializer, exception))
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        applicationContext.startActivity(intent)
    }

    companion object {
        const val CRASH_REPORT_FILENAME = "komikku_last_crash.txt"

        private const val INTENT_EXTRA = "Throwable"
        private const val MAX_CRASH_TEXT_LENGTH = 32_768
        private const val MAX_MESSAGE_LENGTH = 2_048
        private const val MAX_CAUSE_DEPTH = 8
        private const val MAX_STACK_FRAMES = 256
        private const val MAX_THREAD_NAME_LENGTH = 256

        private fun formatThrowable(throwable: Throwable): String {
            if (throwable is OutOfMemoryError) {
                return "${throwable::class.java.name}: ${throwable.message.orEmpty().take(MAX_MESSAGE_LENGTH)}"
            }
            val output = StringBuilder(MAX_CRASH_TEXT_LENGTH)
            val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
            appendThrowable(output, throwable, visited, 0)
            return output.toString()
        }

        private fun appendThrowable(
            output: StringBuilder,
            throwable: Throwable,
            visited: MutableSet<Throwable>,
            depth: Int,
        ) {
            if (output.length >= MAX_CRASH_TEXT_LENGTH || depth > MAX_CAUSE_DEPTH || !visited.add(throwable)) return
            output.append(throwable::class.java.name)
            throwable.message?.let { output.append(": ").append(it.take(MAX_MESSAGE_LENGTH)) }
            output.append('\n')
            throwable.stackTrace.take(MAX_STACK_FRAMES).forEach { frame ->
                if (output.length < MAX_CRASH_TEXT_LENGTH) output.append("\tat ").append(frame).append('\n')
            }
            throwable.cause?.let {
                if (output.length < MAX_CRASH_TEXT_LENGTH) {
                    output.append("Caused by: ")
                    appendThrowable(output, it, visited, depth + 1)
                }
            }
        }

        fun initialize(
            applicationContext: Context,
            activityToBeLaunched: Class<*>,
        ) {
            val handler = GlobalExceptionHandler(
                applicationContext,
                Thread.getDefaultUncaughtExceptionHandler() as Thread.UncaughtExceptionHandler,
                activityToBeLaunched,
            )
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }

        fun getThrowableFromIntent(intent: Intent): Throwable? {
            return try {
                Json.decodeFromString(ThrowableSerializer, intent.getStringExtra(INTENT_EXTRA)!!)
            } catch (error: Throwable) {
                // Crash details are commonly opened while the process is already
                // near its heap limit. Deserialization may itself throw an
                // OutOfMemoryError; never let the crash screen crash a second time.
                try {
                    logcat(LogPriority.ERROR, error) { "Wasn't able to retrieve throwable from intent" }
                } catch (_: Throwable) {
                    // Logging is best-effort during crash recovery.
                }
                null
            }
        }
    }
}
