package dev.youtubeaa.api

import dev.youtubeaa.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response

/** Resolves playable audio URLs via NewPipe Extractor (handles signature/n-param deobfuscation). */
object StreamExtractor {

    private var initialized = false

    @Synchronized
    private fun init() {
        if (!initialized) {
            NewPipe.init(OkHttpDownloader)
            initialized = true
        }
    }

    suspend fun getBestAudioUrl(videoId: String): String? = withContext(Dispatchers.IO) {
        init()
        runCatching {
            val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            val streams = extractor.audioStreams
            DebugLog.d("NewPipe: ${streams.size} audio streams for $videoId")
            streams.maxByOrNull { it.averageBitrate }?.content
        }.onFailure { DebugLog.e("NewPipe failed for $videoId", it) }.getOrNull()
    }

    /** Video URL plus a separate audio URL when YouTube only serves video-only streams. */
    data class VideoStreams(val videoUrl: String, val audioUrl: String?, val height: Int)

    suspend fun getVideoStreams(videoId: String, maxHeight: Int = 720): VideoStreams? = withContext(Dispatchers.IO) {
        init()
        runCatching {
            val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
            extractor.fetchPage()

            fun progressive(s: Stream) = s.isUrl && s.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP

            DebugLog.d("Video-only streams: " + extractor.videoOnlyStreams.joinToString {
                "${it.height}p ${it.codec} ${it.deliveryMethod}"
            }.take(800))

            // H.264 decodes in hardware on practically every phone
            val videoOnly = extractor.videoOnlyStreams
                .filter { progressive(it) && it.height in 1..maxHeight && it.codec?.startsWith("avc1") == true }
                .maxByOrNull { it.height }
            val audio = extractor.audioStreams.filter { progressive(it) }.let { all ->
                all.filter { it.format == MediaFormat.M4A }.maxByOrNull { it.averageBitrate }
                    ?: all.maxByOrNull { it.averageBitrate }
            }

            val result = if (videoOnly != null && audio != null) {
                VideoStreams(videoOnly.content, audio.content, videoOnly.height)
            } else {
                extractor.videoStreams
                    .filter { progressive(it) && !it.isVideoOnly }
                    .maxByOrNull { it.height }
                    ?.let { VideoStreams(it.content, null, it.height) }
            }
            DebugLog.d("NewPipe video $videoId: ${result?.height ?: "none"}p" + if (result?.audioUrl != null) " + separate audio" else "")
            result
        }.onFailure { DebugLog.e("NewPipe video failed for $videoId", it) }.getOrNull()
    }

    private object OkHttpDownloader : Downloader() {
        private val client = OkHttpClient()

        override fun execute(request: Request): Response {
            val builder = okhttp3.Request.Builder().url(request.url())

            request.headers().forEach { (key, values) ->
                builder.removeHeader(key)
                values.forEach { builder.addHeader(key, it) }
            }

            val method = request.httpMethod()
            val body = request.dataToSend()?.toRequestBody()
                ?: if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody() else null
            builder.method(method, body)

            client.newCall(builder.build()).execute().use { response ->
                return Response(
                    response.code,
                    response.message,
                    response.headers.toMultimap(),
                    response.body?.string(),
                    response.request.url.toString()
                )
            }
        }
    }
}
