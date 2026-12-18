package app.hermes.android

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo as Node

internal fun GuideGrant.allowsStep(pkg: String, step: PhoneStep): Boolean =
    valid && canRead(pkg) && canControl(pkg) && when (step) {
        PhoneStep.Focus, PhoneStep.Insert -> fill
        PhoneStep.Forward, PhoneStep.Backward, PhoneStep.Open -> true
    }

internal enum class PhoneSubmission { Accepted, Stale, Unconfirmed }

/** Android nodes are borrowed only for a single validated read or action. */
internal class ScreenGuideReader(
    private val service: PhoneAssistService,
    private val client: ScreenGuideSession,
    private val covered: (Rect) -> Boolean,
) {
    fun read(): PhoneFrame? = visit { _, frame, _ -> frame }

    fun apply(
        expected: PhoneFrame,
        element: PhoneElement,
        step: PhoneStep,
        text: String?,
    ): PhoneSubmission = visit { root, current, nodes ->
        if (current != expected || current.truncated || step !in element.steps) return@visit PhoneSubmission.Stale
        val pkg = current.packageName
        val node = nodes.getOrNull(current.elements.indexOf(element)) ?: return@visit PhoneSubmission.Stale
        if (!node.refresh() || !node.belongs(root.windowId, pkg) || !node.isVisibleToUser || !node.isEnabled ||
            !client.followsWindows || privateGuideLabel(node.hintText?.toString().orEmpty()) ||
            privateGuideLabel(node.contentDescription?.toString().orEmpty())
        ) return@visit PhoneSubmission.Stale
        val bounds = Rect().also(node::getBoundsInScreen)
        if (bounds.flattenToString() != element.bounds ||
            (element.role != PhoneRole.Scroll && covered(bounds))
        ) return@visit PhoneSubmission.Stale
        fun allowed() = service.permitsControl(client, step, pkg, current.window)
        fun submit(action: Int): PhoneSubmission {
            if (node.actionList.none { it.id == action } || !allowed()) return PhoneSubmission.Stale
            return if (node.performAction(action)) PhoneSubmission.Accepted else PhoneSubmission.Unconfirmed
        }
        when (step) {
            PhoneStep.Forward -> submit(Node.ACTION_SCROLL_FORWARD)
            PhoneStep.Backward -> submit(Node.ACTION_SCROLL_BACKWARD)
            PhoneStep.Open -> {
                if (!mayClickGuideLabel(element.label) || !node.isClickable || node.isCheckable || node.isEditable ||
                    node.actionList.any { it.id == Node.ACTION_SET_TEXT }
                ) return@visit PhoneSubmission.Stale
                val currentLabel = (node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription)
                    ?.toString()?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
                if (currentLabel.isNotBlank() && currentLabel != element.label) return@visit PhoneSubmission.Stale
                submit(Node.ACTION_CLICK)
            }
            PhoneStep.Focus -> submit(Node.ACTION_FOCUS)
            PhoneStep.Insert -> {
                val proof = element.editor ?: return@visit PhoneSubmission.Stale
                if (text.isNullOrBlank() || privateGuideLabel(text) || !allowed()) return@visit PhoneSubmission.Stale
                val result = fillPhoneAssistField(root, pkg, text, node, proof)
                when {
                    result.accepted -> PhoneSubmission.Accepted
                    result == PhoneAssistFillResult.Rejected -> PhoneSubmission.Unconfirmed
                    else -> PhoneSubmission.Stale
                }
            }
        }
    } ?: PhoneSubmission.Stale

    private fun Node.belongs(window: Int, pkg: String) = windowId == window && packageName?.toString() == pkg && !sensitive()

    private fun <T : Any> visit(block: (Node, PhoneFrame, List<Node>) -> T): T? {
        if (!client.followsWindows) return null
        if (Build.VERSION.SDK_INT >= 33) service.clearCache()
        return service.withTargetRoot(client) { root ->
            val pkg = root.packageName?.toString() ?: return@withTargetRoot null
            val grant = client.grant
            if (!grant.canRead(pkg)) return@withTargetRoot null
            val window = root.windowId
            if (!root.refresh()) return@withTargetRoot null
            if (!root.belongs(window, pkg)) return@withTargetRoot null
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: return@withTargetRoot null
            val focused = root.findFocus(Node.FOCUS_INPUT)
            if (focused != null) {
                val confidential = !focused.belongs(root.windowId, pkg) || privateGuideLabel(focused.hintText?.toString().orEmpty())
                focused.recycle()
                if (confidential) return@withTargetRoot null
            }
            val borrowed = mutableListOf<Node>()
            val selected = mutableListOf<Node>()
            val items = mutableListOf<PhoneElement>()
            val pageLabels = mutableListOf<String>()
            var limited = false
            var detached = false
            var confidentialPage = false
            val canControl = grant.canControl(pkg)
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
                        PhoneRole.Text -> Unit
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
                ) return@withTargetRoot null
                if (detached) return@withTargetRoot null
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
                block(root, frame, selected)
            } finally {
                borrowed.forEach { it.recycle() }
            }
        }
    }
}
