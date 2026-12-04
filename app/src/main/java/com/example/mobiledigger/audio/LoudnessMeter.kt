package com.example.mobiledigger.audio

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/** A loudness result: integrated LUFS over [seconds] of audio ([wholeTrack] = all of it). */
data class Loudness(val lufs: Double, val peakDb: Double?, val seconds: Float, val wholeTrack: Boolean) {
    /** "-9.8 LUFS" */
    val label: String get() = String.format(java.util.Locale.US, "%.1f LUFS", lufs)
}

/**
 * Integrated loudness (LUFS) per ITU-R BS.1770-4 / EBU R128, measured while audio streams past:
 * K-weighting per channel, 400 ms blocks every 100 ms, absolute (-70 LUFS) and relative (-10 LU)
 * gates. Memory: one number per 100 ms of audio (an hour ≈ 300 KB), never the samples.
 *
 * Feed it with [frame]: one call per sample frame, values in -1..1. Pure JVM, unit-tested.
 */
class LoudnessMeter {
    var sampleRate = 0
        private set
    var channels = 0
        private set
    private lateinit var weights: DoubleArray
    /** Filter history per channel: [x1, x2, y1, y2] of the shelf, then [y1, y2] of the high pass. */
    private lateinit var f: Array<DoubleArray>
    // Stage 1 (high shelf) and stage 2 (high pass) coefficients
    private var b0 = 0.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
    private var c1 = 0.0; private var c2 = 0.0

    private var subLen = 0          // frames per 100 ms
    private var subPos = 0
    private var subSum = 0.0
    private val sub = DoubleArray(4) // last four 100 ms energies (ring)
    private var subCount = 0L
    private var blocks = DoubleArray(1024)
    private var nBlocks = 0
    /** Frames measured so far. */
    var frames = 0L
        private set
    /** Highest absolute sample value seen (sample peak, not true peak). */
    var peak = 0.0
        private set

    /** Forgets everything (e.g. when a decoder gives up and another one starts over). */
    fun reset() { sampleRate = 0; channels = 0; nBlocks = 0; frames = 0; peak = 0.0 }

    fun begin(sampleRate: Int, channels: Int) {
        if (sampleRate == this.sampleRate && channels == this.channels) return
        this.sampleRate = sampleRate
        this.channels = channels
        // 5.1 (L R C LFE Ls Rs): LFE is left out and surrounds count 1.41×
        weights = DoubleArray(channels) { c -> if (channels == 6) doubleArrayOf(1.0, 1.0, 1.0, 0.0, 1.41, 1.41)[c] else 1.0 }
        f = Array(channels) { DoubleArray(6) }
        ch = 0
        val fs = sampleRate.toDouble()
        run {
            val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
            val k = tan(PI * f0 / fs)
            val vh = 10.0.pow(g / 20); val vb = vh.pow(0.4996667741545416)
            val a0 = 1 + k / q + k * k
            b0 = (vh + vb * k / q + k * k) / a0; b1 = 2 * (k * k - vh) / a0; b2 = (vh - vb * k / q + k * k) / a0
            a1 = 2 * (k * k - 1) / a0; a2 = (1 - k / q + k * k) / a0
        }
        run {
            val f0 = 38.13547087602444; val q = 0.5003270373238773
            val k = tan(PI * f0 / fs)
            val a0 = 1 + k / q + k * k
            c1 = 2 * (k * k - 1) / a0; c2 = (1 - k / q + k * k) / a0
        }
        subLen = (sampleRate / 10).coerceAtLeast(1)
        subPos = 0; subSum = 0.0; subCount = 0; nBlocks = 0; frames = 0; peak = 0.0
    }

    private var ch = 0

    /** Next sample of the current frame (channel order as in the file). */
    fun sample(x: Float) {
        val c = ch++
        if (c >= channels) return
        val v = x.toDouble()
        val a = if (v < 0) -v else v
        if (a > peak) peak = a
        val s = f[c]
        // Stage 1, high shelf: y = b0 x + b1 x1 + b2 x2 - a1 y1 - a2 y2
        val y = b0 * v + b1 * s[0] + b2 * s[1] - a1 * s[2] - a2 * s[3]
        // Stage 2, high pass (numerator 1, -2, 1) on the shelf output, whose history is s[2], s[3]
        val z = y - 2 * s[2] + s[3] - c1 * s[4] - c2 * s[5]
        s[1] = s[0]; s[0] = v
        s[3] = s[2]; s[2] = y
        s[5] = s[4]; s[4] = z
        subSum += weights[c] * z * z
    }

    /** Ends the current frame. */
    fun endFrame() {
        ch = 0
        frames++
        if (++subPos < subLen) return
        sub[(subCount % 4).toInt()] = subSum / subLen
        subCount++
        subPos = 0; subSum = 0.0
        if (subCount >= 4) {
            if (nBlocks == blocks.size) blocks = blocks.copyOf(blocks.size * 2)
            blocks[nBlocks++] = (sub[0] + sub[1] + sub[2] + sub[3]) / 4
        }
    }

    /** Integrated loudness in LUFS, or null when there's too little (or only silent) audio. */
    fun integrated(): Double? {
        val absGate = 10.0.pow((-70.0 + 0.691) / 10)
        var sum = 0.0; var n = 0
        for (i in 0 until nBlocks) if (blocks[i] > absGate) { sum += blocks[i]; n++ }
        if (n == 0) return null
        val relGate = sum / n * 0.1 // -10 LU
        var s2 = 0.0; var n2 = 0
        for (i in 0 until nBlocks) if (blocks[i] > absGate && blocks[i] > relGate) { s2 += blocks[i]; n2++ }
        if (n2 == 0) return null
        return -0.691 + 10 * log10(s2 / n2)
    }

    /** Sample peak in dBFS (null before any audio). */
    fun peakDb(): Double? = if (frames == 0L) null else if (peak <= 0.0) -144.0 else 20 * log10(peak)
}
