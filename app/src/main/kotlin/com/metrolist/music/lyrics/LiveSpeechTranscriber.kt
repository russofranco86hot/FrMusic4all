/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.lyrics

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class TranscriberLanguage(val code: String, val displayName: String, val flag: String) {
    SPANISH("es-419", "Español", "🇪🇸"),
    ENGLISH("en-US", "English", "🇺🇸"),
    PORTUGUESE("pt-BR", "Português", "🇧🇷"),
    ITALIAN("it-IT", "Italiano", "🇮🇹"),
    AUTO("", "Auto", "🌐"),
}

enum class AudioInputMode(val displayName: String, val flag: String) {
    INTERNAL("Audio del streaming", "📻"),
    MIC("Micrófono del celular", "🎤"),
}

object LiveSpeechTranscriber {
    private var recognizer: SpeechRecognizer? = null
    private var appContext: Context? = null
    private var activeContextRef: WeakReference<Context>? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _selectedLanguage = MutableStateFlow(TranscriberLanguage.SPANISH)
    val selectedLanguage: StateFlow<TranscriberLanguage> = _selectedLanguage.asStateFlow()

    private val _inputMode = MutableStateFlow(AudioInputMode.INTERNAL)
    val inputMode: StateFlow<AudioInputMode> = _inputMode.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _transcribedLines = MutableStateFlow<List<String>>(emptyList())
    val transcribedLines: StateFlow<List<String>> = _transcribedLines.asStateFlow()

    private val _currentPartialText = MutableStateFlow("")
    val currentPartialText: StateFlow<String> = _currentPartialText.asStateFlow()

    private val _soundLevel = MutableStateFlow(0f)
    val soundLevel: StateFlow<Float> = _soundLevel.asStateFlow()

    private var shouldKeepListening = false
    val isActive: Boolean
        get() = shouldKeepListening

    private var currentLanguageTag: String? = null
    private var consecutiveErrors = 0

    // Audio pipe for direct stream injection (API 33+ or compatible recognizers)
    private var audioPipeRead: ParcelFileDescriptor? = null
    private var audioPipeWrite: ParcelFileDescriptor? = null
    private var pipeOutputStream: OutputStream? = null

    private val audioWriteQueue = LinkedBlockingQueue<ByteArray>(25)
    @Volatile private var isWriterRunning = false
    private var writerThread: Thread? = null

