package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEditReviewTest {
    private val profile = "alpha"
    private val target = profile to "tip"
    private val root = profileSessionKey(profile, "root")
    private val tip = profileSessionKey(profile, "tip")
    private val middle = profileSessionKey(profile, "middle")
    private val entry =
        DirectorySession(
            sessionId = root,
            aliases = setOf(root, tip),
            storedSessionId = tip,
            deletionLineage = setOf(middle),
            title = "标题",
            running = false,
            startedAt = 1L,
            source = "gateway",
        )
    private val row =
        SessionSidebarItem(
            key = "session:$root",
            title = entry.title,
            status = null,
            selected = false,
            lastActiveAt = 2L,
            onSelect = { error("no navigation") },
            directoryEntry = entry,
            sessionIds = setOf(root, tip),
            profileName = profile,
            sourceChannel = "gateway",
        )
    private val callbacks =
        SidebarMutationCallbacks(
            onDelete = { error("no deletion during review") },
            onRename = { _, _ -> error("no rename during review") },
        )

    private fun policy(item: SessionSidebarItem?) = resolveSidebarRowActionPolicy(item, false, callbacks, null)

    @Test
    fun deletionAndBatchUseTheSameScopeWithoutAddingCompressionIdsToHistory() {
        val owner = TaskOwner("test", "account", 1, 1L, profile, 0L, 0L to 0L)
        val actual = checkNotNull(BatchTarget.from(row, owner))
        assertEquals(setOf(root, tip, middle), actual.keys)
        assertEquals(actual.keys, row.deletionReviewKeys())
        assertFalse(middle in entry.allKnownKeys())
        val captured = mutableListOf<Set<String>>()
        val capture: (String, Set<String>) -> () -> Boolean = { name, keys ->
            assertEquals(profile, name)
            captured.add(keys)
            val allowed = { true }
            allowed
        }
        val deletion = SessionEditReview(ChatEdit.Delete, target, row, capture)
        val rename = SessionEditReview(ChatEdit.Rename, target, row, capture)
        assertEquals(listOf(actual.keys, setOf(tip)), captured)
        assertTrue(deletion.allows(row, policy(row)))
        assertTrue(rename.allows(row, policy(row)))
    }

    @Test
    fun differentScopeOrTitleNeedsFreshConfirmationButAnUnreadUpdateDoesNot() {
        val review = SessionEditReview(ChatEdit.Delete, target, row)
        val next = profileSessionKey(profile, "next")
        for (change in listOf(
            row.copy(title = "更新后的标题"),
            row.copy(sessionIds = row.sessionIds + next),
            row.copy(directoryEntry = entry.copy(storedSessionId = root)),
            row.copy(directoryEntry = entry.copy(aliases = entry.aliases + next)),
            row.copy(directoryEntry = entry.copy(deletionLineage = emptySet())),
            row.copy(directoryEntry = entry.copy(deletionLineage = setOf(next))),
        )) {
            assertFalse(review.allows(change, policy(change)))
        }
        val harmless = row.copy(lastActiveAt = 42L, directoryEntry = entry.copy(unread = true))
        assertTrue(review.allows(harmless, policy(harmless)))
        assertTrue(SessionEditReview(ChatEdit.Rename, target, row).allows(row.copy(title = "已更新"), policy(row)))
    }

    @Test
    fun sessionOrProfileWithdrawalBetweenFramesExpiresOnlyTheBoundReview() {
        val revocations = DeliveryRevocations()

        fun review(operation: ChatEdit) =
            SessionEditReview(operation, target, row) { name, keys ->
                revocations.capture(name, keys.mapTo(mutableSetOf()) { it.rawSessionId() })
            }

        val remove = review(ChatEdit.Delete)
        val rename = review(ChatEdit.Rename)
        revocations.revoke("beta", "tip")
        revocations.revoke(profile, "other")
        assertTrue(remove.allows(row, policy(row)))
        revocations.revoke(profile, "middle")
        assertFalse(remove.allows(row, policy(row)))
        assertTrue(rename.allows(row, policy(row)))
        revocations.revoke(profile, "tip")
        assertFalse(rename.allows(row, policy(row)))
        val refreshed = review(ChatEdit.Delete)
        assertTrue(refreshed.allows(row, policy(row)))
        revocations.revoke(profile)
        assertFalse(refreshed.allows(row, policy(row)))
        val beforeLogout = review(ChatEdit.Rename)
        revocations.reset()
        assertFalse(beforeLogout.allows(row, policy(row)))
    }

    @Test
    fun changingProtectionDoesNotPermitADeleteOrTransferItToAnotherBot() {
        val review = SessionEditReview(ChatEdit.Delete, target, row)
        val locked =
            listOf(
                row.copy(hasPendingApproval = true),
                row.copy(hasLocalDraft = true),
                row.copy(cloudPinned = true),
                row.copy(deletionBlockedReason = "请先停止回复"),
                row.copy(sourceChannel = "telegram"),
                row.copy(profileName = "beta"),
                null,
            )
        for (item in locked) assertFalse(review.allows(item, policy(item)))
        assertFalse(review.allows(row, policy(row).copy(deleteAssessment = null)))
        assertFalse(review.allows(row, policy(row).copy(canDelete = false)))
    }
}
