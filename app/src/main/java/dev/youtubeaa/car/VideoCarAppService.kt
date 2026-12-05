package dev.youtubeaa.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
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
        DebugLog.d("Car video session started")
        val player = CarVideoPlayer(carContext)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = player.release()
        })
        val auth = AuthManager(carContext.applicationContext)
        val api = InnertubeClient { auth.getValidAccessToken() }
        return PlayerScreen(carContext, player, api)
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

/** Full-screen video with controls in the action strips. */
class PlayerScreen(
    carContext: CarContext,
    private val player: CarVideoPlayer,
    private val api: InnertubeClient
) : Screen(carContext) {

    init {
        player.onStateChanged = { invalidate() }
    }

    override fun onGetTemplate(): Template {
        val actions = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Видео")
                    .setOnClickListener { screenManager.push(MenuScreen(carContext, player, api)) }
                    .build()
            )
            .addAction(carContext.iconAction(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play) {
                player.togglePlay()
            })
            .addAction(carContext.iconAction(R.drawable.ic_skip_previous) { player.previous() })
            .addAction(carContext.iconAction(R.drawable.ic_skip_next) { player.next() })
            .build()

        val builder = NavigationTemplate.Builder().setActionStrip(actions)
        if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
            builder.setMapActionStrip(
                ActionStrip.Builder()
                    .addAction(carContext.iconAction(R.drawable.ic_rewind) { player.seekBy(-10_000) })
                    .addAction(carContext.iconAction(R.drawable.ic_forward) { player.seekBy(30_000) })
                    .build()
            )
        }
        return builder.build()
    }
}

class MenuScreen(
    carContext: CarContext,
    private val player: CarVideoPlayer,
    private val api: InnertubeClient
) : Screen(carContext) {

    override fun onGetTemplate(): Template {
        fun browse(title: String, open: () -> Screen) =
            Row.Builder().setTitle(title).setBrowsable(true)
                .setOnClickListener { screenManager.push(open()) }.build()

        val list = ItemList.Builder()
            .addItem(browse("Главная") { VideoListScreen(carContext, player, "Главная", { api.getHomeFeed(it) }) })
            .addItem(browse("Подписки") { VideoListScreen(carContext, player, "Подписки", { api.getSubscriptionsFeed(it) }) })
            .addItem(browse("Поиск") { SearchScreen(carContext, player, api) })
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
    private val player: CarVideoPlayer,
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
                    player.play(v, videos.toList())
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

class SearchScreen(
    carContext: CarContext,
    private val player: CarVideoPlayer,
    private val api: InnertubeClient
) : Screen(carContext) {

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
                    player.play(v, page.items)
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
                            VideoListScreen(carContext, player, q, { api.search(q, it) }, initial = page)
                        )
                    }
                    .build()
            )
        }
        return builder.setItemList(items.build()).build()
    }
}
