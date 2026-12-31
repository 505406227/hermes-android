package app.hermes.android

import org.json.JSONArray

/** Structured history carries its own chronological order. Flat legacy history still uses the row's reasoning field. */
internal fun orderedAssistantParts(
    content: JSONArray?,
    fromPreview: Boolean = false,
    truncated: Boolean = false,
): List<Part> {
    if (content == null) return emptyList()
    val parts = mutableListOf<Part>()
    var reason = 0
    for (index in 0 until content.length()) {
        val block = content.optJSONObject(index) ?: continue
        val text = block.nativeText("text").ifBlank { block.nativeText("content") }
        when (block.clean("type")) {
            "thinking", "reasoning", "reasoning_text", "reasoning_content" -> {
                val thought = block.nativeText("thinking").ifBlank { block.nativeText("reasoning") }.ifBlank { text }
                if (thought.isNotBlank()) parts += Part.Reasoning(reason++, thought, 0L, done = true)
            }
            "tool_use", "tool_call", "function_call" -> {
                val function = block.optJSONObject("function")
                val name = block.clean("name").ifBlank { function?.clean("name").orEmpty() }.ifBlank { "工具" }
                val args = (block.toolArguments() ?: function?.toolArguments())?.toString().orEmpty()
                val id = block.clean("call_id").ifBlank { block.clean("id") }
                val device = if (fromPreview) block.toolDevice(name, true) else deviceFromArguments(name, args)
                parts += Part.Tool(id, name, "completed", args, "", 0L, false, device = device)
            }
            "tool_result", "function_call_output" -> {
                val id = block.clean("tool_use_id").ifBlank { block.clean("call_id") }
                val result = block.nativeText("output").ifBlank { text }
                val matched = parts.indexOfLast { it is Part.Tool && id.isNotBlank() && it.callId == id }
                val tool =
                    (parts.getOrNull(matched) as? Part.Tool)
                        ?: Part.Tool(id, block.clean("name").ifBlank { "工具" }, "completed", "", "", 0L, false)
                val previewOutcome = if (fromPreview) nativeToolOutcomeFromPreviewStatus(block.clean("mo_tool_status")) else null
                val outcome =
                    previewOutcome
                        ?: if (truncated || block.optBoolean("truncated")) {
                            if (block.opt("is_error") == true) NativeToolOutcome.Failed else NativeToolOutcome.Completed
                        } else {
                            classifyNativeToolOutcome(
                                tool.name,
                                block.optJSONObject("output") ?: block.optJSONObject("content") ?: result,
                                block.opt("is_error") as? Boolean,
                            )
                        }
                val filled = tool.copy(result = result, failed = outcome.countsAsFailed, status = outcome.wireStatus)
                if (matched >= 0) parts[matched] = filled else parts += filled
            }
            else -> if (text.isNotBlank()) parts += Part.Text(text)
        }
    }
    return parts.takeIf { list -> list.any { it !is Part.Text } }.orEmpty()
}
