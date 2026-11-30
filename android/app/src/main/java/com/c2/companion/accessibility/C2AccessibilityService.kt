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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume

data class ScreenElement(
    val index: Int,
    val label: String,
    val className: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val centerX: Int,
    val centerY: Int,
    val bounds: Rect,
)

data class GestureOutcome(
    val ok: Boolean,
    val screenMutated: Boolean,
    val message: String,
    val foregroundPackage: String? = null,
)

class C2AccessibilityService : AccessibilityService() {

    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Event-driven architecture: we read trees on demand rather than allocating continuously.
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { screenshotExecutor.shutdownNow() }
        super.onDestroy()
    }

    fun getCurrentPackageName(): String? {
        return runCatching {
            val ownPkg = packageName
            windows.orEmpty()
                .firstOrNull { win ->
                    val root = win.root
                    val pkg = root?.packageName?.toString()
                    pkg != null && pkg != ownPkg && pkg != "com.android.systemui"
                }?.root?.packageName?.toString()
                ?: rootInActiveWindow?.packageName?.toString()
        }.getOrNull()
    }

    fun captureScreenElements(maxNodes: Int = 320): Pair<String?, List<ScreenElement>> {
        val ownPkg = packageName
        val chosenRoot = runCatching {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() != ownPkg) {
                active
            } else {
                windows.orEmpty()
                    .mapNotNull { it.root }
                    .firstOrNull { it.packageName?.toString() != ownPkg }
                    ?: active
            }
        }.getOrNull() ?: return Pair(null, emptyList())

        val pkg = chosenRoot.packageName?.toString()
        val results = mutableListOf<ScreenElement>()
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_TREE_DEPTH || results.size >= maxNodes) return
            node.getBoundsInScreen(rect)
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.trim().orEmpty()
            } else ""
            val label = text.ifEmpty { desc }.ifEmpty { hint }
            val useful = node.isClickable || node.isEditable || node.isScrollable ||
                node.isCheckable || label.isNotEmpty()
            if (useful && !rect.isEmpty && rect.width() > 4 && rect.height() > 4) {
                results += ScreenElement(
                    index = results.size + 1,
                    label = SecretPatterns.redact(label.take(120)),
                    className = node.className?.toString()?.substringAfterLast('.') ?: "View",
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                    checked = if (node.isCheckable) node.isChecked else null,
                    centerX = rect.centerX(),
                    centerY = rect.centerY(),
                    bounds = Rect(rect),
                )
            }
            for (i in 0 until node.childCount) {
                if (results.size >= maxNodes) break
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(chosenRoot, 0)
        return Pair(pkg, results)
    }

    fun computeScreenSignature(): String {
        val (pkg, elements) = captureScreenElements(120)
        return buildString {
            append(pkg.orEmpty())
            append('|')
            append(elements.size)
            append('|')
            elements.take(25).forEach { e ->
                append(e.label.take(24))
                append('@')
                append(e.centerX)
                append(',')
                append(e.centerY)
                append(';')
            }
        }
    }

    suspend fun tapAt(x: Float, y: Float): GestureOutcome {
        val beforeSig = computeScreenSignature()
        val ok = dispatchStroke(
            Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) },
            durationMs = 60L,
        )
        if (!ok) return GestureOutcome(false, false, "Tap gesture rejected by Android OS.", getCurrentPackageName())
        delay(VERIFY_SETTLE_MS)
        val afterSig = computeScreenSignature()
        val mutated = beforeSig != afterSig
        return GestureOutcome(
            ok = true,
            screenMutated = mutated,
            message = if (mutated) "Tap executed at (${x.toInt()}, ${y.toInt()}) and UI updated."
            else "Tap dispatched at (${x.toInt()}, ${y.toInt()}); screen signature unchanged.",
            foregroundPackage = getCurrentPackageName(),
        )
    }

    suspend fun doubleTapAt(x: Float, y: Float): GestureOutcome {
        val first = tapAt(x, y)
        if (!first.ok) return first
        delay(80L)
        return tapAt(x, y)
    }

    suspend fun longPressAt(x: Float, y: Float, durationMs: Long = 650L): GestureOutcome {
        val beforeSig = computeScreenSignature()
        val ok = dispatchStroke(
            Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) },
            durationMs = durationMs.coerceIn(450L, 1500L),
        )
        if (!ok) return GestureOutcome(false, false, "Long-press rejected by OS.", getCurrentPackageName())
        delay(VERIFY_SETTLE_MS)
        val mutated = beforeSig != computeScreenSignature()
        return GestureOutcome(
            ok = true,
            screenMutated = mutated,
            message = if (mutated) "Long-press at (${x.toInt()}, ${y.toInt()}) changed screen."
            else "Long-press at (${x.toInt()}, ${y.toInt()}) completed.",
            foregroundPackage = getCurrentPackageName(),
        )
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): GestureOutcome {
        val beforeSig = computeScreenSignature()
        val ok = dispatchStroke(
            Path().apply {
                moveTo(x1.coerceAtLeast(1f), y1.coerceAtLeast(1f))
                lineTo(x2.coerceAtLeast(1f), y2.coerceAtLeast(1f))
            },
            durationMs = durationMs.coerceIn(120L, 1200L),
        )
        if (!ok) return GestureOutcome(false, false, "Swipe gesture rejected.", getCurrentPackageName())
        delay(VERIFY_SETTLE_MS)
        val mutated = beforeSig != computeScreenSignature()
        return GestureOutcome(
            ok = true,
            screenMutated = mutated,
            message = if (mutated) "Swipe completed and UI changed." else "Swipe completed (content unchanged/end of list).",
            foregroundPackage = getCurrentPackageName(),
        )
    }

    suspend fun scrollScreen(direction: String): GestureOutcome {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val top = dm.heightPixels * 0.25f
        val bottom = dm.heightPixels * 0.78f
        return when (direction.lowercase().trim()) {
            "up" -> swipe(cx, top, cx, bottom, 340L)
            "left" -> swipe(dm.widthPixels * 0.85f, dm.heightPixels / 2f, dm.widthPixels * 0.15f, dm.heightPixels / 2f, 320L)
            "right" -> swipe(dm.widthPixels * 0.15f, dm.heightPixels / 2f, dm.widthPixels * 0.85f, dm.heightPixels / 2f, 320L)
            else -> swipe(cx, bottom, cx, top, 340L)
        }
    }

    suspend fun typeIntoFocusedOrIndex(text: String, elementIndex: Int? = null): GestureOutcome {
        val root = rootInActiveWindow ?: return GestureOutcome(false, false, "No active window.")
        val targetNode = if (elementIndex != null) {
            val (_, elements) = captureScreenElements()
            val match = elements.firstOrNull { it.index == elementIndex }
            if (match != null) findNodeByBounds(root, match.bounds) else null
        } else {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
        } ?: return GestureOutcome(false, false, "No editable text field found. Tap it or provide element index.")

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        delay(200L)
        return GestureOutcome(
            ok = ok,
            screenMutated = ok,
            message = if (ok) "Text entered successfully." else "Target field rejected ACTION_SET_TEXT.",
            foregroundPackage = root.packageName?.toString(),
        )
    }

    fun pressEnterAction(): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else {
            focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    fun pressHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun pressBackAction(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun openNotificationsPanel(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    suspend fun captureScreenshotBitmap(): Bitmap? = withContext(Dispatchers.Main) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext null
        suspendCancellableCoroutine { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hw = screenshot.hardwareBuffer
                        val bmp = runCatching {
                            Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                        }.getOrNull()
                        hw.close()
                        if (cont.isActive) cont.resume(bmp)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findNodeByBounds(node: AccessibilityNodeInfo?, target: Rect, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_TREE_DEPTH) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect == target && (node.isEditable || node.isFocusable)) return node
        for (i in 0 until node.childCount) {
            val found = findNodeByBounds(node.getChild(i), target, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private suspend fun dispatchStroke(path: Path, durationMs: Long): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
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
    }

    companion object {
        @Volatile
        var instance: C2AccessibilityService? = null
            private set

        private const val MAX_TREE_DEPTH = 45
        private const val VERIFY_SETTLE_MS = 450L
    }
}
