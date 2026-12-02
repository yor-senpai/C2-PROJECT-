package com.c2.companion.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.logging.C2Logger
import com.c2.companion.model.MicOwnershipState
import java.util.concurrent.CopyOnWriteArraySet

enum class MicOwner {
    NONE,
    WAKE_WORD,
    VOICE_COMMAND,
    GEMINI_LIVE,
}

enum class PlaybackOwner {
    NONE,
    GEMINI_TTS,
    GEMINI_LIVE,
    ANDROID_TTS_FALLBACK,
}

/**
 * Thread-safe single arbiter for Microphone capture ownership, Speaker playback ownership,
 * and Android AudioFocus across Wake Word, Push-to-Talk Voice Command, Gemini TTS, and Gemini Live.
 *
 * Prevents:
 * - Multiple simultaneous AudioRecord / SpeechRecognizer microphone loops
 * - Wake Word staying bound while Gemini Live or Voice Command needs the mic
 * - Gemini TTS and Gemini Live playing over each other
 * - Stale state on AudioFocus interruption (calls, media, alarms)
 */
object C2AudioCoordinator {
    private val lock = Any()

    @Volatile
    private var micOwner: MicOwner = MicOwner.NONE

    @Volatile
    private var playbackOwner: PlaybackOwner = PlaybackOwner.NONE

    @Volatile
    private var activeFocusRequest: AudioFocusRequest? = null

    private val wakeYieldHandlers = CopyOnWriteArraySet<WakeYieldHandler>()
    private val ttsInterruptHandlers = CopyOnWriteArraySet<() -> Unit>()
    private val liveInterruptHandlers = CopyOnWriteArraySet<() -> Unit>()
    private val commandInterruptHandlers = CopyOnWriteArraySet<() -> Unit>()

    interface WakeYieldHandler {
        fun onYieldMicrophoneFor(newOwner: MicOwner)
        fun onMicrophoneAvailableForWake()
    }

    fun registerWakeHandler(handler: WakeYieldHandler) {
        wakeYieldHandlers.add(handler)
    }

    fun unregisterWakeHandler(handler: WakeYieldHandler) {
        wakeYieldHandlers.remove(handler)
    }

    fun registerTtsStopper(handler: () -> Unit) {
        ttsInterruptHandlers.add(handler)
    }

    fun unregisterTtsStopper(handler: () -> Unit) {
        ttsInterruptHandlers.remove(handler)
    }

    fun registerLiveStopper(handler: () -> Unit) {
        liveInterruptHandlers.add(handler)
    }

    fun unregisterLiveStopper(handler: () -> Unit) {
        liveInterruptHandlers.remove(handler)
    }

    fun registerCommandStopper(handler: () -> Unit) {
        commandInterruptHandlers.add(handler)
    }

    fun unregisterCommandStopper(handler: () -> Unit) {
        commandInterruptHandlers.remove(handler)
    }

    fun currentMicOwner(): MicOwner = micOwner
    fun currentPlaybackOwner(): PlaybackOwner = playbackOwner

    /**
     * Grants exclusive microphone ownership to [owner].
     * - If WAKE_WORD tries to acquire while VOICE_COMMAND or GEMINI_LIVE owns the mic, returns false.
     * - If VOICE_COMMAND or GEMINI_LIVE acquires the mic, stops WAKE_WORD & other lower-priority mic loops synchronously first.
     */
    fun acquireMic(owner: MicOwner, context: Context? = null): Boolean {
        synchronized(lock) {
            if (owner == MicOwner.NONE) return false
            if (owner == MicOwner.WAKE_WORD &&
                (micOwner == MicOwner.VOICE_COMMAND || micOwner == MicOwner.GEMINI_LIVE)
            ) {
                return false
            }

            if (micOwner != owner) {
                when (owner) {
                    MicOwner.GEMINI_LIVE -> {
                        wakeYieldHandlers.forEach { runCatching { it.onYieldMicrophoneFor(owner) } }
                        commandInterruptHandlers.forEach { runCatching { it.invoke() } }
                        ttsInterruptHandlers.forEach { runCatching { it.invoke() } }
                        if (playbackOwner == PlaybackOwner.GEMINI_TTS || playbackOwner == PlaybackOwner.ANDROID_TTS_FALLBACK) {
                            playbackOwner = PlaybackOwner.NONE
                        }
                    }
                    MicOwner.VOICE_COMMAND -> {
                        wakeYieldHandlers.forEach { runCatching { it.onYieldMicrophoneFor(owner) } }
                        liveInterruptHandlers.forEach { runCatching { it.invoke() } }
                        ttsInterruptHandlers.forEach { runCatching { it.invoke() } }
                        if (playbackOwner == PlaybackOwner.GEMINI_TTS || playbackOwner == PlaybackOwner.ANDROID_TTS_FALLBACK) {
                            playbackOwner = PlaybackOwner.NONE
                        }
                    }
                    MicOwner.WAKE_WORD, MicOwner.NONE -> Unit
                }
            }

            micOwner = owner
            C2Logger.d("C2AudioCoord", "Acquired mic ownership: $owner")
            if (context != null && owner != MicOwner.WAKE_WORD) {
                requestFocus(context, exclusive = (owner == MicOwner.GEMINI_LIVE))
            }
            C2RuntimeStateManager.updateMicOwnership(toRuntimeMicState(owner))
            return true
        }
    }

