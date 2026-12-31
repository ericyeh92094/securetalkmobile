package com.securetalk_android.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A streaming audio resampler used to convert raw AudioRecord capture down
 * to the 16 kHz rate that Silero VAD + SenseVoice / other sherpa-onnx
 * recognizers expect internally.
 *
 * The [Decimator3To1] variant is a fixed 48 kHz → 16 kHz decimator built from
 * a Hann-windowed sinc FIR anti-alias filter. Its cutoff (~7.9 kHz) mirrors
 * the `LinearResample(inputRate, 16000, 0.99 * 0.5 * 16000, filter_width=6)`
 * that sherpa-onnx's C++ side uses whenever `AcceptWaveform` is fed with a
 * mismatching rate. Doing the resample once here in Kotlin lets us keep the
 * VAD input aligned at 16 kHz (Silero requires exactly 512-sample / 32 ms
 * windows) while capturing at the microphone's native rate to avoid Android's
 * built-in resampler.
 */
interface AudioResampler {
    /** Reset any internal streaming state (call when starting a new session). */
    fun reset()

    /** Feed input samples; returns any output samples that can now be emitted. */
    fun process(input: FloatArray): FloatArray

    companion object {
        /**
         * Create an appropriate resampler for [inputRate] → 16000 Hz, or `null`
         * if no resampling is needed (input already at 16 kHz).
         *
         * Currently only the exact 3:1 case (48000 → 16000) is supported with a
         * high-quality FIR. For any other rate we return `null` and the caller
         * should either open the source at a supported rate or pass the raw
         * captured samples straight to `stream.acceptWaveform(samples, rate)`
         * for the recognizer path (sherpa-onnx will resample internally there).
         */
        @JvmStatic
        @Suppress("unused")  // Called from FloatingAsrService + MainActivity; IDE indexer occasionally misses cross-file usages.
        fun forCaptureRate(inputRate: Int): AudioResampler? = when (inputRate) {
            16000 -> null
            48000 -> Decimator3To1()
            else -> null
        }
    }
}

/**
 * Fixed 48 kHz → 16 kHz decimator. Streams input through a 63-tap Hann-windowed
 * sinc lowpass at ~7.9 kHz, then keeps every 3rd sample. Streaming state is
 * kept in [pending] so successive [process] calls seamlessly stitch together.
 */
class Decimator3To1 : AudioResampler {
    private var pending: FloatArray = FloatArray(0)

    override fun reset() {
        pending = FloatArray(0)
    }

    override fun process(input: FloatArray): FloatArray {
        if (input.isEmpty()) return FloatArray(0)

        // Concatenate the tail from the previous call with the new input.
        val combined = FloatArray(pending.size + input.size)
        System.arraycopy(pending, 0, combined, 0, pending.size)
        System.arraycopy(input, 0, combined, pending.size, input.size)

        // Number of output samples we can emit: we need N samples per FIR
        // convolution starting at pos, and pos advances by R after each one.
        val numOut = if (combined.size >= N) 1 + (combined.size - N) / R else 0
        val out = FloatArray(numOut)

        var pos = 0
        for (i in 0 until numOut) {
            var acc = 0.0f
            var j = pos
            for (k in 0 until N) {
                acc += TAPS[k] * combined[j]
                j++
            }
            out[i] = acc
            pos += R
        }

        // Keep the unprocessed tail (which becomes the start of the next FIR
        // window on the next call) as the new streaming state.
        pending = if (pos < combined.size) {
            combined.copyOfRange(pos, combined.size)
        } else {
            FloatArray(0)
        }
        return out
    }

    companion object {
        private const val N = 63           // FIR length (odd)
        private const val HALF = N / 2     // = 31
        private const val R = 3            // decimation ratio (48 kHz / 16 kHz)

        /**
         * Hann-windowed sinc lowpass. Cutoff = 7920 Hz (0.99 × 8000, matching
         * sherpa-onnx's `LinearResample(..., 0.99 * 0.5 * 16000, 6)`). The
         * cutoff is expressed relative to the input rate's Nyquist (24 000 Hz)
         * so it stays below the 16 kHz-target Nyquist and prevents aliasing
         * during the 3:1 decimation.
         */
        private val TAPS: FloatArray = run {
            val cutoffNorm = 7920.0 / 24000.0  // ≈ 0.33 of input Nyquist
            val taps = DoubleArray(N)
            var sum = 0.0
            for (i in 0 until N) {
                val n = i - HALF
                val sinc = if (n == 0) {
                    cutoffNorm
                } else {
                    sin(PI * cutoffNorm * n) / (PI * n)
                }
                val window = 0.5 - 0.5 * cos(2.0 * PI * i / (N - 1))
                val v = sinc * window
                taps[i] = v
                sum += v
            }
            // Normalize DC gain to 1 so the output has the same amplitude as
            // the input (important so downstream VAD/energy thresholds stay
            // comparable to the un-resampled 16 kHz path).
            val out = FloatArray(N)
            for (i in 0 until N) out[i] = (taps[i] / sum).toFloat()
            out
        }
    }
}

