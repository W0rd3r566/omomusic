/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.dd3boh.outertune.ui.omo

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Deterministic, platform-independent DSP routines for local Omo Mix.
 * No cloud, no Android framework calls, no native dependencies.
 */
internal object OmoMixDsp {
    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    private const val WINDOW_MS = 10

    data class BeatGrid(
        val bpm: Double,
        val firstBeatSeconds: Double,
        val confidence: Double,
        val rms: Double
    )
    data class AutoSettings(
        val speedB: Double,
        val offsetSecondsB: Double,
        val volumeA: Double,
        val volumeB: Double
    )

    /**
     * Estimate beat period from the autocorrelation of a rectified onset envelope.
     * The onset envelope uses logarithmic RMS-energy changes at 10 ms resolution.
     * Works best for clear percussive music. A low-confidence analysis returns null.
     *
     * PCM16 little-endian mono/stereo input is consumed sequentially, not cached in RAM.
     * All arrays hold at most one double per 10 ms of audio.
     */
    fun estimateBeats(pcm: File, rate: Int, channels: Int, checkCancellation: () -> Unit = {}): BeatGrid? {
        require(rate in 8_000..192_000 && channels in 1..2)
        val windowFrames = max(80, (rate * WINDOW_MS / 1000))
        val bytesPerFrame = channels * 2
        val windowBytes = windowFrames * bytesPerFrame
        val buf = ByteArray(windowBytes)
        val energy = ArrayList<Double>()
        val input = BufferedInputStream(FileInputStream(pcm), 64 * 1024)
        input.use { stream ->
            while (true) {
                var size = 0
                while (size < buf.size) {
                    val n = stream.read(buf, size, buf.size - size)
                    if (n < 0) break
                    size += n
                }
                val frames = size / bytesPerFrame
                if (frames == 0) break
                var squares = 0.0
                for (i in 0 until frames) {
                    val k = i * bytesPerFrame
                    val left = (buf[k].toInt() and 255) or (buf[k + 1].toInt() shl 8)
                    var sample = left.toShort().toDouble()
                    if (channels == 2) {
                        val right = (buf[k + 2].toInt() and 255) or (buf[k + 3].toInt() shl 8)
                        sample = (sample + right.toShort().toDouble()) * 0.5
                    }
                    val v = sample / 32768.0
                    squares += v * v
                }
                energy.add(sqrt(squares / frames))
                if (energy.size % 128 == 0) checkCancellation()
                if (size < buf.size) break
            }
        }
        if (energy.size < 200) return null // less than 2 seconds
        val onset = DoubleArray(energy.size)
        var previous = 0.0
        var rootMeanSquare = 0.0
        for (i in energy.indices) {
            val current = energy[i]
            rootMeanSquare += current * current
            onset[i] = max(0.0, current - previous)
            previous = current
        }
        val rms = sqrt(rootMeanSquare / energy.size)
        if (rms < 0.001) return null
        val hz = rate.toDouble() / windowFrames
        val minLag = ceil(hz * 60 / 180).toInt()
        val maxLag = ceil(hz * 60 / 65).toInt()
        var bestLag = 0
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            checkCancellation()
            var dot = 0.0
            var powerA = 0.0
            var powerB = 0.0
            for (i in lag until onset.size) {
                val x = onset[i]
                val y = onset[i - lag]
                dot += x * y
                powerA += x * x
                powerB += y * y
            }
            val score = if (powerA > 1e-10 && powerB > 1e-10) dot / sqrt(powerA * powerB) else 0.0
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestLag == 0 || bestScore < 0.18) return null
        val bpm = 60.0 * hz / bestLag
        // First meaningful transient within the first four beat periods.
        val threshold = (onset.maxOrNull() ?: return null) * 0.28
        val first = onset.indices
            .take(min(onset.size, bestLag * 4))
            .firstOrNull { onset[it] >= threshold }
            ?: return null
        return BeatGrid(bpm, first / hz, bestScore, rms)
    }

    /**
     * Beat phase of B is aligned to A; speed adjustment changes pitch as well.
     * This intentionally does NOT claim to be time stretching or stem separation.
     * Returns null when tempos are incompatible with the safe ±25% range.
     */
    fun autoSettings(a: BeatGrid, b: BeatGrid): AutoSettings? {
        val speed = a.bpm / b.bpm
        if (!speed.isFinite() || speed !in 0.75..1.25) return null
        val offset = a.firstBeatSeconds - b.firstBeatSeconds / speed
        if (offset !in -10.0..10.0) return null
        // Conservative balancing: attenuate the louder track, never boost a quiet/noisy source.
        val reference = min(a.rms, b.rms).coerceAtLeast(0.00001)
        val ga = (reference / a.rms).coerceIn(0.25, 1.0) * 0.85
        val gb = (reference / b.rms).coerceIn(0.25, 1.0) * 0.85
        return AutoSettings(speed, offset, ga, gb)
    }

    fun fade(position: Double, length: Long, rate: Int, fadeMillis: Int = 20): Double {
        if (length <= 0L || position < 0.0 || position >= length) return 0.0
        val edge = max(1.0, rate * fadeMillis / 1000.0)
        return min(1.0, min(position / edge, (length - 1 - position) / edge)).coerceIn(0.0, 1.0)
    }

    /** Conservative peak-safe mixing, independent of track contents and without NaN. */
    fun safeSample(a: Double, b: Double, gainA: Double, gainB: Double): Int {
        require(gainA.isFinite() && gainB.isFinite() && gainA >= 0.0 && gainB >= 0.0)
        val headroom = max(1.0, gainA + gainB)
        val mixed = (a * gainA + b * gainB) / headroom
        return mixed.coerceIn(-32768.0, 32767.0).roundToInt()
    }

    /** WAVE PCM16 RIFF header. Throws rather than emitting malformed >4 GiB WAV. */
    fun waveHeader(frames: Long, rate: Int = SAMPLE_RATE, channels: Int = CHANNELS): ByteArray {
        require(frames >= 0 && rate in 8_000..192_000 && channels in 1..2)
        val bytes = frames * channels * 2L
        require(bytes in 0..(0xffff_ffffL - 36))
        val h = ByteArray(44)
        fun ascii(offset: Int, data: String) {
            data.toByteArray(Charsets.US_ASCII).copyInto(h, offset)
        }
        fun le(offset: Int, count: Int, number: Long) {
            for (i in 0 until count) h[offset + i] = ((number ushr (i * 8)) and 255).toByte()
        }
        ascii(0, "RIFF"); le(4, 4, bytes + 36)
        ascii(8, "WAVE"); ascii(12, "fmt "); le(16, 4, 16)
        le(20, 2, 1); le(22, 2, channels.toLong())
        le(24, 4, rate.toLong()); le(28, 4, (rate * channels * 2).toLong())
        le(32, 2, (channels * 2).toLong()); le(34, 2, 16)
        ascii(36, "data"); le(40, 4, bytes)
        return h
    }
}
