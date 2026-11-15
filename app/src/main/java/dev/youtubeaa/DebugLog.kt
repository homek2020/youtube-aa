package dev.youtubeaa

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** In-memory log shared by the service and the debug screen (same process). */
object DebugLog {
    private const val TAG = "YouTubeAA"
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    fun d(msg: String) {
        Log.d(TAG, msg)
        add(msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        Log.e(TAG, msg, t)
        add("ERROR $msg" + (t?.let { ": ${it::class.java.simpleName}: ${it.message}" } ?: ""))
    }

    fun clear() = _lines.update { emptyList() }

    private fun add(line: String) {
        val stamped = "${LocalTime.now().format(timeFmt)} $line"
        _lines.update { (it + stamped).takeLast(500) }
    }
}
