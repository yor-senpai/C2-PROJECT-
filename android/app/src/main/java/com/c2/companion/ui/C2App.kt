package com.c2.companion.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.c2.companion.R
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.agent.C2AgentLoop
import com.c2.companion.agent.C2Personality
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.agent.LlmClient
import com.c2.companion.agent.ReplySanitizer
import com.c2.companion.avatar.C2AvatarInteraction
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.AssistantRunState
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2AvatarState
import com.c2.companion.model.C2ChatMessage
import com.c2.companion.model.C2PendingConfirmation
import com.c2.companion.model.GeminiLiveState
import com.c2.companion.model.GeminiTtsState
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.VoiceEngineKind
import com.c2.companion.model.VoiceMode
import com.c2.companion.logging.C2Logger
import com.c2.companion.model.WakeWordState
import com.c2.companion.overlay.C2OverlayService
import com.c2.companion.perf.DevicePerformanceProfile
import com.c2.companion.services.C2ForegroundService
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tasks.C2TaskStore
import com.c2.companion.tools.C2ToolRegistry
import com.c2.companion.ui.theme.C2Colors
import com.c2.companion.voice.C2AudioCoordinator
import com.c2.companion.voice.C2VoiceCommandEngine
import com.c2.companion.voice.C2WakeWordModelManager
import com.c2.companion.voice.LiveAudioInputStatus
import com.c2.companion.voice.LiveAudioOutputStatus
import com.c2.companion.voice.LiveDiagnosticTracker
import com.c2.companion.voice.LiveMicStatus
import com.c2.companion.voice.LiveSessionStatus
import com.c2.companion.voice.LiveWebSocketStatus
import com.c2.companion.voice.GeminiLiveClient
import com.c2.companion.voice.GeminiTtsEngine
import com.c2.companion.voice.MicOwner
import com.c2.companion.voice.TtsPlaybackError
import com.c2.companion.voice.TtsPlaybackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID

@Composable
fun C2App(
    store: C2EncryptedStore,
    pendingWakeCommand: String?,
    onConsumeWakeCommand: () -> Unit,
    onRequestRuntimePermissions: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val memoryRepo = remember { C2MemoryRepository(store) }
    val skillRepo = remember { C2SkillRepository(store) }
    val taskStore = remember { C2TaskStore(store) }
    val llmClientDelegate = remember { lazy(LazyThreadSafetyMode.NONE) { LlmClient() } }
    val toolRegistryDelegate = remember { lazy(LazyThreadSafetyMode.NONE) { C2ToolRegistry(context.applicationContext, store, memoryRepo) } }
    val agentLoopDelegate = remember { lazy(LazyThreadSafetyMode.NONE) { C2AgentLoop(store, memoryRepo, skillRepo, toolRegistryDelegate.value, llmClientDelegate.value) } }

    var settingsRevision by remember { mutableIntStateOf(0) }
    val perfSnapshot = remember(settingsRevision) { DevicePerformanceProfile.detect(context, store.getPerfMode()) }
    val perfTier = perfSnapshot.effectiveTier
    val pageSize = remember(perfTier) { DevicePerformanceProfile.initialHistoryPageSize(perfTier) }

    var loadedCount by remember { mutableIntStateOf(0) }
    var hasMoreHistory by remember { mutableStateOf(false) }

    val messages = remember {
        mutableStateListOf<C2ChatMessage>().apply {
            val (page, more) = memoryRepo.getHistoryPage(offsetFromEnd = 0, limit = pageSize)
            hasMoreHistory = more
            loadedCount = page.size
            if (page.isEmpty()) {
                add(
                    C2ChatMessage(
                        id = "welcome",
                        role = "assistant",
                        content = "Hi ${store.getUserTitle()}! I'm C2, ready to assist you with chat, Gemini Voice, or screen tasks.",
                    ),
                )
            } else {
                page.forEach {
                    val cleaned = if (it.role == "assistant") ReplySanitizer.stripLegacyQuotaPrefix(it.content) else it.content
                    add(C2ChatMessage(id = it.id, role = it.role, content = cleaned, timestampMs = it.timestampMs))
                }
            }
        }
    }
    var avatarReady by remember { mutableStateOf(false) }

    var inputText by remember { mutableStateOf("") }
    var attachedImageBase64 by remember { mutableStateOf<String?>(null) }
    var avatarState by remember { mutableStateOf(C2AvatarState.IDLE) }
    var caption by remember { mutableStateOf("Ready to assist you.") }
    var isThinking by remember { mutableStateOf(false) }
    var thinkingElapsedSec by remember { mutableIntStateOf(0) }
    var isListeningCmd by remember { mutableStateOf(false) }
    var voiceMode by remember { mutableStateOf(store.getVoiceMode()) }
    var ttsState by remember { mutableStateOf(TtsPlaybackState.IDLE) }
    var ttsError by remember { mutableStateOf<TtsPlaybackError?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    var showSettings by remember { mutableStateOf(false) }
    var showMemorySkills by remember { mutableStateOf(false) }
    var showTasks by remember { mutableStateOf(false) }

    var pendingConfirm by remember { mutableStateOf<C2PendingConfirmation?>(null) }
    var confirmDeferred by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var lastBoundaryTapMs by remember { mutableLongStateOf(0L) }

    val runtimeState by C2RuntimeStateManager.state.collectAsState()
    val liveDiag by LiveDiagnosticTracker.snapshot.collectAsState()
    val apiDiag by llmClientDelegate.value.diagnosticState.collectAsState()
    val isLiveConnected = runtimeState.geminiLiveState == GeminiLiveState.CONNECTED
    val isLiveSessionOpen = runtimeState.geminiLiveState == GeminiLiveState.CONNECTING ||
        runtimeState.geminiLiveState == GeminiLiveState.CONNECTED ||
        runtimeState.geminiLiveState == GeminiLiveState.RECONNECTING
    var liveMuted by remember { mutableStateOf(false) }
    var prevLiveSessionOpen by remember { mutableStateOf(false) }

    val videoMode = remember(settingsRevision) { store.getAvatarVideoEnabled() }
    val touchBounds = remember(settingsRevision) { store.getTouchBoundariesEnabled() }
    val mcpEnabled = remember(settingsRevision) { store.getMcpEnabled() }
    val selectedVoice = remember(settingsRevision) { store.getLiveVoice() }
    val chatModelName = remember(settingsRevision) { store.getModel() }
    val ttsModelName = remember(settingsRevision) { store.getTtsModel() }

    val logoBitmap = remember {
        runCatching { BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher_round) }.getOrNull()
    }

    val liveClient = remember {
        GeminiLiveClient(
            context = context.applicationContext,
            llmClient = llmClientDelegate.value,
            onState = { st -> avatarState = st },
            onTranscript = { role, text ->
                if (text.isNotBlank()) {
                    messages += C2ChatMessage(UUID.randomUUID().toString(), role, text)
                    memoryRepo.appendHistory(role, text)
                }
            },
            onCaption = { cap -> caption = cap },
            onError = { err ->
                avatarState = C2AvatarState.UPSET
                caption = err
                messages += C2ChatMessage(UUID.randomUUID().toString(), "system", err, isError = true)
            },
        )
    }

    var voiceEngineRef: C2VoiceCommandEngine? = remember { null }

    val geminiTtsEngine = remember {
        GeminiTtsEngine(
            context = context.applicationContext,
            onStateChanged = { st ->
                ttsState = st
                if (st == TtsPlaybackState.PLAYING) {
                    avatarState = C2AvatarState.TALKING
                    caption = "Speaking via Gemini Voice ($selectedVoice)..."
                } else if (st == TtsPlaybackState.IDLE && !isThinking && !isLiveSessionOpen && !isListeningCmd) {
                    avatarState = C2AvatarState.IDLE
                }
            },
            onError = { err ->
                ttsState = TtsPlaybackState.IDLE
                if (store.getAllowAndroidTtsFallback()) {
                    ttsError = err.copy(
                        message = "${err.message} (Switched to explicit Android TTS fallback.)",
                    )
                    voiceEngineRef?.speakAndroidFallback(err.sourceText)
                } else {
                    ttsError = err
                    caption = "Gemini Voice error (${err.category})"
                }
            },
        )
    }

    fun speakWithGeminiTts(text: String) {
        if (text.isBlank() || isLiveSessionOpen) return
        ttsError = null
        voiceEngineRef?.stopSpeaking()
        C2AgentEventBus.updateVoiceMeta(VoiceEngineKind.GEMINI_TTS, store.getLiveVoice())
        geminiTtsEngine.speak(
            text = text,
            apiKey = store.getPrimaryApiKey(),
            ttsModel = store.getTtsModel(),
            voiceName = store.getLiveVoice(),
            speed = store.getTtsSpeed(),
            languageCode = store.getPreferredLanguage(),
        )
    }

    val sendTurnRef = remember { mutableStateOf<(String, String?) -> Unit>({ _, _ -> }) }

    val voiceEngine = remember {
        C2VoiceCommandEngine(
            context = context.applicationContext,
            onRecognizedText = { recognized ->
                val clean = recognized.trim()
                if (clean.lowercase() in setOf("go to sleep", "c2 go to sleep", "hey c2 go to sleep")) {
                    liveClient.stop()
                    geminiTtsEngine.stop()
                    store.setWakeWordEnabled(false)
                    C2ForegroundService.stop(context)
                    avatarState = C2AvatarState.IDLE
                    caption = "Asleep · Voice & background service stopped."
                    C2AgentEventBus.publishStatus(C2AssistantStatus.READY, "Asleep cleanly.", isListening = false, isSpeaking = false, isBusy = false)
                    messages += C2ChatMessage(UUID.randomUUID().toString(), "assistant", "Going to sleep cleanly. Tap Mic anytime to wake me up.")
                } else {
                    sendTurnRef.value(clean, null)
                }
            },
            onListeningChanged = { listening ->
                isListeningCmd = listening
                if (listening) {
                    geminiTtsEngine.stop()
                    avatarState = C2AvatarState.THINKING
                    caption = "Listening for voice command..."
                } else if (!isThinking && ttsState != TtsPlaybackState.PLAYING && !isLiveSessionOpen) {
                    avatarState = C2AvatarState.IDLE
                }
            },
            onSpeakingChanged = { speaking ->
                if (!isLiveSessionOpen && ttsState == TtsPlaybackState.IDLE) {
                    avatarState = if (speaking) C2AvatarState.TALKING else if (isThinking) C2AvatarState.THINKING else C2AvatarState.IDLE
                }
            },
            onError = { err ->
                isListeningCmd = false
                caption = err
                avatarState = C2AvatarState.IDLE
                C2AgentEventBus.publishStatus(C2AssistantStatus.READY, err, isListening = false)
            },
        ).also {
            it.configure(
                store.getPreferredLanguage(),
                store.getTtsSpeed(),
                store.getSoundEffectsEnabled(),
            )
            voiceEngineRef = it
        }
    }

    fun sendTurn(rawPrompt: String, imageB64: String? = null) {
        val text = rawPrompt.trim()
        if (text.isEmpty() && imageB64 == null) return

        // If user is currently in a real connected Gemini Live stream and sends text without image,
        // route directly over the Live WebSocket instead of mixing pipelines
        if (voiceMode == VoiceMode.GEMINI_LIVE && liveClient.isConnected() && imageB64 == null) {
            val userMsg = C2ChatMessage(UUID.randomUUID().toString(), "user", text)
            messages += userMsg
            memoryRepo.appendHistory("user", text, userMsg.id)
            inputText = ""
            liveClient.sendUserText(text)
            return
        }

        activeJob?.cancel()
        geminiTtsEngine.stop()
        voiceEngine.stopSpeaking()
        ttsError = null
        if (isListeningCmd) voiceEngine.stopListening()

        if (store.getOverlayEnabled() && Settings.canDrawOverlays(context)) {
            C2OverlayService.show(context)
        }

        val displayPrompt = if (imageB64 != null && text.isEmpty()) "Analyze this attached image." else text
        val abuse = C2AvatarInteraction.analyzeMessage(displayPrompt)

        val userMsg = C2ChatMessage(
            id = UUID.randomUUID().toString(),
            role = "user",
            content = displayPrompt,
            imagePreviewBase64 = imageB64,
        )
        messages += userMsg
        memoryRepo.appendHistory("user", displayPrompt, userMsg.id)
        inputText = ""
        attachedImageBase64 = null

        val priorHistory = messages.dropLast(1).takeLast(8).map {
            it.role to if (it.role == "assistant") ReplySanitizer.stripLegacyQuotaPrefix(it.content) else it.content
        }
        isThinking = true
        thinkingElapsedSec = 0
        avatarState = if (abuse.isAbusive) C2AvatarState.UPSET else C2AvatarState.THINKING
        caption = if (abuse.isAbusive) (abuse.reactionMessage ?: "Please be kind...") else "Thinking..."

        activeJob = scope.launch {
            try {
                val res = agentLoopDelegate.value.runTurn(
                    userPrompt = displayPrompt,
                    recentHistory = priorHistory,
                    inlineImageBase64 = imageB64,
                    onStep = { step ->
                        caption = step.detail
                    },
                    requestConfirmation = { req ->
                        val def = CompletableDeferred<Boolean>()
                        confirmDeferred = def
                        pendingConfirm = req
                        def.await()
                    },
                )

                // Never inject internal model-routing / quota notices into chat bubbles or memory history!
                val cleanReply = ReplySanitizer.stripLegacyQuotaPrefix(res.reply)
                messages += C2ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = "assistant",
                    content = cleanReply,
                    isError = res.isError,
                    errorHint = res.errorCategory,
                    sourcePrompt = if (res.isError) displayPrompt else null,
                )
                memoryRepo.appendHistory("assistant", cleanReply)

                caption = when {
                    res.savedMemories.isNotEmpty() -> "Remembered: ${res.savedMemories.joinToString { it.first }}"
                    res.isError -> "${res.errorCategory ?: "Error"} — tap Retry"
                    else -> "Your task is complete."
                }

                avatarState = when {
                    res.isError -> C2AvatarState.UPSET
                    abuse.isAbusive -> C2AvatarState.UPSET
                    else -> C2AvatarState.IDLE
                }

                if (!res.isError && !isLiveSessionOpen && voiceMode == VoiceMode.TEXT_CHAT_TTS) {
                    speakWithGeminiTts(cleanReply)
                }
            } catch (_: CancellationException) {
                avatarState = C2AvatarState.IDLE
                caption = "Cancelled · Ready"
                C2AgentEventBus.publishStatus(C2AssistantStatus.READY, "Request cancelled.", isBusy = false)
                messages += C2ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = "assistant",
                    content = "Request cancelled cleanly.",
                    isCancelled = true,
                    sourcePrompt = displayPrompt,
                )
            } finally {
                isThinking = false
                confirmDeferred = null
                pendingConfirm = null
                activeJob = null
            }
        }
    }
    sendTurnRef.value = { prompt, img -> sendTurn(prompt, img) }

    fun syncBackgroundServices() {
        val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
        } else if (C2AudioCoordinator.currentMicOwner() == com.c2.companion.voice.MicOwner.NONE) {
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
        }

        val wakeWanted = store.getWakeWordEnabled()
        if (wakeWanted && !micGranted) {
            C2RuntimeStateManager.updateWakeWord(WakeWordState.PERMISSION_REQUIRED, "Microphone permission required")
        } else if (!wakeWanted) {
            C2RuntimeStateManager.updateWakeWord(WakeWordState.DISABLED, "Disabled")
        }

        val wakeActiveWanted = wakeWanted && micGranted
        val bg = store.getBackgroundServiceEnabled()
        val mcp = store.getMcpEnabled()
        if (wakeActiveWanted || bg || mcp) {
            C2ForegroundService.start(
                context = context,
                status = buildString {
                    append("C2 Active")
                    if (wakeActiveWanted) append(" · Wake Word ('Hey C2')")
                    if (mcp) append(" · MCP")
                },
                withMic = wakeActiveWanted,
                startMcp = mcp,
                wakeWord = wakeActiveWanted,
            )
        } else if (!isLiveSessionOpen) {
            C2ForegroundService.stop(context)
        }
        if (store.getOverlayEnabled() && Settings.canDrawOverlays(context)) {
            C2OverlayService.show(context)
        }
    }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val maxDim = DevicePerformanceProfile.galleryMaxDimPx(perfTier)
                val b64 = withContext(Dispatchers.IO) { encodeScaledJpegBase64(context, uri, maxDimPx = maxDim) }
                if (b64 != null) {
                    attachedImageBase64 = b64
                    caption = "Photo attached (downscaled for 2 GB RAM)."
                } else {
                    caption = "Could not load selected image."
                }
            }
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
            syncBackgroundServices()
            caption = "Microphone permission granted."
        } else {
            caption = "Microphone permission denied. Enable in Permissions."
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
            if (store.getWakeWordEnabled()) {
                C2RuntimeStateManager.updateWakeWord(WakeWordState.PERMISSION_REQUIRED, "Microphone permission denied")
            }
            C2AgentEventBus.publishStatus(C2AssistantStatus.NEEDS_PERMISSION, "Microphone permission denied.")
        }
    }

    fun ensureMicPermissionOrPrompt(): Boolean {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!ok) {
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        return ok
    }

    fun toggleLiveVoice(forceStart: Boolean = false) {
        if (isLiveSessionOpen && !forceStart) {
            liveMuted = false
            liveClient.stop()
            C2ForegroundService.syncLiveCallNotification(context, active = false, muted = false)
            syncBackgroundServices()
            caption = "Gemini Live ended."
            return
        }
        if (isLiveSessionOpen && forceStart) return
        if (!ensureMicPermissionOrPrompt()) return
        liveMuted = false
        val key = store.getPrimaryApiKey()
        if (key.isBlank()) {
            showSettings = true
            caption = "Add your Primary Gemini API key in Settings first."
            return
        }

        voiceMode = VoiceMode.GEMINI_LIVE
        store.setVoiceMode(VoiceMode.GEMINI_LIVE)
        C2RuntimeStateManager.setVoiceMode(VoiceMode.GEMINI_LIVE)

        // Strictly isolate Pipeline A (Gemini TTS / STT) vs Pipeline B (Gemini Live)
        geminiTtsEngine.stop()
        voiceEngine.stopListening()
        voiceEngine.stopSpeaking()
        ttsError = null

        val sys = C2Personality.buildSystemPrompt(
            memoriesBlock = memoryRepo.buildMemoriesPromptBlock(),
            skillsBlock = skillRepo.buildSkillsPromptBlock(),
            toolsBlock = toolRegistryDelegate.value.promptDescriptionBlock(),
            userTitle = store.getUserTitle(),
            preferredLanguage = store.getPreferredLanguage(),
            inLiveAudioSession = true,
        )
        C2ForegroundService.start(
            context = context,
            status = "Gemini Live audio session",
            withMic = true,
            startMcp = mcpEnabled,
            wakeWord = store.getWakeWordEnabled(),
            liveActive = true,
            liveMuted = false,
        )
        liveClient.start(
            apiKey = key,
            systemInstruction = sys,
            model = store.getLiveModel(),
            voiceName = store.getLiveVoice(),
        )
    }

    LaunchedEffect(Unit) {
        delay(100L)
        avatarReady = true
        C2WakeWordModelManager.refreshStatus(context)
        C2RuntimeStateManager.setVoiceMode(voiceMode)
        C2RuntimeStateManager.setActiveChatModel(store.getModel())
        C2AgentEventBus.updateVoiceMeta(
            if (voiceMode == VoiceMode.GEMINI_LIVE) VoiceEngineKind.GEMINI_LIVE else VoiceEngineKind.GEMINI_TTS,
            store.getLiveVoice(),
        )
        C2AgentEventBus.onTogglePauseFromOverlay = {
            when (geminiTtsEngine.state()) {
                TtsPlaybackState.PLAYING -> geminiTtsEngine.pause()
                TtsPlaybackState.PAUSED -> geminiTtsEngine.resume()
                else -> Unit
            }
        }
        C2ForegroundService.onToggleLiveMuteRequested = {
            val nowMuted = liveClient.toggleMute()
            liveMuted = nowMuted
            caption = if (nowMuted) "Gemini Live mic muted." else "Gemini Live listening..."
            nowMuted
        }
        C2ForegroundService.onEndLiveRequested = {
            liveMuted = false
            liveClient.stop()
            syncBackgroundServices()
            caption = "Gemini Live ended."
        }
        C2ForegroundService.onWakePhraseTriggered = { trailing ->
            if (voiceMode == VoiceMode.GEMINI_LIVE && trailing.isNullOrBlank()) {
                toggleLiveVoice(forceStart = true)
            } else if (!trailing.isNullOrBlank()) {
                if (voiceMode == VoiceMode.GEMINI_LIVE && liveClient.isConnected()) {
                    liveClient.sendUserText(trailing)
                } else {
                    sendTurnRef.value(trailing, null)
                }
            } else if (ensureMicPermissionOrPrompt()) {
                voiceEngine.startListening()
            }
        }
        syncBackgroundServices()
    }

    LaunchedEffect(isLiveSessionOpen) {
        if (isLiveSessionOpen != prevLiveSessionOpen) {
            prevLiveSessionOpen = isLiveSessionOpen
            if (!isLiveSessionOpen) {
                liveMuted = false
            }
            C2ForegroundService.syncLiveCallNotification(
                context = context,
                active = isLiveSessionOpen,
                muted = liveMuted,
            )
        }
    }

    LaunchedEffect(pendingWakeCommand) {
        if (pendingWakeCommand != null) {
            if (pendingWakeCommand.isNotBlank()) {
                sendTurn(pendingWakeCommand, null)
            } else if (voiceMode == VoiceMode.GEMINI_LIVE) {
                toggleLiveVoice(forceStart = true)
            } else if (ensureMicPermissionOrPrompt()) {
                voiceEngine.startListening()
            }
            onConsumeWakeCommand()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                settingsRevision++
                syncBackgroundServices()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(isThinking) {
        if (!isThinking) return@LaunchedEffect
        while (isThinking) {
            delay(1000L)
            thinkingElapsedSec++
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeJob?.cancel()
            liveClient.stop()
            geminiTtsEngine.release()
            voiceEngine.release()
            C2ForegroundService.onWakePhraseTriggered = null
            C2ForegroundService.onToggleLiveMuteRequested = null
            C2ForegroundService.onEndLiveRequested = null
            C2AgentEventBus.onTogglePauseFromOverlay = null
        }
    }

    // Full-screen solid dark purple Settings (never renders behind avatar!)
    if (showSettings) {
        C2SettingsScreen(
            store = store,
            llmClient = llmClientDelegate.value,
            ttsEngine = geminiTtsEngine,
            memoryRepo = memoryRepo,
            skillRepo = skillRepo,
            onBack = { showSettings = false },
            onSaved = {
                settingsRevision++
                voiceMode = store.getVoiceMode()
                C2RuntimeStateManager.setVoiceMode(voiceMode)
                C2RuntimeStateManager.setActiveChatModel(store.getModel())
                voiceEngine.configure(
                    store.getPreferredLanguage(),
                    store.getTtsSpeed(),
                    store.getSoundEffectsEnabled(),
                )
                C2AgentEventBus.updateVoiceMeta(
                    if (isLiveConnected || voiceMode == VoiceMode.GEMINI_LIVE) VoiceEngineKind.GEMINI_LIVE else VoiceEngineKind.GEMINI_TTS,
                    store.getLiveVoice(),
                )
                syncBackgroundServices()
                caption = "Settings saved."
            },
            onOpenMemories = { showMemorySkills = true },
            onOpenTasks = { showTasks = true },
            onRequestMicAndNotif = onRequestRuntimePermissions,
        )
    } else {
        // Redesigned Main C2 UI
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFF0E071B), Color(0xFF190D30), Color(0xFF0D0717)),
                    ),
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                // HEADER: Logo/Name, Active Model, System Status, Quick Actions, Settings
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = C2Colors.GlassSurface,
                    border = BorderStroke(1.dp, C2Colors.GlassBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (logoBitmap != null) {
                            Image(
                                bitmap = logoBitmap.asImageBitmap(),
                                contentDescription = "C2 Logo",
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "C2",
                                    color = C2Colors.TextPrimary,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                )
                                val statusBadge = when {
                                    isLiveConnected -> "LIVE CONNECTED"
                                    runtimeState.geminiLiveState == GeminiLiveState.CONNECTING -> "LIVE CONNECTING"
                                    runtimeState.geminiLiveState == GeminiLiveState.RECONNECTING -> "LIVE RETRY"
                                    runtimeState.geminiLiveState == GeminiLiveState.ERROR -> "LIVE ERROR"
                                    store.getPrimaryApiKey().isBlank() -> "NO KEY"
                                    apiDiag?.connected == true -> "CONNECTED"
                                    apiDiag?.connected == false -> apiDiag?.statusLabel ?: "ERROR"
                                    else -> "READY"
                                }
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF130926),
                                    border = BorderStroke(
                                        1.dp,
                                        when {
                                            isLiveConnected || apiDiag?.connected == true -> C2Colors.StatusSuccess
                                            runtimeState.geminiLiveState == GeminiLiveState.ERROR -> C2Colors.StatusError
                                            runtimeState.geminiLiveState == GeminiLiveState.CONNECTING || apiDiag?.connected == false || store.getPrimaryApiKey().isBlank() -> C2Colors.StatusWarning
                                            else -> C2Colors.GlassBorder
                                        },
                                    ),
                                ) {
                                    Text(
                                        text = statusBadge,
                                        color = C2Colors.TextPrimary,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            Text(
                                text = if (isLiveConnected) {
                                    "Live: ${runtimeState.geminiLiveModel.removePrefix("models/")}"
                                } else {
                                    "${runtimeState.activeChatModel} · $ttsModelName"
                                },
                                color = C2Colors.AccentViolet,
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (Settings.canDrawOverlays(context)) {
                            IconButton(
                                onClick = {
                                    val next = !C2OverlayService.isShowing.get()
                                    store.setOverlayEnabled(next)
                                    if (next) C2OverlayService.show(context) else C2OverlayService.hide(context)
                                    settingsRevision++
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(Icons.Default.Layers, "Toggle Floating Board", tint = C2Colors.AccentViolet, modifier = Modifier.size(19.dp))
                            }
                        }
                        IconButton(onClick = { showMemorySkills = true }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Memory, "Memories & Skills", tint = C2Colors.AccentViolet, modifier = Modifier.size(19.dp))
                        }
                        IconButton(onClick = { showTasks = true }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Schedule, "Background Tasks", tint = C2Colors.AccentViolet, modifier = Modifier.size(19.dp))
                        }
                        IconButton(onClick = { showSettings = true }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Settings, "Settings", tint = C2Colors.TextPrimary, modifier = Modifier.size(20.dp))
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // ASSISTANT CARD: Framed Avatar, Status, Activity, Audio Controls
                val displayedStatus = if (isThinking) {
                    "${runtimeState.assistantHeadline} (${thinkingElapsedSec}s)"
                } else {
                    runtimeState.assistantHeadline
                }
                C2AvatarCard(
                    avatarState = avatarState,
                    statusTitle = displayedStatus,
                    caption = caption,
                    voiceEngineLabel = if (isLiveSessionOpen) VoiceEngineKind.GEMINI_LIVE.displayName else runtimeState.activeVoiceEngine.displayName,
                    selectedVoiceName = selectedVoice,
                    ttsPlaybackState = ttsState,
                    canReplayAudio = geminiTtsEngine.hasReplayableAudio(),
                    audioLevel = runtimeState.audioLevel,
                    avatarReady = avatarReady,
                    perfTier = perfTier,
                    videoModeEnabled = videoMode,
                    touchBoundariesEnabled = touchBounds,
                    onBoundaryTouched = { zone ->
                        val now = System.currentTimeMillis()
                        if (now - lastBoundaryTapMs > 2500L) {
                            lastBoundaryTapMs = now
                            avatarState = C2AvatarState.BOUNDARY
                            val warn = "Personal boundary respected (${zone.label}). Please ask before tapping there, ${store.getUserTitle()}."
                            caption = warn
                            speakWithGeminiTts(warn)
                            scope.launch {
                                delay(4000L)
                                if (!isThinking && ttsState != TtsPlaybackState.PLAYING) avatarState = C2AvatarState.IDLE
                            }
                        }
                    },
                    onPauseTts = { geminiTtsEngine.pause() },
                    onResumeTts = { geminiTtsEngine.resume() },
                    onStopTts = {
                        geminiTtsEngine.stop()
                        voiceEngine.stopSpeaking()
                        if (isLiveSessionOpen) liveClient.interruptPlayback()
                    },
                    onReplayTts = {
                        geminiTtsEngine.replay(
                            apiKey = store.getPrimaryApiKey(),
                            ttsModel = store.getTtsModel(),
                            voiceName = store.getLiveVoice(),
                            speed = store.getTtsSpeed(),
                            languageCode = store.getPreferredLanguage(),
                        )
                    },
                )

                // UNIFIED SUBSYSTEM STATUS + INDEPENDENT VOICE MODE SELECTOR (Mode A vs Mode B)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusChipPill(
                            label = "Assistant",
                            value = runtimeState.assistantState.label,
                            highlightColor = when (runtimeState.assistantState) {
                                AssistantRunState.READY -> C2Colors.StatusSuccess
                                AssistantRunState.BUSY -> C2Colors.AccentViolet
                                AssistantRunState.ERROR -> C2Colors.StatusError
                            },
                        )
                        StatusChipPill(
                            label = "Wake",
                            value = runtimeState.wakeWordState.label,
                            highlightColor = when (runtimeState.wakeWordState) {
                                WakeWordState.ACTIVE, WakeWordState.TRIGGERED -> C2Colors.StatusSuccess
                                WakeWordState.PAUSED, WakeWordState.INITIALISING -> C2Colors.StatusWarning
                                WakeWordState.PERMISSION_REQUIRED, WakeWordState.ERROR -> C2Colors.StatusError
                                WakeWordState.DISABLED -> C2Colors.GlassBorder
                            },
                        )
                        StatusChipPill(
                            label = "Live Session",
                            value = liveDiag.sessionStatus.label,
                            highlightColor = when (liveDiag.sessionStatus) {
                                LiveSessionStatus.READY -> C2Colors.StatusSuccess
                                LiveSessionStatus.INITIALIZING -> C2Colors.StatusWarning
                                LiveSessionStatus.ERROR -> C2Colors.StatusError
                                LiveSessionStatus.IDLE -> C2Colors.GlassBorder
                            },
                        )
                        StatusChipPill(
                            label = "WS",
                            value = liveDiag.wsStatus.label,
                            highlightColor = when (liveDiag.wsStatus) {
                                LiveWebSocketStatus.CONNECTED -> C2Colors.StatusSuccess
                                LiveWebSocketStatus.CONNECTING -> C2Colors.StatusWarning
                                LiveWebSocketStatus.DISCONNECTED -> C2Colors.GlassBorder
                            },
                        )
                        StatusChipPill(
                            label = "Mic",
                            value = if (voiceMode == VoiceMode.GEMINI_LIVE || isLiveSessionOpen) {
                                liveDiag.micStatus.label
                            } else {
                                runtimeState.micState.label
                            },
                            highlightColor = if (voiceMode == VoiceMode.GEMINI_LIVE || isLiveSessionOpen) {
                                when (liveDiag.micStatus) {
                                    LiveMicStatus.CAPTURING -> C2Colors.StatusSuccess
                                    LiveMicStatus.MUTED -> C2Colors.StatusWarning
                                    LiveMicStatus.ERROR -> C2Colors.StatusError
                                    LiveMicStatus.READY -> C2Colors.GlassBorder
                                }
                            } else {
                                when (runtimeState.micState) {
                                    MicOwnershipState.IN_USE_GEMINI_LIVE, MicOwnershipState.IN_USE_VOICE_COMMAND -> C2Colors.StatusSuccess
                                    MicOwnershipState.IN_USE_WAKE_WORD -> C2Colors.AccentViolet
                                    MicOwnershipState.PERMISSION_REQUIRED -> C2Colors.StatusError
                                    MicOwnershipState.AVAILABLE -> C2Colors.GlassBorder
                                }
                            },
                        )
                        if (voiceMode == VoiceMode.GEMINI_LIVE || isLiveSessionOpen || liveDiag.sessionStatus == LiveSessionStatus.ERROR) {
                            StatusChipPill(
                                label = "Audio In",
                                value = liveDiag.audioInputStatus.label,
                                highlightColor = when (liveDiag.audioInputStatus) {
                                    LiveAudioInputStatus.SENDING -> C2Colors.StatusSuccess
                                    LiveAudioInputStatus.NO_DATA -> C2Colors.StatusWarning
                                    LiveAudioInputStatus.IDLE -> C2Colors.GlassBorder
                                },
                            )
                            StatusChipPill(
                                label = "Audio Out",
                                value = liveDiag.audioOutputStatus.label,
                                highlightColor = when (liveDiag.audioOutputStatus) {
                                    LiveAudioOutputStatus.PLAYING -> C2Colors.StatusSuccess
                                    LiveAudioOutputStatus.RECEIVING -> C2Colors.AccentViolet
                                    LiveAudioOutputStatus.NO_RESPONSE -> C2Colors.StatusWarning
                                    LiveAudioOutputStatus.IDLE -> C2Colors.GlassBorder
                                },
                            )
                        }
                        StatusChipPill(
                            label = "TTS",
                            value = runtimeState.geminiTtsState.label,
                            highlightColor = when (runtimeState.geminiTtsState) {
                                GeminiTtsState.SPEAKING -> C2Colors.StatusSuccess
                                GeminiTtsState.LOADING, GeminiTtsState.PAUSED -> C2Colors.AccentViolet
                                GeminiTtsState.ERROR -> C2Colors.StatusError
                                GeminiTtsState.READY -> C2Colors.GlassBorder
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        VoiceMode.entries.forEach { mode ->
                            val selected = voiceMode == mode
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) C2Colors.PrimaryPurple.copy(alpha = 0.55f) else C2Colors.GlassSurface,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) C2Colors.AccentViolet else C2Colors.GlassBorder,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        if (mode != voiceMode) {
                                            voiceMode = mode
                                            store.setVoiceMode(mode)
                                            C2RuntimeStateManager.setVoiceMode(mode)
                                            if (mode == VoiceMode.TEXT_CHAT_TTS && isLiveSessionOpen) {
                                                liveClient.stop()
                                                syncBackgroundServices()
                                            }
                                            caption = "Voice Mode: ${mode.label}"
                                        }
                                    },
                            ) {
                                Text(
                                    text = mode.label,
                                    color = if (selected) Color.White else C2Colors.TextMuted,
                                    fontSize = 10.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                // Optional System Model Notice Banner (separate from chat messages & never spoken!)
                runtimeState.systemModelNotice?.let { sysNotice ->
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0x33FBBF24),
                        border = BorderStroke(1.dp, C2Colors.StatusWarning),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = sysNotice.message,
                                color = C2Colors.TextPrimary,
                                fontSize = 10.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        val res = llmClientDelegate.value.probeAndRecoverPrimaryModel(
                                            primaryKey = store.getPrimaryApiKey(),
                                            primaryModel = store.getModel(),
                                        )
                                        caption = res.fold(
                                            onSuccess = { it },
                                            onFailure = { "Primary still limited: ${it.message}" },
                                        )
                                    }
                                },
                            ) {
                                Text("Recheck Primary", fontSize = 10.sp, color = C2Colors.AccentViolet)
                            }
                            IconButton(
                                onClick = { C2RuntimeStateManager.clearSystemModelNotice() },
                                modifier = Modifier.size(22.dp),
                            ) {
                                Icon(Icons.Default.Close, "Dismiss status", tint = C2Colors.TextMuted, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }

                // Visible Gemini TTS Error Banner with Retry (never silent Android TTS replacement!)
                ttsError?.let { err ->
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0x44EF4444),
                        border = BorderStroke(1.dp, C2Colors.StatusError),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Gemini Voice (${err.category})", color = C2Colors.StatusError, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text(err.message, color = C2Colors.TextPrimary, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(onClick = { speakWithGeminiTts(err.sourceText) }) {
                                Text("Retry", fontSize = 11.sp, color = C2Colors.AccentViolet)
                            }
                            IconButton(onClick = { ttsError = null }, modifier = Modifier.size(24.dp)) {
                                Icon(Icons.Default.Close, "Dismiss", tint = C2Colors.TextMuted, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }

                // QUICK ACTIONS
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val quickPrompts = listOf(
                        "Read Screen" to "Read the current screen using read_screen and summarize what is visible.",
                        "Device Status" to "Check battery, RAM, and network status using get_device_status.",
                        "Notifications" to "Read recent notifications using read_notifications.",
                        "Open YouTube" to "Launch YouTube.",
                    )
                    quickPrompts.forEach { (chipLabel, prompt) ->
                        AssistChip(
                            onClick = { sendTurn(prompt) },
                            label = { Text(chipLabel, fontSize = 11.sp, color = C2Colors.TextPrimary) },
                            colors = AssistChipDefaults.assistChipColors(containerColor = C2Colors.GlassSurface),
                            border = BorderStroke(1.dp, C2Colors.GlassBorder),
                        )
                    }
                    AssistChip(
                        onClick = { toggleLiveVoice() },
                        label = {
                            Text(
                                text = when (runtimeState.geminiLiveState) {
                                    GeminiLiveState.CONNECTED -> "End Live"
                                    GeminiLiveState.CONNECTING, GeminiLiveState.RECONNECTING -> "Connecting..."
                                    else -> "Gemini Live"
                                },
                                fontSize = 11.sp,
                                color = if (isLiveConnected) C2Colors.StatusSuccess else C2Colors.AccentViolet,
                            )
                        },
                        colors = AssistChipDefaults.assistChipColors(containerColor = C2Colors.GlassSurface),
                        border = BorderStroke(1.dp, if (isLiveConnected) C2Colors.StatusSuccess else C2Colors.GlassBorder),
                    )
                    if (isLiveSessionOpen) {
                        AssistChip(
                            onClick = {
                                val nowMuted = liveClient.toggleMute()
                                liveMuted = nowMuted
                                caption = if (nowMuted) "Gemini Live mic muted." else "Gemini Live listening..."
                                C2ForegroundService.syncLiveCallNotification(
                                    context = context,
                                    active = true,
                                    muted = nowMuted,
                                )
                            },
                            label = {
                                Text(
                                    text = if (liveMuted) "Unmute Mic" else "Mute Mic",
                                    fontSize = 11.sp,
                                    color = if (liveMuted) C2Colors.StatusWarning else C2Colors.AccentViolet,
                                )
                            },
                            colors = AssistChipDefaults.assistChipColors(containerColor = C2Colors.GlassSurface),
                            border = BorderStroke(1.dp, if (liveMuted) C2Colors.StatusWarning else C2Colors.GlassBorder),
                        )
                    }
                }

                // CONVERSATION MESSAGES (Scrollable, clean spacing, never covered by composer)
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (hasMoreHistory) {
                        item(key = "load_older") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                TextButton(
                                    onClick = {
                                        val (older, more) = memoryRepo.getHistoryPage(offsetFromEnd = loadedCount, limit = pageSize)
                                        hasMoreHistory = more
                                        if (older.isNotEmpty()) {
                                            loadedCount += older.size
                                            messages.addAll(
                                                0,
                                                older.map {
                                                    val cleanHist = if (it.role == "assistant") ReplySanitizer.stripLegacyQuotaPrefix(it.content) else it.content
                                                    C2ChatMessage(id = it.id, role = it.role, content = cleanHist, timestampMs = it.timestampMs)
                                                },
                                            )
                                        }
                                    },
                                ) {
                                    Text("Load older messages", color = C2Colors.AccentViolet, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    items(messages, key = { it.id }) { msg ->
                        val isUser = msg.role == "user"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = when {
                                    msg.isError -> Color(0x4AEF4444)
                                    isUser -> C2Colors.PrimaryPurple.copy(alpha = 0.88f)
                                    else -> C2Colors.GlassSurface
                                },
                                border = BorderStroke(
                                    1.dp,
                                    if (msg.isError) C2Colors.StatusError else C2Colors.GlassBorder,
                                ),
                                modifier = Modifier.fillMaxWidth(0.90f),
                            ) {
                                Column(modifier = Modifier.padding(11.dp)) {
                                    msg.errorHint?.let { category ->
                                        Text(
                                            text = category,
                                            color = C2Colors.StatusWarning,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Spacer(Modifier.height(2.dp))
                                    }
                                    if (msg.imagePreviewBase64 != null) {
                                        Text("[Attached Photo]", color = C2Colors.AccentViolet, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        Spacer(Modifier.height(3.dp))
                                    }
                                    Text(
                                        text = msg.content,
                                        color = C2Colors.TextPrimary,
                                        fontSize = 13.5.sp,
                                        lineHeight = 19.sp,
                                    )
                                    if (!isUser && (msg.sourcePrompt != null || (!msg.isError && !msg.isCancelled))) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                            horizontalArrangement = Arrangement.End,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (msg.sourcePrompt != null) {
                                                OutlinedButton(
                                                    onClick = { sendTurn(msg.sourcePrompt) },
                                                ) {
                                                    Icon(Icons.Default.Refresh, "Retry", modifier = Modifier.size(14.dp))
                                                    Spacer(Modifier.width(4.dp))
                                                    Text("Retry", fontSize = 11.sp)
                                                }
                                            } else {
                                                Icon(
                                                    imageVector = Icons.Default.VolumeUp,
                                                    contentDescription = "Speak with Gemini Voice",
                                                    tint = C2Colors.AccentViolet,
                                                    modifier = Modifier
                                                        .size(19.dp)
                                                        .clickable { speakWithGeminiTts(msg.content) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(4.dp)) }
                }

                // Attachment Pill
                if (attachedImageBase64 != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = C2Colors.GlassSurface,
                        modifier = Modifier.padding(vertical = 4.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("1 photo attached", color = C2Colors.AccentViolet, fontSize = 12.sp)
                            Spacer(Modifier.width(8.dp))
                            Icon(
                                Icons.Default.Close,
                                "Remove photo",
                                tint = C2Colors.TextPrimary,
                                modifier = Modifier.size(16.dp).clickable { attachedImageBase64 = null },
                            )
                        }
                    }
                }

                // BOTTOM COMPOSER: Gallery, Gemini Live, Mic, Field, Send/Cancel
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = Color(0xFF180C2E),
                    border = BorderStroke(1.dp, C2Colors.GlassBorder),
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(
                            onClick = { galleryPicker.launch("image/*") },
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(Icons.Default.AddPhotoAlternate, "Attach photo", tint = C2Colors.AccentViolet, modifier = Modifier.size(20.dp))
                        }

                        FilledIconButton(
                            modifier = Modifier.size(38.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = when (runtimeState.geminiLiveState) {
                                    GeminiLiveState.CONNECTED -> C2Colors.StatusSuccess
                                    GeminiLiveState.CONNECTING, GeminiLiveState.RECONNECTING -> C2Colors.StatusWarning
                                    GeminiLiveState.ERROR -> C2Colors.StatusError
                                    GeminiLiveState.DISCONNECTED -> Color(0xFF28164A)
                                },
                            ),
                            onClick = { toggleLiveVoice() },
                        ) {
                            Icon(Icons.Default.GraphicEq, "Gemini Live", tint = Color.White, modifier = Modifier.size(18.dp))
                        }

                        FilledIconButton(
                            modifier = Modifier.size(38.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = when {
                                    voiceMode == VoiceMode.GEMINI_LIVE && isLiveConnected -> C2Colors.StatusSuccess
                                    voiceMode == VoiceMode.GEMINI_LIVE && isLiveSessionOpen -> C2Colors.StatusWarning
                                    isListeningCmd -> C2Colors.StatusWarning
                                    else -> Color(0xFF28164A)
                                },
                            ),
                            onClick = {
                                if (voiceMode == VoiceMode.GEMINI_LIVE) {
                                    toggleLiveVoice()
                                } else if (isListeningCmd) {
                                    voiceEngine.stopListening()
                                } else if (ensureMicPermissionOrPrompt()) {
                                    if (isLiveSessionOpen) {
                                        liveClient.stop()
                                    }
                                    voiceEngine.startListening()
                                }
                            },
                        ) {
                            val micActiveIcon = (voiceMode == VoiceMode.GEMINI_LIVE && isLiveConnected) || isListeningCmd
                            Icon(
                                imageVector = if (micActiveIcon) Icons.Default.MicOff else Icons.Default.Mic,
                                contentDescription = if (voiceMode == VoiceMode.GEMINI_LIVE) "Gemini Live Mic" else "Voice Command",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        OutlinedTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            placeholder = { Text("Message C2...", fontSize = 13.sp, color = C2Colors.TextMuted) },
                            maxLines = 3,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = C2Colors.AccentViolet,
                                unfocusedBorderColor = C2Colors.GlassBorder,
                                focusedTextColor = C2Colors.TextPrimary,
                                unfocusedTextColor = C2Colors.TextPrimary,
                            ),
                        )

                        FilledIconButton(
                            modifier = Modifier.size(40.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (isThinking) C2Colors.StatusError else C2Colors.PrimaryPurple,
                            ),
                            onClick = {
                                if (isThinking) {
                                    activeJob?.cancel()
                                } else {
                                    sendTurn(inputText, attachedImageBase64)
                                }
                            },
                        ) {
                            Icon(
                                imageVector = if (isThinking) Icons.Default.Close else Icons.AutoMirrored.Filled.Send,
                                contentDescription = if (isThinking) "Cancel" else "Send",
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showMemorySkills) {
        C2MemorySkillsDialog(
            store = store,
            memoryRepo = memoryRepo,
            skillRepo = skillRepo,
            onDismiss = { showMemorySkills = false },
            onStatusToast = { caption = it },
        )
    }

    if (showTasks) {
        C2TasksDialog(
            taskStore = taskStore,
            onDismiss = { showTasks = false },
        )
    }

    pendingConfirm?.let { req ->
        C2ConfirmActionDialog(
            pending = req,
            onResolve = { approved ->
                pendingConfirm = null
                confirmDeferred?.complete(approved)
                confirmDeferred = null
            },
        )
    }
}

@Composable
private fun StatusChipPill(
    label: String,
    value: String,
    highlightColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color(0xFF150A2A),
        border = BorderStroke(1.dp, highlightColor.copy(alpha = 0.75f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(highlightColor),
            )
            Text(
                text = "$label: $value",
                color = C2Colors.TextPrimary,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

private fun encodeScaledJpegBase64(context: Context, uri: Uri, maxDimPx: Int): String? {
    return runCatching {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        var sample = 1
        while (boundsOpts.outWidth / sample > maxDimPx || boundsOpts.outHeight / sample > maxDimPx) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 72, out)
        if (!bmp.isRecycled) bmp.recycle()
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()
}