    private fun startPipeWriter() {
        stopPipeWriter()
        isWriterRunning = true
        writerThread = Thread({
            while (isWriterRunning && shouldKeepListening) {
                try {
                    val chunk = audioWriteQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val stream = pipeOutputStream
                    if (stream != null) {
                        stream.write(chunk)
                        stream.flush()
                    }
                } catch (e: Exception) {
                    // Pipe closed, broken or cancelled
                }
            }
        }, "LiveTranscriber-PipeWriter").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopPipeWriter() {
        isWriterRunning = false
        try {
            writerThread?.interrupt()
        } catch (_: Exception) {}
        writerThread = null
        audioWriteQueue.clear()
    }

    fun setLanguage(lang: TranscriberLanguage) {
        _selectedLanguage.value = lang
        currentLanguageTag = lang.code.ifBlank { null }
        if (shouldKeepListening) {
            restartListeningDirect()
        }
    }

    fun setInputMode(mode: AudioInputMode) {
        _inputMode.value = mode
        if (shouldKeepListening) {
            restartListeningDirect()
        }
    }

    private fun restartListeningDirect() {
        mainHandler.post {
            try {
                recognizer?.cancel()
                closePipes()
                startListeningInternal(currentLanguageTag)
            } catch (e: Exception) {
                recreateRecognizer()
            }
        }
    }

    fun feedPlaybackPcm(buffer: ByteBuffer, sampleRate: Int, channelCount: Int) {
        if (!shouldKeepListening) return
        try {
            val pos = buffer.position()
            val remaining = buffer.remaining()
            if (remaining < 4) return

            // 1. Calculate sound level from playback samples
            var sum = 0.0
            val checkSamples = (remaining / 2).coerceAtMost(400)
            for (i in 0 until checkSamples) {
                val bytePos = pos + i * 2
                if (bytePos + 2 <= buffer.limit()) {
                    val s = buffer.getShort(bytePos)
                    sum += (s * s)
                }
            }
            if (checkSamples > 0) {
                val rms = Math.sqrt(sum / checkSamples)
                val normalized = (rms / 28000.0).toFloat().coerceIn(0f, 1f)
                _soundLevel.value = normalized
            }

            // 2. If internal stream mode is active, downsample to 16kHz mono and feed to non-blocking queue
            if (_inputMode.value == AudioInputMode.INTERNAL && pipeOutputStream != null) {
                val ratio = sampleRate.toDouble() / 16000.0
                val frameBytes = channelCount * 2
                val totalFrames = remaining / frameBytes
                val outSamples = (totalFrames / ratio).toInt()
                if (outSamples > 0) {
                    val outBytes = ByteArray(outSamples * 2)
                    var outIdx = 0
                    var inPos = 0.0
                    val limit = buffer.limit()
                    while (inPos < totalFrames && outIdx + 2 <= outBytes.size) {
                        val f = inPos.toInt()
                        val fPos = pos + f * frameBytes
                        if (fPos + 2 <= limit) {
                            val sL = buffer.getShort(fPos)
                            val sR = if (channelCount > 1 && fPos + 4 <= limit) buffer.getShort(fPos + 2) else sL
                            val mono = ((sL.toInt() + sR.toInt()) / 2).toShort()
                            outBytes[outIdx++] = (mono.toInt() and 0xFF).toByte()
                            outBytes[outIdx++] = ((mono.toInt() shr 8) and 0xFF).toByte()
                        }
                        inPos += ratio
                    }
                    if (outIdx > 0) {
                        val finalBytes = if (outIdx == outBytes.size) outBytes else outBytes.copyOf(outIdx)
                        audioWriteQueue.offer(finalBytes) // Non-blocking: drops if queue full
                    }
                }
            }
        } catch (e: Exception) {
            // Buffer or math error
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            Timber.d("LiveSpeech: ready for speech")
            _isListening.value = true
            consecutiveErrors = 0
        }

        override fun onBeginningOfSpeech() {
            Timber.d("LiveSpeech: beginning of speech")
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (_inputMode.value == AudioInputMode.MIC) {
                val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                _soundLevel.value = level
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            Timber.d("LiveSpeech: end of speech segment")
        }

        override fun onError(error: Int) {
            Timber.w("LiveSpeech: recognition error: $error")
            val isPermissionError = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            if (isPermissionError) {
                _isListening.value = false
                shouldKeepListening = false
                return
            }

            if (!shouldKeepListening) {
                _isListening.value = false
                return
            }

            consecutiveErrors++
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // Normal speech pause: resume listening without tearing down recognizer
                    mainHandler.postDelayed({
                        if (shouldKeepListening) {
                            startListeningInternal(currentLanguageTag)
                        }
                    }, 150)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    mainHandler.postDelayed({
                        if (shouldKeepListening) {
                            try { recognizer?.cancel() } catch (_: Exception) {}
                            startListeningInternal(currentLanguageTag)
                        }
                    }, 350)
                }
                else -> {
                    val delayMs = if (consecutiveErrors > 3) 800L else 300L
                    mainHandler.postDelayed({
                        if (shouldKeepListening) {
                            if (consecutiveErrors > 3) {
                                recreateRecognizer()
                            } else {
                                startListeningInternal(currentLanguageTag)
                            }
                        }
                    }, delayMs)
                }
            }
        }

        override fun onResults(results: Bundle?) {
            consecutiveErrors = 0
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val recognizedText = matches?.firstOrNull()?.trim().orEmpty()
            if (recognizedText.isNotBlank()) {
                val current = _transcribedLines.value.toMutableList()
                current.add(recognizedText)
                _transcribedLines.value = current
            }
            _currentPartialText.value = ""
            if (shouldKeepListening) {
                mainHandler.postDelayed({
                    if (shouldKeepListening) {
                        startListeningInternal(currentLanguageTag)
                    }
                }, 100)
            } else {
                _isListening.value = false
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?: partialResults?.getStringArrayList("android.speech.extra.UNSTABLE_TEXT")
            val partial = matches?.firstOrNull()?.trim()
                ?: partialResults?.getString("android.speech.extra.UNSTABLE_TEXT")?.trim()
                ?: ""
            if (partial.isNotBlank()) {
                _currentPartialText.value = partial
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    fun start(context: Context, languageTag: String? = null) {
        val app = context.applicationContext
        appContext = app
        activeContextRef = WeakReference(context)
        currentLanguageTag = languageTag ?: _selectedLanguage.value.code.ifBlank { null }

        shouldKeepListening = true
        _isListening.value = true
        _transcribedLines.value = emptyList()
        _currentPartialText.value = ""
        _soundLevel.value = 0f
        consecutiveErrors = 0

        mainHandler.post {
            try {
                recognizer?.destroy()
                closePipes()
                val newRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(listener)
                }
                recognizer = newRecognizer
                startListeningInternal(currentLanguageTag)
            } catch (e: Exception) {
                Timber.e(e, "LiveSpeech: failed to create speech recognizer with context, trying app context")
                try {
                    val fallbackRecognizer = SpeechRecognizer.createSpeechRecognizer(app).apply {
                        setRecognitionListener(listener)
                    }
                    recognizer = fallbackRecognizer
                    startListeningInternal(currentLanguageTag)
                } catch (e2: Exception) {
                    Timber.e(e2, "LiveSpeech: fallback recognizer creation also failed")
                    _isListening.value = false
                    Toast.makeText(context, "El servicio de voz no pudo iniciarse en este dispositivo.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startListeningInternal(languageTag: String? = null) {
        val rec = recognizer ?: run {
            recreateRecognizer()
            return
        }
        val lang = languageTag ?: _selectedLanguage.value.code.ifBlank { null } ?: "es-419"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf(lang, "es-419", "es-ES", "es-AR", "en-US", "pt-BR", "it-IT"))
            putExtra("android.speech.extra.DICTATION_MODE", true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 10000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            appContext?.packageName?.let { pkg ->
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, pkg)
            }

            // Setup audio pipe for internal stream mode
            if (_inputMode.value == AudioInputMode.INTERNAL) {
                try {
                    closePipes()
                    val pipe = ParcelFileDescriptor.createPipe()
                    audioPipeRead = pipe[0]
                    audioPipeWrite = pipe[1]
                    pipeOutputStream = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
                    startPipeWriter()

                    putExtra("android.speech.extra.AUDIO_SOURCE", pipe[0])
                    putExtra("android.speech.extra.AUDIO_SOURCE_CHANNEL_COUNT", 1)
                    putExtra("android.speech.extra.AUDIO_SOURCE_ENCODING", AudioFormat.ENCODING_PCM_16BIT)
                    putExtra("android.speech.extra.AUDIO_SOURCE_SAMPLING_RATE", 16000)
                } catch (e: Exception) {
                    Timber.w(e, "LiveSpeech: could not create pipe for internal audio")
                }
            }
        }

        try {
            rec.startListening(intent)
            _isListening.value = true
        } catch (e: Exception) {
            Timber.e(e, "LiveSpeech: startListening failed")
            recreateRecognizer()
        }
    }

    private fun recreateRecognizer() {
        if (!shouldKeepListening) return
        mainHandler.post {
            try {
                recognizer?.destroy()
                recognizer = null
                closePipes()
                val ctx = activeContextRef?.get() ?: appContext ?: return@post
                recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply {
                    setRecognitionListener(listener)
                }
                startListeningInternal(currentLanguageTag)
            } catch (e: Exception) {
                Timber.w(e, "LiveSpeech: error recreating recognizer")
            }
        }
    }

    private fun closePipes() {
        stopPipeWriter()
        try { pipeOutputStream?.close() } catch (_: Exception) {}
        try { audioPipeWrite?.close() } catch (_: Exception) {}
        try { audioPipeRead?.close() } catch (_: Exception) {}
        pipeOutputStream = null
        audioPipeWrite = null
        audioPipeRead = null
    }

    fun stop() {
        shouldKeepListening = false
        _isListening.value = false
        _currentPartialText.value = ""
        _soundLevel.value = 0f
        consecutiveErrors = 0
        closePipes()
        mainHandler.post {
            try {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
                recognizer = null
            } catch (e: Exception) {
                Timber.e(e, "LiveSpeech: error stopping recognizer")
            }
        }
    }

    fun clear() {
        _transcribedLines.value = emptyList()
        _currentPartialText.value = ""
    }
}
