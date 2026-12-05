package dev.youtubeaa.media

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.session.MediaButtonReceiver
import dev.youtubeaa.PlaybackSupport
import dev.youtubeaa.R
import android.net.Uri
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.MediaMetadataCompat.*
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.support.v4.media.session.PlaybackStateCompat.*
import androidx.media.MediaBrowserServiceCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.youtubeaa.DebugLog
import dev.youtubeaa.MainActivity
import dev.youtubeaa.api.FeedPage
import dev.youtubeaa.api.InnertubeClient
import dev.youtubeaa.api.StreamExtractor
import dev.youtubeaa.api.VideoItem
import dev.youtubeaa.auth.AuthManager
import kotlinx.coroutines.*

class MusicService : MediaBrowserServiceCompat() {

    private lateinit var session: MediaSessionCompat
    private lateinit var player: ExoPlayer
    private lateinit var authManager: AuthManager
    private lateinit var innertube: InnertubeClient

    private val crashGuard = CoroutineExceptionHandler { _, e -> DebugLog.e("Unhandled in service", e) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + crashGuard)
    private var playJob: Job? = null

    // Per-section video lists for browsing + skip queue
    private val feedCache = mutableMapOf<String, MutableList<VideoItem>>()
    // Continuation token per section; null = no more pages
    private val continuations = mutableMapOf<String, String?>()
    // Flat lookup for metadata when playback starts
    private val videoCache = mutableMapOf<String, VideoItem>()

    private var queue: List<VideoItem> = emptyList()
    private var currentIndex: Int = -1

    companion object {
        private const val NOTIFICATION_ID = 1
        const val ROOT_ID = "ROOT"
        const val HOME_ID = "HOME"
        const val SUBS_ID = "SUBSCRIPTIONS"
        const val SEARCH_PREFIX = "search:"
        const val LOAD_MORE_PREFIX = "loadmore:"
        const val ACTION_REFRESH = "dev.youtubeaa.REFRESH"
        const val EXTRA_PARENT_ID = "parentId"
    }

    override fun onCreate() {
        super.onCreate()
        DebugLog.d("MusicService created")

        authManager = AuthManager(applicationContext)
        innertube = InnertubeClient { authManager.getValidAccessToken() }

        val activityIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        session = MediaSessionCompat(this, "YouTubeAA").apply {
            setSessionActivity(activityIntent)
            setCallback(sessionCallback)
            isActive = true
        }
        sessionToken = session.sessionToken

        // Audio focus lets car video and this player pause each other
        PlaybackSupport.ensureChannel(this)
        player = ExoPlayer.Builder(this)
            .setLoadControl(PlaybackSupport.loadControl())
            .setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .build()
            .apply { addListener(playerListener) }
        setState(STATE_NONE)
    }

