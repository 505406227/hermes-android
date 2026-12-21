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
) {
    val key: String get() = source.key
    val displayLabel: String get() =
        when (storageIssue) {
            ReplyStorageIssue.DiskFull -> "存储已满，回复未保存"
            ReplyStorageIssue.Unsaved -> "回复未保存，请先复制"
            ReplyStorageIssue.Settlement -> "回复已保存，状态待补记"
            null -> label
        }

    /** A generic duplicate must not erase an earlier warning. A positive saved row is new evidence. */
    fun mergeReceipt(incoming: TaskResult): TaskResult {
        if (incoming.key != key || (rowId != null && incoming.rowId != null && rowId != incoming.rowId)) return this
        val warning =
            when {
                incoming.rowId != null -> incoming.storageIssue
                rowId != null -> storageIssue
                else -> incoming.storageIssue ?: storageIssue
            }
        return copy(
            body = body.ifBlank { incoming.body },
            rowId = rowId ?: incoming.rowId,
            run = run ?: incoming.run,
            storageIssue = warning,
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
                    body.isNotBlank() &&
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
            .put("run", run?.json())
            .put("unread", unread)
            .put("storageIssue", storageIssue?.name)
            .toString()

    companion object {
        fun decode(raw: String): TaskResult {
            val json = JSONObject(raw)
            val source = ResultSource.decode(json.getJSONObject("source"))
            return TaskResult(
                source,
                json.getLong("at"),
                json.getString("label"),
                json.text("body"),
                json.optLong("row").takeIf { it > 0L },
                json.text("event"),
                json.optJSONObject("run")?.let { ScheduledRun.decode(source.owner, it) },
                json.getBoolean("unread"),
                ReplyStorageIssue.entries.firstOrNull { it.name == json.optString("storageIssue") },
            )
        }
    }
}

internal fun SessionState.resultWatch(turn: LiveTurn? = live): ResultSource? {
    if (hostedRoomKey != null) return null
    val profile = botProfile ?: return null
    val sid = sessionId?.takeIf { it.isNotBlank() } ?: return null
    val admission =
        turn?.native?.admissionId?.ifBlank { null } ?: nativePending?.admissionId?.ifBlank { null }
            ?: observedNative?.admissionId?.ifBlank { null }
            ?: return null
    return ResultSource(ResultKind.Native, profile, sid, admission, displayTitle, turn?.startedAt ?: 0, historySessionId ?: sid)
}

internal fun ResultSource.finish(
    status: String,
    text: String,
    error: String,
    row: Long? = null,
    at: Long = System.currentTimeMillis(),
    storageIssue: ReplyStorageIssue? = null,
): TaskResult? {
    val label =
        when (status.lowercase()) {
            "completed", "succeeded" -> "任务已完成"
            "failed", "error" -> "任务失败"
            else -> return null
        }
    val body = if (storageIssue != null) text else listOf(text, error).filter(String::isNotBlank).distinct().joinToString("\n\n")
    return TaskResult(this, at, label, body, row, storageIssue = storageIssue)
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

    @Synchronized
    fun setNotificationsEnabled(owner: ResultReminderOwner, enabled: Boolean): Boolean {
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
                if (item.source.kind == ResultKind.Group) recordLinkChange(relay.enqueueGroup(registration, item.key))
                RelayJobs.request(context)
                continue
            }
            present(notice)
        }
    }

    private fun present(notice: ResultNotice) {
        val link = links.issue(notice)
        if (link == null) {
            recordLinkChange(false)
        } else if (ResultReminders.notify(context, link)) {
            notices.published(notice)
        } else {
            recordLinkChange(links.remove(listOf(notice)))
            ResultReminders.cancel(context, listOf(notice.tag))
        }
    }

    @Synchronized
    fun groupReady(
        account: DashboardAccount,
        profile: String,
        key: String,
    ): Boolean {
        if (detached || account !== activeAccount || !data.value.notificationsEnabled) return false
        val item = data.value.entries.singleOrNull { it.key == key && it.unread } ?: return false
        return item.source.kind == ResultKind.Group &&
            item.source.profile == profile &&
            account.permitsNotice(context, profile) &&
            notificationAvailable(context, ResultReminders.CHANNEL) &&
            canPresent(item.source)
    }

    @Synchronized
    fun presentGroup(
        account: DashboardAccount,
        profile: String,
        key: String,
    ) {
        if (!groupReady(account, profile, key)) return
        data.value.entries
            .singleOrNull { it.key == key }
            ?.noticeFor(account.reminderOwner)
            ?.let(::present)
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
    fun relaySnapshot(ids: Set<String>): Set<String> {
        val account = activeAccount ?: return emptySet()
        if (detached || ids.isEmpty()) return emptySet()
        val store = PushRelayStore(context)
        return buildSet {
            for (profile in ids.mapNotNull { it.sessionProfile() }.distinct()) {
                val registration = store.enabled(account, profile) ?: continue
                for (item in store.items(registration.device)) {
                    if (!item.read &&
                        profileSessionKey(profile, item.event.session) in ids &&
                        permitsRelay(account, profile, item.event.session)
                    ) {
                        add(item.key)
                    }
                }
            }
        }
    }

    @Synchronized
    fun readRelay(keys: Set<String>) {
        val account = activeAccount ?: return
        if (detached || keys.isEmpty()) return
        val store = PushRelayStore(context)
        for (entry in store.all()) {
            if (entry.belongsTo(account) && store.read(entry, keys)) RelayJobs.request(context)
        }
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

    /** One snapshot and one disk edit, even when dismissing the whole account's badge. */
    @Synchronized
    fun readAll(keys: Set<String>) {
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
