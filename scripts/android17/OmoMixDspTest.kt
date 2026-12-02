/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.dd3boh.outertune.ui.omo

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.abs

class OmoMixDspTest {
    private fun le(h: ByteArray, offset: Int, bytes: Int): Long {
        var result = 0L
        repeat(bytes) { i -> result = result or ((h[offset + i].toLong() and 255) shl (i * 8)) }
        return result
    }

    private fun pulseTrack(bpm: Int, sampleRate: Int = 44_100, durationSeconds: Int = 8): File {
        val file = File.createTempFile("omo-mix-pulses-", ".pcm")
        file.deleteOnExit()
        val stride = sampleRate * 60 / bpm
        // Explicit mono PCM16 little endian with 4 ms impulses. No WAV header.
        file.outputStream().buffered().use { out ->
            repeat(sampleRate * durationSeconds) { n ->
                val value = if (n % stride < sampleRate / 250) 21_000 else 0
                out.write(value and 255)
                out.write((value shr 8) and 255)
            }
        }
        return file
    }

    @Test fun detects120BpmInStreamingMono() {
        val file = pulseTrack(120)
        try {
            val result = OmoMixDsp.estimateBeats(file, 44_100, 1)
            assertNotNull(result)
            assertEquals(120.0, result!!.bpm, 2.0)
            assertTrue(result.confidence >= 0.18)
            assertTrue(abs(result.firstBeatSeconds) < 0.05)
        } finally { file.delete() }
    }

    @Test fun silenceDoesNotFabricateBeatGrid() {
        val file = File.createTempFile("omo-silence-", ".pcm")
        try {
            file.outputStream().buffered().use { it.write(ByteArray(44100 * 2 * 3)) }
            assertNull(OmoMixDsp.estimateBeats(file, 44_100, 1))
        } finally { file.delete() }
    }

    @Test fun autoMixAlignsBeatPhaseAndBalancesWithoutBoost() {
        val a = OmoMixDsp.BeatGrid(120.0, 0.1, 0.85, 0.22)
        val b = OmoMixDsp.BeatGrid(100.0, 0.2, 0.8, 0.11)
        val result = OmoMixDsp.autoSettings(a, b)!!
        assertEquals(1.2, result.speedB, 0.00001)
        assertEquals(0.1 - 0.2 / 1.2, result.offsetSecondsB, 0.00001)
        assertTrue(result.volumeA < result.volumeB)
        assertTrue(result.volumeA <= 1.0 && result.volumeB <= 1.0)
        assertNull(OmoMixDsp.autoSettings(a, b.copy(bpm = 65.0)))
    }

    @Test fun waveHeaderIsCorrectPcmStereo44100AndDuration() {
        val seconds = 123
        val frames = seconds * 44_100L
        val h = OmoMixDsp.waveHeader(frames)
        assertEquals(44, h.size)
        assertEquals("RIFF", String(h.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(h.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals("fmt ", String(h.copyOfRange(12, 16), Charsets.US_ASCII))
        assertEquals("data", String(h.copyOfRange(36, 40), Charsets.US_ASCII))
        assertEquals(1L, le(h, 20, 2)) // PCM encoding
        assertEquals(2L, le(h, 22, 2)) // stereo
        assertEquals(44_100L, le(h, 24, 4)) // sample rate
        assertEquals(176_400L, le(h, 28, 4)) // byte rate
        assertEquals(4L, le(h, 32, 2)) // frame size
        assertEquals(16L, le(h, 34, 2)) // bit depth
        assertEquals(frames * 4L, le(h, 40, 4))
        assertEquals(frames * 4L + 36L, le(h, 4, 4))
    }

    @Test fun peakSafeMixNeverClipsAndFadesAtEdges() {
        assertEquals(0, OmoMixDsp.safeSample(0.0, 0.0, 1.0, 1.0))
        assertEquals(32767, OmoMixDsp.safeSample(32767.0, 32767.0, 1.0, 1.0))
        assertEquals(-32768, OmoMixDsp.safeSample(-32768.0, -32768.0, 1.0, 1.0))
        assertTrue(OmoMixDsp.safeSample(32767.0, -32768.0, 0.9, 0.9) in -32768..32767)
        assertEquals(0.0, OmoMixDsp.fade(0.0, 44_100L, 44_100), 0.0)
        assertEquals(1.0, OmoMixDsp.fade(22_050.0, 44_100L, 44_100), 0.0)
        assertEquals(0.0, OmoMixDsp.fade(44_099.0, 44_100L, 44_100), 0.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidRiffSizeRejected() {
        OmoMixDsp.waveHeader(2_000_000_000L)
    }
}