    // ---- Browse tree ----

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        DebugLog.d("onGetRoot from $clientPackageName")
        val extras = Bundle().apply {
            putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
        }
        return BrowserRoot(ROOT_ID, extras)
    }

    override fun onLoadChildren(parentId: String, result: Result<List<MediaItem>>) {
        if (parentId == ROOT_ID) {
            result.sendResult(buildRootMenu())
            return
        }

        result.detach()
        scope.launch {
            if (feedCache.containsKey(parentId)) {
                result.sendResult(buildPageItems(parentId))
                return@launch
            }

            val page = loadPage(parentId, null)
            if (page != null) storePage(parentId, page, append = false)
            result.sendResult(buildPageItems(parentId))
        }
    }

    override fun onSearch(query: String, extras: Bundle?, result: Result<List<MediaItem>>) {
        result.detach()
        scope.launch {
            val key = "$SEARCH_PREFIX$query"
            val page = loadPage(key, null)
            if (page != null) storePage(key, page, append = false)
            result.sendResult(buildPageItems(key))
        }
    }

    /** Fetches a page for a section; returns null (and logs) on failure. */
    private suspend fun loadPage(parentId: String, continuation: String?): FeedPage? = try {
        DebugLog.d("Loading $parentId" + if (continuation != null) " (next page)" else "")
        when {
            parentId == HOME_ID -> innertube.getHomeFeed(continuation)
            parentId == SUBS_ID -> innertube.getSubscriptionsFeed(continuation)
            parentId.startsWith(SEARCH_PREFIX) ->
                innertube.search(parentId.removePrefix(SEARCH_PREFIX), continuation)
            else -> null
        }?.also { DebugLog.d("$parentId: +${it.items.size} videos, more=${it.continuation != null}") }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DebugLog.e("Loading $parentId failed", e)
        null
    }

    private fun storePage(parentId: String, page: FeedPage, append: Boolean) {
        // Empty first pages aren't cached so the next open retries
        if (!append && page.items.isEmpty()) return
        val list = feedCache.getOrPut(parentId) { mutableListOf() }
        if (!append) list.clear()
        list.addAll(page.items)
        continuations[parentId] = page.continuation
        page.items.forEach { videoCache["video:${it.videoId}"] = it }
    }

    private fun buildPageItems(parentId: String): List<MediaItem> {
        val videos = feedCache[parentId] ?: return emptyList()
        val items = videos.map { v ->
            MediaItem(
                MediaDescriptionCompat.Builder()
                    .setMediaId("video:${v.videoId}")
                    .setTitle(v.title)
                    .setSubtitle(v.channel)
                    .setDescription(v.duration)
                    .setIconUri(Uri.parse(v.thumbnailUrl))
                    .build(),
                MediaItem.FLAG_PLAYABLE
            )
        }.toMutableList()

        if (continuations[parentId] != null) {
            items += MediaItem(
                MediaDescriptionCompat.Builder()
                    .setMediaId("$LOAD_MORE_PREFIX$parentId")
                    .setTitle("Загрузить ещё")
                    .setSubtitle("${videos.size} видео загружено")
                    .build(),
                MediaItem.FLAG_PLAYABLE
            )
        }

        return items
    }

    private fun buildRootMenu() = listOf(
        folder(HOME_ID, "Главная", "Рекомендации"),
        folder(SUBS_ID, "Подписки", "Новые видео от каналов"),
    )

    private fun folder(id: String, title: String, subtitle: String) = MediaItem(
        MediaDescriptionCompat.Builder()
            .setMediaId(id).setTitle(title).setSubtitle(subtitle).build(),
        MediaItem.FLAG_BROWSABLE
    )

    // ---- Playback callbacks ----

    private val sessionCallback = object : MediaSessionCompat.Callback() {

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            mediaId ?: return

            if (mediaId.startsWith(LOAD_MORE_PREFIX)) {
                val parentId = mediaId.removePrefix(LOAD_MORE_PREFIX)
                val token = continuations[parentId] ?: return
                scope.launch {
                    val page = loadPage(parentId, token) ?: return@launch
                    storePage(parentId, page, append = true)
                    notifyChildrenChanged(parentId)
                }
                return
            }

            if (!mediaId.startsWith("video:")) return
            val videoId = mediaId.removePrefix("video:")

            val section = feedCache.values.firstOrNull { list -> list.any { it.videoId == videoId } }
            if (section != null) {
                queue = section.toList()
                currentIndex = queue.indexOfFirst { it.videoId == videoId }
                updateSessionQueue()
            }

            playVideo(videoId)
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            if (action != ACTION_REFRESH) return
            val parentId = extras?.getString(EXTRA_PARENT_ID) ?: return
            DebugLog.d("Refresh $parentId")
            feedCache.remove(parentId)
            continuations.remove(parentId)
            notifyChildrenChanged(parentId)
        }

        override fun onPlay()            = player.play()
        override fun onPause()           = player.pause()
        override fun onStop()            { player.stop(); setState(STATE_STOPPED) }
        override fun onSeekTo(pos: Long) = player.seekTo(pos)

        override fun onSkipToNext() {
            val next = currentIndex + 1
            if (next < queue.size) playIndex(next)
        }

        override fun onSkipToPrevious() {
            if (player.currentPosition > 3_000) player.seekTo(0)
            else { val prev = currentIndex - 1; if (prev >= 0) playIndex(prev) }
        }

        override fun onSetShuffleMode(shuffleMode: Int) {
            player.shuffleModeEnabled = shuffleMode != SHUFFLE_MODE_NONE
        }
    }

    private fun playIndex(index: Int) {
        currentIndex = index
        playVideo(queue[index].videoId)
    }

    private fun playVideo(videoId: String) {
        videoCache["video:$videoId"]?.let { pushMetadata(it) }
        player.stop()
        setState(STATE_BUFFERING)

        playJob?.cancel()
        playJob = scope.launch {
            DebugLog.d("Resolving stream for $videoId")
            val url = StreamExtractor.getBestAudioUrl(videoId)
            if (url == null) {
                setState(STATE_ERROR, "Не удалось получить аудиопоток")
                return@launch
            }
            DebugLog.d("Stream resolved, starting playback")
            player.setMediaItem(androidx.media3.common.MediaItem.fromUri(url))
            player.prepare()
            player.play()
        }
    }

    private fun updateSessionQueue() {
        session.setQueue(queue.mapIndexed { i, v ->
            MediaSessionCompat.QueueItem(
                MediaDescriptionCompat.Builder()
                    .setMediaId("video:${v.videoId}")
                    .setTitle(v.title)
                    .setSubtitle(v.channel)
                    .setIconUri(Uri.parse(v.thumbnailUrl))
                    .build(),
                i.toLong()
            )
        })
    }

    private fun pushMetadata(video: VideoItem) {
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(METADATA_KEY_MEDIA_ID,      "video:${video.videoId}")
                .putString(METADATA_KEY_TITLE,         video.title)
                .putString(METADATA_KEY_ARTIST,        video.channel)
                .putString(METADATA_KEY_ALBUM_ART_URI, video.thumbnailUrl)
                .build()
        )
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) setState(STATE_PLAYING)
            else if (player.playbackState == Player.STATE_READY) setState(STATE_PAUSED)
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) setState(STATE_STOPPED)
        }

        override fun onPlayerError(error: PlaybackException) {
            DebugLog.e("Player error ${error.errorCodeName}", error)
            setState(STATE_ERROR, "Ошибка плеера: ${error.errorCodeName}")
        }
    }

    private fun setState(state: Int, error: String? = null) {
        val builder = PlaybackStateCompat.Builder()
            .setState(state, player.currentPosition, 1f)
            .setActions(
                ACTION_PLAY or ACTION_PAUSE or ACTION_PLAY_FROM_MEDIA_ID or
                ACTION_PLAY_FROM_SEARCH or ACTION_SKIP_TO_NEXT or
                ACTION_SKIP_TO_PREVIOUS or ACTION_SEEK_TO or
                ACTION_SET_SHUFFLE_MODE
            )
        if (error != null) {
            DebugLog.e(error)
            builder.setErrorMessage(ERROR_CODE_APP_ERROR, error)
        }
        session.setPlaybackState(builder.build())
        updateForeground(state)
    }

    // ---- Foreground: keeps playback alive while another app (e.g. maps) is on screen ----

    private var isForeground = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON) {
            // Started via startForegroundService: must enter foreground even if nothing plays
            if (!isForeground) {
                enterForeground()
                if (!player.isPlaying) leaveForeground(remove = true)
            }
            MediaButtonReceiver.handleIntent(session, intent)
        }
        return START_NOT_STICKY
    }

    private fun updateForeground(state: Int) {
        when (state) {
            STATE_PLAYING, STATE_BUFFERING ->
                if (!isForeground) enterForeground()
                else notificationManager().notify(NOTIFICATION_ID, buildNotification())
            STATE_PAUSED -> if (isForeground) {
                leaveForeground(remove = false)
                notificationManager().notify(NOTIFICATION_ID, buildNotification())
            }
            else -> if (isForeground) leaveForeground(remove = true)
        }
    }

    private fun enterForeground() {
        try {
            ContextCompat.startForegroundService(applicationContext, Intent(applicationContext, MusicService::class.java))
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            isForeground = true
        } catch (e: Exception) {
            DebugLog.e("Audio: cannot enter foreground", e)
        }
    }

    private fun leaveForeground(remove: Boolean) {
        ServiceCompat.stopForeground(
            this,
            if (remove) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH
        )
        isForeground = false
        if (remove) stopSelf()
    }

    private fun notificationManager() = getSystemService(NotificationManager::class.java)

    private fun buildNotification(): Notification {
        val md = session.controller.metadata
        return NotificationCompat.Builder(this, PlaybackSupport.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play)
            .setContentTitle(md?.getString(METADATA_KEY_TITLE) ?: "YouTube AA")
            .setContentText(md?.getString(METADATA_KEY_ARTIST))
            .setContentIntent(session.controller.sessionActivity)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setMediaSession(session.sessionToken))
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isForeground) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        scope.cancel()
        session.release()
        player.release()
    }
}
