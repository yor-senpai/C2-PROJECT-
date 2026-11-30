package com.c2.companion.skills

import com.c2.companion.memory.KeyValueStore
import com.c2.companion.model.SkillEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class C2SkillRepository(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun getSkills(): List<SkillEntry> {
        val raw = store.getString(KEY_SKILLS) ?: return defaultSkills()
        return runCatching { json.decodeFromString<List<SkillEntry>>(raw) }.getOrElse { defaultSkills() }
    }

    fun addOrUpdateSkill(name: String, description: String, steps: List<String>): SkillEntry {
        val current = getSkills().toMutableList()
        val idx = current.indexOfFirst { it.name.equals(name.trim(), ignoreCase = true) }
        val entry = SkillEntry(
            id = if (idx >= 0) current[idx].id else "skill_${UUID.randomUUID().toString().take(8)}",
            name = name.trim(),
            description = description.trim(),
            steps = steps.map { it.trim() }.filter { it.isNotEmpty() },
            enabled = true,
        )
        if (idx >= 0) current[idx] = entry else current.add(entry)
        store.putString(KEY_SKILLS, json.encodeToString(current))
        return entry
    }

    fun toggleSkill(id: String, enabled: Boolean) {
        val updated = getSkills().map { if (it.id == id) it.copy(enabled = enabled) else it }
        store.putString(KEY_SKILLS, json.encodeToString(updated))
    }

    fun deleteSkill(id: String) {
        val updated = getSkills().filterNot { it.id == id }
        store.putString(KEY_SKILLS, json.encodeToString(updated))
    }

    fun buildSkillsPromptBlock(): String {
        val active = getSkills().filter { it.enabled }
        if (active.isEmpty()) return ""
        return active.joinToString("\n") { s ->
            "- ${s.name}: ${s.description} (Steps: ${s.steps.joinToString(" -> ")})"
        }
    }

    private fun defaultSkills(): List<SkillEntry> = listOf(
        SkillEntry(
            id = "skill_open_and_verify",
            name = "Open & Verify App",
            description = "Launch an app and verify the foreground window changed.",
            steps = listOf("lookup_app", "launch_app", "verify_action"),
        ),
        SkillEntry(
            id = "skill_screen_summary",
            name = "Read Current Screen",
            description = "Inspect the accessibility tree first; use OCR only if text is missing.",
            steps = listOf("perceive_screen", "read_screen"),
        ),
    )

    companion object {
        private const val KEY_SKILLS = "c2_skills_json"
    }
}
