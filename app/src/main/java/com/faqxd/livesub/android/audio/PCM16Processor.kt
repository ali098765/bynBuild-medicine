package com.faqxd.livesub.android.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Port of `pcm_processor.py:PCM16Downsampler`.
 *
 * Convert multi-channel Float32 PCM at an arbitrary sample rate to mono
 * 16 kHz PCM16 little-endian bytes, suitable for Gemini Live's
 * `audio/pcm;rate=16000` realtime input.
 *
 * Uses linear interpolation (same as the Python implementation); Android's
 * AudioRecord normally hands us 16 kHz mono already when we request it, so
 * in practice the resampler is rarely exercised — but we keep it for parity
 * with the Windows / macOS versions that capture at the device's native rate.
 */
class PCM16Downsampler(private val targetRate: Int = 16000) {

    private var lastSrcRate = 0
    private var lastChannels = 0
    private var nextSourceOffset = 0.0
    private var tailSample: Float? = null
    // 2nd-order Butterworth low-pass filter state (anti-aliasing before downsample).
    private var lpB0 = 1.0
    private var lpB1 = 0.0
    private var lpB2 = 0.0
    private var lpA1 = 0.0
    private var lpA2 = 0.0
    private var lpX1 = 0.0
    private var lpX2 = 0.0
    private var lpY1 = 0.0
    private var lpY2 = 0.0
    private var lpEnabled = false

    /**
     * @param samples Float32 PCM samples, shape (frames,) or (frames, channels)
     *        flattened row-major (i.e. `samples[frame * channels + ch]`).
     * @param srcRate Native sample rate of the input.
     * @param channels Number of interleaved channels in `samples`.
     * @return Mono 16 kHz PCM16 bytes (little-endian).
     */
    fun convert(samples: FloatArray, srcRate: Int, channels: Int = 1): ByteArray {
        if (samples.isEmpty() || srcRate <= 0 || channels <= 0) return ByteArray(0)
        if (srcRate != lastSrcRate || channels != lastChannels) {
            reset()
            lastSrcRate = srcRate
            lastChannels = channels
            configureLowPass(srcRate)
        }

        // Downmix to mono
        val mono: FloatArray = if (channels == 1) {
            samples
        } else {
            val frameCount = samples.size / channels
            FloatArray(frameCount) { f ->
                var sum = 0f
                for (ch in 0 until channels) sum += samples[f * channels + ch]
                sum / channels
            }
        }
        if (mono.isEmpty()) return ByteArray(0)

        // Resample (linear interpolation)
        val filtered = if (lpEnabled) applyLowPass(mono) else mono
        val resampled: FloatArray = if (srcRate == targetRate) {
            nextSourceOffset = 0.0
            tailSample = filtered.lastOrNull()
            filtered
        } else {
            resampleContinuous(filtered, srcRate)
        }

        // Clip + convert to int16 LE
        val out = ByteArray(resampled.size * 2)
        val shortBuf: ShortBuffer =
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in resampled.indices) {
            val v = resampled[i]
            val clamped = when {
                v > 1f -> 1f
                v < -1f -> -1f
                else -> v
            }
            shortBuf.put((clamped * 32767f).toInt().toShort())
        }
        return out
    }

    fun reset() {
        nextSourceOffset = 0.0
        tailSample = null
        lastSrcRate = 0
        lastChannels = 0
        lpX1 = 0.0
        lpX2 = 0.0
        lpY1 = 0.0
        lpY2 = 0.0
        lpEnabled = false
    }

    private fun configureLowPass(srcRate: Int) {
        if (srcRate <= targetRate) {
            lpEnabled = false
            return
        }
        // Cutoff slightly below Nyquist of targetRate (e.g. ~6.88 kHz for 16 kHz)
        // to suppress aliasing distortion on crisp speech consonants (s, sh, t, f).
        val cutoff = targetRate * 0.43
        val omega = 2.0 * Math.PI * cutoff / srcRate.toDouble()
        val sinW = kotlin.math.sin(omega)
        val cosW = kotlin.math.cos(omega)
        val alpha = sinW / kotlin.math.sqrt(2.0) // Butterworth Q = 1/sqrt(2)
        val a0 = 1.0 + alpha
        lpB0 = ((1.0 - cosW) / 2.0) / a0
        lpB1 = (1.0 - cosW) / a0
        lpB2 = ((1.0 - cosW) / 2.0) / a0
        lpA1 = (-2.0 * cosW) / a0
        lpA2 = (1.0 - alpha) / a0
        lpEnabled = true
    }

    private fun applyLowPass(input: FloatArray): FloatArray {
        val out = FloatArray(input.size)
        for (i in input.indices) {
            val x0 = input[i].toDouble()
            val y0 = lpB0 * x0 + lpB1 * lpX1 + lpB2 * lpX2 - lpA1 * lpY1 - lpA2 * lpY2
            lpX2 = lpX1; lpX1 = x0
            lpY2 = lpY1; lpY1 = y0
            out[i] = y0.toFloat()
        }
        return out
    }

    private fun resampleContinuous(mono: FloatArray, srcRate: Int): FloatArray {
        val previous = tailSample
        val hasTail = previous != null
        val combined = if (hasTail) {
            FloatArray(mono.size + 1).also {
                it[0] = previous!!
                System.arraycopy(mono, 0, it, 1, mono.size)
            }
        } else {
            mono
        }
        val tailOffset = if (hasTail) 1.0 else 0.0
        val step = srcRate.toDouble() / targetRate.toDouble()
        var srcPos = nextSourceOffset + tailOffset
        val out = ArrayList<Float>(
            max(1, (mono.size * targetRate.toDouble() / srcRate.toDouble()).toInt() + 2)
        )

        // Stop before the last available frame so interpolation can use the
        // next frame. If the next frame belongs to a future buffer, the
        // fractional position is carried forward and resolved on the next call.
        val maxInterpolablePos = combined.size - 1
        while (srcPos < maxInterpolablePos) {
            val lower = min(combined.size - 1, max(0, floor(srcPos).toInt()))
            val upper = min(combined.size - 1, lower + 1)
            val frac = (srcPos - lower).toFloat()
            out.add(combined[lower] + (combined[upper] - combined[lower]) * frac)
            srcPos += step
        }

        nextSourceOffset = srcPos - (tailOffset + mono.size)
        tailSample = mono.lastOrNull()
        return out.toFloatArray()
    }
}


