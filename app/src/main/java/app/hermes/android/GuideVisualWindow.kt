package app.hermes.android

import android.graphics.Rect
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window

internal data class GuideVisualOwner(
    val page: GuideWindow,
    val epoch: Any,
) {
    override fun toString() = "GuideVisualOwner(redacted)"
}

internal fun List<GuideVisualBox>.canonicalBoxes(): List<GuideVisualBox> =
    distinct().sortedWith(compareBy({ it.left }, { it.top }, { it.right }, { it.bottom }))

internal data class GuideViewportSafety(
    val visible: GuideVisualBox,
    val redactedBoxes: List<GuideVisualBox>,
    val exemptSystemEdgeBoxes: List<GuideVisualBox> = emptyList(),
)

internal data class GuideVisualEvidence(
    val owner: GuideVisualOwner,
    val geometry: GuideVisualGeometry,
    val tree: String = "",
    val viewport: Boolean = false,
    val redactedBoxes: List<GuideVisualBox> = emptyList(),
    val hasVisibleEditable: Boolean = false,
) {
    /**
     * Verifies window identity, visible bounds, rotation, viewport mode, and the canonical set of
     * redacted sensitive boxes still match without comparing dynamic full-screen text hashes that
     * churn during streaming updates.
     */
    fun sameWindowAndSecurity(other: GuideVisualEvidence): Boolean =
        owner == other.owner &&
            geometry.display == other.geometry.display &&
            geometry.window == other.geometry.window &&
            geometry.visible == other.geometry.visible &&
            geometry.rotation == other.geometry.rotation &&
            viewport == other.viewport &&
            hasVisibleEditable == other.hasVisibleEditable &&
            redactedBoxes.canonicalBoxes() == other.redactedBoxes.canonicalBoxes()

    override fun toString() = "GuideVisualEvidence(redacted)"
}

internal fun Rect.visualBox() = GuideVisualBox(left, top, right, bottom)

internal fun GuideVisualBox.rect() = Rect(left, top, right, bottom)

internal fun PhoneAssistService.visualEvidence(
    client: ScreenGuideSession,
    selection: GuideVisualBox?,
    target: Pair<Int, Int>? = null,
    viewport: Boolean = false,
    allowSamePackageTooltip: Boolean = false,
): GuideVisualEvidence? =
    try {
        inspectVisualWindow(
            client,
            selection,
            target,
            viewport,
            requireCapture = true,
            allowSamePackageTooltip = allowSamePackageTooltip,
        )
    } catch (_: RuntimeException) {
        // No root, invalid layer, display removed or access revoked. Never switch to a display capture.
        null
    }

/** Read-only viewport bounds and sensitive-box snapshot for gesture safety checks (no screenshot required). */
internal fun PhoneAssistService.viewportSafety(client: ScreenGuideSession): GuideViewportSafety? =
    try {
        val exemptSystemEdgeBoxes = mutableListOf<GuideVisualBox>()
        inspectVisualWindow(
            client,
            selection = null,
            target = null,
            viewport = false,
            requireCapture = false,
            exemptSystemEdgeBoxes = exemptSystemEdgeBoxes,
        )?.let { GuideViewportSafety(it.geometry.visible, it.redactedBoxes, exemptSystemEdgeBoxes.distinct()) }
    } catch (_: RuntimeException) {
        null
    }

private fun Node.isEditableNode(): Boolean = isEditable || actionList.any { it.id == Node.ACTION_SET_TEXT }

private fun Node.hasSensitiveEditableLabel(): Boolean =
    listOfNotNull(hintText, contentDescription, stateDescription)
        .any { isSensitiveInputLabel(it.toString()) }

