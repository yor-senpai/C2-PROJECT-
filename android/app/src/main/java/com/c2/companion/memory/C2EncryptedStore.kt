package com.c2.companion.memory

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.VoiceMode
import java.security.SecureRandom

interface KeyValueStore {
    fun getString(key: String, default: String = ""): String
    fun putString(key: String, value: String)
    fun getBoolean(key: String, default: Boolean = false): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getFloat(key: String, default: Float = 1.0f): Float
    fun putFloat(key: String, value: Float)
    fun contains(key: String): Boolean
    fun remove(key: String)
}

class InMemoryKeyValueStore : KeyValueStore {
    private val strings = mutableMapOf<String, String>()
    private val booleans = mutableMapOf<String, Boolean>()
    private val floats = mutableMapOf<String, Float>()

    override fun getString(key: String, default: String): String = strings[key] ?: default
    override fun putString(key: String, value: String) {
        strings[key] = value
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = booleans[key] ?: default
    override fun putBoolean(key: String, value: Boolean) {
        booleans[key] = value
    }

    override fun getFloat(key: String, default: Float): Float = floats[key] ?: default
    override fun putFloat(key: String, value: Float) {
        floats[key] = value
    }

    override fun contains(key: String): Boolean {
        return strings.containsKey(key) || booleans.containsKey(key) || floats.containsKey(key)
    }

    override fun remove(key: String) {
        strings.remove(key)
        booleans.remove(key)
        floats.remove(key)
    }
}

class C2EncryptedStore(context: Context) : KeyValueStore {
    val isHardwareEncrypted: Boolean
    val storageWarning: String?

    private val prefs: SharedPreferences

    init {
        var warning: String? = null
        var encrypted = false
        prefs = runCatching {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context.applicationContext,
                PREF_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            ).also { encrypted = true }
        }.getOrElse { err ->
            warning = "Android Keystore unavailable (${err.javaClass.simpleName}); using app-private storage."
            context.applicationContext.getSharedPreferences("${PREF_NAME}_private", Context.MODE_PRIVATE)
        }
        isHardwareEncrypted = encrypted
        storageWarning = warning

        // Safely clean obsolete dual-key/rotation entries without touching Primary Key or user data
        purgeObsoleteKeyEntries(this)
    }

    override fun getString(key: String, default: String): String = prefs.getString(key, default) ?: default
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getFloat(key: String, default: Float): Float = prefs.getFloat(key, default)
    override fun putFloat(key: String, value: Float) {
        prefs.edit().putFloat(key, value).apply()
    }

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    fun getPrimaryApiKey(): String = getString(KEY_API_KEY, "").trim()
    fun setPrimaryApiKey(value: String) = putString(KEY_API_KEY, value.trim())

    fun getApiKey(): String = getPrimaryApiKey()
    fun setApiKey(value: String) = setPrimaryApiKey(value)

    fun getModel(): String = getString(KEY_MODEL, C2Defaults.DEFAULT_CHAT_MODEL).ifBlank { C2Defaults.DEFAULT_CHAT_MODEL }
    fun setModel(value: String) = putString(KEY_MODEL, value.trim())

    fun getFallbackModel(): String = getString(KEY_FALLBACK_MODEL, C2Defaults.FALLBACK_CHAT_MODEL).ifBlank { C2Defaults.FALLBACK_CHAT_MODEL }
    fun setFallbackModel(value: String) = putString(KEY_FALLBACK_MODEL, value.trim())

    fun getTtsModel(): String = getString(KEY_TTS_MODEL, C2Defaults.DEFAULT_TTS_MODEL).ifBlank { C2Defaults.DEFAULT_TTS_MODEL }
    fun setTtsModel(value: String) = putString(KEY_TTS_MODEL, value.trim())

    fun getLiveModel(): String = getString(KEY_LIVE_MODEL, C2Defaults.DEFAULT_LIVE_MODEL).ifBlank { C2Defaults.DEFAULT_LIVE_MODEL }
    fun setLiveModel(value: String) = putString(KEY_LIVE_MODEL, value.trim())

    fun getLiveVoice(): String = getString(KEY_LIVE_VOICE, C2Defaults.DEFAULT_LIVE_VOICE).ifBlank { C2Defaults.DEFAULT_LIVE_VOICE }
    fun setLiveVoice(value: String) = putString(KEY_LIVE_VOICE, value.trim())

    fun getTtsSpeed(): Float = getFloat(KEY_TTS_SPEED, 1.0f).coerceIn(0.75f, 1.50f)
    fun setTtsSpeed(speed: Float) = putFloat(KEY_TTS_SPEED, speed.coerceIn(0.75f, 1.50f))

    fun getPreferredLanguage(): String = getString(KEY_LANG, "hinglish").ifBlank { "hinglish" }
    fun setPreferredLanguage(lang: String) = putString(KEY_LANG, lang.trim())

    fun getSoundEffectsEnabled(): Boolean = getBoolean(KEY_SOUNDS, true)
    fun setSoundEffectsEnabled(enabled: Boolean) = putBoolean(KEY_SOUNDS, enabled)

