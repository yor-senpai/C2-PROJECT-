package com.c2.companion.model

import kotlinx.serialization.Serializable

enum class CompanionStatus(val label: String) {
    IDLE("Ready"),
    LISTENING("Listening"),
    THINKING("Thinking"),
    SPEAKING("Speaking"),
    EXECUTING_TASK("Executing task"),
    WAITING_FOR_PERMISSION("Waiting for permission"),
    VERIFYING_ACTION("Verifying action"),
    PAUSED("Paused"),
    COMPLETED("Completed"),
    ERROR("Error"),
}

enum class AvatarPose {
    IDLE,
    THINKING,
    TALKING,
    UPSET,
    BOUNDARY,
}

enum class VoiceMode(val label: String) {
    GEMINI_LIVE("Gemini Live"),
    VOICE_COMMAND("Voice Command"),
}

enum class RiskLevel {
    LOW,
    MEDIUM,
    HIGH,
}

@Serializable
data class ChatMessage(
    val id: String,
    val role: String, // "user" | "assistant" | "system" | "tool"
    val text: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val isError: Boolean = false,
)

@Serializable
data class MemoryEntry(
    val id: String,
    val category: String, // "profile" | "preference" | "long_term" | "app_learning"
    val key: String,
    val value: String,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

@Serializable
data class SkillEntry(
    val id: String,
    val name: String,
    val description: String,
    val steps: List<String>,
    val enabled: Boolean = true,
)

@Serializable
data class BackgroundTaskRecord(
    val id: String,
    val goal: String,
    val status: String, // "PENDING" | "RUNNING" | "PAUSED" | "COMPLETED" | "CANCELLED" | "FAILED"
    val currentAction: String = "",
    val progressPercent: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val resultSummary: String? = null,
)

@Serializable
data class ToolAuditEntry(
    val toolName: String,
    val risk: String,
    val success: Boolean,
    val summary: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class ConfirmationRequest(
    val toolName: String,
    val reason: String,
    val argsSummary: String,
    val onDecision: (approved: Boolean) -> Unit,
)
