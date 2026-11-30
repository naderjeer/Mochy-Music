// Ritmo Hero: a tap-along rhythm game on the song that's playing, built into Mochy Music
// (github.com/realidkroo/mochy-music). This file opens the game full screen over the player and
// connects it to Mochy: the game reads the player's position, and asks it to play and pause.

package com.mochyy.mochymusic.ritmohero

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.LruCache
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.mochyy.mochymusic.LocalPlayerConnection
import com.mochyy.mochymusic.playback.PlayerConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

/** The game, full screen. Closing it (back, or "Volver a Mochy" in the game) calls [onDismiss]. */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun RitmoHeroDialog(onDismiss: () -> Unit) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    val bridge = remember(playerConnection) {
        RitmoHeroBridge(context.applicationContext, playerConnection, scope) { dismiss() }
    }
    // the game asks for the position many times a second; it's read here once a frame, on the main thread
    LaunchedEffect(bridge) {
        while (true) {
            withFrameNanos { }
            bridge.tick()
        }
    }
    DisposableEffect(bridge) {
        bridge.attach()
        onDispose { bridge.detach() }
    }
    Dialog(
        onDismissRequest = { dismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0D0221))
                .systemBarsPadding(),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> createGameView(ctx, bridge) },
                onRelease = { view ->
                    bridge.webView = null
                    view.stopLoading()
                    view.destroy()
                },
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
private fun createGameView(context: Context, bridge: RitmoHeroBridge): WebView =
    WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setBackgroundColor(android.graphics.Color.rgb(13, 2, 33))
        keepScreenOn = true
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowContentAccess = false
        settings.allowFileAccess = false
        addJavascriptInterface(bridge, "MochyBridge")
        bridge.webView = this
        loadUrl("file:///android_asset/ritmohero/index.html")
    }

