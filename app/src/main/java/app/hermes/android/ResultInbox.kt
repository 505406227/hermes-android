package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class ResultKind { Native, Legacy, Group, Schedule }

internal fun ResultSource.belongsToSession(id: String): Boolean {
    if (kind != ResultKind.Native || profile == null || profile != id.sessionProfile()) return false
    return id.rawSessionId() == owner || id.rawSessionId() == storedId
}

internal data class ResultSource(
    val kind: ResultKind,
    val profile: String?,
    val owner: String,
    val task: String,
    val title: String,
    val started: Long = 0L,
    val storedId: String = owner,
) {
    fun visibleTo(profiles: Collection<String>?): Boolean =
        if (kind == ResultKind.Schedule) {
            profile != null &&
                profile !in setOf("all", "current") &&
                nativeProfileName.matches(profile) &&
                profiles?.contains(profile) == true
        } else {
            profile == null || profiles == null || profile in profiles
        }

    val key: String get() {
        val identity = JSONArray(listOf(kind.name, profile.orEmpty(), if (kind == ResultKind.Legacy) "" else owner, task))
        return UUID.nameUUIDFromBytes(identity.toString().toByteArray()).toString()
    }

    fun json(): JSONObject =
        JSONObject()
            .put("kind", kind.name)
            .put("profile", profile)
            .put("owner", owner)
            .put("task", task)
            .put("title", title)
            .put("started", started)
            .put("storedId", storedId)

    companion object {
        fun decode(json: JSONObject) =
            ResultSource(
                ResultKind.valueOf(json.getString("kind")),
                json.text("profile").ifEmpty { null },
                json.getString("owner"),
                json.getString("task"),
                json.getString("title"),
                json.optLong("started"),
                json.text("storedId").ifBlank { json.getString("owner") },
            )

        fun job(job: ScheduledTask) = ResultSource(ResultKind.Schedule, job.profile, job.id, job.id, job.name)
    }
}

