package dev.youtubeaa.car

import android.app.Presentation
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import dev.youtubeaa.DebugLog

/**
 * Draws [CarUi] (home grid + full-screen player) on the surface Android Auto gives navigation
 * apps. The surface is wrapped in a VirtualDisplay so regular Android views can render there;
 * the host's touch callbacks are forwarded to the views.
 */
class CarVideoSurface(
    private val carContext: CarContext,
    private val model: BrowseModel
) : SurfaceCallback {

    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var ui: CarUi? = null
    private var surfaceSize = 0 to 0
    private var visibleArea: Rect? = null

    init {
        VideoPlayback.init(carContext)
        VideoPlayback.onError = { msg -> CarToast.makeText(carContext, msg, CarToast.LENGTH_LONG).show() }
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
    }

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface
        DebugLog.d(
            "Car surface ${container.width}x${container.height} @${container.dpi}dpi, " +
                "valid=${surface?.isValid}, car API ${carContext.carAppApiLevel}, host ${carContext.hostInfo?.packageName}"
        )
        if (surface == null) return
        releaseDisplay()
        surfaceSize = container.width to container.height

        try {
            val display = carContext.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "YouTubeAA-video", container.width, container.height, container.dpi, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )
            virtualDisplay = display

            presentation = Presentation(carContext, display.display).apply {
                val view = CarUi(context, model)
                ui = view
                setContentView(view)
                show()
            }
            DebugLog.d("Car UI shown on display ${display.display.displayId}")
        } catch (e: Exception) {
            DebugLog.e("Car UI could not be shown", e)
        }
        visibleArea?.let { applyInsets(it) }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        DebugLog.d("Car visible area $visibleArea")
        this.visibleArea = Rect(visibleArea)
        applyInsets(visibleArea)
    }

    private fun applyInsets(area: Rect) {
        val (w, h) = surfaceSize
        if (w == 0 || area.isEmpty) return
        // Only the controls and the grid avoid the host's buttons; the video stays full-screen
        ui?.setSafeInsets(area.left, area.top, w - area.right, h - area.bottom)
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        DebugLog.d("Car surface destroyed")
        releaseDisplay()
    }

    override fun onClick(x: Float, y: Float) {
        ui?.tap(x, y)
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        ui?.scroll(distanceY)
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        ui?.fling(velocityY)
    }

    private fun releaseDisplay() {
        // Detach first so the player stops rendering into a surface that is going away
        ui?.release()
        ui = null
        presentation?.dismiss()
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null
    }

    fun release() {
        releaseDisplay()
        VideoPlayback.onError = null
        VideoPlayback.releaseIfIdle()
    }
}
