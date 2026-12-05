package dev.youtubeaa

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.media3.exoplayer.DefaultLoadControl

object PlaybackSupport {
    const val CHANNEL_ID = "playback"

    /** Buffers up to 5 minutes ahead so tunnels and dead zones don't stall playback in the car. */
    fun loadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            /* minBufferMs = */ 60_000,
            /* maxBufferMs = */ 300_000,
            /* bufferForPlaybackMs = */ 2_500,
            /* bufferForPlaybackAfterRebufferMs = */ 5_000
        )
        .setBackBuffer(60_000, true)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Воспроизведение", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}
