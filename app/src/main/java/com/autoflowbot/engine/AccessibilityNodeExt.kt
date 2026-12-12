package com.autoflowbot.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

object AccessibilityNodeExt {

    fun collectSearchRoots(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindowIds = HashSet<Int>()
        val selfPkg = service.packageName

        service.rootInActiveWindow?.let { active ->
            if (active.packageName?.toString() != selfPkg) {
                runCatching { active.refresh() }
                roots.add(active)
                seenWindowIds.add(active.windowId)
            }
        }

        runCatching {
            service.windows?.forEach { window ->
                val root = window.root
                if (root != null &&
                    root.packageName?.toString() != selfPkg &&
                    seenWindowIds.add(root.windowId)
                ) {
                    runCatching { root.refresh() }
                    roots.add(root)
                }
            }
        }
        return roots
    }

    fun getActivePackageName(service: AccessibilityService): String {
        val direct = service.rootInActiveWindow?.packageName?.toString().orEmpty()
        if (direct.isNotEmpty()) return direct
        return collectSearchRoots(service)
            .firstOrNull { !it.packageName.isNullOrBlank() }
            ?.packageName?.toString().orEmpty()
    }

    fun findNodeByTextOptions(
        roots: List<AccessibilityNodeInfo>,
        pattern: String,
        index: Int = 0,
        exactOnly: Boolean = false,
        includeInvisible: Boolean = false
    ): AccessibilityNodeInfo? {
        val options = pattern.split("|")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (options.isEmpty()) return null

        val exactMatches = mutableListOf<AccessibilityNodeInfo>()
        val containsMatches = mutableListOf<AccessibilityNodeInfo>()

        for (root in roots) {
            traverse(root) { node ->
                if (!includeInvisible && !node.isVisibleToUser) return@traverse
                val viewId = node.viewIdResourceName?.lowercase().orEmpty()
                val isBrowserAddressBar = viewId.endsWith("url_bar") ||
                    viewId.endsWith("search_box_text") ||
                    viewId.endsWith("location_bar") ||
                    viewId.contains("omnibox")
                if (isBrowserAddressBar) return@traverse

                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val hintText = node.hintText?.toString()?.trim().orEmpty()

                val isExact = options.any { opt ->
                    text.equals(opt, ignoreCase = true) ||
                        desc.equals(opt, ignoreCase = true) ||
                        hintText.equals(opt, ignoreCase = true)
                }
                if (isExact) {
                    exactMatches.add(node)
                } else if (!exactOnly) {
                    val isContains = options.any { opt ->
                        if (opt.length <= 3) {
                            val wordRegex = Regex("\\b${Regex.escape(opt)}\\b", RegexOption.IGNORE_CASE)
                            wordRegex.containsMatchIn(text) ||
                                wordRegex.containsMatchIn(desc) ||
                                wordRegex.containsMatchIn(hintText)
                        } else {
                            text.contains(opt, ignoreCase = true) ||
                                desc.contains(opt, ignoreCase = true) ||
                                hintText.contains(opt, ignoreCase = true)
                        }
                    }
                    if (isContains) {
                        containsMatches.add(node)
                    }
                }
            }
        }

        val combined = if (exactMatches.isNotEmpty()) exactMatches else containsMatches
        val picked = if (index < 0) {
            combined.lastOrNull()
        } else {
            combined.getOrNull(index) ?: combined.firstOrNull()
        }
        if (picked == null && !includeInvisible) {
            return findNodeByTextOptions(
                roots = roots,
                pattern = pattern,
                index = index,
                exactOnly = exactOnly,
                includeInvisible = true
            )
        }
        return picked
    }

    fun findFirstByAnyViewId(
        roots: List<AccessibilityNodeInfo>,
        viewIds: List<String>
    ): AccessibilityNodeInfo? {
        for (viewId in viewIds) {
            val found = findNodeByViewId(roots, viewId, 0)
            if (found != null) return found
        }
        return null
    }