/**
 * Gentle adaptive level control for quiet live speech. It raises low-level
 * speech by at most 2.5x, leaves near-digital-silence untouched, and applies
 * a peak guard so amplified samples do not clip. This is deliberately not a
 * denoiser: noise mixed with speech cannot be separated reliably here.
 */
class Pcm16AdaptiveGain(
    private val targetRms: Double = 0.085,
    private val maxGain: Double = 3.2,
    private val silenceFloor: Double = 0.0012,
) {
    private var smoothedGain = 1.0

    @Synchronized
    fun process(pcm: ByteArray): ByteArray {
        if (pcm.size < 2) return pcm
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = samples.remaining()
        var sumSquares = 0.0
        var peak = 0.0
        for (i in 0 until count) {
            val value = samples.get(i).toDouble() / 32768.0
            sumSquares += value * value
            peak = max(peak, kotlin.math.abs(value))
        }
        val rms = kotlin.math.sqrt(sumSquares / count.coerceAtLeast(1))
        val wanted = if (rms < silenceFloor) 1.0 else (targetRms / rms).coerceIn(1.0, maxGain)
        // Faster gain-up for quiet whispers; slower gain-down to avoid pumping
        // between syllables; fast clamp if sudden loud audio arrives.
        val smoothing = when {
            peak > 0.85 -> 0.6
            wanted > smoothedGain -> 0.35
            else -> 0.12
        }
        smoothedGain += (wanted - smoothedGain) * smoothing
        val peakSafeGain = if (peak > 0.0) min(smoothedGain, 0.90 / peak) else 1.0
        if (kotlin.math.abs(peakSafeGain - 1.0) < 0.015 && peak <= 0.85) return pcm

        val output = ByteArray(pcm.size)
        val out = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in 0 until count) {
            val raw = (samples.get(i).toDouble() / 32768.0) * peakSafeGain
            // Soft-knee limiter above 0.85 so sudden loud movie peaks never harsh-clip.
            val limited = softLimit(raw)
            val amplified = (limited * 32767.0).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out.put(amplified.toShort())
        }
        return output
    }

    private fun softLimit(x: Double): Double {
        val threshold = 0.85
        val absX = kotlin.math.abs(x)
        if (absX <= threshold) return x
        val excess = absX - threshold
        val headroom = 1.0 - threshold
        val compressed = threshold + headroom * kotlin.math.tanh(excess / headroom)
        return if (x >= 0.0) compressed else -compressed
    }

    @Synchronized
    fun reset() { smoothedGain = 1.0 }
}

/**
 * Port of `pcm_processor.py:PCM16Chunker`.
 *
 * Accumulate PCM16 bytes and emit fixed-size chunks (default 3200 bytes =
 * 100 ms of 16 kHz mono int16). Thread-safe.
 *
 * Uses a single growable buffer with [System.arraycopy] compaction instead
 * of `ByteArray + ByteArray` concatenation — avoids the O(n²) copying that
 * the naive approach caused on every append.
 */
class PCM16Chunker(
    private val chunkSize: Int = 3200,
    private val onChunk: (ByteArray) -> Unit,
) {
    private val lock = Any()
    private var buffer = ByteArray(chunkSize * 2)
    private var size = 0

    fun append(data: ByteArray) {
        if (data.isEmpty()) return
        val chunks = ArrayList<ByteArray>()
        synchronized(lock) {
            // Ensure capacity for the new data.
            val needed = size + data.size
            if (needed > buffer.size) {
                buffer = buffer.copyOf(needed.coerceAtLeast(buffer.size * 2))
            }
            System.arraycopy(data, 0, buffer, size, data.size)
            size += data.size

            // Emit complete chunks.
            var offset = 0
            while (size - offset >= chunkSize) {
                chunks.add(buffer.copyOfRange(offset, offset + chunkSize))
                offset += chunkSize
            }
            // Compact: move leftover to the front of the buffer.
            if (offset > 0) {
                val leftover = size - offset
                if (leftover > 0) {
                    System.arraycopy(buffer, offset, buffer, 0, leftover)
                }
                size = leftover
            }
        }
        for (chunk in chunks) onChunk(chunk)
    }

    fun reset() {
        synchronized(lock) {
            size = 0
        }
    }
}
