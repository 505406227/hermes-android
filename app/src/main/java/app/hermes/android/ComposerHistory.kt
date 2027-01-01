package app.hermes.android

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject

/** This is an optional reusable input ring. It never owns chat history, replies or unsent edits. */
internal data class ComposerHistoryOptions(
    val local: Boolean = false,
    val share: Boolean = false,
    val suggest: Boolean = false,
)

internal val LocalComposerHistory = staticCompositionLocalOf<ComposerHistory?> { null }

internal class ComposerHistoryBook(
    context: Context,
    private val accountKey: String,
    private val api: Api,
) {
    private val store = CrossDeviceInputHistoryStore(context, accountKey)
    private val owners = mutableMapOf<String, ComposerHistory>()

    fun retain(profiles: Set<String>) {
        owners.keys.filter { it !in profiles }.forEach { owners.remove(it)?.invalidate() }
        store.retainProfiles(profiles)
    }

    fun forProfile(
        profile: String,
        grant: Long,
        allowed: () -> Boolean,
        online: () -> Boolean,
    ): ComposerHistory {
        val previous = owners[profile]
        if (previous != null && previous.grant == grant && previous.ownsProfile()) return previous
        previous?.invalidate()
        val scope = InputHistoryScope(accountKey, api.origin.toString(), profile)
        val identity = api.nativeGateway.authenticationGeneration
        val history =
            composerHistoryForProfile(
                scope,
                store,
                grant,
                api.services,
                allowed = { identity == api.nativeGateway.authenticationGeneration && allowed() },
                online = online,
            ) { method, params, before -> api.nativeGateway.callParityTool(profile, method, params, before) }
        owners[profile] = history
        return history
    }

    fun grantForTarget(
        target: SessionState,
        state: ChatState,
        profiles: BotProfileStore,
        botPreferences: BotProfilePreferences,
        hasRoomForDraft: (String) -> Boolean,
        canEditTarget: (SessionState) -> Boolean,
        roomSlot: (SessionState) -> String?,
    ): Long? =
        inputHistoryGrantForTarget(
            target = target,
            currentSession = state.current,
            activeMode = botPreferences.activeMode,
            canEditTarget = canEditTarget,
            roomSlot = roomSlot,
            hasRoomForDraft = hasRoomForDraft,
            avatarGrant = profiles::avatarGrant,
            canReceiveChat = profiles::canReceiveChat,
        )

    fun historyForTarget(
        target: SessionState,
        state: ChatState,
        profiles: BotProfileStore,
        botPreferences: BotProfilePreferences,
        hasRoomForDraft: (String) -> Boolean,
        canEditTarget: (SessionState) -> Boolean,
        roomSlot: (SessionState) -> String?,
    ): ComposerHistory? {
        val profile = target.botProfile ?: return null
        val grant =
            grantForTarget(
                target = target,
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                hasRoomForDraft = hasRoomForDraft,
                canEditTarget = canEditTarget,
                roomSlot = roomSlot,
            ) ?: return null
        val auth = state.authGeneration
        return forProfile(
            profile = profile,
            grant = grant,
            allowed = {
                state.logged &&
                    state.authGeneration == auth &&
                    profiles.canReceiveChat(profile, grant) &&
                    botPreferences.activeMode != UsageMode.Minimal
            },
            online = { profiles.canStartChat(profile) },
        )
    }
}

internal fun inputHistoryGrantForTarget(
    target: SessionState,
    currentSession: SessionState,
    activeMode: UsageMode,
    canEditTarget: (SessionState) -> Boolean,
    roomSlot: (SessionState) -> String?,
    hasRoomForDraft: (String) -> Boolean,
    avatarGrant: (String) -> Long?,
    canReceiveChat: (String, Long) -> Boolean,
): Long? {
    val profile = target.botProfile ?: return null
    if (activeMode == UsageMode.Minimal ||
        currentSession !== target ||
        !canEditTarget(target) ||
        target.stale ||
        target.hostedRoomKey != null ||
        roomSlot(target)?.let(hasRoomForDraft) == true
    ) {
        return null
    }
    val grant = avatarGrant(profile) ?: return null
    return grant.takeIf { canReceiveChat(profile, it) }
}

