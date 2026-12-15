package com.najm.screens

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_LIVE = "extra_is_live"

        fun createIntent(context: Context, url: String, title: String, isLive: Boolean): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_IS_LIVE, isLive)
            }
        }
    }

    private lateinit var playerView: PlayerView
    private lateinit var loadingGroup: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var errorOverlay: LinearLayout
    private lateinit var tvError: TextView
    private lateinit var btnRetry: Button
    private lateinit var topBar: LinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvLiveBadge: TextView
    private lateinit var tvGestureHud: TextView

    private var player: ExoPlayer? = null
    private var currentUrl: String = ""
    private var currentTitle: String = "نجم الشاشات"
    private var isLive: Boolean = true
    private var isLandscapeLocked: Boolean = true

    private var activeKind: FastPlayerEngine.StreamKind = FastPlayerEngine.StreamKind.UNKNOWN
    private var triedHlsFallback: Boolean = false
    private var reconnectAttempts: Int = 0
    private var waitingForNetworkRestore: Boolean = false

    @Volatile
    private var playbackSeq: Long = 0L

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var resizeModeIndex = 0
    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_FILL,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    )

    private val hideHudRunnable = Runnable { tvGestureHud.visibility = View.GONE }
    private val reconnectRunnable = Runnable {
        if (currentUrl.isNotEmpty()) {
            loadStream(forceHls = false, isReconnect = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        setContentView(R.layout.activity_player)
        enterImmersiveMode()

        playerView = findViewById(R.id.nativePlayerView)
        loadingGroup = findViewById(R.id.nativeLoadingGroup)
        tvStatus = findViewById(R.id.tvNativeStatus)
        errorOverlay = findViewById(R.id.nativeErrorOverlay)
        tvError = findViewById(R.id.tvNativeError)
        btnRetry = findViewById(R.id.btnNativeRetry)
        topBar = findViewById(R.id.topBar)
        tvTitle = findViewById(R.id.tvChannelTitle)
        tvLiveBadge = findViewById(R.id.tvLiveBadge)
        tvGestureHud = findViewById(R.id.tvGestureHud)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnRotate).setOnClickListener { toggleOrientation() }
        findViewById<ImageButton>(R.id.btnResize).setOnClickListener { cycleResizeMode() }
        findViewById<ImageButton>(R.id.btnQuality).setOnClickListener { showQualityDialog() }
        findViewById<ImageButton>(R.id.btnPip).setOnClickListener { enterPipSafely() }
        btnRetry.setOnClickListener {
            reconnectAttempts = 0
            triedHlsFallback = false
            waitingForNetworkRestore = false
            loadStream(forceHls = false, isReconnect = false)
        }

        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            topBar.visibility = visibility
        })

        setupTouchGestures()
        registerNetworkWatcher()
        handleStreamIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleStreamIntent(intent)
    }

    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runOnUiThread {
                        if (waitingForNetworkRestore && currentUrl.isNotEmpty()) {
                            waitingForNetworkRestore = false
                            reconnectAttempts = 0
                            loadStream(forceHls = false, isReconnect = true)
                        }
                    }
                }
            }
            networkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun handleStreamIntent(intent: Intent?) {
        val url = intent?.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (!FastPlayerEngine.isAllowedStreamUrl(url)) {
            finish()
            return
        }
        currentUrl = url
        currentTitle = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "نجم الشاشات"
        isLive = intent?.getBooleanExtra(EXTRA_IS_LIVE, true) ?: true

        tvTitle.text = currentTitle
        tvLiveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
        reconnectAttempts = 0
        triedHlsFallback = false
        waitingForNetworkRestore = false
        startPlayback()
    }

    private fun startPlayback() {
        player?.release()
        val exo = FastPlayerEngine.buildPlayer(this, isLive)
        player = exo
        playerView.player = exo

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        errorOverlay.visibility = View.GONE
                        loadingGroup.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> {
                        reconnectAttempts = 0
                        waitingForNetworkRestore = false
                        loadingGroup.visibility = View.GONE
                        tvStatus.visibility = View.GONE
                        errorOverlay.visibility = View.GONE
                    }
                    Player.STATE_ENDED, Player.STATE_IDLE -> {
                        loadingGroup.visibility = View.GONE
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError(exo, error)
            }
        })

        playerView.showController()
        loadStream(forceHls = false, isReconnect = false)
    }

    private fun loadStream(forceHls: Boolean, isReconnect: Boolean) {
        val exo = player ?: return
        val seq = ++playbackSeq
        errorOverlay.visibility = View.GONE
        loadingGroup.visibility = View.VISIBLE
        tvStatus.visibility = if (isReconnect) View.VISIBLE else View.GONE
        tvStatus.text = "جاري إعادة الاتصال..."

        val targetUrl = currentUrl
        if (forceHls) {
            activeKind = FastPlayerEngine.StreamKind.HLS
            val mediaSource = FastPlayerEngine.buildMediaSource(this, targetUrl, isLive, FastPlayerEngine.StreamKind.HLS)
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = true
            return
        }

        val fastKind = FastPlayerEngine.detectStreamKind(targetUrl)
        if (fastKind != FastPlayerEngine.StreamKind.UNKNOWN) {
            activeKind = fastKind
            val mediaSource = FastPlayerEngine.buildMediaSource(this, targetUrl, isLive, fastKind)
            exo.setMediaSource(mediaSource)
            exo.prepare()
            exo.playWhenReady = true
        } else {
            Thread {
                val detected = FastPlayerEngine.resolveStreamKindBlocking(targetUrl)
                runOnUiThread {
                    if (seq != playbackSeq || player !== exo) return@runOnUiThread
                    activeKind = detected
                    val mediaSource = FastPlayerEngine.buildMediaSource(this, targetUrl, isLive, detected)
                    exo.setMediaSource(mediaSource)
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }.start()
        }
    }

    private fun handlePlaybackError(exo: ExoPlayer, error: PlaybackException) {
        val action = FastPlayerEngine.classifyError(error, activeKind, triedHlsFallback, reconnectAttempts)
        when (action) {
            FastPlayerEngine.RecoveryAction.BEHIND_LIVE_WINDOW -> {
                exo.seekToDefaultPosition()
                exo.prepare()
                exo.playWhenReady = true
            }
            FastPlayerEngine.RecoveryAction.FALLBACK_HLS -> {
                triedHlsFallback = true
                loadStream(forceHls = true, isReconnect = true)
            }
            FastPlayerEngine.RecoveryAction.RECONNECT -> {
                val delay = FastPlayerEngine.reconnectDelayMs(reconnectAttempts)
                reconnectAttempts++
                loadingGroup.visibility = View.VISIBLE
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = "انقطع البث - إعادة الاتصال (${reconnectAttempts}/${FastPlayerEngine.MAX_AUTO_RECONNECTS})..."
                playerView.removeCallbacks(reconnectRunnable)
                playerView.postDelayed(reconnectRunnable, delay)
            }
            FastPlayerEngine.RecoveryAction.FATAL -> {
                waitingForNetworkRestore = true
                loadingGroup.visibility = View.GONE
                tvStatus.visibility = View.GONE
                tvError.text = "تعذّر تشغيل القناة حالياً"
                errorOverlay.visibility = View.VISIBLE
            }
        }
    }

    private fun toggleOrientation() {
        isLandscapeLocked = !isLandscapeLocked
        requestedOrientation = if (isLandscapeLocked) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        showGestureHud(if (isLandscapeLocked) "وضع أفقي" else "وضع عمودي")
    }

    private fun cycleResizeMode() {
        resizeModeIndex = (resizeModeIndex + 1) % resizeModes.size
        playerView.resizeMode = resizeModes[resizeModeIndex]
        val label = when (resizeModes[resizeModeIndex]) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL -> "ملء الشاشة"
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "تكبير"
            else -> "أصلي"
        }
        showGestureHud(label)
    }

    private fun showQualityDialog() {
        val exo = player ?: return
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

        videoGroups.forEach { group: Tracks.Group ->
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val label = when {
                    format.height > 0 -> "${format.height}p"
                    format.bitrate > 0 -> "${format.bitrate / 1000} kbps"
                    else -> "جودة ${labels.size}"
                }
                if (hasOverride && group.isTrackSelected(i)) {
                    checkedIndex = labels.size
                }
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

    private fun enterPipSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        playerView.useController = !isInPictureInPictureMode
        topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
    }

    private fun setupTouchGestures() {
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val exo = player ?: return false
                if (!isLive) {
                    val width = playerView.width.coerceAtLeast(1)
                    if (e.x < width / 2f) {
                        exo.seekTo((exo.currentPosition - 10_000).coerceAtLeast(0))
                        showGestureHud("⏪ -10ث")
                    } else {
                        exo.seekTo(exo.currentPosition + 10_000)
                        showGestureHud("⏩ +10ث")
                    }
                    return true
                }
                return false
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (e1 == null || abs(distanceX) > abs(distanceY)) return false
                val deltaPct = distanceY / (playerView.height.coerceAtLeast(1) * 0.65f)
                val isLeftSide = e1.x < (playerView.width / 2f)

                if (isLeftSide) {
                    val lp = window.attributes
                    val cur = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                    val next = (cur + deltaPct).coerceIn(0.05f, 1.0f)
                    lp.screenBrightness = next
                    window.attributes = lp
                    showGestureHud("☀ ${(next * 100).toInt()}%")
                } else {
                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val deltaSteps = if (deltaPct > 0.03f) 1 else if (deltaPct < -0.03f) -1 else 0
                    if (deltaSteps != 0) {
                        val nextVol = (curVol + deltaSteps).coerceIn(0, maxVolume)
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                        showGestureHud("🔊 ${(nextVol * 100) / maxVolume}%")
                    }
                }
                return true
            }
        })

        playerView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                tvGestureHud.postDelayed({ tvGestureHud.visibility = View.GONE }, 600)
            }
            detector.onTouchEvent(event)
            false
        }
    }

    private fun showGestureHud(text: String) {
        tvGestureHud.text = text
        tvGestureHud.visibility = View.VISIBLE
        tvGestureHud.removeCallbacks(hideHudRunnable)
        tvGestureHud.postDelayed(hideHudRunnable, 900)
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStop() {
        super.onStop()
        playerView.removeCallbacks(reconnectRunnable)
        if (!isInPictureInPictureMode) {
            player?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Throwable) {
        }
        networkCallback = null
        playerView.removeCallbacks(reconnectRunnable)
        tvGestureHud.removeCallbacks(hideHudRunnable)
        player?.release()
        player = null
    }
}
