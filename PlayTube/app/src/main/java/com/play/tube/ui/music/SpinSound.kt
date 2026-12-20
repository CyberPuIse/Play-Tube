package com.play.tube.ui.music

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * The "tr-tr-tr" of a freewheel: a short filtered noise burst plus a tiny
 * metallic tick, synthesised in code (no audio files shipped) and played
 * through a SoundPool so dozens of clicks per second stay cheap.
 */
class SpinSound(context: Context) {

    private val pool: SoundPool = SoundPool.Builder()
        .setMaxStreams(12)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()

    private var forwardId = 0
    private var backwardId = 0
    private val ready = HashSet<Int>()

    init {
        pool.setOnLoadCompleteListener { _, id, status -> if (status == 0) ready.add(id) }
        runCatching {
            val dir = context.cacheDir
            forwardId = pool.load(writeWav(File(dir, "spin_fwd.wav"), 2600.0, 1500.0), 1)
            backwardId = pool.load(writeWav(File(dir, "spin_back.wav"), 1900.0, 1050.0), 1)
        }
    }

    /** [volume] 0..1, [forward] spin direction. */
    fun click(volume: Float, forward: Boolean) {
        val id = if (forward) forwardId else backwardId
        if (id == 0 || id !in ready) return
        val rate = 0.85f + Random.nextFloat() * 0.4f
        val v = volume.coerceIn(0f, 1f)
        pool.play(id, v, v, 1, 0, rate)
    }

    fun release() {
        runCatching { pool.release() }
    }

    // ----- synthesis -----

    private fun writeWav(file: File, noiseHz: Double, tickHz: Double): String {
        val sr = 44100
        val n = (sr * 0.03).toInt()
        val noise = FloatArray(n)
        val rnd = Random(7)
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val cubic = Math.pow(1.0 - i.toDouble() / n, 3.0)
            noise[i] = ((rnd.nextFloat() * 2f - 1f) * cubic * exp(-t * 246.7)).toFloat()
        }
        // Band-pass (RBJ cookbook), Q = 1.4.
        val w0 = 2 * PI * noiseHz / sr
        val alpha = sin(w0) / (2 * 1.4)
        val b0 = alpha
        val b2 = -alpha
        val a0 = 1 + alpha
        val a1 = -2 * cos(w0)
        val a2 = 1 - alpha
        val out = FloatArray(n)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (i in 0 until n) {
            val x0 = noise[i].toDouble()
            val y0 = (b0 / a0) * x0 + (b2 / a0) * x2 - (a1 / a0) * y1 - (a2 / a0) * y2
            x2 = x1; x1 = x0; y2 = y1; y1 = y0
            out[i] = y0.toFloat()
        }
        // Tiny square-wave tick on top.
        val tickN = (sr * 0.012).toInt()
        for (i in 0 until minOf(tickN, n)) {
            val t = i.toDouble() / sr
            val sq = if (sin(2 * PI * tickHz * t) >= 0) 1f else -1f
            out[i] += (sq * 0.12 * exp(-t * 575.0)).toFloat() * peak(out)
        }
        val m = out.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-6f)
        val pcm = ShortArray(n) { ((out[it] / m) * 0.95f * 32767f).toInt().toShort() }

        RandomAccessFile(file, "rw").use { f ->
            f.setLength(0)
            val dataLen = n * 2
            fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
            fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
            f.writeBytes("RIFF"); f.write(le32(36 + dataLen)); f.writeBytes("WAVE")
            f.writeBytes("fmt "); f.write(le32(16)); f.write(le16(1)); f.write(le16(1))
            f.write(le32(sr)); f.write(le32(sr * 2)); f.write(le16(2)); f.write(le16(16))
            f.writeBytes("data"); f.write(le32(dataLen))
            val buf = ByteArray(dataLen)
            for (i in 0 until n) {
                buf[i * 2] = pcm[i].toInt().toByte()
                buf[i * 2 + 1] = (pcm[i].toInt() shr 8).toByte()
            }
            f.write(buf)
        }
        return file.absolutePath
    }

    private fun peak(a: FloatArray): Float = a.maxOf { kotlin.math.abs(it) }.coerceAtLeast(1e-6f)
}
