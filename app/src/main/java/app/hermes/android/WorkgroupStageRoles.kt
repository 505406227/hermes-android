package app.hermes.android

// Optional names for the editor. Only the user's selection and text enter a meeting draft.
private fun role(
    id: String,
    title: String,
) = WorkgroupRole(id, title, "", "")

private val red = role("red-review", "红方质询")
private val blue = role("blue-review", "蓝方举证")
private val product = role("product-analyst", "需求分析")
private val qa = role("acceptance-review", "独立验收")

internal fun workgroupStageRoles(stage: WorkgroupStage): List<WorkgroupRole> =
    when (stage) {
        WorkgroupStage.SCREENING ->
            listOf(
                role("deal-sourcing", "项目初筛"),
                role("market-research", "市场研究"),
                red,
                blue,
            )
        WorkgroupStage.DILIGENCE ->
            listOf(
                role("customer-diligence", "客户尽调"),
                role("financial-diligence", "财务尽调"),
                red,
                blue,
            )
        WorkgroupStage.DECISION ->
            listOf(
                role("investment-memo", "投决执笔"),
                role("deal-terms", "交易条款"),
                red,
                blue,
            )
        WorkgroupStage.PORTFOLIO ->
            listOf(
                role("portfolio-ops", "投后跟踪"),
                role("founder-support", "投后支持"),
                red,
                blue,
            )
        WorkgroupStage.REQUIREMENTS ->
            listOf(
                product,
                role("user-research", "用户研究"),
                qa,
                red,
                blue,
            )
        WorkgroupStage.DESIGN ->
            listOf(
                product,
                role("system-design", "方案设计"),
                red,
                blue,
            )
        WorkgroupStage.DEVELOPMENT ->
            listOf(
                role("implementation", "功能开发"),
                role("integration", "联调"),
                qa,
                red,
                blue,
            )
        WorkgroupStage.VALIDATION -> listOf(qa, red, blue)
        WorkgroupStage.OPERATIONS ->
            listOf(
                role("release-ops", "发布运行"),
                qa,
                red,
                blue,
            )
    }
