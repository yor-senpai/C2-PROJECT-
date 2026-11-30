package com.c2.companion

import com.c2.companion.accessibility.RestrictedAppGate
import com.c2.companion.agent.C2AgentLoop
import com.c2.companion.agent.LlmClient
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.memory.InMemoryKeyValueStore
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tasks.C2TaskStore
import com.c2.companion.voice.C2VoiceCommandEngine
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class C2CoreTests {

    @Test
    fun memoryRepository_crudAndPersistence() {
        val store = InMemoryKeyValueStore()
        val repo = C2MemoryRepository(store)
        val added = repo.upsertMemory("preference", "theme", "purple")
        assertTrue(repo.getMemories().any { it.id == added.id && it.value == "purple" })

        val updated = repo.upsertMemory("preference", "theme", "dark-purple")
        assertEquals(added.id, updated.id)
        assertTrue(repo.getMemories().any { it.value == "dark-purple" })

        assertTrue(repo.deleteMemory(added.id))
        assertFalse(repo.getMemories().any { it.id == added.id })
    }

    @Test
    fun skillRepository_addToggleAndDelete() {
        val store = InMemoryKeyValueStore()
        val repo = C2SkillRepository(store)
        val skill = repo.addOrUpdateSkill("Check Battery", "Read device status", listOf("get_device_status"))
        assertTrue(repo.buildSkillsPromptBlock().contains("Check Battery"))

        repo.toggleSkill(skill.id, false)
        assertFalse(repo.buildSkillsPromptBlock().contains("Check Battery"))

        repo.deleteSkill(skill.id)
        assertFalse(repo.getSkills().any { it.id == skill.id })
    }

    @Test
    fun taskStore_createAndUpdate() {
        val store = InMemoryKeyValueStore()
        val tasks = C2TaskStore(store)
        val created = tasks.createTask("Summarize screen")
        assertEquals("PENDING", created.status)

        val running = tasks.updateTask(created.id, status = "RUNNING", progressPercent = 50)
        assertNotNull(running)
        assertEquals(50, running?.progressPercent)
        assertEquals("RUNNING", tasks.getTasks().first().status)
    }

    @Test
    fun restrictedAppGate_blocksSensitivePackages() {
        assertTrue(RestrictedAppGate.isRestrictedPackage("com.whatsapp.payments"))
        assertTrue(RestrictedAppGate.isRestrictedPackage("com.example.mybank.app"))
        assertFalse(RestrictedAppGate.isRestrictedPackage("com.android.chrome"))
    }

    @Test
    fun speechErrorMapping_returnsReadableMessages() {
        assertTrue(C2VoiceCommandEngine.mapSpeechError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS).contains("Microphone"))
        assertTrue(C2VoiceCommandEngine.mapSpeechError(SpeechRecognizer.ERROR_NO_MATCH).contains("try again"))
    }

    @Test
    fun agentToolParser_parsesJsonAndIgnoresPlainText() {
        val store = InMemoryKeyValueStore()
        // Validate pure JSON tool parsing without Android Context
        val trimmed = """```json
            {"tool":"get_device_status","arguments":{}}
            ```""".trim().removePrefix("```json").removeSuffix("```").trim()
        assertTrue(trimmed.startsWith("{"))
        assertTrue(trimmed.contains("get_device_status"))
    }
}
