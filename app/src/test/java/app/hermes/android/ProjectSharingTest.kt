package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProjectSharingTest {
    private val grants = mapOf("alpha" to 2L, "beta" to 4L, "other" to 6L)

    private fun row(vararg agents: String) =
        JSONObject()
            .put("id", "stored-1")
            .put("slug", "tasks")
            .put("name", "示例")
            .put("folders", JSONArray())
            .put("archived", false)
            .put("created_at", 12L)
            .put("agents", JSONArray(agents.toList()))

    private fun roster(vararg agents: String) = JSONObject().put("projects", JSONArray().put(row(*agents)))

    private val record = row("beta", "alpha").projectRecord("alpha")!!

    private fun share(vararg selected: String) = ProjectChange.share(record, ProjectSharing.review(record, selected.toList(), grants)!!)

    @Test fun neverGuessAFailedOrPartialRosterFromTheCurrentBot() {
        assertEquals(listOf("alpha", "beta"), record.agents)
        for (raw in listOf(
            row(),
            row("alpha", "alpha"),
            row("alpha", "BadName"),
            row("alpha").put("partial", true),
            row("alpha").put("agents_complete", false),
            row("alpha").put("agents", JSONArray().put(22)),
            row("alpha").apply { remove("agents") },
        )) {
            val original = raw.projectRecord("alpha")!!
            assertNull(original.agents)
            assertNull(ProjectSharing.review(original, listOf("alpha", "other"), grants))
        }
        val cut = mobileProjects("alpha", roster("alpha").put("truncated", true)).single().record!!
        assertNull(cut.agents)
        assertFalse(record.sharingSummary(setOf("alpha")).contains("beta"))
        assertNull(ProjectSharing.review(record, emptyList(), grants))
        assertNull(ProjectSharing.review(record, listOf("beta", "other"), grants - "alpha"))
        assertNull(ProjectSharing.review(record, listOf("alpha", "alpha"), grants))
        assertNull(ProjectSharing.review(record, listOf("other"), grants - "other"))
        assertNull(ProjectSharing.review(record.copy(archived = true), listOf("alpha"), grants))
        assertNull(ProjectSharing.review(record.copy(profile = "other"), listOf("alpha"), grants))
    }

    @Test fun projectWriteGrantOnlyAcceptsTheExactReviewedWholeList() {
        val change = share("other", "alpha")
        val sharing = change.sharing!!
        assertEquals(listOf("other"), sharing.added)
        assertEquals(listOf("beta"), sharing.removed)
        assertFalse(sharing.permits(grants + ("beta" to 5L)))
        val access = NativeWorkspaceAccess.ProjectWrite(change)
        assertTrue(access.allows("projects.set_agents", change.params()))
        assertFalse(
            NativeWorkspaceAccess.Profile("alpha").allows("projects.set_agents", change.params()),
        )
        assertFalse(
            access.allows(
                "projects.set_agents",
                change.params().put("agents", JSONArray().put("other")),
            ),
        )
        assertFalse(access.allows("projects.set_agents", change.params().put("profile", "alpha")))
        assertFalse(access.allows("projects.set_agents", change.params().put("id", "other")))
        assertFalse(access.allows("projects.delete", change.params()))
    }

    @Test fun simultaneousChangeBlocksWriteEvenWhenTheProjectTitleIsTheSame() =
        runBlocking {
            val attempt = ProjectAttempt(share("alpha", "other"))
            val outcome =
                attempt.applyOnce(read = { roster("alpha", "beta", "other") }) {
                    fail("changed roster")
                    JSONObject()
                }
            assertEquals(ProjectOutcome.Changed, outcome)
            assertFalse(attempt.dispatched)
        }

    @Test fun removingCurrentBotVerifiesResultThroughARemainingGrant() =
        runBlocking {
            val attempt = ProjectAttempt(share("other"))
            var writes = 0
            var verifies = 0

            suspend fun submit() =
                attempt.applyOnce(
                    read = { roster("alpha", "beta") },
                    readFrom = {
                        assertEquals("other", it)
                        verifies++
                        roster("other").put("profile", it)
                    },
                    write = {
                        writes++
                        JSONObject().put("project", row("other"))
                    },
                )
            assertEquals("other", (submit() as ProjectOutcome.Saved).record.profile)
            assertTrue(submit() is ProjectOutcome.Saved)
            assertEquals(1, writes)
            assertEquals(2, verifies)
        }

    @Test fun lostReceiptOrChangedPostReadNeverTriggersAnotherWrite() =
        runBlocking {
            for (lost in listOf(true, false)) {
                val attempt = ProjectAttempt(share("alpha", "other"))
                var writes = 0

                suspend fun submit() =
                    attempt.applyOnce(read = { roster("alpha", "beta") }) {
                        writes++
                        if (lost) throw ApiException("lost")
                        JSONObject().put("project", row("alpha", "other"))
                    }
                assertEquals(ProjectOutcome.Unconfirmed, submit())
                assertEquals(ProjectOutcome.Unconfirmed, submit())
                assertEquals(1, writes)
            }
        }
}