private fun PhoneAssistService.inspectVisualWindow(
    client: ScreenGuideSession,
    selection: GuideVisualBox?,
    target: Pair<Int, Int>?,
    viewport: Boolean,
    requireCapture: Boolean,
    exemptSystemEdgeBoxes: MutableList<GuideVisualBox>? = null,
    allowSamePackageTooltip: Boolean = false,
): GuideVisualEvidence? {
    if (viewport && (requireCapture && !client.canCapture || selection != null || target != null)) {
        return null
    }
    val owner = visualOwner(client) ?: return null
    val density = resources.displayMetrics.density
    val allowSystemFloatingButton = selection == null && target == null
    return runBoundedReadAttempts {
        clearCache()
        val attemptLayers = windows
        try {
            // Select the exact target application window so dialogs, sheets, menus, and split-screen work.
            val app =
                attemptLayers
                    .filter { it.type == Window.TYPE_APPLICATION && it.displayId == Display.DEFAULT_DISPLAY }
                    .firstOrNull { it.id == owner.page.id } ?: return@runBoundedReadAttempts ReadAttemptResult.Done(null)
            if ((!app.isActive && !app.isFocused) || app.isInPictureInPictureMode) {
                return@runBoundedReadAttempts ReadAttemptResult.Done(null)
            }
            if (selection != null) {
                val visible = Region().also(app::getRegionInScreen)
                if (Region(selection.rect()).op(visible, Region.Op.DIFFERENCE)) {
                    return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                }
            }
            // Never inspect IME window nodes; read only default-display bounds to exclude the keyboard strip.
            val imeBounds =
                attemptLayers
                    .filter { it.type == Window.TYPE_INPUT_METHOD && it.displayId == Display.DEFAULT_DISPLAY }
                    .map { Rect().also(it::getBoundsInScreen).visualBox() }
                    .filter { it.valid }
                    .takeIf { it.isNotEmpty() }
                    ?.reduce { acc, box ->
                        GuideVisualBox(
                            minOf(acc.left, box.left),
                            minOf(acc.top, box.top),
                            maxOf(acc.right, box.right),
                            maxOf(acc.bottom, box.bottom),
                        )
                    }
            val root = app.root ?: return@runBoundedReadAttempts ReadAttemptResult.Done(null)
            val checked =
                try {
                    if (!root.refresh()) return@runBoundedReadAttempts ReadAttemptResult.Retry
                    if (!root.isVisibleToUser || !root.isEnabled) {
                        return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                    }
                    val geometry = visualGeometry(app, root, imeBounds) ?: return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                    val rawVisible = geometry.content.intersection(geometry.window).intersection(geometry.root)
                    if ((viewport || selection == null) && imeBounds != null && rawVisible.valid && imeBounds.contains(rawVisible)) {
                        return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                    }
                    val area = if (viewport || selection == null) geometry.visible else selection
                    if (!geometry.allows(area, viewport = viewport || selection == null)) {
                        return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                    }
                    val redactedBoxes = mutableListOf<GuideVisualBox>()
                    var focusEditable = false
                    val focus = root.findFocus(Node.FOCUS_INPUT)
                    if (focus != null) {
                        try {
                            if (focus.windowId != app.id || focus.packageName?.toString() != owner.page.pkg) {
                                return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                            }
                            val fEditable = focus.isEditableNode()
                            if (focus.isVisibleToUser && fEditable) {
                                focusEditable = true
                            }
                            if (focus.isVisibleToUser && (focus.sensitive() || (fEditable && focus.hasSensitiveEditableLabel()))) {
                                val fRect = Rect().also(focus::getBoundsInScreen).visualBox().clipTo(geometry.display)
                                if (fRect != null) {
                                    if (target != null && fRect.contains(target.first, target.second)) {
                                        return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                                    }
                                    if (!viewport && selection != null && selection.intersects(fRect)) {
                                        return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                                    }
                                    redactedBoxes.add(fRect)
                                }
                            }
                        } finally {
                            focus.recycle()
                        }
                    }
                    val scan = VisualTree(owner.page, geometry.display, selection, target, viewport, redactedBoxes, focusEditable)
                    val fingerprint = scan.check(root, app.title?.toString())
                    if (fingerprint == null) {
                        if (scan.treeMutated) return@runBoundedReadAttempts ReadAttemptResult.Retry
                        return@runBoundedReadAttempts ReadAttemptResult.Done(null)
                    }
                    VisualRootCheck(geometry, fingerprint, redactedBoxes, scan.hasVisibleEditable)
                } finally {
                    root.recycle()
                }
            val area = if (viewport || selection == null) checked.geometry.visible else selection
            val permitTooltip = allowSamePackageTooltip && selection == null && target == null
            var cumulativeTooltipArea = 0L
            if (attemptLayers.any {
                    it !== app &&
                        it.type != Window.TYPE_ACCESSIBILITY_OVERLAY &&
                        it.obstructs(
                            app,
                            owner.page.pkg,
                            area,
                            checked.geometry.display,
                            checked.geometry.window,
                            checked.geometry.visible,
                            density,
                            allowSystemFloatingButton,
                            exemptSystemEdgeBoxes,
                            permitTooltip,
                            checked.hasVisibleEditable,
                        ) { tooltipBounds ->
                            cumulativeTooltipArea += tooltipBounds.width.toLong() * tooltipBounds.height.toLong()
                            isWithinTooltipAreaBudget(cumulativeTooltipArea, checked.geometry.visible)
                        }
                }
            ) {
                return@runBoundedReadAttempts ReadAttemptResult.Done(null)
            }
            if (owner != visualOwner(client)) return@runBoundedReadAttempts ReadAttemptResult.Done(null)
            ReadAttemptResult.Done(
                GuideVisualEvidence(
                    owner,
                    checked.geometry,
                    checked.fingerprint,
                    viewport,
                    checked.redactedBoxes.distinct(),
                    checked.hasVisibleEditable,
                ),
            )
        } finally {
            attemptLayers.forEach { it.recycle() }
        }
    }
}