    fun getAllowAndroidTtsFallback(): Boolean = getBoolean(KEY_ANDROID_TTS_FALLBACK, false)
    fun setAllowAndroidTtsFallback(enabled: Boolean) = putBoolean(KEY_ANDROID_TTS_FALLBACK, enabled)

    fun getUserTitle(): String = getString(KEY_USER_TITLE, "Master").ifBlank { "Master" }
    fun setUserTitle(title: String) = putString(KEY_USER_TITLE, title.trim().ifBlank { "Master" })

    fun getAvatarVideoEnabled(): Boolean = getBoolean(KEY_AVATAR_VIDEO, false)
    fun setAvatarVideoEnabled(enabled: Boolean) = putBoolean(KEY_AVATAR_VIDEO, enabled)

    fun getTouchBoundariesEnabled(): Boolean = getBoolean(KEY_TOUCH_BOUNDARIES, true)
    fun setTouchBoundariesEnabled(enabled: Boolean) = putBoolean(KEY_TOUCH_BOUNDARIES, enabled)

    fun getRestrictedUserPackages(): Set<String> {
        return getString(KEY_RESTRICTED_PKGS, "")
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun setRestrictedUserPackages(packagesCsv: String) {
        putString(KEY_RESTRICTED_PKGS, packagesCsv.trim())
    }

    fun getMcpEnabled(): Boolean = getBoolean(KEY_MCP_ENABLED, false)
    fun setMcpEnabled(enabled: Boolean) = putBoolean(KEY_MCP_ENABLED, enabled)

    fun getAllowHeadlessHighRiskMcp(): Boolean = getBoolean(KEY_MCP_HIGH_RISK, false)
    fun setAllowHeadlessHighRiskMcp(allowed: Boolean) = putBoolean(KEY_MCP_HIGH_RISK, allowed)

    fun getPerfMode(): String = getString(KEY_PERF_MODE, "AUTO").ifBlank { "AUTO" }
    fun setPerfMode(mode: String) = putString(KEY_PERF_MODE, mode.trim().uppercase())

    fun getOverlayEnabled(): Boolean = getBoolean(KEY_OVERLAY_ENABLED, false)
    fun setOverlayEnabled(enabled: Boolean) = putBoolean(KEY_OVERLAY_ENABLED, enabled)

    fun getWakeWordEnabled(): Boolean = getBoolean(KEY_WAKE_WORD_ENABLED, false)
    fun setWakeWordEnabled(enabled: Boolean) = putBoolean(KEY_WAKE_WORD_ENABLED, enabled)

    fun getBackgroundServiceEnabled(): Boolean = getBoolean(KEY_BG_SERVICE_ENABLED, false)
    fun setBackgroundServiceEnabled(enabled: Boolean) = putBoolean(KEY_BG_SERVICE_ENABLED, enabled)

    fun getVoiceMode(): VoiceMode {
        val raw = getString(KEY_VOICE_MODE, VoiceMode.TEXT_CHAT_TTS.name)
        return runCatching { VoiceMode.valueOf(raw) }.getOrDefault(VoiceMode.TEXT_CHAT_TTS)
    }

    fun setVoiceMode(mode: VoiceMode) = putString(KEY_VOICE_MODE, mode.name)

    fun getMcpToken(): String {
        val existing = getString(KEY_MCP_TOKEN, "")
        if (existing.isNotBlank()) return existing
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val generated = bytes.joinToString("") { "%02x".format(it) }
        putString(KEY_MCP_TOKEN, generated)
        return generated
    }

    companion object {
        private const val PREF_NAME = "c2_secure_vault"
        const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_model"
        private const val KEY_FALLBACK_MODEL = "gemini_fallback_model"
        private const val KEY_TTS_MODEL = "gemini_tts_model"
        private const val KEY_LIVE_MODEL = "gemini_live_model"
        private const val KEY_LIVE_VOICE = "gemini_live_voice"
        private const val KEY_TTS_SPEED = "tts_speed"
        private const val KEY_LANG = "preferred_language"
        private const val KEY_SOUNDS = "sound_effects_enabled"
        private const val KEY_ANDROID_TTS_FALLBACK = "allow_android_tts_fallback"
        private const val KEY_USER_TITLE = "user_title"
        private const val KEY_AVATAR_VIDEO = "avatar_video_enabled"
        private const val KEY_TOUCH_BOUNDARIES = "touch_boundaries_enabled"
        private const val KEY_RESTRICTED_PKGS = "restricted_user_packages"
        private const val KEY_MCP_ENABLED = "mcp_enabled"
        private const val KEY_MCP_HIGH_RISK = "mcp_allow_high_risk"
        private const val KEY_MCP_TOKEN = "mcp_bearer_token"
        private const val KEY_PERF_MODE = "perf_mode"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_BG_SERVICE_ENABLED = "bg_service_enabled"
        private const val KEY_VOICE_MODE = "voice_mode"

        private val OBSOLETE_KEYS = listOf(
            "gemini_backup_api_key",
            "gemini_active_slot",
            "backup_api_key",
            "fallback_api_key",
            "active_key_slot",
        )

        fun purgeObsoleteKeyEntries(store: KeyValueStore) {
            OBSOLETE_KEYS.forEach { legacy ->
                if (store.contains(legacy)) {
                    store.remove(legacy)
                }
            }
        }
    }
}
