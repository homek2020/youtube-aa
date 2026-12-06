package dev.youtubeaa.api

import dev.youtubeaa.DebugLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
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
            pickAudio(streams.filter { it.isUrl })?.content
        }.onFailure { DebugLog.e("NewPipe failed for $videoId", it) }.getOrNull()
    }

    /**
     * Many videos now carry auto-dubbed tracks next to the original one. Prefer the track YouTube
     * marks as original; fall back to untagged tracks (videos with a single language).
     */
    private fun pickAudio(all: List<AudioStream>): AudioStream? {
        if (all.isEmpty()) return null
        val original = all.filter { it.audioTrackType == AudioTrackType.ORIGINAL }
            .ifEmpty { all.filter { it.audioTrackType == null } }
            .ifEmpty { all }
        val tracks = all.mapNotNull { s -> s.audioTrackName?.let { "$it(${s.audioTrackType})" } }.distinct()
        if (tracks.size > 1) DebugLog.d("Audio tracks: ${tracks.joinToString()}")
        return original.filter { it.format == MediaFormat.M4A }.maxByOrNull { it.averageBitrate }
            ?: original.maxByOrNull { it.averageBitrate }
    }

    /**
     * What the player needs for one video. A DASH manifest is built for each separate stream
     * when possible: plain progressive requests of YouTube's video-only files often come
     * without a usable index, which leaves the player without duration and seeking.
     */
    data class VideoStreams(
        val videoUrl: String,
        val videoManifest: String?,
        val audioUrl: String?,
        val audioManifest: String?,
        val height: Int,
        val durationMs: Long
    )

    suspend fun getVideoStreams(videoId: String, maxHeight: Int = 720): VideoStreams? = withContext(Dispatchers.IO) {
        init()
        runCatching {
            val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            val durationSec = extractor.length

            fun progressive(s: Stream) = s.isUrl && s.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
            fun manifest(s: Stream): String? {
                val itag = s.itagItem ?: return null
                return runCatching {
                    YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(s.content, itag, durationSec)
                }.onFailure { DebugLog.e("DASH manifest failed for itag ${itag.id}", it) }.getOrNull()
            }

            // H.264 decodes in hardware on practically every phone
            val videoOnly = extractor.videoOnlyStreams
                .filter { progressive(it) && it.height in 1..maxHeight && it.codec?.startsWith("avc1") == true }
                .maxByOrNull { it.height }
            val audio = pickAudio(extractor.audioStreams.filter { progressive(it) })

            val result = if (videoOnly != null && audio != null) {
                VideoStreams(
                    videoUrl = videoOnly.content,
                    videoManifest = manifest(videoOnly),
                    audioUrl = audio.content,
                    audioManifest = manifest(audio),
                    height = videoOnly.height,
                    durationMs = durationSec * 1000
                )
            } else {
                extractor.videoStreams
                    .filter { progressive(it) && !it.isVideoOnly }
                    .maxByOrNull { it.height }
                    ?.let { VideoStreams(it.content, null, null, null, it.height, durationSec * 1000) }
            }
            DebugLog.d(
                "NewPipe video $videoId: ${result?.height ?: "none"}p, ${durationSec}s" +
                    (if (result?.audioUrl != null) " + separate audio" else "") +
                    (if (result?.videoManifest != null) ", DASH" else ", progressive") +
                    (audio?.audioTrackName?.let { ", audio: $it" } ?: "")
            )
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
