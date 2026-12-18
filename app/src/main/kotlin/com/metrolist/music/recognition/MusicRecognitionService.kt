/**
 * Music Recognition Feature
 * 
 * This feature is based on the original MusicRecognizer project by Aleksey Saenko.
 * Original project: https://github.com/aleksey-saenko/MusicRecognizer
 * 
 * Special thanks to Aleksey Saenko for the music recognition implementation.
 */

package com.metrolist.music.recognition

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.metrolist.shazamkit.Shazam
import com.metrolist.shazamkit.models.RecognitionResult
import com.metrolist.shazamkit.models.RecognitionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder

/**
 * Service for recognizing music using audio fingerprinting.
 * Records audio from the microphone, generates a Shazam-compatible fingerprint,
 * and sends it to the Shazam API for recognition.
 */
object MusicRecognitionService {
    
    // Recording parameters
    private const val RECORDING_SAMPLE_RATE = 44100
    private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    // Recording duration: 12 seconds for better recognition accuracy
    // We use 12s directly to match the fallback duration for maximum compatibility
    private const val RECORDING_DURATION_MS = 12000L
    private const val TAG = "MusicRecognitionService"

    private val _recognitionStatus = MutableStateFlow<RecognitionStatus>(RecognitionStatus.Ready)
    val recognitionStatus: StateFlow<RecognitionStatus> = _recognitionStatus.asStateFlow()

    /**
     * Set to true by the widget service after it has already persisted the result to the
     * database, so that [RecognitionScreen] skips the duplicate insert.
     * Reset to false by [reset].
     */
    var resultSavedExternally: Boolean = false
    
    fun hasRecordPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context, 
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
    
