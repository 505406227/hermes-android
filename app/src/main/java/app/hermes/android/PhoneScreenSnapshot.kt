package app.hermes.android

import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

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
) {
    override fun toString() = "PhoneFrame(size=${elements.size}, truncated=$truncated)"

    fun snapshot(): PhoneScreenSnapshot {
        val counts = elements.groupingBy { it.role to it.label }.eachCount()
        val visible =
            elements.mapIndexed { index, item ->
                val unique = counts[item.role to item.label] == 1
                PhoneScreenSnapshot.Node(
                    "n${index + 1}",
                    item.role,
                    item.label.take(160),
                    item.focused,
                    if (unique && !truncated && item.label.length <= 160) item.steps.toSet() else emptySet(),
                )
            }
        return PhoneScreenSnapshot(UUID.randomUUID().toString(), visible, truncated, packageName)
    }
}

internal class PhoneScreenSnapshot(
    val id: String,
    val nodes: List<Node>,
    val truncated: Boolean,
    // Local evidence only. Package names are not part of the serialized model input.
    val packageName: String = "",
) {
    class Node(
        val ref: String,
        val role: PhoneRole,
        val label: String,
        val focused: Boolean,
        val steps: Set<PhoneStep>,
    )

    fun toJson(): JSONObject {
        val items = JSONArray()
        for (node in nodes) {
            val item =
                JSONObject()
                    .put("ref", node.ref)
                    .put("role", if (node.role == PhoneRole.Editor) "edit" else node.role.name.lowercase())
                    .put("label", node.label)
                    .put("actions", JSONArray(node.steps.map { it.wireName() }))
            if (node.focused) item.put("focused", true)
            items.put(item)
        }
        return JSONObject()
            .put("snapshot_id", id)
            .put("truncated", truncated)
            .put("nodes", items)
    }
}

internal fun PhoneStep.wireName(): String =
    when (this) {
        PhoneStep.Observe -> "observe"
        PhoneStep.Forward -> "scroll_forward"
        PhoneStep.Backward -> "scroll_backward"
        PhoneStep.Open -> "click"
        PhoneStep.Focus -> "focus"
        PhoneStep.Insert -> "insert_text"
    }
