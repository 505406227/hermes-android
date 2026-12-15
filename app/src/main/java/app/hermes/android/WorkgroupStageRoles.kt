package app.hermes.android

import org.json.JSONObject

internal const val MEETING_REQUEST = "请 MO 筹备会议"

internal fun withMeetingRequest(text: String): String =
    if (text.lineSequence().first().trim() == MEETING_REQUEST) text else MEETING_REQUEST + "\n" + text

/** Used only by the explicit meeting action. The complete result is visible in the composer. */
internal fun prepareMeetingDraft(
    input: String,
    seats: List<String>?,
    label: (String) -> String?,
): String {
    val text = withMeetingRequest(input)
    if (workgroupProposalGuide in text) return text
    val directory =
        if (seats == null) {
            "手机尚未取得本群主的可邀请名单，请先拟议题和职责说明，成员留待核对。"
        } else {
            val members = JSONObject()
            seats.filter(nativeProfileName::matches).distinct().take(129).forEach { id ->
                members.put(id, label(id).orEmpty().take(48).filterNot(Char::isISOControl))
            }
            "手机上次核对的可邀请成员如下（已有 Bot 的 ID 与显示名）。首次发送时会重新核对群席。职责说明随会议议题发给群成员。\n$members"
        }
    return listOf(text, workgroupProposalGuide, directory).joinToString("\n\n")
}

internal fun WorkgroupProposal.meetingOpening(): String {
    val next = stage.next ?: return openingText()
    val example = JSONObject().put("project", project).put("stage", next.wire).put("brief", "下一阶段要验证的问题")
    return openingText() + "\n\n请各自署名回应，有分歧时用 @成员 提出具体问题。准备进入「${next.label}」时，请先写出共识、分歧和证据，再在末尾用一个 mo-workroom 围栏代码块给出交接草案，例如 " +
        example.toString() +
        "。"
}

private fun role(
    id: String,
    title: String,
    remit: String,
    handoff: String,
) = WorkgroupRole(
    id,
    title,
    remit,
    "你担任$title。$remit。每次发言围绕当前议题，区分已核实的事实、假设和缺口，标明来源或可复查的依据。$handoff。需要另一岗位核对时，点名提出一个具体问题。遇到缺少的材料就列为待补。",
)

private val red = role("red-review", "红方质询", "独立质询当前主张，每次挑一个足以改变决定的假设", "交付可检验的反例、触发条件、所需证据以及撤回质疑的条件")
private val blue = role("blue-review", "蓝方举证", "逐条回应质疑，复核提出方证据和适用范围", "分别列出能回应的证据、承认的缺口及下一项最低成本验证")
private val product = role("product-analyst", "需求分析", "从使用场景追问目标、参与者和边界", "交付具体用户旅程、验收样例与待决定事项")
private val qa = role("acceptance-review", "独立验收", "依据可复现样例检验交付，覆盖失败与恢复路径", "列出环境、输入、预期、实测结果和仍未覆盖的范围")

internal fun workgroupStageRoles(stage: WorkgroupStage): List<WorkgroupRole> =
    when (stage) {
        WorkgroupStage.SCREENING ->
            listOf(
                role("deal-sourcing", "项目初筛", "梳理团队、产品、融资阶段和本轮待决问题", "交付一页初筛意见及继续调查的门槛"),
                role("market-research", "市场研究", "核验市场定义、客户需求及可比公司", "给出带来源和日期的可比数据与反例"),
                red,
                blue,
            )
        WorkgroupStage.DILIGENCE ->
            listOf(
                role("customer-diligence", "客户尽调", "复核访谈、留存、付费和获客证据", "标出样本选择偏差与下一项验证"),
                role("financial-diligence", "财务尽调", "逐项核对收入口径、现金消耗与资金跑道", "交付可复算的假设表和上下行情景"),
                red,
                blue,
            )
        WorkgroupStage.DECISION ->
            listOf(
                role("investment-memo", "投决执笔", "汇总尽调分歧、估值与投决条件", "提交可选择的决定及每一项的证据和保留意见"),
                role("deal-terms", "交易条款", "梳理经济条款、治理权与交割前置条件", "标明需律师或投资人最终确认的条款"),
                red,
                blue,
            )
        WorkgroupStage.PORTFOLIO ->
            listOf(
                role("portfolio-ops", "投后跟踪", "核对里程碑、资金跑道和近期经营信号", "整理负责人、观察指标、复查日期与升级条件"),
                role("founder-support", "投后支持", "把经营难点拆成可验证的具体支持行动", "列出已同意的下一步与所需资源"),
                red,
                blue,
            )
        WorkgroupStage.REQUIREMENTS ->
            listOf(
                product,
                role("user-research", "用户研究", "核验谁在什么情况下遇到问题和现有做法", "提供场景证据及仍待访谈的问题"),
                qa,
                red,
                blue,
            )
        WorkgroupStage.DESIGN ->
            listOf(
                product,
                role("system-design", "方案设计", "比较候选实现、系统边界和接口约束", "交付方案取舍、集成约定与验证样例"),
                red,
                blue,
            )
        WorkgroupStage.DEVELOPMENT ->
            listOf(
                role("implementation", "功能开发", "按约定实现最小完整业务流程并解释变更", "交付实际改动、关键约束和复现步骤"),
                role("integration", "联调", "核对上下游接口、失败状态与数据一致性", "交付端到端证据、未打通接口和负责人"),
                qa,
                red,
                blue,
            )
        WorkgroupStage.VALIDATION -> listOf(qa, red, blue)
        WorkgroupStage.OPERATIONS ->
            listOf(
                role("release-ops", "发布运行", "核对发布前置条件、监测和回退步骤", "交付上线观察结果、回退触发条件和交接清单"),
                qa,
                red,
                blue,
            )
    }
