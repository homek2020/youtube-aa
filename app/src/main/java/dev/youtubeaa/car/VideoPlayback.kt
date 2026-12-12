package dev.youtubeaa.car

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoSize
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.MediaSource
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
import java.io.ByteArrayInputStream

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
    /** From the player, or from YouTube's metadata while the player doesn't know it yet. */
    val duration: Long get() = exo?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: knownDurationMs
    private var knownDurationMs = 0L
    /** Bumped on every user pick, so the car UI can open the player even for the same video. */
    var playSerial = 0
        private set

    fun seekToFraction(fraction: Float) {
        val d = duration
        if (d > 0) exo?.seekTo((d * fraction.coerceIn(0f, 1f)).toLong())
    }

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        avOffsetMs = prefs().getInt(KEY_AV_OFFSET, 0)
        offsetUs = avOffsetMs * 1000L
    }

    // ---- audio/video sync ----
    // The car buffers sound and picture differently, so lip sync can be off by a fraction of a
    // second. The video follows the audio clock; shifting that clock for the video delays
    // (positive) or advances (negative) the picture against the sound.

    /** How much later than the sound the picture is shown, in ms. */
    var avOffsetMs = 0
        private set
    @Volatile private var offsetUs = 0L
    const val AV_STEP_MS = 50
    private const val AV_MAX_MS = 1500
    private const val KEY_AV_OFFSET = "av_offset_ms"

    fun shiftAvOffset(deltaMs: Int) {
        avOffsetMs = (avOffsetMs + deltaMs).coerceIn(-AV_MAX_MS, AV_MAX_MS)
        offsetUs = avOffsetMs * 1000L
        prefs().edit().putInt(KEY_AV_OFFSET, avOffsetMs).apply()
        DebugLog.d("A/V offset $avOffsetMs ms")
        notifyChanged()
    }

    private fun prefs() = appContext.getSharedPreferences("playback", Context.MODE_PRIVATE)

    /** Audio renderer whose clock (which the video follows) runs offsetUs behind the real sound. */
    private class SyncedRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
        override fun buildAudioRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            audioSink: AudioSink,
            eventHandler: Handler,
            eventListener: AudioRendererEventListener,
            out: ArrayList<Renderer>
        ) {
            out.add(object : MediaCodecAudioRenderer(
                context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, audioSink
            ) {
                override fun getPositionUs(): Long = super.getPositionUs() - offsetUs
            })
        }
    }

    fun player(): ExoPlayer = exo ?: ExoPlayer.Builder(appContext, SyncedRenderersFactory(appContext))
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

        // These two tell whether a "no picture in the car" problem is decoding or drawing
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0) DebugLog.d("Video size ${videoSize.width}x${videoSize.height}")
        }

        override fun onRenderedFirstFrame() {
            DebugLog.d("First video frame rendered (seekable=${exo?.isCurrentMediaItemSeekable}, duration=${duration / 1000}s)")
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
        val d = duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        if (!p.isCurrentMediaItemSeekable) DebugLog.d("Seek on a non-seekable stream")
        p.seekTo((p.currentPosition + ms).coerceIn(0, d))
    }

    private fun load() {
        val video = current ?: return
        val p = player()
        p.stop()
        status = "Загрузка…"
        knownDurationMs = 0
        notifyChanged()
        VideoPlaybackService.start(appContext, video.title)

        loadJob?.cancel()
        loadJob = scope.launch {
            val streams = StreamExtractor.getVideoStreams(video.videoId)
            if (streams == null) {
                fail("Не удалось получить видео")
                return@launch
            }
            knownDurationMs = streams.durationMs
            val videoSource = mediaSource(streams.videoUrl, streams.videoManifest)
            val source = streams.audioUrl
                ?.let { MergingMediaSource(true, videoSource, mediaSource(it, streams.audioManifest)) }
                ?: videoSource
            p.setMediaSource(source)
            p.prepare()
            p.play()
        }
    }

    private val httpFactory = DefaultHttpDataSource.Factory()

    /** DASH (seekable, known length) when a manifest could be built, plain progressive otherwise. */
    private fun mediaSource(url: String, manifest: String?): MediaSource {
        if (manifest != null) {
            runCatching {
                val parsed = DashManifestParser().parse(Uri.parse(url), ByteArrayInputStream(manifest.toByteArray()))
                return DashMediaSource.Factory(httpFactory).createMediaSource(
                    parsed,
                    MediaItem.Builder().setUri(url).setMimeType(MimeTypes.APPLICATION_MPD).build()
                )
            }.onFailure { DebugLog.e("DASH source failed, using progressive", it) }
        }
        return ProgressiveMediaSource.Factory(httpFactory).createMediaSource(MediaItem.fromUri(url))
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
