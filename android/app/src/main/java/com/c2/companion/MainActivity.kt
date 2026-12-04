package com.c2.companion

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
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
import com.c2.companion.perf.C2EffectiveTier
import com.c2.companion.perf.DevicePerformanceProfile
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

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var audioEngine: RikoAudioEngine
    private lateinit var liveClient: RikoGeminiLiveClient
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    private val customVrmFile: File by lazy { File(filesDir, "custom_avatar.vrm") }
    private val pendingVrmFile: File by lazy { File(filesDir, "pending_avatar.vrm") }

    @Volatile
    private var isMicActive = false

    @Volatile
    private var isConnecting = false

    @Volatile
    private var isSpeaking = false

    @Volatile
    private var isWebViewPaused = false

    @Volatile
    private var isWebViewDestroyed = false

    @Volatile
    private var pendingTextAfterConnect: String? = null

    @Volatile
    private var forceLowQualityRecovery = false

    private val currentUserTurn = StringBuilder()
    private val currentC2Turn = StringBuilder()

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                runOnUiThread {
                    if (isMicActive || liveClient.isReady || isSpeaking) {
                        isMicActive = false
                        isConnecting = false
                        audioEngine.stopRecording()
                        audioEngine.interruptPlayback()
                        liveClient.disconnect()
                        C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
                        pushVoiceStateToUi("Paused (audio focus lost)")
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                runOnUiThread {
                    if (isMicActive) {
                        isMicActive = false
                        audioEngine.stopRecording()
                        liveClient.sendAudioStreamEnd()
                        C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
                        pushVoiceStateToUi("Mic paused briefly — tap to resume")
                    }
                }
            }
        }
    }

    private val startupPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { perms ->
        if (perms[Manifest.permission.RECORD_AUDIO] == true && isMicActive && !liveClient.isReady && !isConnecting) {
            connectLiveIfReady(startMic = true)
        } else if (perms[Manifest.permission.RECORD_AUDIO] != true && isMicActive) {
            isMicActive = false
            isConnecting = false
            evalJs("window.c2Native && window.c2Native.onErrorNotice('Microphone permission denied.');")
            pushVoiceStateToUi("Mic permission required")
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
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        liveClient = RikoGeminiLiveClient(this)
        audioEngine = RikoAudioEngine(
            onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
            onMouthLevel = { level ->
                if (!isWebViewPaused && !isWebViewDestroyed) {
                    runOnUiThread {
                        if (!isWebViewPaused && !isWebViewDestroyed) {
                            val formatted = String.format(Locale.US, "%.4f", level)
                            evalJs("window.uaViewer && window.uaViewer.setMouthLevel($formatted); window.c2Native && window.c2Native.onMouthRms($formatted);")
                        }
                    }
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

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0A0A0A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        setContentView(rootContainer)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        mountNewWebView()
        requestStartupPermissions()
        syncBackgroundServiceFromStore()
        handleWakeIntent(intent)

        C2ForegroundService.onWakePhraseTriggered = { trailing ->
            runOnUiThread {
                handleWakeCommand(trailing)
            }
        }
        C2ForegroundService.onToggleLiveMuteRequested = {
            var muted = false
            runOnUiThread {
                if (isMicActive) {
                    isMicActive = false
                    audioEngine.stopRecording()
                    liveClient.sendAudioStreamEnd()
                    C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
                    muted = true
                } else if (liveClient.isReady && hasMicPermission() && audioEngine.startRecording()) {
                    isMicActive = true
                    C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_GEMINI_LIVE)
                    muted = false
                }
                pushVoiceStateToUi()
            }
            muted
        }
        C2ForegroundService.onEndLiveRequested = {
            runOnUiThread {
                stopLiveSession(reason = "Ended from notification")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun mountNewWebView() {
        isWebViewDestroyed = false
        webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootContainer.removeAllViews()
        rootContainer.addView(webView)
        setupWebView()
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

    private fun guessWebMime(path: String): String {
        val lower = path.lowercase(Locale.US).substringBefore('?')
        return when {
            lower.endsWith(".vrm") || lower.endsWith(".glb") -> "model/gltf-binary"
            lower.endsWith(".gltf") -> "model/gltf+json"
            lower.endsWith(".js") -> "application/javascript"
            lower.endsWith(".html") -> "text/html"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".wasm") -> "application/wasm"
            else -> "application/octet-stream"
        }
    }

    private fun buildAssetResponse(assetRelativePath: String): WebResourceResponse? {
        val clean = assetRelativePath.trimStart('/')
        val mime = guessWebMime(clean)
        val headers = HashMap<String, String>().apply {
            put("Access-Control-Allow-Origin", "*")
            put("Accept-Ranges", "bytes")
            put("Cache-Control", "no-cache")
        }
        runCatching {
            val fd = assets.openFd(clean)
            headers["Content-Length"] = fd.length.toString()
            fd.close()
        }
        return runCatching {
            val stream = assets.open(clean)
            WebResourceResponse(mime, "utf-8", 200, "OK", headers, stream)
        }.getOrNull()
    }

    private fun buildFileResponse(file: File): WebResourceResponse? {
        if (!file.exists()) return null
        val headers = HashMap<String, String>().apply {
            put("Access-Control-Allow-Origin", "*")
            put("Accept-Ranges", "bytes")
            put("Cache-Control", "no-store")
            put("Content-Length", file.length().toString())
        }
        return runCatching {
            WebResourceResponse("model/gltf-binary", null, 200, "OK", headers, FileInputStream(file))
        }.getOrNull()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/") { path ->
                buildAssetResponse(path)
            }
            .addPathHandler("/custom/") { path ->
                when (path) {
                    "avatar.vrm" -> buildFileResponse(customVrmFile)
                    "pending_avatar.vrm" -> buildFileResponse(pendingVrmFile)
                    else -> null
                }
            }
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mediaPlaybackRequiresUserGesture = false
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                if (msg != null && msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val safe = SecretPatterns.redact(msg.message())
                    C2Logger.w(TAG, "WebView console error: $safe")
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

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    detail?.didCrash() == true
                } else {
                    false
                }
                C2Logger.e(TAG, "WebView render process gone (didCrash=$crashed) — recovering at LOW quality")
                forceLowQualityRecovery = true
                store.setPerfMode("LOW")
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        runCatching {
                            rootContainer.removeView(webView)
                            webView.destroy()
                        }
                        mountNewWebView()
                    }
                }
                return true
            }
        }

        webView.addJavascriptInterface(C2AndroidBridge(), "AndroidBridge")

        val quality = if (forceLowQualityRecovery) VrmQuality.LOW else resolveInitialVrmQuality()
        val useCustom = customVrmFile.exists() && isValidVrmFile(customVrmFile)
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
        val raw = store.getPerfMode()
        return when (raw) {
            "LOW" -> VrmQuality.LOW
            "HIGH" -> VrmQuality.HIGH
            "BALANCED", "MEDIUM" -> VrmQuality.MEDIUM
            else -> when (DevicePerformanceProfile.detect(this, raw).effectiveTier) {
                C2EffectiveTier.LOW -> VrmQuality.LOW
                C2EffectiveTier.BALANCED -> VrmQuality.MEDIUM
                C2EffectiveTier.HIGH -> VrmQuality.HIGH
            }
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

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build().also { focusRequest = it }
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(audioFocusListener) }
        }
    }

    private fun connectLiveIfReady(startMic: Boolean) {
        val key = store.getPrimaryApiKey().trim()
        if (key.isEmpty()) {
            isConnecting = false
            isMicActive = false
            evalJs("window.c2Native && window.c2Native.onErrorNotice('Add your Primary Gemini API key in AI Settings first.');")
            return
        }
        requestAudioFocus()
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

    private fun stopLiveSession(reason: String = "Stopped") {
        isConnecting = false
        isMicActive = false
        isSpeaking = false
        audioEngine.stopRecording()
        audioEngine.interruptPlayback()
        liveClient.disconnect()
        abandonAudioFocus()
        C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
        C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.DISCONNECTED, detail = reason)
        C2ForegroundService.syncLiveCallNotification(this, active = false)
        pushVoiceStateToUi("Tap mic to talk")
    }

    private fun toggleLiveVoice() {
        if (!hasMicPermission()) {
            isMicActive = true
            requestStartupPermissions()
            return
        }
        if (store.getPrimaryApiKey().isBlank()) {
            evalJs("window.c2Native && window.c2Native.onErrorNotice('Add your Primary Gemini API key in AI Settings first.');")
            return
        }
        if (isConnecting) {
            stopLiveSession("Cancelled connecting")
            return
        }
        if (!liveClient.isReady) {
            connectLiveIfReady(startMic = true)
            return
        }
        if (isMicActive) {
            isMicActive = false
            audioEngine.stopRecording()
            liveClient.sendAudioStreamEnd()
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
            C2ForegroundService.syncLiveCallNotification(this, active = true, muted = true)
        } else {
            requestAudioFocus()
            if (audioEngine.startRecording()) {
                isMicActive = true
                C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_GEMINI_LIVE)
                C2ForegroundService.syncLiveCallNotification(this, active = true, muted = false)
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
            C2RuntimeStateManager.state.value.geminiLiveState == GeminiLiveState.ERROR -> "error"
            else -> "idle"
        }
        val diag = audioEngine.getDiagnostics()
        val runtime = JSONObject().apply {
            put("assistant", when (nextState) {
                "speaking" -> "Speaking"
                "processing" -> "Connecting"
                "listening" -> "Listening"
                "error" -> "Error"
                else -> "Ready"
            })
            put("wakeWord", if (store.getWakeWordEnabled()) "Enabled" else "Disabled")
            put("geminiLive", when {
                liveClient.isReady -> "Connected"
                isConnecting -> "Connecting"
                nextState == "error" -> "Error"
                else -> "Standby"
            })
            put("geminiTts", if (diag.isPlaying) "Playing (${diag.outputSampleRateHz}Hz)" else "Queue ${diag.queueDepth}")
            put("microphone", if (diag.isRecording) "Recording (16kHz)" else "Released")
        }
        val sub = customSub.ifBlank {
            when (nextState) {
                "speaking" -> "Gemini Live audio · Queue ${diag.queueDepth}"
                "processing" -> "Connecting Gemini Live…"
                "listening" -> "Live audio streaming…"
                "error" -> C2RuntimeStateManager.state.value.geminiLiveDetail
                else -> if (liveClient.isReady) "Live connected · Mic paused" else "Tap mic for Gemini Live"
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

    private fun isValidVrmFile(file: File): Boolean {
        if (!file.exists() || file.length() < 28L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val h = ByteArray(20)
                if (fis.read(h) != 20) return@use false
                val isGlb = h[0] == 'g'.code.toByte() && h[1] == 'l'.code.toByte() &&
                    h[2] == 'T'.code.toByte() && h[3] == 'F'.code.toByte()
                if (!isGlb) return@use false
                val jsonLen = ((h[12].toInt() and 0xFF)) or
                    ((h[13].toInt() and 0xFF) shl 8) or
                    ((h[14].toInt() and 0xFF) shl 16) or
                    ((h[15].toInt() and 0xFF) shl 24)
                val probeSize = minOf(jsonLen.coerceAtLeast(0), 256 * 1024)
                if (probeSize <= 0) return@use false
                val jsonBytes = ByteArray(probeSize)
                val read = fis.read(jsonBytes)
                if (read <= 0) return@use false
                val text = String(jsonBytes, 0, read, Charsets.UTF_8)
                text.contains("VRMC_vrm") || text.contains("\"VRM\"")
            }
        }.getOrDefault(false)
    }

    private fun importCustomVrm(uri: Uri) {
        val displayName = resolveDisplayName(uri)
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                pendingVrmFile.outputStream().use { out -> input.copyTo(out) }
            } ?: throw IllegalStateException("Unable to read selected VRM file")

            if (!isValidVrmFile(pendingVrmFile)) {
                pendingVrmFile.delete()
                evalJs("window.c2Native && window.c2Native.onAvatarLifecycle('Error: Invalid or unsupported VRM file (expected VRM 0.x / 1.0)', {});")
                Toast.makeText(this, "Invalid VRM file (missing VRM 0.x/1.0 extension)", Toast.LENGTH_LONG).show()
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
        if (isWebViewDestroyed || isDestroyed || isFinishing || !::webView.isInitialized) return
        webView.post {
            if (!isWebViewDestroyed && !isDestroyed && !isFinishing) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    // ── RikoGeminiLiveClient.Listener ──

    override fun onConnected() {
        runOnUiThread {
            isConnecting = false
            C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.CONNECTED, store.getLiveModel(), "Connected")
            C2RuntimeStateManager.updateAssistant(C2AssistantStatus.LISTENING, "Gemini Live bidirectional audio active.", isBusy = true)
            if (isMicActive) {
                if (audioEngine.startRecording()) {
                    C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_GEMINI_LIVE)
                } else {
                    isMicActive = false
                    evalJs("window.c2Native && window.c2Native.onErrorNotice('Microphone start failed.');")
                }
            }
            if (store.getBackgroundServiceEnabled() || store.getWakeWordEnabled()) {
                C2ForegroundService.syncLiveCallNotification(this, active = true, muted = !isMicActive)
            }
            val queuedText = pendingTextAfterConnect
            pendingTextAfterConnect = null
            if (!queuedText.isNullOrBlank()) {
                liveClient.sendTextMessage(queuedText)
            }
            pushVoiceStateToUi("Gemini Live connected")
        }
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
            if (currentUserTurn.isNotEmpty()) currentUserTurn.clear()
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
            isSpeaking = false
            audioEngine.stopRecording()
            abandonAudioFocus()
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
            C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.ERROR, detail = safe)
            C2ForegroundService.syncLiveCallNotification(this, active = false)
            evalJs("window.c2Native && window.c2Native.onErrorNotice(${JSONObject.quote(safe)});")
            pushVoiceStateToUi(safe)
        }
    }

    override fun onClosed(reason: String) {
        val safe = SecretPatterns.redact(reason)
        runOnUiThread {
            isConnecting = false
            isMicActive = false
            isSpeaking = false
            audioEngine.stopRecording()
            abandonAudioFocus()
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
            C2RuntimeStateManager.updateGeminiLive(GeminiLiveState.DISCONNECTED, detail = safe)
            C2ForegroundService.syncLiveCallNotification(this, active = false)
            evalJs("window.c2Native && window.c2Native.onDiagnosticsLog('INFO', ${JSONObject.quote("Live closed: $safe")});")
            pushVoiceStateToUi("Disconnected — tap mic or Reconnect")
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
                })
            }
            val tasks = JSONArray()
            taskStore.getTasks().take(20).forEach { t ->
                tasks.put(JSONObject().apply {
                    put("id", t.id)
                    put("title", t.prompt)
                    put("schedule", t.status)
                    put("lastRun", "${t.progressPercent}%")
                })
            }
            val quality = resolveInitialVrmQuality().name
            return JSONObject().apply {
                put("apiKey", store.getPrimaryApiKey())
                put("model", store.getLiveModel().ifBlank { C2Defaults.DEFAULT_LIVE_MODEL })
                put("chatModel", store.getModel())
                put("voice", store.getLiveVoice().ifBlank { C2Defaults.DEFAULT_LIVE_VOICE })
                put("language", store.getPreferredLanguage())
                put("quality", quality)
                put("avatarName", if (customVrmFile.exists() && isValidVrmFile(customVrmFile)) "Custom VRM" else "sample_avatar.vrm")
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
            runOnUiThread { connectLiveIfReady(startMic = true) }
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
                val chatModel = obj.optString("model", "").trim()
                val liveModel = obj.optString("liveModel", "").trim()
                store.setPrimaryApiKey(key)
                if (liveModel.isNotEmpty()) store.setLiveModel(liveModel)
                if (chatModel.isNotEmpty()) store.setModel(chatModel)
            }
        }

        @JavascriptInterface
        fun verifyPrimaryApiKey(key: String) {
            val clean = key.trim()
            if (clean.isEmpty()) return
            store.setPrimaryApiKey(clean)
            lifecycleScope.launch(Dispatchers.IO) {
                val result = llmClient.verifyPrimaryKey(
                    primaryKey = clean,
                    chatModel = store.getModel(),
                    ttsModel = store.getTtsModel(),
                )
                val out = JSONObject()
                result.onSuccess { rep ->
                    out.put("ok", true)
                    out.put("summary", "${rep.listedModelsCount} models (${rep.latencyMs}ms)")
                }.onFailure { err ->
                    out.put("ok", false)
                    out.put("error", SecretPatterns.redact(err.message ?: "Verification failed"))
                }
                evalJs("window.c2Native && window.c2Native.onApiVerified(${JSONObject.quote(out.toString())});")
            }
        }

        @JavascriptInterface
        fun saveVoiceSettings(jsonStr: String) {
            runCatching {
                val obj = JSONObject(jsonStr)
                obj.optString("voice", "").trim().takeIf { it.isNotEmpty() }?.let { store.setLiveVoice(it) }
                obj.optString("language", "").trim().takeIf { it.isNotEmpty() }?.let { store.setPreferredLanguage(it) }
            }
        }

        @JavascriptInterface
        fun addMemory(category: String, text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            memoryRepo.upsertMemory(category.ifBlank { "General" }, "note_${System.currentTimeMillis() % 100000}", clean)
        }

        @JavascriptInterface
        fun deleteMemory(id: String) {
            memoryRepo.deleteMemory(id)
        }

        @JavascriptInterface
        fun addTask(prompt: String) {
            val clean = prompt.trim()
            if (clean.isEmpty()) return
            taskStore.createTask(clean)
        }

        @JavascriptInterface
        fun deleteTask(id: String) {
            taskStore.cancelTask(id)
        }

        @JavascriptInterface
        fun saveBackgroundSettings(jsonStr: String) {
            runCatching {
                val obj = JSONObject(jsonStr)
                store.setWakeWordEnabled(obj.optBoolean("wakeWordEnabled", false))
                store.setBackgroundServiceEnabled(obj.optBoolean("foregroundService", false))
                runOnUiThread {
                    syncBackgroundServiceFromStore()
                    pushVoiceStateToUi()
                }
            }
        }

        @JavascriptInterface
        fun pickCustomVrm() {
            runOnUiThread { vrmPickerLauncher.launch(arrayOf("*/*")) }
        }

        @JavascriptInterface
        fun reloadDefaultAvatar() {
            runOnUiThread {
                if (customVrmFile.exists()) customVrmFile.delete()
                if (pendingVrmFile.exists()) pendingVrmFile.delete()
                evalJs("window.uaViewer && window.uaViewer.loadAvatar('./sample_avatar.vrm', 'sample_avatar.vrm');")
            }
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
                C2Logger.w(TAG, "Avatar error: $msg")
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
            runOnUiThread {
                evalJs("window.c2Native && window.c2Native.onWebGlCapabilities($maxTexSize, ${JSONObject.quote(gpuRenderer)});")
            }
        }

        @JavascriptInterface
        fun getDiagnosticsJson(): String {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val diag = audioEngine.getDiagnostics()
            return JSONObject().apply {
                put("availRamMb", mi.availMem / (1024L * 1024L))
                put("totalRamMb", mi.totalMem / (1024L * 1024L))
                put("queueDepth", diag.queueDepth)
                put("queueOverflows", diag.queueOverflows)
                put("geminiLive", C2RuntimeStateManager.state.value.geminiLiveState.name)
            }.toString()
        }
    }

    override fun onPause() {
        isWebViewPaused = true
        super.onPause()
        evalJs("window.uaViewer && window.uaViewer.setPaused && window.uaViewer.setPaused(true);")
        if (::webView.isInitialized && !isWebViewDestroyed) {
            webView.onPause()
        }
    }

    override fun onResume() {
        super.onResume()
        isWebViewPaused = false
        if (::webView.isInitialized && !isWebViewDestroyed) {
            webView.onResume()
            evalJs("window.uaViewer && window.uaViewer.setPaused && window.uaViewer.setPaused(false);")
            pushVoiceStateToUi()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            C2Logger.w(TAG, "onTrimMemory(level=$level) -> notifying WebGL viewer")
            evalJs("window.uaViewer && window.uaViewer.handleMemoryPressure && window.uaViewer.handleMemoryPressure($level);")
        }
    }

    override fun onDestroy() {
        isWebViewDestroyed = true
        C2ForegroundService.onWakePhraseTriggered = null
        C2ForegroundService.onToggleLiveMuteRequested = null
        C2ForegroundService.onEndLiveRequested = null
        liveClient.release()
        audioEngine.release()
        abandonAudioFocus()
        if (::webView.isInitialized) {
            runCatching {
                webView.evaluateJavascript("window.uaViewer && window.uaViewer.dispose && window.uaViewer.dispose();", null)
                webView.stopLoading()
                webView.removeJavascriptInterface("AndroidBridge")
                rootContainer.removeView(webView)
                webView.destroy()
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "C2MainActivity"
    }
}