    fun releaseMic(owner: MicOwner, context: Context? = null) {
        var notifyWakeAvailable = false
        synchronized(lock) {
            if (micOwner != owner) return
            micOwner = MicOwner.NONE
            C2Logger.d("C2AudioCoord", "Released mic ownership: $owner")
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
            if (owner != MicOwner.WAKE_WORD) {
                if (context != null && playbackOwner == PlaybackOwner.NONE) {
                    abandonFocus(context)
                }
                notifyWakeAvailable = true
            }
        }
        if (notifyWakeAvailable) {
            wakeYieldHandlers.forEach { runCatching { it.onMicrophoneAvailableForWake() } }
        }
    }

    fun acquirePlayback(owner: PlaybackOwner, context: Context? = null): Boolean {
        synchronized(lock) {
            if (owner == PlaybackOwner.NONE) return false
            if ((owner == PlaybackOwner.GEMINI_TTS || owner == PlaybackOwner.ANDROID_TTS_FALLBACK) &&
                micOwner == MicOwner.GEMINI_LIVE
            ) {
                return false // Never let TTS barge into an active Gemini Live audio call
            }
            if (playbackOwner != owner) {
                when (owner) {
                    PlaybackOwner.GEMINI_LIVE -> {
                        ttsInterruptHandlers.forEach { runCatching { it.invoke() } }
                    }
                    else -> Unit
                }
            }
            playbackOwner = owner
            if (context != null) {
                requestFocus(context, exclusive = (owner == PlaybackOwner.GEMINI_LIVE))
            }
            return true
        }
    }

    fun releasePlayback(owner: PlaybackOwner, context: Context? = null) {
        synchronized(lock) {
            if (playbackOwner != owner) return
            playbackOwner = PlaybackOwner.NONE
            if (context != null && (micOwner == MicOwner.NONE || micOwner == MicOwner.WAKE_WORD)) {
                abandonFocus(context)
            }
        }
    }

    private fun toRuntimeMicState(owner: MicOwner): MicOwnershipState = when (owner) {
        MicOwner.NONE -> MicOwnershipState.AVAILABLE
        MicOwner.WAKE_WORD -> MicOwnershipState.IN_USE_WAKE_WORD
        MicOwner.VOICE_COMMAND -> MicOwnershipState.IN_USE_VOICE_COMMAND
        MicOwner.GEMINI_LIVE -> MicOwnershipState.IN_USE_GEMINI_LIVE
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                ttsInterruptHandlers.forEach { runCatching { it.invoke() } }
                commandInterruptHandlers.forEach { runCatching { it.invoke() } }
                liveInterruptHandlers.forEach { runCatching { it.invoke() } }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Incoming phone call / alarm etc. yields TTS & active mic loops cleanly
                ttsInterruptHandlers.forEach { runCatching { it.invoke() } }
                commandInterruptHandlers.forEach { runCatching { it.invoke() } }
            }
        }
    }

    private fun requestFocus(context: Context, exclusive: Boolean) {
        val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val prev = activeFocusRequest
                if (prev != null) {
                    am.abandonAudioFocusRequest(prev)
                }
                val gain = if (exclusive) {
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
                } else {
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(if (exclusive) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(gain)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                am.requestAudioFocus(req)
                activeFocusRequest = req
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    focusListener,
                    if (exclusive) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                )
            }
        }
    }

    private fun abandonFocus(context: Context) {
        val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activeFocusRequest?.let { req ->
                    am.abandonAudioFocusRequest(req)
                    activeFocusRequest = null
                }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            micOwner = MicOwner.NONE
            playbackOwner = PlaybackOwner.NONE
            activeFocusRequest = null
        }
    }
}
