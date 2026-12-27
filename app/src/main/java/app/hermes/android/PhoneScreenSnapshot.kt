package app.hermes.android

import okio.ByteString.Companion.encodeUtf8

internal enum class PhoneStep { Forward, Backward, ScrollLeft, ScrollRight, Open, LongClick, Focus, Insert }

internal fun phoneTextDigest(text: String): String = text.encodeUtf8().sha256().hex()

@ConsistentCopyVisibility
internal data class PhoneEditorProof private constructor(
    val digest: String,
    val start: Int,
    val end: Int,
) {
    companion object {
        fun capture(
            text: String,
            start: Int,
            end: Int,
        ) = PhoneEditorProof(phoneTextDigest(text), start, end)
    }

    override fun toString() = "PhoneEditorProof(redacted)"
}

internal enum class PhoneRole { Text, Button, Scroll, Editor }

/** The Android reader admits labels before building these records. Never keep a node or original draft. */
internal data class PhoneElement(
    val path: String,
    val role: PhoneRole,
    val label: String,
    val bounds: String,
    val steps: Set<PhoneStep> = emptySet(),
    val focused: Boolean = false,
    val editor: PhoneEditorProof? = null,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val fullLabelDigest: String? = null,
) {
    override fun toString() = "PhoneElement($role)"
}

internal data class PhoneFrame(
    val window: Int,
    val display: Int,
    val rotation: Int,
    val elements: List<PhoneElement>,
    val truncated: Boolean = false,
    val packageName: String = "",
    val redactedBoxes: List<GuideVisualBox> = emptyList(),
    val hasVisibleEditable: Boolean = false,
    val destructiveDialog: Boolean = false,
) {
    fun sameWindow(other: PhoneFrame): Boolean =
        window == other.window &&
            packageName == other.packageName &&
            display == other.display &&
            rotation == other.rotation

    override fun toString() = "PhoneFrame(size=${elements.size}, truncated=$truncated)"
}
