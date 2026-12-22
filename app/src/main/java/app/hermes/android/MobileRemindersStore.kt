package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate

internal enum class ReminderPriority(
    val wireValue: String,
    val sortRank: Int,
) {
    NONE("none", 0),
    LOW("low", 1),
    MEDIUM("medium", 2),
    HIGH("high", 3),
    ;

    companion object {
        fun fromWire(value: String): ReminderPriority =
            entries.firstOrNull { it.wireValue == value.trim().lowercase() }
                ?: throw IllegalArgumentException("priority is none, low, medium or high")
    }
}

internal enum class ReminderRecurrenceFrequency(
    val wireValue: String,
) {
    DAILY("daily"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    YEARLY("yearly"),
    ;

    companion object {
        fun fromWire(value: String): ReminderRecurrenceFrequency =
            entries.firstOrNull { it.wireValue == value.trim().lowercase() }
                ?: throw IllegalArgumentException("frequency must be daily, weekly, monthly, or yearly")
    }
}

internal data class ReminderRecurrence(
    val frequency: ReminderRecurrenceFrequency,
    val interval: Int = 1,
    val weekdays: Set<DayOfWeek> = emptySet(),
    val skipHolidays: Boolean = false,
    val holidayRegion: String? = null,
    val includeMakeupWorkdays: Boolean = false,
) {
    init {
        require(interval in 1..365) { "Recurrence interval must be 1..365" }
    }

    fun toJson(): JSONObject =
        JSONObject().apply {
            put("frequency", frequency.wireValue)
            put("interval", interval)
            if (weekdays.isNotEmpty()) {
                put("weekdays", JSONArray(DayOfWeek.entries.filter { it in weekdays }.map { it.name.lowercase() }))
            }
            put("skip_holidays", skipHolidays)
            if (!holidayRegion.isNullOrBlank()) put("holiday_region", normalizeHolidayRegion(holidayRegion))
            if (includeMakeupWorkdays) put("include_makeup_workdays", true)
        }

    companion object {
        fun fromJson(json: JSONObject): ReminderRecurrence {
            val freq = ReminderRecurrenceFrequency.fromWire(json.getString("frequency"))
            val interval = json.optInt("interval", 1)
            val weekdaysArray = json.optJSONArray("weekdays")
            val weekdays =
                if (weekdaysArray != null) {
                    buildSet {
                        for (i in 0 until weekdaysArray.length()) {
                            add(DayOfWeek.valueOf(weekdaysArray.getString(i).trim().uppercase()))
                        }
                    }
                } else {
                    emptySet()
                }
            val skipHolidays = json.optBoolean("skip_holidays", false)
            val region =
                json
                    .optString("holiday_region")
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let(::normalizeHolidayRegion)
            val includeMakeup = json.optBoolean("include_makeup_workdays", false)
            return ReminderRecurrence(freq, interval, weekdays, skipHolidays, region, includeMakeup)
        }
    }
}

internal data class MobileReminderList(
    val id: String,
    val title: String,
    val writable: Boolean = true,
    val isDefault: Boolean = false,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("title", title)
            .put("writable", writable)
            .put("default", isDefault)

    companion object {
        fun fromJson(json: JSONObject): MobileReminderList =
            MobileReminderList(
                id = json.getString("id"),
                title = json.getString("title"),
                writable = json.optBoolean("writable", true),
                isDefault = json.optBoolean("default", false),
            )
    }
}

internal data class MobileReminderItem(
    val id: String,
    val listId: String,
    val title: String,
    val notes: String? = null,
    val priority: ReminderPriority = ReminderPriority.NONE,
    val due: Instant? = null,
    val dueDate: LocalDate? = null,
    val allDay: Boolean = false,
    val completed: Boolean = false,
    val completedAt: Instant? = null,
    val recurrence: ReminderRecurrence? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun toStorageJson(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("list_id", listId)
            put("title", title)
            if (notes != null) put("notes", notes)
            put("priority", priority.wireValue)
            if (due != null) put("due", due.toString())
            if (dueDate != null) put("due_date", dueDate.toString())
            put("all_day", allDay)
            put("completed", completed)
            if (completedAt != null) put("completed_at", completedAt.toString())
            if (recurrence != null) put("recurrence", recurrence.toJson())
            put("created_at", createdAt.toString())
            put("updated_at", updatedAt.toString())
        }

    fun toWireJson(listTitle: String): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("title", title)
            put("list", listTitle)
            put("list_id", listId)
            if (!notes.isNullOrEmpty()) put("notes", notes.take(500))
            put("priority", priority.wireValue)
            if (due != null) {
                put("due", due.toString())
            } else if (dueDate != null) {
                put("due_date", dueDate.toString())
                put("all_day", true)
            }
            put("completed", completed)
            if (completedAt != null) put("completed_at", completedAt.toString())
            if (recurrence != null) put("recurrence", recurrence.toJson())
        }

    companion object {
        fun fromStorageJson(json: JSONObject): MobileReminderItem =
            MobileReminderItem(
                id = json.getString("id"),
                listId = json.getString("list_id"),
                title = json.getString("title"),
                notes = if (json.has("notes") && !json.isNull("notes")) json.getString("notes") else null,
                priority = ReminderPriority.fromWire(json.optString("priority", "none")),
                due =
                    if (json.has("due") && !json.isNull("due")) {
                        Instant.parse(json.getString("due"))
                    } else {
                        null
                    },
                dueDate =
                    if (json.has("due_date") && !json.isNull("due_date")) {
                        LocalDate.parse(json.getString("due_date"))
                    } else {
                        null
                    },
                allDay = json.optBoolean("all_day", false),
                completed = json.optBoolean("completed", false),
                completedAt =
                    if (json.has("completed_at") && !json.isNull("completed_at")) {
                        Instant.parse(json.getString("completed_at"))
                    } else {
                        null
                    },
                recurrence = json.optJSONObject("recurrence")?.let { ReminderRecurrence.fromJson(it) },
                createdAt = Instant.parse(json.getString("created_at")),
                updatedAt = Instant.parse(json.getString("updated_at")),
            )
    }
}

