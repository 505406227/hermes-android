package app.hermes.android.gateway

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountProviderTest {
    @Test fun aLoginOpensOnlyItsOwnVerificationPage() {
        val urls = mapOf(
            AccountProvider.Codex to "https://auth.openai.com/codex/device",
            AccountProvider.Nous to "https://portal.nousresearch.com/device?user_code=ABC-D",
            AccountProvider.MiniMax to "https://platform.minimax.io/oauth",
            AccountProvider.Grok to "https://accounts.x.ai/device",
        )
        for ((account, link) in urls) {
            val reply = JSONObject().put("code", "ABCD-9012").put("link", link).put("token", "ignored")
            assertEquals(link, AccountChallenge.read(account, reply).link)
            for (wrong in urls.keys - account) assertNull(wrong.verifyLink(link))
            assertNull(account.verifyLink(link.replace("https", "http")))
            assertNull(account.verifyLink(link.replace("https://", "https://other@")))
            val host = link.toHttpUrl().host
            assertNull(account.verifyLink("https://$host.attacker.example/"))
            assertNull(account.verifyLink("javascript:alert(1)"))
            assertNull(account.verifyLink("https://attacker.example/?" + link))
            assertTrue(runCatching { AccountChallenge.read(account, reply.put("code", "AB\nCD")) }.isFailure)
        }
        assertNull(AccountProvider.Codex.verifyLink("https://auth.openai.com:9000/"))
        assertNull(AccountProvider.forId("custom"))
    }

    @Test fun nativeAccountsSurviveReopenWithoutApiKeysOrCustomRoutes() {
        for (account in AccountProvider.entries) {
            val entry = Provider(account.url, "model/one", "", label = account.label, account = account)
            assertEquals(entry, Provider.decode(entry.encode()))
            assertEquals("", Provider.decode(entry.copy(model = "").encode()).model)
            assertFalse(entry.summary().getBoolean("hasKey"))
            assertFalse(entry.summary().has("key"))
            assertTrue(runCatching { entry.copy(key = "no-mixing") }.isFailure)
            assertTrue(runCatching { entry.copy(url = "https://example.org/v1".toHttpUrl()) }.isFailure)
            assertTrue(runCatching { entry.copy(route = RelayRoute(43210, "a".repeat(64))) }.isFailure)
            assertTrue(runCatching { Provider.decode(entry.encode().put("account", "unknown")) }.isFailure)
        }
    }

    @Test fun catalogsOnlyContainUniqueModelIdsInProviderOrder() {
        val reply = JSONObject("""{"models":["a","b:1214","a","no spaces",null,{"id":"a"},42],"token":"ignored"}""")
        assertEquals(listOf("a", "b:1214"), accountCatalog(reply))
        assertTrue(accountCatalog(JSONObject()).isEmpty())
    }
}
