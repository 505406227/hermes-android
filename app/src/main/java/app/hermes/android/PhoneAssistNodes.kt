package app.hermes.android

import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo

internal fun privatePhoneAssistInput(inputType: Int): Boolean {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        InputType.TYPE_CLASS_TEXT ->
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        else -> false
    }
}

internal fun AccessibilityNodeInfo.sensitive(): Boolean = isPassword || privatePhoneAssistInput(inputType) || isAccessibilityDataSensitive

internal fun capturePhoneAssistPage(
    root: AccessibilityNodeInfo,
    app: PhoneAssistTarget,
): PhoneAssistDraft? {
    if (root.packageName?.toString() != app.pkg || root.sensitive()) return null
    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    if (focused != null) {
        val isPrivate = focused.windowId != root.windowId || focused.packageName?.toString() != app.pkg || focused.sensitive()
        focused.recycle()
        if (isPrivate) return null
    }
    val out = StringBuilder()
    var previous = ""
    var remaining = 500
    var cut = false

    fun visit(
        node: AccessibilityNodeInfo,
        depth: Int,
    ) {
        if (node.packageName?.toString() != app.pkg || node.windowId != root.windowId || node.sensitive()) return
        // The user's existing draft belongs to the source app. Never copy an editable subtree into page text.
        if (node.isEditable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) return
        if (node.isVisibleToUser) {
            val value = (node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription)?.toString()?.trim().orEmpty()
            if (value.isNotEmpty() && value != previous) {
                if (out.isNotEmpty()) out.append('\n')
                val available = (12_000 - out.length).coerceAtLeast(0)
                out.append(value.take(available))
                if (value.length > available) cut = true
                previous = value
            }
        }
        for (index in 0 until node.childCount) {
            if (cut) return
            if (remaining-- <= 0 || depth >= 50 || out.length >= 12_000) {
                cut = true
                return
            }
            val child = node.getChild(index) ?: continue
            try {
                visit(child, depth + 1)
            } finally {
                child.recycle()
            }
        }
    }
    visit(root, 0)
    return out.toString().takeIf { it.isNotBlank() }?.let { PhoneAssistDraft(app.label, it, cut) }
}

internal enum class PhoneAssistFillResult(
    val message: String?,
    val accepted: Boolean = false,
) {
    PickField("请先点选目标应用的输入框"),
    Private("这个输入框用于敏感内容"),
    TooLong("输入框容纳不下这段回复"),
    Rejected("目标应用未接受填入"),
    Requested("请确认文字是否已填入", true),
    Filled(null, true),
}

internal fun insertPhoneAssistText(
    original: String,
    addition: String,
    start: Int,
    end: Int,
): String {
    if (start !in 0..original.length || end !in 0..original.length) return original + addition
    return original.replaceRange(minOf(start, end), maxOf(start, end), addition)
}

internal fun fillPhoneAssistField(
    root: AccessibilityNodeInfo,
    pkg: String,
    reply: String,
    selected: AccessibilityNodeInfo? = null,
    expected: PhoneEditorProof? = null,
    beginInput: () -> Boolean = { true },
): PhoneAssistFillResult {
    val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return PhoneAssistFillResult.PickField
    try {
        if (selected != null && selected != node) return PhoneAssistFillResult.PickField
        if (node.packageName?.toString() != pkg || node.windowId != root.windowId) return PhoneAssistFillResult.PickField
        if (root.sensitive() || node.sensitive()) return PhoneAssistFillResult.Private
        if (!node.isVisibleToUser ||
            !node.isEnabled ||
            !node.isFocused ||
            !node.isEditable ||
            node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        ) {
            return PhoneAssistFillResult.PickField
        }
        val original = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        if (expected != null && expected != PhoneEditorProof.capture(original, node.textSelectionStart, node.textSelectionEnd)) {
            return PhoneAssistFillResult.PickField
        }
        val value = insertPhoneAssistText(original, reply, node.textSelectionStart, node.textSelectionEnd)
        if (value.length > 64_000 || (node.maxTextLength >= 0 && value.length > node.maxTextLength)) return PhoneAssistFillResult.TooLong
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (!beginInput()) return PhoneAssistFillResult.PickField
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return PhoneAssistFillResult.Rejected
        return if (node.refresh() && node.text?.toString() == value) PhoneAssistFillResult.Filled else PhoneAssistFillResult.Requested
    } finally {
        node.recycle()
    }
}

/** Scroll one vertical container in the page the user selected. Never tap a "next" link. */
internal fun scrollReadingPage(
    root: AccessibilityNodeInfo,
    pkg: String,
): Boolean {
    var left = 500

    fun visit(
        node: AccessibilityNodeInfo,
        depth: Int,
    ): Boolean {
        if (--left < 0 ||
            depth > 50 ||
            node.packageName?.toString() != pkg ||
            node.windowId != root.windowId ||
            !node.isVisibleToUser ||
            node.isEditable ||
            node.sensitive()
        ) {
            return false
        }
        if (node.isEnabled && node.isScrollable) {
            val down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            val actions = node.actionList
            if (actions.any { it.id == down }) return node.performAction(down)
            if (actions.none { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id } &&
                actions.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
            ) {
                return node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
        }
        for (i in 0 until node.childCount) {
            if (left <= 0) break
            val child = node.getChild(i) ?: continue
            try {
                if (visit(child, depth + 1)) return true
            } finally {
                child.recycle()
            }
        }
        return false
    }
    return visit(root, 0)
}
