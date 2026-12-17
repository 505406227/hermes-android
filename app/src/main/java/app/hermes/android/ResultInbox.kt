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
) {
    val key: String get() = source.key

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
): TaskResult? {
    val label =
        when (status.lowercase()) {
            "completed", "succeeded" -> "任务已完成"
            "failed", "error" -> "任务失败"
            else -> return null
        }
    return TaskResult(this, at, label, listOf(text, error).filter(String::isNotBlank).distinct().joinToString("\n\n"), row)
}

internal data class ResultInboxState(
    val entries: List<TaskResult>,
    val notificationsEnabled: Boolean = false,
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
    private var activeOwner: ResultReminderOwner? = null
    private var detached = false
    private var allowedProfiles: Set<String>? = null

    @Volatile
    var generation = 0L
        private set

    private val notices = ResultNoticeQueue()
    private val handler = Handler(Looper.getMainLooper())
    private val sendNotices = Runnable { flushNotifications() }

    @Synchronized
    fun takeNotification(intent: Intent): String? {
        val owner = activeOwner
        val target = ResultReminders.take(intent, owner) ?: return null
        if (owner == null || detached || !data.value.notificationsEnabled) return null
        val item = data.value.entries.firstOrNull { it.key == target.key } ?: return null
        return item.key.takeIf { canKeep(item.source) && item.noticeFor(owner) == target }
    }

    @Synchronized
    fun setNotificationsEnabled(owner: ResultReminderOwner, enabled: Boolean): Boolean {
        if (detached || activeOwner != owner) return false
        if (enabled && !notificationAvailable(context, ResultReminders.CHANNEL)) return false
        if (data.value.notificationsEnabled == enabled) return true
        if (!prefs.commitOrRestore(mapOf(NOTIFICATIONS to enabled))) return false
        data.value = data.value.copy(notificationsEnabled = enabled)
        if (!enabled) cancelNotifications()
        return true
    }

    private fun cancelNotifications() {
        handler.removeCallbacks(sendNotices)
        ResultReminders.cancel(context, notices.clear())
    }

    private fun cancelNotifications(items: Collection<TaskResult>) {
        if (items.isEmpty() || !data.value.notificationsEnabled) return
        ResultReminders.cancel(context, notices.remove(items.mapTo(mutableSetOf()) { it.key }))
        if (!notices.hasPending) handler.removeCallbacks(sendNotices)
    }

    @Synchronized
    private fun flushNotifications() {
        val pending = notices.drain()
        val owner = activeOwner ?: return
        if (detached || !data.value.notificationsEnabled || pending.isEmpty()) return
        val account = DashboardSessions.get(context).account ?: return
        if (account.reminderOwner != owner || !account.api.hasSession()) return
        for (notice in pending) {
            val item = data.value.entries.firstOrNull { it.key == notice.key } ?: continue
            if (!canKeep(item.source) || item.noticeFor(owner) != notice) continue
            if (ResultReminders.notify(context, notice)) notices.published(notice)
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
            val merged =
                previous.copy(
                    body = previous.body.ifBlank { result.body },
                    rowId = previous.rowId ?: result.rowId,
                    run = previous.run ?: result.run,
                )
            if (merged != previous) replace(merged)
            return
        }
        replace(result)
        if (!completedTurn || !data.value.notificationsEnabled) return
        val notice = result.noticeFor(activeOwner ?: return) ?: return
        // Allow the visible message to be marked read, and collapse replies arriving in the same burst.
        if (notices.offer(notice)) handler.postDelayed(sendNotices, 1200L)
    }

    private fun replace(result: TaskResult) {
        prefs.edit { putString("item:${result.key}", result.json()) }
        val next = (data.value.entries.filterNot { it.key == result.key } + result).sortedByDescending { it.occurred }
        data.value = data.value.copy(entries = next)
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
        val expired = next.asSequence().filterNot { it.unread }.drop(100).map { it.key }.toSet()
        prefs.edit {
            next.filter { it.key in keys && it.key !in expired }.forEach { putString("item:${it.key}", it.json()) }
            expired.forEach { key -> remove("item:$key").putBoolean("read:$key", true) }
        }
        data.value = before.copy(entries = next.filterNot { it.key in expired })
        cancelNotifications(changed)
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
    fun activate(owner: ResultReminderOwner) {
        if (detached || activeOwner == owner) return
        require(owner.storageKey == storageKey)
        if (activeOwner != null) cancelNotifications()
        activeOwner = owner
        val visible = if (data.value.notificationsEnabled) data.value.entries else emptyList()
        ResultReminders.restore(context, owner, visible, notices)
    }

    @Synchronized
    fun deactivate() {
        generation++
        detached = true
        activeOwner = null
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
