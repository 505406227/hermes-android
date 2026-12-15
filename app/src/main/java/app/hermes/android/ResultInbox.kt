package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
    val cursor: Long = 0L,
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

    val canPoll: Boolean get() =
        (kind == ResultKind.Native || kind == ResultKind.Group) &&
            profile != null &&
            nativeProfileName.matches(profile) &&
            owner.isNotBlank() &&
            task.isNotBlank()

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
            .put("cursor", cursor)

    companion object {
        const val NEXT_GROUP_RESULT = "next-member-result"

        fun decode(json: JSONObject) =
            ResultSource(
                ResultKind.valueOf(json.getString("kind")),
                json.text("profile").ifEmpty { null },
                json.getString("owner"),
                json.getString("task"),
                json.getString("title"),
                json.optLong("started"),
                json.text("storedId").ifBlank { json.getString("owner") },
                json.optLong("cursor"),
            )

        fun job(job: ScheduledTask) = ResultSource(ResultKind.Schedule, job.profile, job.id, job.id, job.name)

        fun groupTask(
            room: HostedGroupRoom,
            memberId: String,
            taskId: String,
            cursor: Long,
        ) = ResultSource(
            ResultKind.Group,
            room.profile,
            room.key,
            groupReplyKey(memberId, taskId),
            room.name,
            storedId = room.id,
            cursor = cursor,
        )

        fun nextGroupResult(
            room: HostedGroupRoom,
            cursor: Long,
        ) = ResultSource(ResultKind.Group, room.profile, room.key, NEXT_GROUP_RESULT, room.name, storedId = room.id, cursor = cursor)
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
    val subscriptions: Map<String, ResultSource>,
)

/** One account file contains profile-qualified result keys, subscription cursors and read watermarks. */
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
                prefs.all
                    .filterKeys { it.startsWith("watch:") }
                    .values
                    .filterIsInstance<String>()
                    .mapNotNull { runCatching { ResultSource.decode(JSONObject(it)) }.getOrNull() }
                    .associateBy { it.key },
            ),
        )
    val state: StateFlow<ResultInboxState> get() = data
    private var activeOwner: ResultReminderOwner? = null
    private var detached = false
    private var allowedProfiles: Set<String>? = null

    @Volatile
    var generation = 0L
        private set

    @Synchronized
    fun activeFor(owner: ResultReminderOwner): Boolean = !detached && activeOwner == owner

    @Synchronized
    fun takeNotification(intent: Intent): String? {
        val target = ResultReminders.take(intent, activeOwner) ?: return null
        val item = data.value.entries.firstOrNull { it.key == target.key } ?: return null
        return target.key.takeIf { item.source.profile == target.profile }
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
    fun subscribe(
        source: ResultSource,
        enabled: Boolean,
    ): Boolean {
        if (detached) return false
        val old = data.value
        if (enabled && (!source.canPoll || !canKeep(source) || old.entries.any { it.key == source.key })) return false
        if (enabled) activeOwner?.let { if (!ResultReminders.schedule(context, it)) return false }
        val next = if (enabled) old.subscriptions + (source.key to source) else old.subscriptions - source.key
        prefs.edit {
            if (enabled) putString("watch:${source.key}", source.json().toString()) else remove("watch:${source.key}")
        }
        data.value = old.copy(subscriptions = next)
        if (!enabled) scheduleReminders()
        return true
    }

    @Synchronized
    fun publish(
        result: TaskResult,
        expected: Long = generation,
        groupWatch: ResultSource? = null,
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
        val subscriptions = data.value.subscriptions
        val watches =
            when {
                groupWatch != null ->
                    listOfNotNull(subscriptions[groupWatch.key], subscriptions[groupWatch.copy(task = ResultSource.NEXT_GROUP_RESULT).key])
                        .filter { it.cursor < groupWatch.cursor }
                result.source.kind == ResultKind.Group -> emptyList()
                else -> listOfNotNull(subscriptions[result.key])
            }
        activeOwner?.let { owner ->
            if (watches.any { it.canPoll && it.profile == result.source.profile }) {
                ResultReminders.notify(context, owner, requireNotNull(result.source.profile), result.key)
            }
        }
        watches.forEach { subscribe(it, false) }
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
        changed.forEach { ResultReminders.cancel(context, storageKey, it) }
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
        val watches = old.subscriptions.filterValues(matches)
        if (removed.isEmpty() && watches.isEmpty()) return
        prefs.edit {
            removed.forEach { item ->
                remove("item:${item.key}")
                ResultReminders.cancel(context, storageKey, item)
            }
            watches.keys.forEach { key -> remove("watch:$key") }
        }
        data.value = ResultInboxState(old.entries - removed.toSet(), old.subscriptions - watches.keys)
        if (watches.isNotEmpty()) scheduleReminders()
    }

    @Synchronized
    fun clear() {
        if (detached) return
        generation++
        data.value.entries.forEach { ResultReminders.cancel(context, storageKey, it) }
        prefs.edit { clear() }
        data.value = ResultInboxState(emptyList(), emptyMap())
        scheduleReminders()
    }

    @Synchronized
    fun activate(owner: ResultReminderOwner) {
        if (detached) return
        require(owner.storageKey == storageKey)
        activeOwner = owner
        scheduleReminders()
    }

    @Synchronized
    fun deactivate() {
        generation++
        detached = true
        if (activeOwner != null) {
            activeOwner = null
            ResultReminders.schedule(context, null)
            data.value.entries.forEach { ResultReminders.cancel(context, storageKey, it) }
        }
        synchronized(Companion) { if (stores[storageKey] === this) stores.remove(storageKey) }
    }

    @Synchronized
    fun scheduleReminders() {
        val owner = activeOwner ?: return
        val subscriptions = data.value.subscriptions
        ResultReminders.schedule(context, owner.takeIf { subscriptions.values.any(ResultSource::canPoll) })
    }

    companion object {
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
