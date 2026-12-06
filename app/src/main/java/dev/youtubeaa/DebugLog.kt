package dev.youtubeaa

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * Log shared by the services and the debug screen. Lines are also kept in a file, so what
 * happened in the car is still on the phone's "Лог" tab after the app was restarted.
 */
object DebugLog {
    private const val TAG = "YouTubeAA"
    private const val KEEP = 1500
    private val timeFmt = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")
    private val io = Executors.newSingleThreadExecutor()
    private var file: File? = null

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, "debug.log")
        file = f
        io.execute {
            val old = runCatching { f.readLines() }.getOrDefault(emptyList()).takeLast(KEEP)
            _lines.update { (old + it).takeLast(KEEP) }
            // Rewrite now and then so the file doesn't grow forever
            runCatching { f.writeText(old.joinToString("\n", postfix = if (old.isEmpty()) "" else "\n")) }
        }
    }

    fun d(msg: String) {
        Log.d(TAG, msg)
        add(msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        Log.e(TAG, msg, t)
        add("ERROR $msg" + (t?.let { ": ${it::class.java.simpleName}: ${it.message}" } ?: ""))
    }

    fun clear() {
        _lines.update { emptyList() }
        file?.let { f -> io.execute { runCatching { f.writeText("") } } }
    }

    private fun add(line: String) {
        val stamped = "${LocalDateTime.now().format(timeFmt)} $line"
        _lines.update { (it + stamped).takeLast(KEEP) }
        file?.let { f -> io.execute { runCatching { f.appendText(stamped.replace('\n', ' ') + "\n") } } }
    }
}
