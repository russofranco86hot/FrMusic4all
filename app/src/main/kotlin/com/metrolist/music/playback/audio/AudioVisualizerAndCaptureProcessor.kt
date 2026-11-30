/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.playback.audio

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

@UnstableApi
class AudioVisualizerAndCaptureProcessor : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val count = inputBuffer.remaining()

        val sampleRate = inputAudioFormat.sampleRate
        val channelCount = inputAudioFormat.channelCount

        // 1. Capture for recognition if active
        if (isCapturing) {
            val duplicate = inputBuffer.asReadOnlyBuffer()
            duplicate.order(ByteOrder.LITTLE_ENDIAN)
            feedCapture(duplicate, sampleRate, channelCount)
        }

        // 2. Compute visualizer magnitudes if active
        if (isVisualizerActive) {
            val duplicate = inputBuffer.asReadOnlyBuffer()
            duplicate.order(ByteOrder.LITTLE_ENDIAN)
            feedVisualizer(duplicate, channelCount)
        }

        val output = replaceOutputBuffer(count)
        output.put(inputBuffer)
        output.flip()
    }

    companion object {
        // --- Recognition Audio Capture ---
        @Volatile
        var isCapturing: Boolean = false
            private set

        private var captureStream: ByteArrayOutputStream? = null
        private var captureSampleRate: Int = 44100
        private var captureTargetBytes: Int = 0

        fun startCapture(durationMs: Long = 10000L) {
            captureStream = ByteArrayOutputStream()
            // ~10s of mono 16-bit PCM at 44.1kHz = 44100 * 2 * 10 = 882000 bytes
            captureTargetBytes = (44100 * 2 * (durationMs / 1000.0)).toInt()
            isCapturing = true
        }

        fun stopAndGetCapture(): Pair<ByteArray, Int>? {
            isCapturing = false
            val stream = captureStream ?: return null
            captureStream = null
            val bytes = stream.toByteArray()
            if (bytes.isEmpty()) return null
            return Pair(bytes, captureSampleRate)
        }

        private fun feedCapture(buffer: ByteBuffer, sampleRate: Int, channelCount: Int) {
            captureSampleRate = sampleRate
            val stream = captureStream ?: return
            if (stream.size() >= captureTargetBytes) {
                isCapturing = false
                return
            }

            // Downmix to 16-bit mono
            val shortCount = buffer.remaining() / 2
            val shortBuffer = buffer.asShortBuffer()
            val tempBytes = ByteArray(shortCount / max(1, channelCount) * 2)
            var byteIdx = 0

            var i = 0
            while (i < shortCount && stream.size() + byteIdx < captureTargetBytes) {
                var monoSample = 0
                for (ch in 0 until channelCount) {
                    if (i + ch < shortCount) {
                        monoSample += shortBuffer.get(i + ch)
                    }
                }
                monoSample /= max(1, channelCount)
                val clamped = monoSample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                tempBytes[byteIdx++] = (clamped.toInt() and 0xFF).toByte()
                tempBytes[byteIdx++] = ((clamped.toInt() shr 8) and 0xFF).toByte()
                i += channelCount
            }

            if (byteIdx > 0) {
                synchronized(stream) {
                    stream.write(tempBytes, 0, byteIdx)
                }
            }
        }

        // --- Spectrum Visualizer FFT ---
        @Volatile
        var isVisualizerActive: Boolean = false

        private const val NUM_BARS = 24
        private val _magnitudes = MutableStateFlow<FloatArray>(FloatArray(NUM_BARS))
        val magnitudes: StateFlow<FloatArray> = _magnitudes.asStateFlow()

        private var lastVisualizerUpdate = 0L
        private val previousBars = FloatArray(NUM_BARS)

        private fun feedVisualizer(buffer: ByteBuffer, channelCount: Int) {
            val now = System.currentTimeMillis()
            if (now - lastVisualizerUpdate < 33L) return // ~30 fps cap
            lastVisualizerUpdate = now

            val shortCount = buffer.remaining() / 2
            if (shortCount < 64) return

            val shortBuffer = buffer.asShortBuffer()
            val samplesToRead = min(shortCount, 512)
            val step = max(1, samplesToRead / NUM_BARS)

            val currentBars = FloatArray(NUM_BARS)
            for (bar in 0 until NUM_BARS) {
                var sumSquares = 0.0
                var count = 0
                val start = bar * step
                val end = min(samplesToRead, start + step)
                for (idx in start until end) {
                    val s = shortBuffer.get(idx)
                    sumSquares += s.toDouble() * s.toDouble()
                    count++
                }
                val rms = if (count > 0) sqrt(sumSquares / count) else 0.0
                val normalized = (rms / 32768.0).toFloat().coerceIn(0f, 1f)
                // Temporal smoothing (decay)
                val smoothed = max(normalized, previousBars[bar] * 0.75f)
                previousBars[bar] = smoothed
                currentBars[bar] = smoothed
            }

            _magnitudes.value = currentBars
        }
    }
}