private const val LIST_HISTORY = "prompt.history.list"
private const val ADD_HISTORY = "prompt.history.add"

/** Listing and sharing have independent service status. A retained socket can outlive a ticket,
 * a route, or a server-imposed wait. Check before acquiring a channel and inside the write lock. */
internal class HistoryTransport(
    private val owner: ServiceAvailability,
    profile: String,
) {
    private val gateway = owner.gatewayReads(profile)
    private val list = owner.rpc(LIST_HISTORY, profile)
    private val add = owner.rpc(ADD_HISTORY, profile)
    val epoch get() = owner.epochFor(add)

    private fun target(read: Boolean) = if (read) list else add

    fun canAttempt(read: Boolean): Boolean {
        val targets = gateway + target(read)
        // Availability can veto an operation. It cannot grant permission to read or share.
        if (owner.decision(targets).issue in setOf(ServiceIssue.AUTHENTICATION, ServiceIssue.PERMISSION)) return false
        return targets.all { endpoint ->
            val current = owner.state(endpoint)
            current.retryAtMs == null &&
                current.issue != ServiceIssue.CAPTIVE_PORTAL &&
                current.issue != ServiceIssue.UNSUPPORTED &&
                (if (read) owner.mayRead(endpoint) else !current.blocksTaskAction())
        }
    }

    @Composable
    fun notice(read: Boolean): String? {
        val states = mutableListOf<ServiceState>()
        for (endpoint in gateway) states.add(rememberServiceState(owner, endpoint))
        states.add(rememberServiceState(owner, target(read)))
        if (canAttempt(read)) return null
        val issue = states.firstOrNull { it.retryAtMs != null || it.issue != null }
        val resources = LocalResources.current
        return serverRetryHint(resources, issue?.retryAtMs) ?: connectionProblem(resources, issue?.issue)
    }
}

internal fun composerHistoryForProfile(
    scope: InputHistoryScope,
    store: CrossDeviceInputHistoryStore,
    grant: Long,
    services: ServiceAvailability,
    allowed: () -> Boolean,
    online: () -> Boolean,
    call: suspend (String, JSONObject, () -> Unit) -> JSONObject,
): ComposerHistory {
    val profile = scope.profile
    val route = HistoryTransport(services, profile)
    lateinit var history: ComposerHistory
    val service =
        CrossDeviceInputHistoryClient { method, params ->
            val read = method == LIST_HISTORY
            val revision = history.revision
            val epoch = route.epoch

            fun current() =
                history.permitsRequest() &&
                    online() &&
                    revision == history.revision &&
                    (read || method == ADD_HISTORY && history.options.share) &&
                    epoch == route.epoch &&
                    route.canAttempt(read)
            val before = { check(current()) }
            before()
            check(nativeProfileName.matches(profile) && profile !in setOf("all", "current"))
            call(method, params, before).also {
                // A valid result can arrive on a retained socket after its route or grant changed.
                // Ignore it before decoding, merging, suggesting or persisting anything.
                if (!current()) throw UnconfirmedHistoryReceipt(contextChanged = true)
            }
        }
    history = ComposerHistory(scope, store, service, grant, allowed, online, route)
    return history
}

