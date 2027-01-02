package app.hermes.android

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeInfo as Node

internal const val MAX_SECURITY_NODES = 8000
private const val MAX_READER_ELEMENTS = 250
private const val MAX_READER_DEPTH = 64
private const val MAX_CHILDREN_PER_NODE = 1000
private const val MAX_READ_ATTEMPTS = 3
internal const val MIN_ELEMENT_IOU = 0.35

internal fun GuideGrant.allowsStep(
    pkg: String,
    step: PhoneStep,
): Boolean =
    valid &&
        canRead(pkg) &&
        canControl(pkg) &&
        when (step) {
            PhoneStep.Focus, PhoneStep.Insert -> fill
            PhoneStep.Forward, PhoneStep.Backward, PhoneStep.ScrollLeft, PhoneStep.ScrollRight,
            PhoneStep.Open, PhoneStep.LongClick,
            -> true
        }

internal fun resolveScrollSteps(
    actions: Set<Int>,
    scrollDownId: Int,
    scrollUpId: Int,
    scrollLeftId: Int,
    scrollRightId: Int,
    scrollForwardId: Int = Node.ACTION_SCROLL_FORWARD,
    scrollBackwardId: Int = Node.ACTION_SCROLL_BACKWARD,
): Set<PhoneStep> =
    buildSet {
        val hasVerticalDirectional = scrollDownId in actions || scrollUpId in actions
        val hasHorizontalDirectional = scrollLeftId in actions || scrollRightId in actions
        val hasDirectional = hasVerticalDirectional || hasHorizontalDirectional
        if (scrollDownId in actions || (!hasDirectional && scrollForwardId in actions)) {
            add(PhoneStep.Forward)
        }
        if (scrollUpId in actions || (!hasDirectional && scrollBackwardId in actions)) {
            add(PhoneStep.Backward)
        }
        if (scrollLeftId in actions) add(PhoneStep.ScrollLeft)
        if (scrollRightId in actions) add(PhoneStep.ScrollRight)
    }

internal enum class PhoneSubmission { Accepted, Stale, Unconfirmed, NeedsReverify }

private val whitespaceRunRegex = Regex("""\s+""")

private fun normalizeGuideNodeLabel(raw: CharSequence?): String =
    raw
        ?.toString()
        ?.trim()
        ?.replace(whitespaceRunRegex, " ")
        .orEmpty()

internal enum class ScreenReadRejection {
    Unavailable,
    Restricted,
}

internal sealed interface ScreenReadOutcome {
    data class Frame(
        val frame: PhoneFrame,
    ) : ScreenReadOutcome

    data class Rejected(
        val reason: ScreenReadRejection,
    ) : ScreenReadOutcome

    fun frameOrNull(): PhoneFrame? = (this as? Frame)?.frame
}

internal sealed interface ReadAttemptResult<out T> {
    data class Done<T>(
        val value: T?,
    ) : ReadAttemptResult<T>

    data object Retry : ReadAttemptResult<Nothing>
}

internal fun <T : Any> runBoundedReadAttempts(
    maxAttempts: Int = MAX_READ_ATTEMPTS,
    attempt: (Int) -> ReadAttemptResult<T>,
): T? {
    for (i in 0 until maxAttempts) {
        when (val outcome = attempt(i)) {
            is ReadAttemptResult.Done -> return outcome.value
            ReadAttemptResult.Retry -> continue
        }
    }
    return null
}

internal fun guideBoxIoU(
    a: GuideVisualBox,
    b: GuideVisualBox,
): Double {
    val inter = a.intersection(b)
    if (!inter.valid) return 0.0
    val interArea = inter.width.toLong() * inter.height.toLong()
    val unionArea = a.width.toLong() * a.height.toLong() + b.width.toLong() * b.height.toLong() - interArea
    return if (unionArea <= 0L) 0.0 else interArea.toDouble() / unionArea.toDouble()
}

/**
 * Matches a previously observed element against a refreshed frame of the same window:
 * 1. Exact `(path, role, label, bounds)` match.
 * 2. Same `(role, label)` with highest spatial overlap (`IoU >= 0.35`), tolerating path shifts
 *    caused by streaming text insertion above the target.
 * 3. Unique `(role, label)` in the window when `label` is non-blank.
 * Resolves candidate ambiguity before checking `fullLabelDigest` so a mutated suffix never
 * redirects to a sibling row with the old suffix. Returns `null` on 0 matches, ambiguity, or digest mismatch.
 */
internal fun locateTargetElementIndex(
    expected: PhoneElement,
    elements: List<PhoneElement>,
): Int? {
    val match = locateTargetCandidate(expected, elements) ?: return null
    return match.takeIf { elements[it].fullLabelDigest == expected.fullLabelDigest }
}

