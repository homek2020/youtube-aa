package dev.youtubeaa.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.SessionInfo
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.car.app.versioning.CarAppApiLevels
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.youtubeaa.DebugLog
import dev.youtubeaa.R
import dev.youtubeaa.api.FeedPage
import dev.youtubeaa.api.InnertubeClient
import dev.youtubeaa.api.VideoItem
import dev.youtubeaa.auth.AuthManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Registers as a navigation app to get a drawable surface, which we fill with video. */
class VideoCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession(sessionInfo: SessionInfo): Session = VideoSession()
}

class VideoSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        DebugLog.d("Car video session started, car API ${carContext.carAppApiLevel}")
        val auth = AuthManager(carContext.applicationContext)
        val api = InnertubeClient { auth.getValidAccessToken() }
        val model = BrowseModel(api, lifecycleScope)
        val surface = CarVideoSurface(carContext, model) {
            carContext.getCarService(ScreenManager::class.java).push(SearchScreen(carContext, api))
        }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                DebugLog.d("Car video session ended (playing=${VideoPlayback.isPlaying})")
                surface.release()
            }
        })
        return PlayerScreen(carContext, api)
    }
}

private fun CarContext.icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(this, res)).build()

private fun CarContext.iconAction(res: Int, onClick: () -> Unit) =
    Action.Builder().setIcon(icon(res)).setOnClickListener(onClick).build()

private fun CarContext.listLimit(): Int =
    if (carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
        getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
    } else 6

private fun VideoItem.subtitle() = listOf(channel, duration).filter { it.isNotBlank() }.joinToString(" · ")

/** Root screen: the surface shows the grid/player; the template only adds host buttons. */
class PlayerScreen(carContext: CarContext, private val api: InnertubeClient) : Screen(carContext) {

    private var shownPlaying = VideoPlayback.isPlaying
    private val onPlaybackChanged: () -> Unit = {
        // Only the play/pause icon depends on playback; avoid needless template refreshes
        if (carContext.carAppApiLevel < CarAppApiLevels.LEVEL_5 && VideoPlayback.isPlaying != shownPlaying) invalidate()
    }

    init {
        VideoPlayback.addListener(onPlaybackChanged)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = VideoPlayback.removeListener(onPlaybackChanged)
        })
    }

    override fun onGetTemplate(): Template {
        shownPlaying = VideoPlayback.isPlaying
        val builder = NavigationTemplate.Builder()

        if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_5) {
            // Taps reach the surface, so the grid and the player controls are drawn there.
            // The host still requires an action strip: keep it to a single search button.
            builder.setActionStrip(
                ActionStrip.Builder()
                    .addAction(carContext.iconAction(R.drawable.ic_search) {
                        screenManager.push(SearchScreen(carContext, api))
                    })
                    .build()
            )
            // The pan action is what makes the host forward drag/fling gestures (grid scrolling)
            builder.setMapActionStrip(
                ActionStrip.Builder()
                    .addAction(Action.Builder(Action.PAN).setIcon(carContext.icon(R.drawable.ic_pan)).build())
                    .build()
            )
            return builder.build()
        }

        // Older hosts don't deliver taps: fall back to template lists and strip buttons
        builder.setActionStrip(
            ActionStrip.Builder()
                .addAction(
                    Action.Builder()
                        .setTitle("Видео")
                        .setOnClickListener { screenManager.push(MenuScreen(carContext, api)) }
                        .build()
                )
                .addAction(carContext.iconAction(if (shownPlaying) R.drawable.ic_pause else R.drawable.ic_play) {
                    VideoPlayback.togglePlay()
                })
                .addAction(carContext.iconAction(R.drawable.ic_skip_previous) { VideoPlayback.previous() })
                .addAction(carContext.iconAction(R.drawable.ic_skip_next) { VideoPlayback.next() })
                .build()
        )
        if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
            builder.setMapActionStrip(
                ActionStrip.Builder()
                    .addAction(carContext.iconAction(R.drawable.ic_rewind) { VideoPlayback.seekBy(-10_000) })
                    .addAction(carContext.iconAction(R.drawable.ic_forward) { VideoPlayback.seekBy(30_000) })
                    .build()
            )
        }
        return builder.build()
    }
}

class MenuScreen(carContext: CarContext, private val api: InnertubeClient) : Screen(carContext) {