/**
 * What the game page can call (window.MochyBridge). These run on a WebView thread, so they only
 * read values [tick] saved, and hand anything that touches the player to the main thread.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class RitmoHeroBridge(
    private val appContext: Context,
    private val connection: PlayerConnection,
    private val scope: CoroutineScope,
    private val onClose: () -> Unit,
) : Player.Listener {
    var webView: WebView? = null

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var positionMs = 0L
    @Volatile private var stampNs = 0L
    @Volatile private var playing = false
    @Volatile private var wantsPlay = false
    @Volatile private var speed = 1f
    @Volatile private var features: RhythmFeatures? = null
    @Volatile private var songJson = "{}"

    private var analysis: Job? = null
    private var wasPlaying = false
    private var gameStarted = false

    fun attach() {
        val player = connection.player
        wasPlaying = player.isPlaying
        // the game starts the song from the top itself, so it stops here while you pick a difficulty
        if (wasPlaying) connection.pause()
        player.addListener(this)
        tick()
        updateSong()
    }

    fun detach() {
        runCatching { connection.player.removeListener(this) }
        analysis?.cancel()
        main.removeCallbacksAndMessages(null)
        // after a game the song stays paused; if you only looked, it carries on as before
        if (gameStarted) {
            if (connection.player.isPlaying) connection.pause()
        } else if (wasPlaying) {
            connection.play()
        }
    }

    // the position Mochy reports only moves when its playback loop wakes (every ~100 ms), so the
    // clock is anchored on the moment it last moved and runs on from there between wakes
    private var lastRawMs = Long.MIN_VALUE

    fun tick() {
        val player = connection.player
        val raw = player.currentPosition
        val now = SystemClock.elapsedRealtimeNanos()
        val nowPlaying = player.isPlaying
        if (raw != lastRawMs || !nowPlaying || !playing) {
            lastRawMs = raw
            positionMs = raw
            stampNs = now
        }
        playing = nowPlaying
        wantsPlay = player.playWhenReady
        speed = player.playbackParameters.speed
    }

    private fun updateSong() {
        val player = connection.player
        val item = player.currentMediaItem
        val meta = connection.mediaMetadata.value
        val durationMs = player.duration.takeIf { it > 0 } ?: ((meta?.duration ?: 0) * 1000L)
        songJson = JSONObject()
            .put("id", item?.mediaId.orEmpty())
            .put("title", meta?.title ?: item?.mediaMetadata?.title?.toString().orEmpty())
            .put("artist", meta?.artists?.joinToString(", ") { it.name }.orEmpty())
            .put("durationMs", durationMs)
            .toString()
    }

    private fun js(code: String) {
        main.post { webView?.evaluateJavascript(code, null) }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        updateSong()
        features = null
        js("window.RH&&RH.appSongChanged()")
    }

    private fun startAnalysis() {
        val player = connection.player
        val item = player.currentMediaItem
        if (item == null) {
            js("window.RH&&RH.appError(${JSONObject.quote("No hay ninguna canción en Mochy. Elige una y vuelve a abrir el juego.")})")
            return
        }
        updateSong()
        val id = item.mediaId
        cache.get(id)?.let {
            features = it
            js("window.RH&&RH.appReady()")
            return
        }
        features = null
        analysis?.cancel()
        val durationMs = player.duration.takeIf { it > 0 } ?: 0L
        val factory = connection.service.shareDataSourceFactory()
        analysis = scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    RitmoHeroAnalyzer.analyze(factory, item, durationMs) { p -> js("window.RH&&RH.appProgress($p)") }
                }
                cache.put(id, result)
                if (connection.player.currentMediaItem?.mediaId == id) {
                    features = result
                    js("window.RH&&RH.appReady()")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("RitmoHero").w(e, "analysis failed for %s", id)
                js("window.RH&&RH.appError(${JSONObject.quote("No pude escuchar esta canción. Revisa tu conexión o prueba con otra.")})")
            }
        }
    }

    // ---- called by the game page ----

    /** Where the song is, in ms, moved on by the time since the last frame so the notes glide. */
    @JavascriptInterface
    fun position(): Double {
        val base = positionMs.toDouble()
        if (!playing) return base
        val sinceMs = (SystemClock.elapsedRealtimeNanos() - stampNs) / 1_000_000.0
        return base + sinceMs.coerceIn(0.0, 300.0) * speed
    }

    @JavascriptInterface
    fun isPlaying(): Boolean = playing

    /** False once someone paused (here, the notification or headphones); true while it only buffers. */
    @JavascriptInterface
    fun wantsToPlay(): Boolean = wantsPlay

    @JavascriptInterface
    fun song(): String = songJson

    @JavascriptInterface
    fun analyze() {
        main.post { startAnalysis() }
    }

    @JavascriptInterface
    fun featuresMeta(): String {
        val f = features ?: return ""
        return JSONObject()
            .put("sampleRate", f.sampleRate)
            .put("offset", f.offsetSec)
            .put("duration", f.durationSec)
            .put("frames", f.frames)
            .toString()
    }

    @JavascriptInterface
    fun features(): String = features?.packed.orEmpty()

    /** Back to the top and paused, ready for the countdown. */
    @JavascriptInterface
    fun restart() {
        main.post {
            gameStarted = true
            connection.pause()
            connection.seekTo(0L)
        }
    }

    @JavascriptInterface
    fun play() {
        main.post {
            gameStarted = true
            connection.play()
        }
    }

    @JavascriptInterface
    fun pause() {
        main.post { connection.pause() }
    }

    @JavascriptInterface
    fun close() {
        main.post { onClose() }
    }

    @JavascriptInterface
    fun vibrate(ms: Int) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return
        val length = ms.coerceIn(1, 200).toLong()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(length, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(length)
            }
        }
    }

    private companion object {
        // a few songs' measurements, so "otra vez" or reopening the game doesn't listen again
        val cache = LruCache<String, RhythmFeatures>(4)
    }
}