internal data class TaskResult(
    val source: ResultSource,
    val occurred: Long,
    val label: String,
    val body: String,
    val rowId: Long? = null,
    val eventId: String = "",
    val run: ScheduledRun? = null,
    val unread: Boolean = true,
    val storageIssue: ReplyStorageIssue? = null,
    val failed: Boolean = false,
    val scheduledGroupDelivery: Boolean = false,
    val groupSequence: Long? = null,
    val interrupted: Boolean = false,
    val interruptedUserRow: Long? = null,
) {
    val key: String get() = source.key

    // A stopped turn may have persisted its input only. Never use this row as proof of a saved answer.
    val discussionRow: Long? get() = rowId ?: interruptedUserRow.takeIf { interrupted }
    val needsReview: Boolean get() = failed || interrupted || storageIssue != null
    val hasReplyBody: Boolean get() = body.isNotBlank() && !(interrupted && body.trim() == PROVIDER_WAIT_INTERRUPTED)
    val displayLabel: String get() {
        val warning =
            when (storageIssue) {
                ReplyStorageIssue.DiskFull -> "存储已满，回复未保存"
                ReplyStorageIssue.Unsaved -> if (interrupted && !hasReplyBody) "回复未保存" else "回复未保存，请先复制"
                ReplyStorageIssue.Settlement -> "回复已保存，状态待补记"
                null -> return label
            }
        return if (interrupted) "$label · $warning" else warning
    }

    /** A generic duplicate must not erase an earlier warning. A positive saved row is new evidence. */
    fun mergeReceipt(incoming: TaskResult): TaskResult {
        if (incoming.key != key || (rowId != null && incoming.rowId != null && rowId != incoming.rowId)) return this
        if (interrupted != incoming.interrupted) return this
        if (interrupted &&
            (
                source.storedId != incoming.source.storedId ||
                    interruptedUserRow != null &&
                    incoming.interruptedUserRow != null &&
                    interruptedUserRow != incoming.interruptedUserRow ||
                    hasReplyBody &&
                    (incoming.rowId != null || incoming.body.isNotBlank()) &&
                    body.trim() != incoming.body.trim()
            )
        ) {
            return this
        }
        val differentSequence = groupSequence != null && incoming.groupSequence != null && groupSequence != incoming.groupSequence
        if (source.kind == ResultKind.Group && (eventId != incoming.eventId || differentSequence)) return this
        val warning =
            when {
                incoming.rowId != null -> incoming.storageIssue
                rowId != null -> storageIssue
                else -> incoming.storageIssue ?: storageIssue
            }
        return copy(
            body = if (!hasReplyBody && incoming.body.isNotBlank()) incoming.body else body,
            rowId = rowId ?: incoming.rowId,
            interruptedUserRow = interruptedUserRow ?: incoming.interruptedUserRow,
            run = run ?: incoming.run,
            storageIssue = warning,
            failed = failed || incoming.failed,
            scheduledGroupDelivery = scheduledGroupDelivery || incoming.scheduledGroupDelivery,
            groupSequence = groupSequence ?: incoming.groupSequence,
            label = if (storageIssue != null && incoming.rowId != null) incoming.label else label,
        )
    }

    /** Only an authoritative answer of this very admission proves a previously unsaved reply was written. */
    fun reconcileSavedReply(
        sid: String,
        rows: List<ChatMsg>,
    ): TaskResult {
        if (storageIssue == null || storageIssue == ReplyStorageIssue.Settlement || !source.belongsToSession(sid)) return this
        val saved =
            rows.singleOrNull {
                it.role == "assistant" &&
                    it.completedReply &&
                    it.serverId != null &&
                    it.serverId > 0 &&
                    it.nativeAdmissionId == source.task &&
                    hasReplyBody &&
                    it.plainText.trim() == body.trim()
            } ?: return this
        return copy(rowId = saved.serverId, storageIssue = null)
    }

    fun canReadScheduledContent(
        profile: String?,
        cache: WorkspaceReadCache,
    ): Boolean =
        profile != null &&
            source.profile == profile &&
            !cache.cannotReadJob(source.owner) &&
            (run == null || run.profile == profile && !cache.cannotReadRun(source.owner, run.id))

    fun json(): String =
        JSONObject()
            .put("source", source.json())
            .put("at", occurred)
            .put("label", label)
            .put("body", body)
            .put("row", rowId)
            .put("event", eventId)
            .put("groupSequence", groupSequence)
            .put("run", run?.json())
            .put("unread", unread)
            .put("storageIssue", storageIssue?.name)
            .put("failed", failed)
            .put("interrupted", interrupted)
            .put("interruptedUserRow", interruptedUserRow)
            .put("scheduledGroupDelivery", scheduledGroupDelivery)
            .toString()

    companion object {
        fun decode(raw: String): TaskResult {
            val json = JSONObject(raw)
            val source = ResultSource.decode(json.getJSONObject("source"))
            val interrupted = source.kind == ResultKind.Native && json.opt("interrupted") == true
            return TaskResult(
                source,
                json.getLong("at"),
                json.getString("label"),
                json.text("body"),
                json.nativeInteger("row")?.takeIf { it > 0L },
                json.text("event"),
                json.optJSONObject("run")?.let { ScheduledRun.decode(source.owner, it) },
                json.getBoolean("unread"),
                ReplyStorageIssue.entries.firstOrNull { it.name == json.optString("storageIssue") },
                !interrupted && ((json.opt("failed") as? Boolean) ?: (json.text("label") == "任务失败")),
                json.optBoolean("scheduledGroupDelivery", json.text("label") in setOf("定时通知", "定时投递")),
                json.optLong("groupSequence").takeIf { it > 0 },
                interrupted,
                json.nativeInteger("interruptedUserRow")?.takeIf { interrupted && it > 0L },
            )
        }
    }
}

internal fun SessionState.resultWatch(turn: LiveTurn? = live): ResultSource? {
    val admission =
        turn?.native?.admissionId?.ifBlank { null } ?: nativePending?.admissionId?.ifBlank { null }
            ?: observedNative?.admissionId?.ifBlank { null }
            ?: return null
    return nativeResultSource(admission, turn?.startedAt ?: 0L)
}

internal fun SessionState.nativeResultSource(
    admission: String,
    started: Long,
): ResultSource? {
    if (hostedRoomKey != null || admission.isBlank()) return null
    val profile = botProfile ?: return null
    val sid = sessionId?.takeIf(String::isNotBlank) ?: return null
    return ResultSource(ResultKind.Native, profile, sid, admission, displayTitle, started, historySessionId ?: sid)
}

