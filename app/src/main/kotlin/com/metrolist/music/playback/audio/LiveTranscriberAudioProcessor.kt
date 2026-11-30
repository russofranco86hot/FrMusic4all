/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.playback.audio

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.music.lyrics.LiveSpeechTranscriber
import java.nio.ByteBuffer
import java.nio.ByteOrder

@UnstableApi
class LiveTranscriberAudioProcessor : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val count = inputBuffer.remaining()
        if (LiveSpeechTranscriber.isActive) {
            val duplicate = inputBuffer.asReadOnlyBuffer()
            duplicate.order(ByteOrder.LITTLE_ENDIAN)
            LiveSpeechTranscriber.feedPlaybackPcm(duplicate, inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        }
        val output = replaceOutputBuffer(count)
        output.put(inputBuffer)
        output.flip()
    }
}
