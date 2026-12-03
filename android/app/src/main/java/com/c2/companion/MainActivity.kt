package com.c2.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.agent.C2Personality
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.agent.LlmClient
import com.c2.companion.logging.C2Logger
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.GeminiLiveState
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.services.C2ForegroundService
import com.c2.companion.tasks.C2TaskStore
import com.c2.companion.voice.RikoAudioEngine
import com.c2.companion.voice.RikoGeminiLiveClient
import com.c2.companion.voice.VrmQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class MainActivity : ComponentActivity(), RikoGeminiLiveClient.Listener {

    private lateinit var store: C2EncryptedStore
    private lateinit var memoryRepo: C2MemoryRepository
    private lateinit var taskStore: C2TaskStore
    private val llmClient by lazy { LlmClient() }

    private lateinit var webView: WebView
    private lateinit var audioEngine: RikoAudioEngine
    private lateinit var liveClient: RikoGeminiLiveClient

    private val customVrmFile: File by lazy { File(filesDir, "custom_avatar.vrm") }
    private val pendingVrmFile: File by lazy { File(filesDir, "pending_avatar.vrm") }

    @Volatile
    private var isMicActive = false

    @Volatile
    private var isConnecting = false

    @Volatile
    private var isSpeaking = false

    @Volatile
    private var pendingTextAfterConnect: String? = null

    private val currentUserTurn = StringBuilder()
    private val currentC2Turn = StringBuilder()

    private val startupPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { perms ->
        if (perms[Manifest.permission.RECORD_AUDIO] == true && isMicActive && !liveClient.isReady && !isConnecting) {
            connectLiveIfReady(startMic = true)
        }
    }

    private val vrmPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            importCustomVrm(uri)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as C2Application
        store = app.store
        memoryRepo = C2MemoryRepository(store)
        taskStore = C2TaskStore(store)

        liveClient = RikoGeminiLiveClient(this)
        audioEngine = RikoAudioEngine(
            onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
            onMouthLevel = { level ->
                runOnUiThread {
                    val formatted = String.format(Locale.US, "%.4f", level)
                    evalJs("window.uaViewer && window.uaViewer.setMouthLevel($formatted); window.c2Native && window.c2Native.onMouthRms($formatted);")
                }
            },
            onSpeakingChanged = { speaking ->
                runOnUiThread {
                    isSpeaking = speaking
                    evalJs("window.uaViewer && window.uaViewer.setSpeaking($speaking);")
                    pushVoiceStateToUi()
                }
            },
        )

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0F0A1A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(webView)
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupWebView()
        requestStartupPermissions()
        syncBackgroundServiceFromStore()
        handleWakeIntent(intent)

        C2ForegroundService.onWakePhraseTriggered = { trailing ->
            runOnUiThread {
                handleWakeCommand(trailing)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
    }

    private fun handleWakeIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(C2ForegroundService.EXTRA_WAKE_TRIGGERED, false) == true) {
            val cmd = intent.getStringExtra(C2ForegroundService.EXTRA_WAKE_COMMAND).orEmpty()
            handleWakeCommand(cmd)
        }
    }

    private fun handleWakeCommand(cmd: String?) {
        if (store.getPrimaryApiKey().isBlank()) return
        val clean = cmd?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            if (liveClient.isReady) {
                liveClient.sendTextMessage(clean)
            } else {
                pendingTextAfterConnect = clean
                connectLiveIfReady(startMic = true)
            }
        } else if (hasMicPermission() && !liveClient.isReady) {
            connectLiveIfReady(startMic = true)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/custom/") { path ->
                val targetFile = when (path) {
                    "avatar.vrm" -> customVrmFile
                    "pending_avatar.vrm" -> pendingVrmFile
                    else -> null
                }
                if (targetFile != null && targetFile.exists()) {
                    runCatching {
                        WebResourceResponse("application/octet-stream", null, FileInputStream(targetFile))
                    }.getOrNull()
                } else {
                    null
                }
            }
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                if (msg != null && msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    C2Logger.w(TAG, "WebView console error: ${SecretPatterns.redact(msg.message())}")
                }
                return super.onConsoleMessage(msg)
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }
        }

        webView.addJavascriptInterface(C2AndroidBridge(), "AndroidBridge")

        val quality = resolveInitialVrmQuality()
        val useCustom = customVrmFile.exists()
        val avatarUrl = if (useCustom) {
            "https://appassets.androidplatform.net/custom/avatar.vrm"
        } else {
            "./sample_avatar.vrm"
        }
        val avatarName = if (useCustom) "Custom VRM" else "sample_avatar.vrm"

        webView.loadUrl(
            "https://appassets.androidplatform.net/assets/web/index.html" +
                "?quality=${Uri.encode(quality.name)}" +
                "&avatar=${Uri.encode(avatarUrl)}" +
                "&avatarName=${Uri.encode(avatarName)}",
        )
    }

    private fun resolveInitialVrmQuality(): VrmQuality {
        return when (store.getPerfMode()) {
            "LOW" -> VrmQuality.LOW
            "HIGH" -> VrmQuality.HIGH
            else -> VrmQuality.MEDIUM
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestStartupPermissions() {
        val needed = buildList {
            if (!hasMicPermission()) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            startupPermissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun connectLiveIfReady(startMic: Boolean) {
        val key = store.getPrimaryApiKey().trim()
        if (key.isEmpty()) {
            evalJs("window.c2Native && window.c2Native.onErrorNotice('Add your Gemini API key in AI Settings first.');")
            return
        }
        isMicActive = startMic
        isConnecting = true
        val model = store.getLiveModel().ifBlank { C2Defaults.DEFAULT_LIVE_MODEL }
        val voice = store.getLiveVoice().ifBlank { C2Defaults.DEFAULT_LIVE_VOICE }
        val prompt = C2Personality.buildSystemPrompt(
            memoriesBlock = memoryRepo.buildMemoriesPromptBlock(),
            skillsBlock = "",
            toolsBlock = "",
            userTitle = store.getUserTitle(),
            preferredLanguage = store.getPreferredLanguage(),
            inLiveAudioSession = true,
        )

        C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.CONNECTING, model, "Connecting Riko Live...")
        pushVoiceStateToUi("Connecting to ${model.removePrefix("models/")}...")
        audioEngine.startPlayback()
        liveClient.connect(key, model, voice, prompt)
    }

    private fun toggleLiveVoice() {
        if (!hasMicPermission()) {
            isMicActive = true
            requestStartupPermissions()
            return
        }
        if (store.getPrimaryApiKey().isBlank()) {
            evalJs("window.c2Native && window.c2Native.onErrorNotice('Add your Gemini API key in AI Settings first.');")
            return
        }
        if (!liveClient.isReady && !isConnecting) {
            connectLiveIfReady(startMic = true)
            return
        }
        if (isMicActive) {
            isMicActive = false
            audioEngine.stopRecording()
            liveClient.sendAudioStreamEnd()
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
        } else {
            if (audioEngine.startRecording()) {
                isMicActive = true
                C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_GEMINI_LIVE)
            } else {
                evalJs("window.c2Native && window.c2Native.onErrorNotice('Unable to open microphone.');")
            }
        }
        pushVoiceStateToUi()
    }

    private fun pushVoiceStateToUi(customSub: String = "") {
        val nextState = when {
            isSpeaking -> "speaking"
            isConnecting -> "processing"
            liveClient.isReady && isMicActive -> "listening"
            else -> "idle"
        }
        val diag = audioEngine.getDiagnostics()
        val runtime = JSONObject().apply {
            put("assistant", when (nextState) {
                "speaking" -> "Speaking"
                "processing" -> "Connecting"
                "listening" -> "Listening"
                else -> "Ready"
            })
            put("wakeWord", if (store.getWakeWordEnabled()) "Enabled" else "Paused")
            put("geminiLive", when {
                liveClient.isReady -> "Connected"
                isConnecting -> "Connecting"
                else -> "Standby"
            })
            put("geminiTts", if (diag.isPlaying) "Playing (${diag.outputSampleRateHz}Hz)" else "Queue ${diag.queueDepth}")
            put("microphone", if (diag.isRecording) "Recording (16kHz)" else "Released")
        }
        val sub = customSub.ifBlank {
            when (nextState) {
                "speaking" -> "Riko voice active · Queue ${diag.queueDepth}"
                "processing" -> "Connecting Riko Gemini Live..."
                "listening" -> "Live audio streaming..."
                else -> "Tap mic to talk"
            }
        }
        val jsState = JSONObject.quote(nextState)
        val jsSub = JSONObject.quote(sub)
        evalJs("window.c2Native && window.c2Native.onVoiceState($jsState, $jsSub, $runtime);")
    }

    private fun syncBackgroundServiceFromStore() {
        val wantBg = store.getBackgroundServiceEnabled() || store.getWakeWordEnabled() || store.getMcpEnabled()
        if (wantBg) {
            C2ForegroundService.start(
                context = this,
                status = "C2 active",
                withMic = store.getWakeWordEnabled(),
                startMcp = store.getMcpEnabled(),
                wakeWord = store.getWakeWordEnabled(),
            )
        } else if (C2ForegroundService.isRunning.get()) {
            C2ForegroundService.stop(this)
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "custom_avatar.vrm"
    }

    private fun isValidGlbHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 12L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val h = ByteArray(4)
                fis.read(h) == 4 && h[0] == 'g'.code.toByte() && h[1] == 'l'.code.toByte() &&
                    h[2] == 'T'.code.toByte() && h[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun importCustomVrm(uri: Uri) {
        val displayName = resolveDisplayName(uri)
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                pendingVrmFile.outputStream().use { out -> input.copyTo(out) }
            } ?: throw IllegalStateException("Unable to read VRM file")

            if (!isValidGlbHeader(pendingVrmFile)) {
                pendingVrmFile.delete()
                Toast.makeText(this, "Invalid VRM/GLB binary header", Toast.LENGTH_LONG).show()
                return
            }

            val url = "https://appassets.androidplatform.net/custom/pending_avatar.vrm?t=${System.currentTimeMillis()}"
            evalJs("window.uaViewer && window.uaViewer.loadAvatar(${JSONObject.quote(url)}, ${JSONObject.quote(displayName)});")
        } catch (e: Exception) {
            pendingVrmFile.delete()
            Toast.makeText(this, "VRM load failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun evalJs(script: String) {
        if (!::webView.isInitialized) return
        webView.post { webView.evaluateJavascript(script, null) }
    }

    // ── RikoGeminiLiveClient.Listener ──

    override fun onConnected() {
        runOnUiThread {
            isConnecting = false
            C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.CONNECTED, store.getLiveModel(), "Connected")
            C2AgentEventBusPublishConnected()
            if (isMicActive) {
                if (audioEngine.startRecording()) {
                    C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_GEMINI_LIVE)
                } else {
                    isMicActive = false
                    Toast.makeText(this, "Microphone start failed", Toast.LENGTH_SHORT).show()
                }
            }
            val queuedText = pendingTextAfterConnect
            pendingTextAfterConnect = null
            if (!queuedText.isNullOrBlank()) {
                liveClient.sendTextMessage(queuedText)
            }
            pushVoiceStateToUi("Riko Live connected")
        }
    }

    private fun C2AgentEventBusPublishConnected() {
        C2RuntimeStateManager.updateAssistant(C2AssistantStatus.LISTENING, "Riko Live bidirectional audio active.", isBusy = true)
    }

    override fun onAudioReceived(pcmBytes: ByteArray, sampleRateHz: Int) {
        audioEngine.enqueuePcm(pcmBytes, sampleRateHz)
    }

    override fun onInputTranscript(text: String) {
        runOnUiThread {
            currentUserTurn.append(text)
            evalJs("window.c2Native && window.c2Native.onUserTranscript(${JSONObject.quote(currentUserTurn.toString())});")
        }
    }

    override fun onOutputTranscript(text: String) {
        runOnUiThread {
            if (currentUserTurn.isNotEmpty()) {
                currentUserTurn.clear()
            }
            currentC2Turn.append(text)
        }
    }

    override fun onInterrupted() {
        audioEngine.interruptPlayback()
        runOnUiThread {
            val partial = currentC2Turn.toString().trim()
            if (partial.isNotEmpty()) {
                evalJs("window.c2Native && window.c2Native.onAssistantMessage(${JSONObject.quote("$partial [interrupted]")});")
                currentC2Turn.clear()
            }
            pushVoiceStateToUi("Interrupted — ready")
        }
    }

    override fun onTurnComplete() {
        audioEngine.markTurnComplete()
        runOnUiThread {
            val reply = currentC2Turn.toString().trim()
            if (reply.isNotEmpty()) {
                evalJs("window.c2Native && window.c2Native.onAssistantMessage(${JSONObject.quote(reply)});")
                currentC2Turn.clear()
            }
            val diag = audioEngine.getDiagnostics()
            evalJs("window.c2Native && window.c2Native.onDiagnosticsLog('OK', ${JSONObject.quote("Turn complete · chunks=${diag.chunksReceived} queued=${diag.queueDepth} overflows=${diag.queueOverflows}")});")
            pushVoiceStateToUi()
        }
    }

    override fun onError(message: String) {
        val safe = SecretPatterns.redact(message)
        runOnUiThread {
            isConnecting = false
            isMicActive = false
            audioEngine.stopRecording()
            C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.ERROR, detail = safe)
            evalJs("window.c2Native && window.c2Native.onErrorNotice(${JSONObject.quote(safe)});")
            pushVoiceStateToUi(safe)
        }
    }

    override fun onClosed(reason: String) {
        val safe = SecretPatterns.redact(reason)
        runOnUiThread {
            isConnecting = false
            isMicActive = false
            audioEngine.stopRecording()
            C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.DISCONNECTED, detail = safe)
            pushVoiceStateToUi("Disconnected")
        }
    }

    // ── JavascriptInterface ──

    private inner class C2AndroidBridge {
        @JavascriptInterface
        fun getInitialStateJson(): String {
            val mems = JSONArray()
            memoryRepo.getMemories().take(30).forEach { m ->
                mems.put(JSONObject().apply {
                    put("id", m.id)
                    put("category", m.category)
                    put("text", "${m.key}: ${m.value}")
                    put("pinned", true)
                    put("updated", "Saved")
                })
            }
            val tasks = JSONArray()
            taskStore.getTasks().take(20).forEach { t ->
                tasks.put(JSONObject().apply {
                    put("id", t.id)
                    put("title", t.prompt)
                    put("schedule", t.status)
                    put("enabled", !t.isTerminal)
                    put("lastRun", "${t.progressPercent}%")
                })
            }
            return JSONObject().apply {
                put("apiKey", store.getPrimaryApiKey())
                put("model", store.getLiveModel().ifBlank { C2Defaults.DEFAULT_LIVE_MODEL })
                put("voice", store.getLiveVoice().ifBlank { C2Defaults.DEFAULT_LIVE_VOICE })
                put("persona", C2Personality.buildSystemPrompt(
                    memoriesBlock = "",
                    skillsBlock = "",
                    toolsBlock = "",
                    userTitle = store.getUserTitle(),
                    preferredLanguage = store.getPreferredLanguage(),
                    inLiveAudioSession = true,
                ))
                put("avatarName", if (customVrmFile.exists()) "Custom VRM" else "sample_avatar.vrm")
                put("wakeWordEnabled", store.getWakeWordEnabled())
                put("foregroundService", store.getBackgroundServiceEnabled())
                put("memories", mems)
                put("tasks", tasks)
            }.toString()
        }

        @JavascriptInterface
        fun toggleLiveVoice() {
            runOnUiThread { this@MainActivity.toggleLiveVoice() }
        }

        @JavascriptInterface
        fun interruptVoice() {
            runOnUiThread {
                audioEngine.interruptPlayback()
                pushVoiceStateToUi("Interrupted")
            }
        }

        @JavascriptInterface
        fun reconnectLive() {
            runOnUiThread { connectLiveIfReady(startMic = isMicActive) }
        }

        @JavascriptInterface
        fun sendChatMessage(text: String, voiceMode: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            if (store.getPrimaryApiKey().isBlank()) {
                runOnUiThread {
                    evalJs("window.c2Native && window.c2Native.onAssistantMessage('Please add your Primary Gemini API Key in AI Settings first.');")
                    pushVoiceStateToUi("API Key missing")
                }
                return
            }
            if (voiceMode == "live") {
                runOnUiThread {
                    if (liveClient.isReady) {
                        liveClient.sendTextMessage(clean)
                    } else {
                        pendingTextAfterConnect = clean
                        connectLiveIfReady(startMic = isMicActive)
                    }
                }
            } else {
                lifecycleScope.launch(Dispatchers.IO) {
                    runCatching {
                        val prompt = C2Personality.buildSystemPrompt(
                            memoriesBlock = memoryRepo.buildMemoriesPromptBlock(),
                            skillsBlock = "",
                            toolsBlock = "",
                            userTitle = store.getUserTitle(),
                            preferredLanguage = store.getPreferredLanguage(),
                            inLiveAudioSession = false,
                        )
                        val res = llmClient.generate(
                            primaryKey = store.getPrimaryApiKey(),
                            model = store.getModel(),
                            fallbackModel = store.getFallbackModel(),
                            systemInstruction = prompt,
                            messages = listOf("user" to clean),
                        )
                        res.text
                    }.onSuccess { reply ->
                        runOnUiThread {
                            evalJs("window.c2Native && window.c2Native.onAssistantMessage(${JSONObject.quote(reply)});")
                            pushVoiceStateToUi()
                        }
                    }.onFailure { err ->
                        val msg = SecretPatterns.redact(err.message ?: "Request failed")
                        runOnUiThread {
                            evalJs("window.c2Native && window.c2Native.onAssistantMessage(${JSONObject.quote("Error: $msg")});")
                            evalJs("window.c2Native && window.c2Native.onErrorNotice(${JSONObject.quote(msg)});")
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun saveAiSettings(jsonStr: String) {
            runCatching {
                val obj = JSONObject(jsonStr)
                val key = obj.optString("apiKey", "").trim()
                val model = obj.optString("model", "").trim()
                if (key.isNotEmpty()) store.setPrimaryApiKey(key)
                if (model.contains("live", ignoreCase = true) || model.contains("native-audio", ignoreCase = true)) {
                    store.setLiveModel(model)
                } else if (model.isNotEmpty()) {
                    store.setModel(model)
                }
            }
        }

        @JavascriptInterface
        fun saveBackgroundSettings(jsonStr: String) {
            runCatching {
                val obj = JSONObject(jsonStr)
                store.setWakeWordEnabled(obj.optBoolean("wakeWordEnabled", false))
                store.setBackgroundServiceEnabled(obj.optBoolean("foregroundService", false))
                runOnUiThread { syncBackgroundServiceFromStore() }
            }
        }

        @JavascriptInterface
        fun pickCustomVrm() {
            runOnUiThread { vrmPickerLauncher.launch(arrayOf("*/*")) }
        }

        @JavascriptInterface
        fun applyVrmQuality(qualityName: String) {
            val q = VrmQuality.fromName(qualityName)
            store.setPerfMode(if (q == VrmQuality.LOW) "LOW" else if (q == VrmQuality.HIGH) "HIGH" else "BALANCED")
        }

        @JavascriptInterface
        fun onAvatarReady(displayName: String, url: String) {
            runOnUiThread {
                if (url.contains("pending_avatar.vrm") && pendingVrmFile.exists()) {
                    runCatching {
                        pendingVrmFile.copyTo(customVrmFile, overwrite = true)
                        pendingVrmFile.delete()
                    }
                }
                evalJs("window.c2Native && window.c2Native.onAvatarReady(${JSONObject.quote(displayName)});")
            }
        }

        @JavascriptInterface
        fun onAvatarError(msg: String) {
            runOnUiThread {
                if (pendingVrmFile.exists()) pendingVrmFile.delete()
                Toast.makeText(this@MainActivity, "Avatar error: $msg", Toast.LENGTH_LONG).show()
            }
        }

        @JavascriptInterface
        fun onAvatarStatus(status: String) {
            C2Logger.d(TAG, "VRM Status: $status")
        }

        @JavascriptInterface
        fun onRendererStats(fps: Int, scale: Float, quality: String) {
            runOnUiThread {
                evalJs("window.c2Native && window.c2Native.onRendererStats($fps, $scale, ${JSONObject.quote(quality)});")
            }
        }

        @JavascriptInterface
        fun onWebGlCapabilities(maxTexSize: Int, gpuRenderer: String) {
            C2Logger.d(TAG, "WebGL caps: maxTex=$maxTexSize gpu=$gpuRenderer")
        }
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            evalJs("window.uaViewer && window.uaViewer.applyQuality('LOW');")
        }
    }

    override fun onDestroy() {
        C2ForegroundService.onWakePhraseTriggered = null
        audioEngine.release()
        liveClient.disconnect()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "C2MainActivity"
    }
}
