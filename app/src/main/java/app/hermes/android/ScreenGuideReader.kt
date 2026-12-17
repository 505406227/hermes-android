package app.hermes.android

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo as Node

/** Borrow Android nodes only inside one foreground, main-thread read. No coordinates are ever executed. */
internal class ScreenGuideReader(
    private val service: PhoneAssistService,
    private val client: PhoneTaskControl,
    private val pkg: String,
    private val owner: () -> PhoneTaskBinding?,
    private val covered: (Rect) -> Boolean,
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
        val node = nodes.getOrNull(current.elements.indexOf(element)) ?: return@visit PhoneSubmission.Stale
        if (!node.refresh() || !node.belongs(root.windowId) || !node.isVisibleToUser || !node.isEnabled ||
            !service.permitsControl(client, step) || owner() == null
        ) return@visit PhoneSubmission.Stale
        val bounds = Rect().also(node::getBoundsInScreen)
        if (bounds.flattenToString() != element.bounds ||
            (element.role != PhoneRole.Scroll && covered(bounds))
        ) return@visit PhoneSubmission.Stale
        fun submit(action: Int, receipt: PhoneSubmission): PhoneSubmission =
            if (node.performAction(action)) receipt else PhoneSubmission.Unconfirmed
        when (step) {
            PhoneStep.Forward -> submit(Node.ACTION_SCROLL_FORWARD, PhoneSubmission.Moved)
            PhoneStep.Backward -> submit(Node.ACTION_SCROLL_BACKWARD, PhoneSubmission.Moved)
            PhoneStep.Open -> {
                if (!mayClickGuideLabel(element.label) || node.isCheckable) return@visit PhoneSubmission.Stale
                submit(Node.ACTION_CLICK, PhoneSubmission.Opened)
            }
            PhoneStep.Focus -> submit(Node.ACTION_FOCUS, PhoneSubmission.Focused)
            PhoneStep.Insert -> {
                val proof = element.editor ?: return@visit PhoneSubmission.Stale
                if (text.isNullOrBlank() || privateGuideLabel(text)) return@visit PhoneSubmission.Stale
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

    private fun Node.belongs(window: Int) = windowId == window && packageName?.toString() == pkg && !sensitive()

    private fun <T> visit(block: (Node, PhoneFrame, List<Node>) -> T): T? {
        if (owner() == null) return null
        if (Build.VERSION.SDK_INT >= 33) service.clearCache()
        return service.withTargetRoot(client) { root ->
            if (!root.refresh() || !root.belongs(root.windowId)) return@withTargetRoot null
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: return@withTargetRoot null
            val focused = root.findFocus(Node.FOCUS_INPUT)
            if (focused != null) {
                val confidential = !focused.belongs(root.windowId) || privateGuideLabel(focused.hintText?.toString().orEmpty())
                focused.recycle()
                if (confidential) return@withTargetRoot null
            }
            val borrowed = mutableListOf<Node>()
            val selected = mutableListOf<Node>()
            val items = mutableListOf<PhoneElement>()
            var limited = false
            var confidentialPage = false
            val canFill = PhoneAssist.policy(service).canFill
            fun collect(node: Node, path: String, depth: Int): String? {
                if (limited || confidentialPage || depth > 40 || borrowed.size > 380 || items.size > 100) {
                    limited = true
                    return null
                }
                if (node.windowId != root.windowId || node.packageName?.toString() != pkg) return null
                if (node.sensitive()) {
                    if (node.isVisibleToUser) confidentialPage = true
                    return null
                }
                val editor = node.isEditable || node.actionList.any { it.id == Node.ACTION_SET_TEXT }
                val rect = Rect().also(node::getBoundsInScreen)
                val visible = node.isVisibleToUser && !rect.isEmpty
                // Never read an editor's current contents as its label, including when empty.
                val own = when {
                    !visible -> ""
                    editor -> node.hintText?.toString()?.take(80)?.ifBlank { null } ?: "输入框"
                    else -> (node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription)?.toString().orEmpty()
                }.trim().take(180)
                if (visible && (privateGuideLabel(own) ||
                        privateGuideLabel(node.contentDescription?.toString().orEmpty()) ||
                        privateGuideLabel(node.hintText?.toString().orEmpty()) ||
                        (!editor && privateGuideLabel(node.text?.toString().orEmpty())))
                ) {
                    confidentialPage = true
                    return null
                }
                val children = mutableListOf<String>()
                if (!editor) {
                    for (i in 0 until node.childCount) {
                        if (limited || i > 380) {
                            limited = true
                            break
                        }
                        val child = node.getChild(i) ?: continue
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
                var proof: PhoneEditorProof? = null
                val steps = buildSet {
                    if (!node.isEnabled) return@buildSet
                    when (role) {
                        PhoneRole.Button -> if (mayClickGuideLabel(label) && !node.isCheckable) add(PhoneStep.Open)
                        PhoneRole.Scroll -> {
                            if (Node.ACTION_SCROLL_FORWARD in actions) add(PhoneStep.Forward)
                            if (Node.ACTION_SCROLL_BACKWARD in actions) add(PhoneStep.Backward)
                        }
                        PhoneRole.Editor -> {
                            if (!canFill) return@buildSet
                            if (!node.isFocused && Node.ACTION_FOCUS in actions) add(PhoneStep.Focus)
                            if (node.isFocused && Node.ACTION_SET_TEXT in actions) {
                                val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                                if (text.length <= 64_000 && node.textSelectionStart == node.textSelectionEnd) {
                                    proof = PhoneEditorProof.capture(text, node.textSelectionStart, node.textSelectionEnd)
                                    add(PhoneStep.Insert)
                                }
                            }
                        }
                        PhoneRole.Text -> Unit
                    }
                }
                items.add(PhoneElement(path, role, label, rect.flattenToString(), steps, node.isFocused, proof))
                selected.add(node)
                return label.takeIf { role == PhoneRole.Text }
            }
            try {
                collect(root, "0", 0)
                if (confidentialPage || privateGuidePage(items.asSequence().map { it.label })) return@withTargetRoot null
                block(root, PhoneFrame(root.windowId, display.displayId, display.rotation, items, limited), selected)
            } finally {
                borrowed.forEach { it.recycle() }
            }
        }
    }
}
