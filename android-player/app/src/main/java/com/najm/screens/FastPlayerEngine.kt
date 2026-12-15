package com.najm.screens

import android.content.Context
import android.net.Uri
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.smoothstreaming.SsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * محرك تشغيل أندرويد حقيقي (Media3 / ExoPlayer) فائق السرعة:
 * - يدعم جميع صيغ الروابط: HLS (.m3u8), DASH (.mpd), SmoothStreaming (.ism),
 *   RTSP, RTMP, MPEG-TS (.ts/.m2ts), FLV, MP4, MKV, WEBM, AAC, MP3 وغيرها
 * - بدون إعادة محاولة (Zero-Retry): فشل فوري دون إضاعة الوقت
 * - ذاكرة مؤقتة (RAM Cache + Connection Pool) لفتح القنوات بأقل من ثانية
 */
@OptIn(UnstableApi::class)
object FastPlayerEngine {

    enum class StreamKind {
        HLS, DASH, SMOOTH_STREAMING, RTSP, PROGRESSIVE, UNKNOWN
    }

    private data class CachedKind(val kind: StreamKind, val expiresAtMs: Long)

    // ذاكرة مؤقتة في الرام (Temporary Memory) لنوع كل رابط وتسخين الاتصال
    private val formatRamCache = LruCache<String, CachedKind>(300)
    private const val CACHE_TTL_MS = 30 * 60 * 1000L

    @Volatile
    private var prewarmCall: Call? = null

    val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(5000, TimeUnit.MILLISECONDS)
            .writeTimeout(4000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false) // بدون إعادة محاولة
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val zeroRetryErrorPolicy = object : DefaultLoadErrorHandlingPolicy(0) {
        override fun getMinimumLoadableRetryCount(dataType: Int): Int = 0
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long = C.TIME_UNSET
    }

    fun detectStreamKind(rawUrl: String): StreamKind {
        val now = System.currentTimeMillis()
        formatRamCache.get(rawUrl)?.let { cached ->
            if (cached.expiresAtMs > now) return cached.kind
            formatRamCache.remove(rawUrl)
        }

        val clean = rawUrl.trim().substringBefore('#')
        val path = clean.substringBefore('?').lowercase()
        val query = clean.substringAfter('?', "").lowercase()
        val full = clean.lowercase()

        val kind = when {
            full.startsWith("rtsp://") -> StreamKind.RTSP
            path.endsWith(".m3u8") || path.endsWith(".m3u") ||
                path.contains("/hls/") ||
                query.contains("format=m3u8") || query.contains("type=m3u8") || query.contains("output=m3u8") ||
                full.contains(".m3u8") -> StreamKind.HLS
            path.endsWith(".mpd") || path.contains("/dash/") ||
                query.contains("format=mpd") || query.contains("type=dash") ||
                full.contains(".mpd") -> StreamKind.DASH
            path.endsWith(".ism") || path.contains(".ism/manifest") -> StreamKind.SMOOTH_STREAMING
            full.startsWith("rtmp://") ||
                path.endsWith(".ts") || path.endsWith(".m2ts") || path.endsWith(".mts") ||
                path.endsWith(".flv") || path.endsWith(".mp4") || path.endsWith(".mkv") ||
                path.endsWith(".webm") || path.endsWith(".mov") || path.endsWith(".aac") ||
                path.endsWith(".mp3") || query.contains("output=ts") || query.contains("type=ts") -> StreamKind.PROGRESSIVE
            else -> StreamKind.UNKNOWN
        }

        if (kind != StreamKind.UNKNOWN) {
            formatRamCache.put(rawUrl, CachedKind(kind, now + CACHE_TTL_MS))
        }
        return kind
    }

    private fun detectKindFromResponse(contentType: String?, headBytes: ByteArray?): StreamKind {
        val ct = (contentType ?: "").lowercase()
        if (ct.contains("mpegurl") || ct.contains("x-mpegurl")) return StreamKind.HLS
        if (ct.contains("dash+xml")) return StreamKind.DASH
        if (ct.contains("mp2t") || ct.contains("flv") || ct.contains("video/mp4") || ct.contains("matroska") || ct.contains("webm")) {
            return StreamKind.PROGRESSIVE
        }
        if (headBytes != null && headBytes.isNotEmpty()) {
            val headText = String(headBytes, 0, minOf(headBytes.size, 64), Charsets.US_ASCII)
            if (headText.contains("#EXTM3U")) return StreamKind.HLS
            if (headText.contains("<MPD")) return StreamKind.DASH
            if (headBytes[0] == 0x47.toByte() || (headBytes.size >= 3 && headBytes[0] == 0x46.toByte() && headBytes[1] == 0x4c.toByte())) {
                return StreamKind.PROGRESSIVE
            }
        }
        return StreamKind.PROGRESSIVE
    }