private fun Window.exemptSystemFloatingButtonBounds(
    display: GuideVisualBox,
    targetWindow: GuideVisualBox,
    density: Float,
): GuideVisualBox? {
    if (type != Window.TYPE_SYSTEM || isActive || isFocused || isInPictureInPictureMode) return null
    val bounds = Rect().also(::getBoundsInScreen).visualBox()
    if (!isAllowedSystemEdgeFloatingButton(false, false, false, "com.android.systemui", bounds, display, density, targetWindow)) {
        return null
    }
    // Check only the root package name (never read text or children) to reject non-SystemUI overlays.
    val candidateRoot = root ?: return null
    val pkg =
        try {
            candidateRoot.packageName?.toString()
        } finally {
            candidateRoot.recycle()
        }
    return bounds.takeIf {
        isAllowedSystemEdgeFloatingButton(isActive, isFocused, isInPictureInPictureMode, pkg, bounds, display, density, targetWindow)
    }
}

private fun Window.isSafeSamePackageTooltip(
    app: Window,
    appPkg: String,
    visibleTargetWindow: GuideVisualBox,
    appHasVisibleEditable: Boolean,
): GuideVisualBox? {
    if (type != Window.TYPE_APPLICATION || displayId != app.displayId) return null
    if (isActive || isFocused || isInPictureInPictureMode) return null
    val bounds = Rect().also(::getBoundsInScreen).visualBox()
    val candidateRoot = root ?: return null
    return try {
        if (!candidateRoot.refresh()) return null
        val pkg = candidateRoot.packageName?.toString()
        if (!isAllowedSamePackageTooltipPopup(isActive, isFocused, isInPictureInPictureMode, pkg, appPkg, bounds, visibleTargetWindow)) {
            return null
        }
        val labels = mutableListOf<String>()
        title?.toString()?.takeIf { it.isNotBlank() }?.let(labels::add)
        var remaining = 200

        fun addLabel(raw: CharSequence?) {
            val text = raw?.toString()
            if (!text.isNullOrBlank()) labels.add(text)
        }

        fun collect(
            node: Node,
            depth: Int,
        ): Boolean {
            if (--remaining < 0 || depth > 24) return false
            if (node.packageName?.toString() != appPkg || node.windowId != id) return false
            if (node.sensitive() || node.isEditableNode()) return false
            if (node.isVisibleToUser) {
                addLabel(node.text)
                addLabel(node.contentDescription)
                addLabel(node.hintText)
                addLabel(node.stateDescription)
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: return false
                val ok =
                    try {
                        collect(child, depth + 1)
                    } finally {
                        child.recycle()
                    }
                if (!ok) return false
            }
            return true
        }
        if (collect(candidateRoot, 0) && isSafeSamePackageTooltipContent(labels, appHasVisibleEditable)) bounds else null
    } finally {
        candidateRoot.recycle()
    }
}

