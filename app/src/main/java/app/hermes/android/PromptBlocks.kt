package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PromptPhase(
    val label: String,
) {
    First("首次对话"),
    Every("每轮对话"),
}

internal enum class ConditionField(
    val label: String,
    val choices: List<String> = emptyList(),
) {
    Battery("电量"),
    Charging("充电中", listOf("true", "false")),
    PowerSave("省电模式", listOf("true", "false")),
    Network("网络", listOf("Wi-Fi", "蜂窝网络", "有线网络", "蓝牙网络", "VPN", "无活动网络", "其他网络")),
}

internal enum class ConditionOp(
    val label: String,
) {
    Less("低于"),
    AtMost("不高于"),
    Equals("等于"),
    AtLeast("不低于"),
    Greater("高于"),
}

internal data class PhoneFacts(
    val battery: Int? = null,
    val charging: Boolean? = null,
    val powerSave: Boolean? = null,
    val network: String? = null,
    val full: Boolean = false,
) {
    val chargeLabel: String?
        get() =
            when {
                full -> "已充满"
                charging == true -> "正在充电"
                charging == false -> "未充电"
                else -> null
            }

    val powerLabel: String? get() = powerSave?.let { if (it) "省电模式开启" else "省电模式关闭" }

    fun tag(): String? =
        phoneTag(
            "device",
            "battery_pct" to battery,
            "charging" to charging,
            "full" to true.takeIf { full },
            "power_save" to powerSave,
            "network" to when (network) {
                "Wi-Fi" -> "wifi"
                "蜂窝网络" -> "cellular"
                "有线网络" -> "ethernet"
                "蓝牙网络" -> "bluetooth"
                "无活动网络" -> "offline"
                "VPN" -> "vpn"
                null -> null
                else -> "other"
            },
        ).takeUnless { it == "<device/>" }
}

/** Unknown deliberately remains distinct from an off switch or an unmet threshold. */
internal data class PromptCondition(
    val field: ConditionField,
    val op: ConditionOp,
    val value: String,
) {
    val valid: Boolean
        get() =
            if (this.field == ConditionField.Battery) {
                value.toIntOrNull()?.let { it in 0..100 } == true
            } else {
                op == ConditionOp.Equals && value in this.field.choices
            }

    val label: String
        get() =
            when (this.field) {
                ConditionField.Battery -> "电量${op.label}$value%"
                ConditionField.Network -> "网络为$value"
                else -> this.field.label + if (value == "true") " · 是" else " · 否"
            }

    fun matches(facts: PhoneFacts): Boolean? {
        if (!valid) return null
        return when (field) {
            ConditionField.Charging -> facts.charging?.let { it.toString() == value }
            ConditionField.PowerSave -> facts.powerSave?.let { it.toString() == value }
            ConditionField.Network -> facts.network?.let { it == value }
            ConditionField.Battery -> {
                val actual = facts.battery?.takeIf { it in 0..100 } ?: return null
                val target = value.toInt()
                when (op) {
                    ConditionOp.Less -> actual < target
                    ConditionOp.AtMost -> actual <= target
                    ConditionOp.Equals -> actual == target
                    ConditionOp.AtLeast -> actual >= target
                    ConditionOp.Greater -> actual > target
                }
            }
        }
    }
}

internal data class PromptBlock(
    val title: String = "",
    val body: String = "",
    val phase: PromptPhase = PromptPhase.Every,
    val enabled: Boolean = true,
    val group: String = "",
    val conditions: List<PromptCondition> = emptyList(),
    val any: Boolean = false,
) {
    val label: String get() =
        title
            .trim()
            .ifBlank {
                body
                    .trim()
                    .lineSequence()
                    .firstOrNull()
                    .orEmpty()
                    .take(24)
            }.ifBlank { "未命名区块" }

    fun skipped(facts: PhoneFacts): String? {
        if (conditions.isEmpty()) return null
        val checks = conditions.map { it.matches(facts) }
        return when {
            (if (any) true in checks else checks.all { it == true }) -> null
            null in checks && (any || false !in checks) -> "条件所需信息未知"
            else -> "条件未满足"
        }
    }

    override fun toString(): String = "PromptBlock($phase)"
}

private val timeWithOffset = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss xxx", Locale.ROOT)

