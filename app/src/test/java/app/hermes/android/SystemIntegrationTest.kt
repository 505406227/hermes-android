package app.hermes.android

import android.service.quicksettings.Tile
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class SystemIntegrationTest {
    @Test
    fun dynamicShortcutsPlannerRespectsCapAccountIsolationAndDeduplication() {
        val signedOut = buildDynamicShortcutSpecs(accountIdentityHash = null, topBots = listOf(LauncherShortcutBot("rose", "Rose")))
        assertEquals(listOf(SHORTCUT_ID_NEW_CHAT, SHORTCUT_ID_VOICE_INPUT), signedOut.map { it.id })

        val signedIn =
            buildDynamicShortcutSpecs(
                accountIdentityHash = "acct-hash-1",
                topBots =
                    listOf(
                        LauncherShortcutBot("rose", "Rose"),
                        LauncherShortcutBot("rose", "Rose Duplicate"),
                        LauncherShortcutBot("all", "Invalid Reserved"),
                        LauncherShortcutBot("coder", "代码助手"),
                        LauncherShortcutBot("writer", "写作助手"),
                    ),
                maxShortcuts = 4,
            )
        assertEquals(4, signedIn.size)
        assertEquals(
            listOf(SHORTCUT_ID_NEW_CHAT, SHORTCUT_ID_VOICE_INPUT, "hermes_bot_rose", "hermes_bot_coder"),
            signedIn.map { it.id },
        )
        assertEquals("acct-hash-1", signedIn[2].accountHash)
    }

    @Test
    fun quickTilePresentationReflectsSignedOutIdleAndActiveRuns() {
        val signedOut = resolveQuickTilePresentation(QuickTileActionMode.LIVE_VOICE, signedIn = false, activeRunCount = 3)
        assertEquals(Tile.STATE_INACTIVE, signedOut.tileState)
        assertEquals("Hermes", signedOut.label)

        val idle = resolveQuickTilePresentation(QuickTileActionMode.LIVE_VOICE, signedIn = true, activeRunCount = 0)
        assertEquals(Tile.STATE_ACTIVE, idle.tileState)
        assertEquals("开始实时语音", idle.subtitle)

        val busy = resolveQuickTilePresentation(QuickTileActionMode.NEW_CHAT, signedIn = true, activeRunCount = 2)
        assertEquals(Tile.STATE_ACTIVE, busy.tileState)
        assertEquals("2 个任务运行中", busy.subtitle)
    }

    @Test
    fun processTextPromptSanitizesControlCharsAndBuildsPresets() {
        val cleaned = sanitizeCapturedExternalText("  Hello\u0000\u0007\nWorld\t!  ")
        assertEquals("Hello\nWorld\t!", cleaned)

        val summaryPrompt = buildHandoffPrompt(ProcessTextPreset.SUMMARIZE, "正文内容")
        assertTrue(summaryPrompt.startsWith("请提炼以下内容的核心要点"))
        assertTrue(summaryPrompt.endsWith("正文内容"))

        val customPrompt = buildHandoffPrompt(ProcessTextPreset.EXPLAIN, "代码片段", "转成 Kotlin")
        assertEquals("转成 Kotlin\n\n代码片段", customPrompt)

        // Fail-closed account hash verification on exported handoff intent
        assertNull(
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = "process_text",
                profileRaw = "rose",
                promptRaw = "hello",
                accountHashRaw = null,
                expectedAccountHash = "acct-hash-1",
            ),
        )
        assertNull(
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = "process_text",
                profileRaw = "rose",
                promptRaw = "hello",
                accountHashRaw = "wrong-hash",
                expectedAccountHash = "acct-hash-1",
            ),
        )
        assertNull(
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = "process_text",
                profileRaw = "rose",
                promptRaw = "hello",
                accountHashRaw = "acct-hash-1",
                expectedAccountHash = null,
            ),
        )
        val valid =
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = "process_text",
                profileRaw = "rose",
                promptRaw = "hello",
                accountHashRaw = "acct-hash-1",
                expectedAccountHash = "acct-hash-1",
            )
        assertNotNull(valid)
        assertEquals("rose", valid!!.profile)

        // Canonical 64-char SHA-256 digest matches phoneTextDigest and rejects truncated 24-char prefix
        val fullHash = externalHandoffAccountHash("user-42@https://hermes.example.com")
        assertEquals(64, fullHash.length)
        assertEquals(phoneTextDigest("user-42@https://hermes.example.com"), fullHash)
        assertNotNull(
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = "assist",
                profileRaw = "rose",
                promptRaw = "帮我查日程",
                accountHashRaw = fullHash,
                expectedAccountHash = fullHash,
            ),
        )
        assertNull(
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = "assist",
                profileRaw = "rose",
                promptRaw = "帮我查日程",
                accountHashRaw = fullHash,
                expectedAccountHash = fullHash.take(24),
            ),
        )
    }

    @Test
    fun hermesDeepLinksParseAllFiveOfficialRoutesAndEnforceSecurity() {
        // 1. hermes://launch
        val launch = parseHermesDeepLink("hermes://launch?mode=voice&profile=rose&session=sess-1&prompt=hello")
        assertTrue(launch is HermesDeepLink.Launch)
        launch as HermesDeepLink.Launch
        assertEquals(HermesLaunchTargetMode.VOICE, launch.mode)
        assertEquals("rose", launch.profile)
        assertEquals("sess-1", launch.sessionId)
        assertEquals("hello", launch.prompt)
        assertFalse(launch.requiresUserConfirmation)

        // 2. hermes://plugin/install (MUST require user confirmation)
        val plugin = parseHermesDeepLink("hermes://plugin/install?name=home-assistant&source=hub&repo=NousResearch/hermes-official-plugins")
        assertTrue(plugin is HermesDeepLink.PluginInstall)
        plugin as HermesDeepLink.PluginInstall
        assertEquals("home-assistant", plugin.name)
        assertEquals("hub", plugin.source)
        assertEquals("NousResearch/hermes-official-plugins", plugin.repo)
        assertTrue(plugin.requiresUserConfirmation)

        // 3. hermes://skill/install (MUST require user confirmation)
        val skill = parseHermesDeepLink("hermes://skill/install?name=git-review&profile=coder")
        assertTrue(skill is HermesDeepLink.SkillInstall)
        skill as HermesDeepLink.SkillInstall
        assertEquals("git-review", skill.name)
        assertEquals("coder", skill.profile)
        assertTrue(skill.requiresUserConfirmation)

        // 4. hermes://blueprint/<name> (MUST require user confirmation)
        val bp = parseHermesDeepLink("hermes://blueprint/daily-briefing?profile=rose")
        assertTrue(bp is HermesDeepLink.BlueprintInstantiate)
        bp as HermesDeepLink.BlueprintInstantiate
        assertEquals("daily-briefing", bp.blueprintName)
        assertEquals("rose", bp.profile)
        assertTrue(bp.requiresUserConfirmation)

        // 5. hermes://connections/done (redacts state nonce in toString)
        val conn = parseHermesDeepLink("hermes://connections/done?provider=github&connection_id=c-1&status=ok&state=secret_nonce_12345")
        assertTrue(conn is HermesDeepLink.ConnectionsDone)
        conn as HermesDeepLink.ConnectionsDone
        assertEquals("github", conn.provider)
        assertEquals("c-1", conn.connectionId)
        assertEquals("ok", conn.status)
        assertFalse(conn.toString().contains("secret_nonce_12345"))

        // Non-hermes scheme returns null; traversal/userinfo/unknown returns Unsupported
        assertNull(parseHermesDeepLink("https://example.com/launch"))
        assertTrue(parseHermesDeepLink("hermes://plugin/install/../../etc") is HermesDeepLink.Unsupported)
        assertTrue(parseHermesDeepLink("hermes://user:pass@launch") is HermesDeepLink.Unsupported)
        assertTrue(parseHermesDeepLink("hermes://unknown-route") is HermesDeepLink.Unsupported)
    }

    @Test
    fun notificationQuickReplyEnforcesAccountBotScopeProcessDeathPersistenceAndToctou() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val issuerStore = QuickReplyNonceStore(prefs = prefs)
            val nonce = issuerStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            // Recreate store from SharedPreferences to simulate Android process death
            val nonceStore = QuickReplyNonceStore(prefs = prefs)
            val target =
                QuickReplyTarget(
                    accountKeyHash = "acct-A",
                    origin = "https://srv.example.com/",
                    profile = "rose",
                    sessionId = "sess-1",
                    nonce = nonce,
                    notificationTag = "tag-1",
                    notificationId = 100,
                )
            val sent = mutableListOf<Triple<String, String, String>>()
            val sender = QuickReplySender { p, s, t -> sent.add(Triple(p, s, t)) }

            // 1. Account mismatch rejected without consuming nonce
            val wrongAcct =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "收到",
                    nonceStore = nonceStore,
                    activeScopeProvider = {
                        QuickReplyActiveScope("acct-B", "https://srv.example.com/", true, setOf("rose"))
                    },
                    sender = sender,
                )
            assertTrue(wrongAcct is QuickReplyOutcome.Rejected)
            assertTrue(sent.isEmpty())

            // 2. Revoked/unauthorized bot rejected
            val revokedBot =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "收到",
                    nonceStore = nonceStore,
                    activeScopeProvider = {
                        QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("other"))
                    },
                    sender = sender,
                )
            assertTrue(revokedBot is QuickReplyOutcome.Rejected)
            assertTrue(sent.isEmpty())

            // 3. Matching active account & authorized bot succeeds across process death
            val ok =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "好的，马上处理",
                    nonceStore = nonceStore,
                    activeScopeProvider = {
                        QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                    },
                    sender = sender,
                )
            assertTrue(ok is QuickReplyOutcome.Sent)
            assertEquals(listOf(Triple("rose", "sess-1", "好的，马上处理")), sent)

            // 4. Replay of the same notification nonce is rejected even after reload!
            val replay =
                processNotificationQuickReply(
                    target = target,
                    rawReplyText = "重复发送",
                    nonceStore = QuickReplyNonceStore(prefs = prefs),
                    activeScopeProvider = {
                        QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                    },
                    sender = sender,
                )
            assertTrue(replay is QuickReplyOutcome.Rejected)
            assertEquals(1, sent.size)

            // 5. TOCTOU account switch right before send is rejected
            val nonce2 = QuickReplyNonceStore(prefs = prefs).issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            var probeCount = 0
            val toctou =
                processNotificationQuickReply(
                    target = target.copy(nonce = nonce2),
                    rawReplyText = "竞态测试",
                    nonceStore = QuickReplyNonceStore(prefs = prefs),
                    activeScopeProvider = {
                        probeCount++
                        if (probeCount == 1) {
                            QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                        } else {
                            QuickReplyActiveScope("acct-B", "https://srv.example.com/", true, setOf("rose"))
                        }
                    },
                    sender = sender,
                )
            assertTrue(toctou is QuickReplyOutcome.Rejected)
            assertEquals(1, sent.size)

            // 6. Explicit nonce revocation invalidates an unused nonce across persistence reload
            val revokableNonce = QuickReplyNonceStore(prefs = prefs).issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            QuickReplyNonceStore(prefs = prefs).revoke(revokableNonce)
            val revokedOutcome =
                processNotificationQuickReply(
                    target = target.copy(nonce = revokableNonce),
                    rawReplyText = "已撤销",
                    nonceStore = QuickReplyNonceStore(prefs = prefs),
                    activeScopeProvider = {
                        QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                    },
                    sender = sender,
                )
            assertTrue(revokedOutcome is QuickReplyOutcome.Rejected)
            assertEquals(1, sent.size)
        }

    @Test
    fun notificationQuickReplyBlocksDisallowedCommandsPreservingOwnerNonceDraftAndReturnRoute() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val nonceStore = QuickReplyNonceStore(prefs = prefs)
            val sent = mutableListOf<Triple<String, String, String>>()
            val preserved = mutableListOf<String>()
            val sender = QuickReplySender { p, s, t -> sent.add(Triple(p, s, t)) }
            val activeScope = QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))

            fun target(nonce: String) =
                QuickReplyTarget(
                    accountKeyHash = "acct-A",
                    origin = "https://srv.example.com/",
                    profile = "rose",
                    sessionId = "sess-1",
                    nonce = nonce,
                    notificationTag = "tag-1",
                    notificationId = 101,
                )

            // 1. Wrong owner does not consume nonce or preserve unsent blocked text.
            val ownerNonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            val wrongOwner =
                processNotificationQuickReply(
                    target = target(ownerNonce),
                    rawReplyText = "!你好",
                    nonceStore = nonceStore,
                    activeScopeProvider = {
                        QuickReplyActiveScope("acct-B", "https://srv.example.com/", true, setOf("rose"))
                    },
                    sender = sender,
                    onPreserveUnsentText = {
                        preserved.add(it)
                        true
                    },
                )
            assertTrue(wrongOwner is QuickReplyOutcome.Rejected)
            assertTrue(sent.isEmpty())
            assertTrue(preserved.isEmpty())

            // Nonce from rejected wrong-owner attempt remains usable for the real owner.
            val ownerOk =
                processNotificationQuickReply(
                    target = target(ownerNonce),
                    rawReplyText = "收到",
                    nonceStore = nonceStore,
                    activeScopeProvider = { activeScope },
                    sender = sender,
                )
            assertTrue(ownerOk is QuickReplyOutcome.Sent)
            assertEquals(listOf(Triple("rose", "sess-1", "收到")), sent)

            // 2. TOCTOU scope change rejects without preserving blocked text or sending.
            val toctouNonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            var probe = 0
            val toctou =
                processNotificationQuickReply(
                    target = target(toctouNonce),
                    rawReplyText = "!你好",
                    nonceStore = nonceStore,
                    activeScopeProvider = {
                        probe++
                        if (probe == 1) activeScope else activeScope.copy(authorizedProfiles = setOf("other"))
                    },
                    sender = sender,
                    onPreserveUnsentText = {
                        preserved.add(it)
                        true
                    },
                )
            assertTrue(toctou is QuickReplyOutcome.Rejected)
            assertEquals(1, sent.size)
            assertTrue(preserved.isEmpty())

            // 3. Valid owner + nonce blocks "!你好", "  !你好", and "/shell id" using blockedCommandNotice,
            //    consumes the nonce once, preserves unsent text once, and routes back to the session.
            for (raw in listOf("!你好", "  !你好  ", "/shell id")) {
                val expectedClean = raw.trim()
                val expectedNotice = requireNotNull(blockedCommandNotice(expectedClean))
                val nonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
                val outcome =
                    processNotificationQuickReply(
                        target = target(nonce),
                        rawReplyText = raw,
                        nonceStore = nonceStore,
                        activeScopeProvider = { activeScope },
                        sender = sender,
                        onPreserveUnsentText = {
                            preserved.add(it)
                            true
                        },
                    )
                assertTrue(outcome is QuickReplyOutcome.Failed)
                val failed = outcome as QuickReplyOutcome.Failed
                assertTrue(failed.routeBackToSession)
                assertTrue(failed.reason.contains(expectedNotice))
                assertTrue(failed.reason.contains("原文已保留"))
                assertEquals(1, sent.size)
                assertEquals(expectedClean, preserved.last())

                // Replaying the consumed nonce is rejected without re-preserving or sending.
                val replayCountBefore = preserved.size
                val replay =
                    processNotificationQuickReply(
                        target = target(nonce),
                        rawReplyText = "普通回复",
                        nonceStore = QuickReplyNonceStore(prefs = prefs),
                        activeScopeProvider = { activeScope },
                        sender = sender,
                        onPreserveUnsentText = {
                            preserved.add(it)
                            true
                        },
                    )
                assertTrue(replay is QuickReplyOutcome.Rejected)
                assertEquals(replayCountBefore, preserved.size)
                assertEquals(1, sent.size)
            }

            // 4. Preserve failure still blocks send and keeps routeBackToSession = true.
            val unpreservedNonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
            val unpreserved =
                processNotificationQuickReply(
                    target = target(unpreservedNonce),
                    rawReplyText = "!你好",
                    nonceStore = nonceStore,
                    activeScopeProvider = { activeScope },
                    sender = sender,
                    onPreserveUnsentText = { false },
                )
            assertTrue(unpreserved is QuickReplyOutcome.Failed)
            assertTrue((unpreserved as QuickReplyOutcome.Failed).routeBackToSession)
            assertTrue(unpreserved.reason.contains(requireNotNull(blockedCommandNotice("!你好"))))
            assertTrue(unpreserved.reason.contains("请打开原会话核对"))
            assertEquals(1, sent.size)

            // 5. Ordinary punctuation, standalone "!", and paths are NOT blocked.
            for (allowed in listOf("你好！", "! 请看这里", "!", "/usr/local/bin")) {
                val nonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
                val ok =
                    processNotificationQuickReply(
                        target = target(nonce),
                        rawReplyText = allowed,
                        nonceStore = nonceStore,
                        activeScopeProvider = { activeScope },
                        sender = sender,
                    )
                assertTrue("Expected allowed for: $allowed", ok is QuickReplyOutcome.Sent)
                assertEquals(allowed, sent.last().third)
            }
        }

    @Test
    fun notificationQuickReplyAttachmentAllowsOnlyAuthorizedPrivateRepliesAndBlocksGroupOrSensitiveNotices() {
        val identity = "acct-user-7@https://srv.example.com/"
        val origin = "https://srv.example.com/"
        val deviceId = "a".repeat(32)
        val installId = "f".repeat(64)
        val scope = relayScope(identity, "rose", installId)
        val reg =
            RelayRegistration(
                device = deviceId,
                profile = "rose",
                scope = scope,
                target = RelayTarget(installId, "https://relay.example.com/".toHttpUrl()),
                flags = RelayFlags(results = true, requests = true),
                stage = RelayStage.Active,
                revision = 1L,
                synced = 1L,
            )
        val now = 1_700_000_000L
        val replyEvent = RelayEvent("b".repeat(64), "sess-private-1", "reply", 1L, now, now + 3600L)
        val approvalEvent = RelayEvent("c".repeat(64), "sess-private-1", "approval", 2L, now, now + 600L)
        val errorEvent = RelayEvent("d".repeat(64), "sess-private-1", "turn_error", 3L, now, now + 3600L)
        val deliveryEvent = RelayEvent("e".repeat(64), "sess-private-1", "delivery", 4L, now, now + 3600L)

        // Relay: eligible private reply attaches quick reply with canonical 64-char hash
        val relayBinding =
            resolveRelayQuickReplyBinding(
                event = replyEvent,
                registration = reg,
                registrationCurrent = true,
                registrationBelongsToAccount = true,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { it == "rose" },
                notificationTag = "tok-1",
                notificationId = 710283,
            )
        assertNotNull(relayBinding)
        assertEquals(externalHandoffAccountHash(identity), relayBinding!!.accountKeyHash)
        assertEquals("rose", relayBinding.profile)
        assertEquals("sess-private-1", relayBinding.sessionId)
        assertTrue(relayBinding.requestCode > 0)

        // Relay: sensitive prompt / turn_error / delivery / unauthorized bot / foreign account all blocked
        assertNull(
            resolveRelayQuickReplyBinding(
                event = approvalEvent,
                registration = reg,
                registrationCurrent = true,
                registrationBelongsToAccount = true,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationTag = "tok-2",
                notificationId = 710283,
            ),
        )
        assertNull(
            resolveRelayQuickReplyBinding(
                event = errorEvent,
                registration = reg,
                registrationCurrent = true,
                registrationBelongsToAccount = true,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationTag = "tok-3",
                notificationId = 710283,
            ),
        )
        assertNull(
            resolveRelayQuickReplyBinding(
                event = deliveryEvent,
                registration = reg,
                registrationCurrent = true,
                registrationBelongsToAccount = true,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationTag = "tok-4",
                notificationId = 710283,
            ),
        )
        assertNull(
            resolveRelayQuickReplyBinding(
                event = replyEvent,
                registration = reg,
                registrationCurrent = true,
                registrationBelongsToAccount = false,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationTag = "tok-5",
                notificationId = 710283,
            ),
        )
        assertNull(
            resolveRelayQuickReplyBinding(
                event = replyEvent,
                registration = reg,
                registrationCurrent = true,
                registrationBelongsToAccount = true,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { false },
                notificationTag = "tok-6",
                notificationId = 710283,
            ),
        )

        // ResultReminders: private unread ResultKind.Native allowed; Group/Schedule/failed/storage-issue blocked
        val owner = ResultReminderOwner("store-1", origin, "user-7")
        val nativeResult =
            TaskResult(
                source = ResultSource(ResultKind.Native, "rose", "sess-native-9", "adm-1", "标题"),
                occurred = now * 1000L,
                label = "新回复",
                body = "已完成",
                unread = true,
            )
        val nativeNotice = requireNotNull(nativeResult.noticeFor(owner))
        val nativeBinding =
            resolveTaskResultQuickReplyBinding(
                result = nativeResult,
                owner = owner,
                notice = nativeNotice,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { it == "rose" },
                notificationId = 710281,
            )
        assertNotNull(nativeBinding)
        assertEquals("rose", nativeBinding!!.profile)
        assertEquals("sess-native-9", nativeBinding.sessionId)
        assertEquals(externalHandoffAccountHash(identity), nativeBinding.accountKeyHash)

        // Group chat result MUST NOT attach quick reply
        val groupResult =
            TaskResult(
                source = ResultSource(ResultKind.Group, "rose", "group-1", "adm-2", "群聊"),
                occurred = now * 1000L,
                label = "群回复",
                body = "群消息",
                unread = true,
            )
        val groupNotice = requireNotNull(groupResult.noticeFor(owner))
        assertNull(
            resolveTaskResultQuickReplyBinding(
                result = groupResult,
                owner = owner,
                notice = groupNotice,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationId = 710281,
            ),
        )

        // Failed / storage-warning / wrong-owner / unauthorized bot results blocked
        assertNull(
            resolveTaskResultQuickReplyBinding(
                result = nativeResult.copy(failed = true),
                owner = owner,
                notice = nativeNotice,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationId = 710281,
            ),
        )
        assertNull(
            resolveTaskResultQuickReplyBinding(
                result = nativeResult.copy(storageIssue = ReplyStorageIssue.Unsaved),
                owner = owner,
                notice = nativeNotice,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationId = 710281,
            ),
        )
        assertNull(
            resolveTaskResultQuickReplyBinding(
                result = nativeResult,
                owner = ResultReminderOwner("store-2", origin, "other-user"),
                notice = nativeNotice,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { true },
                notificationId = 710281,
            ),
        )
        assertNull(
            resolveTaskResultQuickReplyBinding(
                result = nativeResult,
                owner = owner,
                notice = nativeNotice,
                accountIdentity = identity,
                origin = origin,
                profilePermitted = { false },
                notificationId = 710281,
            ),
        )
    }

    @Test
    fun externalKeyboardShortcutsResolveChordsAndProtectMultilineComposer() {
        assertEquals(
            ExternalShortcutAction.OpenCommandPalette,
            ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.K, primaryModifier = true)),
        )
        assertEquals(
            ExternalShortcutAction.NewChat,
            ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.N, primaryModifier = true)),
        )
        val find = KeyChord(LogicalKey.F, primaryModifier = true)
        assertEquals(ExternalShortcutAction.SearchInConversation, ExternalKeyboardShortcutRegistry.resolve(find))
        assertTrue(ExternalShortcutAction.SearchInConversation.requiresStandardMode)
        assertNull(ExternalKeyboardShortcutRegistry.resolve(find.copy(primaryModifier = false)))
        assertNull(ExternalKeyboardShortcutRegistry.resolve(find.copy(alt = true)))
        assertEquals(
            ExternalShortcutAction.OpenWorkspaceFiles,
            ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.F, primaryModifier = true, shift = true)),
        )
        assertEquals(
            ExternalShortcutAction.OpenLiveVoice,
            ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.V, primaryModifier = true, shift = true)),
        )
        assertEquals(
            ExternalShortcutAction.SwitchBotIndex(2),
            ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.DIGIT_3, primaryModifier = true)),
        )
        // Plain Enter does NOT send unless enterToSend && composerFocused
        assertNull(ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.ENTER), composerFocused = true, enterToSend = false))
        assertEquals(
            ExternalShortcutAction.SendMessage,
            ExternalKeyboardShortcutRegistry.resolve(KeyChord(LogicalKey.ENTER), composerFocused = true, enterToSend = true),
        )
        assertEquals(
            ExternalShortcutAction.SendMessage,
            ExternalKeyboardShortcutRegistry.resolve(
                KeyChord(LogicalKey.ENTER, primaryModifier = true),
                composerFocused = true,
                enterToSend = false,
            ),
        )
    }

    @Test
    fun bootReceiverReschedulesPendingAlarmsAndTimersAndArchivesExpiredOrRevoked() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val owner = "a".repeat(64)
        val oldBoot = 3
        val newBoot = 4
        val nowWall = 2_000_000_000_000L
        val newElapsed = 15_000L

        val futureAlarmId = UUID.randomUUID().toString()
        val futureTimerId = UUID.randomUUID().toString()
        val expiredAlarmId = UUID.randomUUID().toString()

        // Future alarm: due in +60s
        val futureAlarm =
            MobileReminder(owner, futureAlarmId, "开会", alarm = true, due = nowWall + 60_000L, boot = oldBoot, profile = "rose")
        // Future timer: old elapsedRealtime was 900_000, planned epoch is nowWall + 45s
        val futureTimer =
            MobileReminder(
                owner = owner,
                id = futureTimerId,
                label = "泡茶",
                alarm = false,
                due = 900_000L,
                boot = oldBoot,
                profile = "rose",
                planned = nowWall + 45_000L,
            )
        // Expired while powered off: due 10s ago
        val expiredAlarm =
            MobileReminder(owner, expiredAlarmId, "已过提醒", alarm = true, due = nowWall - 10_000L, boot = oldBoot, profile = "rose")

        prefs
            .edit()
            .putString(futureAlarmId, futureAlarm.encode())
            .putString(futureTimerId, futureTimer.encode())
            .putString(expiredAlarmId, expiredAlarm.encode())
            .apply()

        val scheduled = mutableListOf<Triple<String, Boolean, Long>>()
        val summary =
            rescheduleMobileRemindersAfterBoot(
                prefs = prefs,
                currentWallMs = nowWall,
                currentElapsedMs = newElapsed,
                currentBootCount = newBoot,
                canScheduleExactAlarms = true,
                scheduler = { id, isAlarm, triggerAt -> scheduled.add(Triple(id, isAlarm, triggerAt)) },
            )

        assertEquals(2, summary.rescheduledCount)
        assertEquals(1, summary.expiredArchivedCount)
        assertEquals(0, summary.revokedArchivedCount)

        val alarmSched = scheduled.single { it.first == futureAlarmId }
        assertTrue(alarmSched.second)
        assertEquals(nowWall + 60_000L, alarmSched.third)

        val timerSched = scheduled.single { it.first == futureTimerId }
        assertFalse(timerSched.second)
        assertEquals(newElapsed + 45_000L, timerSched.third)

        // Persisted entries updated with new boot count & recalculated elapsedRealtime due
        val updatedAlarm = MobileReminder.decode(futureAlarmId, prefs.getString(futureAlarmId, null)!!)
        assertNotNull(updatedAlarm)
        assertEquals(newBoot, updatedAlarm!!.boot)

        val updatedTimer = MobileReminder.decode(futureTimerId, prefs.getString(futureTimerId, null)!!)
        assertNotNull(updatedTimer)
        assertEquals(newBoot, updatedTimer!!.boot)
        assertEquals(newElapsed + 45_000L, updatedTimer.due)

        // Expired alarm removed from active and archived in history with Rebooted outcome
        assertNull(prefs.getString(expiredAlarmId, null))
        val archived =
            MobileReminderRecord.decode(
                MobileReminderRecord.key(expiredAlarmId),
                prefs.getString(MobileReminderRecord.key(expiredAlarmId), null)!!,
            )
        assertEquals(MobileReminderOutcome.Rebooted, archived?.outcome)

        // If exact alarm permission is revoked, nothing is scheduled and active items archive as Interrupted
        val revokedScheduled = mutableListOf<String>()
        val revokedSummary =
            rescheduleMobileRemindersAfterBoot(
                prefs = prefs,
                currentWallMs = nowWall,
                currentElapsedMs = newElapsed,
                currentBootCount = newBoot + 1,
                canScheduleExactAlarms = false,
                scheduler = { id, _, _ -> revokedScheduled.add(id) },
            )
        assertEquals(0, revokedSummary.rescheduledCount)
        assertEquals(2, revokedSummary.revokedArchivedCount)
        assertTrue(revokedScheduled.isEmpty())
        assertNull(prefs.getString(futureAlarmId, null))
    }

    @Test
    fun specialPermissionProbeDegradesToUnavailableOnSecurityException() {
        assertEquals(SystemPermissionStatus.GRANTED, probeSpecialPermissionSafely { true })
        assertEquals(SystemPermissionStatus.DENIED, probeSpecialPermissionSafely { false })
        assertEquals(
            SystemPermissionStatus.UNAVAILABLE_ON_DEVICE,
            probeSpecialPermissionSafely {
                throw SecurityException("Need to declare android.permission.REQUEST_INSTALL_PACKAGES to call this api")
            },
        )
    }

    @Test
    fun everyKeyboardHelpRowUsesTheCurrentLanguageAndTheRegisteredAction() {
        val bindings = ExternalKeyboardShortcutRegistry.bindings
        assertTrue(bindings.isNotEmpty())
        assertEquals(bindings.size, bindings.map { it.chord }.distinct().size)
        for (binding in bindings) {
            assertEquals(binding.action, ExternalKeyboardShortcutRegistry.resolve(binding.chord, composerFocused = true))
            val chinese = binding.action.shortcutTitle(TestXmlResources.resourcesFor(HermesLocale.ZH_CN))
            assertTrue(chinese.isNotBlank())
            for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
                val label = binding.action.shortcutTitle(TestXmlResources.resourcesFor(locale))
                assertTrue(label.isNotBlank())
                assertFalse(label, label.any { it in '一'..'龥' } || '%' in label)
                if (locale.isRtl) assertTrue(label, label.any { it in '\u0600'..'\u06ff' })
            }
        }
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        assertEquals("Find in this chat", ExternalShortcutAction.SearchInConversation.shortcutTitle(enRes))
        assertEquals("Search chats and features", ExternalShortcutAction.OpenCommandPalette.shortcutTitle(enRes))
        val numbers = bindings.map { it.action }.filterIsInstance<ExternalShortcutAction.SwitchBotIndex>()
        assertEquals((1..9).map { "Switch to assistant $it" }, numbers.map { it.shortcutTitle(enRes) })
    }

    @Test
    fun shortcutHelpExpandsWholeHeadingsAndFiltersShortFragmentsByAction() {
        val ctx = TestXmlResources.multiLocaleContext()
        val all = ExternalKeyboardShortcutRegistry.bindings
        val headings = listOf("键盘", "快捷键", "Ｋｅｙｂｏａｒｄ", "shortcuts", "단축키", "ショートカット", "clavier", "teclado", "لوحة المفاتيح")
        for (term in headings) {
            assertEquals(term, all, keyboardHelpBindings(term, ctx))
        }
        for (fragment in listOf("键", "z", "de", "or", "at", "키", "キ", "ة")) {
            val expected =
                all.filter { binding ->
                    HermesLocale.explicitLocales.any { locale ->
                        binding.action
                            .shortcutTitle(TestXmlResources.resourcesFor(locale))
                            .contains(fragment, ignoreCase = true)
                    }
                }
            assertTrue(fragment, expected.size < all.size)
            assertEquals(fragment, expected, keyboardHelpBindings(fragment, ctx))
        }
    }

    @Test
    fun directoryCanFindEachDisplayedKeyAndMainTabWithoutDispatchingIt() {
        val ctx = TestXmlResources.multiLocaleContext()
        val bindings = ExternalKeyboardShortcutRegistry.bindings
        assertEquals(bindings, keyboardHelpBindings("", ctx))
        for (binding in bindings) {
            val label = binding.chord.displayLabel()
            assertEquals(label, listOf(binding), keyboardHelpBindings("  $label ", ctx))
        }
        for (language in HermesLocale.entries) {
            val heading = TestXmlResources.getString(language, R.string.parity_setup_shortcuts)
            assertEquals(heading, bindings, keyboardHelpBindings(heading, ctx))
            for (tab in HomeTab.entries) {
                val title = TestXmlResources.getString(language, tab.titleRes)
                assertTrue(title, tab in directoryTabs(title, ctx))
            }
        }
        val find = bindings.single { it.action == ExternalShortcutAction.SearchInConversation }
        val files = bindings.single { it.action == ExternalShortcutAction.OpenWorkspaceFiles }
        for (query in listOf("CTRL+F", "⌘F", "Command F", "Ｃｔｒｌ＋Ｆ", "Ctrl/⌘ + F", "查找当前会话")) {
            assertEquals(query, listOf(find), keyboardHelpBindings(query, ctx))
        }
        for (query in listOf("Ctrl+Shift+F", "Cmd Shift F", "⌘⇧F", "Open workspace files")) {
            assertEquals(query, listOf(files), keyboardHelpBindings(query, ctx))
        }
        for (query in listOf("Ctrl+Alt+F", "Ctrl+0", "Ctrl+10", "快捷设置", "full menu", "☁")) {
            assertTrue(query, keyboardHelpBindings(query, ctx).isEmpty())
        }
    }
}
