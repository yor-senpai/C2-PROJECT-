package com.c2.companion.skills

import com.c2.companion.memory.KeyValueStore
import com.c2.companion.model.C2SkillItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class C2SkillRepository(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true }

    fun getSkills(): List<C2SkillItem> {
        val raw = store.getString(SKILLS_KEY, "[]")
        return runCatching { json.decodeFromString<List<C2SkillItem>>(raw) }.getOrDefault(emptyList())
    }

    fun addOrUpdateSkill(name: String, instruction: String, tools: List<String> = emptyList()): C2SkillItem {
        val cleanName = name.trim().take(80)
        val cleanInstruction = instruction.trim().take(1200)
        require(cleanName.isNotEmpty() && cleanInstruction.isNotEmpty()) {
            "Skill name and instruction are required."
        }
        val list = getSkills().toMutableList()
        val idx = list.indexOfFirst { it.name.equals(cleanName, ignoreCase = true) }
        val skill = if (idx >= 0) {
            list[idx].copy(
                name = cleanName,
                instruction = cleanInstruction,
                tools = tools.map { it.trim() }.filter { it.isNotEmpty() },
            ).also { list[idx] = it }
        } else {
            C2SkillItem(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                instruction = cleanInstruction,
                tools = tools.map { it.trim() }.filter { it.isNotEmpty() },
                enabled = true,
            ).also { list.add(0, it) }
        }
        save(list)
        return skill
    }

    fun toggleSkill(id: String, enabled: Boolean): C2SkillItem? {
        val list = getSkills().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = list[idx].copy(enabled = enabled)
        list[idx] = updated
        save(list)
        return updated
    }

    fun deleteSkill(id: String): Boolean {
        val list = getSkills()
        val filtered = list.filterNot { it.id == id }
        if (filtered.size == list.size) return false
        save(filtered)
        return true
    }

    fun buildSkillsPromptBlock(): String {
        val enabled = getSkills().filter { it.enabled }
        if (enabled.isEmpty()) return ""
        return buildString {
            appendLine("## Active User Skills")
            enabled.take(20).forEach { skill ->
                val toolNote = if (skill.tools.isNotEmpty()) " (Tools: ${skill.tools.joinToString()})" else ""
                appendLine("- **${skill.name}**$toolNote: ${skill.instruction}")
            }
        }.trim()
    }

    private fun save(skills: List<C2SkillItem>) {
        store.putString(SKILLS_KEY, json.encodeToString(skills.take(40)))
    }

    companion object {
        private const val SKILLS_KEY = "c2_skills_json"
    }
}
