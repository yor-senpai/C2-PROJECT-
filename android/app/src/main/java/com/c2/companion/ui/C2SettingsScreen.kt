package com.c2.companion.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.verticalScroll
import com.c2.companion.logging.C2LogLevel
import com.c2.companion.logging.C2Logger
import com.c2.companion.voice.C2WakeWordModelManager
import com.c2.companion.voice.LiveAudioInputStatus
import com.c2.companion.voice.LiveAudioOutputStatus
import com.c2.companion.voice.LiveDiagnosticTracker
import com.c2.companion.voice.LiveMicStatus
import com.c2.companion.voice.LiveSessionStatus
import com.c2.companion.voice.LiveWebSocketStatus
import com.c2.companion.voice.WakeWordDownloadPhase
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.agent.LlmClient
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.VoiceMode
import com.c2.companion.model.WakeWordState
import com.c2.companion.overlay.C2OverlayService
import com.c2.companion.perf.DevicePerformanceProfile
import com.c2.companion.permissions.C2PermissionHelper
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.ui.theme.C2Colors
import com.c2.companion.voice.GeminiTtsEngine
import com.c2.companion.voice.TtsPlaybackState
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun C2SettingsScreen(
    store: C2EncryptedStore,
    llmClient: LlmClient,
    ttsEngine: GeminiTtsEngine,
    memoryRepo: C2MemoryRepository,
    skillRepo: C2SkillRepository,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    onOpenMemories: () -> Unit,
    onOpenTasks: () -> Unit,
    onRequestMicAndNotif: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    BackHandler { onBack() }

    // Single Primary Gemini API Key State ONLY
    var primaryKey by remember { mutableStateOf(store.getPrimaryApiKey()) }
    var showPrimaryKey by remember { mutableStateOf(false) }

    var chatModel by remember { mutableStateOf(store.getModel()) }
    var fallbackModel by remember { mutableStateOf(store.getFallbackModel()) }
    var ttsModel by remember { mutableStateOf(store.getTtsModel()) }
    var liveModel by remember { mutableStateOf(store.getLiveModel()) }

    var voiceMode by remember { mutableStateOf(store.getVoiceMode()) }
    var language by remember { mutableStateOf(store.getPreferredLanguage()) }
    var selectedVoice by remember { mutableStateOf(store.getLiveVoice()) }
    var ttsSpeed by remember { mutableFloatStateOf(store.getTtsSpeed()) }
    var soundEffects by remember { mutableStateOf(store.getSoundEffectsEnabled()) }
    var allowAndroidFallback by remember { mutableStateOf(store.getAllowAndroidTtsFallback()) }

    var wakeWordEnabled by remember { mutableStateOf(store.getWakeWordEnabled()) }
    var overlayEnabled by remember { mutableStateOf(store.getOverlayEnabled()) }
    var bgServiceEnabled by remember { mutableStateOf(store.getBackgroundServiceEnabled()) }
    var mcpEnabled by remember { mutableStateOf(store.getMcpEnabled()) }
    var mcpHighRisk by remember { mutableStateOf(store.getAllowHeadlessHighRiskMcp()) }
    var restrictedCsv by remember { mutableStateOf(store.getRestrictedUserPackages().joinToString(", ")) }

    var userTitle by remember { mutableStateOf(store.getUserTitle()) }
    var perfMode by remember { mutableStateOf(store.getPerfMode()) }
    var avatarVideo by remember { mutableStateOf(store.getAvatarVideoEnabled()) }
    var touchBounds by remember { mutableStateOf(store.getTouchBoundariesEnabled()) }

    var verifyStatus by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var voicePreviewError by remember { mutableStateOf<String?>(null) }
    var ttsState by remember { mutableStateOf(ttsEngine.state()) }

    var permHealth by remember { mutableStateOf(C2PermissionHelper.inspect(context, store)) }
    val diagnostic by llmClient.diagnosticState.collectAsState()
    val runtimeState by C2RuntimeStateManager.state.collectAsState()
    val perfSnapshot = remember(perfMode) { DevicePerformanceProfile.detect(context, perfMode) }

    fun refreshPermissions() {
        permHealth = C2PermissionHelper.inspect(context, store)
    }

    // Recheck real Android permissions whenever user returns from System Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun persistSettings() {
        store.setPrimaryApiKey(primaryKey)
        store.setModel(chatModel)
        store.setFallbackModel(fallbackModel)
        store.setTtsModel(ttsModel)
        store.setLiveModel(liveModel)
        store.setVoiceMode(voiceMode)
        C2RuntimeStateManager.setVoiceMode(voiceMode)
        store.setPreferredLanguage(language)
        store.setLiveVoice(selectedVoice)
        store.setTtsSpeed(ttsSpeed)
        store.setSoundEffectsEnabled(soundEffects)
        store.setAllowAndroidTtsFallback(allowAndroidFallback)
        store.setWakeWordEnabled(wakeWordEnabled)
        store.setOverlayEnabled(overlayEnabled)
        store.setBackgroundServiceEnabled(bgServiceEnabled)
        store.setMcpEnabled(mcpEnabled)
        store.setAllowHeadlessHighRiskMcp(mcpHighRisk)
        store.setRestrictedUserPackages(restrictedCsv)
        store.setUserTitle(userTitle)
        store.setPerfMode(perfMode)
        store.setAvatarVideoEnabled(avatarVideo)
        store.setTouchBoundariesEnabled(touchBounds)
        onSaved()
    }

    val voskStatus by C2WakeWordModelManager.status.collectAsState()
    val logEntries by C2Logger.entries.collectAsState()
    val liveDiag by LiveDiagnosticTracker.snapshot.collectAsState()
    var logFilter by remember { mutableStateOf("ALL") }
    var logActionNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        C2WakeWordModelManager.refreshStatus(context)
    }

    val sectionTitles = listOf(
        "1. API & Models",
        "2. Voice Studio",
        "3. Permissions",
        "4. Wake Word",
        "5. Floating UI",
        "6. Background",
        "7. Memory",
        "8. Performance",
        "9. Logs",
    )

    // Solid dark purple full-screen container (no avatar behind Settings!)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF100720))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Settings Header
            Surface(
                color = Color(0xFF1A0D33),
                border = BorderStroke(1.dp, C2Colors.GlassBorder),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = C2Colors.TextPrimary,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "C2 Settings",
                            color = C2Colors.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = if (store.isHardwareEncrypted) "Encrypted Vault (AES-256-GCM)" else (store.storageWarning ?: "Private Vault"),
                            color = if (store.isHardwareEncrypted) C2Colors.StatusSuccess else C2Colors.StatusWarning,
                            fontSize = 11.sp,
                        )
                    }
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = C2Colors.PrimaryPurple),
                        onClick = {
                            persistSettings()
                            onBack()
                        },
                    ) {
                        Icon(Icons.Default.Check, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Save", fontSize = 13.sp)
                    }
                }
            }

            // Quick Section Jump Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF150A2A))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                sectionTitles.forEachIndexed { idx, label ->
                    FilterChip(
                        selected = false,
                        onClick = { scope.launch { listState.animateScrollToItem(idx + 1) } },
                        label = { Text(label, fontSize = 11.sp, color = C2Colors.TextPrimary) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color(0xFF231342),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = false,
                            borderColor = C2Colors.GlassBorder,
                        ),
                    )
                }
            }

            // Organized 8-Section Settings Body
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Spacer(Modifier.height(4.dp)) }

                // SECTION 1: API & MODELS (Single Primary Gemini API Key ONLY)
                item {
                    SettingsSectionCard(
                        title = "1. API & Models",
                        subtitle = "Single Primary Gemini API Key configuration",
                    ) {
                        val connConnected = diagnostic?.connected == true
                        val connLabel = diagnostic?.statusLabel
                            ?: if (primaryKey.isNotBlank()) "Key Configured (Tap Verify)" else "No Key Configured"
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF130926),
                            border = BorderStroke(
                                1.dp,
                                when {
                                    diagnostic?.connected == true -> C2Colors.StatusSuccess
                                    diagnostic?.connected == false -> C2Colors.StatusError
                                    else -> C2Colors.GlassBorder
                                },
                            ),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                                Text(
                                    text = "API Connection Status: $connLabel",
                                    color = if (connConnected) C2Colors.StatusSuccess else C2Colors.AccentViolet,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                diagnostic?.detail?.let { d ->
                                    Spacer(Modifier.height(2.dp))
                                    Text(d, color = C2Colors.TextMuted, fontSize = 11.sp)
                                }
                            }
                        }

                        OutlinedTextField(
                            value = primaryKey,
                            onValueChange = { primaryKey = it },
                            label = { Text("Primary Gemini API Key") },
                            singleLine = true,
                            visualTransformation = if (showPrimaryKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showPrimaryKey = !showPrimaryKey }) {
                                    Icon(
                                        imageVector = if (showPrimaryKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = "Show or hide API key",
                                        tint = C2Colors.AccentViolet,
                                    )
                                }
                            },
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !verifying,
                                colors = ButtonDefaults.buttonColors(containerColor = C2Colors.PrimaryPurple),
                                onClick = {
                                    verifying = true
                                    verifyStatus = "Testing Primary Key with Google AI..."
                                    scope.launch {
                                        val res = llmClient.verifyApiKey(
                                            primaryKey = primaryKey,
                                            chatModel = chatModel,
                                            ttsModel = ttsModel,
                                        )
                                        verifying = false
                                        verifyStatus = res.fold(
                                            onSuccess = {
                                                store.setPrimaryApiKey(primaryKey)
                                                "✓ ${it.summary}"
                                            },
                                            onFailure = { "✗ ${it.message}" },
                                        )
                                    }
                                },
                            ) {
                                Text(if (verifying) "Verifying..." else "Verify Key", fontSize = 12.sp)
                            }

                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")),
                                        )
                                    }
                                },
                            ) {
                                Text("Get Gemini API Key ↗", fontSize = 12.sp)
                            }
                        }

                        verifyStatus?.let { msg ->
                            Text(
                                text = msg,
                                color = if (msg.startsWith("✓")) C2Colors.StatusSuccess else C2Colors.StatusWarning,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            )
                        }

                        OutlinedTextField(
                            value = chatModel,
                            onValueChange = { chatModel = it },
                            label = { Text("Primary Chat Model (e.g. ${C2Defaults.DEFAULT_CHAT_MODEL})") },
                            singleLine = true,
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = fallbackModel,
                            onValueChange = { fallbackModel = it },
                            label = { Text("Same-Key Fallback Chat Model (on 404 / model limit=0)") },
                            singleLine = true,
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = ttsModel,
                            onValueChange = { ttsModel = it },
                            label = { Text("Voice / TTS Model (e.g. ${C2Defaults.DEFAULT_TTS_MODEL})") },
                            singleLine = true,
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = liveModel,
                            onValueChange = { liveModel = it },
                            label = { Text("Gemini Live Model (e.g. ${C2Defaults.DEFAULT_LIVE_MODEL})") },
                            singleLine = true,
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // SECTION 2: GEMINI VOICE STUDIO
                item {
                    SettingsSectionCard(
                        title = "2. Gemini Voice Studio",
                        subtitle = "${voiceMode.label} · Active Voice: $selectedVoice",
                    ) {
                        Text("Default Microphone Voice Mode", color = C2Colors.TextMuted, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            VoiceMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = voiceMode == mode,
                                    onClick = {
                                        voiceMode = mode
                                        store.setVoiceMode(mode)
                                        C2RuntimeStateManager.setVoiceMode(mode)
                                    },
                                    label = { Text(mode.shortLabel, fontSize = 12.sp) },
                                )
                            }
                        }
                        Text(
                            text = "Gemini Live Runtime: ${runtimeState.geminiLiveState.label} (${runtimeState.geminiLiveDetail})",
                            color = C2Colors.TextMuted,
                            fontSize = 11.sp,
                        )

                        Text("Spoken Language", color = C2Colors.TextMuted, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("hinglish" to "Hinglish", "hi" to "Hindi", "en" to "English").forEach { (id, label) ->
                                FilterChip(
                                    selected = language == id,
                                    onClick = { language = id },
                                    label = { Text(label, fontSize = 12.sp) },
                                )
                            }
                        }

                        Text("Select Gemini Voice ($selectedVoice)", color = C2Colors.TextMuted, fontSize = 12.sp)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            C2Defaults.GEMINI_VOICES.take(15).forEach { (voiceId, tone) ->
                                FilterChip(
                                    selected = selectedVoice == voiceId,
                                    onClick = { selectedVoice = voiceId },
                                    label = { Text("$voiceId · $tone", fontSize = 11.sp) },
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = C2Colors.PrimaryPurple),
                                onClick = {
                                    voicePreviewError = null
                                    val sample = when (language) {
                                        "hi" -> "नमस्ते! मैं C2 हूँ, और मैं Gemini Voice में बात कर रही हूँ।"
                                        "en" -> "Hello! I am C2 speaking with authentic Gemini Cloud Voice."
                                        else -> "Hi! Main C2 hoon, aur ab main real Gemini Voice mein bol rahi hoon."
                                    }
                                    ttsState = TtsPlaybackState.LOADING
                                    ttsEngine.speak(
                                        text = sample,
                                        apiKey = primaryKey,
                                        ttsModel = ttsModel,
                                        voiceName = selectedVoice,
                                        speed = ttsSpeed,
                                        languageCode = language,
                                    )
                                },
                            ) {
                                Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Preview Gemini Voice", fontSize = 12.sp)
                            }
                            if (ttsState != TtsPlaybackState.IDLE) {
                                OutlinedButton(onClick = {
                                    ttsEngine.stop()
                                    ttsState = TtsPlaybackState.IDLE
                                }) {
                                    Icon(Icons.Default.Stop, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Stop", fontSize = 12.sp)
                                }
                            }
                        }

                        voicePreviewError?.let { err ->
                            Text(err, color = C2Colors.StatusError, fontSize = 12.sp)
                        }

                        Text("Speech Speed: ${"%.2f".format(ttsSpeed)}x", color = C2Colors.TextMuted, fontSize = 12.sp)
                        Slider(
                            value = ttsSpeed,
                            onValueChange = { ttsSpeed = it },
                            valueRange = 0.75f..1.50f,
                            steps = 5,
                        )

                        SettingsSwitchRow(
                            title = "Mic Earcon Sound Effects",
                            subtitle = "Subtle audio chimes when voice listening starts or ends",
                            checked = soundEffects,
                            onCheckedChange = { soundEffects = it },
                        )

                        SettingsSwitchRow(
                            title = "Allow Android System TTS Fallback",
                            subtitle = "Off by default. Enable only if you want offline device TTS when Gemini TTS fails.",
                            checked = allowAndroidFallback,
                            onCheckedChange = { allowAndroidFallback = it },
                        )
                    }
                }

                // SECTION 3: PERMISSIONS (Live OS State & Settings Launchers)
                item {
                    SettingsSectionCard(
                        title = "3. Permissions",
                        subtitle = "Live Android status (${permHealth.coreGrantedCount}/6 OS permissions granted)",
                    ) {
                        PermissionStateRow(
                            label = "Microphone",
                            granted = permHealth.microphoneGranted,
                            onAction = {
                                onRequestMicAndNotif()
                                C2PermissionHelper.openAppDetailsSettings(context)
                            },
                        )
                        PermissionStateRow(
                            label = "Accessibility Service",
                            granted = permHealth.accessibilityEnabled,
                            onAction = { C2PermissionHelper.openAccessibilitySettings(context) },
                        )
                        PermissionStateRow(
                            label = "Notification Access",
                            granted = permHealth.notificationListenerGranted,
                            onAction = { C2PermissionHelper.openNotificationAccessSettings(context) },
                        )
                        PermissionStateRow(
                            label = "Notifications",
                            granted = permHealth.notificationsEnabled,
                            onAction = { C2PermissionHelper.openNotificationSettings(context) },
                        )
                        PermissionStateRow(
                            label = "Display Over Other Apps",
                            granted = permHealth.overlayGranted,
                            onAction = { C2PermissionHelper.openOverlaySettings(context) },
                        )
                        PermissionStateRow(
                            label = "Battery Optimization Exempt",
                            granted = permHealth.batteryOptimizationIgnored,
                            onAction = { C2PermissionHelper.openBatteryOptimizationSettings(context) },
                        )

                        HorizontalDivider(color = C2Colors.GlassBorder)

                        SettingsSwitchRow(
                            title = "Wake Word ('Hey C2')",
                            subtitle = "Runtime State: ${runtimeState.wakeWordState.label} · ${runtimeState.wakeWordDetail}",
                            checked = wakeWordEnabled,
                            onCheckedChange = { desired ->
                                wakeWordEnabled = desired
                                store.setWakeWordEnabled(desired)
                                if (desired && !permHealth.microphoneGranted) {
                                    C2RuntimeStateManager.updateWakeWord(WakeWordState.PERMISSION_REQUIRED, "Microphone permission required")
                                    onRequestMicAndNotif()
                                } else {
                                    if (desired) bgServiceEnabled = true
                                    store.setBackgroundServiceEnabled(bgServiceEnabled)
                                    onSaved()
                                }
                            },
                        )

                        SettingsSwitchRow(
                            title = "Background Foreground Service",
                            subtitle = "Keeps ongoing session / Wake Word / MCP alive when needed",
                            checked = bgServiceEnabled,
                            onCheckedChange = {
                                bgServiceEnabled = it
                                store.setBackgroundServiceEnabled(it)
                            },
                        )

                        SettingsSwitchRow(
                            title = "Local MCP Server (127.0.0.1:8765)",
                            subtitle = "Exposes C2 Android tools on loopback with Bearer token",
                            checked = mcpEnabled,
                            onCheckedChange = {
                                mcpEnabled = it
                                store.setMcpEnabled(it)
                            },
                        )

                        OutlinedButton(onClick = { refreshPermissions() }) {
                            Text("Recheck All Permissions", fontSize = 12.sp)
                        }
                    }
                }

                // SECTION 4: WAKE WORD
                item {
                    val wakeStatusColor = when (runtimeState.wakeWordState) {
                        WakeWordState.ACTIVE, WakeWordState.TRIGGERED -> C2Colors.StatusSuccess
                        WakeWordState.PAUSED, WakeWordState.INITIALISING -> C2Colors.StatusWarning
                        WakeWordState.PERMISSION_REQUIRED, WakeWordState.ERROR -> C2Colors.StatusError
                        WakeWordState.DISABLED -> C2Colors.TextMuted
                    }
                    SettingsSectionCard(
                        title = "4. Wake Word ('Hey C2' / 'Wake up C2')",
                        subtitle = "Runtime State: ${runtimeState.wakeWordState.label} · ${runtimeState.wakeWordDetail}",
                    ) {
                        Text(
                            text = "Detector Status: ${runtimeState.wakeWordState.label}",
                            color = wakeStatusColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        SettingsSwitchRow(
                            title = "Enable 'Hey C2' & 'Wake up C2'",
                            subtitle = "Starts foreground VAD + local detector ONLY when enabled; never streams audio to Gemini continuously.",
                            checked = wakeWordEnabled,
                            onCheckedChange = { enable ->
                                wakeWordEnabled = enable
                                store.setWakeWordEnabled(enable)
                                if (enable && !permHealth.microphoneGranted) {
                                    C2RuntimeStateManager.updateWakeWord(WakeWordState.PERMISSION_REQUIRED, "Microphone permission required")
                                    onRequestMicAndNotif()
                                } else {
                                    if (enable) bgServiceEnabled = true
                                    store.setBackgroundServiceEnabled(bgServiceEnabled)
                                    onSaved()
                                }
                            },
                        )
                        if (runtimeState.wakeWordState == WakeWordState.PERMISSION_REQUIRED || !permHealth.microphoneGranted) {
                            OutlinedButton(onClick = {
                                onRequestMicAndNotif()
                                C2PermissionHelper.openAppDetailsSettings(context)
                            }) {
                                Text("Open Android Microphone Settings", fontSize = 12.sp)
                            }
                        }
                        Text(
                            text = "• State Machine: Disabled → Permission Required → Initialising → Active ↔ Paused → Triggered.\n" +
                                "• Yields microphone immediately when Gemini Live or Voice Command starts, and resumes automatically afterward.\n" +
                                "• Releases AudioRecord & stops service cleanly when switched OFF or when C2 goes to sleep.",
                            color = C2Colors.TextMuted,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )

                        HorizontalDivider(color = C2Colors.GlassBorder)

                        Text(
                            text = if (voskStatus.modelReady) {
                                "Offline Vosk Wake Engine: READY (en-in / en-us compact grammar)"
                            } else {
                                "Offline Vosk Wake Engine: Not Installed (Using Android SpeechRecognizer)"
                            },
                            color = if (voskStatus.modelReady) C2Colors.StatusSuccess else C2Colors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (voskStatus.detail.isNotBlank()) {
                            Text(
                                text = voskStatus.detail,
                                color = C2Colors.TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                        if (voskStatus.phase == WakeWordDownloadPhase.DOWNLOADING ||
                            voskStatus.phase == WakeWordDownloadPhase.EXTRACTING
                        ) {
                            LinearProgressIndicator(
                                progress = { (voskStatus.progressPercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                                color = C2Colors.AccentViolet,
                            )
                        } else if (!voskStatus.modelReady) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val res = C2WakeWordModelManager.downloadAndInstallModel(context)
                                        if (res.isSuccess && wakeWordEnabled) {
                                            onSaved()
                                        }
                                    }
                                },
                            ) {
                                Text("Download Offline Vosk Model (~40 MB)", fontSize = 12.sp)
                            }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    C2WakeWordModelManager.deleteModel(context)
                                    onSaved()
                                },
                            ) {
                                Text("Delete Offline Vosk Model", fontSize = 12.sp)
                            }
                        }
                    }
                }

                // SECTION 5: FLOATING ASSISTANT
                item {
                    SettingsSectionCard(
                        title = "5. Floating Assistant",
                        subtitle = "Aura-style translucent Status Board + Control Pill",
                    ) {
                        SettingsSwitchRow(
                            title = "Show Floating Status Board & Control",
                            subtitle = if (permHealth.overlayGranted) {
                                "Native WindowManager overlay (<2 MB RAM, zero WebView)"
                            } else {
                                "Overlay permission is OFF — grant 'Display over other apps' first"
                            },
                            checked = overlayEnabled && permHealth.overlayGranted,
                            onCheckedChange = { enabled ->
                                if (enabled && !Settings.canDrawOverlays(context)) {
                                    C2PermissionHelper.openOverlaySettings(context)
                                } else {
                                    overlayEnabled = enabled
                                    store.setOverlayEnabled(enabled)
                                    if (enabled) C2OverlayService.show(context) else C2OverlayService.hide(context)
                                }
                            },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!permHealth.overlayGranted) {
                                OutlinedButton(onClick = { C2PermissionHelper.openOverlaySettings(context) }) {
                                    Text("Grant Overlay Permission", fontSize = 12.sp)
                                }
                            } else {
                                OutlinedButton(onClick = {
                                    overlayEnabled = true
                                    store.setOverlayEnabled(true)
                                    C2OverlayService.show(context)
                                }) {
                                    Text("Launch Floating Board", fontSize = 12.sp)
                                }
                                OutlinedButton(onClick = { C2OverlayService.hide(context) }) {
                                    Text("Hide Overlay", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                // SECTION 6: BACKGROUND ASSISTANT
                item {
                    SettingsSectionCard(
                        title = "6. Background Assistant & Safety Gate",
                        subtitle = "Foreground Service, Local MCP & Banking Privacy Gate",
                    ) {
                        SettingsSwitchRow(
                            title = "Keep Background Companion Service Active",
                            subtitle = "Enable only when needed for Wake Word or Local MCP",
                            checked = bgServiceEnabled,
                            onCheckedChange = { bgServiceEnabled = it },
                        )

                        SettingsSwitchRow(
                            title = "Local MCP Server (127.0.0.1:8765)",
                            subtitle = "Allow local clients to invoke C2 tools via loopback",
                            checked = mcpEnabled,
                            onCheckedChange = { mcpEnabled = it },
                        )

                        if (mcpEnabled) {
                            SettingsSwitchRow(
                                title = "Allow HIGH-Risk Headless MCP Calls",
                                subtitle = "Caution: permits system intents without dialog confirmation",
                                checked = mcpHighRisk,
                                onCheckedChange = { mcpHighRisk = it },
                            )
                            OutlinedButton(onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("C2 MCP Token", store.getMcpToken()))
                                verifyStatus = "✓ Local MCP Bearer token copied to clipboard."
                            }) {
                                Text("Copy MCP Bearer Token", fontSize = 12.sp)
                            }
                        }

                        OutlinedTextField(
                            value = restrictedCsv,
                            onValueChange = { restrictedCsv = it },
                            label = { Text("Extra Blocked App Package Substrings (CSV)") },
                            singleLine = true,
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedButton(onClick = onOpenTasks) {
                            Text("Open WorkManager Background Tasks", fontSize = 12.sp)
                        }
                    }
                }

                // SECTION 7: MEMORY
                item {
                    SettingsSectionCard(
                        title = "7. Memory & Companion Identity",
                        subtitle = "${memoryRepo.getMemories().size} saved memories · ${skillRepo.getSkills().size} skills",
                    ) {
                        OutlinedTextField(
                            value = userTitle,
                            onValueChange = { userTitle = it },
                            label = { Text("How C2 addresses you") },
                            singleLine = true,
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(onClick = onOpenMemories) {
                            Text("Manage Memories, Skills & JSON Export", fontSize = 12.sp)
                        }
                    }
                }

                // SECTION 8: PERFORMANCE
                item {
                    SettingsSectionCard(
                        title = "8. Performance (Android 12 / 2 GB RAM Optimized)",
                        subtitle = "RAM: ${perfSnapshot.availRamMb} MB free / ${perfSnapshot.totalRamMb} MB total · Tier: ${perfSnapshot.effectiveTier.name}",
                    ) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("AUTO", "LOW", "BALANCED", "HIGH").forEach { mode ->
                                FilterChip(
                                    selected = perfMode == mode,
                                    onClick = { perfMode = mode },
                                    label = { Text(mode, fontSize = 12.sp) },
                                )
                            }
                        }
                        Text(
                            text = "• LOW: minimal animations, downsampled avatar textures, 12-item history page.\n" +
                                "• BALANCED: standard smooth animations, 20-item history page.\n" +
                                "• HIGH: full resolution & animated video avatar when enabled.",
                            color = C2Colors.TextMuted,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                        SettingsSwitchRow(
                            title = "Video Motion Avatar",
                            subtitle = "Off = lightweight pose rendering (auto-disabled in LOW preset)",
                            checked = avatarVideo,
                            onCheckedChange = { avatarVideo = it },
                        )
                        SettingsSwitchRow(
                            title = "Personal Boundary Touch Zones",
                            subtitle = "Interactive feedback when avatar personal zones are tapped",
                            checked = touchBounds,
                            onCheckedChange = { touchBounds = it },
                        )
                    }
                }

                // SECTION 9: SYSTEM LOGS & DIAGNOSTICS (Rox-style bounded diagnostic ring buffer)
                item {
                    val lastWakeStart = remember(logEntries) {
                        logEntries.lastOrNull { it.message.contains("[WakeStart]") }?.message
                    }
                    val filteredLogs = remember(logEntries, logFilter) {
                        val base = when (logFilter) {
                            "WARN+" -> logEntries.filter { it.level == C2LogLevel.WARN || it.level == C2LogLevel.ERROR }
                            "WAKE" -> logEntries.filter {
                                it.tag.contains("Wake", ignoreCase = true) ||
                                    it.message.contains("Wake", ignoreCase = true) ||
                                    it.message.contains("[WakeStart]")
                            }
                            "VOICE" -> logEntries.filter {
                                it.tag.contains("Live", ignoreCase = true) ||
                                    it.tag.contains("Tts", ignoreCase = true) ||
                                    it.tag.contains("Audio", ignoreCase = true)
                            }
                            else -> logEntries
                        }
                        base.takeLast(80).asReversed()
                    }
                    SettingsSectionCard(
                        title = "9. Live Audio Diagnostics & System Logs",
                        subtitle = "Live pipeline telemetry + ${logEntries.size}/250 buffered events (API keys redacted)",
                    ) {
                        // Live Audio Diagnostic Sub-Panel (Req 6 & Req 7)
                        Text(
                            text = "Gemini Live Audio Pipeline Monitor (${liveDiag.activeModel.ifBlank { liveModel }})",
                            color = C2Colors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            LiveDiagBadge(
                                label = "Microphone",
                                value = liveDiag.micStatus.label,
                                color = when (liveDiag.micStatus) {
                                    LiveMicStatus.CAPTURING -> C2Colors.StatusSuccess
                                    LiveMicStatus.MUTED -> C2Colors.StatusWarning
                                    LiveMicStatus.ERROR -> C2Colors.StatusError
                                    LiveMicStatus.READY -> C2Colors.TextMuted
                                },
                            )
                            LiveDiagBadge(
                                label = "WebSocket",
                                value = liveDiag.wsStatus.label,
                                color = when (liveDiag.wsStatus) {
                                    LiveWebSocketStatus.CONNECTED -> C2Colors.StatusSuccess
                                    LiveWebSocketStatus.CONNECTING -> C2Colors.StatusWarning
                                    LiveWebSocketStatus.DISCONNECTED -> C2Colors.TextMuted
                                },
                            )
                            LiveDiagBadge(
                                label = "Gemini Session",
                                value = liveDiag.sessionStatus.label,
                                color = when (liveDiag.sessionStatus) {
                                    LiveSessionStatus.READY -> C2Colors.StatusSuccess
                                    LiveSessionStatus.INITIALIZING -> C2Colors.StatusWarning
                                    LiveSessionStatus.ERROR -> C2Colors.StatusError
                                    LiveSessionStatus.IDLE -> C2Colors.TextMuted
                                },
                            )
                            LiveDiagBadge(
                                label = "Audio Input",
                                value = liveDiag.audioInputStatus.label,
                                color = when (liveDiag.audioInputStatus) {
                                    LiveAudioInputStatus.SENDING -> C2Colors.StatusSuccess
                                    LiveAudioInputStatus.NO_DATA -> C2Colors.StatusWarning
                                    LiveAudioInputStatus.IDLE -> C2Colors.TextMuted
                                },
                            )
                            LiveDiagBadge(
                                label = "Audio Output",
                                value = liveDiag.audioOutputStatus.label,
                                color = when (liveDiag.audioOutputStatus) {
                                    LiveAudioOutputStatus.PLAYING -> C2Colors.StatusSuccess
                                    LiveAudioOutputStatus.RECEIVING -> C2Colors.AccentViolet
                                    LiveAudioOutputStatus.NO_RESPONSE -> C2Colors.StatusWarning
                                    LiveAudioOutputStatus.IDLE -> C2Colors.TextMuted
                                },
                            )
                        }
                        Text(
                            text = "Frames Captured: ${liveDiag.framesCaptured} (Non-zero: ${liveDiag.nonZeroFrames}) · " +
                                "Sent: ${liveDiag.framesSent} · Output Audio: ${liveDiag.outputAudioChunks} chunks (${liveDiag.outputAudioBytes} B)" +
                                (liveDiag.lastCloseCode?.let { " · WS Close: $it" } ?: ""),
                            color = C2Colors.TextMuted,
                            fontSize = 11.sp,
                        )
                        liveDiag.lastErrorDetail?.let { err ->
                            Text(
                                text = "Last Error: $err",
                                color = C2Colors.StatusError,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF0A0514),
                            border = BorderStroke(1.dp, C2Colors.GlassBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                        ) {
                            Column(
                                modifier = Modifier
                                    .padding(10.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                if (liveDiag.events.isEmpty()) {
                                    Text(
                                        text = "No Live session events recorded yet. Start Gemini Live mode to inspect handshake, mic PCM capture, server response, and playback milestones.",
                                        color = C2Colors.TextMuted,
                                        fontSize = 11.sp,
                                    )
                                } else {
                                    liveDiag.events.asReversed().forEach { ev ->
                                        Text(
                                            text = ev.formatLine(),
                                            color = if (ev.isError) C2Colors.StatusError else C2Colors.StatusSuccess,
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = 14.sp,
                                        )
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("C2 Live Diagnostics", LiveDiagnosticTracker.exportDiagnosticsText()))
                                    logActionNote = "Copied Live Audio Diagnostics (${liveDiag.events.size} events) to clipboard."
                                },
                            ) {
                                Text("Copy Diagnostics", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    LiveDiagnosticTracker.clear()
                                    logActionNote = "Live diagnostics cleared."
                                },
                            ) {
                                Text("Reset Diag", fontSize = 12.sp)
                            }
                        }

                        HorizontalDivider(color = C2Colors.GlassBorder)

                        if (lastWakeStart != null) {
                            Text(
                                text = "Latest Latency Trace: $lastWakeStart",
                                color = C2Colors.StatusSuccess,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("ALL", "WARN+", "WAKE", "VOICE").forEach { filterKey ->
                                FilterChip(
                                    selected = logFilter == filterKey,
                                    onClick = { logFilter = filterKey },
                                    label = { Text(filterKey, fontSize = 11.sp) },
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF0A0514),
                            border = BorderStroke(1.dp, C2Colors.GlassBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                        ) {
                            val scrollState = rememberScrollState()
                            Column(
                                modifier = Modifier
                                    .padding(10.dp)
                                    .verticalScroll(scrollState),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (filteredLogs.isEmpty()) {
                                    Text(
                                        text = "No log entries yet matching '$logFilter'. Start Wake Word, Gemini Live, or TTS to observe live events.",
                                        color = C2Colors.TextMuted,
                                        fontSize = 11.sp,
                                    )
                                } else {
                                    filteredLogs.forEach { entry ->
                                        val entryColor = when (entry.level) {
                                            C2LogLevel.ERROR -> C2Colors.StatusError
                                            C2LogLevel.WARN -> C2Colors.StatusWarning
                                            C2LogLevel.INFO -> C2Colors.TextPrimary
                                            C2LogLevel.DEBUG -> C2Colors.TextMuted
                                        }
                                        Text(
                                            text = entry.formatLine(),
                                            color = entryColor,
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = 14.sp,
                                        )
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("C2 Logs", C2Logger.exportPlainText()))
                                    logActionNote = "Copied ${logEntries.size} redacted log lines to clipboard."
                                },
                            ) {
                                Text("Copy Logs", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "C2 Companion Diagnostics Log")
                                        putExtra(Intent.EXTRA_TEXT, C2Logger.exportPlainText())
                                    }
                                    runCatching {
                                        context.startActivity(Intent.createChooser(sendIntent, "Export C2 Logs"))
                                    }
                                },
                            ) {
                                Text("Share", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    C2Logger.clear()
                                    logActionNote = "Log buffer cleared."
                                },
                            ) {
                                Text("Clear", fontSize = 12.sp)
                            }
                        }
                        logActionNote?.let { note ->
                            Text(note, color = C2Colors.StatusSuccess, fontSize = 11.sp)
                        }
                    }
                }

                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFF190E2F),
        border = BorderStroke(1.dp, C2Colors.GlassBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column {
                Text(title, color = C2Colors.AccentViolet, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(subtitle, color = C2Colors.TextMuted, fontSize = 11.sp)
            }
            content()
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = C2Colors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = C2Colors.TextMuted, fontSize = 11.sp, lineHeight = 14.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PermissionStateRow(
    label: String,
    granted: Boolean,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = C2Colors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(
                text = if (granted) "ON · Granted" else "OFF · Not Granted",
                color = if (granted) C2Colors.StatusSuccess else C2Colors.StatusWarning,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        OutlinedButton(onClick = onAction) {
            Text(if (granted) "Settings" else "Enable", fontSize = 11.sp)
        }
    }
}

@Composable
private fun LiveDiagBadge(
    label: String,
    value: String,
    color: Color,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.55f)),
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(label, color = C2Colors.TextMuted, fontSize = 9.sp)
            Text(value, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun settingsFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = C2Colors.AccentViolet,
    unfocusedBorderColor = C2Colors.GlassBorder,
    focusedTextColor = C2Colors.TextPrimary,
    unfocusedTextColor = C2Colors.TextPrimary,
    focusedLabelColor = C2Colors.AccentViolet,
    unfocusedLabelColor = C2Colors.TextMuted,
)
