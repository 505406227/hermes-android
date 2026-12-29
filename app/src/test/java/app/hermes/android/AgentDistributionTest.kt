package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentDistributionTest {
    private val httpClient = OkHttpClient()

    @Test
    fun uiPreferencesSortOrderHideAndAccentColorUseCasConfigure() =
        runTest {
            val calls = mutableListOf<Triple<String, String, JSONObject>>()
            val client =
                BotProfileClient { profile, method, params ->
                    calls += Triple(profile, method, params)
                    JSONObject()
                        .put("ok", true)
                        .put("applied", JSONObject().put("ui_meta", true))
                }
            val summary =
                BotProfileSummary(
                    name = "researcher",
                    displayName = "Researcher",
                    title = "研究助手",
                    hasAvatar = false,
                    revision = 4L,
                    botMetadata = """{"title":"研究助手"}""",
                )

            client.setHidden(summary, true)
            client.setSortOrder(summary, 2)
            client.setAccentColor(summary, "#2f80ed")

            assertEquals(3, calls.size)
            val hiddenPayload = calls[0].third
            assertEquals("profiles.configure", calls[0].second)
            assertEquals(4L, hiddenPayload.getJSONObject("ui_meta_expected_revisions").getLong("hermes-bots"))
            assertTrue(hiddenPayload.getJSONObject("ui_meta").getJSONObject("hermes-bots").getBoolean("hidden"))

            val orderPayload = calls[1].third
            assertEquals(2, orderPayload.getJSONObject("ui_meta").getJSONObject("hermes-bots").getInt("sort_order"))

            val accentPayload = calls[2].third
            assertEquals("custom:#2F80ED", accentPayload.getJSONObject("ui_meta").getJSONObject("hermes-bots").getString("accent_color"))

            val prefs =
                mapOf(
                    "alpha" to BotProfileUiPreferences(sortOrder = 2),
                    "beta" to BotProfileUiPreferences(hidden = true, sortOrder = 0),
                    "gamma" to BotProfileUiPreferences(sortOrder = 1),
                    "delta" to BotProfileUiPreferences(),
                )
            assertEquals(
                listOf("gamma", "alpha", "delta"),
                sortBotProfileIds(listOf("alpha", "beta", "gamma", "delta"), prefs, includeHidden = false),
            )
            assertEquals(
                listOf("beta", "gamma", "alpha", "delta"),
                sortBotProfileIds(listOf("alpha", "beta", "gamma", "delta"), prefs, includeHidden = true),
            )
            assertEquals("violet", normalizeAgentAccentColor("VIOLET"))
            assertEquals("custom:#AABBCC", normalizeAgentAccentColor("#aabbcc"))
            assertNull(normalizeAgentAccentColor("not-a-color"))
        }

    @Test
    fun uiPreferencesConflictRaisesProblem() =
        runTest {
            val client =
                BotProfileClient { _, _, _ ->
                    JSONObject()
                        .put("ok", true)
                        .put("applied", JSONObject().put("ui_meta_conflicts", JSONArray().put("hermes-bots")))
                }
            val summary = BotProfileSummary("coder", "Coder", "", false, revision = 1L, botMetadata = null)
            val failure = runCatching { client.setHidden(summary, true) }.exceptionOrNull()
            assertTrue(failure is BotProfileProblem)
        }

    @Test
    fun secretScrubberMasksEnvelopesTokensAndAssignmentLines() {
        val jsonInput =
            """
            {
              "provider": "openai-api",
              "api_key": {"encoding": "plain", "value": "sk-proj-1234567890abcdefghijklmnop"},
              "nested": [{"encoding": "base64", "value": "c2VjcmV0"}],
              "safe": {"encoding": "utf8", "other": "keep"}
            }
            """.trimIndent()
        val (maskedJson, envelopeCount) = AgentExportScrubber.maskSecretEnvelopesJson(jsonInput)
        assertEquals(2, envelopeCount)
        assertFalse(maskedJson.contains("sk-proj-"))
        assertFalse(maskedJson.contains("c2VjcmV0"))
        assertTrue(maskedJson.contains("\"value\": \"***\""))
        assertTrue(maskedJson.contains("\"other\": \"keep\""))

        val yamlInput =
            """
            model: claude-sonnet-4-6
            api_key: sk-ant-api03-secretvalue1234567890
            telegram_token: 123456789:AAH_abcdefghijklmnopqrstuvwxyz12345
            placeholder_key: ${'$'}{OPENAI_API_KEY}
            auth_header: Bearer eyJhbGciOiJIUzI1NiJ9.supersecretpayload
            url: https://alice:hunter2@proxy.example.com/v1
            """.trimIndent()
        val (scrubbedYaml, count) = AgentExportScrubber.redactSecretsText(yamlInput)
        assertTrue(count >= 4)
        assertFalse(scrubbedYaml.contains("sk-ant-api03"))
        assertFalse(scrubbedYaml.contains("123456789:AAH_"))
        assertFalse(scrubbedYaml.contains("supersecretpayload"))
        assertFalse(scrubbedYaml.contains("hunter2"))
        assertTrue(scrubbedYaml.contains("\${OPENAI_API_KEY}"))
        assertTrue(scrubbedYaml.contains("claude-sonnet-4-6"))
    }

    @Test
    fun archiveScrubberDropsSecretsAndPersonalDataUnlessExplicitlyOptedIn() {
        val rawArchive =
            TarGzCodec.writeTarGz(
                listOf(
                    TarArchiveEntry("analyst/SOUL.md", '0'.code.toByte(), "You are a sharp analyst.".encodeToByteArray()),
                    TarArchiveEntry(
                        "analyst/config.yaml",
                        '0'.code.toByte(),
                        "api_key: sk-1234567890abcdefghijklmnop\nmodel: gpt-5".encodeToByteArray(),
                    ),
                    TarArchiveEntry("analyst/auth.json", '0'.code.toByte(), """{"token":"secret"}""".encodeToByteArray()),
                    TarArchiveEntry("analyst/.env", '0'.code.toByte(), "OPENAI_API_KEY=sk-secret".encodeToByteArray()),
                    TarArchiveEntry("analyst/state.db", '0'.code.toByte(), "sqlite".encodeToByteArray()),
                    TarArchiveEntry("analyst/gateway-connections.json", '0'.code.toByte(), "{}".encodeToByteArray()),
                    TarArchiveEntry("analyst/cron/jobs.json", '0'.code.toByte(), "[]".encodeToByteArray()),
                    TarArchiveEntry("analyst/cron/runtime.lock", '0'.code.toByte(), "lock".encodeToByteArray()),
                    TarArchiveEntry("analyst/skills/.hub", '0'.code.toByte(), "meta".encodeToByteArray()),
                    TarArchiveEntry("analyst/skills/sql/SKILL.md", '0'.code.toByte(), "# SQL Skill".encodeToByteArray()),
                    TarArchiveEntry("analyst/memories/MEMORY.md", '0'.code.toByte(), "Private memory".encodeToByteArray()),
                    TarArchiveEntry("analyst/memories/USER.md", '0'.code.toByte(), "Private user profile".encodeToByteArray()),
                    TarArchiveEntry("analyst/sessions/s1.json", '0'.code.toByte(), "{}".encodeToByteArray()),
                    TarArchiveEntry("analyst/badlink", '2'.code.toByte(), ByteArray(0)),
                ),
            )

        // Default selection: personal memory, user profile, sessions ALL excluded; secrets mandatorily excluded/scrubbed.
        val defaultClean = scrubProfileArchive(rawArchive, AgentExportSelection())
        val defaultPaths = TarGzCodec.readTarGz(defaultClean.archiveBytes).map { it.path }.toSet()
        assertTrue("analyst/SOUL.md" in defaultPaths)
        assertTrue("analyst/config.yaml" in defaultPaths)
        assertTrue("analyst/cron/jobs.json" in defaultPaths)
        assertTrue("analyst/skills/sql/SKILL.md" in defaultPaths)
        assertFalse("analyst/auth.json" in defaultPaths)
        assertFalse("analyst/.env" in defaultPaths)
        assertFalse("analyst/state.db" in defaultPaths)
        assertFalse("analyst/gateway-connections.json" in defaultPaths)
        assertFalse("analyst/cron/runtime.lock" in defaultPaths)
        assertFalse("analyst/skills/.hub" in defaultPaths)
        assertFalse("analyst/memories/MEMORY.md" in defaultPaths)
        assertFalse("analyst/memories/USER.md" in defaultPaths)
        assertFalse("analyst/sessions/s1.json" in defaultPaths)
        assertFalse("analyst/badlink" in defaultPaths)
        val configEntry = TarGzCodec.readTarGz(defaultClean.archiveBytes).single { it.path == "analyst/config.yaml" }
        assertFalse(configEntry.bytes.decodeToString().contains("sk-1234567890"))
        assertTrue(defaultClean.report.secretsScrubbedCount >= 1)

        // Explicit opt-in includes MEMORY.md and USER.md, while STILL excluding auth.json/.env/sessions.
        val optInClean =
            scrubProfileArchive(
                rawArchive,
                AgentExportSelection(includePersonalMemory = true, includeUserProfile = true, includeSessions = false),
            )
        val optInPaths = TarGzCodec.readTarGz(optInClean.archiveBytes).map { it.path }.toSet()
        assertTrue("analyst/memories/MEMORY.md" in optInPaths)
        assertTrue("analyst/memories/USER.md" in optInPaths)
        assertFalse("analyst/sessions/s1.json" in optInPaths)
        assertFalse("analyst/auth.json" in optInPaths)
        assertFalse("analyst/.env" in optInPaths)
    }

    @Test
    fun distributionYamlRoundTripSemverAndImportPreviewEnforceSafety() {
        val manifest =
            DistributionManifest(
                name = "code-reviewer",
                version = "1.2.0",
                description = "Automated PR & security reviewer",
                hermesRequires = ">=1.0.8",
                author = "Hermes Team",
                license = "MIT",
                envRequires =
                    listOf(
                        DistributionEnvRequirement("GITHUB_TOKEN", "GitHub personal access token", required = true),
                        DistributionEnvRequirement("SLACK_WEBHOOK_URL", "Optional Slack alert", required = false, defaultValue = ""),
                    ),
                distributionOwned = listOf("SOUL.md", "config.yaml", "skills", "distribution.yaml"),
            )
        val yaml = renderDistributionYaml(manifest)
        val parsed = parseDistributionYaml(yaml)
        assertEquals("code-reviewer", parsed.name)
        assertEquals("1.2.0", parsed.version)
        assertEquals(">=1.0.8", parsed.hermesRequires)
        assertEquals(2, parsed.envRequires.size)
        assertEquals("GITHUB_TOKEN", parsed.envRequires[0].name)
        assertTrue(parsed.envRequires[0].required)
        assertFalse(parsed.envRequires[1].required)

        val envTemplate = renderDistributionEnvTemplate(parsed)
        assertTrue(envTemplate.contains("GITHUB_TOKEN="))
        assertTrue(envTemplate.contains("# SLACK_WEBHOOK_URL="))

        assertTrue(checkHermesVersionRequirement(">=1.0.8", "1.0.8").compatible)
        assertTrue(checkHermesVersionRequirement("1.0.7", "1.0.8-rc1").compatible)
        assertFalse(checkHermesVersionRequirement(">=2.0.0", "1.0.8").compatible)

        val archiveBytes =
            TarGzCodec.writeTarGz(
                listOf(
                    TarArchiveEntry("code-reviewer/distribution.yaml", '0'.code.toByte(), yaml.encodeToByteArray()),
                    TarArchiveEntry("code-reviewer/SOUL.md", '0'.code.toByte(), "# Reviewer".encodeToByteArray()),
                    TarArchiveEntry(
                        "code-reviewer/desktop.json",
                        '0'.code.toByte(),
                        """{"theme":"nous","accent_color":"violet"}""".encodeToByteArray(),
                    ),
                    TarArchiveEntry("code-reviewer/cron/jobs.json", '0'.code.toByte(), "[]".encodeToByteArray()),
                    TarArchiveEntry("code-reviewer/.env", '0'.code.toByte(), "LEAK=1".encodeToByteArray()),
                ),
            )
        val preview =
            inspectTarGzForImport(
                tarGzBytes = archiveBytes,
                existingProfiles = setOf("default", "code-reviewer"),
                currentHermesVersion = "1.0.8",
                availableEnvKeys = emptySet(),
            )
        assertEquals(AgentExportFormat.DISTRIBUTION_YAML_BUNDLE, preview.format)
        assertTrue(preview.nameConflict)
        assertFalse(preview.reservedNameRejected)
        assertTrue(preview.containsCronJobs)
        assertEquals("violet", preview.desktopOverlay?.accentColor)
        assertEquals(listOf("GITHUB_TOKEN"), preview.missingRequiredEnvVars)
        assertTrue(".env" in preview.scrubbedOrBlockedEntries)
        assertFalse(preview.canImport)
        assertTrue(preview.includedEntries.contains("SOUL.md"))

        // Importing as `default` MUST be rejected.
        val defaultOverride =
            inspectTarGzForImport(
                tarGzBytes = archiveBytes,
                existingProfiles = setOf("default"),
                targetNameOverride = "default",
                currentHermesVersion = "1.0.8",
            )
        assertTrue(defaultOverride.reservedNameRejected)
        assertFalse(defaultOverride.canImport)

        // Symlink inside archive MUST be rejected.
        val symlinkArchive =
            TarGzCodec.writeTarGz(
                listOf(
                    TarArchiveEntry("evil/SOUL.md", '2'.code.toByte(), ByteArray(0)),
                ),
            )
        val symlinkPreview = inspectTarGzForImport(symlinkArchive, existingProfiles = emptySet(), currentHermesVersion = "1.0.8")
        assertTrue(symlinkPreview.symlinkRejected)
        assertFalse(symlinkPreview.canImport)

        // Path traversal MUST be rejected.
        val traversalArchive =
            TarGzCodec.writeTarGz(
                listOf(
                    TarArchiveEntry("../escape/SOUL.md", '0'.code.toByte(), "hi".encodeToByteArray()),
                ),
            )
        val traversalPreview = inspectTarGzForImport(traversalArchive, existingProfiles = emptySet(), currentHermesVersion = "1.0.8")
        assertTrue(traversalPreview.unsafePathsRejected.isNotEmpty())
        assertFalse(traversalPreview.canImport)

        // Multi-root archive MUST be blocked from import (`multiRootRejected == true`, `canImport == false`).
        val multiRootArchive =
            TarGzCodec.writeTarGz(
                listOf(
                    TarArchiveEntry("alpha/SOUL.md", '0'.code.toByte(), "# A".encodeToByteArray()),
                    TarArchiveEntry("beta/SOUL.md", '0'.code.toByte(), "# B".encodeToByteArray()),
                ),
            )
        val multiRootPreview = inspectTarGzForImport(multiRootArchive, existingProfiles = emptySet(), currentHermesVersion = "1.0.8")
        assertTrue(multiRootPreview.multiRootRejected)
        assertFalse(multiRootPreview.canImport)

        // Flat archive: root-level `.env`/`auth.json` MUST be inspected & blocked, and extraRootFiles must not nest under `SOUL.md/`.
        val flatArchive =
            TarGzCodec.writeTarGz(
                listOf(
                    TarArchiveEntry("SOUL.md", '0'.code.toByte(), "# Flat".encodeToByteArray()),
                    TarArchiveEntry(".env", '0'.code.toByte(), "SECRET=leaked".encodeToByteArray()),
                    TarArchiveEntry("auth.json", '0'.code.toByte(), """{"token":"x"}""".encodeToByteArray()),
                ),
            )
        val flatPreview =
            inspectTarGzForImport(
                tarGzBytes = flatArchive,
                existingProfiles = emptySet(),
                targetNameOverride = "flat-agent",
                currentHermesVersion = "1.0.8",
            )
        assertTrue(".env" in flatPreview.scrubbedOrBlockedEntries)
        assertTrue("auth.json" in flatPreview.scrubbedOrBlockedEntries)
        assertTrue("SOUL.md" in flatPreview.includedEntries)
        val scrubbedFlat =
            scrubProfileArchive(
                tarGzBytes = flatArchive,
                selection = AgentExportSelection(),
                extraRootFiles = mapOf(DISTRIBUTION_MANIFEST_FILENAME to "name: flat-agent\nversion: 1.0.0\n"),
                fallbackRootName = "flat-agent",
            )
        val flatOutPaths = TarGzCodec.readTarGz(scrubbedFlat.archiveBytes).map { it.path }.toSet()
        assertTrue("flat-agent/SOUL.md" in flatOutPaths)
        assertTrue("flat-agent/distribution.yaml" in flatOutPaths)
        assertFalse("SOUL.md/distribution.yaml" in flatOutPaths)
        assertFalse("flat-agent/.env" in flatOutPaths)

        // Tar-bomb cumulative byte cap & entry-count cap MUST fail closed (IOException), never silently truncate.
        val multiEntryTar =
            TarGzCodec.writeTarGz(
                (1..5).map { idx ->
                    TarArchiveEntry("bot/file-$idx.txt", '0'.code.toByte(), ByteArray(1024) { 65 })
                },
            )
        val tooManyEntriesErr = runCatching { TarGzCodec.readTarGz(multiEntryTar, maxEntries = 3) }.exceptionOrNull()
        assertTrue(tooManyEntriesErr is java.io.IOException)
        val tooManyBytesErr = runCatching { TarGzCodec.readTarGz(multiEntryTar, maxTotalBytes = 2048L) }.exceptionOrNull()
        assertTrue(tooManyBytesErr is java.io.IOException)
    }

    @Test
    fun restLifecycleExportImportAndPostImportVerificationWorkEndToEnd() =
        runTest {
            MockWebServer().use { server ->
                val client = AgentDistributionClient(server.url("/"), httpClient)

                // 1. Delete `default` is blocked client-side with 0 HTTP requests.
                assertTrue(runCatching { client.deleteProfile("default") }.exceptionOrNull() is ApiException)
                assertEquals(0, server.requestCount)

                // 2. Rename, SOUL.md, Description, Model, Describe-Auto, Delete with settlement_pending.
                server.enqueue(MockResponse().setBody("""{"ok":true,"name":"coder-v2","path":"/home/u/.hermes/profiles/coder-v2"}"""))
                val renamed = client.renameProfile("coder", "coder-v2")
                assertEquals("coder-v2", renamed.name)
                val renameReq = server.takeRequest()
                assertEquals("PATCH", renameReq.method)
                assertEquals("/api/profiles/coder", renameReq.path)
                assertEquals("coder-v2", JSONObject(renameReq.body.readUtf8()).getString("new_name"))

                server.enqueue(MockResponse().setBody("""{"content":"# Coder Soul","exists":true}"""))
                assertEquals("# Coder Soul", client.getSoul("coder-v2").content)
                assertEquals("/api/profiles/coder-v2/soul", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                client.updateSoul("coder-v2", "# Updated Soul")
                val putSoulReq = server.takeRequest()
                assertEquals("PUT", putSoulReq.method)
                assertEquals("# Updated Soul", JSONObject(putSoulReq.body.readUtf8()).getString("content"))

                server.enqueue(MockResponse().setBody("""{"ok":true,"description":"Backend specialist","description_auto":false}"""))
                assertEquals("Backend specialist", client.updateDescription("coder-v2", "Backend specialist"))
                assertEquals("PUT", server.takeRequest().method)

                server.enqueue(MockResponse().setBody("""{"ok":true,"provider":"anthropic","model":"claude-sonnet-4-6"}"""))
                client.updateModel("coder-v2", "anthropic", "claude-sonnet-4-6")
                val modelReq = server.takeRequest()
                assertEquals("/api/profiles/coder-v2/model", modelReq.path)
                assertEquals("anthropic", JSONObject(modelReq.body.readUtf8()).getString("provider"))

                server.enqueue(MockResponse().setBody("""{"ok":true,"reason":null,"description":"Auto summary","description_auto":true}"""))
                val autoDesc = client.describeAuto("coder-v2", overwrite = true)
                assertTrue(autoDesc.ok)
                assertEquals("Auto summary", autoDesc.description)
                assertEquals("/api/profiles/coder-v2/describe-auto", server.takeRequest().path)

                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"path":"/tmp/x","identity_settled":false,"settlement_pending":true,"retry_command":"hermes profile delete coder-v2"}""",
                    ),
                )
                val deleted = client.deleteProfile("coder-v2")
                assertTrue(deleted.ok)
                assertTrue(deleted.settlementPending)
                assertEquals("hermes profile delete coder-v2", deleted.retryCommand)
                assertEquals("DELETE", server.takeRequest().method)

                // 3. Export download + scrub + distribution bundle.
                val rawTar =
                    TarGzCodec.writeTarGz(
                        listOf(
                            TarArchiveEntry("researcher/SOUL.md", '0'.code.toByte(), "# Researcher".encodeToByteArray()),
                            TarArchiveEntry("researcher/.env", '0'.code.toByte(), "SECRET=1".encodeToByteArray()),
                            TarArchiveEntry("researcher/memories/MEMORY.md", '0'.code.toByte(), "Private".encodeToByteArray()),
                        ),
                    )
                server.enqueue(MockResponse().setHeader("Content-Type", "application/gzip").setBody(Buffer().write(rawTar)))
                val bundle =
                    client.exportDistributionBundle(
                        name = "researcher",
                        manifest = DistributionManifest(name = "researcher", version = "1.0.0", hermesRequires = ">=1.0.8"),
                        desktopOverlay = DesktopAppearanceOverlay(theme = "nous", accentColor = "cyan"),
                    )
                val exportPaths = TarGzCodec.readTarGz(bundle.archiveBytes).map { it.path }.toSet()
                assertTrue("researcher/SOUL.md" in exportPaths)
                assertTrue("researcher/distribution.yaml" in exportPaths)
                assertTrue("researcher/desktop.json" in exportPaths)
                assertFalse("researcher/.env" in exportPaths)
                assertFalse("researcher/memories/MEMORY.md" in exportPaths)
                assertEquals("/api/profiles/researcher/export/download", server.takeRequest().path)

                // 4. Import & Post-Import Verification.
                assertTrue(
                    runCatching {
                        client.importProfileArchive(
                            "/tmp/a.tar.gz",
                            overrideName = "default",
                        )
                    }.exceptionOrNull() is ApiException,
                )
                server.enqueue(
                    MockResponse().setBody("""{"ok":true,"name":"imported-bot","desktop":{"theme":"catppuccin","accent_color":"pink"}}"""),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"profiles":[{"name":"imported-bot","is_default":false,"model":"gpt-5","provider":"openai-api","has_env":false,"skill_count":2,"gateway_running":false,"description":"Imported","description_auto":false,"display_name":"Imported Bot","bot_title":"","ui_meta":{}}],"unfinished_deletes":[]}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"content":"# Imported Soul","exists":true}"""))
                server.enqueue(MockResponse().setBody("""{"exists":true,"desktop":{"theme":"catppuccin","accent_color":"pink"}}"""))

                val verified =
                    client.importAndVerifyProfile(
                        archivePath = "/tmp/imported-bot.tar.gz",
                        overrideName = "imported-bot",
                        expectSoul = true,
                        requiredEnvVars = listOf(DistributionEnvRequirement("OPENAI_API_KEY", required = true)),
                        availableEnvKeys = setOf("OPENAI_API_KEY"),
                    )
                assertTrue(verified.verified)
                assertTrue(verified.profilePresent)
                assertTrue(verified.soulReadable)
                assertEquals("pink", verified.desktopOverlay?.accentColor)
                assertTrue(verified.missingRequiredEnvVars.isEmpty())
                assertEquals("/api/profiles/import", server.takeRequest().path)
                assertEquals("/api/profiles", server.takeRequest().path)
                assertEquals("/api/profiles/imported-bot/soul", server.takeRequest().path)
                assertEquals("/api/profiles/imported-bot/desktop-overlay", server.takeRequest().path)
            }
        }

    @Test
    fun subagentControlClientDispatchesSteerInterruptAndProcessStopKill() =
        runTest {
            val calls = mutableListOf<Triple<String, String, JSONObject>>()
            val control =
                SubagentControlClient { profile, method, params ->
                    calls += Triple(profile, method, params)
                    when (method) {
                        "subagent.steer" ->
                            JSONObject()
                                .put("status", "queued")
                                .put("subagent_id", params.getString("subagent_id"))
                                .put("text", params.getString("text"))
                        "subagent.interrupt" ->
                            JSONObject()
                                .put("found", true)
                                .put("subagent_id", params.getString("subagent_id"))
                        "process.list" ->
                            JSONObject().put(
                                "processes",
                                JSONArray().put(
                                    JSONObject()
                                        .put("session_id", "s1")
                                        .put("process_id", "proc-9")
                                        .put("started_at", "2026-10-06T14:10:09")
                                        .put("pid", 123)
                                        .put("command", "pytest /Users/alice/secret/tests")
                                        .put("cwd", "/Users/alice/workspace/hermes")
                                        .put("status", "running")
                                        .put("uptime_seconds", 42)
                                        .put("output_preview", "running in /Users/alice/workspace"),
                                ),
                            )
                        "process.kill" ->
                            JSONObject()
                                .put("status", "killed")
                                .put("session_id", params.getString("process_id"))
                                .put("command", "pytest /Users/alice/secret/tests")
                                .put("exit_code", 137)
                        "process.stop" ->
                            JSONObject()
                                .put("killed", 2)
                                .put("delegations", 1)
                        else -> error("unexpected method $method")
                    }
                }

            val steer = control.steerSubagent("default", "s1", "sub-1", "Focus on auth tests")
            assertEquals(SubagentSteerStatus.QUEUED, steer.status)
            assertEquals("subagent.steer", calls[0].second)
            assertEquals("s1", calls[0].third.getString("session_id"))
            assertEquals("sub-1", calls[0].third.getString("subagent_id"))

            val interrupt = control.interruptSubagent("default", "s1", "sub-1")
            assertTrue(interrupt.found)
            assertEquals("subagent.interrupt", calls[1].second)

            val procs = control.listProcesses("default", "s1")
            assertEquals(1, procs.size)
            assertEquals("proc-9", procs[0].processId)
            assertEquals("hermes", procs[0].cwdShortName)
            assertFalse(procs[0].outputPreview.contains("/Users/alice"))

            val kill = requireNotNull(control.killProcess("default", "s1", procs.single(), { true }))
            assertEquals(ProcessKillStatus.KILLED, kill.status)
            assertEquals(137, kill.exitCode)
            assertEquals("process.list", calls[3].second)
            assertEquals("process.kill", calls[4].second)

            val stop = control.killSelectedProcesses("default", "s1", procs) { true }
            assertEquals(1, stop.killed)
            assertEquals(0, stop.unconfirmed)
            assertEquals("process.list", calls[5].second)
            assertEquals("process.kill", calls[6].second)
            assertEquals("s1", calls[6].third.getString("session_id"))
            assertEquals("proc-9", calls[6].third.getString("process_id"))
            assertTrue(calls.none { it.second == "process.stop" })
        }

    @Test
    fun exportScrubberExcludesLogsAndStripsMcpServersFromConfigYamlAndMcpJson() =
        runTest {
            val rawConfigYaml =
                """
                model: claude-sonnet-4-6
                provider: anthropic
                mcp_servers:
                  keep-mcp:
                    command: npx
                    args: ["-y", "keep-server"]
                  secret-mcp:
                    url: https://secret.example/mcp
                    headers:
                      Authorization: Bearer sk-secret-1234567890
                display:
                  compact: true
                """.trimIndent() + "\n"
            val rawMcpJson =
                """
                {
                  "mcpServers": {
                    "keep-mcp": {"command": "npx"},
                    "secret-mcp": {"url": "https://secret.example/mcp"}
                  }
                }
                """.trimIndent()
            val rawArchive =
                TarGzCodec.writeTarGz(
                    listOf(
                        TarArchiveEntry("work/SOUL.md", '0'.code.toByte(), "# Work".encodeToByteArray()),
                        TarArchiveEntry("work/config.yaml", '0'.code.toByte(), rawConfigYaml.encodeToByteArray()),
                        TarArchiveEntry("work/mcp.json", '0'.code.toByte(), rawMcpJson.encodeToByteArray()),
                        TarArchiveEntry("work/logs/gateway.log", '0'.code.toByte(), "secret log line".encodeToByteArray()),
                        TarArchiveEntry("work/logs/agent.log", '0'.code.toByte(), "agent trace".encodeToByteArray()),
                        TarArchiveEntry("work/nested/debug.log", '0'.code.toByte(), "nested trace".encodeToByteArray()),
                    ),
                )

            // B100 + B101: includeMcp = false excludes logs/*.log, mcp.json, AND mcp_servers block from config.yaml.
            val noMcp = scrubProfileArchive(rawArchive, AgentExportSelection(includeMcp = false))
            val noMcpEntries = TarGzCodec.readTarGz(noMcp.archiveBytes).associateBy { it.path }
            assertFalse("work/logs/gateway.log" in noMcpEntries)
            assertFalse("work/logs/agent.log" in noMcpEntries)
            assertFalse("work/nested/debug.log" in noMcpEntries)
            assertTrue("logs/gateway.log" in noMcp.report.excludedFiles)
            assertTrue("logs/agent.log" in noMcp.report.excludedFiles)
            assertFalse("work/mcp.json" in noMcpEntries)
            val cleanedYaml = noMcpEntries.getValue("work/config.yaml").bytes.decodeToString()
            assertFalse(cleanedYaml.contains("mcp_servers"))
            assertFalse(cleanedYaml.contains("secret-mcp"))
            assertTrue(cleanedYaml.contains("model: claude-sonnet-4-6"))
            assertTrue(cleanedYaml.contains("provider: anthropic"))
            assertTrue(cleanedYaml.contains("display:"))
            assertTrue("config.yaml" in noMcp.report.scrubbedFiles)

            // Selective per-server MCP exclusion strips secret-mcp from both config.yaml and mcp.json.
            val partialMcp =
                scrubProfileArchive(
                    rawArchive,
                    AgentExportSelection(includeMcp = true, excludedMcpServers = setOf("secret-mcp")),
                )
            val partialEntries = TarGzCodec.readTarGz(partialMcp.archiveBytes).associateBy { it.path }
            val partialYaml = partialEntries.getValue("work/config.yaml").bytes.decodeToString()
            assertTrue(partialYaml.contains("keep-mcp:"))
            assertFalse(partialYaml.contains("secret-mcp:"))
            val partialMcpJson = JSONObject(partialEntries.getValue("work/mcp.json").bytes.decodeToString())
            assertTrue(partialMcpJson.getJSONObject("mcpServers").has("keep-mcp"))
            assertFalse(partialMcpJson.getJSONObject("mcpServers").has("secret-mcp"))

            // Flow-style inline mcp_servers: { ... } stripped cleanly without disturbing siblings or unrelated comments.
            val flowStripped =
                stripYamlTopLevelSection(
                    "model: gpt-5\nmcp_servers: {\n  a: 1\n}\n\n# Display section\nprovider: openai\n",
                    "mcp_servers",
                )
            assertEquals("model: gpt-5\n\n# Display section\nprovider: openai\n", flowStripped)

            // H2 / L3: zero-indented sequence under mcp_servers is removed while preserving sibling.
            val seqStripped =
                stripYamlTopLevelSection(
                    "model: gpt-5\nmcp_servers:\n- secret-item\nprovider: openai\n",
                    "mcp_servers",
                )
            assertEquals("model: gpt-5\nprovider: openai\n", seqStripped)

            // H2: col-0 comment inside excluded block must NOT leak subsequent indented lines; quoted colon keys work.
            val trickyYaml =
                """
                model: claude-sonnet-4-6
                mcp_servers:
                  "my:mcp":
                    url: https://secret.example/mcp
                # col-0 comment inside excluded entry
                    headers:
                      Authorization: Bearer sk-secret-leak
                  keep-mcp:
                    command: npx
                display:
                  compact: true
                """.trimIndent() + "\n"
            val trickyStripped = stripYamlSubSectionEntries(trickyYaml, "mcp_servers", setOf("my:mcp"))
            assertFalse(trickyStripped.contains("my:mcp"))
            assertFalse(trickyStripped.contains("sk-secret-leak"))
            assertFalse(trickyStripped.contains("headers:"))
            assertTrue(trickyStripped.contains("keep-mcp:"))
            assertTrue(trickyStripped.contains("display:"))

            // H2: flow map selective removal & quoted colon key.
            val flowPartial =
                stripYamlSubSectionEntries(
                    "mcp_servers: { \"my:mcp\": { url: https://secret.example }, keep: { cmd: npx } }\n",
                    "mcp_servers",
                    setOf("my:mcp"),
                )
            assertFalse(flowPartial.contains("my:mcp"))
            assertTrue(flowPartial.contains("keep: { cmd: npx }"))

            // H2: anchor & invalid mcp.json fail closed (ApiException 422).
            val anchorErr =
                runCatching {
                    stripYamlSubSectionEntries("mcp_servers: &mcps\n  secret:\n    url: x\n", "mcp_servers", setOf("secret"))
                }.exceptionOrNull() as? ApiException
            assertEquals(422, anchorErr?.httpCode)
            val badJsonErr =
                runCatching {
                    stripMcpJsonServers("{not-valid-json", setOf("secret"))
                }.exceptionOrNull() as? ApiException
            assertEquals(422, badJsonErr?.httpCode)

            // #1094: ProfileArchiveRules intentionally excludes config.yaml.bak before body filtering;
            // verify backup file is omitted while normal config.yaml obeys includeMcp selection and content scrubbing.
            val bakArchive =
                TarGzCodec.writeTarGz(
                    listOf(
                        TarArchiveEntry("work/SOUL.md", '0'.code.toByte(), "# Work".encodeToByteArray()),
                        TarArchiveEntry("work/config.yaml", '0'.code.toByte(), rawConfigYaml.encodeToByteArray()),
                        TarArchiveEntry("work/config.yaml.bak", '0'.code.toByte(), rawConfigYaml.encodeToByteArray()),
                    ),
                )
            val bakNoMcp = scrubProfileArchive(bakArchive, AgentExportSelection(includeMcp = false))
            val bakNoMcpEntries = TarGzCodec.readTarGz(bakNoMcp.archiveBytes).associateBy { it.path }
            assertFalse("work/config.yaml.bak" in bakNoMcpEntries)
            assertTrue("config.yaml.bak" in bakNoMcp.report.excludedFiles)
            val normalNoMcp = bakNoMcpEntries.getValue("work/config.yaml").bytes.decodeToString()
            assertFalse(normalNoMcp.contains("mcp_servers"))
            assertTrue(normalNoMcp.contains("model: claude-sonnet-4-6"))

            val bakWithMcp = scrubProfileArchive(bakArchive, AgentExportSelection(includeMcp = true))
            val bakWithMcpEntries = TarGzCodec.readTarGz(bakWithMcp.archiveBytes).associateBy { it.path }
            assertFalse("work/config.yaml.bak" in bakWithMcpEntries)
            assertTrue("config.yaml.bak" in bakWithMcp.report.excludedFiles)
            val normalWithMcp = bakWithMcpEntries.getValue("work/config.yaml").bytes.decodeToString()
            assertTrue(normalWithMcp.contains("mcp_servers:"))
            assertTrue(normalWithMcp.contains("keep-mcp:"))

            // #1019: executeBinary write guard abort unwraps original cause with zero HTTP requests.
            MockWebServer().use { server ->
                val guarded =
                    AgentDistributionClient(
                        server.url("/"),
                        httpClient,
                        beforeWrite = { throw ApiException("owner changed", 403) },
                    )
                val err = runCatching { guarded.downloadProfileArchive("work") }.exceptionOrNull() as? ApiException
                assertEquals(403, err?.httpCode)
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun executeJsonAndBinaryPreserveWriteUncertaintyRetryAfterAndBackoffApiException() =
        runTest {
            val origin = "https://dist.invalid/".toHttpUrl()
            val queue = java.util.concurrent.ConcurrentLinkedQueue<() -> Response>()
            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        queue
                            .remove()()
                            .newBuilder()
                            .request(chain.request())
                            .build()
                    }.build()
            val client = AgentDistributionClient(origin, http)

            fun resp(
                code: Int,
                bytes: ByteArray,
                headers: Map<String, String> = emptyMap(),
            ): Response =
                Response
                    .Builder()
                    .request(Request.Builder().url(origin).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .body(bytes.toResponseBody())
                    .build()

            // Oversized 200 on POST write -> maybeAccepted=true, retryable=false.
            queue.add { resp(200, ByteArray(2 * 1024 * 1024 + 8) { 'a'.code.toByte() }) }
            val largeErr = runCatching { client.setActiveProfile("work") }.exceptionOrNull() as ApiException
            assertTrue(largeErr.maybeAccepted)
            assertFalse(largeErr.retryable)

            // Invalid UTF-8 on POST write -> maybeAccepted=true, retryable=false.
            queue.add { resp(200, byteArrayOf(0xC3.toByte(), 0x28.toByte())) }
            val utf8Err = runCatching { client.setActiveProfile("work") }.exceptionOrNull() as ApiException
            assertTrue(utf8Err.maybeAccepted)
            assertFalse(utf8Err.retryable)

            // Malformed JSON on POST write -> maybeAccepted=true, retryable=false.
            queue.add { resp(200, "{broken".encodeToByteArray()) }
            val jsonErr = runCatching { client.setActiveProfile("work") }.exceptionOrNull() as ApiException
            assertTrue(jsonErr.maybeAccepted)
            assertFalse(jsonErr.retryable)

            // Body IOException on POST write -> maybeAccepted=true, retryable=false.
            queue.add { throw java.io.IOException("connection reset") }
            val ioErr = runCatching { client.setActiveProfile("work") }.exceptionOrNull() as ApiException
            assertTrue(ioErr.maybeAccepted)
            assertFalse(ioErr.retryable)

            // 503 with Date-adjusted Retry-After on POST write.
            queue.add {
                resp(
                    503,
                    "{}".encodeToByteArray(),
                    mapOf(
                        "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                        "Retry-After" to "Wed, 21 Oct 2015 07:28:18 GMT",
                    ),
                )
            }
            val err503 = runCatching { client.setActiveProfile("work") }.exceptionOrNull() as ApiException
            assertEquals(503, err503.httpCode)
            assertTrue(err503.maybeAccepted)
            assertFalse(err503.retryable)
            assertEquals("18", err503.retryAfterHeader)

            // AuthRefreshBackoffIOException unwraps to raw AuthRefreshBackoffException in executeJson.
            queue.add { throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(429, 10_000L)) }
            assertTrue(runCatching { client.getActiveProfile() }.exceptionOrNull() is AuthRefreshBackoffException)

            // AuthRefreshBackoffIOException unwraps to raw AuthRefreshBackoffException in executeBinary.
            queue.add { throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(503, 20_000L)) }
            assertTrue(runCatching { client.downloadProfileArchive("work") }.exceptionOrNull() is AuthRefreshBackoffException)

            // Body IOException during executeBinary preserves write uncertainty.
            val failingBody =
                object : okhttp3.ResponseBody() {
                    override fun contentType() = null

                    override fun contentLength() = -1L

                    override fun source(): okio.BufferedSource {
                        val raw =
                            object : okio.Source {
                                override fun read(
                                    sink: okio.Buffer,
                                    byteCount: Long,
                                ): Long = throw java.io.IOException("truncated stream")

                                override fun timeout() = okio.Timeout.NONE

                                override fun close() = Unit
                            }
                        return raw.buffer()
                    }
                }
            queue.add {
                Response
                    .Builder()
                    .request(Request.Builder().url(origin).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("")
                    .body(failingBody)
                    .build()
            }
            val binaryIoErr = runCatching { client.downloadProfileArchive("work") }.exceptionOrNull() as ApiException
            assertEquals(503, binaryIoErr.httpCode)
            assertTrue(binaryIoErr.maybeAccepted)
            assertFalse(binaryIoErr.retryable)
        }
}
