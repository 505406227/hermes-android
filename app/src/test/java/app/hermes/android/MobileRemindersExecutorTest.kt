package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class MobileRemindersExecutorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test
    fun listFiltersSortsPaginatesAndValidatesCompletedWindow() {
        var now = Instant.parse("2026-05-01T08:00:00Z")
        val store =
            InMemoryMobileRemindersStore(
                initialLists =
                    listOf(
                        MobileReminderList("default", "Reminders", writable = true, isDefault = true),
                        MobileReminderList("work", "Work", writable = true),
                        MobileReminderList("ro", "ReadOnly", writable = false),
                    ),
            )
        val executor = MobileRemindersExecutor(store, clock = { now }, zoneProvider = { shanghai })

        val r1 =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Pay electricity bill")
                    .put("due", "2026-05-03T09:00:00+08:00")
                    .put("priority", "low"),
            )
        val r2 =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Ship release checklist")
                    .put("notes", "Verify bill of materials")
                    .put("due", "2026-05-02T09:00:00+08:00")
                    .put("list", "Work")
                    .put("priority", "high"),
            )
        val r3 =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Undated reading list")
                    .put("priority", "medium"),
            )
        val r4 =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "All-day tax filing")
                    .put("due_date", "2026-05-04"),
            )

        // Default incomplete list includes undated and sorts dated earliest-first, undated last.
        val allIncomplete = executor.executeWireList(JSONObject())
        assertEquals(4, allIncomplete.getInt("total"))
        val titles =
            List(4) { allIncomplete.getJSONArray("reminders").getJSONObject(it).getString("title") }
        assertEquals(
            listOf(
                "Ship release checklist",
                "Pay electricity bill",
                "All-day tax filing",
                "Undated reading list",
            ),
            titles,
        )

        // Due range defaults include_undated = false, explicit override = true includes undated.
        val rangedDefault =
            executor.executeWireList(
                JSONObject()
                    .put("due_start", "2026-05-01T00:00:00+08:00")
                    .put("due_end", "2026-05-04T00:00:00+08:00"),
            )
        assertEquals(2, rangedDefault.getInt("total"))

        val rangedWithUndated =
            executor.executeWireList(
                JSONObject()
                    .put("due_start", "2026-05-01T00:00:00+08:00")
                    .put("due_end", "2026-05-04T00:00:00+08:00")
                    .put("include_undated", true),
            )
        assertEquals(3, rangedWithUndated.getInt("total"))

        // Query matches both title and notes case-insensitively.
        val queried = executor.executeWireList(JSONObject().put("query", "BILL"))
        assertEquals(2, queried.getInt("total"))

        // List ID filter + pagination (limit=1, offset=0 -> next_offset=1).
        val page1 =
            executor.executeWireList(
                JSONObject()
                    .put("list_ids", JSONArray(listOf("default")))
                    .put("limit", 1)
                    .put("offset", 0),
            )
        assertEquals(3, page1.getInt("total"))
        assertEquals(1, page1.getJSONArray("reminders").length())
        assertEquals(1, page1.getInt("next_offset"))

        // Completed filtering & validation.
        now = Instant.parse("2026-05-02T10:00:00Z")
        executor.executeWireComplete(JSONObject().put("id", r1.getString("id")))
        now = Instant.parse("2026-05-02T12:00:00Z")
        executor.executeWireComplete(JSONObject().put("id", r2.getString("id")))

        val completed = executor.executeWireList(JSONObject().put("status", "completed"))
        assertEquals(2, completed.getInt("total"))
        assertEquals(r2.getString("id"), completed.getJSONArray("reminders").getJSONObject(0).getString("id"))

        // completed_start without status=completed fails.
        try {
            executor.executeWireList(
                JSONObject()
                    .put("status", "incomplete")
                    .put("completed_start", "2026-05-01T00:00:00Z"),
            )
            fail("Expected rejection of completed_start with incomplete status")
        } catch (_: IllegalArgumentException) {
        }

        // Read-only list creation fails.
        try {
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Should fail")
                    .put("list_id", "ro"),
            )
            fail("Expected read-only list rejection")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(r3.getString("id"), store.findItem(r3.getString("id"))?.id)
        assertEquals(r4.getString("id"), store.findItem(r4.getString("id"))?.id)
    }

    @Test
    fun updateSupportsPartialPatchesClearNotesClearDueAndReopen() {
        val now = Instant.parse("2026-05-01T08:00:00Z")
        val store = InMemoryMobileRemindersStore()
        val executor = MobileRemindersExecutor(store, clock = { now }, zoneProvider = { shanghai })

        val created =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Prepare demo")
                    .put("notes", "Initial notes")
                    .put("due", "2026-05-05T14:00:00+08:00")
                    .put("priority", "medium"),
            )
        val id = created.getString("id")

        // Complete then reopen via update(completed = false), clear notes & due date.
        executor.executeWireComplete(JSONObject().put("id", id))
        val updated =
            executor.executeWireUpdate(
                JSONObject()
                    .put("id", id)
                    .put("title", "Prepare final demo")
                    .put("notes", "")
                    .put("clear_due", true)
                    .put("priority", "high")
                    .put("completed", false),
            )
        assertEquals("Prepare final demo", updated.getString("title"))
        assertFalse(updated.has("notes"))
        assertFalse(updated.has("due"))
        assertFalse(updated.has("due_date"))
        assertEquals("high", updated.getString("priority"))
        assertFalse(updated.getBoolean("completed"))
        assertFalse(updated.has("completed_at"))

        // Reject empty update and mutually exclusive due fields.
        try {
            executor.executeWireUpdate(JSONObject().put("id", id))
            fail("Expected empty update rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            executor.executeWireUpdate(
                JSONObject()
                    .put("id", id)
                    .put("due", "2026-05-06T09:00:00Z")
                    .put("clear_due", true),
            )
            fail("Expected mutually exclusive due/clear_due rejection")
        } catch (_: IllegalArgumentException) {
        }

        assertTrue(executor.deleteReminder(id))
        assertNull(store.findItem(id))
    }

    @Test
    fun updateRejectsExplicitJsonNullOnNonNullableFieldsWithoutMutatingItem() {
        val now = Instant.parse("2026-05-01T08:00:00Z")
        val store =
            InMemoryMobileRemindersStore(
                initialLists =
                    listOf(
                        MobileReminderList("default", "Reminders", writable = true, isDefault = true),
                        MobileReminderList("work", "Work", writable = true),
                    ),
            )
        val executor = MobileRemindersExecutor(store, clock = { now }, zoneProvider = { shanghai })
        val created =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Quarterly OKRs")
                    .put("list_id", "work")
                    .put("priority", "high")
                    .put("due", "2026-05-10T09:00:00+08:00")
                    .put(
                        "recurrence",
                        JSONObject().put("frequency", "weekly").put("interval", 1),
                    ),
            )
        val id = created.getString("id")

        val nonNullableFields =
            listOf("title", "notes", "due", "due_date", "clear_due", "list_id", "list", "priority", "completed")
        for (field in nonNullableFields) {
            try {
                executor.executeWireUpdate(JSONObject().put("id", id).put(field, JSONObject.NULL))
                fail("Expected IllegalArgumentException for explicit null on '$field'")
            } catch (_: IllegalArgumentException) {
            }
        }
        // Item stays untouched in "work" list (never silently rewritten onto "default").
        val intact = store.findItem(id)
        assertEquals("work", intact?.listId)
        assertEquals(ReminderPriority.HIGH, intact?.priority)
        assertEquals("Quarterly OKRs", intact?.title)

        // Explicit null on recurrence IS valid and clears recurrence.
        val clearedRecurrence =
            executor.executeWireUpdate(JSONObject().put("id", id).put("recurrence", JSONObject.NULL))
        assertFalse(clearedRecurrence.has("recurrence"))
        assertNull(store.findItem(id)?.recurrence)
    }

    @Test
    fun weeklyMondayReminderSkipsCnAndUsPublicHolidaysOnCompletionAndExpansion() {
        val now = Instant.parse("2026-04-27T01:05:00Z")
        val store = InMemoryMobileRemindersStore()
        val customCalendar =
            DefaultRegionalHolidayCalendar(
                customHolidaysByRegion =
                    mapOf("CN" to mapOf(LocalDate.of(2026, 5, 18) to "Company Wellness Day")),
            )
        val executor =
            MobileRemindersExecutor(
                store = store,
                holidayCalendar = customCalendar,
                clock = { now },
                zoneProvider = { shanghai },
            )

        // V.4 #5: Every Monday 09:00 skipping CN statutory holidays.
        // Mon 2026-04-27 -> Mon 2026-05-04 is CN Labor Day (May 1-5) -> skips to Mon 2026-05-11!
        val created =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Weekly Team Sync")
                    .put("due", "2026-04-27T09:00:00+08:00")
                    .put(
                        "recurrence",
                        JSONObject()
                            .put("frequency", "weekly")
                            .put("interval", 1)
                            .put("weekdays", JSONArray(listOf("monday")))
                            .put("skip_holidays", true)
                            .put("holiday_region", "CN"),
                    ),
            )
        val completed = executor.executeWireComplete(JSONObject().put("id", created.getString("id")))
        assertTrue(completed.getBoolean("completed"))
        val next = completed.getJSONObject("next_occurrence")
        assertEquals("2026-05-11T01:00:00Z", next.getString("due"))

        // Upcoming occurrences from 2026-04-27 skip 2026-05-04 (Labor Day) and 2026-05-18 (custom holiday).
        val recurrence =
            ReminderRecurrence(
                frequency = ReminderRecurrenceFrequency.WEEKLY,
                interval = 1,
                weekdays = setOf(DayOfWeek.MONDAY),
                skipHolidays = true,
                holidayRegion = "CN",
            )
        val upcoming =
            executor.upcomingOccurrences(
                recurrence = recurrence,
                firstOrAnchorDate = LocalDate.of(2026, 4, 27),
                timeOfDay = LocalTime.of(9, 0),
                zone = shanghai,
                count = 3,
            )
        assertEquals(
            listOf(
                LocalDate.of(2026, 4, 27),
                LocalDate.of(2026, 5, 11),
                LocalDate.of(2026, 5, 25),
            ),
            upcoming.map { it.toLocalDate() },
        )

        // CN National Day (Oct 1-7, 2026): Mon 2026-09-28 skips Mon 2026-10-05 -> Mon 2026-10-12.
        assertEquals(
            LocalDate.of(2026, 10, 12),
            executor.nextOccurrenceDate(recurrence, LocalDate.of(2026, 9, 28)),
        )

        // US Labor Day (first Monday of September 2026 = 2026-09-07) skipped -> 2026-09-14.
        val usRecurrence = recurrence.copy(holidayRegion = "US")
        assertEquals(
            LocalDate.of(2026, 9, 14),
            executor.nextOccurrenceDate(usRecurrence, LocalDate.of(2026, 8, 31)),
        )
    }

    @Test
    fun fileStorePersistsAtomicallyAcrossReloads() {
        val file = File(tempFolder.root, "reminders/default.json")
        val writerStore = FileMobileRemindersStore(file)
        val writerExec = MobileRemindersExecutor(writerStore, zoneProvider = { shanghai })
        val created =
            writerExec.executeWireCreate(
                JSONObject()
                    .put("title", "Buy oat milk")
                    .put("due_date", "2026-05-20")
                    .put("priority", "high"),
            )

        val readerStore = FileMobileRemindersStore(file)
        val loaded = readerStore.findItem(created.getString("id"))
        assertEquals("Buy oat milk", loaded?.title)
        assertEquals(LocalDate.of(2026, 5, 20), loaded?.dueDate)
        assertEquals(ReminderPriority.HIGH, loaded?.priority)
        assertTrue(readerStore.deleteItem(created.getString("id")))
        assertNull(FileMobileRemindersStore(file).findItem(created.getString("id")))
    }

    @Test
    fun enforcesAllowedListScopeReadOnlyListsAndAllowRecurringBoundaries() {
        val now = Instant.parse("2026-05-01T08:00:00Z")
        val store =
            InMemoryMobileRemindersStore(
                initialLists =
                    listOf(
                        MobileReminderList("default", "Personal", writable = true, isDefault = true),
                        MobileReminderList("work", "Work", writable = true),
                        MobileReminderList("team", "Team", writable = true),
                        MobileReminderList("ro", "Secret ReadOnly List", writable = false),
                    ),
                initialItems =
                    listOf(
                        MobileReminderItem(
                            id = "ro-item",
                            listId = "ro",
                            title = "Read-only entry",
                            createdAt = now,
                            updatedAt = now,
                        ),
                    ),
            )
        val executor = MobileRemindersExecutor(store, clock = { now }, zoneProvider = { shanghai })
        val workItem =
            executor.executeWireCreate(
                JSONObject().put("title", "Work task").put("list_id", "work"),
                allowedListIds = setOf("work"),
            )
        val personalItem =
            executor.executeWireCreate(JSONObject().put("title", "Personal task"))

        // 1. Scoped list omits unshared lists and items; requesting an unshared list_id fails closed.
        val scopedList = executor.executeWireList(JSONObject(), allowedListIds = setOf("work"))
        assertEquals(1, scopedList.getInt("total"))
        assertEquals(1, scopedList.getJSONArray("lists").length())
        assertEquals("work", scopedList.getJSONArray("lists").getJSONObject(0).getString("id"))
        try {
            executor.executeWireList(
                JSONObject().put("list_ids", JSONArray(listOf("default"))),
                allowedListIds = setOf("work"),
            )
            fail("Expected out-of-scope list_ids rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            executor.executeWireList(JSONObject(), allowedListIds = emptySet())
            fail("Expected empty allowedListIds rejection")
        } catch (_: IllegalArgumentException) {
        }

        // 2. Omitting list when multiple non-default writable lists are allowed fails closed (never guesses).
        try {
            executor.executeWireCreate(
                JSONObject().put("title", "Ambiguous target"),
                allowedListIds = setOf("work", "team"),
            )
            fail("Expected ambiguous reminder list rejection")
        } catch (_: IllegalArgumentException) {
        }

        // 3. Complete/update/delete reject items outside allowedListIds AND items in read-only lists (without leaking list name).
        try {
            executor.executeWireComplete(
                JSONObject().put("id", personalItem.getString("id")),
                allowedListIds = setOf("work"),
            )
            fail("Expected out-of-scope complete rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            executor.executeWireUpdate(
                JSONObject().put("id", workItem.getString("id")).put("list_id", "default"),
                allowedListIds = setOf("work"),
            )
            fail("Expected moving to unshared list rejection")
        } catch (_: IllegalArgumentException) {
        }
        for (roOp in listOf<() -> Unit>(
            { executor.executeWireComplete(JSONObject().put("id", "ro-item")) },
            { executor.executeWireUpdate(JSONObject().put("id", "ro-item").put("title", "Edited")) },
            { executor.deleteReminder("ro-item") },
        )) {
            try {
                roOp()
                fail("Expected read-only list rejection")
            } catch (error: IllegalArgumentException) {
                assertFalse(error.message.orEmpty().contains("Secret ReadOnly List"))
            }
        }

        // 4. allowRecurring=false blocks recurring creation/update and prevents auto-spawning on complete.
        val recurringObj =
            JSONObject()
                .put("frequency", "weekly")
                .put("interval", 1)
                .put("weekdays", JSONArray(listOf("monday")))
        try {
            executor.executeWireCreate(
                JSONObject().put("title", "Blocked recurring").put("recurrence", recurringObj),
                allowRecurring = false,
            )
            fail("Expected recurring create rejection when allowRecurring=false")
        } catch (_: IllegalArgumentException) {
        }
        val createdRec =
            executor.executeWireCreate(
                JSONObject().put("title", "Allowed recurring").put("recurrence", recurringObj),
                allowRecurring = true,
            )
        val completedWithoutSpawn =
            executor.executeWireComplete(
                JSONObject().put("id", createdRec.getString("id")),
                allowRecurring = false,
            )
        assertTrue(completedWithoutSpawn.getBoolean("completed"))
        assertFalse(completedWithoutSpawn.has("next_occurrence"))

        // 5. Strict JSON typing rejects non-string list_ids and non-object recurrence.
        try {
            executor.executeWireList(JSONObject().put("list_ids", JSONArray(listOf(123))))
            fail("Expected non-string list_ids rejection")
        } catch (_: IllegalArgumentException) {
        }
        try {
            executor.executeWireCreate(JSONObject().put("title", "Bad rec").put("recurrence", "weekly"))
            fail("Expected non-object recurrence rejection")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun missingListIdAndDuplicateTitlesFailClosedWithoutDefaultFallback() {
        val now = Instant.parse("2026-05-01T08:00:00Z")
        val store =
            InMemoryMobileRemindersStore(
                initialLists =
                    listOf(
                        MobileReminderList("default", "Personal", writable = true, isDefault = true),
                        MobileReminderList("work-1", "Work", writable = true),
                        MobileReminderList("work-2", "work", writable = true),
                    ),
                initialItems =
                    listOf(
                        MobileReminderItem(
                            id = "orphan-item",
                            listId = "deleted-list",
                            title = "Orphan entry",
                            createdAt = now,
                            updatedAt = now,
                        ),
                    ),
            )
        val executor = MobileRemindersExecutor(store, clock = { now }, zoneProvider = { shanghai })

        // Missing listId fails closed on complete, update (without target list), and delete; never falls back to DEFAULT_REMINDER_LIST.
        for (op in listOf<() -> Unit>(
            { executor.executeWireComplete(JSONObject().put("id", "orphan-item")) },
            { executor.executeWireUpdate(JSONObject().put("id", "orphan-item").put("title", "New")) },
            { executor.deleteReminder("orphan-item") },
        )) {
            try {
                op()
                fail("Expected missing listId rejection")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals("Orphan entry", store.findItem("orphan-item")?.title)
        assertEquals("deleted-list", store.findItem("orphan-item")?.listId)
        assertFalse(store.findItem("orphan-item")!!.completed)

        // Duplicate case-insensitive titles fail closed as ambiguous in both resolveRequestedListIds and write execution.
        assertTrue(
            executor
                .resolveRequestedListIds("reminders.create", JSONObject().put("title", "Dup").put("list", "Work"))
                .isEmpty(),
        )
        assertTrue(
            executor
                .resolveRequestedListIds("reminders.update", JSONObject().put("id", "orphan-item").put("list", "WORK"))
                .isEmpty(),
        )
        try {
            executor.executeWireCreate(JSONObject().put("title", "Dup").put("list", "Work"))
            fail("Expected ambiguous duplicate title rejection on create")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("list_id"))
        }
        val validItem = executor.executeWireCreate(JSONObject().put("title", "Valid").put("list_id", "work-1"))
        try {
            executor.executeWireUpdate(JSONObject().put("id", validItem.getString("id")).put("list", "WORK"))
            fail("Expected ambiguous duplicate title rejection on update")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("list_id"))
        }
    }
}
