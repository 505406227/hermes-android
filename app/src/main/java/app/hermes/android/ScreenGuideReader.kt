package app.hermes.android

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo as Node

internal fun GuideGrant.allowsStep(pkg: String, step: PhoneStep): Boolean =
    valid && canRead(pkg) && canControl(pkg) && when (step) {
        PhoneStep.Observe -> false
        PhoneStep.Focus, PhoneStep.Insert -> fill
        PhoneStep.Forward, PhoneStep.Backward, PhoneStep.Open -> true
    }

/** A partially detached tree cannot supply any data. Only an existing readback may wait for it. */
internal sealed interface GuideTreeRead<out T : Any> {
    class Ready<T : Any>(val value: T) : GuideTreeRead<T>
    object Detached : GuideTreeRead<Nothing>
    object Blocked : GuideTreeRead<Nothing>

    fun waitForRedraw(readingBack: Boolean): Boolean = this === Detached && readingBack
}

/** Android nodes are borrowed only during one main-thread read. The model never supplies display coordinates. */
internal class ScreenGuideReader(
    private val service: PhoneAssistService,
    private val client: PhoneTaskControl,
    private val owner: () -> PhoneTaskBinding?,
    private val covered: (Rect) -> Boolean,
    private val requestedLabel: () -> String?,
) : PhoneScreenPort {
    override fun binding() = owner()
    override fun read(): PhoneFrame? = visit { _, frame, _ -> frame }

    override fun apply(
        expected: PhoneFrame,
        element: PhoneElement,
        step: PhoneStep,
        text: String?,
    ): PhoneSubmission = visit { root, current, nodes ->
        if (current != expected || current.truncated || step !in element.steps) return@visit PhoneSubmission.Stale
        val pkg = current.packageName
        val node = nodes.getOrNull(current.elements.indexOf(element)) ?: return@visit PhoneSubmission.Stale
        if (!node.refresh() || !node.belongs(root.windowId, pkg) || !node.isVisibleToUser || !node.isEnabled ||
            owner() == null || privateGuideLabel(node.hintText?.toString().orEmpty()) ||
            privateGuideLabel(node.contentDescription?.toString().orEmpty())
        ) return@visit PhoneSubmission.Stale
        val bounds = Rect().also(node::getBoundsInScreen)
        if (bounds.flattenToString() != element.bounds ||
            (element.role != PhoneRole.Scroll && covered(bounds))
        ) return@visit PhoneSubmission.Stale
        fun allowed() = service.permitsControl(client, step, pkg, current.window) && owner() != null
        fun submit(action: Int, receipt: PhoneSubmission): PhoneSubmission {
            if (node.actionList.none { it.id == action } || !allowed()) return PhoneSubmission.Stale
            if (action == Node.ACTION_CLICK) client.onTapDispatched(GuideTapKind.Control)
            return if (node.performAction(action)) receipt else PhoneSubmission.Unconfirmed
        }
        when (step) {
            PhoneStep.Forward -> submit(Node.ACTION_SCROLL_FORWARD, PhoneSubmission.Moved)
            PhoneStep.Backward -> submit(Node.ACTION_SCROLL_BACKWARD, PhoneSubmission.Moved)
            PhoneStep.Open -> {
                if (element.role == PhoneRole.Text) {
                    // Named navigation on a custom view with a label but no accessibility action.
                    // An attempted ACTION_CLICK must never be followed by a synthetic second tap.
                    if (Build.VERSION.SDK_INT < 34 || node.isCheckable || node.isEditable ||
                        node.actionList.any { it.id == Node.ACTION_CLICK || it.id == Node.ACTION_SET_TEXT } ||
                        !element.label.sameGuideLabel(requestedLabel()) || !safeVisualNavigation(element.label) ||
                        current.elements.count { it.label.sameGuideLabel(element.label) } != 1 || !allowed()
                    ) return@visit PhoneSubmission.Stale
                    val x = bounds.centerX()
                    val y = bounds.centerY()
                    val area = bounds.visualBox()
                    if (!area.contains(x, y) || service.visualEvidence(client, area, x to y) == null ||
                        !allowed() || covered(bounds)
                    ) return@visit PhoneSubmission.Stale
                    client.onTapDispatched(GuideTapKind.Gesture)
                    return@visit if (service.dispatchGesture(guideTapGesture(x, y), null, null)) {
                        PhoneSubmission.Opened
                    } else PhoneSubmission.Unconfirmed
                }
                if (!mayClickGuideLabel(element.label) || !node.isClickable || node.isCheckable || node.isEditable ||
                    node.actionList.any { it.id == Node.ACTION_SET_TEXT }
                ) return@visit PhoneSubmission.Stale
                val currentLabel = (node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription)
                    ?.toString()?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
                if (currentLabel.isNotBlank() && currentLabel != element.label) return@visit PhoneSubmission.Stale
                submit(Node.ACTION_CLICK, PhoneSubmission.Opened)
            }
            PhoneStep.Focus -> submit(Node.ACTION_FOCUS, PhoneSubmission.Focused)
            PhoneStep.Insert -> {
                val proof = element.editor ?: return@visit PhoneSubmission.Stale
                if (text.isNullOrBlank() || privateGuideLabel(text) || !allowed()) return@visit PhoneSubmission.Stale
                val original = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                val next = insertPhoneAssistText(original, text, proof.start, proof.end)
                val result = fillPhoneAssistField(root, pkg, text, node, proof)
                when {
                    result.accepted -> PhoneSubmission.Inserted(phoneTextDigest(next))
                    result == PhoneAssistFillResult.Rejected -> PhoneSubmission.Unconfirmed
                    else -> PhoneSubmission.Stale
                }
            }
            PhoneStep.Observe -> PhoneSubmission.Stale
        }
    } ?: PhoneSubmission.Stale

    private fun Node.belongs(window: Int, pkg: String) = windowId == window && packageName?.toString() == pkg && !sensitive()

    private fun <T : Any> visit(block: (Node, PhoneFrame, List<Node>) -> T): T? {
        if (owner() == null) return null
        if (Build.VERSION.SDK_INT >= 33) service.clearCache()
        return service.withTargetRoot(client) { root ->
            val pkg = root.packageName?.toString() ?: return@withTargetRoot GuideTreeRead.Blocked
            val grant = client.grant
            if (grant?.canRead(pkg) != true) return@withTargetRoot GuideTreeRead.Blocked
            val window = root.windowId
            if (!root.refresh()) return@withTargetRoot GuideTreeRead.Detached
            if (!root.belongs(window, pkg)) return@withTargetRoot GuideTreeRead.Blocked
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: return@withTargetRoot GuideTreeRead.Blocked
            val focused = root.findFocus(Node.FOCUS_INPUT)
            if (focused != null) {
                val confidential = !focused.belongs(root.windowId, pkg) || privateGuideLabel(focused.hintText?.toString().orEmpty())
                focused.recycle()
                if (confidential) return@withTargetRoot GuideTreeRead.Blocked
            }
            val borrowed = mutableListOf<Node>()
            val selected = mutableListOf<Node>()
            val items = mutableListOf<PhoneElement>()
            val pageLabels = mutableListOf<String>()
            var limited = false
            var detached = false
            var confidentialPage = false
            val canControl = grant.canControl(pkg)
            val coordinateLabel = if (canControl && Build.VERSION.SDK_INT >= 34) requestedLabel() else null
            val canFill = grant.allowsStep(pkg, PhoneStep.Insert)
            fun collect(node: Node, path: String, depth: Int): String? {
                if (limited || confidentialPage || depth > 40 || borrowed.size > 380 || items.size > 100) {
                    limited = true
                    return null
                }
                if (node.windowId != root.windowId || node.packageName?.toString() != pkg) {
                    if (node.isVisibleToUser) confidentialPage = true
                    return null
                }
                if (node.sensitive()) {
                    if (node.isVisibleToUser) confidentialPage = true
                    return null
                }
                val editor = node.isEditable || node.actionList.any { it.id == Node.ACTION_SET_TEXT }
                val rect = Rect().also(node::getBoundsInScreen)
                val visible = node.isVisibleToUser && !rect.isEmpty
                // Check the complete visible label before shortening it. Never include existing drafts.
                val hint = if (visible) node.hintText?.toString().orEmpty() else ""
                val description = if (visible) node.contentDescription?.toString().orEmpty() else ""
                val text = if (visible && !editor) node.text?.toString().orEmpty() else ""
                if (text.isNotBlank()) pageLabels.add(text)
                if (description.isNotBlank() && description != text) pageLabels.add(description)
                if (hint.isNotBlank() && hint != text && hint != description) pageLabels.add(hint)
                val own = when {
                    !visible -> ""
                    editor -> hint.take(80).ifBlank { "输入框" }
                    else -> text.ifBlank { description }
                }.trim().take(180)
                val children = mutableListOf<String>()
                if (!editor) {
                    for (i in 0 until node.childCount) {
                        if (limited || i > 380) {
                            limited = true
                            break
                        }
                        val child = node.getChild(i)
                        if (child == null) {
                            detached = true
                            break
                        }
                        borrowed.add(child)
                        val label = collect(child, "$path.$i", depth + 1)
                        if (label != null && children.size < 2) children.add(label)
                    }
                }
                if (!visible) return null
                val actions = node.actionList.mapTo(mutableSetOf()) { it.id }
                val role = when {
                    editor -> PhoneRole.Editor
                    node.isScrollable -> PhoneRole.Scroll
                    node.isClickable && Node.ACTION_CLICK in actions -> PhoneRole.Button
                    else -> PhoneRole.Text
                }
                val label = own.ifBlank {
                    when (role) {
                        PhoneRole.Scroll -> "页面"
                        PhoneRole.Button -> children.joinToString(" · ")
                        else -> ""
                    }
                }.replace(Regex("\\s+"), " ")
                if (label.isBlank()) return children.singleOrNull()
                val steps = buildSet {
                    if (!canControl || !node.isEnabled) return@buildSet
                    when (role) {
                        PhoneRole.Button -> if (mayClickGuideLabel(label) && !node.isCheckable) add(PhoneStep.Open)
                        PhoneRole.Scroll -> {
                            if (Node.ACTION_SCROLL_FORWARD in actions) add(PhoneStep.Forward)
                            if (Node.ACTION_SCROLL_BACKWARD in actions) add(PhoneStep.Backward)
                        }
                        PhoneRole.Editor -> {
                            if (!canFill) return@buildSet
                            if (!node.isFocused && Node.ACTION_FOCUS in actions) add(PhoneStep.Focus)
                        }
                        PhoneRole.Text -> if (label.sameGuideLabel(coordinateLabel) && Node.ACTION_CLICK !in actions &&
                            !node.isCheckable && safeVisualNavigation(label)
                        ) add(PhoneStep.Open)
                    }
                }
                items.add(PhoneElement(path, role, label, rect.flattenToString(), steps, node.isFocused))
                selected.add(node)
                return label.takeIf { role == PhoneRole.Text }
            }
            try {
                collect(root, "0", 0)
                if (limited || confidentialPage || privateGuidePage(pageLabels.asSequence()) ||
                    privateGuidePage(items.asSequence().map { it.label })
                ) return@withTargetRoot GuideTreeRead.Blocked
                if (detached) return@withTargetRoot GuideTreeRead.Detached
                // Only a permitted editor on a fully checked page may supply a local proof.
                if (canFill) {
                    for ((i, item) in items.withIndex()) {
                        if (item.role != PhoneRole.Editor || !item.focused) continue
                        val node = selected[i]
                        if (!node.isEnabled || !node.isEditable || node.actionList.none { it.id == Node.ACTION_SET_TEXT } ||
                            node.textSelectionStart != node.textSelectionEnd
                        ) continue
                        val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                        if (text.length > 64_000) continue
                        val proof = PhoneEditorProof.capture(text, node.textSelectionStart, node.textSelectionEnd)
                        items[i] = item.copy(editor = proof, steps = item.steps + PhoneStep.Insert)
                    }
                }
                val frame = PhoneFrame(window, display.displayId, display.rotation, items, packageName = pkg)
                GuideTreeRead.Ready(block(root, frame, selected))
            } finally {
                borrowed.forEach { it.recycle() }
            }
        }
    }
}
