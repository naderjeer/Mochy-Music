// Ritmo Hero: a tap-along rhythm game on the song that's playing, built into Mochy Music
// (github.com/realidkroo/mochy-music). This file listens to the song and measures where new
// sounds start; the game page (assets/ritmohero/index.html) turns that into notes.

package com.mochyy.mochymusic.ritmohero

import android.util.Base64
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.mochyy.mochymusic.playback.audio.StreamPcmDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * What the game's note maker reads: for every ~11 ms frame, how much new sound started, overall
 * and in four bands from bass to treble. [packed] is base64 of little-endian floats: the overall
 * values (one per frame) followed by the band values (four per frame).
 */
class RhythmFeatures(
    val sampleRate: Int,
    val offsetSec: Double,
    val durationSec: Double,
    val frames: Int,
    val packed: String,
)

@UnstableApi
object RitmoHeroAnalyzer {
    const val FrameSize = 1024
    const val Hop = 256
    private const val MaxSongUs = 20L * 60 * 1_000_000

    /**
     * Reads [item] through the player's own data source (so streamed songs, cached songs and
     * songs on the phone all work) and measures it. [onProgress] gets 0..1 as it goes.
     */
    suspend fun analyze(
        factory: DataSource.Factory,
        item: MediaItem,
        durationMs: Long,
        onProgress: (Float) -> Unit,
    ): RhythmFeatures {
        val uri = item.localConfiguration?.uri ?: error("the song has no address to read")
        val key = item.localConfiguration?.customCacheKey?.takeIf { it.isNotBlank() }
            ?: item.mediaId.ifBlank { uri.toString() }
        val builder = FluxBuilder()
        var shown = 0f
        StreamPcmDecoder.decode(factory, uri, key, MaxSongUs) { pcm, channels, sampleRate, presentationUs ->
            builder.push(pcm, channels, sampleRate, presentationUs)
            if (durationMs > 0) {
                val progress = (presentationUs / 1_000f / durationMs).coerceIn(0f, 1f)
                if (progress - shown >= 0.01f) {
                    shown = progress
                    onProgress(progress)
                }
            }
        }
        return builder.finish() ?: error("no audio came through")
    }
}

/** Same maths as the web version of the game: spectral flux per band on a mono, ~22 kHz signal. */
private class FluxBuilder {
    private val n = RitmoHeroAnalyzer.FrameSize
    private val hop = RitmoHeroAnalyzer.Hop

    private var factor = 0
    private var rate = 0
    private var offsetSec = 0.0
    private var decimSum = 0f
    private var decimCount = 0

    private val ring = FloatArray(n)
    private var writeIndex = 0
    private var total = 0L

    private val window = FloatArray(n) { i -> (0.5 - 0.5 * cos(2.0 * PI * i / (n - 1))).toFloat() }
    private val rev = IntArray(n)
    private val cosT = FloatArray(n / 2) { k -> cos(2.0 * PI * k / n).toFloat() }
    private val sinT = FloatArray(n / 2) { k -> sin(2.0 * PI * k / n).toFloat() }
    private val re = FloatArray(n)
    private val im = FloatArray(n)

    private var edges = IntArray(5)
    private var bandWidth = FloatArray(4)
    private var prev = FloatArray(0)
    private var cur = FloatArray(0)
    private var frameCount = 0

    private var flux = FloatArray(4096)
    private var band = FloatArray(4096 * 4)

    init {
        val bits = log2(n.toDouble()).roundToInt()
        for (i in 0 until n) {
            var r = 0
            var x = i
            repeat(bits) {
                r = (r shl 1) or (x and 1)
                x = x shr 1
            }
            rev[i] = r
        }
    }

    private fun setUp(inputRate: Int, presentationUs: Long) {
        factor = if (inputRate > 32_000) 2 else 1
        rate = inputRate / factor
        offsetSec = presentationUs / 1_000_000.0
        val binHz = rate.toDouble() / n
        edges = intArrayOf(30, 150, 600, 2500, minOf(9000, rate / 2 - 1))
            .map { maxOf(1, (it / binHz).roundToInt()) }.toIntArray()
        bandWidth = FloatArray(4) { b -> (edges[b + 1] - edges[b]).coerceAtLeast(1).toFloat() }
        prev = FloatArray(edges[4])
        cur = FloatArray(edges[4])
    }

    fun push(pcm: ShortBuffer, channels: Int, sampleRate: Int, presentationUs: Long) {
        if (channels <= 0 || sampleRate <= 0) return
        if (factor == 0) setUp(sampleRate, presentationUs)
        while (pcm.remaining() >= channels) {
            var sum = 0f
            for (c in 0 until channels) sum += pcm.get()
            decimSum += sum / (channels * 32768f)
            decimCount++
            if (decimCount == factor) {
                addSample(decimSum / factor)
                decimSum = 0f
                decimCount = 0
            }
        }
    }

    private fun addSample(s: Float) {
        ring[writeIndex] = s
        writeIndex = (writeIndex + 1) % n
        total++
        if (total >= n && (total - n) % hop == 0L) frame()
    }

    private fun frame() {
        // oldest sample first, windowed, into bit-reversed order for the FFT
        for (i in 0 until n) {
            val s = ring[(writeIndex + i) % n] * window[i]
            val r = rev[i]
            re[r] = s
            im[r] = 0f
        }
        var size = 2
        while (size <= n) {
            val h = size shr 1
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in 0 until h) {
                    val a = i + j
                    val b = a + h
                    val c = cosT[k]
                    val sn = sinT[k]
                    val tr = re[b] * c + im[b] * sn
                    val ti = im[b] * c - re[b] * sn
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
        for (k in 1 until edges[4]) cur[k] = ln(1f + 20f * hypot(re[k], im[k]))
        ensureRoom()
        var tot = 0f
        for (b in 0 until 4) {
            var s = 0f
            for (k in edges[b] until edges[b + 1]) {
                val d = cur[k] - prev[k]
                if (d > 0f) s += d
            }
            s /= bandWidth[b]
            band[frameCount * 4 + b] = s
            tot += if (b == 0) s * 1.3f else s
        }
        flux[frameCount] = if (frameCount == 0) 0f else tot
        System.arraycopy(cur, 0, prev, 0, cur.size)
        frameCount++
    }

    private fun ensureRoom() {
        if (frameCount < flux.size) return
        flux = flux.copyOf(flux.size * 2)
        band = band.copyOf(flux.size * 4)
    }

    fun finish(): RhythmFeatures? {
        if (frameCount < 16 || rate <= 0) return null
        val bytes = ByteBuffer.allocate(frameCount * 5 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frameCount) bytes.putFloat(flux[i])
        for (i in 0 until frameCount * 4) bytes.putFloat(band[i])
        return RhythmFeatures(
            sampleRate = rate,
            offsetSec = offsetSec,
            durationSec = total.toDouble() / rate + offsetSec.coerceAtLeast(0.0),
            frames = frameCount,
            packed = Base64.encodeToString(bytes.array(), Base64.NO_WRAP),
        )
    }
}
