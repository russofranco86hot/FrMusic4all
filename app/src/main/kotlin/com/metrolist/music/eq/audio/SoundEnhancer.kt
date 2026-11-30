/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.eq.audio

import android.media.audiofx.BassBoost
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import timber.log.Timber

object SoundEnhancer {
    private const val TAG = "SoundEnhancer"

    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null

    var isBassBoostEnabled: Boolean = false
        set(value) {
            field = value
            runCatching {
                bassBoost?.enabled = value
            }
        }

    var bassBoostStrength: Short = 0
        set(value) {
            field = value
            runCatching {
                if (bassBoost?.strengthSupported == true) {
                    bassBoost?.setStrength(value)
                }
            }
        }

    var isVirtualizerEnabled: Boolean = false
        set(value) {
            field = value
            runCatching {
                virtualizer?.enabled = value
            }
        }

    var virtualizerStrength: Short = 0
        set(value) {
            field = value
            runCatching {
                if (virtualizer?.strengthSupported == true) {
                    virtualizer?.setStrength(value)
                }
            }
        }

    var isLoudnessEnabled: Boolean = false
        set(value) {
            field = value
            runCatching {
                loudnessEnhancer?.enabled = value
            }
        }

    var loudnessGainMb: Int = 0
        set(value) {
            field = value
            runCatching {
                loudnessEnhancer?.setTargetGain(value)
            }
        }

    fun onAudioSessionOpened(audioSessionId: Int) {
        if (audioSessionId <= 0) return
        release()
        try {
            bassBoost = BassBoost(0, audioSessionId).apply {
                enabled = isBassBoostEnabled
                if (strengthSupported) {
                    setStrength(bassBoostStrength)
                }
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed to initialize BassBoost on session %d", audioSessionId)
        }

        try {
            virtualizer = Virtualizer(0, audioSessionId).apply {
                enabled = isVirtualizerEnabled
                if (strengthSupported) {
                    setStrength(virtualizerStrength)
                }
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed to initialize Virtualizer on session %d", audioSessionId)
        }

        try {
            loudnessEnhancer = LoudnessEnhancer(audioSessionId).apply {
                enabled = isLoudnessEnabled
                setTargetGain(loudnessGainMb)
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed to initialize LoudnessEnhancer on session %d", audioSessionId)
        }
    }

    fun onAudioSessionClosed() {
        release()
    }

    fun release() {
        runCatching { bassBoost?.release() }
        runCatching { virtualizer?.release() }
        runCatching { loudnessEnhancer?.release() }
        bassBoost = null
        virtualizer = null
        loudnessEnhancer = null
    }
}
