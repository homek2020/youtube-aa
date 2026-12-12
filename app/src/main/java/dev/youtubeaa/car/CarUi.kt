package dev.youtubeaa.car

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import dev.youtubeaa.R
import dev.youtubeaa.api.VideoItem
import kotlin.math.roundToInt

/**
 * Everything drawn on the car surface: a YouTube-style home grid and a full-screen player
 * whose controls float over the picture. Touches come from the host as surface clicks and
 * are replayed into this view tree as synthetic touch events.
 */
@SuppressLint("ViewConstructor")
class CarUi(
    context: Context,
    private val model: BrowseModel
) : FrameLayout(context) {

    private enum class Mode { GRID, PLAYER }

    private var mode = Mode.GRID
    private var shownSerial = -1
    private var safeBottom = 0

    // Layers, bottom to top
    private val browse = LinearLayout(context)
    private val videoBox = FrameLayout(context)
    private val controls = FrameLayout(context)

    private val playerView = LayoutInflater.from(context).inflate(R.layout.car_player_view, null) as PlayerView
    private val miniTouch = View(context)

    private val tabs = mutableMapOf<BrowseModel.Tab, TextView>()
    private val grid = RecyclerView(context)
    private val gridLayout = GridLayoutManager(context, 3)
    private val adapter = GridAdapter()

    private val titleText = TextView(context)
    private val playButton = ImageView(context)
    private val statusText = TextView(context)
    private val timeText = TextView(context)
    private val seekLine = SeekLine(context)
    private val seekBubble = TextView(context)
    private val syncText = TextView(context)

    private var controlsShown = false
    private var lastTapAt = 0L
    private var lastTapZone = 0
    private var controlsBeforeTap = false

    private val hideControls = Runnable { setControlsShown(false) }
    private val hideBubble = Runnable { seekBubble.visibility = GONE }
    private val ticker = object : Runnable {
        override fun run() {
            updateProgress()
            if (mode == Mode.PLAYER && controlsShown) postDelayed(this, 500)
        }
    }

    private val onPlaybackChanged: () -> Unit = { onPlayback() }

    init {
        setBackgroundColor(BG)
        buildBrowse()
        buildVideoBox()
        buildControls()
        addView(browse, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(videoBox, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(controls, LayoutParams(MATCH_PARENT, MATCH_PARENT))

        model.onChanged = { refreshGrid() }
        VideoPlayback.addListener(onPlaybackChanged)
        shownSerial = VideoPlayback.playSerial
        mode = if (VideoPlayback.current != null) Mode.PLAYER else Mode.GRID
        applyMode()
        refreshGrid()
        model.ensureLoaded()
    }

    fun release() {
        VideoPlayback.removeListener(onPlaybackChanged)
        model.onChanged = null
        removeCallbacks(ticker)
        removeCallbacks(hideControls)
        playerView.player = null
    }

    /** Insets of the area not covered by the host's own buttons; the video ignores them. */
    fun setSafeInsets(left: Int, top: Int, right: Int, bottom: Int) {
        // The host's floating button only takes the top-right corner, so the top rows stay at the
        // very top and just keep clear of that corner instead of losing the whole strip
        browse.setPadding(left, 0, right, 0)
        browse.getChildAt(0).setPaddingRelative(dp(20), dp(10), top.coerceAtLeast(dp(20)), dp(10))
        val panel = controls.getChildAt(0) as ViewGroup
        panel.setPadding(left, 0, right, bottom)
        panel.getChildAt(0).setPaddingRelative(dp(8), dp(8), top.coerceAtLeast(dp(16)), 0)
        safeBottom = bottom
        if (mode == Mode.GRID) applyMode()
    }

    // ---- gestures from the host ----

    fun tap(x: Float, y: Float) {
        if (mode == Mode.PLAYER) {
            val now = SystemClock.uptimeMillis()
            // The top and bottom bars hold buttons, so quick taps there never count as a seek
            val inBars = y < height * 0.2f || y > height * 0.8f
            val zone = when {
                inBars -> 0
                x < width * 0.35f -> -1
                x > width * 0.65f -> 1
                else -> 0
            }
            // YouTube-style double tap on the sides seeks by 10 seconds
            if (zone != 0 && zone == lastTapZone && now - lastTapAt < DOUBLE_TAP_MS) {
                lastTapAt = 0
                VideoPlayback.seekBy(zone * 10_000L)
                showSeekBubble(zone)
                setControlsShown(controlsBeforeTap)
                return
            }
            lastTapAt = now
            lastTapZone = zone
            controlsBeforeTap = controlsShown
            if (!controlsShown) {
                setControlsShown(true)
                return
            }
        }
        dispatchTap(x, y)
    }

    fun scroll(distanceY: Float) {
        if (mode == Mode.GRID) grid.scrollBy(0, distanceY.roundToInt())
    }

    fun fling(velocityY: Float) {
        if (mode == Mode.GRID) grid.fling(0, -velocityY.roundToInt())
    }

    private fun dispatchTap(x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        up.source = InputDevice.SOURCE_TOUCHSCREEN
        dispatchTouchEvent(down)
        dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    // ---- modes ----

    private fun setMode(m: Mode) {
        if (mode == m) return
        mode = m
        applyMode()
    }

    private fun applyMode() {
        val hasVideo = VideoPlayback.current != null
        val lp = videoBox.layoutParams as LayoutParams
        when (mode) {
            Mode.PLAYER -> {
                browse.visibility = GONE
                videoBox.visibility = VISIBLE
                lp.width = MATCH_PARENT
                lp.height = MATCH_PARENT
                lp.gravity = Gravity.NO_GRAVITY
                lp.setMargins(0, 0, 0, 0)
                miniTouch.visibility = GONE
                controls.visibility = VISIBLE
                setControlsShown(true)
            }
            Mode.GRID -> {
                browse.visibility = VISIBLE
                videoBox.visibility = if (hasVideo) VISIBLE else GONE
                lp.width = dp(MINI_W)
                lp.height = dp(MINI_W * 9 / 16)
                lp.gravity = Gravity.BOTTOM or Gravity.END
                lp.setMargins(0, 0, dp(16), dp(16) + safeBottom)
                miniTouch.visibility = VISIBLE
                controls.visibility = GONE
                setControlsShown(false)
            }
        }
        videoBox.layoutParams = lp
        grid.setPadding(grid.paddingLeft, 0, grid.paddingRight, safeBottom + miniReserve())
    }

    private fun miniReserve() = if (mode == Mode.GRID && VideoPlayback.current != null) dp(MINI_W * 9 / 16 + 24) else dp(8)

    private fun setControlsShown(shown: Boolean) {
        controlsShown = shown && mode == Mode.PLAYER
        controls.getChildAt(0).visibility = if (controlsShown) VISIBLE else INVISIBLE
        removeCallbacks(hideControls)
        removeCallbacks(ticker)
        if (controlsShown) {
            updatePlayerTexts()
            post(ticker)
            scheduleHide()
        }
    }

    private fun scheduleHide() {
        removeCallbacks(hideControls)
        if (controlsShown && VideoPlayback.isPlaying) postDelayed(hideControls, HIDE_MS)
    }

    private fun onPlayback() {
        // A new pick (from the grid or from search) opens the player; stopping returns to the grid
        val serial = VideoPlayback.playSerial
        val hasVideo = VideoPlayback.current != null
        if (serial != shownSerial || (!hasVideo && mode == Mode.PLAYER)) {
            shownSerial = serial
            mode = if (hasVideo) Mode.PLAYER else Mode.GRID
            applyMode()
        } else if (mode == Mode.GRID && hasVideo != (videoBox.visibility == VISIBLE)) {
            applyMode()
        }
        updatePlayerTexts()
        if (controlsShown) {
            removeCallbacks(hideControls)
            scheduleHide()
        }
    }

    private fun updatePlayerTexts() {
        val video = VideoPlayback.current
        titleText.text = video?.title.orEmpty()
        playButton.setImageResource(if (VideoPlayback.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val status = VideoPlayback.status
        syncText.text = syncLabel(VideoPlayback.avOffsetMs)
        statusText.text = status.orEmpty()
        statusText.visibility = if (status != null) VISIBLE else GONE
        playButton.visibility = if (VideoPlayback.isBuffering || status == "Загрузка…") INVISIBLE else VISIBLE
        updateProgress()
    }

    private fun updateProgress() {
        val d = VideoPlayback.duration
        val p = VideoPlayback.position
        seekLine.set(
            if (d > 0) p.toFloat() / d else 0f,
            if (d > 0) VideoPlayback.bufferedPosition.toFloat() / d else 0f
        )
        timeText.text = if (d > 0) "${formatTime(p)} / ${formatTime(d)}" else ""
    }

    private fun showSeekBubble(zone: Int) {
        seekBubble.text = if (zone < 0) "«  10 сек." else "10 сек.  »"
        val lp = seekBubble.layoutParams as LayoutParams
        lp.gravity = Gravity.CENTER_VERTICAL or (if (zone < 0) Gravity.START else Gravity.END)
        seekBubble.layoutParams = lp
        seekBubble.visibility = VISIBLE
        removeCallbacks(hideBubble)
        postDelayed(hideBubble, 700)
    }

    // ---- building views ----

    private fun buildBrowse() {
        browse.orientation = LinearLayout.VERTICAL
        browse.setBackgroundColor(BG)

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        bar.addView(logo())
        bar.addView(View(context), LinearLayout.LayoutParams(dp(28), 1))
        for ((tab, label) in listOf(BrowseModel.Tab.HOME to "Главная", BrowseModel.Tab.HISTORY to "История")) {
            val chip = chip(label).apply { setOnClickListener { selectTab(tab) } }
            tabs[tab] = chip
            bar.addView(chip, chipParams())
        }
        browse.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        gridLayout.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (adapter.getItemViewType(position) == TYPE_FOOTER) gridLayout.spanCount else 1
        }
        grid.layoutManager = gridLayout
        grid.adapter = adapter
        grid.clipToPadding = false
        grid.itemAnimator = null
        grid.setPadding(dp(8), 0, dp(8), dp(8))
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = maybeLoadMore()
        })
        grid.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
            val widthDp = (right - left) / resources.displayMetrics.density
            val span = (widthDp / TILE_MIN_DP).toInt().coerceIn(2, 6)
            v.post {
                if (gridLayout.spanCount != span) gridLayout.spanCount = span
                maybeLoadMore()
            }
        }
        browse.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    private fun selectTab(tab: BrowseModel.Tab) {
        val switching = tab != model.tab
        model.select(tab)
        if (switching) grid.scrollToPosition(0)
    }

    private fun maybeLoadMore() {
        val last = gridLayout.findLastVisibleItemPosition()
        if (last >= adapter.itemCount - gridLayout.spanCount * 2) model.loadMore()
    }

    private fun refreshGrid() {
        tabs.forEach { (tab, chip) -> styleChip(chip, tab == model.tab) }
        adapter.notifyDataSetChanged()
    }

    private fun buildVideoBox() {
        videoBox.setBackgroundColor(Color.BLACK)
        playerView.player = VideoPlayback.player()
        videoBox.addView(playerView, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        miniTouch.setOnClickListener { setMode(Mode.PLAYER) }
        videoBox.addView(miniTouch, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun buildControls() {
        // Full-screen scrim; tapping empty space hides the controls like on YouTube
        val panel = FrameLayout(context).apply {
            setBackgroundColor(0x80000000.toInt())
            setOnClickListener { setControlsShown(false) }
        }

        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), 0)
        }
        top.addView(iconButton(R.drawable.ic_collapse, 32) { setMode(Mode.GRID) })
        titleText.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        top.addView(titleText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        // Lip sync: shift the picture against the sound in small steps; remembered between drives
        top.addView(syncButton("−") { VideoPlayback.shiftAvOffset(-VideoPlayback.AV_STEP_MS) })
        syncText.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minWidth = dp(128)
        }
        top.addView(syncText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        top.addView(syncButton("+") { VideoPlayback.shiftAvOffset(VideoPlayback.AV_STEP_MS) })
        panel.addView(top, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        val center = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        center.addView(iconButton(R.drawable.ic_skip_previous, 56) { VideoPlayback.previous(); scheduleHide() })
        center.addView(View(context), LinearLayout.LayoutParams(dp(40), 1))
        playButton.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66000000)
            }
            setImageResource(R.drawable.ic_play)
            setOnClickListener { VideoPlayback.togglePlay(); scheduleHide() }
        }
        center.addView(playButton, LinearLayout.LayoutParams(dp(104), dp(104)))
        center.addView(View(context), LinearLayout.LayoutParams(dp(40), 1))
        center.addView(iconButton(R.drawable.ic_skip_next, 56) { VideoPlayback.next(); scheduleHide() })
        panel.addView(center, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        statusText.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            visibility = GONE
        }
        panel.addView(statusText, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER).apply {
            topMargin = dp(140)
        })

        val bottom = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(8))
        }
        timeText.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        bottom.addView(timeText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        seekLine.onSeek = { f -> VideoPlayback.seekToFraction(f); updateProgress(); scheduleHide() }
        bottom.addView(seekLine, LinearLayout.LayoutParams(MATCH_PARENT, dp(36)))
        panel.addView(bottom, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        controls.addView(panel, LayoutParams(MATCH_PARENT, MATCH_PARENT))

        seekBubble.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(24), dp(14), dp(24), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0x99000000.toInt())
            }
            visibility = GONE
        }
        controls.addView(seekBubble, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(64)
            rightMargin = dp(64)
        })
    }

    private fun logo(): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val badge = ImageView(context).apply {
            setImageResource(R.drawable.ic_play)
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(YT_RED)
            }
        }
        addView(badge, LinearLayout.LayoutParams(dp(34), dp(24)))
        addView(TextView(context).apply {
            text = "YouTube"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            letterSpacing = -0.03f
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(4) })
    }

    private fun chip(label: String, icon: Int? = null) = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(8), dp(16), dp(8))
        if (icon != null) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = dp(6)
        }
        styleChip(this, false)
    }

    private fun chipParams() = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(12) }

    private fun styleChip(chip: TextView, selected: Boolean) {
        chip.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(if (selected) Color.WHITE else CHIP_BG)
        }
        val fg = if (selected) Color.BLACK else Color.WHITE
        chip.setTextColor(fg)
        chip.compoundDrawablesRelative.filterNotNull().forEach { it.mutate().setTint(fg) }
    }

    private fun syncButton(label: String, onClick: () -> Unit) = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x66000000)
        }
        setOnClickListener { onClick(); scheduleHide() }
        layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { leftMargin = dp(4); rightMargin = dp(4) }
    }

    private fun syncLabel(ms: Int) = when {
        ms == 0 -> "Синхр. 0 мс"
        ms > 0 -> "Видео +$ms мс"
        else -> "Видео −${-ms} мс"
    }

    private fun iconButton(res: Int, sizeDp: Int, onClick: () -> Unit) = ImageView(context).apply {
        setImageResource(res)
        scaleType = ImageView.ScaleType.FIT_CENTER
        val pad = dp(12)
        setPadding(pad, pad, pad, pad)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp) + pad * 2, dp(sizeDp) + pad * 2)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    // ---- grid ----

    private inner class GridAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val items: List<VideoItem> get() = model.current.items

        override fun getItemCount() = items.size + 1

        override fun getItemViewType(position: Int) = if (position < items.size) TYPE_TILE else TYPE_FOOTER

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == TYPE_TILE) TileHolder(parent.context) else FooterHolder(parent.context)

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is TileHolder -> holder.bind(items[position])
                is FooterHolder -> holder.bind(model.current)
            }
        }
    }

    private inner class TileHolder(ctx: Context) : RecyclerView.ViewHolder(LinearLayout(ctx)) {
        private val thumb = ImageView(ctx)
        private val badge = TextView(ctx)
        private val title = TextView(ctx)
        private val meta = TextView(ctx)
        private var item: VideoItem? = null

        init {
            val root = itemView as LinearLayout
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(dp(8), dp(8), dp(8), dp(16))
            root.layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            root.setOnClickListener { item?.let { play(it) } }

            val box = AspectFrame(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(CHIP_BG)
                }
                clipToOutline = true
            }
            thumb.scaleType = ImageView.ScaleType.CENTER_CROP
            box.addView(thumb, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            badge.apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(0xCC000000.toInt())
                }
            }
            box.addView(badge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(6), dp(6))
            })
            root.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            title.apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            root.addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
            meta.apply {
                setTextColor(SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            root.addView(meta, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        }

        fun bind(v: VideoItem) {
            item = v
            title.text = v.title.ifBlank { "Без названия" }
            meta.text = listOf(v.channel, v.views).filter { it.isNotBlank() }.joinToString(" • ")
            badge.text = v.duration
            badge.visibility = if (v.duration.isBlank()) GONE else VISIBLE
            val url = v.thumbnailUrl.let { if (it.startsWith("//")) "https:$it" else it }
                .ifBlank { "https://i.ytimg.com/vi/${v.videoId}/hqdefault.jpg" }
            thumb.load(url) {
                crossfade(true)
                placeholder(ColorDrawable(CHIP_BG))
                error(ColorDrawable(CHIP_BG))
            }
        }
    }

    private fun play(v: VideoItem) {
        VideoPlayback.play(v, model.current.items.toList())
    }

    private inner class FooterHolder(ctx: Context) : RecyclerView.ViewHolder(FrameLayout(ctx)) {
        private val spinner = ProgressBar(ctx).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        }
        private val text = TextView(ctx).apply {
            setTextColor(SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
        }

        init {
            val root = itemView as FrameLayout
            root.layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            root.setPadding(0, dp(24), 0, dp(24))
            root.addView(spinner, LayoutParams(dp(40), dp(40), Gravity.CENTER))
            root.addView(text, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }

        fun bind(feed: BrowseModel.Feed) {
            spinner.visibility = if (feed.loading) VISIBLE else GONE
            text.text = when {
                feed.loading -> ""
                feed.error != null -> "${feed.error}. Нажми на вкладку, чтобы повторить"
                feed.loaded && feed.items.isEmpty() -> "Здесь пока пусто"
                else -> ""
            }
            text.visibility = if (text.text.isNullOrEmpty()) GONE else VISIBLE
        }
    }

    /** Keeps 16:9 like YouTube thumbnails. */
    private class AspectFrame(ctx: Context) : FrameLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(w * 9 / 16, MeasureSpec.EXACTLY)
            )
        }
    }

    /** Red YouTube progress line with buffered part and a scrubber dot; tap to seek. */
    private class SeekLine(ctx: Context) : View(ctx) {
        var onSeek: ((Float) -> Unit)? = null
        private var played = 0f
        private var buffered = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = ctx.resources.displayMetrics.density

        fun set(played: Float, buffered: Float) {
            this.played = played.coerceIn(0f, 1f)
            this.buffered = buffered.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val r = 7 * density
            val left = r
            val right = width - r
            val cy = height / 2f
            val h = 4 * density
            val span = right - left
            paint.color = 0x4DFFFFFF
            canvas.drawRect(left, cy - h / 2, right, cy + h / 2, paint)
            paint.color = 0x80FFFFFF.toInt()
            canvas.drawRect(left, cy - h / 2, left + span * buffered, cy + h / 2, paint)
            paint.color = YT_RED
            canvas.drawRect(left, cy - h / 2, left + span * played, cy + h / 2, paint)
            canvas.drawCircle(left + span * played, cy, r, paint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP && width > 0) {
                val r = 7 * density
                onSeek?.invoke(((event.x - r) / (width - 2 * r)).coerceIn(0f, 1f))
            }
            return true
        }
    }

    companion object {
        private const val TYPE_TILE = 0
        private const val TYPE_FOOTER = 1
        private const val TILE_MIN_DP = 270f
        private const val MINI_W = 288
        private const val HIDE_MS = 4_000L
        private const val DOUBLE_TAP_MS = 450L
        private val BG = Color.parseColor("#0F0F0F")
        private val CHIP_BG = Color.parseColor("#272727")
        private val SECONDARY = Color.parseColor("#AAAAAA")
        private val YT_RED = Color.parseColor("#FF0000")

        fun formatTime(ms: Long): String {
            val s = ms / 1000
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
        }
    }
}
