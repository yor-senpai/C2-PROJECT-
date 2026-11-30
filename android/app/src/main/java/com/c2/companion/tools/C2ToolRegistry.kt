package com.c2.companion.tools

import android.Manifest
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.c2.companion.accessibility.C2AccessibilityService
import com.c2.companion.accessibility.OcrFallback
import com.c2.companion.accessibility.RestrictedAppGate
import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.agent.TurnTaint
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.RiskLevel
import com.c2.companion.notifications.C2NotificationListenerService
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.ZoneId

data class ToolSpec(
    val name: String,
    val description: String,
    val isWrite: Boolean,
    val risk: RiskLevel,
)

data class ToolExecutionResult(
    val ok: Boolean,
    val summary: String,
)

class C2ToolRegistry(
    private val context: Context,
    private val store: C2EncryptedStore,
    private val memoryRepo: C2MemoryRepository,
) {
    val specs: List<ToolSpec> = listOf(
        ToolSpec("read_screen", "Read active screen package and interactive UI elements via Accessibility.", false, RiskLevel.LOW),
        ToolSpec("perceive_screen", "Capture screenshot & run on-demand ML Kit OCR fallback when tree text is missing.", false, RiskLevel.LOW),
        ToolSpec("tap", "Tap by UI element index (#) or (x, y) pixel coordinate.", true, RiskLevel.MEDIUM),
        ToolSpec("double_tap", "Double-tap by UI element index or (x, y).", true, RiskLevel.MEDIUM),
        ToolSpec("long_press", "Long-press by UI element index or (x, y).", true, RiskLevel.MEDIUM),
        ToolSpec("swipe", "Swipe from (x1, y1) to (x2, y2).", true, RiskLevel.MEDIUM),
        ToolSpec("scroll", "Scroll screen ('up', 'down', 'left', 'right').", true, RiskLevel.MEDIUM),
        ToolSpec("type_text", "Enter text into focused or indexed editable field (alias set_value).", true, RiskLevel.MEDIUM),
        ToolSpec("set_value", "Set text inside indexed or focused editable field.", true, RiskLevel.MEDIUM),
        ToolSpec("press_back", "Press Android system Back.", true, RiskLevel.MEDIUM),
        ToolSpec("press_home", "Press Android Home.", true, RiskLevel.MEDIUM),
        ToolSpec("press_enter", "Submit/Enter on focused text field.", true, RiskLevel.MEDIUM),
        ToolSpec("open_notifications", "Expand notification shade.", true, RiskLevel.MEDIUM),
        ToolSpec("read_notifications", "Read non-sensitive active notification summaries if Notification Access is enabled.", false, RiskLevel.LOW),
        ToolSpec("clipboard", "Read or set device clipboard safely (`action`: 'get' or 'set', `text`).", true, RiskLevel.MEDIUM),
        ToolSpec("launch_app", "Open an installed app by app name or package (`app`).", true, RiskLevel.MEDIUM),
        ToolSpec("list_app_deeplinks", "Discover launcher/URI schemes handled by an installed package (`package_name`).", false, RiskLevel.LOW),
        ToolSpec("resolve_deeplink", "Check if a URI resolves on-device without opening it (`uri`).", false, RiskLevel.LOW),
        ToolSpec("open_deeplink", "Open a safe URI or web deep link (`uri`).", true, RiskLevel.HIGH),
        ToolSpec("system_intent", "Structured OS verb (`action`: set_alarm, set_timer, dial, compose_sms, add_calendar_event, share_text, navigate).", true, RiskLevel.HIGH),
        ToolSpec("resolve_contact", "Search saved contact phone numbers by name (`query`).", false, RiskLevel.LOW),
        ToolSpec("get_device_status", "Read battery %, network, RAM, Accessibility, and Notification listener status.", false, RiskLevel.LOW),
        ToolSpec("save_memory", "Save a user preference/fact (`category`, `key`, `value`).", false, RiskLevel.LOW),
    )

    fun riskFor(name: String, arguments: JsonObject? = null): RiskLevel {
        if (name == "system_intent") {
            val action = arguments?.get("action")?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            return when (action) {
                "set_alarm", "set_timer", "navigate", "add_calendar_event" -> RiskLevel.MEDIUM
                else -> RiskLevel.HIGH
            }
        }
        if (name == "clipboard") {
            val action = arguments?.get("action")?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            return if (action == "get" || action.isEmpty()) RiskLevel.LOW else RiskLevel.MEDIUM
        }
        if (name == "open_deeplink") {
            val uri = arguments?.get("uri")?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            return if (uri.startsWith("https://") || uri.startsWith("http://") || uri.startsWith("geo:")) {
                RiskLevel.MEDIUM
            } else {
                RiskLevel.HIGH
            }
        }
        return specs.firstOrNull { it.name == name }?.risk ?: RiskLevel.HIGH
    }

    fun isWriteTool(name: String, arguments: JsonObject? = null): Boolean {
        if (name == "clipboard") {
            val action = arguments?.get("action")?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            return action == "set"
        }
        return specs.firstOrNull { it.name == name }?.isWrite ?: true
    }

    fun promptDescriptionBlock(): String = buildString {
        appendLine("## Available Android Tools")
        appendLine("Respond with pure JSON when calling a tool: `{\"tool\":\"name\",\"arguments\":{...}}`")
        specs.forEach { t ->
            appendLine("- `${t.name}` [${t.risk}]: ${t.description}")
        }
    }.trim()

    fun mcpToolsJson(): JsonArray = buildJsonArray {
        specs.forEach { t ->
            add(buildJsonObject {
                put("name", t.name)
                put("description", t.description)
                put("risk", t.risk.name)
                put("isWrite", t.isWrite)
            })
        }
    }

    suspend fun execute(name: String, args: JsonObject): ToolExecutionResult {
        val userBlocked = store.getRestrictedUserPackages()
        return when (name) {
            "read_screen" -> readScreen(userBlocked)
            "perceive_screen" -> perceiveScreen(userBlocked)
            "tap" -> dispatchTap(args, userBlocked, mode = "single")
            "double_tap" -> dispatchTap(args, userBlocked, mode = "double")
            "long_press" -> dispatchTap(args, userBlocked, mode = "long")
            "swipe" -> dispatchSwipe(args, userBlocked)
            "scroll" -> dispatchScroll(args, userBlocked)
            "type_text", "set_value" -> typeText(args, userBlocked)
            "press_back" -> {
                val svc = C2AccessibilityService.instance
                    ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
                ToolExecutionResult(svc.pressBackAction(), "Pressed Back.")
            }
            "press_home" -> {
                val svc = C2AccessibilityService.instance
                    ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
                ToolExecutionResult(svc.pressHomeAction(), "Pressed Home.")
            }
            "press_enter" -> {
                val svc = C2AccessibilityService.instance
                    ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
                ToolExecutionResult(svc.pressEnterAction(), "Triggered IME Enter.")
            }
            "open_notifications" -> {
                val svc = C2AccessibilityService.instance
                    ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
                ToolExecutionResult(svc.openNotificationsPanel(), "Notification panel toggled.")
            }
            "read_notifications" -> readNotifications(userBlocked)
            "clipboard" -> handleClipboard(args)
            "launch_app" -> launchApp(args, userBlocked)
            "list_app_deeplinks" -> listAppDeeplinks(args)
            "resolve_deeplink" -> resolveDeeplink(args)
            "open_deeplink" -> openDeeplink(args, userBlocked)
            "system_intent" -> executeSystemIntent(args)
            "resolve_contact" -> resolveContact(args)
            "get_device_status" -> getDeviceStatus()
            "save_memory" -> saveMemory(args)
            else -> ToolExecutionResult(false, "Unknown tool '$name'.")
        }
    }

    private fun readScreen(userBlocked: Set<String>): ToolExecutionResult {
        val svc = C2AccessibilityService.instance
            ?: return ToolExecutionResult(false, "C2 Accessibility Service is disabled. Enable it in Settings -> Accessibility.")
        val (pkg, elements) = svc.captureScreenElements()
        RestrictedAppGate.guardReason(pkg, userBlocked)?.let { reason ->
            return ToolExecutionResult(false, reason)
        }
        val body = buildString {
            appendLine("Foreground package: ${pkg ?: "unknown"}")
            if (elements.isEmpty()) {
                appendLine("No interactive or labeled UI nodes found. You may call `perceive_screen` for on-demand OCR.")
            } else {
                elements.take(120).forEach { e ->
                    val flags = buildList {
                        if (e.clickable) add("tap")
                        if (e.editable) add("edit")
                        if (e.scrollable) add("scroll")
                        e.checked?.let { add(if (it) "checked" else "unchecked") }
                    }.joinToString(",")
                    appendLine("#${e.index} [${e.className}${if (flags.isNotEmpty()) ":$flags" else ""}] \"${e.label}\" @ (${e.centerX},${e.centerY})")
                }
            }
        }
        return ToolExecutionResult(true, TurnTaint.wrapUntrustedData("screen:${pkg ?: "unknown"}", body))
    }

    private suspend fun perceiveScreen(userBlocked: Set<String>): ToolExecutionResult {
        val svc = C2AccessibilityService.instance
            ?: return ToolExecutionResult(false, "C2 Accessibility Service is disabled.")
        val fg = svc.getCurrentPackageName()
        RestrictedAppGate.guardReason(fg, userBlocked)?.let { reason ->
            return ToolExecutionResult(false, reason)
        }
        val bmp = svc.captureScreenshotBitmap()
            ?: return ToolExecutionResult(false, "Screenshot requires Android 11+ or screen blocked (FLAG_SECURE).")
        val text = OcrFallback.recognizeText(bmp, recycleBitmapAfter = true)
        val cleanText = SecretPatterns.redact(text.ifBlank { "(No OCR text detected)" }.take(2400))
        return ToolExecutionResult(true, TurnTaint.wrapUntrustedData("ocr:${fg ?: "screen"}", cleanText))
    }

    private fun checkForegroundAllowed(svc: C2AccessibilityService, userBlocked: Set<String>): String? {
        return RestrictedAppGate.guardReason(svc.getCurrentPackageName(), userBlocked)
    }

    private suspend fun dispatchTap(args: JsonObject, userBlocked: Set<String>, mode: String): ToolExecutionResult {
        val svc = C2AccessibilityService.instance
            ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
        checkForegroundAllowed(svc, userBlocked)?.let { return ToolExecutionResult(false, it) }

        val idx = args["index"]?.jsonPrimitive?.intOrNull ?: args["som_id"]?.jsonPrimitive?.intOrNull
        var x = args["x"]?.jsonPrimitive?.floatOrNull
        var y = args["y"]?.jsonPrimitive?.floatOrNull
        if ((x == null || y == null) && idx != null) {
            val (_, list) = svc.captureScreenElements()
            val elem = list.firstOrNull { it.index == idx }
                ?: return ToolExecutionResult(false, "Element #$idx not found. Call read_screen first.")
            x = elem.centerX.toFloat()
            y = elem.centerY.toFloat()
        }
        if (x == null || y == null) {
            return ToolExecutionResult(false, "Provide element `index` or coordinates (`x`, `y`).")
        }
        val outcome = when (mode) {
            "double" -> svc.doubleTapAt(x, y)
            "long" -> svc.longPressAt(x, y)
            else -> svc.tapAt(x, y)
        }
        return ToolExecutionResult(outcome.ok, outcome.message)
    }

    private suspend fun dispatchSwipe(args: JsonObject, userBlocked: Set<String>): ToolExecutionResult {
        val svc = C2AccessibilityService.instance
            ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
        checkForegroundAllowed(svc, userBlocked)?.let { return ToolExecutionResult(false, it) }
        val x1 = args["x1"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing x1")
        val y1 = args["y1"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing y1")
        val x2 = args["x2"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing x2")
        val y2 = args["y2"]?.jsonPrimitive?.floatOrNull ?: return ToolExecutionResult(false, "Missing y2")
        val outcome = svc.swipe(x1, y1, x2, y2)
        return ToolExecutionResult(outcome.ok, outcome.message)
    }

    private suspend fun dispatchScroll(args: JsonObject, userBlocked: Set<String>): ToolExecutionResult {
        val svc = C2AccessibilityService.instance
            ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
        checkForegroundAllowed(svc, userBlocked)?.let { return ToolExecutionResult(false, it) }
        val dir = args["direction"]?.jsonPrimitive?.contentOrNull ?: "down"
        val outcome = svc.scrollScreen(dir)
        return ToolExecutionResult(outcome.ok, outcome.message)
    }

    private suspend fun typeText(args: JsonObject, userBlocked: Set<String>): ToolExecutionResult {
        val svc = C2AccessibilityService.instance
            ?: return ToolExecutionResult(false, "Accessibility service not enabled.")
        checkForegroundAllowed(svc, userBlocked)?.let { return ToolExecutionResult(false, it) }
        val text = args["text"]?.jsonPrimitive?.contentOrNull
            ?: args["value"]?.jsonPrimitive?.contentOrNull
            ?: return ToolExecutionResult(false, "Missing text.")
        if (SecretPatterns.containsSecret(text)) {
            return ToolExecutionResult(false, "Blocked: refusing to type secret/API-key token into UI field.")
        }
        val idx = args["index"]?.jsonPrimitive?.intOrNull ?: args["som_id"]?.jsonPrimitive?.intOrNull
        val outcome = svc.typeIntoFocusedOrIndex(text, idx)
        return ToolExecutionResult(outcome.ok, outcome.message)
    }

    private fun readNotifications(userBlocked: Set<String>): ToolExecutionResult {
        if (!C2NotificationListenerService.isPermissionGranted(context)) {
            return ToolExecutionResult(false, "Notification Access not granted. Enable 'C2' under Settings -> Notification access.")
        }
        val listener = C2NotificationListenerService.current
            ?: return ToolExecutionResult(false, "Notification listener is reconnecting; try again shortly.")
        val briefs = listener.readRecentBriefs(userBlocked)
        if (briefs.isEmpty()) return ToolExecutionResult(true, "No readable active notifications.")
        val formatted = briefs.joinToString("\n") { n ->
            "- [${n.appName}] ${n.title}: ${n.snippet}".trim()
        }
        return ToolExecutionResult(true, TurnTaint.wrapUntrustedData("notifications", formatted))
    }

    private fun handleClipboard(args: JsonObject): ToolExecutionResult {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ToolExecutionResult(false, "ClipboardManager unavailable.")
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
        return if (action == "set") {
            val txt = args["text"]?.jsonPrimitive?.contentOrNull
                ?: return ToolExecutionResult(false, "Provide `text` to copy.")
            if (SecretPatterns.containsSecret(txt)) {
                return ToolExecutionResult(false, "Blocked copying secret/key pattern to clipboard.")
            }
            cm.setPrimaryClip(ClipData.newPlainText("C2", txt))
            ToolExecutionResult(true, "Copied ${txt.length} chars to clipboard.")
        } else {
            val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            if (txt.isEmpty()) ToolExecutionResult(true, "Clipboard is empty.")
            else ToolExecutionResult(true, TurnTaint.wrapUntrustedData("clipboard", SecretPatterns.redact(txt.take(1200))))
        }
    }

    private fun launchApp(args: JsonObject, userBlocked: Set<String>): ToolExecutionResult {
        val query = args["app"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: args["package_name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Provide `app` name or package.")
        if (RestrictedAppGate.isRestrictedPackage(query, userBlocked)) {
            return ToolExecutionResult(false, RestrictedAppGate.guardReason(query, userBlocked)!!)
        }
        val pm = context.packageManager
        val directIntent = pm.getLaunchIntentForPackage(query)
        if (directIntent != null) {
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(directIntent)
            return ToolExecutionResult(true, "Launched $query.")
        }
        val apps = pm.getInstalledApplications(0)
        val matched = apps.firstOrNull { appInfo ->
            pm.getApplicationLabel(appInfo).toString().contains(query, ignoreCase = true)
        } ?: return ToolExecutionResult(false, "App matching '$query' is not installed.")
        RestrictedAppGate.guardReason(matched.packageName, userBlocked)?.let {
            return ToolExecutionResult(false, it)
        }
        val launchIntent = pm.getLaunchIntentForPackage(matched.packageName)
            ?: return ToolExecutionResult(false, "No launchable Activity found for ${matched.packageName}.")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return ToolExecutionResult(true, "Launched ${pm.getApplicationLabel(matched)} (${matched.packageName}).")
    }

    private fun listAppDeeplinks(args: JsonObject): ToolExecutionResult {
        val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Provide `package_name`.")
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW).apply {
            `package` = pkg
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val resolved = pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
        val names = resolved.mapNotNull { it.activityInfo?.name }.distinct().take(12)
        return ToolExecutionResult(
            true,
            "Package `$pkg` deep-link/view handlers (${names.size}): ${names.joinToString().ifBlank { "none advertised cleanly; try resolve_deeplink" }}",
        )
    }

    private fun resolveDeeplink(args: JsonObject): ToolExecutionResult {
        val uriStr = args["uri"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Provide `uri`.")
        if (RestrictedAppGate.isRestrictedUri(uriStr)) {
            return ToolExecutionResult(false, "Restricted payment/financial URI scheme blocked.")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr))
        val handlers = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return if (handlers.isEmpty()) {
            ToolExecutionResult(false, "No installed handler for `$uriStr`.")
        } else {
            val summary = handlers.take(5).joinToString {
                it.activityInfo.packageName
            }
            ToolExecutionResult(true, "URI `$uriStr` resolves cleanly to: $summary")
        }
    }

    private fun openDeeplink(args: JsonObject, userBlocked: Set<String>): ToolExecutionResult {
        val uriStr = args["uri"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Provide `uri`.")
        if (RestrictedAppGate.isRestrictedUri(uriStr)) {
            return ToolExecutionResult(false, "Blocked by Privacy Gate: payment/financial deep link.")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val info = intent.resolveActivityInfo(context.packageManager, PackageManager.MATCH_DEFAULT_ONLY)
            ?: return ToolExecutionResult(false, "Cannot open `$uriStr`: no handler installed.")
        RestrictedAppGate.guardReason(info.packageName, userBlocked)?.let {
            return ToolExecutionResult(false, it)
        }
        context.startActivity(intent)
        return ToolExecutionResult(true, "Opened deep link `$uriStr` (${info.packageName}).")
    }

    private fun executeSystemIntent(args: JsonObject): ToolExecutionResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim()
            ?: return ToolExecutionResult(false, "Missing system_intent `action`.")

        return runCatching {
            when (action) {
                "set_alarm" -> {
                    val h = args["hour"]?.jsonPrimitive?.intOrNull ?: return ToolExecutionResult(false, "Missing hour (0-23)")
                    val m = args["minute"]?.jsonPrimitive?.intOrNull ?: 0
                    val label = args["label"]?.jsonPrimitive?.contentOrNull ?: "C2 Alarm"
                    val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, h.coerceIn(0, 23))
                        putExtra(AlarmClock.EXTRA_MINUTES, m.coerceIn(0, 59))
                        putExtra(AlarmClock.EXTRA_MESSAGE, label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(i)
                    ToolExecutionResult(true, "Alarm set for %02d:%02d (%s).".format(h.coerceIn(0, 23), m.coerceIn(0, 59), label))
                }
                "set_timer" -> {
                    val secs = args["seconds"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 86400)
                        ?: return ToolExecutionResult(false, "Missing timer `seconds`")
                    val label = args["label"]?.jsonPrimitive?.contentOrNull ?: "C2 Timer"
                    val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, secs)
                        putExtra(AlarmClock.EXTRA_MESSAGE, label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(i)
                    ToolExecutionResult(true, "Timer started for ${secs}s ($label).")
                }
                "dial" -> {
                    val num = args["phone_number"]?.jsonPrimitive?.contentOrNull?.trim()
                        ?: return ToolExecutionResult(false, "Missing `phone_number`.")
                    val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(i)
                    ToolExecutionResult(true, "Opened phone dialer pre-filled with $num.")
                }
                "compose_sms" -> {
                    val num = args["phone_number"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val body = args["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$num")).apply {
                        putExtra("sms_body", body)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(i)
                    ToolExecutionResult(true, "Opened SMS composer draft for user confirmation.")
                }
                "add_calendar_event" -> {
                    val title = args["title"]?.jsonPrimitive?.contentOrNull?.ifBlank { "C2 Event" } ?: "C2 Event"
                    val startMs = parseIsoLocalMillis(args["start"]?.jsonPrimitive?.contentOrNull)
                    val endMs = parseIsoLocalMillis(args["end"]?.jsonPrimitive?.contentOrNull)
                    val i = Intent(Intent.ACTION_INSERT).apply {
                        data = CalendarContract.Events.CONTENT_URI
                        putExtra(CalendarContract.Events.TITLE, title)
                        args["location"]?.jsonPrimitive?.contentOrNull?.let {
                            putExtra(CalendarContract.Events.EVENT_LOCATION, it)
                        }
                        args["notes"]?.jsonPrimitive?.contentOrNull?.let {
                            putExtra(CalendarContract.Events.DESCRIPTION, it)
                        }
                        startMs?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
                        endMs?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(i)
                    ToolExecutionResult(true, "Opened calendar event draft '$title'.")
                }
                "share_text" -> {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull
                        ?: return ToolExecutionResult(false, "Missing `text` to share.")
                    val chooser = Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                            args["subject"]?.jsonPrimitive?.contentOrNull?.let {
                                putExtra(Intent.EXTRA_SUBJECT, it)
                            }
                        },
                        "Share via C2",
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(chooser)
                    ToolExecutionResult(true, "Opened Android Share sheet.")
                }
                "navigate" -> {
                    val dest = args["destination"]?.jsonPrimitive?.contentOrNull?.trim()
                        ?: return ToolExecutionResult(false, "Missing `destination`.")
                    val uri = Uri.parse("google.navigation:q=${Uri.encode(dest)}")
                    val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (mapIntent.resolveActivity(context.packageManager) != null) {
                        context.startActivity(mapIntent)
                        ToolExecutionResult(true, "Opened Maps navigation toward $dest.")
                    } else {
                        val geo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(geo)
                        ToolExecutionResult(true, "Opened map search for $dest.")
                    }
                }
                else -> ToolExecutionResult(false, "Unsupported system_intent '$action'.")
            }
        }.getOrElse { err ->
            ToolExecutionResult(false, "Intent failed (${err.javaClass.simpleName}): ${err.message}")
        }
    }

    private fun parseIsoLocalMillis(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            LocalDateTime.parse(raw.trim()).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }

    private fun resolveContact(args: JsonObject): ToolExecutionResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ToolExecutionResult(false, "READ_CONTACTS permission not granted yet. Enable it in C2 Settings -> Permissions.")
        }
        val q = args["query"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Provide contact `query` name.")
        val matches = mutableListOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$q%"),
            null,
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext() && matches.size < 8) {
                val n = cursor.getString(nameIdx).orEmpty()
                val num = cursor.getString(numIdx).orEmpty()
                if (n.isNotBlank() && num.isNotBlank()) matches += "$n: $num"
            }
        }
        return if (matches.isEmpty()) ToolExecutionResult(true, "No contacts found matching '$q'.")
        else ToolExecutionResult(true, matches.joinToString("\n"))
    }

    private fun getDeviceStatus(): ToolExecutionResult {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val netCaps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val online = netCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024 * 1024)
        val totalMb = memInfo.totalMem / (1024 * 1024)

        val a11yReady = C2AccessibilityService.instance != null
        val notifReady = C2NotificationListenerService.isPermissionGranted(context)
        val fgPkg = C2AccessibilityService.instance?.getCurrentPackageName() ?: "unknown"

        val status = "Battery: ${pct}% (charging=${plugged != 0}), Online: $online, " +
            "Device RAM: ${availMb}MB free / ${totalMb}MB total (lowMemory=${memInfo.lowMemory}), " +
            "Accessibility: ${if (a11yReady) "CONNECTED" else "DISABLED"}, " +
            "Notifications: ${if (notifReady) "GRANTED" else "DISABLED"}, ForegroundApp: $fgPkg"
        return ToolExecutionResult(true, status)
    }

    private fun saveMemory(args: JsonObject): ToolExecutionResult {
        val key = args["key"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Missing memory `key`.")
        val value = args["value"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolExecutionResult(false, "Missing memory `value`.")
        if (SecretPatterns.containsSecret(value) || SecretPatterns.containsSecret(key)) {
            return ToolExecutionResult(false, "Refused to store API key or secret inside companion memory.")
        }
        val cat = args["category"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "general" }
        val saved = memoryRepo.upsertMemory(cat, key, value)
        return ToolExecutionResult(true, "Saved memory: [${saved.category}] ${saved.key} = ${saved.value}")
    }
}
