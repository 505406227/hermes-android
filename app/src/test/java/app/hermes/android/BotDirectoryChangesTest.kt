package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class BotDirectoryChangesTest {
    private fun owner(id: String) = TaskOwner("https://example.invalid", "test", 1, 2L, id, 3L, 4L to 5L)

    private fun row(
        id: String,
        text: String = "",
        auto: Boolean = false,
    ) = JSONObject().put("name", id).put("description", text).put("description_auto", auto)

    private fun MockWebServer.roster(vararg profiles: JSONObject) =
        enqueue(MockResponse().setBody(JSONObject().put("profiles", JSONArray(profiles.toList())).toString()))

    @Test
    fun orderRequiresAllOwnersAndRevisionsAndKeepsAuthoritativeScopeUntilSave() {
        val ids = listOf("first", "archived", "last")
        val summaries =
            ids.associateWith {
                BotProfileSummary(it, "", "", false, 0, if (it == "archived") "{\"hidden\":true}" else null)
            }
        val staged = requireNotNull(startBotSort(ids, summaries, ::owner))
        assertEquals(ids, staged.map { it.owner.profile })
        assertEquals(listOf("first", "last", "archived"), staged.moveBot("last", -1).map { it.owner.profile })
        assertEquals(staged, staged.moveBot("first", -1))
        assertNull(startBotSort(ids, summaries - "last", ::owner))
        assertNull(startBotSort(ids, summaries) { if (it == "last") owner("first") else owner(it) })
        assertNull(startBotSort(ids, summaries) { if (it == "archived") null else owner(it) })
        assertNull(startBotSort(ids + "first", summaries, ::owner))
    }

    @Test
    fun neverDeletesDefaultAndRejectsAnEntryChangedBetweenReviewAndApply() =
        runTest {
            MockWebServer().use { server ->
                val client = AgentDistributionClient(server.url("/"), OkHttpClient())
                server.roster(row("default"), row("b", "old"))
                val roster = client.listProfiles()
                assertTrue(runCatching { reviewBotDirectoryChange(owner("default"), roster, BotDirectoryChange.Delete) }.isFailure)
                assertTrue(runCatching { reviewBotDirectoryChange(owner("b"), roster, BotDirectoryChange.Rename, "all") }.isFailure)
                val plan = reviewBotDirectoryChange(owner("b"), roster, BotDirectoryChange.Delete)
                assertTrue(plan.retiresIdentity)
                assertFalse(reviewBotDirectoryChange(owner("default"), roster, BotDirectoryChange.Rename, "My Bot").retiresIdentity)
                var stops = 0
                server.roster(row("default"), row("b", "changed"))
                assertTrue(runCatching { client.applyReviewedBotChange(plan) { stops++ } }.isFailure)
                assertTrue(runCatching { client.guarded { false }.applyReviewedBotChange(plan) { stops++ } }.isFailure)
                assertEquals(0, stops)
                assertEquals(2, server.requestCount)
                repeat(2) { assertEquals("GET", server.takeRequest().method) }
            }
        }

    @Test
    fun reportsIdentitySettlementSeparatelyAndNeverDisplaysArbitraryServerCommands() =
        runTest {
            MockWebServer().use { server ->
                val client = AgentDistributionClient(server.url("/"), OkHttpClient())
                server.roster(row("b"))
                val plan = reviewBotDirectoryChange(owner("b"), client.listProfiles(), BotDirectoryChange.Delete)
                server.roster(row("b"))
                server.enqueue(
                    MockResponse().setBody(
                        JSONObject()
                            .put("ok", true)
                            .put("identity_settled", false)
                            .put("settlement_pending", true)
                            .put("retry_command", "not-a-trusted-command")
                            .toString(),
                    ),
                )
                server.roster(row("default"))
                var stopped = false
                val result =
                    client.applyReviewedBotChange(plan) {
                        assertEquals(2, server.requestCount)
                        stopped = true
                    }
                assertTrue(stopped)
                assertTrue(result.pending)
                assertTrue(result.message.contains("已删除 @b 的目录"))
                assertFalse(result.message.contains("not-a-trusted-command"))
                assertEquals(4, server.requestCount)
                repeat(2) { assertEquals("GET", server.takeRequest().method) }
                val deletion = server.takeRequest()
                assertEquals("DELETE", deletion.method)
                assertEquals("/api/profiles/b", deletion.path)
                assertEquals("GET", server.takeRequest().method)
            }
        }

    @Test
    fun renameAndDescribeMustMatchBothServerReceiptAndFreshRoster() =
        runTest {
            MockWebServer().use { server ->
                val client = AgentDistributionClient(server.url("/"), OkHttpClient())
                server.roster(row("b", "personal"))
                val roster = client.listProfiles()
                val description = reviewBotDirectoryChange(owner("b"), roster, BotDirectoryChange.Describe)
                server.roster(row("b", "personal"))
                server.enqueue(MockResponse().setBody(row("b", "generated", true).put("ok", true).toString()))
                server.roster(row("b", "unconfirmed", true))
                assertTrue(runCatching { client.applyReviewedBotChange(description) }.isFailure)
                repeat(2) { server.takeRequest() }
                val request = server.takeRequest()
                assertEquals("/api/profiles/b/describe-auto", request.path)
                assertTrue(JSONObject(request.body.readUtf8()).getBoolean("overwrite"))
                assertEquals("GET", server.takeRequest().method)
                val rename = reviewBotDirectoryChange(owner("b"), roster, BotDirectoryChange.Rename, "c")
                server.roster(row("b", "personal"))
                server.enqueue(MockResponse().setBody(row("c").put("ok", true).toString()))
                server.roster(row("c", "personal"))
                var stopped = false
                assertTrue(client.applyReviewedBotChange(rename) { stopped = true }.message.contains("@c"))
                assertTrue(stopped)
                assertEquals("GET", server.takeRequest().method)
                assertEquals("PATCH", server.takeRequest().method)
                assertEquals("GET", server.takeRequest().method)
            }
        }

    @Test
    fun scopedAvatarUsesOnlyReviewedStillPngAndRequiresActualReadback() =
        runTest {
            val pixels =
                Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
                )
            val wire = Base64.getEncoder().encodeToString(pixels)
            val scope = NativeWorkspaceAccess.Profile("b")
            val payload = JSONObject().put("name", "b").put("asset", "avatar").put("data", wire)
            assertTrue(scope.allows("profiles.set_asset", payload))
            assertFalse(NativeWorkspaceAccess.Profile("a").allows("profiles.set_asset", payload))
            assertFalse(scope.allows("profiles.set_asset", payload.put("clear", true)))
            payload.remove("data")
            assertTrue(scope.allows("profiles.set_asset", payload))
            assertFalse(scope.allows("profiles.set_asset", payload.put("asset", "other")))
            var current = false
            var calls = 0
            var allowed = true
            var accept = true
            val bound =
                BotProfileClient { id, method, params ->
                    calls++
                    assertEquals("b", id)
                    assertTrue(scope.allows(method, params))
                    when (method) {
                        "profiles.get_asset" ->
                            if (current) {
                                JSONObject()
                                    .put("found", true)
                                    .put("mime", "image/png")
                                    .put("size", pixels.size)
                                    .put("data", "data:image/png;base64,$wire")
                            } else {
                                JSONObject().put("found", false)
                            }
                        "profiles.set_asset" -> {
                            if (accept) current = params.opt("clear") != true
                            JSONObject()
                                .put("ok", true)
                                .put("asset", "avatar")
                                .put("size", if (params.opt("clear") == true) 0 else pixels.size)
                        }
                        else -> error(method)
                    }
                }.guarded { allowed }
            bound.replaceAvatar("b", null, pixels)
            assertEquals(3, calls)
            assertTrue(runCatching { bound.replaceAvatar("b", null, pixels) }.isFailure)
            assertEquals(4, calls)
            accept = false
            assertTrue(runCatching { bound.replaceAvatar("b", pixels, null) }.isFailure)
            assertEquals(7, calls)
            allowed = false
            assertTrue(runCatching { bound.replaceAvatar("b", pixels, null) }.isFailure)
            assertEquals(7, calls)
        }

    @Test
    fun continuationReviewNeedsAHeldOwnerAListedNameAndTheSameRow() =
        runTest {
            MockWebServer().use { server ->
                val client = AgentDistributionClient(server.url("/"), OkHttpClient())
                server.roster(row("b", "old"))
                val roster = client.listProfiles()
                assertTrue(runCatching { reviewUnsettledIdentity(owner("b"), roster, null) }.isFailure)
                assertTrue(runCatching { reviewUnsettledIdentity(owner("c"), roster, "held") }.isFailure)
                val review = reviewUnsettledIdentity(owner("b"), roster, "held")
                assertEquals("b", review.id)
                assertEquals(review, reviewUnsettledIdentity(owner("b"), roster, "held"))
                assertFalse(review.toString().contains("held"))
                assertFalse(reviewUnsettledIdentity(owner("b"), roster, "other") == review)
                server.roster(row("b", "changed"))
                assertFalse(reviewUnsettledIdentity(owner("b"), client.listProfiles(), "held") == review)
                server.enqueue(
                    MockResponse().setBody(
                        JSONObject()
                            .put("profiles", JSONArray().put(row("b", "old")))
                            .put("unfinished_deletes", JSONArray().put(JSONObject().put("name", "b")))
                            .toString(),
                    ),
                )
                assertTrue(runCatching { reviewUnsettledIdentity(owner("b"), client.listProfiles(), "held") }.isFailure)
                assertEquals(3, server.requestCount)
                repeat(3) { assertEquals("GET", server.takeRequest().method) }
            }
        }
}
