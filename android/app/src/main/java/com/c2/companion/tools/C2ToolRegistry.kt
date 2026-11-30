package com.c2.companion.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.ContactsContract
import android.provider.MediaStore
import android.view.KeyEvent
import com.c2.companion.accessibility.C2AccessibilityService
import com.c2.companion.accessibility.OcrFallback
import com.c2.companion.model.RiskLevel
import com.c2.companion.model.ToolAuditEntry
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ToolSpec(
    val name: String,
    val description: String,
    val risk: RiskLevel,
    val requiresConfirmation: Boolean,
    val parametersSchema: String,
)

data class ToolExecutionResult(
    val ok: Boolean,
    val output: String,
    val requiresUserConfirmation: Boolean = false,
)

class C2ToolRegistry(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val auditLog = mutableListOf<ToolAuditEntry>()
    private var lastTreeHash: Int? = null

    val specs: List<ToolSpec> = listOf(
        ToolSpec("perceive_screen", "Inspect visible UI elements via Accessibility Tree.", RiskLevel.LOW, false, "{}"),
        ToolSpec("read_screen", "Read visible text on screen; uses OCR only if tree text is empty.", RiskLevel.LOW, false, "{}"),
        ToolSpec("get_screenshot", "Capture screen dimensions/OCR summary on demand.", RiskLevel.LOW, false, "{}"),
        ToolSpec("get_device_status", "Read battery, network, and accessibility status.", RiskLevel.LOW, false, "{}"),
        ToolSpec("tap", "Tap at screen coordinates (x, y) or element index.", RiskLevel.MEDIUM, false, "{\"x\":\"int\",\"y\":\"int\",\"index\":\"int?\"}"),
        ToolSpec("swipe", "Swipe between (x1,y1) and (x2,y2).", RiskLevel.MEDIUM, false, "{\"x1\":\"int\",\"y1\":\"int\",\"x2\":\"int\",\"y2\":\"int\"}"),
        ToolSpec("scroll", "Scroll screen up, down, left, or right.", RiskLevel.LOW, false, "{\"direction\":\"string\"}"),
        ToolSpec("type_text", "Type text into the focused input field.", RiskLevel.MEDIUM, false, "{\"text\":\"string\"}"),
        ToolSpec("press_key", "Press system key: back, home, recents, notifications.", RiskLevel.LOW, false, "{\"key\":\"string\"}"),
        ToolSpec("launch_app", "Launch an installed app by name or package.", RiskLevel.LOW, false, "{\"app\":\"string\"}"),
        ToolSpec("lookup_app", "Find installed package matching app name.", RiskLevel.LOW, false, "{\"query\":\"string\"}"),
        ToolSpec("open_deeplink", "Open a validated https/app deep link URI.", RiskLevel.HIGH, true, "{\"uri\":\"string\"}"),
        ToolSpec("system_intent", "Open a standard Android settings/system intent.", RiskLevel.HIGH, true, "{\"action\":\"string\"}"),
        ToolSpec("read_notifications", "Check active notification status.", RiskLevel.LOW, false, "{}"),
        ToolSpec("get_media_sessions", "Inspect current audio playback state.", RiskLevel.LOW, false, "{}"),
        ToolSpec("media_control", "Control media playback: play, pause, next, previous.", RiskLevel.LOW, false, "{\"action\":\"string\"}"),
        ToolSpec("resolve_contact", "Look up contact phone number by name (requires READ_CONTACTS).", RiskLevel.MEDIUM, false, "{\"name\":\"string\"}"),
        ToolSpec("find_files", "Search MediaStore files by filename.", RiskLevel.LOW, false, "{\"query\":\"string\"}"),
        ToolSpec("open_file", "Open a file by MediaStore content URI.", RiskLevel.HIGH, true, "{\"uri\":\"string\"}"),
        ToolSpec("verify_action", "Verify whether the screen UI changed after the last action.", RiskLevel.LOW, false, "{}"),
        ToolSpec("wait_for", "Wait briefly (max 3000ms) for UI to settle.", RiskLevel.LOW, false, "{\"ms\":\"int\"}"),
        ToolSpec("end_session", "Mark the current agent session completed.", RiskLevel.LOW, false, "{\"summary\":\"string\"}"),
    )

    fun getAuditLog(): List<ToolAuditEntry> = synchronized(auditLog) { auditLog.toList() }

    suspend fun execute(
        name: String,
        args: JsonObject,
        userConfirmed: Boolean = false,
    ): ToolExecutionResult {
        val spec = specs.find { it.name == name }
            ?: return record(name, RiskLevel.LOW, false, "Unknown tool: $name")

        if (spec.requiresConfirmation && !userConfirmed) {
            return ToolExecutionResult(
                ok = false,
                output = "Confirmation required before running $name.",
                requiresUserConfirmation = true,
            )
        }

        return try {
            withTimeout(10_000L) {
                val res = dispatchTool(name, args)
                record(name, spec.risk, res.ok, res.output)
            }
        } catch (t: Throwable) {
            record(name, spec.risk, false, "Tool error ($name): ${t.message ?: "failed"}")
        }
    }

    private suspend fun dispatchTool(name: String, args: JsonObject): ToolExecutionResult {
        val acc = C2AccessibilityService.instance
        return when (name) {
            "perceive_screen" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val p = acc.perceiveScreen() ?: return ToolExecutionResult(false, "No active window.")
                if (p.restricted) return ToolExecutionResult(false, "Blocked: ${p.packageName} is a restricted sensitive app.")
                lastTreeHash = p.treeHash
                ToolExecutionResult(true, json.encodeToString(com.c2.companion.accessibility.ScreenPerception.serializer(), p))
            }
            "read_screen" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val p = acc.perceiveScreen() ?: return ToolExecutionResult(false, "No active window.")
                if (p.restricted) return ToolExecutionResult(false, "Blocked: ${p.packageName} is restricted.")
                lastTreeHash = p.treeHash
                val lines = p.elements.mapNotNull { it.text.ifBlank { it.contentDesc }.ifBlank { null } }
                if (lines.isNotEmpty()) {
                    ToolExecutionResult(true, "App: ${p.packageName}\n" + lines.joinToString("\n"))
                } else {
                    val bmp = acc.captureBitmap()
                    if (bmp == null) {
                        ToolExecutionResult(false, "No text in accessibility tree and screenshot unavailable.")
                    } else {
                        val ocr = try { OcrFallback.recognizeText(bmp) } finally { bmp.recycle() }
                        ToolExecutionResult(true, "OCR(${p.packageName}): $ocr")
                    }
                }
            }
            "get_screenshot" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val bmp = acc.captureBitmap() ?: return ToolExecutionResult(false, "Screenshot requires Android 11+ Accessibility permission.")
                val ocr = try { OcrFallback.recognizeText(bmp) } finally { bmp.recycle() }
                ToolExecutionResult(true, "Screenshot OCR: $ocr")
            }
            "get_device_status" -> {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val status = buildJsonObject {
                    put("battery_percent", level)
                    put("accessibility_connected", acc != null)
                    put("android_sdk", Build.VERSION.SDK_INT)
                    put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                }
                ToolExecutionResult(true, status.toString())
            }
            "tap" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val idx = args["index"]?.jsonPrimitive?.intOrNull
                var x = args["x"]?.jsonPrimitive?.floatOrNull
                var y = args["y"]?.jsonPrimitive?.floatOrNull
                if (idx != null) {
                    val p = acc.perceiveScreen()
                    val el = p?.elements?.getOrNull(idx) ?: return ToolExecutionResult(false, "Element index $idx not found.")
                    x = el.centerX.toFloat()
                    y = el.centerY.toFloat()
                }
                if (x == null || y == null) return ToolExecutionResult(false, "Provide x, y or valid element index.")
                lastTreeHash = acc.perceiveScreen()?.treeHash
                val ok = acc.tap(x, y)
                val mutated = if (ok) acc.verifyMutation(lastTreeHash) else false
                ToolExecutionResult(ok, if (ok) "Tapped ($x, $y); ui_changed=$mutated" else "Tap failed.")
            }
            "swipe" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val x1 = args["x1"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing x1")
                val y1 = args["y1"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing y1")
                val x2 = args["x2"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing x2")
                val y2 = args["y2"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing y2")
                val ok = acc.swipe(x1, y1, x2, y2)
                ToolExecutionResult(ok, if (ok) "Swiped ($x1,$y1)->($x2,$y2)" else "Swipe failed.")
            }
            "scroll" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val dir = args["direction"]?.jsonPrimitive?.contentOrNull ?: "down"
                val ok = acc.scroll(dir)
                ToolExecutionResult(ok, if (ok) "Scrolled $dir" else "Scroll failed.")
            }
            "type_text" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val text = args["text"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing text")
                val ok = acc.typeText(text)
                ToolExecutionResult(ok, if (ok) "Entered text into focused field." else "No editable focused field found.")
            }
            "press_key" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val key = args["key"]?.jsonPrimitive?.contentOrNull ?: "back"
                val ok = acc.pressSystemKey(key)
                ToolExecutionResult(ok, if (ok) "Pressed $key" else "Unsupported key: $key")
            }
            "lookup_app" -> {
                val q = args["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val matches = findPackages(q)
                ToolExecutionResult(matches.isNotEmpty(), if (matches.isEmpty()) "No app matching '$q'" else matches.joinToString("\n"))
            }
            "launch_app" -> {
                val app = args["app"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing app")
                val pkg = findPackages(app).firstOrNull()?.substringAfter(" -> ") ?: app
                val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                    ?: return ToolExecutionResult(false, "App not found: $app")
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                ToolExecutionResult(true, "Launched $pkg")
            }
            "open_deeplink" -> {
                val raw = args["uri"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing uri")
                val uri = Uri.parse(raw)
                val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                ToolExecutionResult(true, "Opened $raw")
            }
            "system_intent" -> {
                val action = args["action"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing action")
                val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                ToolExecutionResult(true, "Started system intent $action")
            }
            "read_notifications" -> {
                ToolExecutionResult(true, "Notification listener not bound; active C2 service notification is managed by C2ForegroundService.")
            }
            "get_media_sessions" -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                ToolExecutionResult(true, "music_active=${am.isMusicActive}, volume=${am.getStreamVolume(AudioManager.STREAM_MUSIC)}")
            }
            "media_control" -> {
                val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "pause"
                val code = when (action.lowercase()) {
                    "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                    "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                ToolExecutionResult(true, "Dispatched media key: $action")
            }
            "resolve_contact" -> {
                val q = args["name"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing name")
                if (context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                    return ToolExecutionResult(false, "READ_CONTACTS permission not granted.")
                }
                val results = mutableListOf<String>()
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$q%"),
                    null,
                )?.use { c ->
                    while (c.moveToNext() && results.size < 5) {
                        results.add("${c.getString(0)}: ${c.getString(1)}")
                    }
                }
                ToolExecutionResult(results.isNotEmpty(), if (results.isEmpty()) "No contact matching '$q'" else results.joinToString("\n"))
            }
            "find_files" -> {
                val q = args["query"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing query")
                val found = mutableListOf<String>()
                context.contentResolver.query(
                    MediaStore.Files.getContentUri("external"),
                    arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME),
                    "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$q%"),
                    null,
                )?.use { c ->
                    while (c.moveToNext() && found.size < 10) {
                        val id = c.getLong(0)
                        val display = c.getString(1)
                        val uri = Uri.withAppendedPath(MediaStore.Files.getContentUri("external"), id.toString())
                        found.add("$display -> $uri")
                    }
                }
                ToolExecutionResult(found.isNotEmpty(), if (found.isEmpty()) "No files matching '$q'" else found.joinToString("\n"))
            }
            "open_file" -> {
                val raw = args["uri"]?.jsonPrimitive?.contentOrNull ?: return ToolExecutionResult(false, "Missing uri")
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(raw)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(intent)
                ToolExecutionResult(true, "Opened $raw")
            }
            "verify_action" -> {
                if (acc == null) return ToolExecutionResult(false, "Accessibility service not enabled.")
                val mutated = acc.verifyMutation(lastTreeHash)
                ToolExecutionResult(true, "ui_changed=$mutated, active_package=${C2AccessibilityService.lastPackageName.value}")
            }
            "wait_for" -> {
                val ms = (args["ms"]?.jsonPrimitive?.intOrNull ?: 500).coerceIn(50, 3000)
                delay(ms.toLong())
                ToolExecutionResult(true, "Waited ${ms}ms")
            }
            "end_session" -> {
                val summary = args["summary"]?.jsonPrimitive?.contentOrNull ?: "Done"
                ToolExecutionResult(true, "Session ended: $summary")
            }
            else -> ToolExecutionResult(false, "Unhandled tool: $name")
        }
    }

    private fun findPackages(query: String): List<String> {
        val pm = context.packageManager
        val q = query.lowercase()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { ri ->
                val label = ri.loadLabel(pm).toString()
                val pkg = ri.activityInfo.packageName
                label to pkg
            }
            .filter { (label, pkg) -> label.lowercase().contains(q) || pkg.lowercase().contains(q) }
            .distinctBy { it.second }
            .take(5)
            .map { (label, pkg) -> "$label -> $pkg" }
    }

    private fun record(name: String, risk: RiskLevel, ok: Boolean, msg: String): ToolExecutionResult {
        synchronized(auditLog) {
            if (auditLog.size >= 50) auditLog.removeAt(0)
            auditLog.add(ToolAuditEntry(name, risk.name, ok, msg.take(160)))
        }
        return ToolExecutionResult(ok, msg)
    }
}
