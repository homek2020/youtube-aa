package dev.youtubeaa.car

import android.app.Presentation
import android.graphics.Color
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.TextView
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.youtubeaa.DebugLog
import dev.youtubeaa.api.StreamExtractor
import dev.youtubeaa.api.VideoItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Plays video onto the surface Android Auto gives navigation apps.
 * The surface is wrapped in a VirtualDisplay so a regular PlayerView can letterbox the video.
 */
class CarVideoPlayer(private val carContext: CarContext) : SurfaceCallback {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null

    private val dataSourceFactory = DefaultHttpDataSource.Factory()

    val exo: ExoPlayer = ExoPlayer.Builder(carContext)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true
        )
        .build()

    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var root: FrameLayout? = null
    private var overlay: TextView? = null
    private var surfaceSize = 0 to 0

    private var queue: List<VideoItem> = emptyList()
    private var index = -1
    val current: VideoItem? get() = queue.getOrNull(index)

    /** Called whenever play state changes so the screen can swap its play/pause icon. */
    var onStateChanged: (() -> Unit)? = null

    init {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateOverlay()
                onStateChanged?.invoke()
            }

            override fun onPlaybackStateChanged(state: Int) {
                updateOverlay()
                if (state == Player.STATE_ENDED) next()
            }

            override fun onPlayerError(error: PlaybackException) {
                DebugLog.e("Car video player error ${error.errorCodeName}", error)
                toast("Ошибка воспроизведения: ${error.errorCodeName}")
                updateOverlay("Ошибка: ${error.errorCodeName}")
            }
        })
    }

    // ---- Playback ----

    fun play(video: VideoItem, list: List<VideoItem>) {
        queue = list.ifEmpty { listOf(video) }
        index = queue.indexOfFirst { it.videoId == video.videoId }.coerceAtLeast(0)
        load()
    }

    fun next() {
        if (index + 1 < queue.size) { index++; load() }
    }

    fun previous() {
        if (exo.currentPosition > 5_000) exo.seekTo(0)
        else if (index > 0) { index--; load() }
    }

    fun togglePlay() {
        if (exo.isPlaying) exo.pause() else exo.play()
    }

    fun seekBy(ms: Long) {
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        exo.seekTo((exo.currentPosition + ms).coerceIn(0, duration))
    }

    val isPlaying: Boolean get() = exo.isPlaying

    private fun load() {
        val video = current ?: return
        exo.stop()
        updateOverlay("Загрузка…")
        onStateChanged?.invoke()

        loadJob?.cancel()
        loadJob = scope.launch {
            val streams = StreamExtractor.getVideoStreams(video.videoId)
            if (streams == null) {
                toast("Не удалось получить видео")
                updateOverlay("Не удалось получить видео")
                return@launch
            }
            val factory = ProgressiveMediaSource.Factory(dataSourceFactory)
            val videoSource = factory.createMediaSource(MediaItem.fromUri(streams.videoUrl))
            val source = streams.audioUrl
                ?.let { MergingMediaSource(videoSource, factory.createMediaSource(MediaItem.fromUri(it))) }
                ?: videoSource
            exo.setMediaSource(source)
            exo.prepare()
            exo.play()
        }
    }

    // ---- Surface ----

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        releaseDisplay()
        surfaceSize = container.width to container.height
        DebugLog.d("Car surface ${container.width}x${container.height} @${container.dpi}dpi")

        val display = carContext.getSystemService(DisplayManager::class.java).createVirtualDisplay(
            "YouTubeAA-video", container.width, container.height, container.dpi, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        )
        virtualDisplay = display

        presentation = Presentation(carContext, display.display).apply {
            val ctx = context
            val playerView = PlayerView(ctx).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(Color.BLACK)
                setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                setKeepContentOnPlayerReset(true)
                player = exo
            }
            val text = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
                maxLines = 3
            }
            val frame = FrameLayout(ctx).apply {
                setBackgroundColor(Color.BLACK)
                addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(text, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                    setMargins(48, 0, 48, 48)
                })
            }
            root = frame
            overlay = text
            setContentView(frame)
            show()
        }
        updateOverlay()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        val (w, h) = surfaceSize
        if (w == 0 || visibleArea.isEmpty) return
        root?.setPadding(visibleArea.left, visibleArea.top, w - visibleArea.right, h - visibleArea.bottom)
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) = releaseDisplay()

    override fun onClick(x: Float, y: Float) = togglePlay()

    private fun releaseDisplay() {
        presentation?.dismiss()
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null
        root = null
        overlay = null
    }

    // ---- Overlay text (shown whenever the video isn't playing) ----

    private fun updateOverlay(status: String? = null) {
        val text = overlay ?: return
        if (exo.isPlaying && status == null) {
            text.text = ""
            return
        }
        val video = current
        text.text = when {
            video == null -> "Нажми «Видео» и выбери ролик"
            status != null -> "${video.title}\n$status"
            exo.playbackState == Player.STATE_BUFFERING -> "${video.title}\nЗагрузка…"
            else -> "${video.title}\n${video.channel}"
        }
    }

    private fun toast(msg: String) = CarToast.makeText(carContext, msg, CarToast.LENGTH_LONG).show()

    fun release() {
        scope.cancel()
        releaseDisplay()
        exo.release()
    }
}
