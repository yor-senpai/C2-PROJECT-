package com.c2.companion.agent

import com.c2.companion.model.AssistantRunState
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.GeminiLiveState
import com.c2.companion.model.GeminiTtsState
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.VoiceEngineKind
import com.c2.companion.model.VoiceMode
import com.c2.companion.model.WakeWordState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SystemModelNotice(
    val noticeKey: String,
    val category: String,
    val message: String,
    val primaryModel: String,
    val activeModel: String,
    val recoverable: Boolean = true,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Single source of truth consumed simultaneously by Main C2 UI, C2AvatarCard,
 * C2OverlayService (Floating Status Board & Control Pill), and C2SettingsScreen.
 *
 * Every subsystem has its own independent runtime state so Wake Word pause/error
 * NEVER falsely renders as "C2 is ready" and Gemini TTS NEVER masquerades as
 * Gemini Live Connected.
 */
data class C2RuntimeSnapshot(
    val assistantState: AssistantRunState = AssistantRunState.READY,
    val assistantSubStatus: C2AssistantStatus = C2AssistantStatus.READY,
    val assistantHeadline: String = C2AssistantStatus.READY.headline,
    val assistantExplanation: String = C2AssistantStatus.READY.defaultExplanation,
    val isPaused: Boolean = false,
    val voiceMode: VoiceMode = VoiceMode.TEXT_CHAT_TTS,
    val wakeWordState: WakeWordState = WakeWordState.DISABLED,
    val wakeWordDetail: String = "Disabled",
    val geminiLiveState: GeminiLiveState = GeminiLiveState.DISCONNECTED,
    val geminiLiveModel: String = C2Defaults.DEFAULT_LIVE_MODEL,
    val geminiLiveDetail: String = "Disconnected",
    val geminiTtsState: GeminiTtsState = GeminiTtsState.READY,
    val geminiTtsDetail: String = "Ready",
    val micState: MicOwnershipState = MicOwnershipState.AVAILABLE,
    val activeVoiceEngine: VoiceEngineKind = VoiceEngineKind.GEMINI_TTS,
    val selectedVoiceName: String = C2Defaults.DEFAULT_LIVE_VOICE,
    val audioLevel: Float = 0f,
    val activeChatModel: String = C2Defaults.DEFAULT_CHAT_MODEL,
    val systemModelNotice: SystemModelNotice? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

object C2RuntimeStateManager {
    private val _state = MutableStateFlow(C2RuntimeSnapshot())
    val state: StateFlow<C2RuntimeSnapshot> = _state.asStateFlow()

    @Volatile
    private var lastShownNoticeKey: String? = null

    fun setVoiceMode(mode: VoiceMode) {
        _state.update { cur ->
            cur.copy(
                voiceMode = mode,
                activeVoiceEngine = when (mode) {
                    VoiceMode.GEMINI_LIVE -> VoiceEngineKind.GEMINI_LIVE
                    VoiceMode.TEXT_CHAT_TTS -> VoiceEngineKind.GEMINI_TTS
                },
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateAssistant(
        status: C2AssistantStatus,
        explanation: String = status.defaultExplanation,
        isBusy: Boolean? = null,
    ) {
        _state.update { cur ->
            val resolvedBusy = isBusy ?: when (status) {
                C2AssistantStatus.READY,
                C2AssistantStatus.COMPLETED,
                C2AssistantStatus.ERROR,
                C2AssistantStatus.NEEDS_PERMISSION,
                -> false
                else -> true
            }
            val runState = when {
                status == C2AssistantStatus.ERROR || status == C2AssistantStatus.NEEDS_PERMISSION -> AssistantRunState.ERROR
                resolvedBusy -> AssistantRunState.BUSY
                else -> AssistantRunState.READY
            }
            cur.copy(
                assistantState = runState,
                assistantSubStatus = status,
                assistantHeadline = status.headline,
                assistantExplanation = explanation.ifBlank { status.defaultExplanation }.take(140),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateWakeWord(state: WakeWordState, detail: String = state.label) {
        _state.update { cur ->
            cur.copy(
                wakeWordState = state,
                wakeWordDetail = detail.take(100),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateGeminiLive(
        state: GeminiLiveState,
        model: String? = null,
        detail: String = state.label,
    ) {
        _state.update { cur ->
            cur.copy(
                geminiLiveState = state,
                geminiLiveModel = model ?: cur.geminiLiveModel,
                geminiLiveDetail = detail.take(120),
                activeVoiceEngine = if (state == GeminiLiveState.CONNECTED || state == GeminiLiveState.CONNECTING || state == GeminiLiveState.RECONNECTING) {
                    VoiceEngineKind.GEMINI_LIVE
                } else if (cur.voiceMode == VoiceMode.TEXT_CHAT_TTS) {
                    VoiceEngineKind.GEMINI_TTS
                } else {
                    cur.activeVoiceEngine
                },
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateGeminiTts(
        state: GeminiTtsState,
        detail: String = state.label,
    ) {
        _state.update { cur ->
            cur.copy(
                geminiTtsState = state,
                geminiTtsDetail = detail.take(120),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateMicOwnership(micState: MicOwnershipState) {
        _state.update { cur ->
            cur.copy(
                micState = micState,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun updateVoiceMeta(engine: VoiceEngineKind, voiceName: String) {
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
        _state.update { cur ->
            cur.copy(
                isPaused = paused,
                assistantExplanation = if (paused) "Paused by user." else cur.assistantSubStatus.defaultExplanation,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun setActiveChatModel(model: String) {
        _state.update { cur ->
            if (cur.activeChatModel == model) cur else cur.copy(activeChatModel = model)
        }
    }

    /**
     * Publishes an optional system-level notice (e.g. primary model fell back to verified
     * secondary model). Deduplicates identical notices so they never spam the UI, and NEVER
     * touches assistant chat messages or memory history.
     */
    fun publishSystemModelNotice(notice: SystemModelNotice) {
        if (lastShownNoticeKey == notice.noticeKey && _state.value.systemModelNotice != null) {
            return
        }
        lastShownNoticeKey = notice.noticeKey
        _state.update { cur ->
            cur.copy(
                systemModelNotice = notice,
                activeChatModel = notice.activeModel,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun clearSystemModelNotice() {
        lastShownNoticeKey = null
        _state.update { cur ->
            if (cur.systemModelNotice == null) cur else cur.copy(systemModelNotice = null, updatedAtMs = System.currentTimeMillis())
        }
    }

    fun resetForTest() {
        lastShownNoticeKey = null
        _state.value = C2RuntimeSnapshot()
    }
}