    fun resolveStreamKindBlocking(rawUrl: String): StreamKind {
        val url = rawUrl.trim()
        val fast = detectStreamKind(url)
        if (fast != StreamKind.UNKNOWN) return fast
        if (!url.startsWith("http://") && !url.startsWith("https://")) return StreamKind.PROGRESSIVE

        return try {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Range", "bytes=0-1023")
                .header("Connection", "keep-alive")
                .build()
            okHttpClient.newCall(req).execute().use { res ->
                val ct = res.header("Content-Type")
                val bytes = res.body?.source()?.let { src ->
                    src.request(1024)
                    val buf = src.buffer.clone()
                    val count = minOf(buf.size, 1024L).toInt()
                    if (count > 0) buf.readByteArray(count.toLong()) else ByteArray(0)
                }
                val detected = detectKindFromResponse(ct, bytes)
                formatRamCache.put(url, CachedKind(detected, System.currentTimeMillis() + CACHE_TTL_MS))
                detected
            }
        } catch (_: Throwable) {
            StreamKind.PROGRESSIVE
        }
    }

    fun prewarm(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isEmpty() || url.startsWith("rtsp://") || url.startsWith("rtmp://")) return
        val kind = detectStreamKind(url)

        prewarmCall?.cancel()
        val req = Request.Builder()
            .url(url)
            .apply {
                when (kind) {
                    StreamKind.HLS, StreamKind.DASH -> get()
                    StreamKind.UNKNOWN -> get().header("Range", "bytes=0-1023")
                    else -> head()
                }
            }
            .header("Connection", "keep-alive")
            .build()

        val call = okHttpClient.newCall(req)
        prewarmCall = call
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {}
            override fun onResponse(call: Call, response: okhttp3.Response) {
                response.use { res ->
                    if (kind == StreamKind.UNKNOWN) {
                        val ct = res.header("Content-Type")
                        val bytes = try {
                            res.body?.source()?.let { src ->
                                src.request(512)
                                val buf = src.buffer.clone()
                                val count = minOf(buf.size, 512L).toInt()
                                if (count > 0) buf.readByteArray(count.toLong()) else null
                            }
                        } catch (_: Throwable) { null }
                        val resolved = detectKindFromResponse(ct, bytes)
                        formatRamCache.put(url, CachedKind(resolved, System.currentTimeMillis() + CACHE_TTL_MS))
                    }
                }
            }
        })
    }

    fun clearTempMemory() {
        prewarmCall?.cancel()
        prewarmCall = null
        formatRamCache.evictAll()
    }

    fun buildPlayer(context: Context, isLive: Boolean): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLive) 1000 else 2500,   // minBufferMs
                if (isLive) 5000 else 15000,  // maxBufferMs
                if (isLive) 200 else 450,     // bufferForPlaybackMs - تشغيل فوري
                if (isLive) 400 else 900      // bufferForPlaybackAfterRebufferMs
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(if (isLive) 2000 else 8000, false)
            .build()

        val trackSelector = DefaultTrackSelector(
            context,
            AdaptiveTrackSelection.Factory(
                2000, // أسرع تقليل للجودة عند ضعف النت
                5000,
                5000,
                0.75f
            )
        ).apply {
            parameters = buildUponParameters()
                .setForceLowestBitrate(false)
                .setTunnelingEnabled(true)
                .build()
        }

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)

        val bandwidthMeter = DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(2_500_000L)
            .build()

        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(DefaultMediaSourceFactory(buildDataSourceFactory(context)))
            .build()
    }

    private fun buildDataSourceFactory(context: Context): DataSource.Factory {
        val okHttpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("Mozilla/5.0 (Linux; Android 14) NajmPlayer/1.0")
        return DefaultDataSource.Factory(context, okHttpFactory)
    }

    fun buildMediaSource(
        context: Context,
        rawUrl: String,
        isLive: Boolean,
        resolvedKind: StreamKind = detectStreamKind(rawUrl.trim())
    ): MediaSource {
        val url = rawUrl.trim()
        val uri = Uri.parse(url)
        val kind = if (resolvedKind == StreamKind.UNKNOWN) StreamKind.PROGRESSIVE else resolvedKind
        val dataSourceFactory = buildDataSourceFactory(context)

        val liveConfig = if (isLive) {
            MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(1200)
                .setMinOffsetMs(500)
                .setMaxOffsetMs(3500)
                .setMinPlaybackSpeed(0.97f)
                .setMaxPlaybackSpeed(1.05f)
                .build()
        } else {
            MediaItem.LiveConfiguration.UNSET
        }

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(uri)
            .setLiveConfiguration(liveConfig)

        return when (kind) {
            StreamKind.HLS -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                HlsMediaSource.Factory(dataSourceFactory)
                    .setAllowChunklessPreparation(true)
                    .setLoadErrorHandlingPolicy(zeroRetryErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.DASH -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
                DashMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(zeroRetryErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.SMOOTH_STREAMING -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_SS)
                SsMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(zeroRetryErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.RTSP -> {
                RtspMediaSource.Factory()
                    .setForceUseRtpTcp(true)
                    .setTimeoutMs(4000)
                    .createMediaSource(mediaItemBuilder.build())
            }
            StreamKind.PROGRESSIVE, StreamKind.UNKNOWN -> {
                val extractors = DefaultExtractorsFactory()
                    .setConstantBitrateSeekingEnabled(true)
                    .setTsExtractorFlags(
                        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                    )
                    .setTsExtractorMode(TsExtractor.MODE_SINGLE_PMT)
                    .setTsExtractorTimestampSearchBytes(256 * 1024)

                ProgressiveMediaSource.Factory(dataSourceFactory, extractors)
                    .setLoadErrorHandlingPolicy(zeroRetryErrorPolicy)
                    .createMediaSource(mediaItemBuilder.build())
            }
        }
    }
}
