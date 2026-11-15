package dev.youtubeaa.debug

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import dev.youtubeaa.DebugLog
import dev.youtubeaa.media.MusicService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Talks to MusicService the same way Android Auto does: MediaBrowser + MediaController. */
class BrowserConnection(private val context: Context) {

    companion object {
        const val SEARCH_KEY = "__search__"
    }

    private var browser: MediaBrowserCompat? = null
    private var controller: MediaControllerCompat? = null
    private var searchParentId: String? = null

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    /** parentId → items; a missing key means "still loading". */
    private val _children = MutableStateFlow<Map<String, List<MediaItem>>>(emptyMap())
    val children: StateFlow<Map<String, List<MediaItem>>> = _children

    private val _metadata = MutableStateFlow<MediaMetadataCompat?>(null)
    val metadata: StateFlow<MediaMetadataCompat?> = _metadata

    private val _playbackState = MutableStateFlow<PlaybackStateCompat?>(null)
    val playbackState: StateFlow<PlaybackStateCompat?> = _playbackState

    fun connect() {
        if (browser != null) return
        browser = MediaBrowserCompat(
            context, ComponentName(context, MusicService::class.java), connectionCallback, null
        ).also { it.connect() }
    }

    fun disconnect() {
        controller?.unregisterCallback(controllerCallback)
        browser?.disconnect()
        browser = null
        controller = null
        _connected.value = false
    }

    fun subscribe(parentId: String) {
        val b = browser ?: return
        b.unsubscribe(parentId)
        b.subscribe(parentId, subscriptionCallback)
    }

    fun refresh(parentId: String) {
        _children.update { it - parentId }
        controller?.transportControls?.sendCustomAction(
            MusicService.ACTION_REFRESH,
            Bundle().apply { putString(MusicService.EXTRA_PARENT_ID, parentId) }
        )
    }

    fun search(query: String) {
        val b = browser ?: return
        searchParentId?.let { b.unsubscribe(it) }
        _children.update { it - SEARCH_KEY }
        DebugLog.d("Search: \"$query\"")

        b.search(query, null, object : MediaBrowserCompat.SearchCallback() {
            override fun onSearchResult(query: String, extras: Bundle?, items: List<MediaItem>) {
                _children.update { it + (SEARCH_KEY to items) }
                // Subscribe to the cached search section so "load more" updates arrive
                val id = MusicService.SEARCH_PREFIX + query
                searchParentId = id
                if (items.isNotEmpty()) b.subscribe(id, subscriptionCallback)
            }

            override fun onError(query: String, extras: Bundle?) {
                DebugLog.e("Search failed for \"$query\"")
                _children.update { it + (SEARCH_KEY to emptyList()) }
            }
        })
    }

    fun play(mediaId: String) {
        controller?.transportControls?.playFromMediaId(mediaId, null)
    }

    fun playPause() {
        val tc = controller?.transportControls ?: return
        if (_playbackState.value?.state == PlaybackStateCompat.STATE_PLAYING) tc.pause() else tc.play()
    }

    fun next() {
        controller?.transportControls?.skipToNext()
    }

    fun previous() {
        controller?.transportControls?.skipToPrevious()
    }

    private val connectionCallback = object : MediaBrowserCompat.ConnectionCallback() {
        override fun onConnected() {
            val b = browser ?: return
            controller = MediaControllerCompat(context, b.sessionToken).also {
                it.registerCallback(controllerCallback)
                _metadata.value = it.metadata
                _playbackState.value = it.playbackState
            }
            DebugLog.d("Connected to MusicService")
            _connected.value = true
        }

        override fun onConnectionSuspended() {
            DebugLog.e("MusicService connection suspended")
            _connected.value = false
        }

        override fun onConnectionFailed() {
            DebugLog.e("Could not connect to MusicService")
            _connected.value = false
        }
    }

    private val subscriptionCallback = object : MediaBrowserCompat.SubscriptionCallback() {
        override fun onChildrenLoaded(parentId: String, children: List<MediaItem>) {
            val key = if (parentId == searchParentId) SEARCH_KEY else parentId
            _children.update { it + (key to children) }
        }

        override fun onError(parentId: String) {
            DebugLog.e("Failed to load $parentId")
        }
    }

    private val controllerCallback = object : MediaControllerCompat.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadataCompat?) {
            _metadata.value = metadata
        }

        override fun onPlaybackStateChanged(state: PlaybackStateCompat?) {
            _playbackState.value = state
        }
    }
}
