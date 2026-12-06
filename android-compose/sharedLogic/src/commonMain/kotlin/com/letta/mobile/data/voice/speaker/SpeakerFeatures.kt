package com.letta.mobile.data.voice.speaker

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Kaldi-compatible log mel filterbank features for 16 kHz mono speech, as the pinned speaker model
 * was trained on: 25 ms Povey-windowed frames every 10 ms (edges snipped), DC removed, pre-emphasis
 * 0.97, a 512-point power spectrum, 80 triangular mel bins from 20 Hz to Nyquist, natural log, then
 * the per-utterance mean of each bin subtracted. Samples are scaled to -1..1 first. No dither, so
 * the same audio always gives the same features. Pure: no device, model or clock.
 */
internal object SpeakerFeatures {
    const val SAMPLE_RATE_HZ = 16_000
    const val BINS = 80
    private const val FRAME = 400
    private const val SHIFT = 160
    private const val FFT = 512
    private const val PREEMPHASIS = 0.97
    private const val LOW_HZ = 20.0
    private const val FLOOR = 1.1920929e-7
    private val window = DoubleArray(FRAME) { (0.5 - 0.5 * cos(2 * PI * it / (FRAME - 1))).pow(0.85) }
    private val filters = melFilters()
    private val fft = RealFft(FFT)

    /** Frames [samples] yields; 0 when shorter than one frame. */
    fun frames(samples: Int): Int = if (samples < FRAME) 0 else 1 + (samples - FRAME) / SHIFT

    /** The features of [samples], frame-major ([frames] x [BINS]), mean-normalised; empty when too short. */
    fun compute(samples: ShortArray): FloatArray {
        val count = frames(samples.size)
        val out = FloatArray(count * BINS)
        val frame = DoubleArray(FFT)
        val power = DoubleArray(FFT / 2)
        for (index in 0 until count) {
            fill(samples, index * SHIFT, frame)
            fft.power(frame, power)
            for (bin in 0 until BINS) out[index * BINS + bin] = ln(max(filters[bin].apply(power), FLOOR)).toFloat()
        }
        subtractMeans(out, count)
        return out
    }

    private fun fill(samples: ShortArray, start: Int, frame: DoubleArray) {
        var mean = 0.0
        for (i in 0 until FRAME) {
            frame[i] = samples[start + i] / 32_768.0
            mean += frame[i]
        }
        mean /= FRAME
        for (i in 0 until FRAME) frame[i] -= mean
        for (i in FRAME - 1 downTo 1) frame[i] -= PREEMPHASIS * frame[i - 1]
        frame[0] -= PREEMPHASIS * frame[0]
        for (i in 0 until FRAME) frame[i] *= window[i]
        frame.fill(0.0, FRAME, FFT)
    }

    private fun subtractMeans(features: FloatArray, frames: Int) {
        if (frames == 0) return
        for (bin in 0 until BINS) {
            var sum = 0.0
            for (frame in 0 until frames) sum += features[frame * BINS + bin]
            val mean = (sum / frames).toFloat()
            for (frame in 0 until frames) features[frame * BINS + bin] -= mean
        }
    }

    private fun mel(hz: Double): Double = 1127.0 * ln(1.0 + hz / 700.0)

    private fun melFilters(): List<MelFilter> {
        val low = mel(LOW_HZ)
        val high = mel(SAMPLE_RATE_HZ / 2.0)
        val step = (high - low) / (BINS + 1)
        val mels = DoubleArray(FFT / 2) { mel(it * SAMPLE_RATE_HZ.toDouble() / FFT) }
        return List(BINS) { bin ->
            val left = low + bin * step
            val center = left + step
            val right = center + step
            val weights = DoubleArray(FFT / 2) { i ->
                val m = mels[i]
                when {
                    m <= left || m >= right -> 0.0
                    m <= center -> (m - left) / (center - left)
                    else -> (right - m) / (right - center)
                }
            }
            val first = weights.indexOfFirst { it > 0.0 }.coerceAtLeast(0)
            val last = weights.indexOfLast { it > 0.0 }.coerceAtLeast(first)
            MelFilter(first, weights.copyOfRange(first, last + 1))
        }
    }

    private class MelFilter(private val offset: Int, private val weights: DoubleArray) {
        fun apply(power: DoubleArray): Double {
            var sum = 0.0
            for (i in weights.indices) sum += weights[i] * power[offset + i]
            return sum
        }
    }
}

/** An in-place radix-2 FFT of a real frame of [size] (a power of two), for its power spectrum. */
private class RealFft(private val size: Int) {
    private val bits = size.countTrailingZeroBits()
    private val cosines = DoubleArray(size / 2) { cos(2 * PI * it / size) }
    private val sines = DoubleArray(size / 2) { -sin(2 * PI * it / size) }
    private val real = DoubleArray(size)
    private val imaginary = DoubleArray(size)

    init {
        require(size > 1 && size and (size - 1) == 0) { "FFT size must be a power of two" }
    }

    /** Writes |X[k]|^2 for k in 0 until power.size. */
    fun power(frame: DoubleArray, power: DoubleArray) {
        for (i in 0 until size) {
            real[reverse(i)] = frame[i]
            imaginary[i] = 0.0
        }
        var length = 2
        while (length <= size) {
            val half = length / 2
            val stride = size / length
            for (start in 0 until size step length) {
                for (k in 0 until half) {
                    val c = cosines[k * stride]
                    val s = sines[k * stride]
                    val a = start + k
                    val b = a + half
                    val tr = real[b] * c - imaginary[b] * s
                    val ti = real[b] * s + imaginary[b] * c
                    real[b] = real[a] - tr
                    imaginary[b] = imaginary[a] - ti
                    real[a] += tr
                    imaginary[a] += ti
                }
            }
            length *= 2
        }
        for (k in power.indices) power[k] = real[k] * real[k] + imaginary[k] * imaginary[k]
    }

    private fun reverse(value: Int): Int {
        var result = 0
        var rest = value
        repeat(bits) {
            result = (result shl 1) or (rest and 1)
            rest = rest shr 1
        }
        return result
    }
}
