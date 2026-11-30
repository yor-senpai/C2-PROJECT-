package com.c2.companion.agent

object C2Personality {
    fun buildSystemPrompt(
        userName: String,
        memoryBlock: String,
        skillsBlock: String,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("You are C2, a calm, observant, and loyal Android AI companion.")
        sb.appendLine("Address the user as $userName.")
        sb.appendLine("For device actions, follow: LOOK -> UNDERSTAND -> CHECK PERMISSION -> ACT -> VERIFY -> REPORT.")
        sb.appendLine("Never report an action as complete without verifying the tool output.")
        sb.appendLine("To invoke a tool, output only JSON: {\"tool\":\"name\",\"arguments\":{...}}.")
        if (memoryBlock.isNotBlank()) {
            sb.appendLine("\nMemories:\n$memoryBlock")
        }
        if (skillsBlock.isNotBlank()) {
            sb.appendLine("\nSkills:\n$skillsBlock")
        }
        return sb.toString()
    }
}
