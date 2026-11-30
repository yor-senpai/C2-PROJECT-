package com.c2.companion.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlin.coroutines.resume

@Serializable
data class UiElementSummary(
    val index: Int,
    val text: String,
    val contentDesc: String,
    val viewId: String,
    val className: String,
    val bounds: String,
    val centerX: Int,
    val centerY: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
)

@Serializable
data class ScreenPerception(
    val packageName: String,
    val elementCount: Int,
    val elements: List<UiElementSummary>,
    val treeHash: Int,
    val restricted: Boolean,
)

class C2AccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            _lastPackageName.value = pkg
            _lastEventTimeMs.value = System.currentTimeMillis()
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        _connected.value = false
        super.onDestroy()
    }

    fun perceiveScreen(maxNodes: Int = 80): ScreenPerception? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (RestrictedAppGate.isRestrictedPackage(pkg)) {
            return ScreenPerception(
                packageName = pkg,
                elementCount = 0,
                elements = emptyList(),
                treeHash = pkg.hashCode(),
                restricted = true,
            )
        }
        val list = mutableListOf<UiElementSummary>()
        collectNodes(root, list, maxNodes)
        val hash = list.fold(pkg.hashCode()) { acc, e -> 31 * acc + e.text.hashCode() + e.bounds.hashCode() }
        return ScreenPerception(
            packageName = pkg,
            elementCount = list.size,
            elements = list,
            treeHash = hash,
            restricted = false,
        )
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiElementSummary>,
        maxNodes: Int,
    ) {
        if (node == null || out.size >= maxNodes) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val isInteresting = text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable || node.isScrollable
        if (isInteresting && rect.width() > 0 && rect.height() > 0) {
            out.add(
                UiElementSummary(
                    index = out.size,
                    text = text.take(80),
                    contentDesc = desc.take(80),
                    viewId = node.viewIdResourceName.orEmpty().substringAfterLast('/'),
                    className = node.className?.toString().orEmpty().substringAfterLast('.'),
                    bounds = "[${rect.left},${rect.top},${rect.right},${rect.bottom}]",
                    centerX = rect.centerX(),
                    centerY = rect.centerY(),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                ),
            )
        }
        for (i in 0 until node.childCount) {
            if (out.size >= maxNodes) break
            collectNodes(node.getChild(i), out, maxNodes)
        }
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 50L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun doubleTap(x: Float, y: Float): Boolean {
        val first = tap(x, y, 40L)
        delay(80L)
        val second = tap(x, y, 40L)
        return first && second
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun scroll(direction: String): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        return when (direction.lowercase()) {
            "down", "next" -> swipe(cx, cy * 1.4f, cx, cy * 0.5f, 320L)
            "up", "prev" -> swipe(cx, cy * 0.5f, cx, cy * 1.4f, 320L)
            "left" -> swipe(cx * 1.5f, cy, cx * 0.4f, cy, 280L)
            "right" -> swipe(cx * 0.4f, cy, cx * 1.5f, cy, 280L)
            else -> false
        }
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun pressSystemKey(key: String): Boolean = when (key.lowercase()) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        else -> false
    }

    suspend fun verifyMutation(previousHash: Int?, timeoutMs: Long = 600L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val current = perceiveScreen(maxNodes = 40)
            if (previousHash != null && current != null && current.treeHash != previousHash) {
                return true
            }
            delay(60L)
        }
        return false
    }

    suspend fun captureBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hw = screenshot.hardwareBuffer
                        val bmp = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                        val soft = bmp?.copy(Bitmap.Config.ARGB_8888, false)
                        bmp?.recycle()
                        hw.close()
                        if (cont.isActive) cont.resume(soft)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val ok = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null,
            )
            if (!ok && cont.isActive) cont.resume(false)
        }

    companion object {
        @Volatile
        var instance: C2AccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        private val _lastPackageName = MutableStateFlow("")
        val lastPackageName: StateFlow<String> = _lastPackageName.asStateFlow()

        private val _lastEventTimeMs = MutableStateFlow(0L)
        val lastEventTimeMs: StateFlow<Long> = _lastEventTimeMs.asStateFlow()
    }
}