    override fun onGetTemplate(): Template {
        fun browse(title: String, open: () -> Screen) =
            Row.Builder().setTitle(title).setBrowsable(true)
                .setOnClickListener { screenManager.push(open()) }.build()

        val list = ItemList.Builder()
            .addItem(browse("Главная") { VideoListScreen(carContext, "Главная", { api.getHomeFeed(it) }) })
            .addItem(browse("Подписки") { VideoListScreen(carContext, "Подписки", { api.getSubscriptionsFeed(it) }) })
            .addItem(browse("Поиск") { SearchScreen(carContext, api) })
            .build()

        return ListTemplate.Builder()
            .setTitle("YouTube")
            .setHeaderAction(Action.BACK)
            .setSingleList(list)
            .build()
    }
}

/** Paged video list: shows as many rows as the car allows, plus a "more" row. */
class VideoListScreen(
    carContext: CarContext,
    private val title: String,
    private val load: suspend (continuation: String?) -> FeedPage,
    initial: FeedPage? = null
) : Screen(carContext) {

    private val videos = mutableListOf<VideoItem>()
    private var continuation: String? = null
    private var loading = false
    private var error: String? = null
    private var offset = 0

    init {
        if (initial != null) {
            videos += initial.items
            continuation = initial.continuation
        } else {
            fetch(null)
        }
    }

    private fun fetch(token: String?) {
        loading = true
        lifecycleScope.launch {
            try {
                val page = load(token)
                videos += page.items
                continuation = page.continuation.takeIf { page.items.isNotEmpty() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.e("Car list \"$title\" failed", e)
                error = "Не удалось загрузить"
                continuation = null
            }
            loading = false
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK)
        if (loading && offset >= videos.size) return builder.setLoading(true).build()

        val pageSize = (carContext.listLimit() - 1).coerceAtLeast(1)
        val items = ItemList.Builder()
        if (videos.isEmpty()) items.setNoItemsMessage(error ?: "Пусто")

        videos.drop(offset).take(pageSize).forEach { v ->
            val row = Row.Builder()
                .setTitle(v.title.ifBlank { "Без названия" })
                .setOnClickListener {
                    VideoPlayback.play(v, videos.toList())
                    screenManager.popToRoot()
                }
            v.subtitle().takeIf { it.isNotEmpty() }?.let { row.addText(it) }
            items.addItem(row.build())
        }

        if (offset + pageSize < videos.size || continuation != null) {
            items.addItem(
                Row.Builder()
                    .setTitle("Ещё видео →")
                    .setOnClickListener {
                        offset += pageSize
                        if (offset >= videos.size) continuation?.let { fetch(it) }
                        invalidate()
                    }
                    .build()
            )
        }

        return builder.setSingleList(items.build()).build()
    }
}

class SearchScreen(carContext: CarContext, private val api: InnertubeClient) : Screen(carContext) {

    private var query = ""
    private var results: FeedPage? = null
    private var loading = false

    private fun submit(text: String) {
        val q = text.trim()
        if (q.isEmpty()) return
        query = q
        loading = true
        invalidate()
        lifecycleScope.launch {
            results = try {
                api.search(q)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.e("Car search failed", e)
                FeedPage(emptyList(), null)
            }
            loading = false
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val builder = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {}
            override fun onSearchSubmitted(searchText: String) = submit(searchText)
        })
            .setHeaderAction(Action.BACK)
            .setSearchHint("Поиск на YouTube")
            .setShowKeyboardByDefault(results == null && !loading)
        if (query.isNotEmpty()) builder.setInitialSearchText(query)
        if (loading) return builder.setLoading(true).build()

        val page = results ?: return builder.build()
        val q = query
        val pageSize = (carContext.listLimit() - 1).coerceAtLeast(1)
        val items = ItemList.Builder().setNoItemsMessage("Ничего не найдено")

        page.items.take(pageSize).forEach { v ->
            val row = Row.Builder()
                .setTitle(v.title.ifBlank { "Без названия" })
                .setOnClickListener {
                    VideoPlayback.play(v, page.items)
                    screenManager.popToRoot()
                }
            v.subtitle().takeIf { it.isNotEmpty() }?.let { row.addText(it) }
            items.addItem(row.build())
        }
        if (page.items.size > pageSize || page.continuation != null) {
            items.addItem(
                Row.Builder()
                    .setTitle("Все результаты →")
                    .setBrowsable(true)
                    .setOnClickListener {
                        screenManager.push(
                            VideoListScreen(carContext, q, { api.search(q, it) }, initial = page)
                        )
                    }
                    .build()
            )
        }
        return builder.setItemList(items.build()).build()
    }
}