private fun locateTargetCandidate(
    expected: PhoneElement,
    elements: List<PhoneElement>,
): Int? {
    val exactMatches =
        elements.indices.filter { i ->
            val candidate = elements[i]
            candidate.path == expected.path &&
                candidate.role == expected.role &&
                candidate.label == expected.label &&
                candidate.bounds == expected.bounds
        }
    if (exactMatches.size == 1) return exactMatches.single()
    if (exactMatches.size > 1) return null

    val expectedBox = expected.box()
    val sameRoleAndLabel =
        elements.indices.filter { i ->
            val candidate = elements[i]
            candidate.role == expected.role &&
                candidate.label == expected.label
        }
    if (expectedBox != null && sameRoleAndLabel.isNotEmpty()) {
        val overlapping =
            sameRoleAndLabel.mapNotNull { i ->
                val box = elements[i].box() ?: return@mapNotNull null
                val iou = guideBoxIoU(expectedBox, box)
                if (iou >= MIN_ELEMENT_IOU) i to iou else null
            }
        if (overlapping.size == 1) return overlapping.single().first
        if (overlapping.size > 1) {
            val exactBounds = overlapping.filter { (i, _) -> elements[i].bounds == expected.bounds }
            return if (exactBounds.size == 1) exactBounds.single().first else null
        }
    }

    if (expected.label.isNotBlank() && sameRoleAndLabel.size == 1) {
        return sameRoleAndLabel.single()
    }
    return null
}

/** One action attempt. A failed validation or a submitted action always ends the read loop. */
internal class GuideTargetRead(
    private val expected: PhoneFrame,
    private val element: PhoneElement,
    private val step: PhoneStep,
    private val allowSameFrameRetry: Boolean,
    private val allowSameButtonRetry: Boolean = false,
) {
    private var reacquiring = false

    private fun isSafePlainButtonTarget(): Boolean =
        step == PhoneStep.Open &&
            element.role == PhoneRole.Button &&
            !element.checkable &&
            !element.checked &&
            element.editor == null &&
            element.box()?.valid == true &&
            mayClickGuideLabel(element.label) &&
            !isGenericAffirmativeButton(element.label)

    private fun sameSafePlainButton(frame: PhoneFrame): Boolean {
        if (!frame.sameWindow(expected) ||
            frame.truncated ||
            frame.hasVisibleEditable ||
            frame.destructiveDialog ||
            frame.redactedBoxes.isNotEmpty()
        ) {
            return false
        }
        val matched =
            frame.elements.singleOrNull { it.role == element.role && it.label == element.label } ?: return false
        if (matched.role != element.role ||
            matched.label != element.label ||
            matched.bounds != element.bounds ||
            matched.steps != element.steps ||
            matched.fullLabelDigest != element.fullLabelDigest ||
            matched.checkable ||
            matched.checked ||
            matched.editor != null
        ) {
            return false
        }
        val targetBox = matched.box() ?: return false
        val cx = targetBox.left + targetBox.width / 2
        val cy = targetBox.top + targetBox.height / 2

        fun overlaps(
            source: PhoneFrame,
            self: PhoneElement,
        ): Set<String> {
            val out = LinkedHashSet<String>()
            for (other in source.elements) {
                if (other === self) continue
                val ob = other.box() ?: continue
                if (ob.intersects(targetBox) || ob.contains(cx, cy)) {
                    if (containsForbiddenGuideAction(other.label)) return setOf("\u0000FORBIDDEN")
                    out.add("${other.role}\u0000${other.label}\u0000${other.bounds}\u0000${other.fullLabelDigest.orEmpty()}")
                }
            }
            return out
        }
        val currentOverlaps = overlaps(frame, matched)
        if ("\u0000FORBIDDEN" in currentOverlaps) return false
        if (frame === expected) return true
        val expectedMatched =
            expected.elements.singleOrNull { it.role == element.role && it.label == element.label } ?: return false
        val expectedOverlaps = overlaps(expected, expectedMatched)
        if ("\u0000FORBIDDEN" in expectedOverlaps) return false
        return currentOverlaps == expectedOverlaps
    }

    private fun canReacquire(current: PhoneFrame): Boolean {
        if (!isSafePlainButtonTarget()) return false
        if (allowSameButtonRetry) {
            return sameSafePlainButton(expected) && sameSafePlainButton(current)
        }
        return allowSameFrameRetry &&
            !expected.truncated &&
            !expected.hasVisibleEditable &&
            !expected.destructiveDialog &&
            expected.redactedBoxes.isEmpty() &&
            expected.elements.singleOrNull { it.role == element.role && it.label == element.label } == element &&
            current == expected
    }

    fun canReacquireForSom(current: PhoneFrame): Boolean = canReacquire(current)

    fun <T : Any> attempt(
        current: PhoneFrame,
        refresh: (Int) -> Boolean,
        submit: (Int) -> T,
    ): ReadAttemptResult<T> {
        fun stale() = ReadAttemptResult.Done<T>(null)
        if (reacquiring) {
            val stillValid = if (allowSameButtonRetry) sameSafePlainButton(current) else current == expected
            if (!stillValid) return stale()
        }
        if (!current.sameWindow(expected) || step !in element.steps) return stale()
        val idx = locateTargetElementIndex(element, current.elements) ?: return stale()
        val matched = current.elements[idx]
        if (matched.role != element.role || step !in matched.steps) return stale()
        if (matched.role == PhoneRole.Scroll) {
            val expectedBox = element.box()
            val matchedBox = matched.box()
            if (expectedBox == null || matchedBox == null || guideBoxIoU(expectedBox, matchedBox) < MIN_ELEMENT_IOU) {
                return stale()
            }
        }
        // Retry the detached node read only. Even an unconfirmed submission is terminal.
        if (refresh(idx)) return ReadAttemptResult.Done(submit(idx))
        if (reacquiring || !canReacquire(current)) return stale()
        reacquiring = true
        return ReadAttemptResult.Retry
    }
}

