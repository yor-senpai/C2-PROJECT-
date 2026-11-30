package com.c2.companion.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WorkOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.c2.companion.C2Application
import com.c2.companion.R
import com.c2.companion.accessibility.C2AccessibilityService
import com.c2.companion.agent.C2AgentLoop
import com.c2.companion.agent.C2Personality
import com.c2.companion.agent.LlmClient
import com.c2.companion.agent.LlmConfig
import com.c2.companion.mcp.C2McpServer
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.AvatarPose
import com.c2.companion.model.ChatMessage
import com.c2.companion.model.CompanionStatus
import com.c2.companion.model.ConfirmationRequest
import com.c2.companion.model.VoiceMode
import com.c2.companion.services.C2ForegroundService
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tasks.C2BackgroundWorker
import com.c2.companion.tasks.C2TaskStore
import com.c2.companion.tools.C2ToolRegistry
import com.c2.companion.ui.theme.C2Colors
import com.c2.companion.voice.C2VoiceCommandEngine
import com.c2.companion.voice.GeminiLiveClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun C2App(activity: Activity) {
    val scope = rememberCoroutineScope()
    val app = C2Application.instance
    val store = app.store
    val memoryRepo = remember { C2MemoryRepository(store) }
    val skillRepo = remember { C2SkillRepository(store) }
    val taskStore = remember { C2TaskStore(store) }
    val toolRegistry = remember { C2ToolRegistry(activity.applicationContext) }
    val mcpServer = remember { C2McpServer(toolRegistry) }
    val agentLoop = remember { C2AgentLoop(LlmClient(), toolRegistry, memoryRepo, skillRepo) }

    val accConnected by C2AccessibilityService.connected.collectAsState()

    var status by remember { mutableStateOf(CompanionStatus.IDLE) }
    var statusDetail by remember { mutableStateOf("Ready") }
    var pose by remember { mutableStateOf(AvatarPose.IDLE) }
    var voiceMode by remember { mutableStateOf(VoiceMode.VOICE_COMMAND) }
    var isListening by remember { mutableStateOf(false) }
    var isSpeaking by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var pendingConfirm by remember { mutableStateOf<ConfirmationRequest?>(null) }

    var showSettings by remember { mutableStateOf(false) }
    var showMemory by remember { mutableStateOf(false) }
    var showTasks by remember { mutableStateOf(false) }

    var apiKey by remember { mutableStateOf(store.getString("c2_api_key", "").orEmpty()) }
    var modelName by remember { mutableStateOf(store.getString("c2_model", "gemini-2.5-flash") ?: "gemini-2.5-flash") }
    var provider by remember { mutableStateOf(store.getString("c2_provider", "gemini") ?: "gemini") }
    var baseUrl by remember { mutableStateOf(store.getString("c2_base_url", "").orEmpty()) }
    var mcpEnabled by remember { mutableStateOf(false) }

    var inputText by remember { mutableStateOf("") }
    val messages = remember {
        mutableStateListOf<ChatMessage>().apply {
            val saved = memoryRepo.getHistory()
            if (saved.isEmpty()) {
                add(ChatMessage("welcome", "assistant", "Welcome back, ${memoryRepo.getUserName()}. I am C2, ready when you are."))
            } else {
                addAll(saved)
            }
        }
    }

    fun updateStatus(newStatus: CompanionStatus, detail: String = newStatus.label) {
        status = newStatus
        statusDetail = detail
        pose = when (newStatus) {
            CompanionStatus.THINKING, CompanionStatus.EXECUTING_TASK, CompanionStatus.VERIFYING_ACTION -> AvatarPose.THINKING
            CompanionStatus.SPEAKING -> AvatarPose.TALKING
            CompanionStatus.WAITING_FOR_PERMISSION -> AvatarPose.BOUNDARY
            CompanionStatus.ERROR -> AvatarPose.UPSET
            else -> AvatarPose.IDLE
        }
    }

    val voiceCmd = remember {
        C2VoiceCommandEngine(
            context = activity.applicationContext,
            onTranscript = { spoken ->
                inputText = spoken
            },
            onListeningChanged = { active ->
                isListening = active
                if (active) updateStatus(CompanionStatus.LISTENING, "Listening...")
                else if (status == CompanionStatus.LISTENING) updateStatus(CompanionStatus.IDLE)
            },
            onSpeakingChanged = { speaking ->
                isSpeaking = speaking
                if (speaking) updateStatus(CompanionStatus.SPEAKING, "Speaking")
                else if (status == CompanionStatus.SPEAKING) updateStatus(CompanionStatus.IDLE)
            },
            onError = { err ->
                updateStatus(CompanionStatus.ERROR, err)
            },
        )
    }

    val liveClient = remember {
        GeminiLiveClient(
            scope = scope,
            onCaption = { role, text ->
                val msg = ChatMessage(UUID.randomUUID().toString(), role, text)
                messages.add(msg)
                memoryRepo.appendHistory(msg)
            },
            onState = { listening, speaking ->
                isListening = listening
                isSpeaking = speaking
                when {
                    speaking -> updateStatus(CompanionStatus.SPEAKING, "Gemini Live speaking")
                    listening -> updateStatus(CompanionStatus.LISTENING, "Gemini Live listening")
                    else -> updateStatus(CompanionStatus.IDLE)
                }
            },
            onError = { err ->
                updateStatus(CompanionStatus.ERROR, err)
            },
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            voiceCmd.release()
            liveClient.stop()
            mcpServer.stop()
        }
    }

    fun sendUserMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        activeJob?.cancel()
        voiceCmd.stopSpeaking()

        val userMsg = ChatMessage(UUID.randomUUID().toString(), "user", clean)
        messages.add(userMsg)
        memoryRepo.appendHistory(userMsg)
        inputText = ""

        val cfg = LlmConfig(provider = provider, apiKey = apiKey, model = modelName, baseUrl = baseUrl)
        activeJob = scope.launch {
            C2ForegroundService.start(activity, "Thinking: ${clean.take(40)}")
            val reply = agentLoop.runTurn(
                userInput = clean,
                config = cfg,
                onStatus = { st, detail -> updateStatus(st, detail) },
                onConfirmRequired = { req -> pendingConfirm = req },
            )
            val botMsg = ChatMessage(UUID.randomUUID().toString(), "assistant", reply, isError = reply.startsWith("Error:"))
            messages.add(botMsg)
            memoryRepo.appendHistory(botMsg)
            C2ForegroundService.stop(activity)
            if (!botMsg.isError && voiceMode == VoiceMode.VOICE_COMMAND) {
                voiceCmd.speak(reply)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF1A0E2E), C2Colors.VoidBg))),
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text("C2", color = C2Colors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "${status.label} • ${if (accConnected) "Screen Control ON" else "Screen Control OFF"}",
                        color = if (status == CompanionStatus.ERROR) C2Colors.StatusError else C2Colors.TextMuted,
                        fontSize = 12.sp,
                    )
                }
                Row {
                    IconButton(onClick = { showMemory = true }) {
                        Icon(Icons.Default.Memory, contentDescription = "Memory & Skills", tint = C2Colors.AccentViolet)
                    }
                    IconButton(onClick = { showTasks = true }) {
                        Icon(Icons.Default.WorkOutline, contentDescription = "Background Tasks", tint = C2Colors.AccentViolet)
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings", tint = C2Colors.AccentViolet)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // C2 Avatar & Voice Mode Header (Glassmorphism Card)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(C2Colors.GlassSurface)
                    .border(1.dp, C2Colors.GlassBorder, RoundedCornerShape(20.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val poseRes = when (pose) {
                    AvatarPose.IDLE -> R.drawable.c2_idle_pose
                    AvatarPose.THINKING -> R.drawable.c2_thinking_pose
                    AvatarPose.TALKING -> R.drawable.c2_talking_pose
                    AvatarPose.UPSET -> R.drawable.c2_upset_pose
                    AvatarPose.BOUNDARY -> R.drawable.c2_boundary_pose
                }
                Image(
                    painter = painterResource(poseRes),
                    contentDescription = "C2 Avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(68.dp).clip(CircleShape).border(2.dp, C2Colors.PrimaryPurple, CircleShape),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(statusDetail, color = C2Colors.TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        VoiceMode.entries.forEach { mode ->
                            FilterChip(
                                selected = voiceMode == mode,
                                onClick = {
                                    liveClient.stop()
                                    voiceCmd.stopListening()
                                    voiceMode = mode
                                },
                                label = { Text(mode.label, fontSize = 11.sp) },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Chat History
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(messages, key = { it.id }) { msg ->
                    val isUser = msg.role == "user"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
                    ) {
                        Surface(
                            color = if (isUser) C2Colors.PrimaryPurple else C2Colors.GlassSurface,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.border(
                                1.dp,
                                if (msg.isError) C2Colors.StatusError else C2Colors.GlassBorder,
                                RoundedCornerShape(16.dp),
                            ),
                        ) {
                            Text(
                                text = msg.text,
                                color = C2Colors.TextPrimary,
                                fontSize = 14.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // Input & Voice Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        activeJob?.cancel()
                        if (voiceMode == VoiceMode.GEMINI_LIVE) {
                            if (liveClient.isRunning) {
                                liveClient.stop()
                                C2ForegroundService.stop(activity)
                            } else {
                                C2ForegroundService.start(activity, "Gemini Live active")
                                liveClient.start(
                                    apiKey = apiKey,
                                    systemPrompt = C2Personality.buildSystemPrompt(
                                        memoryRepo.getUserName(),
                                        memoryRepo.buildMemoryPromptBlock(),
                                        skillRepo.buildSkillsPromptBlock(),
                                    ),
                                )
                            }
                        } else {
                            if (isListening) voiceCmd.stopListening() else voiceCmd.startListening()
                        }
                    },
                ) {
                    Icon(
                        imageVector = if (isListening) Icons.Default.MicOff else Icons.Default.Mic,
                        contentDescription = "Voice",
                        tint = if (isListening) C2Colors.StatusError else C2Colors.AccentViolet,
                    )
                }

                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Ask C2...", color = C2Colors.TextMuted) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )

                if (activeJob?.isActive == true) {
                    IconButton(onClick = {
                        activeJob?.cancel()
                        updateStatus(CompanionStatus.PAUSED, "Cancelled")
                        C2ForegroundService.stop(activity)
                    }) {
                        Icon(Icons.Default.Close, contentDescription = "Cancel", tint = C2Colors.StatusError)
                    }
                } else {
                    IconButton(onClick = { sendUserMessage(inputText) }) {
                        Icon(Icons.Default.Send, contentDescription = "Send", tint = C2Colors.AccentViolet)
                    }
                }
            }
        }
    }

    // Confirmation Dialog for HIGH-risk tools
    pendingConfirm?.let { req ->
        AlertDialog(
            onDismissRequest = {
                req.onDecision(false)
                pendingConfirm = null
            },
            title = { Text("Confirm ${req.toolName}") },
            text = { Text("${req.reason}\n\nArgs: ${req.argsSummary}") },
            confirmButton = {
                Button(onClick = {
                    req.onDecision(true)
                    pendingConfirm = null
                }) { Text("Allow") }
            },
            dismissButton = {
                TextButton(onClick = {
                    req.onDecision(false)
                    pendingConfirm = null
                }) { Text("Deny") }
            },
        )
    }

    // Settings Dialog
    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("C2 Settings") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("Gemini / Provider API Key") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = modelName,
                        onValueChange = { modelName = it },
                        label = { Text("Model (e.g. gemini-2.5-flash)") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = provider,
                        onValueChange = { provider = it },
                        label = { Text("Provider (gemini | openai_compat)") },
                        singleLine = true,
                    )
                    if (provider == "openai_compat") {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = { Text("Base URL") },
                            singleLine = true,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Local MCP Server (127.0.0.1:8765)")
                        Switch(
                            checked = mcpEnabled,
                            onCheckedChange = { on ->
                                mcpEnabled = on
                                if (on) mcpServer.start(scope) else mcpServer.stop()
                            },
                        )
                    }
                    if (mcpEnabled) {
                        Text("Pairing Token: ${mcpServer.pairingToken}", fontSize = 11.sp, color = C2Colors.TextMuted)
                    }
                    OutlinedButton(onClick = {
                        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }) {
                        Text(if (accConnected) "Accessibility: Enabled" else "Enable Screen Control")
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = C2Colors.PrimaryPurple),
                    onClick = {
                        store.putString("c2_api_key", apiKey.trim())
                        store.putString("c2_model", modelName.trim())
                        store.putString("c2_provider", provider.trim())
                        store.putString("c2_base_url", baseUrl.trim())
                        showSettings = false
                    },
                ) { Text("Save") }
            },
        )
    }

    // Memory & Skills Dialog
    if (showMemory) {
        var newMemKey by remember { mutableStateOf("") }
        var newMemVal by remember { mutableStateOf("") }
        val mems = remember(showMemory) { memoryRepo.getMemories() }
        val skills = remember(showMemory) { skillRepo.getSkills() }
        AlertDialog(
            onDismissRequest = { showMemory = false },
            title = { Text("Memory & Skills (${mems.size} / ${skills.size})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    mems.take(5).forEach { m ->
                        Text("• ${m.key}: ${m.value}", fontSize = 12.sp)
                    }
                    OutlinedTextField(value = newMemKey, onValueChange = { newMemKey = it }, label = { Text("Key") }, singleLine = true)
                    OutlinedTextField(value = newMemVal, onValueChange = { newMemVal = it }, label = { Text("Value") }, singleLine = true)
                    Button(onClick = {
                        if (newMemKey.isNotBlank() && newMemVal.isNotBlank()) {
                            memoryRepo.upsertMemory("long_term", newMemKey, newMemVal)
                            newMemKey = ""
                            newMemVal = ""
                            showMemory = false
                        }
                    }) { Text("Save Memory") }
                }
            },
            confirmButton = { TextButton(onClick = { showMemory = false }) { Text("Close") } },
        )
    }

    // Background Tasks Dialog
    if (showTasks) {
        var bgGoal by remember { mutableStateOf("") }
        val tasks = remember(showTasks) { taskStore.getTasks() }
        AlertDialog(
            onDismissRequest = { showTasks = false },
            title = { Text("Background Tasks (${tasks.size})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    tasks.take(5).forEach { t ->
                        Text("• [${t.status}] ${t.goal.take(40)} (${t.progressPercent}%)", fontSize = 12.sp)
                    }
                    OutlinedTextField(value = bgGoal, onValueChange = { bgGoal = it }, label = { Text("Queue Background Goal") }, singleLine = true)
                    Button(onClick = {
                        if (bgGoal.isNotBlank()) {
                            val t = taskStore.createTask(bgGoal)
                            C2BackgroundWorker.enqueue(activity.applicationContext, t.id, t.goal)
                            bgGoal = ""
                            showTasks = false
                        }
                    }) { Text("Queue with WorkManager") }
                }
            },
            confirmButton = { TextButton(onClick = { showTasks = false }) { Text("Close") } },
        )
    }
}