internal fun ResultSource.finish(
    status: String,
    text: String,
    error: String,
    row: Long? = null,
    at: Long = System.currentTimeMillis(),
    storageIssue: ReplyStorageIssue? = null,
    userRow: Long? = null,
): TaskResult? {
    val outcome = status.lowercase()
    val label =
        when (outcome) {
            "completed", "succeeded" -> "任务已完成"
            "failed", "error" -> "任务失败"
            "interrupted" -> {
                if (kind != ResultKind.Native || profile.isNullOrBlank() || owner.isBlank() || storedId.isBlank() || task.isBlank()) {
                    return null
                }
                "任务已中断"
            }
            else -> return null
        }
    val interrupted = outcome == "interrupted"
    // An interruption can carry partial text. Its raw diagnostic is neither a reply nor evidence of who stopped it.
    val body =
        when {
            interrupted -> InterruptedReply(text, error).body
            storageIssue != null -> text
            else -> listOf(text, error).filter(String::isNotBlank).distinct().joinToString("\n\n")
        }
    return TaskResult(
        this,
        at,
        label,
        body,
        row,
        storageIssue = storageIssue,
        failed = outcome in setOf("failed", "error"),
        interrupted = interrupted,
        interruptedUserRow = userRow?.takeIf { interrupted && it > 0L },
    )
}

internal data class ResultInboxState(
    val entries: List<TaskResult>,
    val notificationsEnabled: Boolean = false,
    val noticeWriteFailed: Boolean = false,
)

