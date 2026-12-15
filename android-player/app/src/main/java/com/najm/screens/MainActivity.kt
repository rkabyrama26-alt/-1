package com.najm.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var inlineContainer: FrameLayout
    private lateinit var inlinePlayerView: PlayerView
    private lateinit var inlineSpinner: ProgressBar
    private lateinit var inlineOverlay: FrameLayout
    private lateinit var inlineTitle: TextView
    private lateinit var inlineLiveBadge: TextView
    private lateinit var inlineBtnMute: ImageButton
    private lateinit var inlineBtnPlayPause: ImageButton

    private var inlinePlayer: ExoPlayer? = null
    private var inlineUrl: String = ""
    private var inlineTitleText: String = "نجم الشاشات"
    private var inlineIsLive: Boolean = true
    private var inlineStretched: Boolean = false
    private var inlineMuted: Boolean = false
    @Volatile
    private var inlineSessionSeq: Long = 0L
    private val hideOverlayRunnable = Runnable { inlineOverlay.visibility = View.GONE }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.mainWebView)
        inlineContainer = findViewById(R.id.inlinePlayerContainer)
        inlinePlayerView = findViewById(R.id.inlinePlayerView)
        inlineSpinner = findViewById(R.id.inlineSpinner)
        inlineOverlay = findViewById(R.id.inlineOverlay)
        inlineTitle = findViewById(R.id.inlineTitle)
        inlineLiveBadge = findViewById(R.id.inlineLiveBadge)
        inlineBtnMute = findViewById(R.id.inlineBtnMute)
        inlineBtnPlayPause = findViewById(R.id.inlineBtnPlayPause)

        setupInlineOverlayControls()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme == "file" || scheme == "data" || scheme == "about") return false
                return try {
                    val intent = if (scheme == "intent") {
                        Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                    } else {
                        Intent(Intent.ACTION_VIEW, uri)
                    }
                    startActivity(intent)
                    true
                } catch (_: Throwable) {
                    scheme != "http" && scheme != "https"
                }
            }
        }

        // ربط جسر المشغل الحقيقي مع صفحة التطبيق (index.html)
        webView.addJavascriptInterface(AndroidPlayerBridge(), "AndroidPlayer")

        // ضع ملف index.html في مجلد app/src/main/assets/index.html
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inlineContainer.visibility == View.VISIBLE) {
                    closeInlineFromNative()
                    return
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun setupInlineOverlayControls() {
        inlinePlayerView.setOnClickListener {
            if (inlineOverlay.visibility == View.VISIBLE) {
                inlineOverlay.visibility = View.GONE
                inlineOverlay.removeCallbacks(hideOverlayRunnable)
            } else {
                showInlineOverlayTemporarily()
            }
        }

        findViewById<ImageButton>(R.id.inlineBtnBack).setOnClickListener {
            closeInlineFromNative()
        }

        inlineBtnMute.setOnClickListener {
            inlineMuted = !inlineMuted
            inlinePlayer?.volume = if (inlineMuted) 0f else 1f
            updateMuteIcon()
            showInlineOverlayTemporarily()
        }

        inlineBtnPlayPause.setOnClickListener {
            val exo = inlinePlayer ?: return@setOnClickListener
            if (exo.isPlaying) {
                exo.pause()
            } else {
                exo.play()
            }
            updatePlayPauseIcon(exo.isPlaying)
            showInlineOverlayTemporarily()
        }

        findViewById<ImageButton>(R.id.inlineBtnStretch).setOnClickListener {
            inlineStretched = !inlineStretched
            inlinePlayerView.resizeMode = if (inlineStretched) {
                AspectRatioFrameLayout.RESIZE_MODE_FILL
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            showInlineOverlayTemporarily()
        }

        findViewById<ImageButton>(R.id.inlineBtnQuality).setOnClickListener {
            showInlineQualityDialog()
            showInlineOverlayTemporarily()
        }

        findViewById<ImageButton>(R.id.inlineBtnFullscreen).setOnClickListener {
            if (inlineUrl.isNotEmpty()) {
                inlinePlayer?.pause()
                startActivity(PlayerActivity.createIntent(this, inlineUrl, inlineTitleText, inlineIsLive))
            }
        }
    }

    private fun updateMuteIcon() {
        inlineBtnMute.setImageResource(
            if (inlineMuted) android.R.drawable.ic_lock_silent_mode
            else android.R.drawable.ic_lock_silent_mode_off
        )
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        inlineBtnPlayPause.setImageResource(
            if (isPlaying) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play
        )
    }

    private fun showInlineOverlayTemporarily() {
        inlineOverlay.visibility = View.VISIBLE
        inlineOverlay.removeCallbacks(hideOverlayRunnable)
        inlineOverlay.postDelayed(hideOverlayRunnable, 3000)
    }

    private fun closeInlineFromNative() {
        stopInlinePlayer()
        webView.evaluateJavascript(
            "if(typeof closeVodPlayer==='function'&&document.getElementById('vodPlayerView')?.classList.contains('active')){closeVodPlayer();}else if(typeof closeChannels==='function'&&document.getElementById('channelsView')?.classList.contains('active')){closeChannels();}",
            null
        )
    }

    private fun showInlineQualityDialog() {
        val exo = inlinePlayer ?: return
        val videoGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (videoGroups.isEmpty()) {
            Toast.makeText(this, "جودة تلقائية فقط", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = mutableListOf("تلقائي")
        val actions = mutableListOf<() -> Unit>({
            exo.trackSelectionParameters = exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .build()
        })

        var checkedIndex = 0
        val hasOverride = exo.trackSelectionParameters.overrides.keys.any { it.type == C.TRACK_TYPE_VIDEO }

        videoGroups.forEach { group ->
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val f = group.getTrackFormat(i)
                val label = when {
                    f.height > 0 -> "${f.height}p"
                    f.bitrate > 0 -> "${f.bitrate / 1000} kbps"
                    else -> "جودة ${labels.size}"
                }
                if (hasOverride && group.isTrackSelected(i)) checkedIndex = labels.size
                labels.add(label)
                actions.add {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle("اختر الجودة")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIndex) { dialog, which ->
                actions.getOrNull(which)?.invoke()
                dialog.dismiss()
            }
            .show()
    }

    private fun startOrSwitchInline(url: String, title: String, isLive: Boolean, x: Int, y: Int, w: Int, h: Int) {
        val seq = ++inlineSessionSeq
        runOnUiThread {
            if (seq != inlineSessionSeq) return@runOnUiThread
            inlineUrl = url
            inlineTitleText = title.ifBlank { "نجم الشاشات" }
            inlineTitle.text = inlineTitleText
            inlineLiveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
            inlinePlayerView.useController = !isLive

            updateInlineLayout(x, y, w, h)
            inlineContainer.visibility = View.VISIBLE
            inlineSpinner.visibility = View.VISIBLE

            val existing = inlinePlayer
            val exo = if (existing != null && inlineIsLive == isLive) {
                existing
            } else {
                existing?.release()
                inlineIsLive = isLive
                FastPlayerEngine.buildPlayer(this, isLive).also { newExo ->
                    inlinePlayer = newExo
                    inlinePlayerView.player = newExo
                    newExo.addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            updatePlayPauseIcon(isPlaying)
                        }

                        override fun onPlaybackStateChanged(playbackState: Int) {
                            when (playbackState) {
                                Player.STATE_BUFFERING -> inlineSpinner.visibility = View.VISIBLE
                                Player.STATE_READY -> {
                                    inlineSpinner.visibility = View.GONE
                                    webView.evaluateJavascript("window.__onNativePlayerReady && window.__onNativePlayerReady();", null)
                                }
                                Player.STATE_ENDED, Player.STATE_IDLE -> inlineSpinner.visibility = View.GONE
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            // بدون إعادة محاولة: إيقاف فوري
                            inlineSpinner.visibility = View.GONE
                            webView.evaluateJavascript("window.__onNativePlayerError && window.__onNativePlayerError();", null)
                        }
                    })
                }
            }

            exo.volume = if (inlineMuted) 0f else 1f
            updateMuteIcon()
            updatePlayPauseIcon(true)

            val fastKind = FastPlayerEngine.detectStreamKind(url)
            if (fastKind != FastPlayerEngine.StreamKind.UNKNOWN) {
                val source = FastPlayerEngine.buildMediaSource(this, url, isLive, fastKind)
                exo.setMediaSource(source)
                exo.prepare()
                exo.playWhenReady = true
            } else {
                Thread {
                    val detected = FastPlayerEngine.resolveStreamKindBlocking(url)
                    runOnUiThread {
                        if (seq != inlineSessionSeq || inlinePlayer !== exo) return@runOnUiThread
                        val source = FastPlayerEngine.buildMediaSource(this, url, isLive, detected)
                        exo.setMediaSource(source)
                        exo.prepare()
                        exo.playWhenReady = true
                    }
                }.start()
            }
        }
    }

    private fun updateInlineLayout(x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val params = (inlineContainer.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(w, h)
        params.width = w
        params.height = h
        params.leftMargin = x
        params.topMargin = y
        inlineContainer.layoutParams = params
    }

    private fun stopInlinePlayer() {
        runOnUiThread {
            inlineOverlay.removeCallbacks(hideOverlayRunnable)
            inlineOverlay.visibility = View.GONE
            inlineContainer.visibility = View.GONE
            inlineSpinner.visibility = View.GONE
            inlinePlayer?.stop()
            inlinePlayer?.clearMediaItems()
            inlineUrl = ""
        }
    }

    inner class AndroidPlayerBridge {

        @JavascriptInterface
        fun openPlayer(url: String?, title: String?, isLive: Boolean) {
            val cleanUrl = url?.trim().orEmpty()
            if (cleanUrl.isEmpty()) return
            runOnUiThread {
                inlinePlayer?.pause()
                startActivity(
                    PlayerActivity.createIntent(
                        this@MainActivity,
                        cleanUrl,
                        title?.takeIf { it.isNotBlank() } ?: "نجم الشاشات",
                        isLive
                    )
                )
            }
        }

        @JavascriptInterface
        fun playInline(url: String?, title: String?, isLive: Boolean, x: Int, y: Int, w: Int, h: Int) {
            val cleanUrl = url?.trim().orEmpty()
            if (cleanUrl.isEmpty()) return
            startOrSwitchInline(cleanUrl, title.orEmpty(), isLive, x, y, w, h)
        }

        @JavascriptInterface
        fun updateInlineBounds(x: Int, y: Int, w: Int, h: Int) {
            runOnUiThread { updateInlineLayout(x, y, w, h) }
        }

        @JavascriptInterface
        fun stopInline() {
            stopInlinePlayer()
            FastPlayerEngine.clearTempMemory()
        }

        @JavascriptInterface
        fun prewarm(url: String?) {
            val cleanUrl = url?.trim().orEmpty()
            if (cleanUrl.isNotEmpty()) FastPlayerEngine.prewarm(cleanUrl)
        }

        @JavascriptInterface
        fun pauseInline() {
            runOnUiThread { inlinePlayer?.pause() }
        }

        @JavascriptInterface
        fun resumeInline() {
            runOnUiThread { inlinePlayer?.play() }
        }

        @JavascriptInterface
        fun setMuted(muted: Boolean) {
            runOnUiThread {
                inlineMuted = muted
                inlinePlayer?.volume = if (muted) 0f else 1f
                updateMuteIcon()
            }
        }

        @JavascriptInterface
        fun setVolume(volume: Float) {
            runOnUiThread { inlinePlayer?.volume = volume.coerceIn(0f, 1f) }
        }

        @JavascriptInterface
        fun toggleStretch(stretched: Boolean) {
            runOnUiThread {
                inlineStretched = stretched
                inlinePlayerView.resizeMode = if (stretched) {
                    AspectRatioFrameLayout.RESIZE_MODE_FILL
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            }
        }

        @JavascriptInterface
        fun getQualities(): String {
            val arr = JSONArray()
            val exo = inlinePlayer ?: return "[]"
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                try {
                    exo.currentTracks.groups
                        .filter { it.type == C.TRACK_TYPE_VIDEO }
                        .forEach { group ->
                            for (i in 0 until group.length) {
                                if (!group.isTrackSupported(i)) continue
                                val f = group.getTrackFormat(i)
                                arr.put(JSONObject().apply {
                                    put("height", f.height)
                                    put("bitrate", f.bitrate)
                                })
                            }
                        }
                } finally {
                    latch.countDown()
                }
            }
            latch.await()
            return arr.toString()
        }

        @JavascriptInterface
        fun setQuality(index: Int) {
            runOnUiThread {
                val exo = inlinePlayer ?: return@runOnUiThread
                if (index < 0) {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        .build()
                    return@runOnUiThread
                }
                var cursor = 0
                exo.currentTracks.groups
                    .filter { it.type == C.TRACK_TYPE_VIDEO }
                    .forEach { group ->
                        for (i in 0 until group.length) {
                            if (!group.isTrackSupported(i)) continue
                            if (cursor == index) {
                                exo.trackSelectionParameters = exo.trackSelectionParameters
                                    .buildUpon()
                                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                                    .build()
                                return@runOnUiThread
                            }
                            cursor++
                        }
                    }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (inlineContainer.visibility == View.VISIBLE && inlineUrl.isNotEmpty()) {
            inlinePlayer?.play()
        }
    }

    override fun onPause() {
        super.onPause()
        inlinePlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        inlinePlayer?.release()
        inlinePlayer = null
        FastPlayerEngine.clearTempMemory()
    }
}
