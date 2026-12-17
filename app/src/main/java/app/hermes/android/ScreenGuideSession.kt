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

/** One user-visible companion. Only a foreground instruction can enter the action path. */
internal class ScreenGuideSession(
    private val service: PhoneAssistService,
    val source: GuideSource,
    target: PhoneAssistTarget?,
    start: GuideGoal,
) : PhoneTaskControl {
    override val grant = requireNotNull(start.grant).let { it.copy(apps = it.apps.toSet(), controls = it.controls.toSet()) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val owner = source.account
    private val auth = owner.api.nativeGateway.authenticationGeneration
    private val binding = PhoneTaskBinding(owner.storage.identity, source.profile,
        target?.component?.flattenToString() ?: "foreground", android.os.Process.myUid())
    private val imageRoute = source.imageRoute
    private val guide = ScreenGuideModel(owner, source.profile, source.activeModel, imageRoute)
    val remoteImageBot = source.displayName.takeIf { imageRoute == GuideImageRoute.Session && owner.api.phone == null }
    private val conversation = GuideConversation()
    private val cadence = GuideCadence()
    private val marker = GuideMarker(service)
    private val bubble = GuideBubble(service, ::outside, ::pause, ::resume, ::stop, ::instruct, ::toggleClip, ::touchBubble, ::selectRegion)
    private val notice = GuideNotice(service, ::pause, ::resume, ::stop)
    private val reader = ScreenGuideReader(service, this, ::ownerNow, bubble::covers) { request?.navigationTarget() }
    private val regions = GuideRegionSession(
        service, this, scope, bubble,
        active = { ownerNow() != null },
        imageSupported = {
            when (imageRoute) {
                GuideImageRoute.None -> false
                GuideImageRoute.Session -> true
                GuideImageRoute.Direct -> {
                    val phone = owner.api.phone
                    val model = source.activeModel
                    phone != null && model != null && phone.guideVision(source.profile, model.provider, model.model) != false
                }
            }
        },
        instruction = { openEditor(false) },
        update = { text, bounds -> line = text; render(bounds) },
        finish = ::finishRegion,
        submit = { prompt, image -> ask(prompt, permission, image) },
        action = { started ->
            executing = started
            if (!started) tapEcho.reset()
        },
    )
    private fun newState() = PhoneTaskState(
        binding, PhoneStep.entries.toSet(), SystemClock::elapsedRealtime, companionSession = true,
    ).also { check(it.arrive(binding) && it.consent()) }
    private var state = newState()
    private var executor = PhoneActionExecutor(state, reader)
    private val verified = mutableListOf<String>()
    private var job: Job? = null
    private var settle: Job? = null
    private var request: GuideRequest? = null
    private var currentPage: GuidePage? = null
    private var canvas: GuideWindow? = null
    private var routing = false
    private var selectionAnswer: String? = null
    val preview get() = regions.preview
    val editorText get() = selectionAnswer ?: lastReply
    val draft = GuideDraft()
    private var origin: String? = null
    private var chatPage: String? = null
    private var heldKey: String? = null
    private var line: String? = null
    private var executing = false
    private val tapEcho = GuideTapEcho()
    private var pointing = false
    private var pointLabel: String? = null
    private var attaching = false
    private var paused = false
    private var closed = false
    private var dialog = false
    private var returning: GuideRequest? = null
    private var retry = 0
    private var generation = 0L
    // Accessed from a gateway socket lock. Never call Android window APIs from this guard.
    @Volatile private var permission = 0L

    override val handsOn get() = request?.intent == GuideIntent.Do && executing && !paused && !closed && !dialog &&
        state.phase == PhoneTaskPhase.Active && bubble.visible
    override val inInstruction get() = dialog
    override val followsWindows get() = !paused && !dialog && !closed
    val lastReply get() = conversation.answer
    val pinnedText get() = conversation.clip?.excerpt

    private fun validOwner() = DashboardSessions.get(service).account === owner && owner.api.hasSession() &&
        owner.api.nativeGateway.authenticationGeneration == auth && PhoneAssist.policy(service).canRead &&
        service === PhoneAssistService.active && grant.valid && source.authorized()
    private fun ownerNow() = binding.takeIf { !closed && !dialog && !paused && bubble.visible && validOwner() }

    override fun onArrived() {
        if (!validOwner() || !bubble.show()) return stop()
        render()
    }

    private fun render(point: Rect? = null) {
        if (closed || dialog) return
        val watching = !paused && (currentPage != null || canvas != null)
        val text = when {
            paused -> lastReply ?: "已暂停"
            else -> line ?: lastReply ?: if (watching) "想聊点什么？" else "我在"
        }
        bubble.update(text, paused, conversation.clip != null, watching, currentPage != null && !regions.busy, point)
        bubble.selection(watching && regions.supported, regions.watching)
        notice.update(paused, watching, request?.intent == GuideIntent.Do)
    }

    override fun onInvalidated() {
        permission++
        marker.hide()
    }

    override fun onUnavailable() {
        if (closed || dialog) return
        val submitted = executing
        val screenless = origin == null && request?.intent == GuideIntent.Talk
        currentPage = null
        canvas = null
        selectionAnswer = null
        if (!screenless) {
            cancelWork()
            conversation.clearDialog()
            line = if (submitted) "请看一下上一步的结果" else null
        }
        render()
    }

    override fun onWindowChanged() {
        if (closed || dialog || paused || executing || attaching || routing) return
        if (regions.busy) regions.checkWindow() else scheduleLook()
    }

    private fun scheduleLook(after: Long = 240L) {
        settle?.cancel()
        settle = scope.launch {
            delay(after)
            look()
        }
    }

    private fun pageNow(): GuidePage? {
        if (ownerNow() == null) return null
        return reader.read()?.snapshot()?.let { GuidePage.from(it, grant) }
    }

    private fun look(force: Boolean = false) {
        if (closed || dialog || paused || executing || attaching || routing || regions.busy) return
        if (ownerNow() == null) return stop()
        val page = pageNow()
        if (page == null) {
            val window = service.guideWindow(this) ?: return onUnavailable()
            if (currentPage?.owner?.let { it != window.pkg } == true || canvas?.let { it != window } == true) onUnavailable()
            canvas = window
            currentPage = null
            if (request != null && origin != null) return finishTask("请框选想看的地方")
            return render()
        }
        canvas = null
        val past = currentPage
        if (past != null && past.owner != page.owner) onUnavailable()
        val same = past?.key == page.key
        currentPage = page
        // An explicit question is about the page that was visible when the user asked.
        // Never resubmit it with a new screen, even if the app is the same.
        if (request?.intent == GuideIntent.Talk) {
            if (origin == null) return render()
            if (chatPage != page.key) {
                cancelWork()
                line = null
            }
        }
        if (!force && same && pointing) {
            val label = pointLabel
            val frame = reader.read()
            val element = frame?.elements?.singleOrNull { it.label == label }
            val rect = element?.bounds?.let(Rect::unflattenFromString)
            if (rect != null && marker.mark(rect)) return render(rect)
            marker.hide()
            pointing = false
        }
        if (!force && same && job?.isActive == true) return
        if (!same || force) {
            if (request != null && origin != page.owner) {
                cancelWork()
                line = null
            }
            cancelJob()
        }
        val work = request
        render()
        if (work == null) {
            if (!grant.commentary) return
            val wait = cadence.waitFor(page.key, now()) ?: return
            talk(page, null, wait.coerceAtLeast(1120L))
        } else if (work.intent == GuideIntent.Talk) {
            talk(page, work.text)
        } else if (!pointing || !same || force) {
            plan(work, page)
        }
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun cancelJob() {
        permission++
        generation++
        job?.cancel()
        job = null
        marker.hide()
        pointLabel = null
        pointing = false
        if (executing) executor.pause()
        executing = false
        tapEcho.reset()
        executor.invalidatePage()
        if (state.phase != PhoneTaskPhase.Active) {
            executor.stop()
            state = newState()
            executor = PhoneActionExecutor(state, reader)
        }
    }

    private fun cancelWork() {
        routing = false
        regions.reset()
        settle?.cancel()
        settle = null
        cancelJob()
        origin = null
        chatPage = null
        request = null
        verified.clear()
        retry = 0
    }

    private fun finishTask(message: String?) {
        val refresh = request?.intent == GuideIntent.Do && !paused
        cancelWork()
        line = message
        cadence.spoke(currentPage?.key, now(), true)
        render()
        // Page changes observed while executing were reserved for the action's readback.
        // Resolve the next question against the page that actually opened.
        if (refresh) scheduleLook()
    }

    private suspend fun ask(text: String, stamp: Long, image: ByteArray? = null): String? = try {
        val issuedAt = now()
        withContext(Dispatchers.IO) {
            guide.ask(text, image) { permission == stamp && now() - issuedAt in 0L..45_000L }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (e is GuideRouteUnavailable || e is FirstTurnMismatch ||
            e is ApiException && e.httpCode in setOf(401, 403) ||
            e is NativeGatewayRpcException && e.reason in setOf("profile_mismatch", "profile_not_found", "profile_unavailable", "permission_denied")
        ) {
            if (!closed && permission == stamp) {
                android.widget.Toast.makeText(service, "请在自动化里重新选择 Bot 或模型", android.widget.Toast.LENGTH_SHORT).show()
                stop()
            }
        }
        null
    }

    private fun talk(page: GuidePage?, question: String?, wait: Long = 0L) {
        val active = generation
        val passive = question == null
        job = scope.launch {
            if (wait > 0) delay(wait)
            if (closed || dialog || !bubble.visible || !validOwner() || active != generation) return@launch
            if (page != null && pageNow()?.key != page.key) {
                if (active == generation) scheduleLook()
                return@launch
            }
            val prompt = conversation.prompt(page, question) ?: return@launch
            if (page != null) cadence.attempted(page.key, now())
            val stamp = permission
            val raw = ask(prompt, stamp)
            if (active != generation || !isActive || !validOwner() || !bubble.visible) return@launch
            if (page != null && pageNow()?.key != page.key) {
                if (active == generation) scheduleLook()
                return@launch
            }
            if (active != generation) return@launch
            val reply = guideReply(raw)
            if (reply != null) {
                selectionAnswer = null
                conversation.receive(page, question, reply)
            }
            if (!passive) {
                request = null
                origin = null
                chatPage = null
                line = if (reply == null) "这次没能收到回答" else null
            } else if (reply != null) {
                line = null
            }
            if (reply != null) cadence.spoke(page?.key, now(), !passive)
            render()
        }
    }

    private fun retryPage() {
        if (request == null || paused || closed || dialog) return
        cancelJob()
        // Re-locate a moving control. Never repeat an action after a possibly successful submission.
        if (++retry > 3) return finishTask("等你停下来再叫我")
        scheduleLook(550L)
    }

    private fun plan(work: GuideRequest, page: GuidePage) {
        val acting = work.intent == GuideIntent.Do
        if (acting && (!grant.canControl(page.owner) || state.remainingSteps == 0)) return finishTask("下一步交给你")
        val active = generation
        job = scope.launch {
            delay(120)
            if (active != generation || ownerNow() == null) return@launch
            val snapshot = executor.observe() ?: return@launch
            if (snapshot.packageName != origin || active != generation) return@launch
            val goal = GuideGoal(work.text, if (acting) GuideMode.Assist else GuideMode.Point, grant)
            val question = GuideQuestion(goal, snapshot, verified)
            if (question.empty) return@launch finishTask("这页交给你")
            val stamp = permission
            val named = work.navigationTarget()
            val exact = named?.let { label ->
                snapshot.nodes.singleOrNull { it.label.sameGuideLabel(label) }?.takeIf { PhoneStep.Open in it.steps }
            }
            val draftStep = question.explicitDraft()
            val decision = when {
                exact != null -> GuideDecision.Action(exact, PhoneStep.Open, null)
                draftStep != null -> draftStep
                else -> question.decide(ask(question.text, stamp))
            }
            if (!isActive || active != generation || ownerNow() == null) return@launch
            val frame = executor.current(snapshot) ?: return@launch retryPage()
            fun locate(node: PhoneScreenSnapshot.Node) =
                frame.elements.getOrNull(snapshot.nodes.indexOf(node))?.bounds?.let(Rect::unflattenFromString)
            when (val choice = decision) {
                null -> if (permission != stamp) retryPage() else finishTask("没找到合适的下一步")
                is GuideDecision.Wait -> finishTask(choice.instruction)
                is GuideDecision.End -> finishTask(choice.summary)
                is GuideDecision.Point -> {
                    val rect = locate(choice.node) ?: return@launch retryPage()
                    if (acting) {
                        finishTask("请你点「${choice.node.label}」")
                        marker.mark(rect)
                        render(rect)
                        return@launch
                    }
                    pointLabel = choice.node.label
                    pointing = marker.mark(rect)
                    line = choice.step?.instruction(choice.node.label) ?: "这里是「${choice.node.label}」"
                    render(rect)
                }
                is GuideDecision.Action -> {
                    if (!acting || !grant.allowsStep(snapshot.packageName, choice.step)) return@launch finishTask("这一步交给你")
                    val rect = locate(choice.node) ?: return@launch retryPage()
                    val next = executor.propose(snapshot, choice.node.ref, choice.step, choice.insertion)
                        ?: return@launch retryPage()
                    val label = next.step.instruction(next.label)
                    line = label
                    render(rect)
                    delay(350L)
                    if (!isActive || active != generation || !bubble.visible || request !== work) return@launch
                    if (permission != stamp) return@launch retryPage()
                    executing = true
                    val result = executor.confirm(next)
                    if (!isActive || active != generation) return@launch
                    tapEcho.reset()
                    executing = false
                    when (result) {
                        PhoneOutcome.Verified -> {
                            retry = 0
                            verified.add(label)
                            if (exact != null) return@launch finishTask("已点选「${exact.label}」")
                            if (draftStep != null && choice.step == PhoneStep.Insert) return@launch finishTask("已$label")
                            // Use a fresh screen even if this app did not post a second change event.
                            delay(360L)
                            if (active == generation) look(force = true)
                        }
                        PhoneOutcome.Stale -> retryPage()
                        PhoneOutcome.Unknown -> finishTask("请看一下上一步的结果")
                    }
                }
            }
        }
    }

    override fun onTapDispatched(kind: GuideTapKind) {
        tapEcho.expect(kind, SystemClock.uptimeMillis())
    }

    private fun outside(event: GuideVirtualTap?) {
        if (closed || paused || dialog) return
        if (regions.selecting) return
        if (tapEcho.consume(event, handsOn)) return
        if (request?.intent == GuideIntent.Do) finishTask(if (executing) "请看一下上一步的结果" else null)
        if (pointing) {
            marker.hide()
            pointing = false
        }
        scheduleLook(630)
    }

    private fun touchBubble() {
        heldKey = currentPage?.key
        if (request?.intent == GuideIntent.Do) finishTask(if (executing) "请看一下上一步的结果" else null)
    }

    private fun toggleClip() {
        if (closed || dialog) return
        if (conversation.clip != null) {
            releaseClip()
            return
        }
        if (paused || regions.busy) return
        val page = pageNow() ?: return
        if (page.key != (heldKey ?: currentPage?.key)) return
        cancelWork()
        currentPage = page
        conversation.pin(page)
        line = "已夹住这一页"
        render()
        val captured = generation
        scope.launch {
            delay(1500L)
            if (captured == generation && !closed && !dialog) {
                line = null
                render()
            }
        }
    }

    fun releaseClip() {
        cancelWork()
        conversation.forgetClip()
        line = null
        render()
    }

    private fun pause() {
        if (closed || paused) return
        cancelWork()
        paused = true
        draft.clear()
        canvas = null
        selectionAnswer = null
        conversation.clearDialog()
        currentPage = null
        line = null
        if (dialog) {
            GuideVoice.cancel(this)
            returning = null
            service.returnToTarget(this)
        } else render()
    }

    private fun resume() {
        if (closed || dialog || !paused) return
        if (!validOwner()) return stop()
        paused = false
        line = null
        render()
        scheduleLook()
    }

    private fun selectRegion() {
        if (closed || dialog || paused || !validOwner()) return
        if (regions.watching) return finishRegion(null, null)
        cancelWork()
        selectionAnswer = null
        regions.begin()
    }

    private fun finishRegion(message: String?, point: Rect?) {
        if (closed) return
        finishTask(message)
        selectionAnswer = message
        if (point != null && activeForRegion()) {
            marker.mark(point)
            render(point)
            val token = generation
            scope.launch {
                delay(5200)
                if (generation == token) marker.hide()
            }
        }
    }

    private fun activeForRegion() = !closed && !paused && !dialog && bubble.visible && validOwner()

    fun choices(): List<GuideIntent> = buildList {
        add(GuideIntent.Talk)
        if (!paused) {
            val app = preview?.app ?: currentPage?.owner ?: canvas?.pkg
            if (preview != null || currentPage != null) add(GuideIntent.Show)
            if (app?.let(grant::canControl) ?: (grant.controlAll || grant.controls.isNotEmpty())) add(GuideIntent.Do)
        }
    }

    private fun instruct(speak: Boolean) {
        if (closed || dialog || !validOwner()) return
        cancelWork()
        openEditor(speak)
    }

    private fun openEditor(speak: Boolean) {
        if (preview != null) draft.clear()
        dialog = true
        returning = null
        notice.update(paused, false, false)
        bubble.close()
        if (!GuideVoice.open(service, this, speak)) stop()
    }

    fun returnFromVoice(input: GuideRequest?) {
        if (closed || !dialog) return
        returning = input?.takeIf { it.intent in choices() && it.text.isNotBlank() && !privateGuideLabel(it.text) }
        service.returnToTarget(this)
    }

    override fun onInstructionReturned() {
        if (!dialog || closed) return
        dialog = false
        if (!validOwner() || !bubble.show()) return stop()
        val input = returning
        returning = null
        val captured = generation
        val requestedApp = preview?.app ?: currentPage?.owner
        attaching = true
        render()
        bubble.whenVisible {
            attaching = false
            if (closed || dialog || !validOwner()) return@whenVisible
            if (preview != null && (input == null || captured != generation)) {
                draft.clear()
                finishRegion(null, null)
                scheduleLook()
                return@whenVisible
            }
            if (input != null && captured == generation) {
                request = input
                origin = requestedApp
                chatPage = currentPage?.key
                line = null
                if (preview != null) {
                    if (!executor.beginCompanionTask()) return@whenVisible stop()
                    regions.ask(input)
                    return@whenVisible
                }
                selectionAnswer = null
                if (input.intent == GuideIntent.Do && !paused && parseGuideDirect(input) != null) {
                    routing = true
                    render()
                    job = scope.launch {
                        val message = guideDirect(service, input, grant) {
                            !closed && !paused && captured == generation && request === input && ownerNow() != null
                        }
                        if (isActive && generation == captured) {
                            finishTask(message)
                            scheduleLook()
                        }
                    }
                    return@whenVisible
                }
                if (paused || requestedApp == null) {
                    if (input.intent == GuideIntent.Talk) talk(null, input.text)
                    else finishTask(if (canvas != null) "请框选想看的地方" else "请打开允许操作的应用")
                } else if (!executor.beginCompanionTask()) return@whenVisible stop()
            }
            render()
            if (!paused && (input == null || requestedApp != null)) scheduleLook()
        }
    }

    private fun stop() = service.closeTask(this)

    override fun onClosed() {
        if (closed) return
        closed = true
        cancelWork()
        currentPage = null
        conversation.forgetClip()
        draft.clear()
        selectionAnswer = null
        GuideVoice.cancel(this)
        marker.hide()
        executor.stop()
        notice.close()
        bubble.close()
        scope.cancel()
    }
}