/** The notification opt-in and unread items belong to the signed-in account. */
internal class ResultInboxStore private constructor(
    private val context: Context,
    private val storageKey: String,
    private val prefs: SharedPreferences,
) {
    private val data =
        MutableStateFlow(
            ResultInboxState(
                prefs.all
                    .filterKeys { it.startsWith("item:") }
                    .values
                    .filterIsInstance<String>()
                    .mapNotNull { runCatching { TaskResult.decode(it) }.getOrNull() }
                    .filterNot { it.source.kind == ResultKind.Group && it.label == "成员任务已完成" && it.body == LEGACY_PASS_NOTICE }
                    .sortedByDescending { it.occurred },
                prefs.getBoolean(NOTIFICATIONS, false),
            ),
        )
    val state: StateFlow<ResultInboxState> get() = data
    private var activeAccount: DashboardAccount? = null
    private val activeOwner get() = activeAccount?.reminderOwner
    private var detached = false
    private var allowedProfiles: Set<String>? = null
    private var stopObserving: (() -> Unit)? = null
    private val deniedDirectories = context.accountPreferences("sessionDirectoryAccess", storageKey)
    private val deniedSessions = context.accountPreferences("deniedPhysicalSessions", storageKey)

    @Volatile
    var generation = 0L
        private set

    private val notices = ResultNoticeQueue()
    private val links = ResultNoticeLinks(context, storageKey, prefs)
    private val handler = Handler(Looper.getMainLooper())
    private val sendNotices = Runnable { flushNotifications() }

    @Synchronized
    fun takeNotification(intent: Intent): ResultNoticeTap? {
        val owner = activeOwner
        val link = ResultReminders.take(intent, owner) ?: return null
        val tap = links.take(link) ?: return null
        return tap.takeIf { validNotification(it) }
    }

    @Synchronized
    fun validNotification(tap: ResultNoticeTap): Boolean {
        val owner = activeOwner ?: return false
        if (!tap.current ||
            detached ||
            !data.value.notificationsEnabled ||
            !notificationAvailable(context, ResultReminders.CHANNEL)
        ) {
            return false
        }
        val item = data.value.entries.firstOrNull { it.key == tap.key } ?: return false
        return canPresent(item.source) &&
            item.noticeFor(owner) == tap.notice &&
            activeAccount?.permitsNotice(context, item.source.profile) == true
    }

    /** Android can still report the old notification after notify() enqueues its replacement.
     * Check the issued link and replace the status under the same lock as present/presentLocal. */
    @Synchronized
    fun updateQuickReplyIfCurrent(
        account: DashboardAccount,
        authentication: Long,
        target: QuickReplyTarget,
        notice: ResultNotice,
        update: (stillCurrent: () -> Boolean) -> Unit,
    ) {
        val publication = target.resultPublication ?: return

        fun current(): Boolean {
            if (detached || activeAccount !== account || !data.value.notificationsEnabled) return false
            val link = links.snapshot(notice) ?: return false
            if (phoneTextDigest(link.token) != publication) return false
            val item = data.value.entries.firstOrNull { it.key == notice.key } ?: return false
            return item.source.kind == ResultKind.Native &&
                item.source.profile == target.profile &&
                item.source.owner == target.sessionId &&
                !item.failed &&
                !item.scheduledGroupDelivery &&
                item.storageIssue == null &&
                item.noticeFor(account.reminderOwner) == notice &&
                canPresent(item.source) &&
                notificationAvailable(context, ResultReminders.CHANNEL) &&
                account.permitsNotice(context, target.profile) &&
                account.api.nativeGateway.authenticationGeneration == authentication &&
                DashboardSessions.currentAccount() === account &&
                ResultReminders.active(context, notice, publication)
        }

        if (current()) update(::current)
    }

    @Synchronized
    fun hasNotificationsSetting(): Boolean = prefs.contains(NOTIFICATIONS)

    @Synchronized
    fun setNotificationsEnabled(
        owner: ResultReminderOwner,
        enabled: Boolean,
    ): Boolean {
        if (detached || activeOwner != owner) return false
        if (enabled && !notificationAvailable(context, ResultReminders.CHANNEL)) return false
        if (data.value.notificationsEnabled == enabled) return true
        if (!links.saveSetting(NOTIFICATIONS, enabled)) return false
        data.value = data.value.copy(notificationsEnabled = enabled, noticeWriteFailed = false)
        if (!enabled) cancelNotifications()
        activeAccount?.let { PushRelayCoordinator.refreshFlags(context, it) }
        return true
    }

    private fun recordLinkChange(saved: Boolean) {
        if (!saved) data.value = data.value.copy(noticeWriteFailed = true)
    }

    private fun cancelNotifications() {
        handler.removeCallbacks(sendNotices)
        recordLinkChange(links.clear())
        ResultReminders.cancel(context, notices.clear())
    }

    private fun cancelNotifications(items: Collection<TaskResult>) {
        if (items.isEmpty() || !data.value.notificationsEnabled) return
        activeOwner?.let { owner -> recordLinkChange(links.remove(items.mapNotNull { it.noticeFor(owner) })) }
        ResultReminders.cancel(context, notices.remove(items.mapTo(mutableSetOf()) { it.key }))
        if (!notices.hasPending) handler.removeCallbacks(sendNotices)
    }

    @Synchronized
    private fun flushNotifications() {
        val pending = notices.drain()
        val owner = activeOwner ?: return
        if (detached || !data.value.notificationsEnabled || pending.isEmpty()) return
        val account = DashboardSessions.get(context).account ?: return
        if (account !== activeAccount || account.reminderOwner != owner || !account.api.hasSession()) return
        for (notice in pending) {
            val item = data.value.entries.firstOrNull { it.key == notice.key } ?: continue
            if (!canPresent(item.source) ||
                item.noticeFor(owner) != notice ||
                !account.permitsNotice(context, item.source.profile)
            ) {
                continue
            }
            val relay = PushRelayStore(context)
            val registration = item.source.profile?.let { relay.enabled(account, it) }
            if (registration != null) {
                if (item.hasLocalRelaySource) recordLinkChange(relay.enqueueLocal(registration, item.key))
                RelayJobs.request(context)
                continue
            }
            present(notice)
        }
    }

    private fun present(notice: ResultNotice): Boolean {
        val link = links.issue(notice)
        if (link == null) {
            recordLinkChange(false)
            return false
        } else if (ResultReminders.notify(context, link)) {
            notices.published(notice)
            return true
        } else {
            recordLinkChange(links.remove(listOf(notice)))
            ResultReminders.cancel(context, listOf(notice.tag))
            return false
        }
    }

    @Synchronized
    fun localResult(
        account: DashboardAccount,
        profile: String,
        key: String,
    ): TaskResult? {
        if (detached || account !== activeAccount || !data.value.notificationsEnabled) return null
        val item = data.value.entries.singleOrNull { it.key == key } ?: return null
        return item.takeIf {
            it.hasLocalRelaySource &&
                it.source.profile == profile &&
                account.permitsNotice(context, profile) &&
                notificationAvailable(context, ResultReminders.CHANNEL) &&
                canPresent(it.source)
        }
    }

    /** A background group lookup keeps only the route to the original
     * receipt. Normal foreground group loading may later supply the body. */
    @Synchronized
    fun discoveredGroupResult(
        account: DashboardAccount,
        entry: RelayRegistration,
        item: TaskResult,
        expected: Long,
    ): Boolean {
        require(item.source.kind == ResultKind.Group && item.hasLocalRelaySource && item.body.isEmpty())
        if (expected != generation ||
            detached ||
            !data.value.notificationsEnabled ||
            account !== activeAccount ||
            item.source.profile != entry.profile ||
            !entry.belongsTo(account) ||
            !canPresent(item.source) ||
            !account.permitsNotice(context, entry.profile)
        ) {
            return false
        }
        val store = PushRelayStore(context)
        if (!store.current(entry) || !entry.flags.results) return false
        val original = data.value.entries.singleOrNull { it.key == item.key }
        val read = original?.unread == false || prefs.contains("read:${item.key}")
        if (!read && original == null) {
            if (!prefs.commitOrRestore(mapOf("item:${item.key}" to item.json()))) return false
            data.value = data.value.copy(entries = (data.value.entries + item).sortedByDescending { it.occurred })
        }
        return store.enqueueLocal(entry, item.key, read)
    }

    @Synchronized
    fun presentLocal(
        account: DashboardAccount,
        entry: RelayRegistration,
        item: RelayLocalResult,
        current: () -> Boolean,
    ): Boolean {
        val notice = localResult(account, entry.profile, item.key)?.noticeFor(account.reminderOwner) ?: return false
        if (!current()) return false
        val link = links.issue(notice) ?: return false
        val sent =
            ResultReminders.submit(context, link) {
                current() && PushRelayStore(context).transition(entry, item, LocalPhase.Publishing)
            }
        if (sent) notices.published(notice) else recordLinkChange(links.remove(listOf(notice)))
        return sent
    }

    @Synchronized
    fun withdrawLocal(
        account: DashboardAccount,
        key: String,
    ) {
        if (detached || account !== activeAccount) return
        cancelNotifications(data.value.entries.filter { it.key == key && it.hasLocalRelaySource })
    }

    @Synchronized
    fun permitsRelay(
        account: DashboardAccount,
        profile: String,
        session: String,
    ): Boolean =
        account === activeAccount &&
            !detached &&
            canPresent(ResultSource(ResultKind.Native, profile, session, "", ""))

    @Synchronized
    fun tracksRelay(profile: String): Boolean {
        val account = activeAccount ?: return false
        return !detached && PushRelayStore(context).enabled(account, profile)?.flags?.results == true
    }

    @Synchronized
    fun seeRelay(
        profile: String,
        session: String,
        prompt: Boolean,
        subjects: Collection<String>,
    ) {
        val account = activeAccount ?: return
        if (detached || subjects.isEmpty() || !relaySession.matches(session) || !permitsRelay(account, profile, session)) return
        if (DashboardSessions.get(context).account !== account || !account.permitsNotice(context, profile)) return
        val store = PushRelayStore(context)
        val registration = store.enabled(account, profile) ?: return
        val stamps = subjects.mapTo(mutableSetOf()) { relayStamp(registration.scope, session, it) }
        if (store.seen(registration, prompt, stamps, System.currentTimeMillis() / 1000L)) RelayJobs.request(context)
    }

    @Synchronized
    fun start(): Long {
        val start = prefs.getLong("since", 0L)
        if (start > 0L || detached) return start
        return System.currentTimeMillis().also { now -> prefs.edit { putLong("since", now) } }
    }

    @Synchronized
    fun clock(key: String): Long = prefs.getLong("clock:$key", 0L)

    @Synchronized
    fun hasClock(key: String): Boolean = prefs.contains("clock:$key")

    @Synchronized
    fun advance(
        key: String,
        through: Long,
        expected: Long,
    ) {
        if (!detached && expected == generation && (through > clock(key) || !hasClock(key))) prefs.edit { putLong("clock:$key", through) }
    }

    @Synchronized
    fun publish(
        result: TaskResult,
        expected: Long = generation,
        completedTurn: Boolean = true,
    ) {
        if (detached || expected != generation || !canKeep(result.source) || prefs.contains("read:${result.key}")) return
        val previous = data.value.entries.firstOrNull { it.key == result.key }
        if (previous != null) {
            val merged = previous.mergeReceipt(result)
            if (merged != previous) replace(merged)
            return
        }
        replace(result)
        if (!completedTurn || !data.value.notificationsEnabled || !canPresent(result.source)) return
        val notice = result.noticeFor(activeOwner ?: return) ?: return
        if (result.hasLocalRelaySource) {
            // Persist the id before the foreground grace period. If Android
            // reclaims the process during that delay, the next job resumes it.
            val account = activeAccount ?: return
            val store = PushRelayStore(context)
            val entry = result.source.profile?.let { store.enabled(account, it) }
            if (entry?.flags?.results == true) recordLinkChange(store.enqueueLocal(entry, result.key))
        }
        // Allow the visible message to be marked read, and collapse replies arriving in the same burst.
        if (notices.offer(notice)) handler.postDelayed(sendNotices, 1200L)
    }

    private fun replace(result: TaskResult) {
        prefs.edit(commit = result.storageIssue != null) { putString("item:${result.key}", result.json()) }
        val next = (data.value.entries.filterNot { it.key == result.key } + result).sortedByDescending { it.occurred }
        data.value = data.value.copy(entries = next)
    }

    @Synchronized
    fun reconcileHistory(
        session: SessionState,
        page: HistoryPage,
    ) {
        if (detached || page.messages.isEmpty() || session.previewUnavailable) return
        val sid = profileSessionKey(session.botProfile, session.historySessionId ?: return)
        val pending = data.value.entries.filter { it.storageIssue != null && it.source.belongsToSession(sid) }
        if (pending.isEmpty()) return
        val confirmed =
            page.messages
                .filter { it.role == "assistant" && !it.truncated }
                .mapNotNull { it.serverId }
                .toSet()
        val rows = session.messages.filter { it.serverId in confirmed && it.nativeAdmissionId != null }
        for (item in pending) {
            val revised = item.reconcileSavedReply(sid, rows)
            if (revised != item && canKeep(item.source)) replace(revised)
        }
    }

    @Synchronized
    fun applyStorageReceipt(
        original: TaskResult,
        checked: TaskResult,
        expected: Long,
    ): Boolean {
        if (detached || expected != generation || !canKeep(original.source)) return false
        val current = data.value.entries.singleOrNull { it.key == original.key } ?: return false
        if (current.storageIssue != original.storageIssue || current.body != original.body) return false
        val revised = current.mergeReceipt(checked)
        if (revised != current) replace(revised)
        return revised.storageIssue == null
    }

    fun read(key: String) = readAll(setOf(key))

    @Synchronized
    internal fun currentResult(
        expected: TaskResult,
        epoch: Long,
    ): Boolean =
        !detached &&
            generation == epoch &&
            canPresent(expected.source) &&
            data.value.entries.singleOrNull { it.key == expected.key } == expected

    /** Only the same stored result may be acknowledged or marked unread again. */
    @Synchronized
    internal fun markTaskRead(
        expected: TaskResult,
        read: Boolean,
        epoch: Long,
    ): Boolean {
        if (expected.source.kind != ResultKind.Native || !currentResult(expected, epoch)) return false
        if (expected.unread == read) {
            if (read) this.read(expected.key) else replace(expected.copy(unread = true))
        }
        val confirmed = data.value.entries.singleOrNull { it.key == expected.key }
        return confirmed == expected.copy(unread = !read) || read && confirmed == null && prefs.getBoolean("read:${expected.key}", false)
    }

    @Synchronized
    fun captureEntryNotices(
        profile: String,
        sessions: Set<String>,
        room: String?,
        keys: Set<String>,
    ): EntryNotices? {
        val account = activeAccount ?: return null
        if (detached || !account.permitsNotice(context, profile)) return null
        val relay = PushRelayStore(context)
        val entry = relay.enabled(account, profile) ?: return null
        val allowed =
            sessions
                .asSequence()
                .filter { room == null && it.sessionProfile() == profile }
                .map { it.rawSessionId() }
                .filter { permitsRelay(account, profile, it) }
                .toSet()
        val remote = relay.publishedForEntry(entry, allowed)
        val local =
            data.value.entries.mapNotNull { result ->
                val source = result.source
                if (result.key !in keys || source.profile != profile || !result.hasLocalRelaySource || !canPresent(source)) {
                    return@mapNotNull null
                }
                if (room != null) {
                    if (source.kind != ResultKind.Group || source.owner != room) return@mapNotNull null
                } else if (source.kind != ResultKind.Native || source.owner !in allowed && source.storedId !in allowed) {
                    return@mapNotNull null
                }
                result.noticeFor(account.reminderOwner)?.let(links::snapshot)
            }
        if (remote.isEmpty() && local.isEmpty()) return null
        return EntryNotices(profile, entry.device, entry.revision, generation, room, allowed, remote, local)
    }

    @Synchronized
    fun dismissEntryNotices(
        session: SessionState,
        captured: EntryNotices,
    ) {
        val account = activeAccount ?: return
        val profile = captured.profile
        if (detached || captured.generation != generation || session.previewUnavailable) return
        if (session.botProfile != profile || session.hostedRoomKey != captured.room || !account.permitsNotice(context, profile)) return
        if (captured.room == null &&
            session.knownSessionKeys().none { it.sessionProfile() == profile && it.rawSessionId() in captured.sessions }
        ) {
            return
        }
        val relay = PushRelayStore(context)
        val entry = relay.enabled(account, profile) ?: return
        if (entry.device != captured.device || entry.revision != captured.revision) return
        val current = captured.remote.filter { it.event.session in captured.sessions && permitsRelay(account, profile, it.event.session) }
        recordLinkChange(relay.dismissOnEntry(entry, current))
        val local = captured.local.filter(links::matches).mapTo(mutableSetOf()) { it.notice }
        cancelNotifications(
            data.value.entries.filter { canPresent(it.source) && it.noticeFor(account.reminderOwner)?.let(local::contains) == true },
        )
    }

    @Synchronized
    fun readOnEntry(keys: Set<String>) {
        val account = activeAccount ?: return
        val relay = PushRelayStore(context)
        val observed =
            data.value.entries.filter { result ->
                result.key in keys &&
                    result.hasLocalRelaySource &&
                    result.source.profile?.let { relay.enabled(account, it)?.flags?.results } == true
            }
        readAll(keys - observed.map { it.key }.toSet())
    }

    @Synchronized
    fun remoteRead(
        account: DashboardAccount,
        key: String,
    ) {
        if (activeAccount === account) readAll(setOf(key), share = false)
    }

    /** Check the captured receipt identities before applying any marks, dismissals or relay writes. */
    @Synchronized
    internal fun readVisibleBatch(
        expected: Long,
        results: List<TaskResult>,
        allowed: DeliveryPermission,
        markNotes: () -> Unit,
    ): Boolean {
        if (detached || generation != expected || !allowed()) return false
        val byKey = data.value.entries.associateBy { it.key }
        if (byKey.size != data.value.entries.size ||
            results.any { !it.unread || byKey[it.key] != it || !canPresent(it.source) }
        ) {
            return false
        }
        readAll(results.mapTo(mutableSetOf()) { it.key })
        markNotes()
        return true
    }

    /** One snapshot and one disk edit, even when dismissing the whole account's badge. */
    @Synchronized
    fun readAll(
        keys: Set<String>,
        share: Boolean = true,
    ) {
        if (detached || keys.isEmpty()) return
        val before = data.value
        val changed = before.entries.filter { it.unread && it.key in keys }
        if (changed.isEmpty()) return
        val next = before.entries.map { if (it.unread && it.key in keys) it.copy(unread = false) else it }
        val expired =
            next
                .asSequence()
                .filterNot { it.unread || it.storageIssue != null }
                .drop(100)
                .map { it.key }
                .toSet()
        prefs.edit {
            next.filter { it.key in keys && it.key !in expired }.forEach { putString("item:${it.key}", it.json()) }
            expired.forEach { key -> remove("item:$key").putBoolean("read:$key", true) }
        }
        data.value = before.copy(entries = next.filterNot { it.key in expired })
        cancelNotifications(changed)
        if (!share) return
        val account = activeAccount ?: return
        val store = PushRelayStore(context)
        var pending = false
        for (result in changed) {
            if (!result.hasLocalRelaySource) continue
            val entry = result.source.profile?.let { store.enabled(account, it) } ?: continue
            if (entry.flags.results && result.occurred >= store.resultsSince(entry)) {
                if (store.enqueueLocal(entry, result.key, read = true)) pending = true
            }
        }
        if (pending) RelayJobs.request(context)
    }

    @Synchronized
    private fun restrictProfiles(profiles: Set<String>) {
        if (detached) return
        val next = allowedProfiles?.intersect(profiles) ?: profiles
        if (allowedProfiles == next) return
        generation++
        allowedProfiles = next
        // Keep the original result and its read flag. Only a complete directory may
        // republish its owner, and an old notification cannot follow that new grant.
        cancelNotifications(data.value.entries.filterNot { it.source.visibleTo(next) })
    }

    @Synchronized
    fun retainProfiles(profiles: Set<String>) {
        if (detached) return
        if (allowedProfiles != profiles) {
            generation++
            allowedProfiles = profiles
        }
        forget { !it.visibleTo(profiles) }
    }

    private fun canKeep(source: ResultSource): Boolean = allowedProfiles?.let(source::visibleTo) ?: true

    // Opening a known conversation can remain allowed after its listing grant was revoked.
    // In that case keep its original receipt, but never list it in a system notification.
    private fun canPresent(source: ResultSource): Boolean =
        canKeep(source) &&
            source.canListInInbox(deniedDirectories::contains) { bot, sid ->
                deniedSessions.contains(profileSessionKey(bot, sid.rawSessionId()))
            }

    @Synchronized
    fun invalidateDeniedNotifications() {
        if (detached) return
        val account = activeAccount ?: return
        cancelNotifications(
            data.value.entries.filterNot {
                canPresent(it.source) &&
                    (
                        it.noticeFor(account.reminderOwner)?.let(links::pending) != true ||
                            account.permitsNotice(context, it.source.profile)
                    )
            },
        )
    }

    @Synchronized
    fun forget(matches: (ResultSource) -> Boolean) {
        if (detached) return
        val old = data.value
        val removed = old.entries.filter { matches(it.source) }
        if (removed.isEmpty()) return
        prefs.edit { removed.forEach { remove("item:${it.key}") } }
        data.value = old.copy(entries = old.entries - removed.toSet())
        cancelNotifications(removed)
    }

    @Synchronized
    fun clear() {
        if (detached) return
        generation++
        cancelNotifications()
        val enabled = data.value.notificationsEnabled
        prefs.edit {
            clear()
            if (enabled) putBoolean(NOTIFICATIONS, true)
        }
        data.value = ResultInboxState(emptyList(), enabled)
    }

    @Synchronized
    fun activate(account: DashboardAccount) {
        if (detached || activeAccount === account) return
        val owner = account.reminderOwner
        require(owner.storageKey == storageKey)
        if (activeOwner != null) cancelNotifications()
        activeAccount = account
        stopObserving?.invoke()
        stopObserving = account.api.nativeGateway.observeRestrictions(::restrictProfiles)
        val visible =
            if (data.value.notificationsEnabled && notificationAvailable(context, ResultReminders.CHANNEL)) {
                data.value.entries.filter {
                    it.noticeFor(owner)?.let(links::pending) == true &&
                        canPresent(it.source) &&
                        account.permitsNotice(context, it.source.profile)
                }
            } else {
                emptyList()
            }
        recordLinkChange(links.retain(visible.mapNotNull { it.noticeFor(owner) }))
        ResultReminders.restore(context, owner, visible, notices, links)
    }

    @Synchronized
    fun deactivate() {
        stopObserving?.invoke()
        stopObserving = null
        generation++
        detached = true
        activeAccount = null
        cancelNotifications()
        synchronized(Companion) { if (stores[storageKey] === this) stores.remove(storageKey) }
    }

    companion object {
        private const val NOTIFICATIONS = "completion_notifications"
        private val stores = mutableMapOf<String, ResultInboxStore>()

        @Synchronized
        fun get(
            context: Context,
            storageKey: String,
        ): ResultInboxStore =
            stores.getOrPut(storageKey) {
                val app = context.applicationContext
                val file = "mo.results." + UUID.nameUUIDFromBytes(storageKey.toByteArray())
                ResultInboxStore(app, storageKey, app.getSharedPreferences(file, Context.MODE_PRIVATE))
            }
    }
}
