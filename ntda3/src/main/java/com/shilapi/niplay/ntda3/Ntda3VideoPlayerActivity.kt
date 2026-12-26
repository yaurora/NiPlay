package com.shilapi.niplay.ntda3

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.shilapi.xcertplay.airplay.VideoInCar
import java.util.Locale

/**
 * Pure API-19 fullscreen player for iOS 26/27 VideoInCar streams using Android [MediaPlayer]
 * and [AspectRatioFrameLayout]. No Media3 / API 21+ APIs are used.
 */
class Ntda3VideoPlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var aspectFrame: AspectRatioFrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var controlsOverlay: View
    private lateinit var playPauseButton: Button
    private lateinit var positionText: TextView
    private lateinit var durationText: TextView
    private lateinit var timeBar: SeekBar

    private var surfaceHolder: SurfaceHolder? = null
    private var loadedUrl: String? = null
    private var prepared = false
    private var preparing = false
    private var bufferedPercent = 0
    private var scrubbing = false
    private var hasAudioFocus = false
    private val audioManager: AudioManager? by lazy {
        getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, -> pauseForBackground()
            AudioManager.AUDIOFOCUS_GAIN -> hasAudioFocus = true
        }
    }

    private val hideControls = Runnable {
        controlsOverlay.visibility = View.GONE
        main.removeCallbacks(tick)
    }
    private val tick = object : Runnable {
        override fun run() {
            updateTime()
            main.postDelayed(this, TICK_MILLIS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ntda3VideoInCar.launchPending = false
        if (!VideoInCar.allowed || Ntda3VideoInCar.url == null) {
            finish()
            return
        }
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        applyImmersiveStickyIfSupported()

        aspectFrame = AspectRatioFrameLayout(this)
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceHolder = holder
                    mediaPlayer?.let { runCatching { it.setDisplay(holder) } }
                    if (!prepared && !preparing) load()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    surfaceHolder = holder
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    if (surfaceHolder === holder) surfaceHolder = null
                    runCatching { mediaPlayer?.setDisplay(null) }
                }
            })
        }
        aspectFrame.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        controlsOverlay = buildControlsOverlay()
        val root = FrameLayout(this).apply {
            setBackgroundColor(Ntda3UiTokens.BACKGROUND)
            addView(
                aspectFrame,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER,
                ),
            )
            addView(
                controlsOverlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        aspectFrame.setOnClickListener { showControls() }
        surfaceView.setOnClickListener { showControls() }
        setContentView(root)

        Ntda3VideoInCar.activity = this
        load()
        showControls()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveStickyIfSupported()
    }

    private fun applyImmersiveStickyIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun buildControlsOverlay(): View {
        val back = Button(this).apply {
            text = "‹  ${getString(R.string.niplay_video_back_to_carplay)}"
            textSize = Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isAllCaps = false
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = 0
            setPaddingRelative(dp(Ntda3UiTokens.PANEL_PADDING), 0, dp(Ntda3UiTokens.PANEL_PADDING), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(Ntda3UiTokens.controlRadius()).toFloat()
                setColor(Ntda3UiTokens.PANEL)
                setStroke(maxOf(1, dp(Ntda3UiTokens.PANEL_STROKE)), Ntda3UiTokens.PANEL_BORDER)
            }
            setOnClickListener { finish() }
        }

        fun controlButton(label: String, accent: Boolean = false, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                textSize = Ntda3UiTokens.TEXT_BODY
                setTextColor(if (accent) Ntda3UiTokens.ON_ACCENT else Ntda3UiTokens.TEXT)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isAllCaps = false
                gravity = Gravity.CENTER
                minHeight = 0
                minimumHeight = 0
                setPaddingRelative(dp(Ntda3UiTokens.GAP_L), 0, dp(Ntda3UiTokens.GAP_L), 0)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(Ntda3UiTokens.controlRadius()).toFloat()
                    setColor(if (accent) Ntda3UiTokens.ACCENT else Ntda3UiTokens.PANEL_ELEVATED)
                    if (!accent) setStroke(maxOf(1, dp(Ntda3UiTokens.PANEL_STROKE)), Ntda3UiTokens.TILE_BORDER)
                }
                setOnClickListener {
                    onClick()
                    showControls()
                }
            }

        val rewindButton = controlButton(getString(R.string.niplay_video_rewind_10s)) {
            skip(-Ntda3VideoInCar.SKIP_MILLIS)
        }
        playPauseButton = controlButton(getString(R.string.niplay_video_play), accent = true) {
            Ntda3VideoInCar.setPlaying(!Ntda3VideoInCar.playing)
        }
        val forwardButton = controlButton(getString(R.string.niplay_video_forward_10s)) {
            skip(Ntda3VideoInCar.SKIP_MILLIS)
        }

        val buttonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(rewindButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(Ntda3UiTokens.CONTROL_HEIGHT)))
            addView(
                playPauseButton,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(Ntda3UiTokens.CONTROL_HEIGHT)).apply {
                    marginStart = dp(Ntda3UiTokens.GAP_L)
                    marginEnd = dp(Ntda3UiTokens.GAP_L)
                },
            )
            addView(forwardButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(Ntda3UiTokens.CONTROL_HEIGHT)))
        }

        fun timeText() = TextView(this).apply {
            textSize = Ntda3UiTokens.TEXT_BODY
            setTextColor(Ntda3UiTokens.TEXT)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        positionText = timeText()
        durationText = timeText()
        timeBar = SeekBar(this).apply {
            progressDrawable?.mutate()?.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            thumb?.mutate()?.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            minimumHeight = dp(Ntda3UiTokens.ICON_BADGE_SIZE)
            setPaddingRelative(dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_S), dp(Ntda3UiTokens.GAP_M), dp(Ntda3UiTokens.GAP_S))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) positionText.text = formatTime(progress.toLong())
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    scrubbing = true
                    main.removeCallbacks(hideControls)
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    scrubbing = false
                    if (prepared) runCatching { mediaPlayer?.seekTo(bar.progress) }
                    showControls()
                }
            })
        }
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(positionText)
            addView(
                timeBar,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(Ntda3UiTokens.GAP_S)
                    marginEnd = dp(Ntda3UiTokens.GAP_S)
                },
            )
            addView(durationText)
        }

        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(
                dp(Ntda3UiTokens.SCREEN_PADDING_H),
                dp(Ntda3UiTokens.PANEL_PADDING),
                dp(Ntda3UiTokens.SCREEN_PADDING_H),
                dp(Ntda3UiTokens.SCREEN_PADDING_V),
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xDD090E17.toInt(), 0x00090E17),
            )
            addView(buttonsRow)
            addView(
                timeRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(Ntda3UiTokens.GAP_M) },
            )
        }

        return FrameLayout(this).apply {
            addView(
                back,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(Ntda3UiTokens.CONTROL_HEIGHT),
                    Gravity.TOP or Gravity.START,
                ).apply {
                    setMargins(
                        dp(Ntda3UiTokens.SCREEN_PADDING_H),
                        dp(Ntda3UiTokens.SCREEN_PADDING_V),
                        dp(Ntda3UiTokens.SCREEN_PADDING_H),
                        dp(Ntda3UiTokens.SCREEN_PADDING_V),
                    )
                },
            )
            addView(
                bottomBar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
            setOnClickListener { hideControls.run() }
        }
    }

    fun load() {
        val rawUrl = Ntda3VideoInCar.url ?: return
        val playbackUrl = Ntda3VideoInCar.playbackUrlForPlayer()
        if (playbackUrl == null) {
            Ntda3VideoInCar.onPlayerFailed(VideoInCar.ERROR_INCOMPATIBLE_ASSET)
            return
        }
        if (rawUrl == loadedUrl && (prepared || preparing)) return
        loadedUrl = rawUrl
        prepared = false
        preparing = false
        bufferedPercent = 0
        if (surfaceHolder != null) {
            prepareMedia(playbackUrl)
        }
    }

    private fun prepareMedia(url: String) {
        releasePlayer()
        val holder = surfaceHolder ?: return
        val created = MediaPlayer()
        mediaPlayer = created
        preparing = true
        try {
            @Suppress("DEPRECATION")
            created.setAudioStreamType(AudioManager.STREAM_MUSIC)
            created.setDisplay(holder)
            created.setOnVideoSizeChangedListener { _, w, h ->
                if (w > 0 && h > 0) {
                    aspectFrame.aspectRatio = w.toFloat() / h.toFloat()
                    aspectFrame.requestLayout()
                }
            }
            created.setOnBufferingUpdateListener { _, percent ->
                bufferedPercent = percent.coerceIn(0, 100)
            }
            created.setOnPreparedListener { mp ->
                preparing = false
                prepared = true
                if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                    aspectFrame.aspectRatio = mp.videoWidth.toFloat() / mp.videoHeight.toFloat()
                    aspectFrame.requestLayout()
                }
                val initialSeek = Ntda3VideoInCar.pendingSeekMillis ?: Ntda3VideoInCar.startMillis
                Ntda3VideoInCar.pendingSeekMillis = null
                if (initialSeek > 0) {
                    runCatching { mp.seekTo(initialSeek) }
                }
                applyRate()
                updateTime()
            }
            created.setOnCompletionListener {
                abandonAudioFocus()
                Ntda3VideoInCar.setPlaying(false)
                updatePlayPause()
                updateTime()
            }
            created.setOnErrorListener { _, what, extra ->
                preparing = false
                prepared = false
                Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                Ntda3VideoInCar.onPlayerFailed(mapMediaError(what, extra))
                true
            }
            created.setDataSource(url)
            created.prepareAsync()
        } catch (error: Exception) {
            preparing = false
            prepared = false
            Log.w(TAG, "Failed to initialize MediaPlayer", error)
            Ntda3VideoInCar.onPlayerFailed(VideoInCar.ERROR_NETWORK)
        }
    }

    fun applyRate() {
        val mp = mediaPlayer ?: return
        if (!prepared) {
            updatePlayPause()
            return
        }
        val shouldPlay = Ntda3VideoInCar.playing && VideoInCar.allowed
        if (shouldPlay && !mp.isPlaying) {
            if (requestAudioFocus()) {
                runCatching { mp.start() }
            } else {
                Ntda3VideoInCar.setPlaying(false)
            }
        } else if (!shouldPlay && mp.isPlaying) {
            runCatching { mp.pause() }
            abandonAudioFocus()
        }
        updatePlayPause()
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val am = audioManager ?: return true
        @Suppress("DEPRECATION")
        val granted = runCatching {
            am.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }.getOrDefault(false)
        hasAudioFocus = granted
        return granted
    }

    private fun abandonAudioFocus() {
        val am = audioManager
        if (hasAudioFocus && am != null) {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(audioFocusListener) }
        }
        hasAudioFocus = false
    }

    private fun pauseForBackground() {
        runCatching { mediaPlayer?.takeIf { prepared && it.isPlaying }?.pause() }
        if (Ntda3VideoInCar.activity === this) {
            if (Ntda3VideoInCar.playing) {
                Ntda3VideoInCar.setPlaying(false)
            } else {
                updatePlayPause()
            }
        }
        abandonAudioFocus()
    }

    override fun onPause() {
        pauseForBackground()
        super.onPause()
    }

    override fun onStop() {
        pauseForBackground()
        super.onStop()
    }

    fun applySeek() {
        val targetMillis = Ntda3VideoInCar.pendingSeekMillis ?: return
        if (!prepared) return
        Ntda3VideoInCar.pendingSeekMillis = null
        runCatching { mediaPlayer?.seekTo(targetMillis.coerceAtLeast(0)) }
        updateTime()
    }

    fun skip(deltaMillis: Int) {
        val mp = mediaPlayer ?: return
        if (!prepared) return
        val current = runCatching { mp.currentPosition }.getOrNull() ?: return
        val duration = runCatching { mp.duration }.getOrNull() ?: 0
        val next = if (duration > 0) {
            (current + deltaMillis).coerceIn(0, duration)
        } else {
            (current + deltaMillis).coerceAtLeast(0)
        }
        runCatching { mp.seekTo(next) }
        updateTime()
    }

    fun state(): VideoInCar.PlayerState {
        val mp = mediaPlayer
        if (mp == null || !prepared) {
            return VideoInCar.PlayerState(
                prepared = false,
                playing = false,
                positionSeconds = Ntda3VideoInCar.startMillis / 1000.0,
                durationSeconds = 0.0,
                bufferedSeconds = 0.0,
            )
        }
        val durationMs = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
        val positionMs = runCatching { mp.currentPosition }.getOrDefault(0).coerceAtLeast(0)
        val isPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
        val bufferedSec = (durationMs * (bufferedPercent / 100.0)) / 1000.0
        return VideoInCar.PlayerState(
            prepared = true,
            playing = isPlaying,
            positionSeconds = positionMs / 1000.0,
            durationSeconds = durationMs / 1000.0,
            bufferedSeconds = bufferedSec,
        )
    }

    private fun showControls() {
        updatePlayPause()
        updateTime()
        controlsOverlay.visibility = View.VISIBLE
        main.removeCallbacks(tick)
        main.postDelayed(tick, TICK_MILLIS)
        main.removeCallbacks(hideControls)
        if (!scrubbing) main.postDelayed(hideControls, CONTROLS_HIDE_MILLIS)
    }

    private fun updatePlayPause() {
        if (!::playPauseButton.isInitialized) return
        val playing = Ntda3VideoInCar.playing
        playPauseButton.text = getString(if (playing) R.string.niplay_video_pause else R.string.niplay_video_play)
    }

    private fun updateTime() {
        val mp = mediaPlayer
        val total = if (prepared && mp != null) runCatching { mp.duration }.getOrDefault(0) else 0
        val current = if (prepared && mp != null) runCatching { mp.currentPosition }.getOrDefault(0) else 0
        if (total <= 0) {
            timeBar.isEnabled = false
            timeBar.visibility = View.INVISIBLE
            durationText.text = ""
            positionText.text = if (prepared) formatTime(current.toLong()) else ""
            return
        }
        timeBar.isEnabled = true
        timeBar.visibility = View.VISIBLE
        durationText.text = formatTime(total.toLong())
        timeBar.max = total
        timeBar.secondaryProgress = (total.toLong() * bufferedPercent / 100L).toInt().coerceIn(0, total)
        if (!scrubbing) {
            timeBar.progress = current.coerceIn(0, total)
            positionText.text = formatTime(current.toLong())
        }
    }

    private fun formatTime(millis: Long): String {
        val seconds = (millis / 1000L).coerceAtLeast(0L)
        return if (seconds >= 3600L) {
            String.format(Locale.US, "%d:%02d:%02d", seconds / 3600L, (seconds / 60L) % 60L, seconds % 60L)
        } else {
            String.format(Locale.US, "%d:%02d", seconds / 60L, seconds % 60L)
        }
    }

    private fun releasePlayer() {
        abandonAudioFocus()
        val old = mediaPlayer
        mediaPlayer = null
        prepared = false
        preparing = false
        if (old != null) {
            runCatching { old.reset() }
            runCatching { old.release() }
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        val lastPos = if (prepared) runCatching { mediaPlayer?.currentPosition }.getOrNull() else null
        releasePlayer()
        if (Ntda3VideoInCar.activity === this) {
            Ntda3VideoInCar.onPlayerClosed(lastPos)
            Ntda3VideoInCar.activity = null
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    internal companion object {
        private const val TAG = "NiPlay-VideoPlayer"
        private const val TICK_MILLIS = 500L
        private const val CONTROLS_HIDE_MILLIS = 4_000L

        internal fun mapMediaError(what: Int, extra: Int): Int = when {
            extra == MediaPlayer.MEDIA_ERROR_IO || extra == MediaPlayer.MEDIA_ERROR_TIMED_OUT ->
                VideoInCar.ERROR_NETWORK
            what == MediaPlayer.MEDIA_ERROR_SERVER_DIED ||
                extra == MediaPlayer.MEDIA_ERROR_MALFORMED ||
                extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED ->
                VideoInCar.ERROR_DECODER
            else -> VideoInCar.ERROR_INCOMPATIBLE_ASSET
        }
    }
}
