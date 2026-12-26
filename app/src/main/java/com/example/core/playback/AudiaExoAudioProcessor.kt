package com.example.core.playback

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Media3 [AudioProcessor] that routes ExoPlayer video playback PCM directly through the native
 * C++17 AudiaDSP engine ([PlayFiDspEngine.processVideoAudioPcm]), applying the same 11-band EQ,
 * Bass Boost, Treble Boost, Stereo Control, Reverb, and three-band peak protection
 * used by audio playback.
 */
@UnstableApi
class AudiaExoAudioProcessor(
    private val dspEngine: PlayFiDspEngine,
    private val onCapabilitiesDetected: (bandLabels: List<String>, minMb: Int, maxMb: Int) -> Unit = { _, _, _ -> },
    private val onDetached: () -> Unit = {},
) : BaseAudioProcessor() {

    private val mainHandler by lazy(LazyThreadSafetyMode.NONE) {
        Handler(Looper.getMainLooper())
    }

    private var srcSampleRate: Int = 48000
    private var srcChannels: Int = 2
    private var srcEncoding: Int = C.ENCODING_PCM_16BIT
    private var srcBytesPerFrame: Int = 4

    private var dspSampleRate: Int = 48000
    private var dstChannels: Int = 2

    private var rawFloatBuffer = FloatArray(16384)
    private var stereoFloatBuffer = FloatArray(16384)
    private var resampledBuffer = FloatArray(32768)

    private var resamplerFrac: Double = 0.0
    private var prevSampleL: Float = 0f
    private var prevSampleR: Float = 0f
    private var hasPrevSample: Boolean = false

    // Fast deterministic XOR-shift PRNG state for TPDF float->PCM16 dithering
    private var ditherState: Int = 0x5A17D391

    @Throws(UnhandledAudioFormatException::class)
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding == C.ENCODING_INVALID ||
            inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0
        ) {
            return AudioFormat.NOT_SET
        }
        if (!Util.isEncodingLinearPcm(inputAudioFormat.encoding)) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }

        srcSampleRate = inputAudioFormat.sampleRate
        srcChannels = inputAudioFormat.channelCount
        srcEncoding = inputAudioFormat.encoding
        srcBytesPerFrame = inputAudioFormat.bytesPerFrame.takeIf { it > 0 }
            ?: Util.getPcmFrameSize(srcEncoding, srcChannels)

        dspSampleRate = if (srcSampleRate == 44100 || srcSampleRate == 48000) srcSampleRate else 48000
        dstChannels = 2

        resetResamplerState()

        dspEngine.prepareVideoAudioDsp(
            sampleRate = dspSampleRate,
            channelCount = dstChannels,
            onCapabilitiesChanged = { labels, minMb, maxMb ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    onCapabilitiesDetected(labels, minMb, maxMb)
                } else {
                    mainHandler.post { onCapabilitiesDetected(labels, minMb, maxMb) }
                }
            },
        )

        return AudioFormat(dspSampleRate, dstChannels, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remainingBytes = inputBuffer.remaining()
        if (remainingBytes <= 0 || srcBytesPerFrame <= 0 || srcChannels <= 0) {
            return
        }

        val srcFrames = remainingBytes / srcBytesPerFrame
        if (srcFrames <= 0) {
            return
        }

        val rawSamples = srcFrames * srcChannels
        if (rawFloatBuffer.size < rawSamples) {
            rawFloatBuffer = FloatArray(rawSamples)
        }

        decodePcmToFloat(
            buffer = inputBuffer,
            sampleCount = rawSamples,
            encoding = srcEncoding,
            out = rawFloatBuffer,
        )

        val channelMatchedBuffer: FloatArray
        if (srcChannels == dstChannels) {
            channelMatchedBuffer = rawFloatBuffer
        } else {
            val normalizedSamples = srcFrames * dstChannels
            if (stereoFloatBuffer.size < normalizedSamples) {
                stereoFloatBuffer = FloatArray(normalizedSamples)
            }
            normalizeChannels(
                input = rawFloatBuffer,
                srcFrames = srcFrames,
                srcChannels = srcChannels,
                dstChannels = dstChannels,
                output = stereoFloatBuffer,
            )
            channelMatchedBuffer = stereoFloatBuffer
        }

        val processFrames: Int
        val processBuffer: FloatArray
        if (srcSampleRate == dspSampleRate) {
            processFrames = srcFrames
            processBuffer = channelMatchedBuffer
        } else {
            val ratio = srcSampleRate.toDouble() / dspSampleRate.toDouble()
            val maxOutFrames = ((srcFrames / ratio).toInt() + 8).coerceAtLeast(srcFrames)
            val maxOutSamples = maxOutFrames * dstChannels
            if (resampledBuffer.size < maxOutSamples) {
                resampledBuffer = FloatArray(maxOutSamples)
            }
            processFrames = resampleLinear(
                input = channelMatchedBuffer,
                srcFrames = srcFrames,
                channels = dstChannels,
                stepRatio = ratio,
                output = resampledBuffer,
            )
            processBuffer = resampledBuffer
        }

        if (processFrames <= 0) {
            return
        }

        dspEngine.processVideoAudioPcm(processBuffer, processFrames)

        val totalOutSamples = processFrames * dstChannels
        val outBytes = totalOutSamples * 2
        val outBuffer = replaceOutputBuffer(outBytes)
        outBuffer.order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until totalOutSamples) {
            val sample = processBuffer[i]
            val clean = if (sample.isFinite()) sample else 0f
            // TPDF dither in [-1, +1] LSB range preserves quiet reverb/bass tails at 16-bit precision
            val dither = nextTpdfDither()
            val scaled = (clean * 32767.0f + dither).roundToInt().coerceIn(-32768, 32767)
            outBuffer.putShort(scaled.toShort())
        }
        outBuffer.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        resetResamplerState()
        dspEngine.resetVideoAudioDsp()
    }

    override fun onReset() {
        resetResamplerState()
        dspEngine.detachVideoAudioDsp()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onDetached()
        } else {
            mainHandler.post { onDetached() }
        }
    }

    private fun resetResamplerState() {
        resamplerFrac = 0.0
        prevSampleL = 0f
        prevSampleR = 0f
        hasPrevSample = false
    }

    private fun nextTpdfDither(): Float {
        val r1 = xorshift32()
        val r2 = xorshift32()
        // Sum of two uniform [-0.5, 0.5] floats -> triangular [-1.0, 1.0] LSB
        return ((r1 ushr 16) - (r2 ushr 16)) * (1.0f / 65536.0f)
    }

    private fun xorshift32(): Int {
        var x = ditherState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        ditherState = x
        return x
    }

    private fun decodePcmToFloat(
        buffer: ByteBuffer,
        sampleCount: Int,
        encoding: Int,
        out: FloatArray,
    ) {
        when (encoding) {
            C.ENCODING_PCM_FLOAT -> {
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until sampleCount) {
                    out[i] = buffer.float
                }
            }
            C.ENCODING_PCM_8BIT -> {
                val invScale = 1.0f / 128.0f
                for (i in 0 until sampleCount) {
                    val unsigned = buffer.get().toInt() and 0xFF
                    out[i] = (unsigned - 128) * invScale
                }
            }
            C.ENCODING_PCM_16BIT_BIG_ENDIAN -> {
                buffer.order(ByteOrder.BIG_ENDIAN)
                val invScale = 1.0f / 32768.0f
                for (i in 0 until sampleCount) {
                    out[i] = buffer.short * invScale
                }
            }
            C.ENCODING_PCM_24BIT -> {
                val invScale = 1.0f / 8388608.0f
                for (i in 0 until sampleCount) {
                    val b0 = buffer.get().toInt() and 0xFF
                    val b1 = buffer.get().toInt() and 0xFF
                    val b2 = buffer.get().toInt() // signed high byte
                    val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                    out[i] = sample24 * invScale
                }
            }
            C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                val invScale = 1.0f / 8388608.0f
                for (i in 0 until sampleCount) {
                    val b2 = buffer.get().toInt() // signed high byte
                    val b1 = buffer.get().toInt() and 0xFF
                    val b0 = buffer.get().toInt() and 0xFF
                    val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                    out[i] = sample24 * invScale
                }
            }
            C.ENCODING_PCM_32BIT -> {
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                val invScale = 1.0 / 2147483648.0
                for (i in 0 until sampleCount) {
                    out[i] = (buffer.int * invScale).toFloat()
                }
            }
            C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
                buffer.order(ByteOrder.BIG_ENDIAN)
                val invScale = 1.0 / 2147483648.0
                for (i in 0 until sampleCount) {
                    out[i] = (buffer.int * invScale).toFloat()
                }
            }
            else -> {
                // C.ENCODING_PCM_16BIT
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                val invScale = 1.0f / 32768.0f
                for (i in 0 until sampleCount) {
                    out[i] = buffer.short * invScale
                }
            }
        }
    }

    private fun normalizeChannels(
        input: FloatArray,
        srcFrames: Int,
        srcChannels: Int,
        dstChannels: Int,
        output: FloatArray,
    ) {
        if (srcChannels == dstChannels) {
            System.arraycopy(input, 0, output, 0, srcFrames * srcChannels)
            return
        }
        if (srcChannels == 1 && dstChannels == 2) {
            for (f in 0 until srcFrames) {
                val s = input[f]
                output[f * 2] = s
                output[f * 2 + 1] = s
            }
            return
        }
        val invSqrt2 = 1.0f / sqrt(2.0f)
        val downmixScale = when {
            srcChannels >= 6 -> 0.65f
            srcChannels >= 3 -> 0.75f
            else -> 1.0f
        }
        for (f in 0 until srcFrames) {
            val base = f * srcChannels
            var l = input[base]
            var r = input[base + 1]
            if (srcChannels >= 3) {
                val center = input[base + 2] * invSqrt2
                l += center
                r += center
            }
            if (srcChannels >= 6) {
                l += input[base + 4] * 0.5f
                r += input[base + 5] * 0.5f
            }
            output[f * 2] = l * downmixScale
            output[f * 2 + 1] = r * downmixScale
        }
    }

    private fun resampleLinear(
        input: FloatArray,
        srcFrames: Int,
        channels: Int,
        stepRatio: Double,
        output: FloatArray,
    ): Int {
        var pos = resamplerFrac
        var outFrame = 0
        val maxOut = output.size / channels
        val prevL = prevSampleL
        val prevR = prevSampleR
        val hasPrev = hasPrevSample

        while (pos < srcFrames && outFrame < maxOut) {
            val idx0 = floor(pos).toInt()
            val frac = (pos - idx0).toFloat()

            if (channels == 1) {
                val s0 = if (idx0 < 0) (if (hasPrev) prevL else input[0]) else input[idx0]
                val s1 = if (idx0 + 1 < srcFrames) input[idx0 + 1] else input[srcFrames - 1]
                output[outFrame] = s0 + (s1 - s0) * frac
            } else {
                val l0: Float
                val r0: Float
                if (idx0 < 0) {
                    l0 = if (hasPrev) prevL else input[0]
                    r0 = if (hasPrev) prevR else input[1]
                } else {
                    l0 = input[idx0 * 2]
                    r0 = input[idx0 * 2 + 1]
                }
                val nextIdx = if (idx0 + 1 < srcFrames) idx0 + 1 else srcFrames - 1
                val l1 = input[nextIdx * 2]
                val r1 = input[nextIdx * 2 + 1]
                output[outFrame * 2] = l0 + (l1 - l0) * frac
                output[outFrame * 2 + 1] = r0 + (r1 - r0) * frac
            }
            outFrame++
            pos += stepRatio
        }

        val lastL = if (channels == 1) input[srcFrames - 1] else input[(srcFrames - 1) * 2]
        val lastR = if (channels == 1) lastL else input[(srcFrames - 1) * 2 + 1]
        resamplerFrac = pos - srcFrames
        prevSampleL = lastL
        prevSampleR = lastR
        hasPrevSample = true
        return outFrame
    }
}
