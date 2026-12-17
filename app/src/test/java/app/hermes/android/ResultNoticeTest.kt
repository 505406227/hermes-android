package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultNoticeTest {
    private val owner = ResultReminderOwner("account-private", "https://example.invalid", "private-user")
    private val source = ResultSource(ResultKind.Native, "alpha", "private-room", "first", "private-title")
    private val entry = TaskResult(source, 10L, "任务已完成", "private-body")

    @Test fun nothingIsEnabledOrBackfilledByDefault() {
        assertFalse(ResultInboxState(listOf(entry)).notificationsEnabled)
        assertNull(entry.copy(unread = false).noticeFor(owner))
        assertNull(entry.copy(source = source.copy(profile = null)).noticeFor(owner))
        assertNull(entry.copy(source = source.copy(kind = ResultKind.Legacy)).noticeFor(owner))
        assertNull(entry.copy(source = source.copy(kind = ResultKind.Schedule)).noticeFor(owner))
    }

    @Test fun opaqueNotificationSlotsAreScopedToAccountBotAndConversation() {
        val first = requireNotNull(entry.noticeFor(owner))
        val second = requireNotNull(entry.copy(source = source.copy(task = "second")).noticeFor(owner))
        assertEquals(first.tag, second.tag)
        assertNotEquals(first.key, second.key)
        assertNotEquals(first.tag, entry.noticeFor(owner.copy(userId = "other"))?.tag)
        assertNotEquals(first.tag, entry.noticeFor(owner.copy(origin = "https://elsewhere.invalid"))?.tag)
        assertNotEquals(first.tag, entry.copy(source = source.copy(profile = "beta")).noticeFor(owner)?.tag)
        assertNotEquals(first.tag, entry.copy(source = source.copy(kind = ResultKind.Group)).noticeFor(owner)?.tag)
        assertNotEquals(first.tag, entry.copy(source = source.copy(storedId = "different")).noticeFor(owner)?.tag)
        for (secret in listOf(owner.storageKey, owner.origin, owner.userId, "alpha", source.owner, source.title, entry.body)) {
            assertFalse(first.toString().contains(secret))
        }
    }

    @Test fun burstCollapsesAndReadingAnOlderReplyNeverDismissesTheNewerOne() {
        val queue = ResultNoticeQueue()
        val first = ResultNotice("one", "first")
        val second = ResultNotice("one", "second")
        val separate = ResultNotice("two", "third")
        assertTrue(queue.offer(first))
        assertFalse(queue.offer(first))
        assertFalse(queue.offer(second))
        assertFalse(queue.offer(separate))
        val delivered = queue.drain()
        assertEquals(listOf(second, separate), delivered)
        delivered.forEach(queue::published)
        assertTrue(queue.remove(setOf(first.key)).isEmpty())
        assertEquals(listOf("one"), queue.remove(setOf(second.key)))
        assertEquals(listOf("two"), queue.clear())
    }

    @Test fun readsAndAccountSwitchesCancelEvenBeforeTheNotificationIsSent() {
        val queue = ResultNoticeQueue()
        queue.offer(ResultNotice("one", "first"))
        assertTrue(queue.remove(setOf("first")).isEmpty())
        assertTrue(queue.drain().isEmpty())
        queue.published(ResultNotice("two", "second"))
        queue.offer(ResultNotice("two", "third"))
        assertEquals(listOf("two"), queue.clear())
        assertTrue(queue.drain().isEmpty())
    }
}