    suspend fun tapNodeCenter(
        service: AccessibilityService,
        node: AccessibilityNodeInfo
    ): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && rect.centerX() >= 0 && rect.centerY() >= 0) {
            return dispatchTap(service, rect.centerX(), rect.centerY())
        }
        return false
    }

    fun findNodeByViewId(
        roots: List<AccessibilityNodeInfo>,
        viewId: String,
        index: Int = 0
    ): AccessibilityNodeInfo? {
        if (viewId.contains("|")) {
            val parts = viewId.split("|").map { it.trim() }.filter { it.isNotEmpty() }
            for (part in parts) {
                val found = findNodeByViewId(roots, part, index)
                if (found != null) return found
            }
            return null
        }
        val matches = mutableListOf<AccessibilityNodeInfo>()
        for (root in roots) {
            val found = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull().orEmpty()
            if (found.isNotEmpty()) {
                matches.addAll(found.filter { it.isVisibleToUser })
                if (matches.isEmpty()) matches.addAll(found)
            } else {
                traverse(root) { node ->
                    if (node.viewIdResourceName == viewId) {
                        matches.add(node)
                    }
                }
            }
        }
        return matches.getOrNull(index) ?: matches.firstOrNull()
    }

    fun findEditableNode(
        roots: List<AccessibilityNodeInfo>,
        targetId: String?,
        hint: String? = null,
        index: Int = 0
    ): AccessibilityNodeInfo? {
        if (!targetId.isNullOrBlank()) {
            val byId = findNodeByViewId(roots, targetId, index)
            if (byId != null) {
                if (byId.isEditable) return byId
                var editableDescendant: AccessibilityNodeInfo? = null
                traverse(byId) { child ->
                    if (editableDescendant == null && child.isEditable) {
                        editableDescendant = child
                    }
                }
                return editableDescendant ?: byId
            }
            return null
        }

        val editableNodes = mutableListOf<AccessibilityNodeInfo>()
        for (root in roots) {
            traverse(root) { node ->
                if (!node.isVisibleToUser) return@traverse
                val viewId = node.viewIdResourceName?.lowercase().orEmpty()
                val isBrowserAddressBar = viewId.endsWith("url_bar") ||
                    viewId.endsWith("search_box_text") ||
                    viewId.endsWith("location_bar") ||
                    viewId.contains("omnibox")
                if (isBrowserAddressBar) return@traverse

                val isEditTextClass = node.className?.toString()?.contains("EditText", ignoreCase = true) == true
                if (node.isEditable || isEditTextClass) {
                    editableNodes.add(node)
                }
            }
        }

        val wantsSearchBox = !hint.isNullOrBlank() &&
            (hint.contains("search", ignoreCase = true) || hint.contains("tìm kiếm", ignoreCase = true))

        // Loại bỏ các thanh tìm kiếm ("Tìm kiếm" / "Search") trừ khi bước yêu cầu rõ hint tìm kiếm
        val nonSearchNodes = if (wantsSearchBox) {
            editableNodes
        } else {
            editableNodes.filterNot { node ->
                val h = node.hintText?.toString()?.trim().orEmpty()
                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                h.contains("tìm kiếm", ignoreCase = true) ||
                    h.contains("search", ignoreCase = true) ||
                    t.contains("tìm kiếm", ignoreCase = true) ||
                    t.contains("search", ignoreCase = true) ||
                    d.contains("tìm kiếm", ignoreCase = true) ||
                    d.contains("search", ignoreCase = true)
            }
        }
        val pool = if (nonSearchNodes.isNotEmpty()) nonSearchNodes else editableNodes

        if (!hint.isNullOrBlank()) {
            val hintOptions = hint.split("|")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val matched = pool.filter { node ->
                val h = node.hintText?.toString().orEmpty()
                val t = node.text?.toString().orEmpty()
                val d = node.contentDescription?.toString().orEmpty()
                hintOptions.any { opt ->
                    h.contains(opt, ignoreCase = true) ||
                        t.contains(opt, ignoreCase = true) ||
                        d.contains(opt, ignoreCase = true)
                }
            }
            if (matched.isNotEmpty()) {
                return matched.first()
            }
            val wantsPassword = hintOptions.any {
                it.contains("password", ignoreCase = true) || it.contains("mật khẩu", ignoreCase = true)
            }
            if (wantsPassword) {
                pool.firstOrNull { it.isPassword }?.let { return it }
            }
        }

        return pool.getOrNull(index) ?: pool.firstOrNull()
    }

    fun findPasswordNodeBelow(
        roots: List<AccessibilityNodeInfo>,
        userNode: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        val userRect = Rect()
        val hasUserRect = if (userNode != null) {
            userNode.getBoundsInScreen(userRect)
            !userRect.isEmpty
        } else {
            false
        }
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        for (root in roots) {
            traverse(root) { node ->
                if (!node.isVisibleToUser) return@traverse
                val viewId = node.viewIdResourceName?.lowercase().orEmpty()
                if (viewId.endsWith("url_bar") ||
                    viewId.endsWith("search_box_text") ||
                    viewId.endsWith("location_bar") ||
                    viewId.contains("omnibox")
                ) return@traverse
                val isEditTextClass = node.className?.toString()?.contains("EditText", ignoreCase = true) == true
                if (!node.isEditable && !isEditTextClass) return@traverse
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.isEmpty) return@traverse
                if (hasUserRect && r.centerY() <= userRect.bottom) return@traverse
                candidates.add(node to r)
            }
        }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.first.isPassword }?.first
            ?: candidates.minByOrNull { it.second.top }?.first
    }

    fun findQuickSignInCode(roots: List<AccessibilityNodeInfo>): String? {
        val option2Node = findNodeByTextOptions(roots, "Tùy Chọn 2|Option 2", exactOnly = false, includeInvisible = true)
            ?: return null
        val rect2 = Rect()
        option2Node.getBoundsInScreen(rect2)
        val option2Bottom = rect2.bottom

        val codeRegex = Regex("^[A-Z0-9]{6}$")
        val belowCandidates = mutableListOf<String>()

        for (root in roots) {
            traverse(root) { node ->
                val txt = node.text?.toString()?.trim().orEmpty()
                if (codeRegex.matches(txt)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.top >= option2Bottom) {
                        belowCandidates.add(txt)
                    }
                }
            }
        }
        return belowCandidates.firstOrNull()
    }

    fun countEditableNodes(roots: List<AccessibilityNodeInfo>): Int {
        var count = 0
        for (root in roots) {
            traverse(root) { node ->
                if (!node.isVisibleToUser) return@traverse
                val isEditTextClass = node.className?.toString()?.contains("EditText", ignoreCase = true) == true
                if (node.isEditable || isEditTextClass) {
                    count++
                }
            }
        }
        return count
    }

    suspend fun performNodeClick(
        service: AccessibilityService,
        node: AccessibilityNodeInfo
    ): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty && rect.centerX() >= 0 && rect.centerY() >= 0) {
            if (com.autoflowbot.service.FloatingLogOverlayManager.ensureClearOfPoint(rect.centerX(), rect.centerY())) {
                kotlinx.coroutines.delay(140L)
            }
        }

        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth <= 5) {
            if (current.isClickable && current.isEnabled) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            depth++
        }

        if (!rect.isEmpty && rect.centerX() >= 0 && rect.centerY() >= 0) {
            return dispatchTap(service, rect.centerX(), rect.centerY())
        }
        return false
    }

    suspend fun performInputText(node: AccessibilityNodeInfo, text: String): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        kotlinx.coroutines.delay(150L)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun realScreenSize(context: android.content.Context): Pair<Int, Int> {
        val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val p = android.graphics.Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(p)
            p.x to p.y
        }
    }

    suspend fun dispatchTap(service: AccessibilityService, x: Int, y: Int): Boolean {
        if (com.autoflowbot.service.FloatingLogOverlayManager.ensureClearOfPoint(x, y)) {
            kotlinx.coroutines.delay(140L)
        }
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat() + 0.5f, y.toFloat() + 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 100L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(service, gesture)
    }

    suspend fun dispatchSwipe(
        service: AccessibilityService,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(50L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(service, gesture)
    }

    private suspend fun dispatchGestureSuspend(
        service: AccessibilityService,
        gesture: GestureDescription
    ): Boolean = suspendCancellableCoroutine { cont ->
        val dispatched = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        visitor: (AccessibilityNodeInfo) -> Unit
    ) {
        visitor(node)
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            traverse(child, visitor)
        }
    }
}