internal class ComposerHistory(
    private val scope: InputHistoryScope,
    private val store: CrossDeviceInputHistoryStore,
    service: CrossDeviceInputHistoryClient?,
    val grant: Long,
    private val allowed: () -> Boolean,
    val online: () -> Boolean,
    val transport: HistoryTransport? = null,
) {
    @Volatile private var valid = true
    var locked by mutableStateOf(store.locked(scope))
        private set
    var revision by androidx.compose.runtime.mutableLongStateOf(0L)
        private set
    var options by mutableStateOf(store.options(scope))
        private set
    var issue by mutableStateOf(
        if (!locked && store.optionsUnverified(scope)) "记录设置未核实。已暂停记录和同步，请重新设置。" else null,
    )
        private set
    val controller =
        CrossDeviceInputHistoryController(
            scope,
            store,
            service,
            ::active,
            loadInitially = false,
            cacheFetched = { options.local && store.options(scope) == options },
        )
    val profile get() = scope.profile

    fun ownsProfile() = valid && allowed()

    fun active() = ownsProfile() && !locked

    fun permitsRequest() =
        active() &&
            !store.locked(scope) &&
            (!options.share || store.options(scope) == options)

    fun invalidate() {
        valid = false
        revision++
        controller.dropMemory()
    }

    fun discardLocked() {
        if (!ownsProfile() || !locked) return
        if (!store.resetLocked(scope)) {
            issue = "未能删除。请检查本机存储后重试。"
            return
        }
        revision++
        controller.dropMemory()
        options = ComposerHistoryOptions()
        issue = "已删除旧输入历史。可在记录设置中重新开启。"
        locked = false
    }

    fun set(value: ComposerHistoryOptions) {
        if (!active()) return
        val next = value.copy(share = value.local && value.share)
        revision++
        if (store.setOptions(scope, next)) {
            options = next
            issue = null
        } else {
            // An opt-in is valid only after both the XML and the independent grant exist.
            options = ComposerHistoryOptions()
            issue = "设置未保存。本次已暂停记录和同步。请检查本机存储，重启后核对开关。"
        }
    }

    fun clear() {
        revision++
        if (active() && controller.clearLocalHistory()) issue = null
    }

    fun canRead() = permitsRequest() && online() && transport?.canAttempt(read = true) != false

    suspend fun refresh(force: Boolean = false) {
        if (!active()) return
        val expected = revision
        val route = transport?.epoch
        controller.readLocal()
        if (revision == expected && transport?.epoch == route && canRead()) controller.refresh(force)
    }

    fun omission(text: String): String? {
        if (!options.local || !active()) return null
        val body = text.trim()
        return if (body.codePointCount(0, body.length) > PROMPT_HISTORY_MAX_CHARS) {
            "超过 2,000 字，未另存到输入历史。"
        } else {
            null
        }
    }

    /** Capture consent before submit. Never create a new writer during reconnect or restoration. */
    fun afterAcceptance(text: String): (suspend () -> Unit)? {
        val policy = options
        val expected = revision
        val plain = text.trim()
        if (!policy.local || !active() || plain.startsWith("/") || !eligibleHistoryText(plain)) return null
        val route = transport?.epoch
        val mayShare = policy.share && online() && transport?.canAttempt(read = false) != false
        var used = false
        return {
            if (!used) {
                used = true
                controller.rememberSubmittedPrompt(plain, share = policy.share, canStartShare = {
                    mayShare && online() && transport?.epoch == route && transport?.canAttempt(read = false) != false
                }) {
                    active() && revision == expected && options == policy && store.options(scope) == policy
                }
            }
        }
    }
}

