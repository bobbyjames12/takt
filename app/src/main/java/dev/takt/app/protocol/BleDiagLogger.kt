package dev.takt.app.protocol

import android.content.Context
import dev.takt.app.BuildConfig
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared thread-safe BLE diagnostic file logger.
 *
 * Uses a single per-file lock map across all BLE components (such as Xiaomi Scale S400 scanner
 * and GATT client both writing `scale_diag.log`) to prevent dual-lock truncation/append races,
 * and skips file writes in release builds when [debugOnly] is enabled.
 */
object BleDiagLogger {
    private val locks = ConcurrentHashMap<String, Any>()
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    fun append(
        context: Context,
        fileName: String,
        line: String,
        maxBytes: Long = 32_768L,
        keepLines: Int = 60,
        debugOnly: Boolean = true
    ) {
        if (debugOnly && !BuildConfig.DEBUG) return
        runCatching {
            val file = File(context.filesDir, fileName)
            appendToFile(file, line, maxBytes, keepLines)
        }
    }

    fun appendToFile(
        file: File,
        line: String,
        maxBytes: Long = 32_768L,
        keepLines: Int = 60
    ) {
        val lockKey = runCatching { file.absoluteFile.toPath().normalize().toString() }
            .getOrElse { file.absolutePath }
        val lock = locks.computeIfAbsent(lockKey) { Any() }
        synchronized(lock) {
            file.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (file.exists() && file.length() > maxBytes) {
                val safeKeep = keepLines.coerceAtLeast(0)
                val kept = if (safeKeep > 0) {
                    file.readLines(Charsets.UTF_8).takeLast(safeKeep)
                } else {
                    emptyList()
                }
                val rotated = if (kept.isEmpty()) "" else kept.joinToString("\n") + "\n"
                file.writeText(rotated, Charsets.UTF_8)
            }
            val ts = LocalTime.now().format(timeFormatter)
            val sanitized = line.replace('\r', ' ').replace('\n', ' ')
            file.appendText("$ts $sanitized\n", Charsets.UTF_8)
        }
    }
}