internal interface MobileRemindersStore {
    fun listLists(): List<MobileReminderList>

    fun upsertList(list: MobileReminderList): MobileReminderList

    fun deleteList(listId: String): Boolean

    fun allItems(): List<MobileReminderItem>

    fun findItem(id: String): MobileReminderItem?

    fun upsertItem(item: MobileReminderItem): MobileReminderItem

    fun deleteItem(id: String): Boolean
}

internal class InMemoryMobileRemindersStore(
    initialLists: List<MobileReminderList> = listOf(DEFAULT_REMINDER_LIST),
    initialItems: List<MobileReminderItem> = emptyList(),
) : MobileRemindersStore {
    private val lock = Any()
    private val lists = LinkedHashMap<String, MobileReminderList>().apply { initialLists.forEach { put(it.id, it) } }
    private val items = LinkedHashMap<String, MobileReminderItem>().apply { initialItems.forEach { put(it.id, it) } }

    override fun listLists(): List<MobileReminderList> = synchronized(lock) { lists.values.toList() }

    override fun upsertList(list: MobileReminderList): MobileReminderList =
        synchronized(lock) {
            if (list.isDefault) {
                lists.replaceAll { _, existing -> existing.copy(isDefault = false) }
            }
            lists[list.id] = list
            list
        }

    override fun deleteList(listId: String): Boolean =
        synchronized(lock) {
            val target = lists[listId] ?: return false
            if (target.isDefault) return false
            lists.remove(listId)
            items.entries.removeIf { it.value.listId == listId }
            true
        }

    override fun allItems(): List<MobileReminderItem> = synchronized(lock) { items.values.toList() }

    override fun findItem(id: String): MobileReminderItem? = synchronized(lock) { items[id] }

    override fun upsertItem(item: MobileReminderItem): MobileReminderItem =
        synchronized(lock) {
            items[item.id] = item
            item
        }

    override fun deleteItem(id: String): Boolean = synchronized(lock) { items.remove(id) != null }

    companion object {
        val DEFAULT_REMINDER_LIST =
            MobileReminderList(id = "default", title = "Reminders", writable = true, isDefault = true)
    }
}

/** Durable atomic JSON file store for app-backed Android Reminders, scoped per account & profile. */
internal class FileMobileRemindersStore(
    private val file: File,
) : MobileRemindersStore {
    private val lock = Any()

    init {
        synchronized(lock) {
            if (!file.exists()) {
                writeSnapshot(listOf(InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST), emptyList())
            }
        }
    }

    override fun listLists(): List<MobileReminderList> = synchronized(lock) { readSnapshot().first }

    override fun upsertList(list: MobileReminderList): MobileReminderList =
        synchronized(lock) {
            val (lists, items) = readSnapshot()
            val updated =
                lists
                    .map { if (list.isDefault) it.copy(isDefault = false) else it }
                    .filterNot { it.id == list.id } + list
            writeSnapshot(updated, items)
            list
        }

    override fun deleteList(listId: String): Boolean =
        synchronized(lock) {
            val (lists, items) = readSnapshot()
            val target = lists.firstOrNull { it.id == listId } ?: return false
            if (target.isDefault) return false
            writeSnapshot(lists.filterNot { it.id == listId }, items.filterNot { it.listId == listId })
            true
        }

    override fun allItems(): List<MobileReminderItem> = synchronized(lock) { readSnapshot().second }

    override fun findItem(id: String): MobileReminderItem? =
        synchronized(lock) { readSnapshot().second.firstOrNull { it.id == id } }

    override fun upsertItem(item: MobileReminderItem): MobileReminderItem =
        synchronized(lock) {
            val (lists, items) = readSnapshot()
            val updated = items.filterNot { it.id == item.id } + item
            writeSnapshot(lists, updated)
            item
        }

    override fun deleteItem(id: String): Boolean =
        synchronized(lock) {
            val (lists, items) = readSnapshot()
            if (items.none { it.id == id }) return false
            writeSnapshot(lists, items.filterNot { it.id == id })
            true
        }

    private fun readSnapshot(): Pair<List<MobileReminderList>, List<MobileReminderItem>> {
        if (!file.exists()) {
            return listOf(InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST) to emptyList()
        }
        val root = JSONObject(file.readText(Charsets.UTF_8))
        val listsArray = root.optJSONArray("lists") ?: JSONArray()
        val lists =
            List(listsArray.length()) { idx -> MobileReminderList.fromJson(listsArray.getJSONObject(idx)) }
                .ifEmpty { listOf(InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST) }
        val itemsArray = root.optJSONArray("items") ?: JSONArray()
        val items = List(itemsArray.length()) { idx -> MobileReminderItem.fromStorageJson(itemsArray.getJSONObject(idx)) }
        return lists to items
    }

    private fun writeSnapshot(
        lists: List<MobileReminderList>,
        items: List<MobileReminderItem>,
    ) {
        file.parentFile?.mkdirs()
        val root =
            JSONObject()
                .put("version", 1)
                .put("lists", JSONArray(lists.map { it.toJson() }))
                .put("items", JSONArray(items.map { it.toStorageJson() }))
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(root.toString(), Charsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
