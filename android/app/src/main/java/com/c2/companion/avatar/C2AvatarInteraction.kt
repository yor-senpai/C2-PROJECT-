package com.c2.companion.avatar

import com.c2.companion.model.C2AvatarState

data class C2TouchZone(
    val id: String,
    val label: String,
    val xStart: Float,
    val yStart: Float,
    val width: Float,
    val height: Float,
) {
    fun containsNormalized(nx: Float, ny: Float): Boolean {
        return nx >= xStart && nx <= (xStart + width) && ny >= yStart && ny <= (yStart + height)
    }
}

data class AbuseAnalysis(
    val isAbusive: Boolean,
    val severityScore: Float,
    val suggestedState: C2AvatarState,
    val reactionMessage: String?,
)

/**
 * Ported natively from C2's React companion (`c2-web/src/modules/avatar/types.ts`
 * and `abuseClassifier.ts`) so C2 keeps her characteristic boundary and emotional states.
 */
object C2AvatarInteraction {
    val defaultTouchZones: List<C2TouchZone> = listOf(
        C2TouchZone("chest_zone", "Upper Personal Boundary", 0.32f, 0.24f, 0.36f, 0.20f),
        C2TouchZone("hip_zone", "Mid Personal Boundary", 0.25f, 0.45f, 0.50f, 0.18f),
        C2TouchZone("gluteal_zone", "Lower Personal Boundary", 0.25f, 0.63f, 0.50f, 0.20f),
    )

    private val strongAbuseKeywords = listOf(
        "shut up", "useless", "stupid", "idiot", "dumb", "trash", "garbage",
        "hate you", "get lost", "bakwas", "bewakoof", "gadha", "pagal",
    )

    fun hitTestTouchZone(normalizedX: Float, normalizedY: Float): C2TouchZone? {
        return defaultTouchZones.firstOrNull { it.containsNormalized(normalizedX, normalizedY) }
    }

    fun analyzeMessage(input: String): AbuseAnalysis {
        val lower = input.lowercase().trim()
        if (lower.isEmpty()) {
            return AbuseAnalysis(false, 0f, C2AvatarState.IDLE, null)
        }
        val hits = strongAbuseKeywords.count { lower.contains(it) }
        val isAllCapsShouting = input.length >= 12 &&
            input.count { it.isLetter() } >= 8 &&
            input.filter { it.isLetter() }.all { it.isUpperCase() }

        val score = ((hits * 0.45f) + if (isAllCapsShouting) 0.35f else 0f).coerceIn(0f, 1f)
        return if (score >= 0.4f) {
            AbuseAnalysis(
                isAbusive = true,
                severityScore = score,
                suggestedState = C2AvatarState.UPSET,
                reactionMessage = "Hey... even as an AI companion I prefer being spoken to respectfully.",
            )
        } else {
            AbuseAnalysis(false, score, C2AvatarState.THINKING, null)
        }
    }
}