/** Browse as a preview. A draft remains intact even if Android kills the process mid-browse. */
internal class HistoryPreview(
    private val history: ComposerHistory,
    private val session: SessionState,
    private val text: CharSequence,
) {
    private val revision = history.revision
    private val key = session.composerSlot
    private val access = session.accessRevision
    private val cursor = session.composerEditor.selection
    private val ring get() = history.controller
    private var hidden by mutableStateOf(false)
    private var browsing by mutableStateOf<String?>(null)
    private var suffix by mutableStateOf<String?>(null)

    fun current() =
        history.active() &&
            history.revision == revision &&
            history.options.suggest &&
            session.botProfile == history.profile &&
            !session.stale &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            session.hostedRoomKey == null &&
            session.composerSlot == key &&
            session.accessRevision == access &&
            session.composerEditor.text === text &&
            session.composerEditor.composition == null &&
            cursor == TextRange(text.length) &&
            session.composerEditor.selection == cursor &&
            !session.queue.hasSources &&
            session.draftAttachments.isEmpty() &&
            !session.workflow.writing &&
            !session.replacement.writing &&
            session.sideImageDispatch == null

    fun step(older: Boolean): Boolean {
        if (!current() || ring.entries.isEmpty()) return false
        val preview =
            if (older) {
                ring.browseBackward(key, text.toString()) ?: return browsing != null
            } else {
                val step = ring.browseForward(key) ?: return false
                step.text.takeUnless { step.returnedToPresent }
            }
        browsing = preview
        hidden = preview == null
        return true
    }

    fun suggest() {
        if (!current() || hidden || browsing != null || text.length !in 2..2_000) return
        val draft = text.toString()
        if (draft.startsWith("/") || draft.substringAfterLast('\n').trim().length < 2 || hasCredentialShape(draft)) return
        suffix = ring.suggestGhostCompletion(draft)
    }

    val preview: String? get() = if (hidden) null else browsing ?: suffix

    fun hide() {
        ring.resetBrowse(key)
        browsing = null
        hidden = true
    }

    fun accept(): Boolean {
        val choice = preview ?: return false
        if (!current()) return false
        val next =
            if (browsing != null) {
                if (choice !in ring.entries) return false
                if (text.isEmpty()) choice else text.toString() + "\n\n" + choice
            } else {
                if (ring.suggestGhostCompletion(text.toString()) != choice) return false
                text.toString() + choice
            }
        return session.saveComposer(session.queue, next).also { if (it) hide() }
    }
}

@Composable
internal fun rememberHistoryPreview(
    session: SessionState,
    enabled: Boolean,
): HistoryPreview? {
    val history = LocalComposerHistory.current ?: return null
    if (!enabled || !history.active() || !history.options.suggest) return null
    val controller = history.controller
    val editor = session.composerEditor
    LaunchedEffect(history) { controller.readLocal() }
    val preview =
        remember(
            history,
            history.revision,
            session,
            session.composerSlot,
            session.accessRevision,
            editor.text,
            editor.selection,
            editor.composition,
            controller.entries,
        ) { HistoryPreview(history, session, editor.text) }
    DisposableEffect(preview) { onDispose { preview.hide() } }
    LaunchedEffect(preview) {
        delay(350)
        preview.suggest()
    }
    return preview
}

internal fun Modifier.historyKeys(preview: HistoryPreview?): Modifier =
    if (preview == null) {
        this
    } else {
        onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown ||
                !event.isCtrlPressed ||
                event.isAltPressed ||
                event.isShiftPressed ||
                event.isMetaPressed ||
                event.nativeKeyEvent.isCanceled
            ) {
                return@onPreviewKeyEvent false
            }
            when (event.key) {
                Key.DirectionUp -> preview.step(true)
                Key.DirectionDown -> preview.step(false)
                Key.DirectionRight -> preview.accept()
                else -> false
            }
        }
    }

@Composable
internal fun InlineHistoryCompletionChip(
    preview: HistoryPreview,
    modifier: Modifier = Modifier,
) {
    val text = preview.preview ?: return
    if (!preview.current()) return
    val scheme = MaterialTheme.colorScheme
    val compactText = remember(text) { text.replace('\r', ' ').replace('\n', ' ').trim() }
    if (compactText.isEmpty()) return
    val chipShape = RoundedCornerShape(10.dp)
    Box(
        modifier =
            modifier
                .widthIn(max = 128.dp)
                .heightIn(min = 28.dp)
                .clip(chipShape)
                .background(scheme.surfaceContainerLow, chipShape)
                .clickable(role = Role.Button, onClickLabel = "补全历史输入") { preview.accept() }
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .semantics { contentDescription = "补全历史输入：$compactText" }
                .testTag("history-completion"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "→ $compactText",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun HistoryCompletion(preview: HistoryPreview) {
    val text = preview.preview ?: return
    if (!preview.current()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { preview.accept() }, modifier = Modifier.weight(1f).testTag("history-completion")) {
            Text("追加 · " + text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        TextButton(onClick = preview::hide) { Text("隐藏") }
    }
}