internal enum class PromptVariable(
    val label: String,
    val sensor: Boolean = false,
) {
    LocalTime("本地时间"),
    Iso("ISO时间"),
    EpochSecond("Unix秒"),
    EpochMilli("Unix毫秒"),
    Zone("时区"),
    Battery("电量", true),
    Charging("充电状态", true),
    Power("省电模式", true),
    Network("网络", true),
    Device("设备类型"),
    Model("设备型号"),
    Version("系统版本"),
    Display("屏幕尺寸"),
    Location("位置"),
    Language("界面语言"),
    ;

    val token: String get() = "{{$label}}"
    val time: Boolean get() = this.ordinal <= Zone.ordinal

    fun value(
        snapshot: PhoneContextSnapshot,
        locationAllowed: Boolean = false,
    ): String? =
        when (this) {
            LocalTime -> snapshot.now.format(timeWithOffset)
            Iso -> snapshot.now.withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            EpochSecond -> snapshot.now.toEpochSecond().toString()
            EpochMilli ->
                snapshot.now
                    .toInstant()
                    .toEpochMilli()
                    .toString()
            Zone -> snapshot.now.zone.id
            Battery ->
                snapshot.facts.battery
                    ?.takeIf { it in 0..100 }
                    ?.let { "$it%" }
            Charging -> snapshot.facts.chargeLabel
            Power -> snapshot.facts.powerLabel
            Network -> snapshot.facts.network
            Device -> "Android 手机"
            Model -> snapshot.model
            Version -> snapshot.system
            Display -> snapshot.display
            Location -> snapshot.location?.tag?.takeIf { locationAllowed }
            Language -> snapshot.language
        }
}

internal data class PromptPreviewRow(
    val phase: PromptPhase,
    val title: String,
    val text: String = "",
    val reason: String? = null,
    val winner: String? = null,
    val source: String = "",
) {
    override fun toString(): String = "PromptPreviewRow($phase)"
}

internal data class PhonePromptPreview(
    val rows: List<PromptPreviewRow>,
    val locationUse: PhoneLocationPrecision? = null,
) {
    val text: String =
        PromptPhase.entries
            .map { phase ->
                rows.filter { it.phase == phase && it.text.isNotBlank() }.joinToString("\n") { it.text }
            }.filter { it.isNotEmpty() }
            .joinToString("\n\n")

    override fun toString(): String = "PhonePromptPreview(${rows.size})"
}

internal fun PhonePrompts.activeBlocks(first: Boolean): List<PromptBlock> =
    blocks
        .filter {
            it.enabled &&
                it.body.isNotBlank() &&
                (if (it.phase == PromptPhase.First) first && firstEnabled else everyEnabled)
        }.sortedBy { it.phase }

private val variableToken = Regex("\\{\\{([^{}\\n]+)\\}\\}")
private val variables = PromptVariable.entries.associateBy { it.label }

internal fun PhonePrompts.evaluateBlocks(
    first: Boolean,
    snapshot: PhoneContextSnapshot,
): List<PromptPreviewRow> {
    val winners = mutableMapOf<String, String>()
    return activeBlocks(first).map { item ->
        val empty = PromptPreviewRow(item.phase, item.label, source = item.body)
        item.skipped(snapshot.facts)?.let { return@map empty.copy(reason = it) }
        var missing: String? = null
        val rendered =
            variableToken.replace(item.body) { match ->
                val field = variables[match.groupValues[1]] ?: return@replace match.value
                field.value(snapshot, everyEnabled && location)?.takeIf { it.isNotBlank() } ?: run {
                    missing = field.label
                    ""
                }
            }
        if (missing != null) return@map empty.copy(reason = "${missing}不可用")
        val key = item.group.trim()
        if (key.isNotEmpty()) {
            val winner = winners[key]
            if (winner != null) return@map empty.copy(reason = "存在冲突", winner = winner)
            winners[key] = item.label
        }
        empty.copy(text = rendered)
    }
}

internal fun encodePromptBlocks(blocks: List<PromptBlock>): JSONArray =
    JSONArray().apply {
        for (item in blocks) {
            val checks = JSONArray()
            for (condition in item.conditions) {
                require(condition.valid)
                checks.put(
                    JSONObject()
                        .put("field", condition.field.name)
                        .put("op", condition.op.name)
                        .put("value", condition.value),
                )
            }
            put(
                JSONObject()
                    .put("title", item.title)
                    .put("body", item.body)
                    .put("phase", item.phase.name)
                    .put("enabled", item.enabled)
                    .put("group", item.group)
                    .put("any", item.any)
                    .put("conditions", checks),
            )
        }
    }

internal fun decodePromptBlocks(source: JSONArray): List<PromptBlock> =
    List(source.length()) { index ->
        val item = source.getJSONObject(index)
        val checks = item.getJSONArray("conditions")
        PromptBlock(
            title = item.get("title") as String,
            body = item.get("body") as String,
            phase = PromptPhase.valueOf(item.getString("phase")),
            enabled = item.get("enabled") as Boolean,
            group = item.get("group") as String,
            any = item.get("any") as Boolean,
            conditions =
                List(checks.length()) { position ->
                    val saved = checks.getJSONObject(position)
                    PromptCondition(
                        ConditionField.valueOf(saved.getString("field")),
                        ConditionOp.valueOf(saved.getString("op")),
                        saved.get("value") as String,
                    ).also { require(it.valid) }
                },
        )
    }
