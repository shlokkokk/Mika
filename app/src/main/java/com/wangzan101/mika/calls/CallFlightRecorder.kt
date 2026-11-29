package com.wangzan101.mika.calls

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Temporary unencrypted chronological flight recorder for call debugging.
 * Logs every critical event, counter, audio state transition, and exception.
 */
object CallFlightRecorder {
    private const val TAG = "MikaFlightRecorder"
    private const val MAX_EVENTS = 600
    private val events = ConcurrentLinkedQueue<String>()
    @Volatile private var startElapsed = 0L

    fun startSession(context: Context?, callId: String) {
        startElapsed = System.nanoTime() / 1_000_000L
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        events.clear()
        val header = "===== Call Session Started: $callId at $timestamp ====="
        runCatching { Log.i(TAG, header) }
        events.add("+00000ms [SESSION] $header")
    }

    fun log(category: String, message: String) {
        val base = startElapsed
        val now = System.nanoTime() / 1_000_000L
        val deltaMs = if (base > 0L) (now - base).coerceAtLeast(0L) else 0L
        val entry = String.format(Locale.US, "+%05dms [%s] %s", deltaMs, category, message)
        runCatching { Log.i(TAG, entry) }
        events.add(entry)
        while (events.size > MAX_EVENTS) {
            events.poll()
        }
    }

    fun logError(category: String, error: Throwable) {
        val stack = error.stackTraceToString().trim()
        val message = "${error.javaClass.simpleName}: ${error.message ?: "no message"}\n$stack"
        log(category, message)
    }

    fun endSession(context: Context?, reason: String?) {
        log("SESSION", "===== Call Session Ended: reason=${reason ?: "null"} =====")
        persistToFile(context)
    }

    fun timeline(): String = events.joinToString("\n")

    private fun persistToFile(context: Context?) {
        if (context == null) return
        try {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val file = File(dir, "call_flight_recorder.txt")
            val content = buildString {
                append("\n\n========================================\n")
                append(timeline())
                append("\n========================================\n")
            }
            file.appendText(content)
            runCatching { Log.i(TAG, "Flight recorder persisted to ${file.absolutePath}") }
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed to persist flight recorder", e) }
        }
    }
}
