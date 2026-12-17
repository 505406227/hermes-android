package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenGuidePlanTest {
    private fun control(ref: String, label: String) =
        PhoneScreenSnapshot.Node(ref, PhoneRole.Button, label, false, setOf(PhoneStep.Open))

    private val nodes = listOf(
        control("n1", "蓝莓"),
        control("n2", "提交"),
        PhoneScreenSnapshot.Node("n4", PhoneRole.Editor, "备注", true, setOf(PhoneStep.Insert)),
        PhoneScreenSnapshot.Node("n5", PhoneRole.Scroll, "列表", false, setOf(PhoneStep.Forward)),
    )

    private fun ask(mode: GuideMode = GuideMode.Assist, screen: List<PhoneScreenSnapshot.Node> = nodes) =
        GuideQuestion(GuideGoal("备注填入两份", mode), PhoneScreenSnapshot("private-frame-id", screen, false), emptyList())

    @Test fun explicitDraftTargetsJustOneVisibleEditorAndNeverSubmits() {
        fun draft(request: String, screen: List<PhoneScreenSnapshot.Node> = nodes, done: List<String> = emptyList()) =
            GuideQuestion(GuideGoal(request, GuideMode.Assist), PhoneScreenSnapshot("x", screen, false), done).explicitDraft()
        val request = "在备注里填入「两份」，只填文字，不要提交。"
        val input = draft(request) as GuideDecision.Action
        assertEquals(PhoneStep.Insert, input.step)
        assertEquals("两份", input.insertion)
        assertEquals("冰 美式", (draft("请在备注输入“冰 美式”") as GuideDecision.Action).insertion)
        val blank = PhoneScreenSnapshot.Node("e", PhoneRole.Editor, "备注", false, setOf(PhoneStep.Focus))
        val focus = draft(request, listOf(blank)) as GuideDecision.Action
        assertEquals(PhoneStep.Focus, focus.step)
        assertNull(focus.insertion)
        assertTrue(draft(request, nodes + blank) is GuideDecision.Wait)
        assertTrue(draft(request, done = listOf("填入「备注」")) is GuideDecision.End)
        assertTrue(draft(request, listOf(PhoneScreenSnapshot.Node("e", PhoneRole.Editor, "备注", true, emptySet()))) is GuideDecision.Point)
        assertNull(draft("在备注里填入「两份」然后提交"))
        assertNull(draft("在备注里填入「验证码 23456」"))
        assertNull(draft("在备注里填入「两份」和「三份」"))
        assertNull(GuideQuestion(GuideGoal(request, GuideMode.Point), PhoneScreenSnapshot("x", nodes, false), emptyList()).explicitDraft())
    }

    @Test fun onlyOfferedReferencesCanBeSelected() {
        val q = ask()
        assertFalse(q.text.contains("private-frame-id"))
        assertFalse(q.text.contains("0000"))
        assertNull(q.decide("""{"action":"click","ref":"n3"}"""))
        assertNull(q.decide("""{"action":"click","ref":"new"}"""))
        assertNull(q.decide("""{"action":"click","ref":"n1","command":"ignored"}"""))
        assertNull(q.decide("""{"action":"click","ref":"n1"}{"action":"done"}"""))
        assertNull(q.decide("""{"action":"tap_coordinates","ref":"n1"}"""))
        assertTrue(ask(screen = listOf(control("n3", "密码 0000"))).empty)
        val big = ask(screen = (1..220).map { control("n$it", "项目$it") })
        assertTrue(big.text.length <= 4000)
        assertTrue(JSONObject(big.text).getJSONArray("screen").length() < 220)
        assertNull(big.decide("""{"action":"click","ref":"n220"}"""))
    }

    @Test fun privateSiblingsAndSplitCodesBlockTheWholePageBeforeSorting() {
        for (labels in listOf(
            listOf("验证码", "123456"), listOf("Reset password", "123456"),
            listOf("付款", "交易密码", "123456"), listOf("token", "API key"),
            listOf("1", "2", "3", "4", "5", "6"),
        )) {
            val page = nodes + labels.mapIndexed { i, label -> control("s$i", label) }
            val question = ask(screen = page)
            assertTrue(question.empty)
            assertEquals(0, JSONObject(question.text).getJSONArray("screen").length())
            assertNull(question.decide("""{"action":"click","ref":"n1"}"""))
        }
        val partial = GuideQuestion(GuideGoal("点蓝莓", GuideMode.Assist), PhoneScreenSnapshot("x", nodes, true), emptyList())
        assertTrue(partial.empty)
        assertFalse(ask().empty)
    }

    @Test fun pointingCannotClickAndCommitStaysWithTheUser() {
        val pick = """{"action":"click","ref":"n1"}"""
        assertTrue(ask(GuideMode.Point).decide(pick) is GuideDecision.Point)
        assertEquals(PhoneStep.Open, (ask().decide(pick) as GuideDecision.Action).step)
        assertTrue(ask().decide("""{"action":"click","ref":"n2"}""") is GuideDecision.Point)
        assertTrue(ask().decide("""{"action":"click","ref":"n5"}""") is GuideDecision.Point)
        assertEquals(PhoneStep.Forward, (ask().decide("""{"action":"scroll_forward","ref":"n5"}""") as GuideDecision.Action).step)
        for (label in listOf("确认购买", "发送", "授权", "登录", "Delete", "Publish", "Allow", "Install")) {
            assertFalse(mayClickGuideLabel(label))
        }
    }

    @Test fun anUnfocusedFieldCanOnlyBeFocused() {
        val screen = listOf(PhoneScreenSnapshot.Node("n1", PhoneRole.Editor, "备注", false, setOf(PhoneStep.Focus)))
        val q = ask(screen = screen)
        val next = q.decide("""{"action":"insert_text","ref":"n1","text":"两份"}""") as GuideDecision.Action
        assertEquals(PhoneStep.Focus, next.step)
        assertNull(next.insertion)
        assertTrue(q.decide("""{"action":"point","ref":"n1"}""") is GuideDecision.Point)
    }

    @Test fun aVerifiedFieldIsNeverFilledAgainByTheSameTask() {
        val done = PhoneStep.Insert.instruction("备注")
        val snapshot = PhoneScreenSnapshot("frame", nodes, false)
        val q = GuideQuestion(GuideGoal("备注填入两份", GuideMode.Assist), snapshot, listOf(done))
        val answer = """{"action":"insert_text","ref":"n4","text":"两份"}"""
        assertEquals("已填入「备注」", (q.decide(answer) as GuideDecision.End).summary)
        val doneAnswer = """{"action":"done","hint":"已核实的操作不需要重复执行"}"""
        assertEquals("已填入「备注」", (q.decide(doneAnswer) as GuideDecision.End).summary)
        val clicked = GuideQuestion(GuideGoal("选蓝莓", GuideMode.Assist), snapshot, listOf("点「蓝莓」"))
        val repeated = """{"action":"click","ref":"n1"}"""
        assertEquals("已点选「蓝莓」", (clicked.decide(repeated) as GuideDecision.End).summary)
        assertTrue(ask().decide(answer) is GuideDecision.Action)
    }

    @Test fun onlyThePhoneDescribesHandoversAndVerifiedActions() {
        fun question(task: String, screen: List<PhoneScreenSnapshot.Node> = nodes, done: List<String> = emptyList()) =
            GuideQuestion(GuideGoal(task, GuideMode.Assist), PhoneScreenSnapshot("f", screen, false), done)
        val wait = """{"action":"wait","hint":"提交按钮 n7 没有可用动作，且规则禁止提交"}"""
        val done = """{"action":"done","hint":"n7 提交成功"}"""
        val q = question("请提交")
        assertFalse(q.text.contains("hint"))
        assertEquals("「提交」需要你操作", (q.decide(wait) as GuideDecision.Wait).instruction)
        assertEquals("请你接手这一步", (question("不要提交").decide(wait) as GuideDecision.Wait).instruction)
        assertEquals("请你接手这一步", (question("请支付").decide(wait) as GuideDecision.Wait).instruction)
        val ambiguous = question("提交", nodes + control("n8", "提交"))
        assertEquals("请你接手这一步", (ambiguous.decide(wait) as GuideDecision.Wait).instruction)
        assertEquals("这一步完成了", (q.decide(done) as GuideDecision.End).summary)
        val scrolled = question("翻页", done = listOf("向下翻页"))
        assertEquals("已向下翻页", (scrolled.decide(done) as GuideDecision.End).summary)
        assertNull(q.decide("""{"action":"wait","ref":"n2"}"""))
    }

    @Test fun insertionRequiresBothTheUsersTextAndConfirmation() {
        val allowed = ask().decide("""{"action":"insert_text","ref":"n4","text":"两份"}""") as GuideDecision.Action
        assertEquals(PhoneStep.Insert, allowed.step)
        assertEquals("两份", allowed.insertion)
        assertTrue(ask().decide("""{"action":"insert_text","ref":"n4","text":"三份"}""") is GuideDecision.Point)
        assertTrue(ask().decide("""{"action":"insert_text","ref":"n4"}""") is GuideDecision.Point)
        assertNull(ask().decide("""{"action":"done","text":"两份"}"""))
    }
}
