package app.hermes.android

import android.graphics.Rect
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.view.accessibility.AccessibilityWindowInfo as Window
import androidx.annotation.RequiresApi

internal data class GuideVisualOwner(
    val page: GuideWindow,
    val epoch: Any,
) {
    override fun toString() = "GuideVisualOwner(redacted)"
}

internal data class GuideVisualEvidence(
    val owner: GuideVisualOwner,
    val geometry: GuideVisualGeometry,
    val tree: String,
    val viewport: Boolean = false,
) {
    override fun toString() = "GuideVisualEvidence(redacted)"
}

internal fun Rect.visualBox() = GuideVisualBox(left, top, right, bottom)

internal fun GuideVisualBox.rect() = Rect(left, top, right, bottom)

@RequiresApi(34)
internal fun PhoneAssistService.visualEvidence(
    client: ScreenGuideSession,
    selection: GuideVisualBox?,
    target: Pair<Int, Int>? = null,
    viewport: Boolean = false,
): GuideVisualEvidence? =
    try {
        inspectVisualWindow(client, selection, target, viewport)
    } catch (_: RuntimeException) {
        // No root, invalid layer, display removed or access revoked. Never switch to a display capture.
        null
    }

@RequiresApi(34)
private fun PhoneAssistService.inspectVisualWindow(
    client: ScreenGuideSession,
    selection: GuideVisualBox?,
    target: Pair<Int, Int>?,
    viewport: Boolean,
): GuideVisualEvidence? {
    if (viewport && (!client.canCapture || selection != null || target != null)) return null
    val owner = visualOwner(client) ?: return null
    clearCache()
    val layers = windows
    try {
        val app = layers.singleOrNull { it.type == Window.TYPE_APPLICATION } ?: return null
        if (app.id != owner.page.id || app.displayId != Display.DEFAULT_DISPLAY ||
            !app.isActive || !app.isFocused || app.isInPictureInPictureMode
        ) return null
        if (layers.any { it !== app && it.obstructs(app, selection) }) return null
        if (selection != null) {
            val visible = Region().also(app::getRegionInScreen)
            if (Region(selection.rect()).op(visible, Region.Op.DIFFERENCE)) return null
        }
        val root = app.root ?: return null
        try {
            if (!root.refresh() || !root.isVisibleToUser || !root.isEnabled) return null
            val geometry = visualGeometry(app, root) ?: return null
            val area = if (viewport) geometry.visible else selection
            if (area != null && !geometry.allows(area, viewport)) return null
            if (viewport) {
                // takeScreenshotOfWindow omits accessibility overlays, including our stop bubble.
                if (layers.any { it !== app && it.type != Window.TYPE_ACCESSIBILITY_OVERLAY && it.obstructs(app, area) }) return null
            }
            val focus = root.findFocus(Node.FOCUS_INPUT)
            if (focus != null) {
                try {
                    if (focus.windowId != app.id || focus.packageName?.toString() != owner.page.pkg || focus.sensitive()) {
                        return null
                    }
                } finally {
                    focus.recycle()
                }
            }
            val scan = VisualTree(owner.page, area, target)
            val fingerprint = scan.check(root, app.title?.toString()) ?: return null
            if (owner != visualOwner(client)) return null
            return GuideVisualEvidence(owner, geometry, fingerprint, viewport)
        } finally {
            root.recycle()
        }
    } finally {
        layers.forEach { it.recycle() }
    }
}

@RequiresApi(34)
private fun Window.obstructs(
    app: Window,
    selection: GuideVisualBox?,
): Boolean {
    if (type == Window.TYPE_INPUT_METHOD || type == Window.TYPE_SPLIT_SCREEN_DIVIDER ||
        type == Window.TYPE_MAGNIFICATION_OVERLAY || isFocused || isActive
    ) return true
    if (selection == null || layer < app.layer) return false
    val region = Region().also(::getRegionInScreen)
    return region.op(selection.rect(), Region.Op.INTERSECT)
}

@RequiresApi(34)
private fun PhoneAssistService.visualGeometry(
    window: Window,
    root: Node,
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
    )
}

/** A missing subtree makes the proof incomplete. We never collect text from editable fields. */
@RequiresApi(34)
private class VisualTree(
    private val page: GuideWindow,
    private val area: GuideVisualBox?,
    private val target: Pair<Int, Int>?,
) {
    private val labels = mutableListOf<String>()
    private val trace = StringBuilder()
    private var remaining = 512

    fun check(
        root: Node,
        title: String?,
    ): String? {
        if (!title.isNullOrBlank()) labels.add(title)
        if (!scan(root, 0) || unsafeVisualText(labels)) return null
        return phoneTextDigest(trace.toString())
    }

    private fun scan(
        node: Node,
        depth: Int,
    ): Boolean {
        if (--remaining < 0 || depth > 48 || node.sensitive()) return false
        if (node.packageName?.toString() != page.pkg || node.windowId != page.id) return false
        if (node.isVisibleToUser) {
            val rect = Rect().also(node::getBoundsInScreen).visualBox()
            val editable = node.isEditable || node.actionList.any { it.id == Node.ACTION_SET_TEXT }
            if (editable && area != null && area.intersects(rect)) return false
            val text = if (editable) null else node.text
            val names = listOfNotNull(text, node.hintText, node.contentDescription, node.stateDescription)
            val hit = target != null && rect.contains(target.first, target.second)
            if (hit && (!node.isEnabled || editable || node.isCheckable)) return false
            trace.append(depth).append(rect).append(node.isEnabled).append(node.isClickable).append(node.isCheckable)
            for (value in names) {
                if (value.isBlank()) continue
                if (value.length > 32_768 || trace.length + value.length > 256_000) return false
                val label = value.toString()
                if (hit && (!mayClickGuideLabel(label) || node.isClickable && !safeVisualNavigation(label))) return false
                labels.add(label)
                trace.append(label.length).append(':').append(label)
            }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: return false
            try {
                if (!scan(child, depth + 1)) return false
            } finally {
                child.recycle()
            }
        }
        return true
    }
}