private fun Window.obstructs(
    app: Window,
    appPkg: String,
    selection: GuideVisualBox?,
    display: GuideVisualBox,
    targetWindow: GuideVisualBox,
    visibleTargetWindow: GuideVisualBox,
    density: Float,
    allowSystemFloatingButton: Boolean,
    exemptSystemEdgeBoxes: MutableList<GuideVisualBox>?,
    allowSamePackageTooltip: Boolean,
    appHasVisibleEditable: Boolean,
    acceptTooltipBounds: (GuideVisualBox) -> Boolean,
): Boolean {
    if (type == Window.TYPE_MAGNIFICATION_OVERLAY) return true
    if (type == Window.TYPE_ACCESSIBILITY_OVERLAY) return false
    if (allowSystemFloatingButton) {
        val exemptBounds = exemptSystemFloatingButtonBounds(display, targetWindow, density)
        if (exemptBounds != null) {
            exemptSystemEdgeBoxes?.add(exemptBounds)
            return false
        }
    }
    if (allowSamePackageTooltip && layer > app.layer) {
        val tooltipBounds = isSafeSamePackageTooltip(app, appPkg, visibleTargetWindow, appHasVisibleEditable)
        if (tooltipBounds != null && acceptTooltipBounds(tooltipBounds)) {
            return false
        }
    }
    if (selection == null) {
        return type == Window.TYPE_SPLIT_SCREEN_DIVIDER || layer > app.layer
    }
    if (type == Window.TYPE_INPUT_METHOD) {
        val imeRect = Rect().also(::getBoundsInScreen)
        return !imeRect.isEmpty && Rect.intersects(imeRect, selection.rect())
    }
    if (type == Window.TYPE_SPLIT_SCREEN_DIVIDER) {
        val region = Region().also(::getRegionInScreen)
        return region.op(selection.rect(), Region.Op.INTERSECT)
    }
    if (layer <= app.layer) return false
    val region = Region().also(::getRegionInScreen)
    return region.op(selection.rect(), Region.Op.INTERSECT)
}

private fun PhoneAssistService.visualGeometry(
    window: Window,
    root: Node,
    imeBounds: GuideVisualBox?,
): GuideVisualGeometry? {
    val display = getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
    val metrics = visualWindows?.maximumWindowMetrics ?: return null
    val screen = metrics.bounds
    val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    val safe =
        GuideVisualBox(
            screen.left + insets.left,
            screen.top + insets.top,
            screen.right - insets.right,
            screen.bottom - insets.bottom,
        )
    return GuideVisualGeometry(
        screen.visualBox(),
        safe,
        Rect().also(window::getBoundsInScreen).visualBox(),
        Rect().also(root::getBoundsInScreen).visualBox(),
        Rect().also(root::getBoundsInWindow).visualBox(),
        display.rotation,
        imeBounds = imeBounds,
    )
}

private class VisualSubtree(
    val hasCheckable: Boolean,
    val labels: List<String>,
)

private val EMPTY_VISUAL_SUBTREE = VisualSubtree(false, emptyList())

private class VisualRootCheck(
    val geometry: GuideVisualGeometry,
    val fingerprint: String,
    val redactedBoxes: List<GuideVisualBox>,
    val hasVisibleEditable: Boolean,
)

