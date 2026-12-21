package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal enum class WorkgroupStage(
    val wire: String,
    val label: String,
    val openAction: String,
) {
    SCREENING("screening", "投前初筛", "开投前会"),
    DILIGENCE("diligence", "投中尽调", "开尽调会"),
    DECISION("decision", "投决与交易", "开投决与交易会"),
    PORTFOLIO("portfolio", "投后跟踪", "开投后跟踪会"),
    REQUIREMENTS("requirements", "需求对齐", "开需求对齐会"),
    DESIGN("design", "实现讨论", "开实现讨论会"),
    DEVELOPMENT("development", "开发联调", "开开发联调会"),
    VALIDATION("validation", "独立验收", "开独立验收会"),
    OPERATIONS("operations", "发布与运行", "开发布与运行会"),
    ;

    val next: WorkgroupStage?
        get() =
            when (this) {
                SCREENING -> DILIGENCE
                DILIGENCE -> DECISION
                DECISION -> PORTFOLIO
                REQUIREMENTS -> DESIGN
                DESIGN -> DEVELOPMENT
                DEVELOPMENT -> VALIDATION
                VALIDATION -> OPERATIONS
                PORTFOLIO, OPERATIONS -> null
            }
}

internal data class WorkgroupRole(
    val id: String,
    val title: String,
    val description: String,
    val soul: String,
)

