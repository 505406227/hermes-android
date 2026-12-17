package app.hermes.android

import android.graphics.Rect
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class GuideSource(val account: DashboardAccount, val profile: String)

internal class ScreenGuideSession(
    private val service: PhoneAssistService,
    private val source: GuideSource,
    target: PhoneAssistTarget,
    private var goal: GuideGoal,
) : PhoneTaskControl {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner = source.account
    private val auth = owner.api.nativeGateway.authenticationGeneration
    private val binding = PhoneTaskBinding(owner.storage.identity, source.profile, target.component.flattenToString(), android.os.Process.myUid())
    private val state = PhoneTaskState(
        binding, if (goal.mode == GuideMode.Assist) PhoneStep.entries.toSet() else setOf(PhoneStep.Observe),
        SystemClock::elapsedRealtime,
    )
    private val guide = ScreenGuideModel(owner, source.profile)
    private val marker = GuideMarker(service)
    private val bubble = GuideBubble(service, source.profile, ::outside, { pause() }, ::resume, ::stop, ::instruct)
    private val reader = ScreenGuideReader(service, this, target.pkg, ::ownerNow, bubble::covers)
    private val executor = PhoneActionExecutor(state, reader)
    private var active: Job? = null
    private var proposal: PhoneActionExecutor.Proposal? = null
    private var pointing = false
    private var executing = false
    private var ownClick: PhoneTaskState.Ticket? = null
    private var awaitingEcho = false
    private var takenOver = false
    private val verified = mutableListOf<String>()
    @Volatile private var revision = 0L
    private var dialog = false
    private var returning = false
    private var closed = false

    override val handsOn get() = goal.mode == GuideMode.Assist && state.phase == PhoneTaskPhase.Active && !closed && !dialog
    override val inInstruction get() = dialog
    private fun ownerNow() = binding.takeIf {
        !closed && !dialog && DashboardSessions.get(service).account === owner && owner.api.hasSession() &&
            owner.api.nativeGateway.authenticationGeneration == auth && PhoneAssist.policy(service).canRead &&
            service === PhoneAssistService.active
    }

    override fun onArrived() {
        if (ownerNow() == null || !state.arrive(binding) || !state.consent() || !bubble.show()) return stop()
        plan()
    }

    override fun onWindowChanged() {
        marker.hide()
        if (closed || dialog || executing) return
        if (state.phase == PhoneTaskPhase.Paused) return
        if (proposal != null || goal.mode == GuideMode.Assist) pause("页面已变化") else plan()
    }

    private fun outside(virtualClick: Boolean) {
        if (closed || dialog || state.phase == PhoneTaskPhase.Paused || state.phase == PhoneTaskPhase.Stopped) return
        val click = ownClick
        // The virtual event can be delivered just after the final readback.
        // Accept it once and only before the next observation. A finger is never an echo.
        if (virtualClick && awaitingEcho && (click == null || state.checking(click))) {
            awaitingEcho = false
            return
        }
        if (click != null && state.checking(click)) {
            takenOver = true
            return
        }
        if (goal.mode == GuideMode.Point || pointing) {
            marker.hide()
            if (!pointing) plan(650)
        } else {
            pause()
        }
    }

    private fun reset() {
        revision++
        active?.cancel()
        active = null
        proposal = null
        pointing = false
        executing = false
        ownClick = null
        takenOver = false
        awaitingEcho = false
        marker.hide()
    }

    private fun plan(wait: Long = 450L, pendingEcho: Boolean = false) {
        if (closed || dialog) return
        if (state.phase != PhoneTaskPhase.Active) return finish("本次协助结束")
        reset()
        awaitingEcho = pendingEcho
        val current = revision
        active = scope.launch {
            delay(wait)
            if (!bubble.visible || ownerNow() == null) return@launch stop()
            if (current != revision) return@launch
            awaitingEcho = false
            val snapshot = executor.observe() ?: return@launch pause("请停在要查看的页面")
            val question = GuideQuestion(goal, snapshot, verified)
            if (question.empty) return@launch pause("请你接手这一页")
            bubble.update("正在看这一页")
            val answer = try {
                withContext(Dispatchers.IO) { guide.ask(question.text) { revision == current } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (current != revision || !isActive || !bubble.visible || ownerNow() == null) return@launch
            if (state.phase == PhoneTaskPhase.Finished) return@launch finish("本次协助结束")
            val frame = executor.current(snapshot)
            if (frame == null) {
                if (goal.mode == GuideMode.Point && !closed) plan(550) else pause("页面已变化")
                return@launch
            }
            fun locate(node: PhoneScreenSnapshot.Node): Rect? =
                frame.elements.getOrNull(snapshot.nodes.indexOf(node))?.bounds?.let(Rect::unflattenFromString)
            when (val choice = question.decide(answer)) {
                null -> pause("没看清下一步")
                is GuideDecision.Wait -> pause(choice.instruction)
                is GuideDecision.End -> finish(choice.summary)
                is GuideDecision.Point -> {
                    val rect = locate(choice.node) ?: return@launch pause()
                    val label = choice.step?.instruction(choice.node.label) ?: choice.node.label
                    pointing = true
                    if (!marker.mark(rect)) return@launch pause()
                    bubble.update(label, point = rect)
                    while (isActive && current == revision && pointing) {
                        delay(480L)
                        if (reader.read() != frame) {
                            marker.hide()
                            if (goal.mode == GuideMode.Point) plan() else pause("请确认下一步")
                            break
                        }
                    }
                }
                is GuideDecision.Action -> {
                    val rect = locate(choice.node) ?: return@launch pause()
                    val proposed = executor.propose(snapshot, choice.node.ref, choice.step, choice.insertion) ?: return@launch pause()
                    proposal = proposed
                    if (choice.ask) {
                        if (!marker.mark(rect)) return@launch pause()
                        val detail = choice.insertion?.let { "在「${choice.node.label}」填入\n$it" } ?: choice.step.instruction(choice.node.label)
                        bubble.update(detail, point = rect) {
                            if (current == revision && proposal === proposed) perform(proposed)
                        }
                        while (isActive && current == revision && proposal === proposed) {
                            delay(550L)
                            if (reader.read() != frame) {
                                pause("页面已变化")
                                break
                            }
                        }
                    } else {
                        bubble.update(choice.step.instruction(choice.node.label), point = rect)
                        delay(420)
                        if (current == revision && proposal === proposed) perform(proposed)
                    }
                }
            }
        }
    }

    private fun perform(next: PhoneActionExecutor.Proposal) {
        if (closed || !bubble.visible || ownerNow() == null || next !== proposal || dialog || goal.mode != GuideMode.Assist) return
        proposal = null
        executing = true
        marker.hide()
        active?.cancel()
        val current = ++revision
        val label = next.step.instruction(next.label)
        bubble.update(label)
        active = scope.launch {
            delay(100L)
            ownClick = next.ticket.takeIf { next.step == PhoneStep.Open }
            awaitingEcho = ownClick != null
            val result = executor.confirm(next)
            ownClick = null
            if (current != revision || !isActive) return@launch
            executing = false
            if (takenOver) return@launch finish("已交还操作")
            when (result) {
                PhoneOutcome.Verified -> {
                    verified.add(label)
                    plan(pendingEcho = awaitingEcho)
                }
                PhoneOutcome.Stale -> pause("页面已变化")
                PhoneOutcome.Unknown -> finish("请你确认结果")
            }
        }
    }

    private fun pause(line: String = "已暂停") {
        if (closed || dialog) return
        reset()
        executor.pause()
        if (state.phase != PhoneTaskPhase.Paused) return finish("请你确认结果")
        bubble.update(line, paused = true)
    }

    private fun resume() {
        if (closed || dialog || state.phase != PhoneTaskPhase.Paused) return
        if (!executor.resume()) return stop()
        bubble.update("正在看这一页")
        plan()
    }

    private fun instruct() {
        if (closed || dialog) return
        if (state.phase != PhoneTaskPhase.Paused) pause()
        if (state.phase != PhoneTaskPhase.Paused) return
        dialog = true
        returning = false
        bubble.close()
        if (!GuideVoice.open(service, this)) stop()
    }

    fun returnFromVoice(text: String?) {
        if (closed || !dialog) return
        if (!text.isNullOrBlank() && !privateGuideLabel(text)) {
            verified.clear()
            goal = goal.copy(text = text.trim().take(480))
            returning = true
        }
        service.returnToTarget(this)
    }

    override fun onInstructionReturned() {
        if (!dialog || closed) return
        dialog = false
        if (ownerNow() == null || !bubble.show()) return stop()
        if (returning) resume() else pause()
    }

    private fun finish(note: String) {
        if (closed) return
        reset()
        executor.stop()
        bubble.update(note, done = true)
        scope.launch {
            delay(5200)
            stop()
        }
    }

    private fun stop() = service.closeTask(this)

    override fun onClosed() {
        if (closed) return
        closed = true
        reset()
        GuideVoice.cancel(this)
        executor.stop()
        bubble.close()
        scope.cancel()
    }
}
