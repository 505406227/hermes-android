package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal data class SavedPrompt(
    val name: String,
    val blocks: List<PromptBlock>,
    val snippet: Boolean = false,
) {
    fun checked(): SavedPrompt {
        require(name.isNotBlank() && blocks.isNotEmpty() && blocks.none { it.body.isBlank() })
        if (snippet) {
            val fragment = blocks.single()
            require(fragment.enabled && fragment.conditions.isEmpty() && fragment.group.isBlank())
        }
        return this
    }

    override fun toString(): String = "SavedPrompt(${blocks.size})"
}

internal val dailyPrompt =
    SavedPrompt(
        "日常搭子",
        listOf(
            PromptBlock("沟通方式", "默认用中文，先说结论，必要时补充理由。", phase = PromptPhase.First),
            PromptBlock("设备适配", "我在用{{设备类型}}，长步骤分段展示。", phase = PromptPhase.First),
            PromptBlock("协作边界", "看到的内容和推测分开说，操作完成后再报告结果。", phase = PromptPhase.First),
            PromptBlock("当前环境", "本机发送时间 {{本地时间}}"),
        ),
    )

internal fun PhonePrompts.applyBlocks(
    selected: List<PromptBlock>,
    replace: Boolean,
): PhonePrompts {
    val replaced = if (replace) selected.map { it.phase }.toSet() else emptySet()
    return copy(blocks = (blocks.filterNot { it.phase in replaced } + selected).sortedBy { it.phase })
}

internal fun encodePromptItems(items: List<SavedPrompt>): JSONArray {
    val entries = JSONArray()
    for (item in items) {
        item.checked()
        entries.put(
            JSONObject()
                .put("name", item.name)
                .put("snippet", item.snippet)
                .put("blocks", encodePromptBlocks(item.blocks)),
        )
    }
    return entries
}

internal fun encodePromptLibrary(items: List<SavedPrompt>): String =
    JSONObject()
        .put("format", "hermes-mobile-prompts")
        .put("version", 1)
        .put("items", encodePromptItems(items))
        .toString(2)

internal fun decodePromptLibrary(raw: String): List<SavedPrompt> {
    val data = StrictJsonReader(raw, maxDepth = 16, maxKeys = 128).read() as JSONObject
    require(data.get("format") == "hermes-mobile-prompts" && data.get("version") == 1)
    val items = data.getJSONArray("items")
    require(items.length() > 0)
    return decodePromptItems(items)
}

internal fun decodePromptItems(items: JSONArray): List<SavedPrompt> =
    List(items.length()) { index ->
        val row = items.getJSONObject(index)
        SavedPrompt(
            row.get("name") as String,
            decodePromptBlocks(row.getJSONArray("blocks")),
            row.get("snippet") as Boolean,
        ).checked()
    }

internal fun mergePromptLibrary(
    saved: List<SavedPrompt>,
    additions: List<SavedPrompt>,
): List<SavedPrompt> {
    val used = (saved.map { it.name } + dailyPrompt.name).toMutableSet()
    val suffixes = mutableMapOf<String, Int>()
    return saved +
        additions.map { item ->
            item.checked()
            val name = item.name.trim()
            var candidate = name
            var count = suffixes[name] ?: 2
            while (!used.add(candidate)) candidate = "$name (${count++})"
            suffixes[name] = count
            item.copy(name = candidate)
        }
}