internal data class WorkgroupProposal(
    val project: String,
    val stage: WorkgroupStage,
    val brief: String,
    val members: List<String> = emptyList(),
    val roles: List<WorkgroupRole> = emptyList(),
    val handoff: String = "",
) {
    fun openingForDraft(
        current: String,
        previous: WorkgroupProposal?,
    ): String = if (current.isNotBlank() && current != previous?.openingText()) current else openingText()

    fun openingText(): String {
        val duties =
            roles
                .map { role ->
                    listOf(role.title.trim().ifBlank { role.id }, role.description.trim(), role.soul.trim())
                        .filter(String::isNotBlank)
                        .joinToString("\n")
                }.filter(String::isNotBlank)
        return listOf(
            "${project.trim()} · ${stage.label}",
            brief.trim(),
            duties.takeIf { it.isNotEmpty() }?.joinToString("\n\n", prefix = "会议职责说明\n").orEmpty(),
            handoff.trim(),
        ).filter(String::isNotBlank).joinToString("\n\n")
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("project", project)
            .put("stage", stage.wire)
            .put("brief", brief)
            .apply { if (handoff.isNotEmpty()) put("handoff_sheet", handoff) }
            .put("members", JSONArray(members))
            .put(
                "roles",
                JSONArray(
                    roles.map {
                        JSONObject()
                            .put("id", it.id)
                            .put("title", it.title)
                            .put("description", it.description)
                            .put("soul", it.soul)
                    },
                ),
            )
}

internal const val MAX_WORKGROUP_PROJECT = 80
internal const val MAX_WORKGROUP_BRIEF = 4000
internal const val MAX_HANDOFF_SHEET = 16000
internal const val MAX_WORKGROUP_TITLE = 64
internal const val MAX_WORKGROUP_DESCRIPTION = 280
internal const val MAX_WORKGROUP_SOUL = 16000
internal const val MAX_WORKGROUP_MEMBERS = 6
private val reservedWorkgroupIds = setOf("default", "hermes", "test", "tmp", "root", "sudo")
private val draftRoleId = Regex("[a-z0-9_-]{0,64}")

internal fun validWorkgroupText(
    value: String,
    limit: Int,
    singleLine: Boolean,
): Boolean {
    if (value.length > limit * 2 || value.codePointCount(0, value.length) > limit) return false
    return value.codePoints().noneMatch { code ->
        val newline = code == '\n'.code || code == '\r'.code || code == '\t'.code
        (Character.isISOControl(code) && (singleLine || !newline)) ||
            (singleLine && code in 0x2028..0x2029) ||
            code in 0x202a..0x202e ||
            code in 0x2066..0x2069 ||
            code in 0xd800..0xdfff
    }
}

internal fun workgroupProjectError(value: String): String? =
    when {
        value.isBlank() -> "请填写项目名称"
        !validWorkgroupText(value, MAX_WORKGROUP_PROJECT, true) -> "项目名称限 80 字，使用单行文字"
        else -> null
    }

internal fun workgroupBriefError(value: String): String? =
    when {
        value.isBlank() -> "请填写本阶段议题"
        !validWorkgroupText(value, MAX_WORKGROUP_BRIEF, false) -> "议题限 4000 字，请使用可读文字"
        else -> null
    }

internal fun WorkgroupRole.validationError(): String? =
    when {
        !nativeProfileName.matches(id) -> "岗位 ID 须以小写字母或数字开头，最多 64 位，可含短横线和下划线"
        id in reservedWorkgroupIds -> "此岗位 ID 已保留"
        title.isBlank() || !validWorkgroupText(title, MAX_WORKGROUP_TITLE, true) -> "岗位名称需填写 1 至 64 字单行文字"
        description.isBlank() || !validWorkgroupText(description, MAX_WORKGROUP_DESCRIPTION, false) -> "岗位职责需填写 1 至 280 字"
        soul.isBlank() || !validWorkgroupText(soul, MAX_WORKGROUP_SOUL, false) -> "岗位说明需填写 1 至 16000 字"
        else -> null
    }

private fun WorkgroupRole.validDraft(): Boolean =
    draftRoleId.matches(id) &&
        validWorkgroupText(title, MAX_WORKGROUP_TITLE, true) &&
        validWorkgroupText(description, MAX_WORKGROUP_DESCRIPTION, false) &&
        validWorkgroupText(soul, MAX_WORKGROUP_SOUL, false)

private val proposalKeys = setOf("project", "stage", "brief", "members", "roles")
private val roleKeys = setOf("id", "title", "description", "soul")

private fun JSONObject.workgroupEntries(key: String): List<Any>? {
    if (!has(key)) return emptyList()
    val array = optJSONArray(key) ?: return null
    if (array.length() > MAX_WORKGROUP_MEMBERS) return null
    return List(array.length()) { array.opt(it) ?: return null }
}

internal fun readWorkgroupDraft(data: JSONObject): WorkgroupProposal? {
    if (data.keys().asSequence().any { it !in proposalKeys && it != "handoff_sheet" }) return null
    val project = data.opt("project") as? String ?: return null
    val brief = data.opt("brief") as? String ?: return null
    if (!validWorkgroupText(project, MAX_WORKGROUP_PROJECT, true) || !validWorkgroupText(brief, MAX_WORKGROUP_BRIEF, false)) return null
    val stage = WorkgroupStage.entries.find { it.wire == data.opt("stage") } ?: return null
    val members =
        data.workgroupEntries("members")?.map { value ->
            (value as? String)?.takeIf(nativeProfileName::matches) ?: return null
        } ?: return null
    val roles =
        data.workgroupEntries("roles")?.map { value ->
            val role = value as? JSONObject ?: return null
            if (role.keys().asSequence().any { it !in roleKeys }) return null

            fun field(key: String) = role.opt(key) as? String
            WorkgroupRole(
                field("id") ?: return null,
                field("title") ?: return null,
                field("description") ?: return null,
                field("soul") ?: return null,
            ).takeIf { it.validDraft() } ?: return null
        } ?: return null
    if (members.distinct().size != members.size) return null
    val handoff = if (data.has("handoff_sheet")) data.opt("handoff_sheet") as? String ?: return null else ""
    if (!validWorkgroupText(handoff, MAX_HANDOFF_SHEET, false)) return null
    return WorkgroupProposal(project, stage, brief, members, roles, handoff)
}

internal fun parseWorkgroupProposal(data: JSONObject): WorkgroupProposal? =
    data.takeUnless { it.has("handoff_sheet") }?.let(::readWorkgroupDraft)?.takeIf { plan ->
        plan.project.isNotBlank() &&
            plan.brief.isNotBlank() &&
            plan.roles.distinctBy { it.id }.size == plan.roles.size &&
            plan.roles.all { it.validationError() == null }
    }
