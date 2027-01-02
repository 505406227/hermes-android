package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.SharedPreferences
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ParityRouteHandlersTest {
    private class InMemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        }

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values?.toSet() }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) pending[key] = null }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (cleared) data.clear()
                    for ((k, v) in pending) {
                        if (v == null) data.remove(k) else data[k] = v
                    }
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun externalBrowserLaunchPrefersCustomTabsFallsBackToActionViewAndRejectsUnsafeUrls() {
        assertTrue(isAllowedExternalBrowserUrl("https://portal.nousresearch.com/oauth"))
        assertFalse(isAllowedExternalBrowserUrl("http://insecure.example.com/oauth"))
        assertFalse(isAllowedExternalBrowserUrl("https://user:pass@portal.nousresearch.com/oauth"))
        assertFalse(isAllowedExternalBrowserUrl("javascript:alert(1)"))

        var customTabCalled = 0
        var actionViewCalled = 0
        assertTrue(
            launchExternalBrowserUrl(
                rawUrl = "https://portal.nousresearch.com/billing",
                launchCustomTab = { customTabCalled++ },
                launchActionView = { actionViewCalled++ },
            ),
        )
        assertEquals(1, customTabCalled)
        assertEquals(0, actionViewCalled)

        // When Custom Tabs is unavailable, gracefully fall back to ACTION_VIEW.
        assertTrue(
            launchExternalBrowserUrl(
                rawUrl = "https://portal.nousresearch.com/billing",
                launchCustomTab = { throw IllegalStateException("no custom tabs provider") },
                launchActionView = { actionViewCalled++ },
            ),
        )
        assertEquals(1, actionViewCalled)

        // Unsafe URLs never invoke either launcher.
        assertFalse(
            launchExternalBrowserUrl(
                rawUrl = "http://evil.example/phish",
                launchCustomTab = { customTabCalled++ },
                launchActionView = { actionViewCalled++ },
            ),
        )
        assertEquals(1, customTabCalled)
        assertEquals(1, actionViewCalled)
    }

    @Test
    fun pollOpsActionPollsUntilFinishedAndCollectsUpdates() =
        runBlocking {
            val sequence =
                ArrayDeque(
                    listOf(
                        BackgroundActionStatus(
                            name = "doctor",
                            running = true,
                            exitCode = null,
                            pid = 10,
                            actionId = "a1",
                            lines = listOf("[INFO] checking"),
                        ),
                        BackgroundActionStatus(
                            name = "doctor",
                            running = true,
                            exitCode = null,
                            pid = 10,
                            actionId = "a1",
                            lines = listOf("[PASS] network ok"),
                        ),
                        BackgroundActionStatus(
                            name = "doctor",
                            running = false,
                            exitCode = 0,
                            pid = 10,
                            actionId = "a1",
                            lines = listOf("[PASS] network ok", "[WARN] disk low"),
                        ),
                    ),
                )
            val seen = mutableListOf<Boolean>()
            val finalStatus =
                pollOpsActionUntilComplete(
                    pollOnce = { sequence.removeFirst() },
                    maxAttempts = 10,
                    pollIntervalMs = 0L,
                    onUpdate = { seen.add(it.running) },
                )
            assertFalse(finalStatus.running)
            assertEquals(0, finalStatus.exitCode)
            assertEquals(listOf(true, true, false), seen)
            assertTrue(parseDiagnosticFindings(finalStatus.lines).isNotEmpty())
        }

    @Test
    fun logFilteringAndFailedTaskResolutionRouteSessionsJobsAndAiAnalysisAccurately() {
        val entries =
            listOf(
                ParsedLogEntry(0, "12:00:00", LogLevelFilter.INFO, "gateway", null, "started", "INFO gateway started"),
                ParsedLogEntry(1, "12:00:01", LogLevelFilter.ERROR, "cron", "cron-daily-1", "job timeout", "ERROR cron job timeout"),
                ParsedLogEntry(2, "12:00:02", LogLevelFilter.ERROR, "agent", "sess_abc123", "model failure", "ERROR agent model failure"),
            )
        val filtered = filterLogEntriesLocally(entries, LogLevelFilter.ERROR, "agent", "failure")
        assertEquals(1, filtered.size)
        assertEquals("sess_abc123", filtered.single().relatedTaskRef)

        val dirSessions =
            listOf(
                DirectorySession(
                    sessionId = "sess_abc123",
                    aliases = emptySet(),
                    title = "Daily Debug",
                    startedAt = 100L,
                    running = false,
                    lastActiveAt = 200L,
                    messageCount = 3,
                ),
            )
        val openKnown = resolveLogTaskReference("sess_abc123", dirSessions, "default")
        assertTrue(openKnown is LogTaskRefTarget.OpenSession)
        assertEquals("sess_abc123", (openKnown as LogTaskRefTarget.OpenSession).sessionId)

        val openCron = resolveLogTaskReference("cron-daily-1", dirSessions, "default")
        assertEquals(LogTaskRefTarget.OpenRoutinesInbox, openCron)

        val fallbackAi = resolveLogTaskReference("unexpected crash", dirSessions, "default")
        assertTrue(fallbackAi is LogTaskRefTarget.AnalyzeWithAi)
        assertTrue((fallbackAi as LogTaskRefTarget.AnalyzeWithAi).prompt.contains("unexpected crash"))
    }

    @Test
    fun taskTemplatesCanReadEnforcesAuthorizedProfilesAndAllowsGlobalTemplates() {
        val authorized = setOf("default", "research")
        val globalTemplate = TaskTemplate("t1", "通用模板", "hello", profile = null, room = null)
        val allowedTemplate = TaskTemplate("t2", "研究模板", "hello", profile = "research", room = null)
        val revokedTemplate = TaskTemplate("t3", "已撤权模板", "hello", profile = "finance", room = null)

        assertTrue(canReadTaskTemplate(globalTemplate, authorized))
        assertTrue(canReadTaskTemplate(allowedTemplate, authorized))
        assertFalse(canReadTaskTemplate(revokedTemplate, authorized))
        assertFalse(canReadTaskTemplate(allowedTemplate, emptySet()))
    }

    @Test
    fun gatewaySwitchTargetAndActiveResolutionHandleLocalRemoteCloudAndSsh() {
        val local = SavedGatewayConnection("local", "本机", GatewayConnectionKind.LOCAL)
        val remote = SavedGatewayConnection("prod", "生产", GatewayConnectionKind.URL, url = "https://prod.example.com")
        val cloud =
            SavedGatewayConnection(
                "cloud-1",
                "云端",
                GatewayConnectionKind.CLOUD,
                url = "https://agent.agents.nousresearch.com",
            )
        val ssh =
            SavedGatewayConnection(
                "dev-ssh",
                "开发机",
                GatewayConnectionKind.SSH,
                ssh = GatewaySshConfig(host = "10.0.0.8", port = 22),
            )
        val broken = SavedGatewayConnection("bad", "无地址", GatewayConnectionKind.URL, url = null)

        val privateHttp =
            SavedGatewayConnection("lan", "局域网", GatewayConnectionKind.URL, url = "http://192.168.1.5:8642")

        assertTrue(resolveGatewaySwitchTarget(local) is GatewaySwitchPlan.SwitchLocalPhone)
        val remotePlan = resolveGatewaySwitchTarget(remote) as GatewaySwitchPlan.SwitchRemoteServer
        assertEquals("https://prod.example.com", remotePlan.server.display)
        assertTrue(resolveGatewaySwitchTarget(cloud) is GatewaySwitchPlan.SwitchRemoteServer)
        assertTrue(resolveGatewaySwitchTarget(ssh) is GatewaySwitchPlan.SwitchViaSshTunnel)
        assertTrue(resolveGatewaySwitchTarget(broken) is GatewaySwitchPlan.FallbackToPicker)
        // Unconfirmed private HTTP never switches silently; confirmed private HTTP resolves cleanly.
        assertTrue(resolveGatewaySwitchTarget(privateHttp, allowConfirmedPrivateHttp = false) is GatewaySwitchPlan.FallbackToPicker)
        assertTrue(resolveGatewaySwitchTarget(privateHttp, allowConfirmedPrivateHttp = true) is GatewaySwitchPlan.SwitchRemoteServer)

        val all = listOf(local, remote, cloud, ssh)
        assertEquals("local", resolveActiveGatewayConnectionId(all, "https://prod.example.com/".toHttpUrl(), isLocalPhone = true))
        assertEquals("prod", resolveActiveGatewayConnectionId(all, "https://prod.example.com/".toHttpUrl(), isLocalPhone = false))
        assertNull(resolveActiveGatewayConnectionId(all, "https://other.example.com/".toHttpUrl(), isLocalPhone = false))
    }

    @Test
    fun themePackImporterDecodesComposeJsonZipVsCodeJsonAndVsixSafely() {
        val samplePack =
            HermesThemePackSpec(
                name = "森林定制",
                themePack = HermesThemePack.Forest,
                themeMode = HermesThemeMode.Dark,
                source = "imported",
            )
        val manifestBytes = samplePack.toManifestJson().toString().encodeToByteArray()
        val fromJson = importThemePackFromBytes("forest.json", manifestBytes)
        assertEquals(1, fromJson.size)
        assertEquals(samplePack, fromJson.single().pack)

        val zipBytes = writeThemePack(samplePack, picture = null)
        val fromZip = importThemePackFromBytes("forest.hermestheme", zipBytes)
        assertEquals(1, fromZip.size)
        assertEquals("森林定制", fromZip.single().pack.name)

        val rawVsCodeJson =
            """
            {
              "name": "Nordic Slate",
              "type": "dark",
              "colors": {
                "editor.background": "#1E222A",
                "editor.foreground": "#E5E9F0",
                "button.background": "#88C0D0"
              }
            }
            """.trimIndent().encodeToByteArray()
        val fromVsCodeJson = importThemePackFromBytes("nordic.json", rawVsCodeJson)
        assertEquals(1, fromVsCodeJson.size)
        assertEquals("Nordic Slate", fromVsCodeJson.single().pack.name)
        assertEquals("vscode-json", fromVsCodeJson.single().pack.source)

        val vsixBytes =
            ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zip ->
                    zip.putNextEntry(ZipEntry("extension/package.json"))
                    zip.write(
                        """
                        {
                          "publisher": "acme",
                          "name": "acme-theme",
                          "displayName": "Acme Theme",
                          "contributes": {
                            "themes": [
                              {"label": "Acme Dark", "uiTheme": "vs-dark", "path": "./themes/dark.json"}
                            ]
                          }
                        }
                        """.trimIndent().encodeToByteArray(),
                    )
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("extension/themes/dark.json"))
                    zip.write(rawVsCodeJson)
                    zip.closeEntry()
                }
                baos.toByteArray()
            }
        val fromVsix = importThemePackFromBytes("acme-theme.vsix", vsixBytes)
        assertEquals(1, fromVsix.size)
        assertTrue(
            fromVsix
                .single()
                .pack.displayName
                .contains("Acme"),
        )
    }

    @Test
    fun artifactOpenActionRoutesTextFilesBinaryFilesAndSafeUrlsProperly() {
        val version = ArtifactVersion(1, "hash-1", 1_000L, sourceKind = ArtifactSourceKind.TOOL_OUTPUT)
        val mdArtifact =
            TrackedArtifact(
                scope = ArtifactSession("account", "https://gw.example", "default", "s1"),
                slug = "report",
                title = "report.md",
                kind = ArtifactFilterKind.FILE,
                path = "reports/report.md",
                versions = listOf(version),
            )
        val imgArtifact = mdArtifact.copy(slug = "chart", title = "chart.png", kind = ArtifactFilterKind.IMAGE, path = "reports/chart.png")
        val linkArtifact =
            mdArtifact.copy(
                slug = "doc",
                title = "Docs",
                kind = ArtifactFilterKind.LINK,
                path = null,
                url = "https://docs.example/a",
            )
        val unsafeLink = linkArtifact.copy(url = "http://insecure.example/a")

        assertEquals(ArtifactOpenAction.OpenTextFile("reports/report.md"), resolveArtifactOpenAction(mdArtifact))
        assertEquals(ArtifactOpenAction.OpenDirectory("reports"), resolveArtifactOpenAction(imgArtifact))
        assertEquals(ArtifactOpenAction.OpenExternalUrl("https://docs.example/a"), resolveArtifactOpenAction(linkArtifact))
        assertTrue(resolveArtifactOpenAction(unsafeLink) is ArtifactOpenAction.Unavailable)
    }

    @Test
    fun liveMetricsAndVoicePrefsAndCommandCenterMultiServerAggregationWorkEndToEnd() =
        runBlocking {
            val enhanced =
                EnhancedAnalyticsSnapshot(
                    periodDays = 30,
                    inputTokens = 12_000L,
                    outputTokens = 4_000L,
                    cacheReadTokens = 3_000L,
                    cacheHitRate = 0.25,
                    estimatedCostUsd = 0.42,
                    actualCostUsd = null,
                    avgTokensPerSecond = 48.5,
                    models =
                        listOf(
                            EnhancedModelUsage(
                                model = "claude-sonnet-4",
                                provider = "anthropic",
                                inputTokens = 12_000L,
                                outputTokens = 4_000L,
                                cacheReadTokens = 3_000L,
                                reasoningTokens = null,
                                cacheHitRate = 0.25,
                                estimatedCostUsd = 0.42,
                                actualCostUsd = null,
                                apiCalls = 9,
                                toolCalls = 4,
                                sessions = 2,
                                avgTokensPerSession = 8_000.0,
                                lastUsedAtEpochSeconds = 1_700_000_000.0,
                                contextWindow = 200_000,
                                supportsReasoning = true,
                                supportsVision = true,
                                supportsTools = true,
                                avgTokensPerSecond = 48.5,
                            ),
                        ),
                )
            val metrics = deriveSessionLiveMetrics(activeProfile = "default", enhanced = enhanced)
            assertEquals("claude-sonnet-4", metrics.model)
            assertEquals("default", metrics.activeProfile)
            assertEquals(12_000L, metrics.inputTokens)
            assertEquals(0.42, metrics.estimatedCostUsd ?: 0.0, 0.0001)
            assertNull(metrics.actualCostUsd)

            val prefs = InMemoryPrefs()
            val voiceStore = LiveVoicePrefsStore(prefs, profile = "default")
            voiceStore.save(
                mode = LiveVoiceChatMode.GEMINI_LIVE,
                sttProvider = "whisper",
                ttsProvider = "elevenlabs",
                geminiModel = "gemini-2.5-flash-live",
                elevenLabsVoiceId = "eleven_voice_123",
                geminiVoice = "Aoede",
            )
            val loadedVoice = voiceStore.load()
            assertEquals(LiveVoiceChatMode.GEMINI_LIVE, loadedVoice.mode)
            assertEquals("gemini-2.5-flash-live", loadedVoice.geminiModel)
            assertEquals("Aoede", loadedVoice.geminiVoice)
            assertEquals("eleven_voice_123", loadedVoice.elevenLabsVoiceId)
            val patch =
                buildVoiceConfigPatch(
                    mode = LiveVoiceChatMode.GEMINI_LIVE,
                    sttProvider = "whisper",
                    ttsProvider = "elevenlabs",
                    geminiModel = "gemini-2.5-flash-live",
                    elevenLabsVoiceId = "eleven_voice_123",
                )
            assertEquals("gemini-live", patch.getJSONObject("voice").getString("voice_chat_mode"))
            assertEquals("eleven_voice_123", patch.getJSONObject("tts").getJSONObject("elevenlabs").getString("voice_id"))

            val unknownRun =
                requireNotNull(
                    parseRoutinesInboxItem("default", JSONObject().put("session_id", "unknown").put("unread", true)),
                )
            assertTrue(unknownRun.running)
            assertFalse(unknownRun.unread)
            val loader =
                CommandCenterGatewayLoader(
                    rpc = { serverId, profile, method, _ ->
                        when (method) {
                            "inbox.list" ->
                                JSONObject().put(
                                    "items",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("session_id", "sched-$serverId")
                                            .put("profile", profile)
                                            .put("running", false)
                                            .put("job_id", "j1")
                                            .put("job_name", "日报 $serverId")
                                            .put("delivered_at", 1_700_000_000L)
                                            .put("preview", "一切正常")
                                            .put("unread", true),
                                    ),
                                )
                            "subagent.roster" ->
                                JSONObject().put(
                                    "subagents",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("subagent_id", "sub-$serverId")
                                            .put("session_id", "s-$serverId")
                                            .put("goal", "分析日志")
                                            .put("status", "running"),
                                    ),
                                )
                            "approval.pending" ->
                                JSONObject().put(
                                    "approvals",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("request_id", "apr-$serverId")
                                            .put("session_id", "s-$serverId")
                                            .put("summary", "允许执行脚本"),
                                    ),
                                )
                            else -> JSONObject().put("processes", JSONArray())
                        }
                    },
                )
            val readStore = CommandCenterReadStateStore(InMemoryPrefs())
            val targets =
                listOf(
                    CommandCenterServerTarget("srv-a", "主机 A", setOf("default")),
                    CommandCenterServerTarget("srv-b", "主机 B", setOf("default")),
                )
            val initial = loadAndAggregateCommandCenter(loader, targets)
            assertEquals(2, initial.servers.size)
            assertEquals(2, initial.counts.pendingApprovals)
            assertEquals(2, initial.counts.activeSubagents)
            assertEquals(2, initial.counts.unreadScheduled)

            val scheduledItem = initial.items.first { it.category == CommandCenterCategory.SCHEDULED_RESULT }
            assertNotNull(scheduledItem)
            assertTrue(scheduledItem.unread)
            val (markedRead, markedUnread) = readStore.setRead(scheduledItem.id, read = true)
            val afterMarkRead =
                loadAndAggregateCommandCenter(
                    loader = loader,
                    targets = targets,
                    markedReadIds = markedRead,
                    markedUnreadIds = markedUnread,
                )
            assertEquals(1, afterMarkRead.counts.unreadScheduled)
            assertFalse(afterMarkRead.items.first { it.id == scheduledItem.id }.unread)
        }

    @Test
    fun commandCenterRpcRoutingInboxReadSyncPeerIsolationChainedReplyAndSafeLauncherWork() =
        runBlocking {
            // 1. CommandCenter loader RPC dispatch routes inbox.list & empty-param subagent.roster to callProfile.
            val profileCalls = mutableListOf<Pair<String, String>>()
            val parityCalls = mutableListOf<String>()
            dispatchCommandCenterLoaderRpc(
                profile = "default",
                method = "inbox.list",
                params = JSONObject().put("limit", 50),
                callProfile = { _, m, p ->
                    profileCalls.add(m to p.toString())
                    JSONObject()
                },
                callParityTool = { _, m, _ ->
                    parityCalls.add(m)
                    JSONObject()
                },
            )
            dispatchCommandCenterLoaderRpc(
                profile = "default",
                method = "subagent.roster",
                params = JSONObject().put("profile", "default"),
                callProfile = { _, m, p ->
                    profileCalls.add(m to p.toString())
                    JSONObject()
                },
                callParityTool = { _, m, _ ->
                    parityCalls.add(m)
                    JSONObject()
                },
            )
            dispatchCommandCenterLoaderRpc(
                profile = "default",
                method = "approval.pending",
                params = JSONObject().put("profile", "default"),
                callProfile = { _, _, _ -> JSONObject() },
                callParityTool = { _, m, _ ->
                    parityCalls.add(m)
                    JSONObject()
                },
            )
            assertEquals(listOf("inbox.list" to """{"limit":50}""", "subagent.roster" to "{}"), profileCalls)
            assertEquals(listOf("approval.pending"), parityCalls)

            // 2. Scheduled inbox read & undo-unread call real inbox.read (never invented inbox.mark_read).
            val readEvents = mutableListOf<String>()
            syncCommandCenterScheduledRead(
                isPrimaryServer = true,
                read = true,
                hasLocalRoutine = true,
                markLocalRoutineRead = { readEvents.add("local-mark-read") },
                callPrimaryInboxRead = { readEvents.add("primary-inbox-read:$it") },
                callPeerInboxRead = { readEvents.add("peer-inbox-read:$it") },
            )
            syncCommandCenterScheduledRead(
                isPrimaryServer = true,
                read = false,
                hasLocalRoutine = true,
                markLocalRoutineRead = { readEvents.add("local-mark-read") },
                callPrimaryInboxRead = { readEvents.add("primary-inbox-read:$it") },
                callPeerInboxRead = { readEvents.add("peer-inbox-read:$it") },
            )
            syncCommandCenterScheduledRead(
                isPrimaryServer = false,
                read = true,
                hasLocalRoutine = false,
                markLocalRoutineRead = { readEvents.add("local-mark-read") },
                callPrimaryInboxRead = { readEvents.add("primary-inbox-read:$it") },
                callPeerInboxRead = { readEvents.add("peer-inbox-read:$it") },
            )
            assertEquals(listOf("local-mark-read", "primary-inbox-read:false", "peer-inbox-read:true"), readEvents)

            // 3. Peer-server Command Center actions NEVER open/stop against the primary server.
            val peerItem =
                CommandCenterItem(
                    id = "peer-run-1",
                    dedupKey = "peer-run-1",
                    source =
                        CommandCenterSource(
                            serverId = "https://peer.example.com",
                            serverLabel = "Peer Node",
                            profile = "ops",
                            agentLabel = "Ops",
                            sessionId = "peer-sid-1",
                        ),
                    category = CommandCenterCategory.ACTIVE_RUN,
                    stage = CommandCenterStage.STREAMING,
                    title = "Peer Task",
                )
            val peerJump =
                resolveCommandCenterActionTarget(
                    CommandCenterAction.JumpToSource(peerItem),
                    primaryServerId = "https://primary.example.com",
                    activeProfile = "default",
                )
            assertTrue(peerJump is CommandCenterActionRoute.SwitchPeerServer)
            assertEquals("https://peer.example.com", (peerJump as CommandCenterActionRoute.SwitchPeerServer).serverOriginKey)

            val peerStopActive =
                resolveCommandCenterActionTarget(
                    CommandCenterAction.StopTask(peerItem),
                    primaryServerId = "https://primary.example.com",
                    activeProfile = "default",
                )
            assertTrue(peerStopActive is CommandCenterActionRoute.SwitchPeerBeforeStop)

            val peerSubItem =
                peerItem.copy(
                    source = peerItem.source.copy(subagentId = "sub-99"),
                    category = CommandCenterCategory.SUBAGENT,
                )
            val peerStopSub =
                resolveCommandCenterActionTarget(
                    CommandCenterAction.StopTask(peerSubItem),
                    primaryServerId = "https://primary.example.com",
                    activeProfile = "default",
                )
            assertTrue(peerStopSub is CommandCenterActionRoute.StopPeerSubagent)
            assertEquals("sub-99", (peerStopSub as CommandCenterActionRoute.StopPeerSubagent).subagentId)

            // 4. Chained voice event collector accumulates message.delta and resolves message.complete cleanly.
            val ch = Channel<JSONObject>(16)
            ch.trySend(
                JSONObject()
                    .put("type", "message.delta")
                    .put("session_id", "other-session")
                    .put("payload", JSONObject().put("text", "wrong")),
            )
            ch.trySend(
                JSONObject()
                    .put("type", "message.delta")
                    .put("session_id", "voice-sid-1")
                    .put("admission_id", "adm-1")
                    .put("payload", JSONObject().put("text", "你好，")),
            )
            ch.trySend(
                JSONObject()
                    .put("type", "message.delta")
                    .put("session_id", "voice-sid-1")
                    .put("admission_id", "adm-1")
                    .put("payload", JSONObject().put("text", "世界")),
            )
            ch.trySend(
                JSONObject()
                    .put("type", "message.complete")
                    .put("session_id", "voice-sid-1")
                    .put("admission_id", "adm-1")
                    .put("payload", JSONObject().put("status", "completed").put("text", "")),
            )
            val voiceReply = collectChainedVoiceReplyFromEvents(ch, targetSessionId = "voice-sid-1", targetAdmissionId = "adm-1")
            assertEquals("你好，世界", voiceReply)

            // 5. Safe launcher catches ActivityNotFoundException / SecurityException cleanly.
            var handled = false
            assertFalse(
                safeLaunchActivityContract(
                    onLaunch = { throw ActivityNotFoundException("no file picker") },
                    onUnavailable = { handled = true },
                ),
            )
            assertTrue(handled)
        }

    @Test
    fun gatewayOAuthStatusGuardAndSshTunnelNoticePropagationWork() {
        // 1. ConnectionStateGuard rejects stale OAuth/SSH responses, deleted IDs, and delete+re-add ABA races.
        val guard = ConnectionStateGuard()
        val epoch1 = guard.nextRegistryEpoch()
        val epoch2 = guard.nextRegistryEpoch()
        assertFalse(guard.isRegistryCurrent(epoch1))
        assertTrue(guard.isRegistryCurrent(epoch2))

        val oauthV1 = guard.nextOAuthVersion("gw-1")
        val sshV1 = guard.nextSshVersion("gw-1")
        val oauthV2 = guard.nextOAuthVersion("gw-1")
        assertFalse(guard.isAliveAndOAuthCurrent("gw-1", oauthV1, setOf("gw-1")))
        assertTrue(guard.isAliveAndOAuthCurrent("gw-1", oauthV2, setOf("gw-1")))
        // Updating OAuth version does not invalidate SSH version.
        assertTrue(guard.isAliveAndSshCurrent("gw-1", sshV1, setOf("gw-1")))
        // Deleted connection ID is rejected even with latest version.
        assertFalse(guard.isAliveAndOAuthCurrent("gw-1", oauthV2, emptySet()))
        // Retain + re-add produces a strictly newer monotonic version that never collides with old oauthV2.
        guard.retainOnly(emptySet())
        assertFalse(guard.isAliveAndOAuthCurrent("gw-1", oauthV2, setOf("gw-1")))
        val oauthV3 = guard.nextOAuthVersion("gw-1")
        assertTrue(oauthV3 > oauthV2)
        assertTrue(guard.isAliveAndOAuthCurrent("gw-1", oauthV3, setOf("gw-1")))

        // 2. OAuth auto-refresh selection, callback visibility, completion notice, and expiry formatting.
        val local = SavedGatewayConnection("local", "本机", GatewayConnectionKind.LOCAL)
        val tokenRemote =
            SavedGatewayConnection(
                "gw-token",
                "令牌网关",
                GatewayConnectionKind.URL,
                url = "https://tok.example.com",
                hasToken = true,
                authMode = "token",
            )
        val oauthRemote =
            SavedGatewayConnection(
                "gw-oauth",
                "OAuth 网关",
                GatewayConnectionKind.URL,
                url = "https://oauth.example.com",
                authMode = "oauth",
            )
        val implicitRemote =
            SavedGatewayConnection(
                "gw-implicit",
                "未标认证网关",
                GatewayConnectionKind.URL,
                url = "https://imp.example.com",
            )
        val sshConn =
            SavedGatewayConnection(
                "gw-ssh",
                "开发机",
                GatewayConnectionKind.SSH,
                ssh = GatewaySshConfig(host = "dev.internal", port = 22),
            )
        assertFalse(shouldAutoRefreshOAuthStatus(local, emptySet(), emptyMap()))
        assertFalse(shouldAutoRefreshOAuthStatus(tokenRemote, emptySet(), emptyMap()))
        assertTrue(shouldAutoRefreshOAuthStatus(tokenRemote, setOf("gw-token"), emptyMap()))
        assertTrue(shouldAutoRefreshOAuthStatus(oauthRemote, emptySet(), emptyMap()))
        assertFalse(
            shouldAutoRefreshOAuthStatus(
                oauthRemote,
                emptySet(),
                mapOf("gw-oauth" to GatewayOAuthState(connected = false, surfaceUnsupported = true)),
            ),
        )
        assertTrue(shouldAutoRefreshOAuthStatus(implicitRemote, emptySet(), emptyMap()))
        assertFalse(shouldAutoRefreshOAuthStatus(sshConn, emptySet(), emptyMap()))

        val liveSignedIn =
            GatewayOAuthState(
                connected = true,
                provider = "nous",
                accountLabel = "usr_42",
                expiresAt = "1798000000",
                expiresAtEpochSeconds = 1_798_000_000L,
                pending = false,
            )
        val registryOAuth = GatewayOAuthState(connected = false, provider = "nous")
        assertEquals(
            liveSignedIn,
            effectiveOAuthState(oauthRemote.copy(oauth = registryOAuth), mapOf("gw-oauth" to liveSignedIn)),
        )
        assertTrue(shouldShowOAuthCallbackInput("gw-oauth", GatewayOAuthState(connected = false, pending = true), emptySet()))
        assertTrue(shouldShowOAuthCallbackInput("gw-oauth", GatewayOAuthState(connected = false), setOf("gw-oauth")))
        assertFalse(
            shouldShowOAuthCallbackInput(
                "gw-oauth",
                GatewayOAuthState(connected = false, pending = true),
                setOf("gw-oauth"),
                dismissedOAuthInputIds = setOf("gw-oauth"),
            ),
        )
        assertFalse(shouldShowOAuthCallbackInput("gw-oauth", liveSignedIn, emptySet()))
        assertTrue(shouldClearPendingOAuth(liveSignedIn))
        assertFalse(shouldClearPendingOAuth(liveSignedIn.copy(pending = true)))
        assertFalse(shouldClearPendingOAuth(GatewayOAuthState(connected = false, pending = true)))
        assertEquals("OAuth 授权已完成", resolveOAuthCompletionNotice(liveSignedIn))
        assertTrue(resolveOAuthCompletionNotice(liveSignedIn.copy(pending = true)).contains("等待确认"))
        assertTrue(resolveOAuthCompletionNotice(GatewayOAuthState(connected = false)).contains("仍未完成授权"))
        assertEquals("2026-12-23 04:26", formatOAuthExpiryDisplay(liveSignedIn, ZoneOffset.UTC))
        assertEquals(
            "2026-12-22T14:00:00Z",
            formatOAuthExpiryDisplay(GatewayOAuthState(connected = true, expiresAt = "2026-12-22T14:00:00Z"), ZoneOffset.UTC),
        )

        // 3. Honest SwitchViaSshTunnel notice and error propagation (never claims chat switched).
        val readyWithPort =
            GatewaySshTunnelStatus(
                connectionId = "gw-ssh",
                connected = true,
                host = "dev.internal",
                localPort = 54321,
                remotePort = 8642,
            )
        val switchOk = resolveSshTunnelSwitchOutcome("开发机", readyWithPort)
        assertTrue(switchOk.isSuccess)
        val notice = switchOk.getOrThrow().notice
        assertTrue(notice.contains("开发机"))
        assertTrue(notice.contains("dev.internal"))
        assertTrue(notice.contains("Gateway 主机"))
        assertTrue(notice.contains("宿主机本地端口 54321"))
        assertTrue(notice.contains("当前对话仍连接原服务器"))
        assertFalse(notice.contains("已切换到"))

        val readyNoPort = GatewaySshTunnelStatus(connectionId = "gw-ssh", connected = true)
        val noticeNoPort = resolveSshTunnelSwitchOutcome("开发机", readyNoPort).getOrThrow().notice
        assertTrue(noticeNoPort.contains("Gateway 主机"))
        assertTrue(noticeNoPort.contains("当前对话仍连接原服务器"))
        assertFalse(noticeNoPort.contains("宿主机本地端口"))

        val downErr =
            resolveSshTunnelSwitchOutcome(
                "开发机",
                GatewaySshTunnelStatus(connectionId = "gw-ssh", connected = false),
            ).exceptionOrNull()
        assertTrue(downErr is IllegalStateException)
        assertTrue(downErr?.message.orEmpty().contains("未能建立连接"))

        val unsupportedErr =
            resolveSshTunnelSwitchOutcome(
                "开发机",
                GatewaySshTunnelStatus(connectionId = "gw-ssh", connected = false, surfaceUnsupported = true),
            ).exceptionOrNull()
        assertTrue(unsupportedErr is GatewaySurfaceUnsupportedException)

        val (downStatusToApply, downAttemptOutcome) =
            resolveSshTunnelConnectAttempt(
                "gw-ssh",
                "开发机",
                Result.success(GatewaySshTunnelStatus(connectionId = "gw-ssh", connected = false)),
            )
        assertEquals(GatewaySshTunnelStatus(connectionId = "gw-ssh", connected = false), downStatusToApply)
        assertTrue(downAttemptOutcome.exceptionOrNull() is IllegalStateException)

        val (unsupportedStatusToApply, unsupportedAttemptOutcome) =
            resolveSshTunnelConnectAttempt(
                "gw-ssh",
                "开发机",
                Result.failure(GatewaySurfaceUnsupportedException()),
            )
        assertTrue(unsupportedStatusToApply?.surfaceUnsupported == true)
        assertFalse(unsupportedStatusToApply?.connected == true)
        assertTrue(unsupportedAttemptOutcome.exceptionOrNull() is GatewaySurfaceUnsupportedException)

        val (transientStatusToApply, transientAttemptOutcome) =
            resolveSshTunnelConnectAttempt(
                "gw-ssh",
                "开发机",
                Result.failure(ApiException("timeout", retryable = true)),
            )
        assertNull(transientStatusToApply)
        assertTrue(transientAttemptOutcome.exceptionOrNull() is ApiException)

        // 4. SSH tunnel disconnect updates preserve truth on both disconnected=true and disconnected=false.
        val (afterDisconnect, disconnectNotice) = resolveSshTunnelDisconnectUpdate("gw-ssh", disconnected = true, previous = readyWithPort)
        assertNotNull(afterDisconnect)
        assertFalse(afterDisconnect?.connected == true)
        assertNull(afterDisconnect?.localPort)
        assertEquals("dev.internal", afterDisconnect?.host)
        assertEquals(8642, afterDisconnect?.remotePort)
        assertTrue(disconnectNotice.contains("已断开"))

        val (afterNotDisconnected, notDisconnectedNotice) =
            resolveSshTunnelDisconnectUpdate("gw-ssh", disconnected = false, previous = readyWithPort)
        assertEquals(readyWithPort, afterNotDisconnected)
        assertTrue(notDisconnectedNotice.contains("未报告"))

        val (afterNotDisconnectedNoPrev, _) =
            resolveSshTunnelDisconnectUpdate("gw-ssh", disconnected = false, previous = null)
        assertNull(afterNotDisconnectedNoPrev)
    }
}
