package io.github.aroum.launcher

import io.github.aroum.android.common.BackupStreams
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal object CrashReporter {
    private const val MAX_CHARS = 16_000
    private var installed: Handler? = null

    @Synchronized
    fun install(context: Context) {
        if (installed != null) return
        val appContext = context.applicationContext
        val handler = Handler(appContext, Thread.getDefaultUncaughtExceptionHandler())
        installed = handler
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    private class Handler(
        private val context: Context,
        private val delegate: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        private val handling = AtomicBoolean()

        override fun uncaughtException(thread: Thread, failure: Throwable) {
            try {
                if (handling.compareAndSet(false, true)) {
                    save(context, System.currentTimeMillis(), Process.myPid(), format(context, thread, failure))
                }
            } catch (_: Throwable) {
                // Reporting must never block Android's normal crash handling.
            } finally {
                if (delegate != null) delegate.uncaughtException(thread, failure)
                else {
                    Process.killProcess(Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
        }
    }

    private fun metadata(context: Context): String {
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.longVersionCode})"
        }.getOrDefault("unknown")
        return "Launcher $version\n" +
            "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "Device: ${Build.MANUFACTURER} ${Build.MODEL}\n"
    }

    internal fun format(context: Context, thread: Thread, failure: Throwable): String {
        val text = StringBuilder(metadata(context))
        text.append("Time (UTC epoch ms): ").append(System.currentTimeMillis())
            .append("\nThread: ").append(limit(thread.name, 128)).append("\n\n")
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = failure
        var cause = 0
        while (current != null && cause < 12 && seen.add(current)) {
            if (cause > 0) text.append("Caused by: ")
            text.append(current.javaClass.name).append(": ").append(limit(current.message, 1024)).append('\n')
            val frames = current.stackTrace
            for (i in 0 until minOf(frames.size, 80)) {
                if (text.length >= MAX_CHARS) break
                text.append("    at ").append(limit(frames[i].toString(), 512)).append('\n')
            }
            if (text.length >= MAX_CHARS) break
            current = current.cause
            cause++
        }
        return limit(text.toString(), MAX_CHARS)
    }

    private fun limit(value: String?, maximum: Int): String {
        if (value == null) return ""
        return if (value.length <= maximum) value else value.substring(0, maximum - 1) + "…"
    }

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "last-crash.json"))

    private fun save(context: Context, timestamp: Long, pid: Int, text: String): Boolean {
        var output: FileOutputStream? = null
        var atomic: AtomicFile? = null
        return try {
            atomic = file(context)
            val bytes = JSONObject()
                .put("timestamp", timestamp)
                .put("pid", pid)
                .put("text", limit(text, MAX_CHARS))
                .toString()
                .toByteArray()
            if (bytes.size > 65_536) return false
            output = atomic.startWrite()
            output.write(bytes)
            atomic.finishWrite(output)
            true
        } catch (_: Exception) {
            if (atomic != null && output != null) atomic.failWrite(output)
            false
        }
    }

    fun report(context: Context): String? = runCatching {
        val atomic = file(context)
        if (atomic.baseFile.length() > 65_536) return null
        val bytes = atomic.openRead().use { BackupStreams.readBounded(it, 65_536) }
        JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)).optString("text").takeIf { it.isNotBlank() }
    }.getOrNull()

    fun recoverSystemExit(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return
            val previous = runCatching {
                val atomic = file(context)
                if (atomic.baseFile.exists()) JSONObject(atomic.openRead().use { BackupStreams.readBounded(it, 65_536) }.decodeToString()) else null
            }.getOrNull()
            for (exit in manager.getHistoricalProcessExitReasons(context.packageName, 0, 5)) {
                val reason = exit.reason
                if (reason != ApplicationExitInfo.REASON_CRASH &&
                    reason != ApplicationExitInfo.REASON_CRASH_NATIVE &&
                    reason != ApplicationExitInfo.REASON_ANR
                ) continue
                if (previous != null && (exit.timestamp <= previous.optLong("timestamp") ||
                        (exit.pid == previous.optInt("pid") &&
                            kotlin.math.abs(exit.timestamp - previous.optLong("timestamp")) < 120_000L))
                ) return
                val label = when (reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
                    ApplicationExitInfo.REASON_ANR -> "Application not responding"
                    else -> "Java crash"
                }
                val text = "System-only crash report; Java stack unavailable.\n" +
                    "Collector: ${metadata(context)}\nProcess: ${exit.processName}\n" +
                    "Reason: $label\nStatus/signal: ${exit.status}\n" +
                    "Time (UTC epoch ms): ${exit.timestamp}\nDescription: ${limit(exit.description, 2048)}"
                save(context, exit.timestamp, exit.pid, text)
                return
            }
        } catch (_: Exception) {
            // OEMs may restrict access; Java crash reports remain available.
        }
    }
}