/** Never collects text from editable or sensitive fields; sensitive field boxes are recorded for pixel redaction. */
private class VisualTree(
    private val page: GuideWindow,
    private val clipBounds: GuideVisualBox,
    private val selection: GuideVisualBox?,
    private val target: Pair<Int, Int>?,
    private val viewport: Boolean,
    private val redactedBoxes: MutableList<GuideVisualBox>,
    initialHasVisibleEditable: Boolean,
) {
    private val labels = mutableListOf<String>()
    private var remainingTextBudget = 512_000
    private var remaining = MAX_SECURITY_NODES
    private var hitGenericAffirmative = false
    var hasVisibleEditable = initialHasVisibleEditable
        private set
    var treeMutated = false
        private set

    fun check(
        root: Node,
        title: String?,
    ): String? {
        if (!title.isNullOrBlank()) labels.add(title)
        if (scan(root, 0) == null || unsafeVisualText(labels, hasVisibleEditable)) return null
        if (target != null && hitGenericAffirmative && isDestructiveConfirmationDialog(labels.asSequence())) return null
        return ""
    }

    private fun scan(
        node: Node,
        depth: Int,
    ): VisualSubtree? {
        if (--remaining < 0 || depth > 64) return null
        if (node.packageName?.toString() != page.pkg || node.windowId != page.id) {
            return if (!node.isVisibleToUser) EMPTY_VISUAL_SUBTREE else null
        }
        if (node.sensitive()) {
            if (node.isVisibleToUser) {
                if (node.isEditableNode()) hasVisibleEditable = true
                val sRect = Rect().also(node::getBoundsInScreen).visualBox().clipTo(clipBounds)
                if (sRect != null) {
                    if (target != null && sRect.contains(target.first, target.second)) return null
                    if (!viewport && selection != null && selection.intersects(sRect)) return null
                    redactedBoxes.add(sRect)
                }
            }
            return EMPTY_VISUAL_SUBTREE
        }
        var hasCheckable = node.isVisibleToUser && node.isCheckable
        val ownLabels = ArrayList<String>(4)
        var hit = false
        var editable = false
        if (node.isVisibleToUser) {
            val rect = Rect().also(node::getBoundsInScreen).visualBox()
            editable = node.isEditableNode()
            if (editable) {
                hasVisibleEditable = true
                if (node.hasSensitiveEditableLabel()) {
                    val clipped = rect.clipTo(clipBounds)
                    if (clipped != null) {
                        if (target != null && clipped.contains(target.first, target.second)) return null
                        if (!viewport && selection != null && selection.intersects(clipped)) return null
                        redactedBoxes.add(clipped)
                    }
                }
            }
            val text = if (editable) null else node.text
            val names = listOfNotNull(text, node.hintText, node.contentDescription, node.stateDescription)
            hit = target != null && rect.contains(target.first, target.second)
            if (hit && (!node.isEnabled || editable)) return null
            if (hit && node.isCheckable && names.any { isSensitiveToggleLabel(it.toString()) }) return null
            for (value in names) {
                if (value.isBlank()) continue
                if (value.length > 32_768 || value.length > remainingTextBudget) return null
                val label = value.toString()
                if (hit && !mayClickGuideLabel(label)) return null
                if (hit && isGenericAffirmativeButton(label)) hitGenericAffirmative = true
                ownLabels.add(label)
                labels.add(label)
                remainingTextBudget -= value.length
            }
        }
        if (node.childCount > 1000) return null
        val childLabels = mutableListOf<String>()
        for (index in 0 until node.childCount) {
            val child = node.getChild(index)
            if (child == null) {
                treeMutated = true
                return null
            }
            val childSummary =
                try {
                    scan(child, depth + 1)
                } finally {
                    child.recycle()
                } ?: return null
            if (childSummary.hasCheckable) hasCheckable = true
            if (childSummary.labels.isNotEmpty()) childLabels.addAll(childSummary.labels)
        }
        val allLabels =
            if (childLabels.isEmpty()) {
                ownLabels
            } else {
                ArrayList<String>(ownLabels.size + childLabels.size).apply {
                    addAll(ownLabels)
                    addAll(childLabels)
                }
            }
        if (hit && !editable) {
            val shortFragments = allLabels.map { it.normalizeGuideLabel().trim() }.filter { it.length in 1..8 }
            val joinedShort =
                if (shortFragments.size >= 2) {
                    shortFragments.joinToString("").filterNot(Char::isWhitespace)
                } else {
                    ""
                }
            if ((node.isCheckable || hasCheckable) &&
                (allLabels.any { isSensitiveToggleLabel(it) } || (joinedShort.isNotEmpty() && isSensitiveToggleLabel(joinedShort)))
            ) {
                return null
            }
            if ((node.isClickable || node.isCheckable) &&
                (
                    allLabels.any { containsForbiddenGuideAction(it) } ||
                        (joinedShort.isNotEmpty() && containsForbiddenGuideAction(joinedShort))
                )
            ) {
                return null
            }
            if ((node.isClickable || node.isCheckable) && allLabels.any { isGenericAffirmativeButton(it) }) {
                hitGenericAffirmative = true
            }
        }
        return if (!hasCheckable && allLabels.isEmpty()) EMPTY_VISUAL_SUBTREE else VisualSubtree(hasCheckable, allLabels)
    }
}
