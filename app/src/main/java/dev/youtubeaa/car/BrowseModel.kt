package dev.youtubeaa.car

import dev.youtubeaa.DebugLog
import dev.youtubeaa.api.InnertubeClient
import dev.youtubeaa.api.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Feed state for the car grid; lives as long as the car session, so returning from maps doesn't reload. */
class BrowseModel(private val api: InnertubeClient, private val scope: CoroutineScope) {

    enum class Tab { HOME, HISTORY }

    class Feed {
        val items = mutableListOf<VideoItem>()
        var continuation: String? = null
        var loading = false
        var loaded = false
        var error: String? = null
    }

    private val feeds = mapOf(Tab.HOME to Feed(), Tab.HISTORY to Feed())

    var tab = Tab.HOME
        private set

    val current: Feed get() = feeds.getValue(tab)

    var onChanged: (() -> Unit)? = null

    /** Switches tabs; tapping the active tab again reloads it. */
    fun select(newTab: Tab) {
        if (newTab == tab) {
            refresh()
        } else {
            tab = newTab
            // History changes while you watch, so it is fetched fresh every time it is opened
            if (newTab == Tab.HISTORY && !current.loading) refresh() else {
                onChanged?.invoke()
                ensureLoaded()
            }
        }
    }

    fun ensureLoaded() {
        val f = current
        if (!f.loaded && !f.loading) load(tab, null)
    }

    fun loadMore() {
        val f = current
        val token = f.continuation ?: return
        if (!f.loading) load(tab, token)
    }

    private fun refresh() {
        val f = current
        if (f.loading) return
        f.items.clear()
        f.continuation = null
        f.loaded = false
        f.error = null
        load(tab, null)
    }

    private fun load(which: Tab, token: String?) {
        val f = feeds.getValue(which)
        f.loading = true
        onChanged?.invoke()
        scope.launch {
            try {
                val page = when (which) {
                    Tab.HOME -> api.getHomeFeed(token)
                    Tab.HISTORY -> api.getHistoryFeed(token)
                }
                val known = f.items.mapTo(HashSet()) { it.videoId }
                f.items += page.items.filter { known.add(it.videoId) }
                f.continuation = page.continuation.takeIf { page.items.isNotEmpty() }
                f.error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.e("Car grid $which failed", e)
                f.error = "Не удалось загрузить"
                f.continuation = null
            } finally {
                f.loading = false
                f.loaded = true
            }
            onChanged?.invoke()
        }
    }
}