    /**
     * Start the music recognition process.
     * Records audio, generates fingerprint, and queries Shazam API.
     */
    @SuppressLint("MissingPermission")
    suspend fun recognize(
        context: Context,
        projection: android.media.projection.MediaProjection? = null,
    ): RecognitionStatus = withContext(Dispatchers.IO) {
        if (!hasRecordPermission(context)) {
            Timber.tag(TAG).w("Microphone permission not granted, aborting recognition")
            return@withContext RecognitionStatus.Error("Microphone permission not granted")
        }

        _recognitionStatus.value = RecognitionStatus.Listening
        Timber.tag(TAG).d("Starting music recognition")
        
        try {
            // Step 1: Record audio
            val audioData = recordAudio(projection)
            Timber.tag(TAG).d("Audio recorded: %d bytes", audioData.size)
            processAndRecognizeAudio(audioData, RECORDING_SAMPLE_RATE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Recognition failed with exception")
            _recognitionStatus.value = RecognitionStatus.Error(e.message ?: "Recognition failed")
            _recognitionStatus.value
        }
    }

    suspend fun recognizeFromDirectAudio(audioData: ByteArray, sampleRate: Int): RecognitionStatus = withContext(Dispatchers.IO) {
        _recognitionStatus.value = RecognitionStatus.Listening
        try {
            processAndRecognizeAudio(audioData, sampleRate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Recognition from direct audio failed")
            _recognitionStatus.value = RecognitionStatus.Error(e.message ?: "Recognition failed")
            _recognitionStatus.value
        }
    }

    private suspend fun processAndRecognizeAudio(audioData: ByteArray, sampleRate: Int): RecognitionStatus {
        _recognitionStatus.value = RecognitionStatus.Processing
        
        // Step 2: Convert to mono if needed and resample to 16kHz
        Timber.tag(TAG).d("Resampling audio from %dHz to %dHz", sampleRate, VibraSignature.REQUIRED_SAMPLE_RATE)
        val decodedAudio = DecodedAudio(
            data = audioData,
            channelCount = 1,
            sampleRate = sampleRate,
            pcmEncoding = AUDIO_FORMAT
        )
        
        val resampledAudio = AudioResampler.resample(
            decodedAudio,
            VibraSignature.REQUIRED_SAMPLE_RATE
        ).getOrElse { error ->
            Timber.tag(TAG).e(error, "Audio resampling failed")
            _recognitionStatus.value = RecognitionStatus.Error("Failed to resample audio: ${error.message}")
            return _recognitionStatus.value
        }
        Timber.tag(TAG).d("Resampled audio: %d bytes, %d channels, %dHz", resampledAudio.data.size, resampledAudio.channelCount, resampledAudio.sampleRate)
        
        // Verify format
        require(
            resampledAudio.channelCount == 1 &&
            resampledAudio.sampleRate == VibraSignature.REQUIRED_SAMPLE_RATE &&
            resampledAudio.pcmEncoding == AudioFormat.ENCODING_PCM_16BIT &&
            ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN &&
            resampledAudio.data.isNotEmpty() && 
            resampledAudio.data.size % 2 == 0
        ) { "Invalid audio format for fingerprint generation" }
        
        // Step 3: Generate fingerprint using native library
        val signature = try {
            VibraSignature.fromI16(resampledAudio.data)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Fingerprint generation failed")
            _recognitionStatus.value = RecognitionStatus.Error("Failed to generate fingerprint: ${e.message}")
            return _recognitionStatus.value
        }
        
        // Step 4: Send to Shazam API
        val sampleDurationMs = (resampledAudio.data.size / 2) * 1000L / VibraSignature.REQUIRED_SAMPLE_RATE
        Timber.tag(TAG).d("Fingerprint generated, sampleDurationMs=%d", sampleDurationMs)
        
        val result = Shazam.recognize(signature, sampleDurationMs)
        
        result.fold(
            onSuccess = { recognitionResult ->
                Timber.tag(TAG).i("Recognition successful: '%s' by %s", recognitionResult.title, recognitionResult.artist)
                _recognitionStatus.value = RecognitionStatus.Success(recognitionResult)
            },
            onFailure = { error ->
                val message = error.message ?: "Unknown error"
                Timber.tag(TAG).w(error, "Recognition API returned failure: %s", message)
                _recognitionStatus.value = if (message.contains("No match", ignoreCase = true)) {
                    RecognitionStatus.NoMatch("No matches found. Try again with clearer audio.")
                } else {
                    RecognitionStatus.Error(message)
                }
            }
        )
        
        return _recognitionStatus.value
    }
    
    @SuppressLint("MissingPermission")
    private suspend fun recordAudio(projection: android.media.projection.MediaProjection?): ByteArray = withContext(Dispatchers.IO) {
        val bufferSize = AudioRecord.getMinBufferSize(
            RECORDING_SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT
        )
        Timber.tag(TAG).d("Recording audio: sampleRate=%d, bufferSize=%d, durationMs=%d", RECORDING_SAMPLE_RATE, bufferSize, RECORDING_DURATION_MS)

        val audioRecord = buildRecorder(projection, bufferSize)

        val outputStream = ByteArrayOutputStream()
        val buffer = ByteArray(bufferSize)
        val startTime = System.currentTimeMillis()
        
        try {
            audioRecord.startRecording()
            Timber.tag(TAG).d("AudioRecord started, recording for %dms", RECORDING_DURATION_MS)

            while (System.currentTimeMillis() - startTime < RECORDING_DURATION_MS && isActive) {
                val bytesRead = audioRecord.read(buffer, 0, bufferSize)
                if (bytesRead > 0) {
                    outputStream.write(buffer, 0, bytesRead)
                }
            }
        } finally {
            audioRecord.stop()
            audioRecord.release()
        }

        val totalBytes = outputStream.size()
        Timber.tag(TAG).d("Audio recording complete: %d bytes collected", totalBytes)
        outputStream.toByteArray()
    }
    
    /**
     * With a [projection] this records what other apps are playing (AudioPlaybackCapture, API 29+),
     * otherwise the microphone. Apps can opt out of being captured; that yields silence.
     */
    @SuppressLint("MissingPermission")
    private fun buildRecorder(
        projection: android.media.projection.MediaProjection?,
        bufferSize: Int,
    ): AudioRecord {
        val format = AudioFormat.Builder()
            .setEncoding(AUDIO_FORMAT)
            .setSampleRate(RECORDING_SAMPLE_RATE)
            .setChannelMask(CHANNEL_CONFIG)
            .build()
        val builder = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(bufferSize * 2)
        if (projection != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val capture = android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(android.media.AudioAttributes.USAGE_GAME)
                .addMatchingUsage(android.media.AudioAttributes.USAGE_UNKNOWN)
                .build()
            builder.setAudioPlaybackCaptureConfig(capture)
        } else {
            builder.setAudioSource(MediaRecorder.AudioSource.MIC)
        }
        return builder.build()
    }

    fun reset() {
        Timber.tag(TAG).d("Recognition state reset")
        _recognitionStatus.value = RecognitionStatus.Ready
        resultSavedExternally = false
    }
}
