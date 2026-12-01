package com.c2.companion.model

import kotlinx.serialization.Serializable

enum class C2AvatarState {
    IDLE,
    THINKING,
    TALKING,
    UPSET,
    BOUNDARY,
}

enum class RiskLevel {
    LOW,
    MEDIUM,
    HIGH,
}

enum class VoiceEngineKind(val displayName: String) {
    GEMINI_TTS("Gemini TTS"),
    GEMINI_LIVE("Gemini Live"),
    ANDROID_TTS_FALLBACK("Android TTS (Fallback)"),
}

enum class C2AssistantStatus(val headline: String, val defaultExplanation: String) {
    READY("C2 is ready.", "Ready to assist you."),
    LISTENING("C2 is listening...", "Listening for your voice..."),
    UNDERSTANDING("C2 is understanding...", "Understanding your request..."),
    THINKING("C2 is thinking...", "Thinking and planning next step..."),
    SEARCHING("C2 is searching...", "Searching for the information..."),
    LOOKING_SCREEN("C2 is looking at the screen...", "Looking at the current screen..."),
    OPENING_APP("C2 is opening an application...", "Opening the requested application..."),
    TYPING("C2 is typing...", "Typing requested text..."),
    SCROLLING("C2 is scrolling...", "Scrolling through the screen..."),
    EXECUTING("C2 is executing...", "Executing requested action..."),
    VERIFYING("C2 is verifying...", "Checking the result..."),
    SPEAKING("C2 is speaking...", "Speaking response via Gemini voice..."),
    COMPLETED("C2 completed the task.", "Your task is complete."),
    NEEDS_PERMISSION("C2 needs permission.", "Required Android permission is disabled."),
    ERROR("C2 encountered an error.", "An error occurred during the request."),
}

@Serializable
data class C2MemoryItem(
    val id: String,
    val category: String,
    val key: String,
    val value: String,
    val timestampMs: Long,
)

@Serializable
data class C2SkillItem(
    val id: String,
    val name: String,
    val instruction: String,
    val tools: List<String> = emptyList(),
    val enabled: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis(),
)

@Serializable
data class C2TaskRecord(
    val id: String,
    val prompt: String,
    val status: String, // PENDING, RUNNING, PAUSED, COMPLETED, FAILED, CANCELLED
    val progressPercent: Int = 0,
    val resultSummary: String? = null,
    val lastError: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val isTerminal: Boolean
        get() = status == "COMPLETED" || status == "FAILED" || status == "CANCELLED"
}

data class C2ChatMessage(
    val id: String,
    val role: String, // "user", "assistant", "tool", "system"
    val content: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val imagePreviewBase64: String? = null,
    val isError: Boolean = false,
    val errorHint: String? = null,
    val isCancelled: Boolean = false,
    val sourcePrompt: String? = null,
)

data class C2PendingConfirmation(
    val toolName: String,
    val description: String,
    val argumentsJson: String,
    val riskLevel: RiskLevel,
)

@Serializable
data class C2BackupPayload(
    val schemaVersion: Int = 2,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val memories: List<C2MemoryItem> = emptyList(),
    val skills: List<C2SkillItem> = emptyList(),
    val preferredUserTitle: String = "Master",
)

object C2Defaults {
    const val DEFAULT_CHAT_MODEL = "gemini-3.8-flash"
    const val FALLBACK_CHAT_MODEL = "gemini-3.5-flash-lite"
    const val LEGACY_ALIAS_MODEL = "gemini-flash-latest"
    const val DEFAULT_TTS_MODEL = "gemini-3.8-flash-tts"
    const val FALLBACK_TTS_MODEL = "gemini-2.5-flash-preview-tts"
    const val DEFAULT_LIVE_MODEL = "models/gemini-3.8-live"
    const val DEFAULT_LIVE_VOICE = "Aoede"

    val GEMINI_VOICES: List<Pair<String, String>> = listOf(
        "Aoede" to "Breezy",
        "Veda" to "Expressive",
        "Kore" to "Firm",
        "Zephyr" to "Bright",
        "Puck" to "Upbeat",
        "Charon" to "Informative",
        "Fenrir" to "Excitable",
        "Leda" to "Youthful",
        "Orus" to "Firm",
        "Callirrhoe" to "Easy-going",
        "Autonoe" to "Bright",
        "Enceladus" to "Breathy",
        "Iapetus" to "Clear",
        "Umbriel" to "Easy-going",
        "Algieba" to "Smooth",
        "Despina" to "Smooth",
        "Erinome" to "Clear",
        "Algenib" to "Gravelly",
        "Rasalgethi" to "Informative",
        "Laomedeia" to "Upbeat",
        "Achernar" to "Soft",
        "Alnilam" to "Firm",
        "Schedar" to "Even",
        "Gacrux" to "Mature",
        "Pulcherrima" to "Forward",
        "Achird" to "Friendly",
        "Zubenelgenubi" to "Casual",
        "Vindemiatrix" to "Gentle",
        "Sadachbia" to "Lively",
        "Sadaltager" to "Knowledgeable",
        "Sulafat" to "Warm",
    )
}
