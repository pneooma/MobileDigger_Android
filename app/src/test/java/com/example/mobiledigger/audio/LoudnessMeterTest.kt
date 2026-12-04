package com.example.mobiledigger.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class LoudnessMeterTest {
    private fun sine(m: LoudnessMeter, rate: Int, ch: Int, seconds: Double, amp: Double, hz: Double = 1000.0, onlyFirst: Boolean = false) {
        m.begin(rate, ch)
        val n = (rate * seconds).toInt()
        for (i in 0 until n) {
            val v = (amp * sin(2 * PI * hz * i / rate)).toFloat()
            for (c in 0 until ch) m.sample(if (onlyFirst && c > 0) 0f else v)
            m.endFrame()
        }
    }

    // EBU Tech 3341 reference points: a 1 kHz sine at -20 dBFS in both channels reads -20 LUFS.
    @Test fun stereoSineMinus20() = listOf(44100, 48000, 96000).forEach { r ->
        val m = LoudnessMeter(); sine(m, r, 2, 20.0, 0.1)
        assertEquals("rate $r", -20.0, m.integrated()!!, 0.1)
        assertEquals(-20.0, m.peakDb()!!, 0.05)
    }

    @Test fun oneChannelIsThreeDbQuieter() {
        val m = LoudnessMeter(); sine(m, 48000, 2, 10.0, 0.1, onlyFirst = true)
        assertEquals(-23.01, m.integrated()!!, 0.1)
    }

    @Test fun silenceAndShortAudio() {
        val m = LoudnessMeter(); sine(m, 48000, 2, 10.0, 0.0)
        assertNull(m.integrated())
        val s = LoudnessMeter(); sine(s, 48000, 2, 0.2, 0.5)
        assertNull(s.integrated())
    }

    // Relative gate: 20 s at -20 plus 20 s at -40 (more than 10 LU below) → the quiet part is ignored
    @Test fun relativeGateDropsQuietParts() {
        val m = LoudnessMeter(); m.begin(48000, 2)
        for (amp in listOf(0.1, 0.01)) for (i in 0 until 48000 * 20) {
            val v = (amp * sin(2 * PI * 1000.0 * i / 48000)).toFloat(); m.sample(v); m.sample(v); m.endFrame()
        }
        assertEquals(-20.0, m.integrated()!!, 0.2)
    }
}
