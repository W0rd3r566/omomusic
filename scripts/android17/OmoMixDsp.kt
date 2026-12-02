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
                    val leftNorm = left.toShort().toDouble() / 32768.0
                    var power = leftNorm * leftNorm
                    if (channels == 2) {
                        val right = (buf[k + 2].toInt() and 255) or (buf[k + 3].toInt() shl 8)
                        val rightNorm = right.toShort().toDouble() / 32768.0
                        power = 0.5 * (power + rightNorm * rightNorm)
                    }
                    squares += power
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

    /** A bounded source reader; only 16 KB of PCM is retained for each track. */
    private class PcmReader(private val file: File, private val channels: Int) : java.io.Closeable {
        private val raf = java.io.RandomAccessFile(file, "r")
        private val cache = ByteArray(16 * 1024)
        private var cachedFrom = -1L
        private var cachedBytes = 0
        val frames: Long = file.length() / (channels * 2)
        init { require(file.length() % (channels * 2) == 0L && frames > 0) }

        private fun atFrame(frame: Long, ch: Int): Double {
            if (frame < 0 || frame >= frames) return 0.0
            val offset = (frame * channels + min(ch, channels - 1)) * 2L
            if (offset < cachedFrom || offset + 2 > cachedFrom + cachedBytes) {
                cachedFrom = offset / cache.size * cache.size
                raf.seek(cachedFrom)
                cachedBytes = min(cache.size.toLong(), file.length() - cachedFrom).toInt()
                raf.readFully(cache, 0, cachedBytes)
            }
            val i = (offset - cachedFrom).toInt()
            return ((cache[i].toInt() and 255) or (cache[i + 1].toInt() shl 8)).toShort().toDouble()
        }

        /** Cubic interpolation with bounded overshoot to protect PCM peaks. */
        fun sample(position: Double, ch: Int): Double {
            if (position < 0.0 || position >= frames) return 0.0
            val base = position.toLong()
            val t = position - base
            val p1 = atFrame(base, ch)
            if (t == 0.0) return p1 // most standard 44.1k sources bypass interpolation
            val p0 = atFrame(base - 1, ch)
            val p2 = atFrame(base + 1, ch)
            val p3 = atFrame(base + 2, ch)
            val interpolated = p1 + 0.5 * t * (p2 - p0 +
                t * (2 * p0 - 5 * p1 + 4 * p2 - p3 +
                t * (3 * (p1 - p2) + p3 - p0)))
            return interpolated.coerceIn(min(p1, p2), max(p1, p2))
        }
        override fun close() = raf.close()
    }

    /**
     * Portable streaming file renderer. Writes 4096 interleaved stereo frames per block
     * so memory use does not depend on song duration. No Android classes or network.
     * B's speed currently changes pitch (a separate high-quality time stretch is future work).
     */
    fun renderDecoded(
        fileA: File, rateA: Int, channelsA: Int,
        fileB: File, rateB: Int, channelsB: Int,
        output: File, gainA: Double, gainB: Double,
        offsetSecondsB: Double, speedB: Double,
        checkCancelled: () -> Unit = {}
    ) {
        require(rateA in 8_000..192_000 && rateB in 8_000..192_000)
        require(channelsA in 1..2 && channelsB in 1..2)
        require(gainA in 0.0..1.0 && gainB in 0.0..1.0)
        require(speedB in 0.75..1.25 && offsetSecondsB in -10.0..10.0)
        require(output.absolutePath != fileA.absolutePath && output.absolutePath != fileB.absolutePath)
        val frameA = fileA.length() / (channelsA * 2)
        val frameB = fileB.length() / (channelsB * 2)
        val shift = offsetSecondsB * SAMPLE_RATE
        // Zero on the timeline is the earlier of the two sources. Negative B offsets
        // delay A instead of silently truncating the beginning of B.
        val startA = max(0.0, -shift)
        val startB = max(0.0, shift)
        val total = ceil(max(
            startA + frameA.toDouble() * SAMPLE_RATE / rateA,
            startB + frameB.toDouble() * SAMPLE_RATE / rateB / speedB
        )).toLong()
        require(total in 1..(SAMPLE_RATE * 60L * 20L))
        var complete = false
        try {
            PcmReader(fileA, channelsA).use { a ->
                PcmReader(fileB, channelsB).use { b ->
                    output.outputStream().buffered(64 * 1024).use { out ->
                        out.write(waveHeader(total))
                        val blockFrames = 4096
                        val bytes = ByteArray(blockFrames * 4)
                        var position = 0L
                        while (position < total) {
                            checkCancelled()
                            val batch = min(blockFrames.toLong(), total - position).toInt()
                            for (i in 0 until batch) {
                                val frame = position + i
                                val x = (frame - startA) * rateA / SAMPLE_RATE
                                val y = (frame - startB) * rateB / SAMPLE_RATE * speedB
                                val fadeA = fade(x, a.frames, rateA)
                                val fadeB = fade(y, b.frames, rateB)
                                for (ch in 0..1) {
                                    val value = safeSample(
                                        a.sample(x, ch) * fadeA,
                                        b.sample(y, ch) * fadeB,
                                        gainA, gainB
                                    )
                                    val k = i * 4 + ch * 2
                                    bytes[k] = (value and 255).toByte()
                                    bytes[k + 1] = ((value ushr 8) and 255).toByte()
                                }
                            }
                            out.write(bytes, 0, batch * 4)
                            position += batch
                        }
                    }
                }
            }
            complete = true
        } finally {
            if (!complete) output.delete()
        }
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
