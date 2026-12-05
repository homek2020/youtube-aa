package dev.youtubeaa.car

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import dev.youtubeaa.DebugLog
import dev.youtubeaa.PlaybackSupport
import dev.youtubeaa.api.StreamExtractor
import dev.youtubeaa.api.VideoItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Process-wide video player. It outlives the car screen, so opening maps keeps the sound
 * going and coming back shows the picture again.
 */
object VideoPlayback {

    private lateinit var appContext: Context
    private var exo: ExoPlayer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null
    private val listeners = mutableSetOf<() -> Unit>()

    /** Shows errors on the car screen while a car session is attached. */
    var onError: ((String) -> Unit)? = null

    private var queue: List<VideoItem> = emptyList()
    private var index = -1
    val current: VideoItem? get() = queue.getOrNull(index)

    /** Loading/error text for the overlay; null when there is nothing to report. */
    var status: String? = null
        private set

    val isPlaying: Boolean get() = exo?.isPlaying == true
    val isBuffering: Boolean get() = exo?.playbackState == Player.STATE_BUFFERING
    val position: Long get() = exo?.currentPosition ?: 0
    val bufferedPosition: Long get() = exo?.bufferedPosition ?: 0
    val duration: Long get() = exo?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
    /** Bumped on every user pick, so the car UI can open the player even for the same video. */
    var playSerial = 0
        private set

    fun seekToFraction(fraction: Float) {
        val d = duration
        if (d > 0) exo?.seekTo((d * fraction.coerceIn(0f, 1f)).toLong())
    }

    fun init(context: Context) {
        if (!::appContext.isInitialized) appContext = context.applicationContext
    }

    fun player(): ExoPlayer = exo ?: ExoPlayer.Builder(appContext)
        .setLoadControl(PlaybackSupport.loadControl())
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true
        )
        .build()
        .also {
            it.addListener(playerListener)
            exo = it
        }

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun notifyChanged() = listeners.toList().forEach { it() }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) status = null
            notifyChanged()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) {
                if (index + 1 < queue.size) next() else VideoPlaybackService.stop(appContext)
            }
            notifyChanged()
        }

        override fun onPlayerError(error: PlaybackException) {
            DebugLog.e("Video player error ${error.errorCodeName}", error)
            fail("Ошибка воспроизведения: ${error.errorCodeName}")
        }
    }

    fun play(video: VideoItem, list: List<VideoItem>) {
        queue = list.ifEmpty { listOf(video) }
        index = queue.indexOfFirst { it.videoId == video.videoId }.coerceAtLeast(0)
        playSerial++
        load()
    }

    fun next() {
        if (index + 1 < queue.size) { index++; load() }
    }

    fun previous() {
        val p = exo ?: return
        if (p.currentPosition > 5_000) p.seekTo(0)
        else if (index > 0) { index--; load() }
    }

    fun togglePlay() {
        val p = exo ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    fun seekBy(ms: Long) {
        val p = exo ?: return
        val duration = p.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + ms).coerceIn(0, duration))
    }

    private fun load() {
        val video = current ?: return
        val p = player()
        p.stop()
        status = "Загрузка…"
        notifyChanged()
        VideoPlaybackService.start(appContext, video.title)

        loadJob?.cancel()
        loadJob = scope.launch {
            val streams = StreamExtractor.getVideoStreams(video.videoId)
            if (streams == null) {
                fail("Не удалось получить видео")
                return@launch
            }
            val factory = ProgressiveMediaSource.Factory(DefaultHttpDataSource.Factory())
            val videoSource = factory.createMediaSource(MediaItem.fromUri(streams.videoUrl))
            val source = streams.audioUrl
                ?.let { MergingMediaSource(videoSource, factory.createMediaSource(MediaItem.fromUri(it))) }
                ?: videoSource
            p.setMediaSource(source)
            p.prepare()
            p.play()
        }
    }

    private fun fail(message: String) {
        status = message
        onError?.invoke(message)
        notifyChanged()
    }

    fun stop() {
        loadJob?.cancel()
        exo?.stop()
        exo?.clearMediaItems()
        queue = emptyList()
        index = -1
        status = null
        if (::appContext.isInitialized) VideoPlaybackService.stop(appContext)
        notifyChanged()
    }

    /** Called when the car screen goes away: keep playing if something is on, otherwise free everything. */
    fun releaseIfIdle() {
        if (isPlaying) return
        stop()
        exo?.release()
        exo = null
    }
}
