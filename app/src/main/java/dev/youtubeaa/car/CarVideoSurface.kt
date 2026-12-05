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
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.youtubeaa.DebugLog

/**
 * Shows [VideoPlayback] on the surface Android Auto gives navigation apps. The surface is
 * wrapped in a VirtualDisplay so a regular PlayerView can letterbox the video.
 */
class CarVideoSurface(private val carContext: CarContext) : SurfaceCallback {

    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var playerView: PlayerView? = null
    private var root: FrameLayout? = null
    private var overlay: TextView? = null
    private var surfaceSize = 0 to 0

    private val onPlaybackChanged: () -> Unit = { updateOverlay() }

    init {
        VideoPlayback.init(carContext)
        VideoPlayback.addListener(onPlaybackChanged)
        VideoPlayback.onError = { msg -> CarToast.makeText(carContext, msg, CarToast.LENGTH_LONG).show() }
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
    }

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
            val view = PlayerView(ctx).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(Color.BLACK)
                setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                setKeepContentOnPlayerReset(true)
                player = VideoPlayback.player()
            }
            val text = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setShadowLayer(6f, 0f, 0f, Color.BLACK)
                maxLines = 3
            }
            val frame = FrameLayout(ctx).apply {
                setBackgroundColor(Color.BLACK)
                addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(text, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                    setMargins(48, 0, 48, 48)
                })
            }
            playerView = view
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

    override fun onClick(x: Float, y: Float) = VideoPlayback.togglePlay()

    private fun releaseDisplay() {
        // Detach first so the player stops rendering into a surface that is going away
        playerView?.player = null
        playerView = null
        presentation?.dismiss()
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null
        root = null
        overlay = null
    }

    private fun updateOverlay() {
        val text = overlay ?: return
        val video = VideoPlayback.current
        val status = VideoPlayback.status
        text.text = when {
            video == null -> "Нажми «Видео» и выбери ролик"
            status != null -> "${video.title}\n$status"
            VideoPlayback.isPlaying -> ""
            VideoPlayback.isBuffering -> "${video.title}\nЗагрузка…"
            else -> "${video.title}\n${video.channel}"
        }
    }

    fun release() {
        releaseDisplay()
        VideoPlayback.removeListener(onPlaybackChanged)
        VideoPlayback.onError = null
        VideoPlayback.releaseIfIdle()
    }
}
