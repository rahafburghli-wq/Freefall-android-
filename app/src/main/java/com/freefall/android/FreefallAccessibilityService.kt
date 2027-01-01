package com.freefall.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/**
 * User-enabled Android accessibility bridge.
 * Password nodes and their descendants are never read or included in AX results.
 */
class FreefallAccessibilityService : AccessibilityService() {
    private val table = linkedMapOf<Int, AccessibilityNodeInfo>()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        clearTable()
        super.onDestroy()
    }

    fun queryElements(queryId: String, connection: FreefallConnection) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { queryElements(queryId, connection) }
            return
        }
        val result = JSONArray()
        clearTable()
        var truncated = false
        val root = rootInActiveWindow
        if (root != null) {
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
            queue.add(AccessibilityNodeInfo.obtain(root) to "")
            root.recycleCompat()
            var n = 1
            var visited = 0
            while (queue.isNotEmpty() && visited < MAX_NODES && n <= MAX_TABLE) {
                val (node, parentName) = queue.removeFirst()
                visited++
                try {
                    if (isPasswordNode(node)) continue
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    val visible = node.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0
                    val label = safeLabel(node)
                    val role = roleFor(node)
                    if (visible && (label.isNotBlank() || isActionable(node))) {
                        val frameW = FreefallRuntime.frameWidth.coerceAtLeast(1)
                        val frameH = FreefallRuntime.frameHeight.coerceAtLeast(1)
                        val screenW = FreefallRuntime.screenWidth.coerceAtLeast(1)
                        val screenH = FreefallRuntime.screenHeight.coerceAtLeast(1)
                        val sx = frameW.toDouble() / screenW
                        val sy = frameH.toDouble() / screenH
                        val item = JSONObject()
                            .put("n", n)
                            .put("role", role)
                            .put("enabled", node.isEnabled)
                            .put("x", (bounds.left * sx).toInt())
                            .put("y", (bounds.top * sy).toInt())
                            .put("w", max(1, (bounds.width() * sx).toInt()))
                            .put("h", max(1, (bounds.height() * sy).toInt()))
                        if (label.isNotBlank()) item.put("title", label.take(160))
                        if (node.hintText?.isNotBlank() == true && !node.isEditable) {
                            item.put("placeholder", node.hintText.toString().take(120))
                        }
                        if (parentName.isNotBlank() && label.isBlank()) item.put("ancestor", parentName.take(120))
                        result.put(item)
                        table[n] = AccessibilityNodeInfo.obtain(node)
                        n++
                    }
                    val nextParentName = label.ifBlank { parentName }
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        // Never descend through a password field, even if a vendor exposes children.
                        if (isPasswordNode(child)) {
                            child.recycleCompat()
                        } else {
                            queue.add(AccessibilityNodeInfo.obtain(child) to nextParentName)
                            child.recycleCompat()
                        }
                    }
                } finally {
                    node.recycleCompat()
                }
            }
            // Tell the brain this is a partial view if either traversal cap stopped the walk.
            truncated = queue.isNotEmpty()
            queue.forEach { it.first.recycleCompat() }
            queue.clear()
        }
        val width = FreefallRuntime.frameWidth
        val height = FreefallRuntime.frameHeight
        val tableId = "android_" + UUID.randomUUID().toString().replace("-", "").take(24)
        val windowsJson = visibleWindowRects(width, height)
        connection.sendAxElements(tableId, FreefallRuntime.frameSequence, width, height, result, truncated)
        connection.sendAxResult(queryId, result, width, height, windowsJson, tableId, truncated)
    }

    fun executeCommand(line: String, frameWidth: Int, frameHeight: Int, callback: (Boolean, String?) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { executeCommand(line, frameWidth, frameHeight, callback) }
            return
        }
        val cleaned = line.trim().removePrefix("- ").removePrefix("* ")
        try {
            when {
                cleaned.matches(Regex("(?i)^click\\s+#\\d+\\s*$")) -> {
                    val id = Regex("#(\\d+)").find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
                    callback(id != null && actOnElement(id, AccessibilityNodeInfo.ACTION_CLICK), if (id == null) "Invalid element id" else "Element click unavailable or stale")
                }
                cleaned.matches(Regex("(?i)^focus\\s+#\\d+\\s*$")) -> {
                    val id = Regex("#(\\d+)").find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
                    callback(id != null && actOnElement(id, AccessibilityNodeInfo.ACTION_FOCUS), if (id == null) "Invalid element id" else "Element focus unavailable or stale")
                }
                cleaned.matches(Regex("(?i)^press\\s+#\\d+\\s*$")) -> {
                    val id = Regex("#(\\d+)").find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
                    callback(id != null && actOnElement(id, AccessibilityNodeInfo.ACTION_CLICK), if (id == null) "Invalid element id" else "Element press unavailable or stale")
                }
                cleaned.matches(Regex("(?is)^type\\s+#\\d+\\s+(.+)$")) -> {
                    val m = Regex("(?is)^type\\s+#(\\d+)\\s+(.+)$").matchEntire(cleaned)
                    val id = m?.groupValues?.get(1)?.toIntOrNull()
                    val text = m?.groupValues?.get(2)?.let(::unquote)
                    callback(id != null && text != null && setNodeText(id, text), "Text entry failed. Check that the target is a visible, non-password text field.")
                }
                cleaned.matches(Regex("(?i)^click\\s+[-\\d.]+\\s+[-\\d.]+(?:\\s+left)?(?:\\s+x\\d+)?$")) -> {
                    val parts = cleaned.split(Regex("\\s+"))
                    val x = parts[1].toDouble()
                    val y = parts[2].toDouble()
                    val count = parts.firstOrNull { it.matches(Regex("(?i)x\\d+")) }?.drop(1)?.toIntOrNull()?.coerceIn(1, 3) ?: 1
                    tap(x, y, frameWidth, frameHeight, count, 90L, callback)
                }
                cleaned.matches(Regex("(?i)^double\\s+[-\\d.]+\\s+[-\\d.]+$")) -> {
                    val p = cleaned.split(Regex("\\s+")); tap(p[1].toDouble(), p[2].toDouble(), frameWidth, frameHeight, 2, 90L, callback)
                }
                cleaned.matches(Regex("(?i)^drag\\s+[-\\d.]+\\s+[-\\d.]+\\s+[-\\d.]+\\s+[-\\d.]+$")) -> {
                    val p = cleaned.split(Regex("\\s+")); swipe(p[1].toDouble(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble(), frameWidth, frameHeight, 450L, callback)
                }
                cleaned.matches(Regex("(?i)^scroll\\s+[-\\d.]+\\s+[-\\d.]+\\s+[-\\d.]+\\s+[-\\d.]+$")) -> {
                    val p = cleaned.split(Regex("\\s+")); val x = p[1].toDouble(); val y = p[2].toDouble()
                    val dx = p[3].toDouble(); val dy = p[4].toDouble()
                    // Freefall scroll deltas are content/wheel direction (positive Y = down).
                    // A touch gesture moves the finger in the opposite direction.
                    swipe(x, y, x - dx, y - dy, frameWidth, frameHeight, 500L, callback)
                }
                cleaned.matches(Regex("(?is)^type\\s+(.+)$")) -> {
                    val text = unquote(cleaned.replaceFirst(Regex("(?i)^type\\s+"), ""))
                    callback(setFocusedText(text), "Text entry failed. Focus a visible, non-password text field first.")
                }
                cleaned.matches(Regex("(?i)^press\\s+[a-z0-9_+ -]+$")) -> {
                    val key = cleaned.substringAfter(' ').trim().uppercase(Locale.ROOT)
                    val ok = when (key) {
                        "BACK", "ESC", "ESCAPE" -> performGlobalAction(GLOBAL_ACTION_BACK)
                        "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
                        "RECENTS", "APP_SWITCH" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                        "ENTER", "RETURN" -> {
                            val focused = findFocusedNode() ?: return callback(false, "No focused accessible control")
                            try {
                                if (Build.VERSION.SDK_INT >= 30) focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                                else focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            } finally { focused.recycleCompat() }
                        }
                        else -> false
                    }
                    callback(ok, if (ok) null else "Unsupported Android key: $key")
                }
                cleaned.startsWith("point ", true) || cleaned.startsWith("circle ", true) || cleaned.startsWith("arrow ", true) || cleaned.startsWith("highlight ", true) || cleaned.equals("clear", true) ->
                    callback(false, "Guide drawings are not rendered in this Android build yet")
                else -> callback(false, "Unsupported Android command: ${cleaned.take(100)}")
            }
        } catch (e: Exception) {
            callback(false, e.message ?: "Android action failed")
        }
    }

    /**
     * Returns null when the main-thread accessibility snapshot cannot be obtained
     * promptly. The capture service must withhold that frame instead of guessing
     * that no secure fields are on screen.
     */
    fun secretRectsForCapture(): List<Rect>? {
        if (Looper.myLooper() == Looper.getMainLooper()) return collectSecretRects()
        val result = AtomicReference<List<Rect>?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try { result.set(collectSecretRects()) }
            finally { latch.countDown() }
        }
        return if (latch.await(500, TimeUnit.MILLISECONDS)) result.get() else null
    }

    private fun collectSecretRects(): List<Rect>? {
        val rects = mutableListOf<Rect>()
        val visibleWindows = try { windows } catch (_: Exception) { return null }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        if (visibleWindows.isNotEmpty()) {
            // A null root means the window could not be inspected; do not assume it has no password field.
            for (window in visibleWindows) {
                val root = try { window.root } catch (_: Exception) { null } ?: run {
                    queue.forEach { it.recycleCompat() }
                    return null
                }
                queue.add(root)
            }
        } else {
            val root = rootInActiveWindow ?: return null
            queue.add(root)
        }
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            try {
                if (isPasswordNode(node)) {
                    val r = Rect(); node.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) rects.add(r)
                    continue
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    if (isPasswordNode(child)) {
                        val r = Rect(); child.getBoundsInScreen(r)
                        if (r.width() > 0 && r.height() > 0) rects.add(r)
                    } else queue.add(AccessibilityNodeInfo.obtain(child))
                    child.recycleCompat()
                }
            } finally { node.recycleCompat() }
        }
        if (queue.isNotEmpty()) {
            // The whole screen could not be inspected within the safety cap.
            queue.forEach { it.recycleCompat() }
            return null
        }
        return rects
    }

    private fun visibleWindowRects(frameW: Int, frameH: Int): JSONArray {
        val out = JSONArray()
        val screenW = FreefallRuntime.screenWidth.coerceAtLeast(1)
        val screenH = FreefallRuntime.screenHeight.coerceAtLeast(1)
        val fw = frameW.coerceAtLeast(1)
        val fh = frameH.coerceAtLeast(1)
        try {
            windows.forEach { window ->
                val bounds = Rect()
                window.getBoundsInScreen(bounds)
                if (bounds.width() > 0 && bounds.height() > 0) {
                    out.put(JSONArray()
                        .put((bounds.left.toDouble() * fw / screenW).toInt())
                        .put((bounds.top.toDouble() * fh / screenH).toInt())
                        .put((bounds.width().toDouble() * fw / screenW).toInt().coerceAtLeast(1))
                        .put((bounds.height().toDouble() * fh / screenH).toInt().coerceAtLeast(1)))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    private fun tap(x: Double, y: Double, frameW: Int, frameH: Int, count: Int, duration: Long, callback: (Boolean, String?) -> Unit) {
        val p = toScreen(x, y, frameW, frameH)
        val path = Path().apply { moveTo(p.first, p.second) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (count <= 1) callback(true, null) else tap(x, y, frameW, frameH, count - 1, duration, callback)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) { callback(false, "Tap gesture was cancelled") }
        }, null)
    }

    private fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, frameW: Int, frameH: Int, duration: Long, callback: (Boolean, String?) -> Unit) {
        val a = toScreen(x1, y1, frameW, frameH); val b = toScreen(x2, y2, frameW, frameH)
        val path = Path().apply { moveTo(a.first, a.second); lineTo(b.first, b.second) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration.coerceAtLeast(120))).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = callback(true, null)
            override fun onCancelled(gestureDescription: GestureDescription?) = callback(false, "Gesture was cancelled")
        }, null)
    }

    private fun toScreen(x: Double, y: Double, frameW: Int, frameH: Int): Pair<Float, Float> {
        val screenW = FreefallRuntime.screenWidth.coerceAtLeast(1)
        val screenH = FreefallRuntime.screenHeight.coerceAtLeast(1)
        val fw = frameW.coerceAtLeast(1); val fh = frameH.coerceAtLeast(1)
        return Pair((x * screenW / fw).toFloat().coerceIn(0f, screenW.toFloat()), (y * screenH / fh).toFloat().coerceIn(0f, screenH.toFloat()))
    }

    private fun actOnElement(id: Int, action: Int): Boolean {
        val node = table[id] ?: return false
        if (!node.refresh() || isPasswordNode(node) || !node.isVisibleToUser) return false
        return node.performAction(action)
    }

    private fun setNodeText(id: Int, text: String): Boolean {
        val node = table[id] ?: return false
        if (!node.refresh() || isPasswordNode(node) || !node.isEditable) return false
        return setText(node, text)
    }

    private fun setFocusedText(text: String): Boolean {
        val node = findFocusedNode() ?: return false
        return try { if (isPasswordNode(node) || !node.isEditable) false else setText(node, text) }
        finally { node.recycleCompat() }
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (text.length > 2000 || text.any { it == '\u0000' }) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFocusedNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val found = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        root.recycleCompat()
        return found
    }

    private fun safeLabel(node: AccessibilityNodeInfo): String {
        if (isPasswordNode(node)) return ""
        return sequenceOf(node.contentDescription, node.text.takeUnless { node.isEditable }, node.hintText)
            .mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotBlank) }
            .firstOrNull()?.take(160) ?: ""
    }

    private fun roleFor(node: AccessibilityNodeInfo): String = when {
        node.isCheckable -> "checkbox"
        node.isEditable -> "textfield"
        node.isClickable -> "button"
        node.className?.toString()?.contains("Image", true) == true -> "image"
        node.className?.toString()?.contains("Text", true) == true -> "text"
        else -> node.className?.toString()?.substringAfterLast('.')?.lowercase(Locale.ROOT) ?: "element"
    }

    private fun isActionable(node: AccessibilityNodeInfo): Boolean = node.isClickable || node.isFocusable || node.isEditable || node.isCheckable

    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val cls = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
        return cls.contains("password") || cls.contains("secure")
    }

    private fun clearTable() {
        table.values.forEach { it.recycleCompat() }
        table.clear()
    }

    private fun unquote(value: String): String {
        val s = value.trim()
        if (s.length >= 2 && s.first() == '"' && s.last() == '"') {
            return s.substring(1, s.length - 1).replace("\\n", "\n").replace("\\t", "\t").replace("\\\"", "\"").replace("\\\\", "\\")
        }
        return s
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.recycleCompat() { recycle() }

    companion object {
        @Volatile var instance: FreefallAccessibilityService? = null
            private set
        private const val MAX_NODES = 1200
        private const val MAX_TABLE = 150
    }
}
