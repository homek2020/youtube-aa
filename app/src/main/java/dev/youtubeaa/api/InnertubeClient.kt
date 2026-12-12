package dev.youtubeaa.api

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.youtubeaa.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class VideoItem(
    val videoId: String,
    val title: String,
    val channel: String,
    val thumbnailUrl: String,
    val duration: String,
    val views: String = ""
)

/** A single page of results plus an optional token for the next page. */
data class FeedPage(
    val items: List<VideoItem>,
    val continuation: String? // null = no more pages
)

class InnertubeClient(
    private val getToken: suspend () -> String?
) {
    private val http = OkHttpClient()
    private val gson = Gson()
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val VIDEO_KEYS = listOf("tileRenderer", "lockupViewModel", "videoRenderer", "compactVideoRenderer", "gridVideoRenderer")
    private val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private val BASE = "https://www.youtube.com/youtubei/v1"
    private val CLIENT_VERSION = "7.20250120.19.00"

    // ---- Public API ----

    suspend fun getHomeFeed(continuation: String? = null): FeedPage =
        browse("FEwhat_to_watch", continuation)

    suspend fun getSubscriptionsFeed(continuation: String? = null): FeedPage =
        browse("FEsubscriptions", continuation)

    suspend fun getHistoryFeed(continuation: String? = null): FeedPage =
        browse("FEhistory", continuation)

    /** Addresses YouTube uses to record a view (watch history and resume position). */
    class WatchTracking(val playbackUrl: String, val watchtimeUrl: String)

    suspend fun getWatchTracking(videoId: String): WatchTracking? {
        val root = post("player", context().apply { addProperty("videoId", videoId) })
        val t = root.obj("playbackTracking") ?: return null
        val playback = t.obj("videostatsPlaybackUrl")?.str("baseUrl") ?: return null
        val watchtime = t.obj("videostatsWatchtimeUrl")?.str("baseUrl") ?: return null
        return WatchTracking(playback, watchtime)
    }

    /** Signed-in GET for the stats addresses above; returns the HTTP code. */
    suspend fun ping(url: String): Int = withContext(Dispatchers.IO) {
        val token = getToken()
        val req = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (SMART-TV; Linux) AppleWebKit/537.36")
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .build()
        http.newCall(req).execute().use { it.code }
    }

    private suspend fun browse(browseId: String, continuation: String?): FeedPage {
        val root = post("browse", if (continuation == null) browseBody(browseId) else continuationBody(continuation))
        val page = if (continuation == null) parseAnyBrowse(root) else parseContinuation(root)
        return orDeepScan(page, root).also { logIfEmpty("browse $browseId", it, root) }
    }

    /**
     * YouTube keeps moving pages to new layouts (e.g. lockupViewModel). When the known paths
     * find nothing, walk the whole response for anything that looks like a video.
     */
    private fun orDeepScan(page: FeedPage, root: JsonObject): FeedPage {
        if (page.items.isNotEmpty()) return page
        val items = LinkedHashMap<String, VideoItem>()
        var token: String? = null
        fun walk(el: JsonElement) {
            when {
                el.isJsonArray -> el.asJsonArray.forEach { walk(it) }
                el.isJsonObject -> {
                    val o = el.asJsonObject
                    if (VIDEO_KEYS.any { o.has(it) }) {
                        parseVideoRenderer(o)?.let { items.putIfAbsent(it.videoId, it) }
                        return
                    }
                    if (token == null) {
                        token = o.obj("continuationItemRenderer")?.let { findContinuationCommand(it) }
                            ?: o.obj("nextContinuationData")?.str("continuation")
                    }
                    o.entrySet().forEach { (_, v) -> walk(v) }
                }
            }
        }
        walk(root)
        if (items.isNotEmpty()) DebugLog.d("Deep scan found ${items.size} videos")
        return FeedPage(items.values.toList(), token ?: page.continuation)
    }

    private fun findContinuationCommand(el: JsonElement): String? {
        if (el.isJsonArray) return el.asJsonArray.firstNotNullOfOrNull { findContinuationCommand(it) }
        if (!el.isJsonObject) return null
        val o = el.asJsonObject
        o.obj("continuationCommand")?.str("token")?.let { return it }
        return o.entrySet().firstNotNullOfOrNull { (_, v) -> findContinuationCommand(v) }
    }

    suspend fun search(query: String, continuation: String? = null): FeedPage {
        val body = if (continuation == null) {
            context().apply { addProperty("query", query) }
        } else {
            continuationBody(continuation)
        }
        val root = post("search", body)
        val page = if (continuation == null) parseSearchResults(root) else parseContinuation(root)
        return orDeepScan(page, root).also { logIfEmpty("search", it, root) }
    }

    private fun logIfEmpty(what: String, page: FeedPage, root: JsonObject) {
        if (page.items.isNotEmpty()) return
        DebugLog.d("$what: 0 videos parsed. Response head: ${root.toString().take(3000)}")
    }

    // ---- Request builders ----

    private suspend fun context(): JsonObject = JsonObject().apply {
        add("context", JsonObject().apply {
            add("client", JsonObject().apply {
                addProperty("clientName", "TVHTML5")
                addProperty("clientVersion", CLIENT_VERSION)
                addProperty("platform", "TV")
                addProperty("osName", "Other")
                addProperty("hl", "ru")
                addProperty("gl", "RU")
            })
        })
    }

    private suspend fun browseBody(browseId: String) =
        context().apply { addProperty("browseId", browseId) }

    private suspend fun continuationBody(token: String) =
        context().apply { addProperty("continuation", token) }

    private suspend fun post(endpoint: String, body: JsonObject): JsonObject =
        withContext(Dispatchers.IO) {
            val token = getToken()
            if (token == null) DebugLog.d("$endpoint: no access token, request is anonymous")
            val req = Request.Builder()
                .url("$BASE/$endpoint?key=$API_KEY&prettyPrint=false")
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .header("User-Agent", "Mozilla/5.0 (SMART-TV; Linux) AppleWebKit/537.36")
                .header("X-YouTube-Client-Name", "7")
                .header("X-YouTube-Client-Version", CLIENT_VERSION)
                .apply { if (token != null) header("Authorization", "Bearer $token") }
                .build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                DebugLog.d("$endpoint → HTTP ${resp.code}, ${text.length} bytes")
                if (!resp.isSuccessful) DebugLog.e("$endpoint failed: ${text.take(500)}")
                gson.fromJson(text.ifEmpty { "{}" }, JsonObject::class.java)
            }
        }

    // ---- First-page parsers ----

    private fun parseAnyBrowse(root: JsonObject): FeedPage {
        val items = mutableListOf<VideoItem>()

        // Path 1: TV response
        val tvSections = root.obj("contents")
            ?.obj("tvBrowseRenderer")?.obj("content")
            ?.obj("tvSurfaceContentRenderer")?.obj("content")
            ?.obj("sectionListRenderer")

        if (tvSections != null) {
            tvSections.arr("contents")?.let { collectFromSectionList(it, items) }
            return FeedPage(items, extractContinuation(tvSections))
        }

        // Path 2: Web sectionListRenderer
        val webSections = root.obj("contents")?.obj("sectionListRenderer")
        if (webSections != null) {
            webSections.arr("contents")?.let { collectFromSectionList(it, items) }
            return FeedPage(items, extractContinuation(webSections))
        }

        // Path 3: richGridRenderer (web home feed)
        val grid = root.obj("contents")?.obj("richGridRenderer")
        if (grid != null) {
            grid.arr("contents")?.forEach { el ->
                el.asJsonObject.obj("richItemRenderer")?.obj("content")
                    ?.let { parseVideoRenderer(it) }?.let { items.add(it) }
            }
            return FeedPage(items, extractContinuation(grid))
        }

        return FeedPage(items, null)
    }

    private fun parseSearchResults(root: JsonObject): FeedPage {
        val items = mutableListOf<VideoItem>()
        val sectionList = root.obj("contents")?.obj("sectionListRenderer") ?: return FeedPage(items, null)

        sectionList.arr("contents")?.forEach { section ->
            section.asJsonObject.obj("itemSectionRenderer")?.arr("contents")
                ?.forEach { item -> parseVideoRenderer(item.asJsonObject)?.let { items.add(it) } }
        }
        return FeedPage(items, extractContinuation(sectionList))
    }

    // ---- Continuation-page parser ----

    private fun parseContinuation(root: JsonObject): FeedPage {
        val items = mutableListOf<VideoItem>()

        val cc = root.obj("continuationContents") ?: return FeedPage(items, null)

        // Browse continuation
        val sectionCont = cc.obj("sectionListContinuation")
        if (sectionCont != null) {
            sectionCont.arr("contents")?.let { collectFromSectionList(it, items) }
            return FeedPage(items, extractContinuation(sectionCont))
        }

        // Search continuation
        val itemCont = cc.obj("itemSectionContinuation")
        if (itemCont != null) {
            itemCont.arr("contents")
                ?.forEach { item -> parseVideoRenderer(item.asJsonObject)?.let { items.add(it) } }
            return FeedPage(items, extractContinuation(itemCont))
        }

        // Rich grid continuation (home feed)
        val gridCont = cc.obj("richGridContinuation")
        if (gridCont != null) {
            gridCont.arr("contents")?.forEach { el ->
                el.asJsonObject.obj("richItemRenderer")?.obj("content")
                    ?.let { parseVideoRenderer(it) }?.let { items.add(it) }
            }
            return FeedPage(items, extractContinuation(gridCont))
        }

        return FeedPage(items, null)
    }

    // ---- Shared helpers ----

    private fun collectFromSectionList(sections: JsonArray, out: MutableList<VideoItem>) {
        sections.forEach { section ->
            val s = section.asJsonObject
            val shelfContent = s.obj("shelfRenderer")?.obj("content")
            (shelfContent?.obj("horizontalListRenderer")?.arr("items")
                ?: shelfContent?.obj("gridRenderer")?.arr("items")
                ?: shelfContent?.obj("verticalListRenderer")?.arr("items"))
                ?.forEach { item -> parseVideoRenderer(item.asJsonObject)?.let { out.add(it) } }
            s.obj("gridRenderer")?.arr("items")
                ?.forEach { item -> parseVideoRenderer(item.asJsonObject)?.let { out.add(it) } }
            s.obj("itemSectionRenderer")?.arr("contents")
                ?.forEach { item -> parseVideoRenderer(item.asJsonObject)?.let { out.add(it) } }
        }
    }

    private fun extractContinuation(parent: JsonObject): String? =
        parent.arr("continuations")
            ?.firstOrNull()?.asJsonObject
            ?.obj("nextContinuationData")
            ?.str("continuation")

    private fun parseVideoRenderer(obj: JsonObject): VideoItem? {
        obj.obj("tileRenderer")?.let { return parseTileRenderer(it) }
        obj.obj("lockupViewModel")?.let { return parseLockup(it) }

        val r = obj.obj("compactVideoRenderer")
            ?: obj.obj("videoRenderer")
            ?: obj.obj("gridVideoRenderer")
            ?: return null

        val videoId = r.str("videoId") ?: return null
        val title = r.obj("title")?.arr("runs")?.get(0)?.asJsonObject?.str("text")
            ?: r.obj("title")?.str("simpleText") ?: return null
        val channel = r.obj("shortBylineText")?.arr("runs")?.get(0)?.asJsonObject?.str("text")
            ?: r.obj("longBylineText")?.arr("runs")?.get(0)?.asJsonObject?.str("text") ?: ""
        val thumbnail = r.obj("thumbnail")?.arr("thumbnails")
            ?.lastOrNull()?.asJsonObject?.str("url") ?: ""
        val duration = r.obj("lengthText")?.str("simpleText") ?: ""
        val views = r.obj("viewCountText")?.str("simpleText")
            ?: r.obj("shortViewCountText")?.str("simpleText") ?: ""

        return VideoItem(videoId, title, channel, thumbnail, duration, views)
    }

    // TV clients render videos as tiles
    private fun parseTileRenderer(t: JsonObject): VideoItem? {
        val type = t.str("contentType")
        if (type != null && !type.contains("VIDEO")) return null

        val videoId = t.obj("onSelectCommand")?.obj("watchEndpoint")?.str("videoId")
            ?: t.str("contentId") ?: return null

        val header = t.obj("header")?.obj("tileHeaderRenderer")
        val meta = t.obj("metadata")?.obj("tileMetadataRenderer")

        val title = meta?.obj("title")?.text() ?: return null
        val lineTexts = meta?.arr("lines")?.mapNotNull { line ->
            line.asJsonObject.obj("lineRenderer")?.arr("items")
                ?.mapNotNull { it.asJsonObject.obj("lineItemRenderer")?.obj("text")?.text() }
                ?.filter { it.isNotBlank() && it != "•" }
                ?.joinToString(" · ")
        }.orEmpty()

        val thumbnail = header?.obj("thumbnail")?.arr("thumbnails")
            ?.lastOrNull()?.asJsonObject?.str("url") ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        val duration = header?.arr("thumbnailOverlays")?.firstNotNullOfOrNull {
            it.asJsonObject.obj("thumbnailOverlayTimeStatusRenderer")?.obj("text")?.text()
        } ?: ""

        return VideoItem(
            videoId = videoId,
            title = title,
            channel = lineTexts.getOrNull(0) ?: "",
            thumbnailUrl = thumbnail,
            duration = duration,
            views = lineTexts.getOrNull(1) ?: ""
        )
    }

    // Newer layout used for search results and subscriptions
    private fun parseLockup(l: JsonObject): VideoItem? {
        val type = l.str("contentType")
        if (type != null && !type.contains("VIDEO")) return null
        val videoId = l.str("contentId") ?: return null

        val meta = l.obj("metadata")?.obj("lockupMetadataViewModel")
        val title = meta?.obj("title")?.str("content") ?: return null
        val rows = meta.obj("metadata")?.obj("contentMetadataViewModel")?.arr("metadataRows")
            ?.mapNotNull { row ->
                row.asJsonObject.arr("metadataParts")
                    ?.mapNotNull { it.asJsonObject.obj("text")?.str("content") }
                    ?.filter { it.isNotBlank() }
                    ?.joinToString(" • ")
                    ?.takeIf { it.isNotBlank() }
            }.orEmpty()

        val image = l.obj("contentImage")
        val thumbnail = image?.obj("thumbnailViewModel")?.obj("image")?.arr("sources")
            ?.lastOrNull()?.asJsonObject?.str("url")
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        val duration = image?.let { findBadgeText(it) } ?: ""

        return VideoItem(
            videoId = videoId,
            title = title,
            channel = rows.getOrNull(0) ?: "",
            thumbnailUrl = thumbnail,
            duration = duration,
            views = rows.getOrNull(1) ?: ""
        )
    }

    private fun findBadgeText(el: JsonElement): String? {
        if (el.isJsonArray) return el.asJsonArray.firstNotNullOfOrNull { findBadgeText(it) }
        if (!el.isJsonObject) return null
        val o = el.asJsonObject
        o.obj("thumbnailBadgeViewModel")?.str("text")?.takeIf { it.contains(':') }?.let { return it }
        return o.entrySet().firstNotNullOfOrNull { (_, v) -> findBadgeText(v) }
    }

    private fun JsonObject.text(): String? =
        str("simpleText") ?: arr("runs")?.joinToString("") { it.asJsonObject.str("text").orEmpty() }

    private fun JsonObject.obj(key: String) = runCatching { getAsJsonObject(key) }.getOrNull()
    private fun JsonObject.arr(key: String) = runCatching { getAsJsonArray(key) }.getOrNull()
    private fun JsonObject.str(key: String) = runCatching { get(key)?.takeIf { !it.isJsonNull }?.asString }.getOrNull()
}