private class CollectedSubtree(
    val displayLabel: String?,
    val hasCheckable: Boolean,
    val hasChecked: Boolean,
    val labels: List<String>,
)

private val EMPTY_COLLECTED_SUBTREE = CollectedSubtree(null, false, false, emptyList())

/** Android nodes are borrowed only for a single validated read or action. */
internal class ScreenGuideReader(
    private val service: PhoneAssistService,
    private val client: ScreenGuideSession,
    private val covered: (Rect) -> Boolean,
) {
    fun readWithOutcome(): ScreenReadOutcome {
        var rejection = ScreenReadRejection.Unavailable
        val frame =
            visitAttempt(onRejection = { rejection = it }) { _, readFrame, _ ->
                ReadAttemptResult.Done(readFrame)
            }
        return if (frame != null) ScreenReadOutcome.Frame(frame) else ScreenReadOutcome.Rejected(rejection)
    }

    fun read(): PhoneFrame? = readWithOutcome().frameOrNull()

    fun imeEnter(expected: PhoneFrame): PhoneSubmission =
        visit { root, current, _ ->
            if (!current.sameWindow(expected)) return@visit PhoneSubmission.Stale
            val focused = root.findFocus(Node.FOCUS_INPUT) ?: return@visit PhoneSubmission.Stale
            try {
                if (!focused.refresh() ||
                    !focused.belongs(root.windowId, current.packageName) ||
                    !focused.isVisibleToUser ||
                    !focused.isEnabled ||
                    !focused.isEditableField() ||
                    !client.followsWindows
                ) {
                    return@visit PhoneSubmission.Stale
                }
                if (privateGuideLabel(focused.hintText?.toString().orEmpty()) ||
                    privateGuideLabel(focused.contentDescription?.toString().orEmpty()) ||
                    privateGuideLabel(focused.stateDescription?.toString().orEmpty())
                ) {
                    return@visit PhoneSubmission.Stale
                }
                val bounds = Rect().also(focused::getBoundsInScreen)
                if (bounds.isEmpty || covered(bounds) || current.redactedBoxes.any { it.intersects(bounds.visualBox()) }) {
                    return@visit PhoneSubmission.Stale
                }
                if (current.destructiveDialog) return@visit PhoneSubmission.Stale
                val imeAction =
                    focused.actionList.firstOrNull { it.id == AccessibilityAction.ACTION_IME_ENTER.id }
                        ?: return@visit PhoneSubmission.Unconfirmed
                val actionLabel = imeAction.label?.toString().orEmpty()
                if (actionLabel.isNotBlank() && !mayClickGuideLabel(actionLabel)) {
                    return@visit PhoneSubmission.Stale
                }
                if (!service.permitsControl(client, PhoneStep.Insert, current.packageName, current.window)) {
                    return@visit PhoneSubmission.Stale
                }
                if (!client.beginInput()) return@visit PhoneSubmission.Stale
                if (focused.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) {
                    PhoneSubmission.Accepted
                } else {
                    PhoneSubmission.Unconfirmed
                }
            } finally {
                focused.recycle()
            }
        } ?: PhoneSubmission.Stale

    private fun Node.isEditableField(): Boolean = isEditable || actionList.any { it.id == Node.ACTION_SET_TEXT }

    private fun Node.hasSensitiveEditableLabel(): Boolean =
        listOfNotNull(hintText, contentDescription, stateDescription)
            .any { isSensitiveInputLabel(it.toString()) }

    fun apply(
        expected: PhoneFrame,
        element: PhoneElement,
        step: PhoneStep,
        text: String?,
        allowSameFrameRetry: Boolean = false,
        allowSameButtonRetry: Boolean = false,
        allowSomReverify: Boolean = false,
    ): PhoneSubmission {
        // Construct once outside visitAttempt so reacquiring state survives across bounded retries (#838).
        val target = if (allowSomReverify) null else GuideTargetRead(expected, element, step, allowSameFrameRetry, allowSameButtonRetry)
        return visitAttempt { root, current, nodes ->
            if (allowSomReverify) {
                if (!current.sameWindow(expected) || step !in element.steps) {
                    return@visitAttempt ReadAttemptResult.Done(PhoneSubmission.Stale)
                }
                val idx =
                    locateTargetElementIndex(element, current.elements)
                        ?: return@visitAttempt ReadAttemptResult.Done(PhoneSubmission.Stale)
                val matched = current.elements[idx]
                if (matched.role != element.role || step !in matched.steps) {
                    return@visitAttempt ReadAttemptResult.Done(PhoneSubmission.Stale)
                }
                val node = nodes.getOrNull(idx) ?: return@visitAttempt ReadAttemptResult.Done(PhoneSubmission.Stale)
                if (!node.refresh()) {
                    val checker = GuideTargetRead(expected, element, step, false, allowSameButtonRetry = true)
                    return@visitAttempt ReadAttemptResult.Done(
                        if (checker.canReacquireForSom(current)) PhoneSubmission.NeedsReverify else PhoneSubmission.Stale,
                    )
                }
                ReadAttemptResult.Done(performOnValidatedNode(root, current, element, matched, node, step, text))
            } else {
                requireNotNull(target).attempt(current, { index -> nodes.getOrNull(index)?.refresh() == true }) { index ->
                    performOnValidatedNode(root, current, element, current.elements[index], nodes[index], step, text)
                }
            }
        } ?: PhoneSubmission.Stale
    }

    private fun performOnValidatedNode(
        root: Node,
        current: PhoneFrame,
        element: PhoneElement,
        matched: PhoneElement,
        node: Node,
        step: PhoneStep,
        text: String?,
    ): PhoneSubmission {
        val pkg = current.packageName
        if (!node.belongs(root.windowId, pkg) ||
            !node.isVisibleToUser ||
            !node.isEnabled ||
            !client.followsWindows ||
            privateGuideLabel(node.hintText?.toString().orEmpty()) ||
            privateGuideLabel(node.contentDescription?.toString().orEmpty()) ||
            privateGuideLabel(node.stateDescription?.toString().orEmpty())
        ) {
            return PhoneSubmission.Stale
        }
        val bounds = Rect().also(node::getBoundsInScreen)
        val visualBounds = bounds.visualBox()
        if (bounds.flattenToString() != matched.bounds ||
            (matched.role != PhoneRole.Scroll && covered(bounds)) ||
            current.redactedBoxes.any { it.intersects(visualBounds) }
        ) {
            return PhoneSubmission.Stale
        }

        fun allowed() = service.permitsControl(client, step, pkg, current.window)

        fun submit(action: Int): PhoneSubmission {
            if (node.actionList.none { it.id == action } || !allowed()) return PhoneSubmission.Stale
            if (!client.beginInput()) return PhoneSubmission.Stale
            return if (node.performAction(action)) PhoneSubmission.Accepted else PhoneSubmission.Unconfirmed
        }

        fun submitFirst(vararg actions: Int): PhoneSubmission {
            val chosen = actions.firstOrNull { id -> node.actionList.any { it.id == id } } ?: return PhoneSubmission.Stale
            if (!allowed()) return PhoneSubmission.Stale
            if (!client.beginInput()) return PhoneSubmission.Stale
            return if (node.performAction(chosen)) PhoneSubmission.Accepted else PhoneSubmission.Unconfirmed
        }

        fun normalize(raw: CharSequence?): String = normalizeGuideNodeLabel(raw)

        fun currentLabel(): String = normalize(node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription)

        fun safeClickMeta(): Boolean {
            val liveLabel = currentLabel()
            val desc = normalize(node.contentDescription)
            val state = normalize(node.stateDescription)
            if (matched.fullLabelDigest != null && liveLabel.isBlank()) return false
            if (liveLabel.isNotBlank()) {
                if (liveLabel.take(180) != matched.label || !mayClickGuideLabel(liveLabel)) return false
                if (matched.fullLabelDigest != null && phoneTextDigest(liveLabel) != matched.fullLabelDigest) return false
                if (liveLabel.length > 180 && matched.fullLabelDigest == null) return false
            }
            if (desc.isNotBlank() && !mayClickGuideLabel(desc)) return false
            if (state.isNotBlank() && !mayClickGuideLabel(state)) return false
            if (current.destructiveDialog &&
                (
                    isGenericAffirmativeButton(matched.label) ||
                        isGenericAffirmativeButton(liveLabel) ||
                        isGenericAffirmativeButton(desc) ||
                        isGenericAffirmativeButton(state)
                )
            ) {
                return false
            }
            if ((node.isCheckable || matched.checkable) &&
                (
                    isSensitiveToggleLabel(matched.label) ||
                        isSensitiveToggleLabel(liveLabel) ||
                        isSensitiveToggleLabel(desc) ||
                        isSensitiveToggleLabel(state)
                )
            ) {
                return false
            }
            return mayClickGuideLabel(matched.label)
        }
        return when (step) {
            PhoneStep.Forward -> submitFirst(AccessibilityAction.ACTION_SCROLL_DOWN.id, Node.ACTION_SCROLL_FORWARD)
            PhoneStep.Backward -> submitFirst(AccessibilityAction.ACTION_SCROLL_UP.id, Node.ACTION_SCROLL_BACKWARD)
            PhoneStep.ScrollLeft -> submitFirst(AccessibilityAction.ACTION_SCROLL_LEFT.id)
            PhoneStep.ScrollRight -> submitFirst(AccessibilityAction.ACTION_SCROLL_RIGHT.id)
            PhoneStep.Open -> {
                if ((!node.isClickable && !node.isCheckable) || node.isEditableField() || !safeClickMeta()) {
                    return PhoneSubmission.Stale
                }
                submit(Node.ACTION_CLICK)
            }
            PhoneStep.LongClick -> {
                if (node.isEditableField() || !safeClickMeta()) {
                    return PhoneSubmission.Stale
                }
                submit(Node.ACTION_LONG_CLICK)
            }
            PhoneStep.Focus -> {
                if (node.isEditableField() && node.hasSensitiveEditableLabel()) return PhoneSubmission.Stale
                submit(Node.ACTION_FOCUS)
            }
            PhoneStep.Insert -> {
                val proof = element.editor ?: return PhoneSubmission.Stale
                if (node.hasSensitiveEditableLabel()) return PhoneSubmission.Stale
                if (text.isNullOrBlank() || privateGuideLabel(text) || !allowed()) return PhoneSubmission.Stale
                val result = fillPhoneAssistField(root, pkg, text, node, proof, client::beginInput)
                when {
                    result.accepted -> PhoneSubmission.Accepted
                    result == PhoneAssistFillResult.Rejected -> PhoneSubmission.Unconfirmed
                    else -> PhoneSubmission.Stale
                }
            }
        }
    }

    private fun Node.belongs(
        window: Int,
        pkg: String,
    ) = windowId == window && packageName?.toString() == pkg && !sensitive()

    private fun <T : Any> visit(
        target: GuideTargetRead,
        block: (Node, PhoneFrame, PhoneElement, Node) -> T,
    ): T? =
        visitAttempt { root, frame, nodes ->
            target.attempt(frame, { index -> nodes.getOrNull(index)?.refresh() == true }) { index ->
                block(root, frame, frame.elements[index], nodes[index])
            }
        }

    private fun <T : Any> visit(block: (Node, PhoneFrame, List<Node>) -> T): T? =
        visitAttempt { root, frame, nodes -> ReadAttemptResult.Done(block(root, frame, nodes)) }

    private fun <T : Any> visitAttempt(
        onRejection: ((ScreenReadRejection) -> Unit)? = null,
        block: (Node, PhoneFrame, List<Node>) -> ReadAttemptResult<T>,
    ): T? =
        runBoundedReadAttempts<T> { _ ->
            onRejection?.invoke(ScreenReadRejection.Unavailable)
            if (!client.followsWindows) {
                onRejection?.invoke(
                    classifyInactiveWindowRejection(
                        followsWindows = false,
                        permitted = service.grantPermits(client),
                        paused = service.touchYield.isPaused,
                    ),
                )
                return@runBoundedReadAttempts ReadAttemptResult.Done(null)
            }
            service.clearCache()
            service.withTargetRoot(client, onRejection = onRejection) { root ->
                val pkg = root.packageName?.toString() ?: return@withTargetRoot ReadAttemptResult.Done(null)
                val grant = client.grant
                if (!grant.canRead(pkg)) {
                    onRejection?.invoke(ScreenReadRejection.Restricted)
                    return@withTargetRoot ReadAttemptResult.Done(null)
                }
                val window = root.windowId
                if (!root.refresh()) return@withTargetRoot ReadAttemptResult.Retry
                if (root.sensitive()) {
                    onRejection?.invoke(ScreenReadRejection.Restricted)
                    return@withTargetRoot ReadAttemptResult.Done(null)
                }
                if (!root.belongs(window, pkg)) return@withTargetRoot ReadAttemptResult.Retry
                val display =
                    service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                        ?: return@withTargetRoot ReadAttemptResult.Done(null)
                val displayBounds =
                    service.visualWindows
                        ?.maximumWindowMetrics
                        ?.bounds
                        ?.visualBox()

                fun Rect.toRedactedBox(): GuideVisualBox? {
                    val raw = visualBox()
                    return if (displayBounds != null && displayBounds.valid) {
                        raw.clipTo(displayBounds)
                    } else {
                        raw.clipTo(GuideVisualBox(0, 0, Int.MAX_VALUE, Int.MAX_VALUE))
                    }
                }
                val redactedBoxes = mutableListOf<GuideVisualBox>()
                var hasVisibleEditable = false
                val focused = root.findFocus(Node.FOCUS_INPUT)
                if (focused != null) {
                    try {
                        if (focused.windowId != root.windowId || focused.packageName?.toString() != pkg) {
                            return@withTargetRoot ReadAttemptResult.Retry
                        }
                        val fEditable = focused.isEditableField()
                        if (focused.isVisibleToUser && fEditable) {
                            hasVisibleEditable = true
                        }
                        if (focused.isVisibleToUser && (focused.sensitive() || (fEditable && focused.hasSensitiveEditableLabel()))) {
                            val fRect = Rect().also(focused::getBoundsInScreen)
                            if (!fRect.isEmpty) {
                                fRect.toRedactedBox()?.let(redactedBoxes::add)
                            }
                        }
                    } finally {
                        focused.recycle()
                    }
                }
                val borrowed = mutableListOf<Node>()
                val selected = mutableListOf<Node>()
                val items = mutableListOf<PhoneElement>()
                val pageLabels = mutableListOf<String>()
                var limited = false
                var securityFailed = false
                var treeMutated = false
                val canControl = grant.canControl(pkg)
                val canFill = grant.allowsStep(pkg, PhoneStep.Insert)

                fun collect(
                    node: Node,
                    path: String,
                    depth: Int,
                ): CollectedSubtree {
                    if (securityFailed) return EMPTY_COLLECTED_SUBTREE
                    if (depth > MAX_READER_DEPTH || borrowed.size >= MAX_SECURITY_NODES) {
                        securityFailed = true
                        return EMPTY_COLLECTED_SUBTREE
                    }
                    if (node.windowId != root.windowId || node.packageName?.toString() != pkg) {
                        if (node.isVisibleToUser) securityFailed = true
                        return EMPTY_COLLECTED_SUBTREE
                    }
                    if (node.sensitive()) {
                        val sRect = Rect().also(node::getBoundsInScreen)
                        if (node.isVisibleToUser) {
                            if (node.isEditableField()) hasVisibleEditable = true
                            if (!sRect.isEmpty) {
                                sRect.toRedactedBox()?.let(redactedBoxes::add)
                            }
                        }
                        return EMPTY_COLLECTED_SUBTREE
                    }
                    val editor = node.isEditableField()
                    val rect = Rect().also(node::getBoundsInScreen)
                    val visible = node.isVisibleToUser && !rect.isEmpty
                    if (visible && editor) {
                        hasVisibleEditable = true
                        if (node.hasSensitiveEditableLabel()) {
                            rect.toRedactedBox()?.let(redactedBoxes::add)
                        }
                    }
                    // Check the complete visible label before shortening it. Never include existing drafts.
                    val hint = if (visible) node.hintText?.toString().orEmpty() else ""
                    val description = if (visible) node.contentDescription?.toString().orEmpty() else ""
                    val stateDesc = if (visible) node.stateDescription?.toString().orEmpty() else ""
                    val text = if (visible && !editor) node.text?.toString().orEmpty() else ""
                    val ownVisibleLabels = ArrayList<String>(4)
                    if (text.isNotBlank()) {
                        pageLabels.add(text)
                        ownVisibleLabels.add(text)
                    }
                    if (description.isNotBlank() && description != text) {
                        pageLabels.add(description)
                        ownVisibleLabels.add(description)
                    }
                    if (hint.isNotBlank() && hint != text && hint != description) {
                        pageLabels.add(hint)
                        ownVisibleLabels.add(hint)
                    }
                    if (stateDesc.isNotBlank() && stateDesc != text && stateDesc != description && stateDesc != hint) {
                        pageLabels.add(stateDesc)
                        ownVisibleLabels.add(stateDesc)
                    }
                    val ownFull =
                        when {
                            !visible -> ""
                            editor -> normalizeGuideNodeLabel(hint).take(80).ifBlank { "输入框" }
                            else -> normalizeGuideNodeLabel(text.ifBlank { description })
                        }
                    val own = ownFull.take(180)
                    val fullLabelDigest = if (!editor && ownFull.length > 180) phoneTextDigest(ownFull) else null
                    val children = mutableListOf<String>()
                    var hasCheckableDescendant = false
                    var hasCheckedDescendant = false
                    val descendantLabels = mutableListOf<String>()
                    if (!editor) {
                        val count = node.childCount
                        if (count > MAX_CHILDREN_PER_NODE) {
                            securityFailed = true
                            return EMPTY_COLLECTED_SUBTREE
                        }
                        for (i in 0 until count) {
                            if (securityFailed || borrowed.size >= MAX_SECURITY_NODES) {
                                securityFailed = true
                                break
                            }
                            val child = node.getChild(i)
                            if (child == null) {
                                treeMutated = true
                                securityFailed = true
                                break
                            }
                            borrowed.add(child)
                            val childSummary = collect(child, "$path.$i", depth + 1)
                            if (childSummary.displayLabel != null && children.size < 2) children.add(childSummary.displayLabel)
                            if (childSummary.hasCheckable) hasCheckableDescendant = true
                            if (childSummary.hasChecked) hasCheckedDescendant = true
                            if (childSummary.labels.isNotEmpty()) descendantLabels.addAll(childSummary.labels)
                        }
                        if (securityFailed) return EMPTY_COLLECTED_SUBTREE
                    }
                    val allLabels =
                        if (descendantLabels.isEmpty()) {
                            ownVisibleLabels
                        } else {
                            ArrayList<String>(ownVisibleLabels.size + descendantLabels.size).apply {
                                addAll(ownVisibleLabels)
                                addAll(descendantLabels)
                            }
                        }
                    val isCheckable = node.isCheckable || hasCheckableDescendant
                    val isChecked = if (node.isCheckable) node.isChecked else hasCheckedDescendant
                    if (!visible) return CollectedSubtree(null, isCheckable, isChecked, allLabels)
                    val actions = node.actionList.mapTo(mutableSetOf()) { it.id }
                    val clickable = (node.isClickable || node.isCheckable) && Node.ACTION_CLICK in actions
                    val role =
                        when {
                            editor -> PhoneRole.Editor
                            node.isScrollable -> PhoneRole.Scroll
                            clickable -> PhoneRole.Button
                            else -> PhoneRole.Text
                        }
                    val label =
                        own
                            .ifBlank {
                                when (role) {
                                    PhoneRole.Scroll -> "页面"
                                    PhoneRole.Button -> children.joinToString(" · ")
                                    else -> ""
                                }
                            }.replace(Regex("\\s+"), " ")
                    if (label.isBlank()) return CollectedSubtree(children.singleOrNull(), isCheckable, isChecked, allLabels)
                    val shortFragments = allLabels.map { it.normalizeGuideLabel().trim() }.filter { it.length in 1..8 }
                    val joinedShort =
                        if (shortFragments.size >= 2) {
                            shortFragments.joinToString("").filterNot(Char::isWhitespace)
                        } else {
                            ""
                        }
                    val sensitiveToggle =
                        isCheckable &&
                            (
                                isSensitiveToggleLabel(label) ||
                                    isSensitiveToggleLabel(description) ||
                                    isSensitiveToggleLabel(stateDesc) ||
                                    isSensitiveToggleLabel(hint) ||
                                    allLabels.any { isSensitiveToggleLabel(it) } ||
                                    (joinedShort.isNotEmpty() && isSensitiveToggleLabel(joinedShort))
                            )
                    val steps =
                        buildSet {
                            if (!canControl || !node.isEnabled) return@buildSet
                            when (role) {
                                PhoneRole.Button -> {
                                    val allowedClick =
                                        !sensitiveToggle &&
                                            (ownFull.isBlank() || mayClickGuideLabel(ownFull)) &&
                                            mayClickGuideLabel(label) &&
                                            (description.isBlank() || mayClickGuideLabel(description)) &&
                                            (stateDesc.isBlank() || mayClickGuideLabel(stateDesc)) &&
                                            allLabels.all { !containsForbiddenGuideAction(it) } &&
                                            (joinedShort.isEmpty() || !containsForbiddenGuideAction(joinedShort))
                                    if (allowedClick) add(PhoneStep.Open)
                                    if (allowedClick && Node.ACTION_LONG_CLICK in actions) add(PhoneStep.LongClick)
                                }
                                PhoneRole.Scroll -> {
                                    addAll(
                                        resolveScrollSteps(
                                            actions = actions,
                                            scrollDownId = AccessibilityAction.ACTION_SCROLL_DOWN.id,
                                            scrollUpId = AccessibilityAction.ACTION_SCROLL_UP.id,
                                            scrollLeftId = AccessibilityAction.ACTION_SCROLL_LEFT.id,
                                            scrollRightId = AccessibilityAction.ACTION_SCROLL_RIGHT.id,
                                        ),
                                    )
                                }
                                PhoneRole.Editor -> {
                                    if (!canFill || node.hasSensitiveEditableLabel()) return@buildSet
                                    if (!node.isFocused && Node.ACTION_FOCUS in actions) add(PhoneStep.Focus)
                                }
                                PhoneRole.Text -> Unit
                            }
                        }
                    items.add(
                        PhoneElement(
                            path = path,
                            role = role,
                            label = label,
                            bounds = rect.flattenToString(),
                            steps = steps,
                            focused = node.isFocused,
                            checkable = isCheckable,
                            checked = isChecked,
                            fullLabelDigest = fullLabelDigest,
                        ),
                    )
                    selected.add(node)
                    return CollectedSubtree(label.takeIf { role == PhoneRole.Text }, isCheckable, isChecked, allLabels)
                }
                try {
                    collect(root, "0", 0)
                    val windowTitle =
                        root.window?.let { w ->
                            try {
                                w.title?.toString()
                            } finally {
                                w.recycle()
                            }
                        }
                    if (!windowTitle.isNullOrBlank()) pageLabels.add(windowTitle)
                    if (treeMutated) return@withTargetRoot ReadAttemptResult.Retry
                    if (securityFailed ||
                        unsafeVisualText(pageLabels, hasVisibleEditable) ||
                        unsafeVisualText(items.map { it.label }, hasVisibleEditable)
                    ) {
                        onRejection?.invoke(ScreenReadRejection.Restricted)
                        return@withTargetRoot ReadAttemptResult.Done(null)
                    }
                    val destructiveDialog = isDestructiveConfirmationDialog(pageLabels.asSequence())
                    if (destructiveDialog) {
                        for (i in items.indices) {
                            val el = items[i]
                            if (el.role == PhoneRole.Button && isGenericAffirmativeButton(el.label) && el.steps.isNotEmpty()) {
                                items[i] = el.copy(steps = el.steps - PhoneStep.Open - PhoneStep.LongClick)
                            }
                        }
                    }

                    // Only after the entire security scan succeeds, cap the emitted element list to
                    // MAX_READER_ELEMENTS prioritizing interactive controls in original tree order.
                    val finalItems: MutableList<PhoneElement>
                    val finalNodes: MutableList<Node>
                    if (items.size > MAX_READER_ELEMENTS) {
                        limited = true
                        val keep = BooleanArray(items.size)
                        var kept = 0
                        for (i in items.indices) {
                            if (kept >= MAX_READER_ELEMENTS) break
                            if (items[i].role != PhoneRole.Text) {
                                keep[i] = true
                                kept++
                            }
                        }
                        for (i in items.indices) {
                            if (kept >= MAX_READER_ELEMENTS) break
                            if (!keep[i]) {
                                keep[i] = true
                                kept++
                            }
                        }
                        finalItems = ArrayList(kept)
                        finalNodes = ArrayList(kept)
                        for (i in items.indices) {
                            if (keep[i]) {
                                finalItems.add(items[i])
                                finalNodes.add(selected[i])
                            }
                        }
                    } else {
                        finalItems = items
                        finalNodes = selected
                    }

                    // Only a permitted non-sensitive editor may supply a local proof.
                    if (canFill) {
                        for ((i, item) in finalItems.withIndex()) {
                            if (item.role != PhoneRole.Editor || !item.focused) continue
                            val node = finalNodes[i]
                            if (node.sensitive() ||
                                node.hasSensitiveEditableLabel() ||
                                !node.isEnabled ||
                                !node.isEditable ||
                                node.actionList.none { it.id == Node.ACTION_SET_TEXT } ||
                                node.textSelectionStart != node.textSelectionEnd
                            ) {
                                continue
                            }
                            val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                            if (text.length > 64_000) continue
                            val proof = PhoneEditorProof.capture(text, node.textSelectionStart, node.textSelectionEnd)
                            finalItems[i] = item.copy(editor = proof, steps = item.steps + PhoneStep.Insert)
                        }
                    }
                    val frame =
                        PhoneFrame(
                            window = window,
                            display = display.displayId,
                            rotation = display.rotation,
                            elements = finalItems,
                            truncated = limited,
                            packageName = pkg,
                            redactedBoxes = redactedBoxes.distinct(),
                            hasVisibleEditable = hasVisibleEditable,
                            destructiveDialog = destructiveDialog,
                        )
                    block(root, frame, finalNodes)
                } finally {
                    borrowed.forEach { it.recycle() }
                }
            } ?: ReadAttemptResult.Done(null)
        }
}
