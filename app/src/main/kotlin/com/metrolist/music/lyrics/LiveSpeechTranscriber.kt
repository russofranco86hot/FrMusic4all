/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.lyrics

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    private val _currentStatus = MutableStateFlow("")
    val currentStatus: StateFlow<String> = _currentStatus.asStateFlow()

    private val _lastErrorMessage = MutableStateFlow<String?>(null)
    val lastErrorMessage: StateFlow<String?> = _lastErrorMessage.asStateFlow()

    private var shouldKeepListening = false
    val isActive: Boolean
        get() = shouldKeepListening

    private var currentLanguageTag: String? = null
    private var consecutiveErrors = 0
    private var watchdogCount = 0
    private var hasSuccessfullyRecognized = false

    private val watchdogRunnable = Runnable {
        if (shouldKeepListening && (_currentStatus.value == "Iniciando servicio de voz..." || _currentStatus.value.startsWith("Reconectando"))) {
            watchdogCount++
            Timber.w("LiveSpeech: recognizer initialization timed out (attempt $watchdogCount)")
            if (watchdogCount >= 3 && !hasSuccessfullyRecognized) {
                _isListening.value = false
                shouldKeepListening = false
                _currentStatus.value = "El servicio de voz del sistema no respondió."
                _lastErrorMessage.value = "Verifica que la app de Google o el reconocimiento por voz esté activado en el dispositivo."
                try {
                    recognizer?.cancel()
                } catch (_: Exception) {}
                return@Runnable
            }
            _currentStatus.value = "Reconectando servicio de voz..."
            recreateRecognizer()
        }
    }

    fun getErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Error de captura de audio (3)"
        SpeechRecognizer.ERROR_CLIENT -> "Error de cliente / reconocedor (5)"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta permiso de micrófono (9)"
        SpeechRecognizer.ERROR_NETWORK -> "Error de conexión de red (2)"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Tiempo de espera de red agotado (1)"
        SpeechRecognizer.ERROR_NO_MATCH -> "Sin palabras detectadas (7)"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Servicio de voz ocupado (8)"
        SpeechRecognizer.ERROR_SERVER -> "Error en servidor de voz (4)"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Pausa en la voz (6)"
        12 -> "Idioma no soportado (12)"
        13 -> "Idioma no disponible (13)"
        11 -> "Servidor desconectado (11)"
        10 -> "Demasiadas solicitudes (10)"
        else -> "Código de estado $error"
    }

    private fun createRecognizer(ctx: Context): SpeechRecognizer {
        try {
            val intent = Intent(android.speech.RecognitionService.SERVICE_INTERFACE)
            val services = ctx.packageManager.queryIntentServices(intent, 0)
            val googleService = services.firstOrNull { 
                it.serviceInfo.packageName.contains("google", ignoreCase = true) 
            }?.serviceInfo
            if (googleService != null) {
                val comp = ComponentName(googleService.packageName, googleService.name)
                Timber.i("LiveSpeech: using Google recognition service: $comp")
                return SpeechRecognizer.createSpeechRecognizer(ctx, comp)
            }
            val firstService = services.firstOrNull()?.serviceInfo
            if (firstService != null && !SpeechRecognizer.isRecognitionAvailable(ctx)) {
                val comp = ComponentName(firstService.packageName, firstService.name)
                Timber.i("LiveSpeech: binding to discovered service: $comp")
                return SpeechRecognizer.createSpeechRecognizer(ctx, comp)
            }
        } catch (e: Exception) {
            Timber.w(e, "LiveSpeech: service discovery failed")
        }
        return SpeechRecognizer.createSpeechRecognizer(ctx)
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
        if (!shouldKeepListening) return
        mainHandler.post {
            try {
                recognizer?.cancel()
                _currentStatus.value = "Iniciando servicio de voz..."
                startListeningInternal(currentLanguageTag)
            } catch (e: Exception) {
                recreateRecognizer()
            }
        }
    }

    fun feedPlaybackPcm(buffer: ByteBuffer, sampleRate: Int, channelCount: Int) {
        if (!shouldKeepListening) return
        try {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            val pos = buffer.position()
            val remaining = buffer.remaining()
            if (remaining < 4) return

            // Calculate sound level for visualizer from playback samples
            var sum = 0.0
            val checkSamples = (remaining / 2).coerceAtMost(400)
            for (i in 0 until checkSamples) {
                val bytePos = pos + i * 2
                if (bytePos + 2 <= buffer.limit()) {
                    val s = buffer.getShort(bytePos)
                    sum += (s * s)
                }
            }
            if (checkSamples > 0 && _inputMode.value == AudioInputMode.INTERNAL) {
                val rms = Math.sqrt(sum / checkSamples)
                val normalized = (rms / 28000.0).toFloat().coerceIn(0f, 1f)
                _soundLevel.value = normalized
            }
        } catch (_: Exception) {}
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            Timber.d("LiveSpeech: ready for speech")
            mainHandler.removeCallbacks(watchdogRunnable)
            _isListening.value = true
            _currentStatus.value = "Escuchando voz..."
            consecutiveErrors = 0
            watchdogCount = 0
            hasSuccessfullyRecognized = true
        }

        override fun onBeginningOfSpeech() {
            Timber.d("LiveSpeech: beginning of speech")
            mainHandler.removeCallbacks(watchdogRunnable)
            _currentStatus.value = "Voz detectada, procesando..."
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
            _currentStatus.value = "Finalizando frase..."
        }

        override fun onError(error: Int) {
            mainHandler.removeCallbacks(watchdogRunnable)
            val msg = getErrorMessage(error)
            Timber.w("LiveSpeech: recognition error: $error ($msg)")
            _lastErrorMessage.value = msg

            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                _isListening.value = false
                shouldKeepListening = false
                _currentStatus.value = "Permiso de micrófono requerido"
                return
            }

            if (!shouldKeepListening) {
                _isListening.value = false
                return
            }

            consecutiveErrors++

            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // Normal pauses between sentences; restart cleanly without destroying recognizer
                    _currentStatus.value = "Escuchando voz..."
                    consecutiveErrors = 0
                    mainHandler.postDelayed({
                        if (shouldKeepListening) {
                            startListeningInternal(currentLanguageTag)
                        }
                    }, 250L)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    _currentStatus.value = "Servicio ocupado, reanudando..."
                    mainHandler.postDelayed({
                        if (shouldKeepListening) {
                            startListeningInternal(currentLanguageTag)
                        }
                    }, 400L)
                }
                SpeechRecognizer.ERROR_CLIENT -> {
                    consecutiveErrors++
                    _currentStatus.value = "Reanudando escucha..."
                    val delayMs = if (consecutiveErrors > 3) 800L else 350L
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
                else -> {
                    consecutiveErrors++
                    _currentStatus.value = "Reanudando... ($msg)"
                    val delayMs = if (consecutiveErrors > 3) 1000L else 400L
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
            mainHandler.removeCallbacks(watchdogRunnable)
            consecutiveErrors = 0
            hasSuccessfullyRecognized = true
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val recognizedText = matches?.firstOrNull()?.trim().orEmpty()
            if (recognizedText.isNotBlank()) {
                val current = _transcribedLines.value.toMutableList()
                current.add(recognizedText)
                _transcribedLines.value = current
                _lastErrorMessage.value = null
            }
            _currentPartialText.value = ""
            _currentStatus.value = "Escuchando voz..."

            if (shouldKeepListening) {
                mainHandler.postDelayed({
                    if (shouldKeepListening) {
                        startListeningInternal(currentLanguageTag)
                    }
                }, 250L)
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
                _currentStatus.value = "Reconociendo en vivo..."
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
        _currentStatus.value = "Iniciando servicio de voz..."
        _lastErrorMessage.value = null
        consecutiveErrors = 0
        watchdogCount = 0
        hasSuccessfullyRecognized = false

        mainHandler.post {
            try {
                recognizer?.destroy()
                val newRecognizer = createRecognizer(context).apply {
                    setRecognitionListener(listener)
                }
                recognizer = newRecognizer
                startListeningInternal(currentLanguageTag)
            } catch (e: Exception) {
                Timber.e(e, "LiveSpeech: failed to create speech recognizer with context, trying app context")
                try {
                    val fallbackRecognizer = createRecognizer(app).apply {
                        setRecognitionListener(listener)
                    }
                    recognizer = fallbackRecognizer
                    startListeningInternal(currentLanguageTag)
                } catch (e2: Exception) {
                    Timber.e(e2, "LiveSpeech: fallback recognizer creation also failed")
                    _isListening.value = false
                    _currentStatus.value = "No se pudo iniciar servicio de voz"
                    _lastErrorMessage.value = e2.message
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
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 10000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            appContext?.packageName?.let { pkg ->
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, pkg)
            }
        }

        try {
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.postDelayed(watchdogRunnable, 4000L)
            rec.startListening(intent)
            _isListening.value = true
        } catch (e: Exception) {
            Timber.e(e, "LiveSpeech: startListening failed")
            mainHandler.removeCallbacks(watchdogRunnable)
            recreateRecognizer()
        }
    }

    private fun recreateRecognizer() {
        if (!shouldKeepListening) return
        mainHandler.post {
            try {
                recognizer?.destroy()
                recognizer = null
                val ctx = activeContextRef?.get() ?: appContext ?: return@post
                recognizer = createRecognizer(ctx).apply {
                    setRecognitionListener(listener)
                }
                startListeningInternal(currentLanguageTag)
            } catch (e: Exception) {
                Timber.w(e, "LiveSpeech: error recreating recognizer")
            }
        }
    }

    fun stop() {
        shouldKeepListening = false
        _isListening.value = false
        _currentPartialText.value = ""
        _soundLevel.value = 0f
        _currentStatus.value = "Detenido"
        consecutiveErrors = 0
        mainHandler.removeCallbacks(watchdogRunnable)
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
