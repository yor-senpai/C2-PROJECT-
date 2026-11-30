package com.c2.companion.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Communication audio routing helper adapted from AURA's CommAudio (`MicStream.kt`).
 * Configures `MODE_IN_COMMUNICATION` + builtin speaker so hardware Acoustic Echo
 * Cancellation (AEC) prevents C2's own TTS/Live voice from re-triggering her mic.
 */
object CommAudio {
    @Volatile
    private var entered = false

    fun enter(context: Context) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (speaker != null && am.communicationDevice?.id != speaker.id) {
                    am.setCommunicationDevice(speaker)
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
            entered = true
        }
    }

    fun leave(context: Context) {
        if (!entered) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        }
        entered = false
    }
}
