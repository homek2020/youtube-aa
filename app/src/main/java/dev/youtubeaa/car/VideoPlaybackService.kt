package dev.youtubeaa.car

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.youtubeaa.DebugLog
import dev.youtubeaa.MainActivity
import dev.youtubeaa.PlaybackSupport
import dev.youtubeaa.R

/** Foreground service that keeps the process alive while car video plays behind another app. */
class VideoPlaybackService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 2
        private const val EXTRA_TITLE = "title"
        private const val ACTION_STOP = "dev.youtubeaa.VIDEO_STOP"

        fun start(context: Context, title: String) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VideoPlaybackService::class.java).putExtra(EXTRA_TITLE, title)
                )
            } catch (e: Exception) {
                DebugLog.e("Video: cannot start foreground service", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VideoPlaybackService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        PlaybackSupport.ensureChannel(this)

        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, VideoPlaybackService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, PlaybackSupport.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(intent?.getStringExtra(EXTRA_TITLE) ?: "YouTube Видео")
            .setContentText("Видео в Android Auto")
            .setContentIntent(openIntent)
            .addAction(0, "Стоп", stopIntent)
            .setOngoing(true)
            .build()

        // startForeground must run on every start, including the stop request
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )

        if (intent?.action == ACTION_STOP) {
            VideoPlayback.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
