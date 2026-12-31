package com.securetalk_android.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AndroidAudioDecoder {
    private const val TIMEOUT_US = 10_000L

    fun decodeToPcmAudio(context: Context, uri: Uri): PcmAudio {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        val trackIndex = findFirstAudioTrack(extractor)
            ?: run {
                extractor.release()
                throw IllegalArgumentException("No audio track found in selected media")
            }

        extractor.selectTrack(trackIndex)
        val inputFormat = extractor.getTrackFormat(trackIndex)
        val mime = inputFormat.getString(MediaFormat.KEY_MIME)
            ?: run {
                extractor.release()
                throw IllegalArgumentException("Audio MIME type is missing")
            }

        val decoder = MediaCodec.createDecoderByType(mime)
        val info = MediaCodec.BufferInfo()

        var sampleRate = inputFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 16000)
        var channelCount = inputFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 1)
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        val output = FloatAccumulator()

        try {
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            var sawInputEos = false
            var sawOutputEos = false

            while (!sawOutputEos) {
                if (!sawInputEos) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inIndex)
                            ?: throw IllegalStateException("Decoder input buffer is null")
                        inputBuffer.clear()

                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            sawInputEos = true
                        } else {
                            decoder.queueInputBuffer(
                                inIndex,
                                0,
                                sampleSize,
                                extractor.sampleTime,
                                extractor.sampleFlags,
                            )
                            extractor.advance()
                        }
                    }
                }

                when (val outIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = decoder.outputFormat
                        sampleRate = outFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channelCount = outFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channelCount)
                        pcmEncoding = outFormat.getIntegerOrDefault(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    }
                    else -> {
                        if (outIndex >= 0) {
                            if (info.size > 0) {
                                val outputBuffer = decoder.getOutputBuffer(outIndex)
                                    ?: throw IllegalStateException("Decoder output buffer is null")
                                outputBuffer.position(info.offset)
                                outputBuffer.limit(info.offset + info.size)
                                appendDecodedPcm(output, outputBuffer.slice().order(ByteOrder.LITTLE_ENDIAN), channelCount, pcmEncoding)
                            }
                            decoder.releaseOutputBuffer(outIndex, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEos = true
                            }
                        }
                    }
                }
            }
        } finally {
            try {
                decoder.stop()
            } catch (_: Throwable) {
            }
            decoder.release()
            extractor.release()
        }

        if (output.isEmpty()) {
            throw IllegalArgumentException("Decoded media has no audio samples")
        }

        return PcmAudio(samples = output.toFloatArray(), sampleRate = sampleRate)
    }

    private fun findFirstAudioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    private fun appendDecodedPcm(
        out: FloatAccumulator,
        buffer: ByteBuffer,
        channelCount: Int,
        pcmEncoding: Int,
    ) {
        val channels = channelCount.coerceAtLeast(1)
        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frameCount = buffer.remaining() / (4 * channels)
                repeat(frameCount) {
                    var sum = 0.0f
                    repeat(channels) { sum += buffer.float }
                    out.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frameCount = buffer.remaining() / channels
                repeat(frameCount) {
                    var sum = 0.0f
                    repeat(channels) {
                        val value = buffer.get().toInt() and 0xFF
                        sum += (value - 128) / 128.0f
                    }
                    out.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                val frameCount = buffer.remaining() / (2 * channels)
                repeat(frameCount) {
                    var sum = 0.0f
                    repeat(channels) { sum += buffer.short / 32768.0f }
                    out.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val frameCount = buffer.remaining() / (3 * channels)
                repeat(frameCount) {
                    var sum = 0.0f
                    repeat(channels) {
                        val b0 = buffer.get().toInt() and 0xFF
                        val b1 = buffer.get().toInt() and 0xFF
                        val b2 = buffer.get().toInt() and 0xFF
                        var value = b0 or (b1 shl 8) or (b2 shl 16)
                        if (value and 0x800000 != 0) value = value or -0x1000000
                        sum += value / 8388608.0f
                    }
                    out.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val frameCount = buffer.remaining() / (4 * channels)
                repeat(frameCount) {
                    var sum = 0.0f
                    repeat(channels) { sum += buffer.int / 2147483648.0f }
                    out.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }
            else -> {
                throw IllegalArgumentException("Unsupported PCM encoding from decoder: $pcmEncoding")
            }
        }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, defaultValue: Int): Int {
        return if (containsKey(key)) getInteger(key) else defaultValue
    }
}

private class FloatAccumulator(initialCapacity: Int = 16_384) {
    private var data = FloatArray(initialCapacity.coerceAtLeast(1))
    private var size = 0

    fun add(value: Float) {
        ensureCapacity(size + 1)
        data[size++] = value
    }

    fun isEmpty(): Boolean = size == 0

    fun toFloatArray(): FloatArray = data.copyOf(size)

    private fun ensureCapacity(required: Int) {
        if (required <= data.size) return
        var newSize = data.size
        while (newSize < required) newSize = (newSize * 2).coerceAtLeast(required)
        data = data.copyOf(newSize)
    }
}

