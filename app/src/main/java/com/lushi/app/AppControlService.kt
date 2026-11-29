package com.lushi.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class AppControlService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    @TargetApi(30)
    fun captureScreen(callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            callback(null)
            return
        }
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bitmap = try {
                        Bitmap.wrapHardwareBuffer(
                            result.hardwareBuffer,
                            result.colorSpace
                        )?.copy(Bitmap.Config.ARGB_8888, false)
                    } catch (_: Throwable) {
                        null
                    } finally {
                        result.hardwareBuffer.close()
                    }
                    callback(bitmap)
                }

                override fun onFailure(errorCode: Int) {
                    callback(null)
                }
            }
        )
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun scroll(forward: Boolean): Boolean {
        for (root in roots()) {
            val scrollable = findScrollable(root) ?: continue
            val action = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (scrollable.performAction(action)) return true
        }
        return swipe(forward)
    }

    fun tapAtFraction(fx: Float, fy: Float): Boolean {
        val metrics = resources.displayMetrics
        if (!fx.isFinite() || !fy.isFinite()) return false
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false

        return tapAt(
            (metrics.widthPixels - 1) * fx.coerceIn(0f, 1f),
            (metrics.heightPixels - 1) * fy.coerceIn(0f, 1f)
        )
    }

    private fun roots(): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val seenWindowIds = HashSet<Int>()

        try {
            val active = rootInActiveWindow
            if (active != null &&
                active.packageName?.toString() != packageName
            ) {
                result.add(active)
                seenWindowIds.add(active.windowId)
            }
        } catch (_: Throwable) {
        }

        try {
            for (window in windows) {
                if (!window.isActive && !window.isFocused) continue

                val root = try {
                    window.root
                } catch (_: Throwable) {
                    null
                } ?: continue

                if (root.packageName?.toString() == packageName) continue
                if (!seenWindowIds.add(root.windowId)) continue

                result.add(root)
            }
        } catch (_: Throwable) {
        }

        return result
    }

    fun tapText(query: String): Boolean = attemptTap(query)

    private fun normalized(input: String): String =
        input.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\p{M}]+"), " ")
            .trim()

    private fun findBestNode(
        query: String,
        requireEnabled: Boolean = false
    ): AccessibilityNodeInfo? = findBestNode(listOf(query), requireEnabled)

    private fun findBestNode(
        queries: List<String>,
        requireEnabled: Boolean = false
    ): AccessibilityNodeInfo? {
        val wanted = queries.map { normalized(it) }.filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return null

        val allRoots = roots()
        if (allRoots.isEmpty()) return null

        val metrics = resources.displayMetrics
        val screenBounds = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val screen = metrics.widthPixels.toLong() * metrics.heightPixels
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1000
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        for (root in allRoots) queue.add(root)

        var visited = 0
        while (queue.isNotEmpty() && visited < 6000) {
            val node = queue.removeFirst()
            visited++

            val label = normalized(
                (node.text?.toString() ?: "") + " " +
                    (node.contentDescription?.toString() ?: "")
            )

            if (label.isNotEmpty() && node.isVisibleToUser &&
                (!requireEnabled || node.isEnabled)
            ) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val onScreen = rect.width() > 1 &&
                    rect.height() > 1 &&
                    Rect.intersects(rect, screenBounds)

                if (onScreen) {
                    var score = 0
                    for (want in wanted) {
                        val candidate = when {
                            label == want -> 100
                            label.startsWith(want) -> 80
                            Regex("(^|\\s)" + Regex.escape(want) + "($|\\s)")
                                .containsMatchIn(label) -> 60
                            label.contains(want) &&
                                !label.contains("dis" + want) &&
                                !label.contains("un" + want) -> 40
                            else -> 0
                        }
                        if (candidate > score) score = candidate
                    }

                    if (score > 0) {
                        val area = rect.width().toLong() * rect.height().toLong()
                        val penalty = if (area > screen / 5) 40 else 0
                        val adjusted = score +
                            (if (node.isClickable) 15 else 0) -
                            penalty

                        if (adjusted > bestScore) {
                            bestScore = adjusted
                            best = node
                        }
                    }
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return best
    }

    private fun tapNode(target: AccessibilityNodeInfo): Boolean {
        var clickable: AccessibilityNodeInfo? = target
        var depth = 0
        while (clickable != null && depth < 12) {
            if (clickable.isVisibleToUser &&
                clickable.isEnabled &&
                clickable.isClickable &&
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return true
            }
            clickable = clickable.parent
            depth++
        }

        return if (target.isVisibleToUser && target.isEnabled) {
            tapNodeCenter(target)
        } else false
    }

    private fun attemptTap(query: String): Boolean {
        val target = findBestNode(query, requireEnabled = true) ?: return false
        return tapNode(target)
    }

    fun tapTextStrict(query: String): Boolean = attemptTap(query)

    fun tapFirstOf(queries: List<String>): Boolean {
        val target = findBestNode(queries, requireEnabled = true) ?: return false
        return tapNode(target)
    }

    fun hasText(query: String): Boolean = findBestNode(query) != null

    fun hasVisibleText(query: String): Boolean =
        findBestNode(query)?.isVisibleToUser == true

    fun hasVisiblePhoneNumber(number: String): Boolean {
        val expected = number.filter { it.isDigit() }
        if (expected.length < 7) return false

        val alternatives = setOf(
            expected,
            if (expected.startsWith("91") && expected.length == 12)
                expected.drop(2) else expected
        )

        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++

            if (node.isVisibleToUser) {
                val labels = listOfNotNull(
                    node.text?.toString(),
                    node.contentDescription?.toString()
                )

                for (label in labels) {
                    val visibleDigits = label.filter { it.isDigit() }
                    if (visibleDigits in alternatives) return true
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        return false
    }

    fun tapExactTextInActiveWindow(queries: List<String>): Boolean {
        val wanted = queries.map { normalized(it) }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return false

        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++
            if (node.isVisibleToUser) {
                val label = normalized(
                    (node.text?.toString() ?: "") + " " +
                        (node.contentDescription?.toString() ?: "")
                )
                if (label in wanted) {
                    var target: AccessibilityNodeInfo? = node
                    var depth = 0

                    while (target != null && depth < 12) {
                        if (!target.isVisibleToUser) return false
                        if (target.isEnabled &&
                            target.isClickable &&
                            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        ) {
                            return true
                        }
                        target = target.parent
                        depth++
                    }
                    return false
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    fun tapVerifiedCallButton(
        expectedPackage: String,
        number: String,
        queries: List<String>
    ): Boolean {
        if (expectedPackage.isBlank()) return false

        val expected = number.filter { it.isDigit() }
        if (expected.length < 7) return false

        val expectedCanonical =
            if (expected.startsWith("91") && expected.length == 12)
                expected.drop(2) else expected
        val alternatives = setOf(expected, expectedCanonical)
        val wanted = queries.map { normalized(it) }
            .filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return false

        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != expectedPackage) return false

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val numberNodes = ArrayList<AccessibilityNodeInfo>()
        val allNumberNodes = ArrayList<Pair<AccessibilityNodeInfo, String>>()
        val buttonNodes = ArrayList<AccessibilityNodeInfo>()
        var visited = 0

        while (queue.isNotEmpty() && visited < 3000) {
            val node = queue.removeFirst()
            visited++

            if (node.isVisibleToUser) {
                val labels = listOfNotNull(
                    node.text?.toString(),
                    node.contentDescription?.toString()
                )

                if (labels.any { label ->
                    label.filter { it.isDigit() } in alternatives
                }) {
                    numberNodes.add(node)
                }

                labels.map { label -> label.filter { it.isDigit() } }
                    .filter { it.length >= 7 }
                    .forEach { digits -> allNumberNodes.add(node to digits) }

                val label = normalized(
                    (node.text?.toString() ?: "") + " " +
                        (node.contentDescription?.toString() ?: "")
                )
                if (label in wanted) buttonNodes.add(node)
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        // Never act on a partially traversed accessibility tree.
        if (queue.isNotEmpty()) return false

        if (numberNodes.isEmpty() || buttonNodes.isEmpty()) return false

        fun ancestors(start: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val result = ArrayList<AccessibilityNodeInfo>()
            var current: AccessibilityNodeInfo? = start
            while (current != null && result.size < 13) {
                result.add(current)
                current = current.parent
            }
            return result
        }

        val numberPaths = numberNodes.map { ancestors(it) }

        for (buttonNode in buttonNodes) {
            val buttonPath = ancestors(buttonNode)
            val common = buttonPath.firstOrNull { candidate ->
                numberPaths.any { path -> path.any { it == candidate } }
            } ?: continue

            // Reject screen-level association: number and button must share
            // a smaller, visible container rather than only the whole window.
            if (common == root) continue

            val metrics = resources.displayMetrics
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) continue

            val screenArea = metrics.widthPixels.toLong() * metrics.heightPixels.toLong()
            val commonBounds = Rect()
            common.getBoundsInScreen(commonBounds)

            val commonArea = commonBounds.width().toLong() *
                commonBounds.height().toLong()

            if (commonBounds.width() <= 1 || commonBounds.height() <= 1 ||
                commonArea <= 0L || commonArea > screenArea * 3L / 4L
            ) continue

            val buttonBounds = Rect()
            buttonNode.getBoundsInScreen(buttonBounds)
            if (buttonBounds.width() <= 1 || buttonBounds.height() <= 1 ||
                !commonBounds.contains(buttonBounds)
            ) continue

            val numbersInContainer = allNumberNodes.mapNotNull { (numberNode, digits) ->
                val numberBounds = Rect()
                numberNode.getBoundsInScreen(numberBounds)
                if (numberBounds.width() <= 1 || numberBounds.height() <= 1 ||
                    !commonBounds.contains(numberBounds) ||
                    ancestors(numberNode).none { it == common }
                ) {
                    null
                } else if (digits.startsWith("91") && digits.length == 12) {
                    digits.drop(2)
                } else {
                    digits
                }
            }.toSet()

            if (numbersInContainer != setOf(expectedCanonical)) continue

            val currentRoot = rootInActiveWindow ?: return false
            if (currentRoot.packageName?.toString() != expectedPackage ||
                currentRoot.windowId != root.windowId
            ) return false

            // Refresh and recheck the original Call-labelled node.
            if (!buttonNode.refresh()) continue
            val refreshedButtonLabel = normalized(
                (buttonNode.text?.toString() ?: "") + " " +
                    (buttonNode.contentDescription?.toString() ?: "")
            )
            if (refreshedButtonLabel !in wanted) continue

            var target: AccessibilityNodeInfo? = buttonNode
            var depth = 0

            while (target != null && depth < 12 && target != common) {
                if (!target.isVisibleToUser) break

                // Reject stale nodes before attempting the call action.
                if (!target.refresh()) break

                // After refresh, the node must still belong to the
                // verified phone-number container.
                if (ancestors(target).none { it == common }) break

                val latestRoot = rootInActiveWindow ?: return false
                if (latestRoot.packageName?.toString() != expectedPackage ||
                    latestRoot.windowId != root.windowId
                ) return false

                if (target.isVisibleToUser && target.isEnabled && target.isClickable &&
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    return true
                }

                target = target.parent
                depth++
            }
        }

        return false
    }

    fun visibleLabelsInActiveWindow(limit: Int = 40): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val labels = LinkedHashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < 3000 && labels.size < limit) {
            val node = queue.removeFirst()
            visited++

            if (node.isVisibleToUser) {
                val raw = listOfNotNull(
                    node.text?.toString(),
                    node.contentDescription?.toString()
                ).map { it.trim() }.filter { it.isNotBlank() }.distinct()

                if (raw.isNotEmpty()) {
                    val label = raw.joinToString(" / ")
                        .replace(Regex("\\s+"), " ")
                        .replace(Regex("\\+?[0-9][0-9\\s().-]{6,}[0-9]"), "[number]")
                        .take(100)
                    val type = node.className?.toString()
                        ?.substringAfterLast('.').orEmpty()
                    val clickable = if (node.isClickable) " [clickable]" else ""
                    labels.add("$label ($type)$clickable")
                }
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        return labels.toList()
    }

    fun windowCount(): Int = try {
        windows.size
    } catch (_: Throwable) {
        0
    }

    fun longPressText(query: String): Boolean {
        val target = findBestNode(query) ?: return false
        if (!target.isVisibleToUser) return false

        val metrics = resources.displayMetrics
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false

        val rect = Rect()
        target.getBoundsInScreen(rect)

        val left = rect.left.coerceAtLeast(0)
        val top = rect.top.coerceAtLeast(0)
        val right = rect.right.coerceAtMost(metrics.widthPixels)
        val bottom = rect.bottom.coerceAtMost(metrics.heightPixels)

        if (right - left <= 1 || bottom - top <= 1) return false

        return longPressAt(
            (left + right) / 2f,
            (top + bottom) / 2f
        )
    }

    fun longPressAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false

        val metrics = resources.displayMetrics
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false
        if (!x.isFinite() || !y.isFinite()) return false
        if (x < 0f || y < 0f ||
            x >= metrics.widthPixels || y >= metrics.heightPixels
        ) return false

        return try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x, y)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 650))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    fun longPressCenter(): Boolean {
        val metrics = resources.displayMetrics
        return longPressAt(
            metrics.widthPixels / 2f,
            metrics.heightPixels / 2f
        )
    }

    fun activePackage(): String? {
        rootInActiveWindow?.packageName?.let { return it.toString() }
        return try {
            windows.firstOrNull { it.isActive }
                ?.root?.packageName?.toString()
        } catch (_: Throwable) {
            null
        }
    }

    fun tapFirstVideo(): Boolean {
        val allRoots = roots()
        for (root in allRoots) {
            val video = findVideoNode(root) ?: continue
            var target: AccessibilityNodeInfo? = video
            var depth = 0
            while (target != null && depth < 8) {
                if (target.isVisibleToUser &&
                    target.isEnabled &&
                    target.isClickable &&
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    return true
                }
                target = target.parent
                depth++
            }
            if (tapNodeCenter(video)) return true
        }
        return false
    }

    fun tapFirstClickable(): Boolean {
        for (root in roots()) {
            val node = findClickable(root, 0) ?: continue
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            if (tapNodeCenter(node)) return true
        }
        return false
    }

    fun tapCenter(): Boolean = tapAt(
        resources.displayMetrics.widthPixels / 2f,
        resources.displayMetrics.heightPixels / 2f
    )

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 24 ||
            !node.isVisibleToUser ||
            !node.isEnabled
        ) return false
        return try {
            val metrics = resources.displayMetrics
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false

            val rect = Rect()
            node.getBoundsInScreen(rect)

            val left = rect.left.coerceAtLeast(0)
            val top = rect.top.coerceAtLeast(0)
            val right = rect.right.coerceAtMost(metrics.widthPixels)
            val bottom = rect.bottom.coerceAtMost(metrics.heightPixels)

            if (right - left <= 1 || bottom - top <= 1) return false

            tapAt(
                (left + right) / 2f,
                (top + bottom) / 2f
            )
        } catch (_: Throwable) {
            false
        }
    }

    private fun tapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val metrics = resources.displayMetrics
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false
        if (!x.isFinite() || !y.isFinite()) return false
        if (x < 0f || y < 0f ||
            x >= metrics.widthPixels || y >= metrics.heightPixels
        ) return false

        return try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x, y)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    private fun swipe(forward: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        return try {
            val metrics = resources.displayMetrics
            if (metrics.widthPixels <= 1 || metrics.heightPixels <= 1) return false

            val x = (metrics.widthPixels - 1) / 2f
            val fromY: Float
            val toY: Float
            if (forward) {
                fromY = (metrics.heightPixels - 1) * 0.75f
                toY = (metrics.heightPixels - 1) * 0.30f
            } else {
                fromY = (metrics.heightPixels - 1) * 0.30f
                toY = (metrics.heightPixels - 1) * 0.75f
            }
            val path = Path().apply {
                moveTo(x, fromY)
                lineTo(x, toY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 350))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
            false
        }
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
        pending.addLast(node)
        var visited = 0
        val maxNodes = 3000
        val metrics = resources.displayMetrics
        val screen = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)

        while (pending.isNotEmpty() && visited < maxNodes) {
            val current = pending.removeFirst()
            visited++

            if (current.isScrollable && current.isEnabled && current.isVisibleToUser) {
                val bounds = Rect()
                current.getBoundsInScreen(bounds)
                if (Rect.intersects(bounds, screen)) return current
            }

            for (i in 0 until current.childCount) {
                val child = current.getChild(i) ?: continue
                pending.addLast(child)
            }
        }
        return null
    }

    private fun findClickable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (node.isClickable && node.isEnabled && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val metrics = resources.displayMetrics
            val screen = Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
            val onScreen = rect.width() > 1 &&
                rect.height() > 1 &&
                Rect.intersects(rect, screen)
            val cls = node.className?.toString() ?: ""
            val labelled = !node.text.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank()
            if (onScreen && (labelled || cls.contains("Button"))) return node
        }
        if (depth >= 12) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findClickable(child, depth + 1)
            if (found != null) return found
        }
        return null
    }
    private fun findVideoNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return findMatchingNode(node) { text ->
            Regex("\\d+:\\d+").containsMatchIn(text)
        } ?: findMatchingNode(node) { text ->
            text.contains("video", true)
        }
    }

    private fun findMatchingNode(
        node: AccessibilityNodeInfo,
        predicate: (String) -> Boolean
    ): AccessibilityNodeInfo? {
        val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
        pending.addLast(node)
        var visited = 0
        val maxNodes = 3000

        while (pending.isNotEmpty() && visited < maxNodes) {
            val current = pending.removeFirst()
            visited++

            val text = (current.text?.toString() ?: "") + " " +
                (current.contentDescription?.toString() ?: "")
            if (current.isVisibleToUser && predicate(text)) return current

            for (i in 0 until current.childCount) {
                val child = current.getChild(i) ?: continue
                pending.addLast(child)
            }
        }
        return null
    }

    companion object {
        @Volatile
        var instance: AppControlService? = null
            private set
    }
}
