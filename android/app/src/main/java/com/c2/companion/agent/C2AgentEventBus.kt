package com.c2.companion.agent

import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.VoiceEngineKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class C2LiveOverlayState(
    val status: C2AssistantStatus = C2AssistantStatus.READY,
    val headline: String = C2AssistantStatus.READY.headline,
    val explanation: String = C2AssistantStatus.READY.defaultExplanation,
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val isBusy: Boolean = false,
    val isPaused: Boolean = false,
    val audioLevel: Float = 0f,
    val activeVoiceEngine: VoiceEngineKind = VoiceEngineKind.GEMINI_TTS,
    val selectedVoiceName: String = "Aoede",
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Single real-time event bus driving both the main Assistant Card and the native
 * WindowManager Floating Status Board + Floating Assistant Control.
 * Never invents fake progress — reflects genuine tool, voice, and network states.
 */
object C2AgentEventBus {
    private val _state = MutableStateFlow(C2LiveOverlayState())
    val state: StateFlow<C2LiveOverlayState> = _state.asStateFlow()

    @Volatile
    private var pauseRequested: Boolean = false

    @Volatile
    var onTogglePauseFromOverlay: (() -> Unit)? = null

    fun publishStatus(
        status: C2AssistantStatus,
        explanation: String = status.defaultExplanation,
        isListening: Boolean? = null,
        isSpeaking: Boolean? = null,
        isBusy: Boolean? = null,
    ) {
        _state.update { cur ->
            cur.copy(
                status = status,
                headline = status.headline,
                explanation = explanation.ifBlank { status.defaultExplanation }.take(120),
                isListening = isListening ?: cur.isListening,
                isSpeaking = isSpeaking ?: cur.isSpeaking,
                isBusy = isBusy ?: cur.isBusy,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateVoiceMeta(
        engine: VoiceEngineKind,
        voiceName: String,
    ) {
        _state.update { cur ->
            cur.copy(
                activeVoiceEngine = engine,
                selectedVoiceName = voiceName,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateAudioLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        _state.update { cur ->
            if (kotlin.math.abs(cur.audioLevel - clamped) < 0.03f && clamped != 0f) cur
            else cur.copy(audioLevel = clamped)
        }
    }

    fun setPaused(paused: Boolean) {
        pauseRequested = paused
        _state.update { cur ->
            cur.copy(
                isPaused = paused,
                explanation = if (paused) "Paused by user." else cur.status.defaultExplanation,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun togglePause() {
        val next = !pauseRequested
        setPaused(next)
        onTogglePauseFromOverlay?.invoke()
    }

    suspend fun awaitIfPaused() {
        while (pauseRequested) {
            delay(150L)
        }
    }

    fun statusForToolCall(toolName: String): Pair<C2AssistantStatus, String> = when (toolName) {
        "read_screen", "perceive_screen" ->
            C2AssistantStatus.LOOKING_SCREEN to "Looking at the current screen..."
        "launch_app", "open_deeplink", "resolve_deeplink", "list_app_deeplinks" ->
            C2AssistantStatus.OPENING_APP to "Opening the requested application..."
        "type_text", "set_value" ->
            C2AssistantStatus.TYPING to "Entering requested text..."
        "scroll" ->
            C2AssistantStatus.SCROLLING to "Scrolling the active view..."
        "read_notifications", "resolve_contact", "get_device_status" ->
            C2AssistantStatus.SEARCHING to "Searching for the information..."
        "tap", "double_tap", "long_press", "swipe", "press_back", "press_home", "press_enter", "open_notifications", "system_intent", "clipboard", "save_memory" ->
            C2AssistantStatus.EXECUTING to "Running `$toolName`..."
        else ->
            C2AssistantStatus.EXECUTING to "Running `$toolName`..."
    }
}
