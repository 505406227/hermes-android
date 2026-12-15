package app.hermes.android

internal fun ProfileCapabilitySnapshot.overviewText(): String {
    fun count(
        size: Int?,
        busy: Boolean,
        error: String?,
    ): String =
        when {
            !error.isNullOrBlank() -> "读取失败"
            size != null -> size.toString()
            busy -> "读取中"
            else -> "未读取"
        }
    val skillsText = count(skills?.size, skillsLoading, skillsError)
    val mcpText = count(mcpServers?.size, mcpLoading, mcpError)
    return "技能 $skillsText · MCP $mcpText"
}

internal data class SkillGroup(
    val key: String,
    val label: String,
    val count: Int,
)

// Only keys actually returned by this Bot are options. Never infer a category from a skill name.
private fun groupName(raw: String): String =
    when (raw) {
        "" -> "未分类"
        "research" -> "研究分析"
        "software-development" -> "软件开发"
        "productivity" -> "效率工具"
        "creative" -> "创意设计"
        "devops" -> "开发运维"
        "web" -> "网络工具"
        "media" -> "媒体"
        "note-taking" -> "笔记"
        "email" -> "电子邮件"
        "social-media" -> "社交媒体"
        "data-science" -> "数据科学"
        "web-development" -> "网站开发"
        "security" -> "安全"
        else -> raw
    }

internal fun extractSkillCategories(skills: List<SkillCapabilityItem>): List<String> = skills.map { it.category.trim() }.distinct()

internal fun skillGroups(skills: List<SkillCapabilityItem>): List<SkillGroup> {
    val counts = skills.groupingBy { it.category.trim() }.eachCount()
    val labels = counts.keys.groupingBy(::groupName).eachCount()
    return counts.map { (key, count) ->
        val name = groupName(key)
        val title =
            when {
                key == "全部分类" || key == "未分类" && "" in counts -> "$name（原名）"
                key.isNotEmpty() && name != key && labels.getValue(name) > 1 -> "$name（$key）"
                else -> name
            }
        SkillGroup(key, title, count)
    }
}

/** A null key means all groups. The empty key means the server supplied no category. */
internal fun filterSkillsLocally(
    skills: List<SkillCapabilityItem>,
    query: String,
    selectedCategory: String? = null,
): List<SkillCapabilityItem> {
    val key = selectedCategory?.trim()?.takeIf { selected -> skills.any { it.category.trim() == selected } }
    val text = query.trim()
    if (key == null && text.isEmpty()) return skills
    return skills.filter { item ->
        val category = item.category.trim()
        (key == null || category == key) &&
            (
                text.isEmpty() ||
                    item.name.contains(text, ignoreCase = true) ||
                    category.contains(text, ignoreCase = true) ||
                    groupName(category).contains(text, ignoreCase = true) ||
                    item.description.contains(text, ignoreCase = true)
            )
    }
}
