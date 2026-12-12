package io.github.erenche.syncclipboard.common.util

import android.util.Log
import io.github.erenche.syncclipboard.common.model.LogLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Each process has a private buffer. Sanitize before buffering or forwarding to Android/LSPosed. */
object Logger {
    private const val TAG = "SyncClipboard"
    @Volatile var enabled = true
    @Volatile var logLevel = LogLevel.Info
    @Volatile var maxBufferSize = 2000
    @Volatile var frameworkSink: ((Char, String, String, Throwable?) -> Unit)? = null
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private data class Entry(val at: Long, val body: String, var count: Int = 1)
    private val buffer = ArrayDeque<Entry>()

    fun debug(tag: String, message: String) = record(LogLevel.Debug, tag, message)
    fun info(tag: String, message: String) = record(LogLevel.Info, tag, message)
    fun warn(tag: String, message: String, throwable: Throwable? = null) = record(LogLevel.Warn, tag, message, throwable)
    fun error(tag: String, message: String, throwable: Throwable? = null) = record(LogLevel.Error, tag, message, throwable)
    fun root(at: Long, action: String, failure: String?) {
        if (action !in setOf("server", "push", "signalr", "upload", "history", "download")) return
        val detail = failure?.let { SafeDiagnostics.category(it) } ?: "OK"
        record(if (failure == null) LogLevel.Info else LogLevel.Warn, "Daemon", "$action $detail", at = at, root = true)
    }

    private fun record(level: LogLevel, tag: String, message: String, error: Throwable? = null,
                       at: Long = System.currentTimeMillis(), root: Boolean = false) {
        if (!enabled || level.ordinal < logLevel.ordinal) return
        val source = if (root) "Root" else if (frameworkSink != null) "SystemUI" else "App"
        val code = level.name.take(1)
        val safe = SafeDiagnostics.redact(message) + (error?.let { " (${SafeDiagnostics.failure(it)})" } ?: "")
        val topic = SafeDiagnostics.topic(tag, safe)
        val body = "[$source] [$topic] $code/[$tag] $safe"
        synchronized(buffer) {
            val previous = if (level >= LogLevel.Warn)
                buffer.asReversed().asSequence().take(32).firstOrNull { it.body == body && at - it.at in 0..60_000 }
            else null
            if (previous != null) {
                previous.count++
                return
            }
            buffer.addLast(Entry(at, body))
            while (buffer.size > maxBufferSize.coerceIn(1, 10000)) buffer.removeFirst()
        }
        Log.println(Log.DEBUG + level.ordinal, TAG, "[$source][$tag] $safe")
        if (level != LogLevel.Debug) runCatching { frameworkSink?.invoke(code.first(), tag, "[$source] $safe", null) }
    }

    /** Keep IPC replies comfortably below Binder's transaction limit, even with UTF-16 text. */
    fun getLogs(maxChars: Int = 160_000): String = synchronized(buffer) {
        var remaining = maxChars
        val lines = mutableListOf<String>()
        for (entry in buffer.asReversed()) {
            val count = if (entry.count > 1) " ×${entry.count}" else ""
            val line = "${dateFormat.format(Date(entry.at))} ${entry.body}$count"
            remaining -= line.length + 1
            if (remaining < 0) break
            lines.add(line)
        }
        lines.asReversed().joinToString("\n")
    }

    fun clear() = synchronized(buffer) { buffer.clear() }
}
