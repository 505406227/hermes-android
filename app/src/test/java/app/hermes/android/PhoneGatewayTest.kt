package app.hermes.android

import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PhoneGatewayTest {
    @Test
    fun acceptingAnEndpointNeverChangesDestinationImplicitly() {
        listOf("https://ollama.com", "https://ollama.com/v1/", "https://ollama.com/v1/chat/completions")
            .forEach { assertEquals(PhoneProtocol.OLLAMA, PhoneProtocol.endpoint(it).toString()) }
        assertEquals("https://example.com/org/openai/v1", PhoneProtocol.endpoint("https://example.com/org/openai/v1/").toString())
        listOf(
            "http://example.com",
            "http://127.0.0.1",
            "https://localhost",
            "https://key@example.com",
            "https://example.com/?key=test",
            "https://example.com#other",
            "https://example.com/\\test",
            "https://example.com/%2fother",
            "https://127.0.0.1/v1",
        ).forEach { assertNull(PhoneProtocol.endpoint(it)) }
        assertTrue(PhoneProtocol.modelId.matches(PhoneProtocol.SUGGESTED_MODEL))
    }

    @Test
    fun loopbackIsOnlyAccessibleViaTheBoundGateway() {
        assertTrue(parseDashboardServer(phoneOrigin.toString()) is DashboardServerInput.Invalid)
        assertTrue(parseDashboardServer("http://127.0.0.1:45123") is DashboardServerInput.Invalid)
        val url = checkNotNull(phoneOrigin.resolve("/api/sessions?profile=default"))
        assertEquals("http://127.0.0.1:45123/api/sessions?profile=default", localTarget(url, 45123).toString())
        for (u in listOf(
            "https://other.example/api/ws",
            "https://on-device.hermes.invalid/api/auth/me",
            "https://on-device.hermes.invalid/",
        )) {
            assertThrows(IOException::class.java) { localTarget(u.toHttpUrl(), 45123) }
        }
        assertThrows(IOException::class.java) { localTarget(url, 0) }
    }

    @Test
    fun reinstallNeverReusesAnOlderLocalAccount() {
        val first = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity("a".repeat(32), "device"))
        val replacement = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity("b".repeat(32), "device"))
        val other = AccountStorageScope.forAccount("https://other.example".toHttpUrl(), NativeAccountIdentity("a".repeat(32), "device"))
        assertNotEquals(first.key, replacement.key)
        assertNotEquals(first.key, other.key)
    }

    @Test
    fun offlineHintsAndReceiverNoticeReflectPrerequisitesAndActualRecipient() {
        val ollama = PhoneSetupForm().pickTemplate(PhoneProtocol.OLLAMA)
        val ollamaUrl = checkNotNull(PhoneProtocol.endpoint(ollama.base))
        val missing = requireNotNull(phoneAddressProblem(ollamaUrl, "", reuse = false))
        assertEquals(missing, phoneStartRequirement(missing, ollama.model, ServiceIssue.OFFLINE))

        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        for (issue in listOf(ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED)) {
            val blockedHint = requireNotNull(phoneModelPickerHint(zhCtx, false, issue, usable = false, model = ollama.model, result = null))
            assertFalse(blockedHint, blockedHint.contains("打开本机") || blockedHint.contains("启动本机") || blockedHint.contains("输入模型名"))

            for (badModel in listOf("", "bad model")) {
                assertNotNull(phoneStartRequirement(null, badModel, issue))
                val hint = requireNotNull(phoneModelPickerHint(zhCtx, false, issue, usable = true, model = badModel, result = null))
                assertFalse(hint, hint.contains("启动本机"))
            }
            assertFalse(requireNotNull(phoneStartRequirement(null, "", issue)).contains("选择模型"))

            assertNull(phoneStartRequirement(null, "qwen3:8b", issue))
            val readyHint = requireNotNull(phoneModelPickerHint(zhCtx, false, issue, usable = true, model = "qwen3:8b", result = null))
            assertTrue(readyHint, readyHint.contains("启动本机") && readyHint.contains("联网"))
        }

        val customUrl = checkNotNull(PhoneProtocol.endpoint("https://model.invalid/v1"))
        assertNull(phoneAddressProblem(customUrl, "", reuse = false))
        val notices =
            listOf(
                Triple(phoneReceiverNotice(ollamaUrl, null, "Ollama Cloud", sendsKey = true), "Ollama Cloud", true),
                Triple(phoneReceiverNotice(customUrl, null, null, sendsKey = false), "model.invalid", false),
                Triple(phoneReceiverNotice(customUrl, null, null, sendsKey = true), "model.invalid", true),
                Triple(
                    phoneReceiverNotice(AccountProvider.Nous.url, AccountProvider.Nous, null, sendsKey = false),
                    AccountProvider.Nous.label,
                    false,
                ),
            )
        for ((notice, recipient, expectsKey) in notices) {
            assertTrue(notice, notice.contains("本机") && notice.contains(recipient))
            assertEquals(notice, expectsKey, notice.contains("密钥"))
        }
    }

    @Test
    fun endpointAndProviderChangesIsolateDefaultsProtectManualValuesAndSafeDrafts() {
        val defaultOllama = PhoneSetupForm().pickTemplate(PhoneProtocol.OLLAMA)
        assertEquals(PhoneProtocol.SUGGESTED_MODEL, defaultOllama.model)

        // Switching template or editing to another endpoint (directly or via incomplete input) clears system default.
        for (target in listOf("https://api.openai.com/v1", "")) {
            assertEquals("", defaultOllama.pickTemplate(target).model)
        }
        val (directMoved, directCleared) = defaultOllama.editAddress("https://model.invalid/v1", selected = null)
        assertTrue(directCleared)
        assertEquals("", directMoved.model)

        val (partial, partialCleared) = defaultOllama.editAddress("https://", selected = null)
        assertTrue(partialCleared)
        assertEquals("", partial.editAddress("https://model.invalid/v1", selected = null).first.model)

        // Manual model input (even identical to SUGGESTED_MODEL) survives endpoint edits and template switches.
        for (manualModel in listOf("my-custom:7b", PhoneProtocol.SUGGESTED_MODEL)) {
            val manual = defaultOllama.editModel(manualModel)
            assertEquals(manualModel, manual.editAddress("https://model.invalid/v1", selected = null).first.model)
            assertEquals(manualModel, manual.pickTemplate("").model)
        }

        // Rotation snapshots keep non-sensitive manual drafts during incomplete URL entry, never persist raw/secret URLs.
        for (incompleteUrl in listOf("https://", "https://model.invalid:", "model.invalid/v1")) {
            val incompleteDraft =
                PhoneEntryDraft(
                    defaultOllama
                        .toggleDetails()
                        .editLabel("自建")
                        .editModel("qwen3:8b")
                        .editAddress(incompleteUrl, selected = null)
                        .first,
                )
            val snap = incompleteDraft.snapshot()
            assertEquals(incompleteUrl, listOf("", "自建", "", "qwen3:8b", Provider.API_MODE_CHAT_COMPLETIONS, "true", "true", "true"), snap)
            val restoredIncomplete = requireNotNull(PhoneEntryDraft.restore(snap).form)
            assertEquals("自建", restoredIncomplete.label)
            assertEquals("qwen3:8b", restoredIncomplete.model)
            assertTrue(restoredIncomplete.details && restoredIncomplete.manualModel && restoredIncomplete.manualLabel)
        }

        // Legacy 6-field snapshots infer Ollama system default so a subsequent origin change still clears it.
        val legacyOllama =
            requireNotNull(
                PhoneEntryDraft
                    .restore(
                        listOf("", "", PhoneProtocol.OLLAMA, PhoneProtocol.SUGGESTED_MODEL, Provider.API_MODE_CHAT_COMPLETIONS, "false"),
                    ).form,
            )
        assertFalse(legacyOllama.manualModel)
        assertEquals("", legacyOllama.editAddress("https://model.invalid/v1", selected = null).first.model)

        for (badUrl in listOf("http://secret@example.com", "https://example.com/?key=sk-123", "https://localhost/v1")) {
            assertTrue(badUrl, PhoneEntryDraft(PhoneSetupForm(base = badUrl)).snapshot().isEmpty())
            val dirtyCustom =
                PhoneEntryDraft(
                    PhoneSetupForm(base = badUrl, details = true, model = "qwen3:8b", manualModel = true),
                ).snapshot()
            assertTrue(badUrl, dirtyCustom.none { it.contains("secret") || it.contains("sk-123") || it.contains("localhost") })
            assertEquals("", dirtyCustom[2])
        }
    }

    @Test
    fun savedProfilesAndAccountsEnforceExactEndpointCredentialBoundaries() {
        val accountSaved =
            SavedService(
                id = "c".repeat(32),
                label = AccountProvider.Nous.label,
                address = AccountProvider.Nous.url.toString(),
                model = "hermes-3",
                hasKey = false,
                account = AccountProvider.Nous,
            )
        val proxySaved =
            SavedService(
                id = "b".repeat(32),
                label = "Team A",
                address = "https://proxy.invalid/team-a/v1",
                model = "team-a-model",
                hasKey = true,
            )
        val otherUrl = checkNotNull(PhoneProtocol.endpoint("https://model.invalid/v1"))

        // OAuth accounts have hasKey == false yet still require profile ID for exact-URL discovery and in-place save.
        val accountUrl = checkNotNull(PhoneProtocol.endpoint(accountSaved.address))
        assertFalse(phoneCanReuseKey(accountSaved, accountUrl, ""))
        assertEquals(accountSaved.id, phoneDiscoverProfileId(accountSaved, accountUrl, "", reuse = false))
        assertEquals(accountSaved.id, phoneConfigureProfileId(accountSaved.id, accountSaved, accountUrl, ""))
        assertEquals("", phoneDiscoverProfileId(accountSaved, otherUrl, "", reuse = false))
        assertEquals("", phoneDiscoverProfileId(accountSaved, accountUrl, "sk-unexpected", reuse = false))
        assertEquals("", phoneConfigureProfileId(accountSaved.id, accountSaved, otherUrl, ""))
        assertEquals("", phoneConfigureProfileId(accountSaved.id, accountSaved, accountUrl, "sk-unexpected"))

        // In-place update on exact saved endpoint keeps ID and key reuse (or replaces key cleanly).
        val loaded = PhoneSetupForm().pickSaved(proxySaved)
        val teamAUrl = checkNotNull(PhoneProtocol.endpoint(proxySaved.address))
        assertTrue(phoneCanReuseKey(proxySaved, teamAUrl, ""))
        assertEquals(proxySaved.id, phoneDiscoverProfileId(proxySaved, teamAUrl, "", reuse = true))
        assertEquals("", phoneDiscoverProfileId(proxySaved, teamAUrl, "sk-new", reuse = false))
        assertEquals(proxySaved.id, phoneConfigureProfileId(loaded.active, proxySaved, teamAUrl, ""))
        assertEquals(proxySaved.id, phoneConfigureProfileId(loaded.active, proxySaved, teamAUrl, "sk-new"))

        // Both same-host different-path (/team-b/v1) and different-host edits detach from Team A without inheriting its state or key.
        for (nextAddress in listOf("https://proxy.invalid/team-b/v1", "https://model.invalid/v1")) {
            val (moved, cleared) = loaded.editAddress(nextAddress, selected = proxySaved)
            val nextUrl = checkNotNull(PhoneProtocol.endpoint(moved.base))
            assertTrue(nextAddress, cleared)
            assertEquals(nextAddress, "", moved.active)
            assertEquals(nextAddress, "", moved.label)
            assertEquals(nextAddress, "", moved.model)
            assertFalse(nextAddress, phoneCanReuseKey(proxySaved, nextUrl, ""))
            assertEquals(nextAddress, "", phoneDiscoverProfileId(proxySaved, nextUrl, "", reuse = false))
            assertEquals(nextAddress, "", phoneConfigureProfileId(proxySaved.id, proxySaved, nextUrl, ""))
            assertEquals(nextAddress, "", phoneConfigureProfileId(proxySaved.id, proxySaved, nextUrl, "sk-team-b"))

            val (customized, _) = loaded.editLabel("自定义").editModel("local-llm").editAddress(nextAddress, selected = proxySaved)
            assertEquals(nextAddress, "", customized.active)
            assertEquals(nextAddress, "自定义", customized.label)
            assertEquals(nextAddress, "local-llm", customized.model)
        }
    }

    @Test
    fun bodylessDeleteIsNeverRetriedAfter503WithZeroRetryAfter() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setHeader("Retry-After", "0")
                    .setBody("unavailable"),
            )
            val client =
                OkHttpClient
                    .Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .addInterceptor { chain -> chain.proceed(tagPhoneWriteAttempt(chain.request())) }
                    .addNetworkInterceptor { chain ->
                        verifyPhoneWriteAttempt(chain.request())
                        chain.proceed(chain.request())
                    }.build()
            val req =
                Request
                    .Builder()
                    .url(server.url("/api/mcp/servers/docs"))
                    .delete()
                    .build()
            assertThrows(IOException::class.java) { client.newCall(req).execute().close() }
            assertEquals(1, server.requestCount)
        }
    }
}
