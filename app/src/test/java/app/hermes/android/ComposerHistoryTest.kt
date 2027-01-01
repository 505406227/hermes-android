package app.hermes.android

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerHistoryTest {
    private val storage = InMemoryInputHistoryStorage()
    private val store = CrossDeviceInputHistoryStore(storage)
    private val scope = InputHistoryScope("fixture", "https://example.invalid", "alpha")
    private val accepted = ComposerHistoryOptions(local = true, share = true, suggest = true)

    private fun owner(
        allowed: () -> Boolean = { true },
        service: PromptHistoryRpcCaller = PromptHistoryRpcCaller { _, _ -> error("Unexpected request") },
    ) = ComposerHistory(scope, store, CrossDeviceInputHistoryClient(service), 0L, allowed, online = { true })

    @Test fun sharedSocketStillHonorsRouteAndIndependentHistoryBackoffAtTheLastFrame() =
        runBlocking {
            val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
            val routes = MutableStateFlow(wifi)
            var now = 1_000L
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            val fixture =
                AuthoritySocketFixture(owner = NativeUploadOwner(scope.accountKey, scope.profile)) { method, _ ->
                    when (method) {
                        "prompt.history.list" -> JSONObject().put("entries", JSONArray().put("远端问题"))
                        "prompt.history.add" -> JSONObject().put("remembered", true)
                        else -> JSONObject()
                    }
                }
            val retained = fixture.attach()
            val handle = fixture.socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools(scope.profile))
            try {
                var beforeFrame: () -> Unit = {}
                var attempts = 0
                val manager =
                    composerHistoryForProfile(scope, store, 0L, services, { true }, { true }) { method, params, before ->
                        attempts++
                        val copy = boundRpcInput(method, params, scope.profile)
                        handle.call(method, copy) {
                            beforeFrame()
                            before()
                        }
                    }
                manager.set(accepted)
                val list = services.rpc("prompt.history.list", scope.profile)
                val add = services.rpc("prompt.history.add", scope.profile)
                val initial = fixture.frames.size
                services.begin(list).failure(ServiceIssue.RATE_LIMITED, 120_000L)
                services.begin(add).failure(ServiceIssue.SERVER, 120_000L)
                manager.refresh(force = true)
                requireNotNull(manager.afterAcceptance("仅本机记录"))()
                assertEquals(0, attempts)
                assertEquals(listOf("仅本机记录"), store.load(scope))
                assertEquals(initial, fixture.frames.size)

                now += 121_000L
                routes.value = wifi.transition(wifi.copy(blocked = true), false)
                manager.refresh(force = true)
                val interrupted = requireNotNull(manager.afterAcceptance("只在本机查看"))
                routes.value = routes.value.transition(wifi, false)
                interrupted()
                assertEquals(0, attempts)
                assertEquals(initial, fixture.frames.size)
                assertEquals(listOf("只在本机查看", "仅本机记录"), store.load(scope))

                beforeFrame = { services.begin(list).failure(ServiceIssue.RATE_LIMITED, 120_000L) }
                manager.refresh(force = true)
                beforeFrame = { routes.value = routes.value.transition(wifi.copy(blocked = true), false) }
                requireNotNull(manager.afterAcceptance("写入前切网"))()
                assertEquals(2, attempts)
                assertEquals(initial, fixture.frames.size)
                routes.value = routes.value.transition(wifi, false)
                beforeFrame = {}
                val deferred = requireNotNull(manager.afterAcceptance("回执迟到"))
                routes.value = routes.value.transition(wifi.copy(kind = RouteKind.MOBILE), true)
                deferred()
                assertEquals(initial, fixture.frames.size)

                // A fresh write has a separate gate. Restoring the list must never replay prior writes.
                requireNotNull(manager.afterAcceptance("本轮新提问"))()
                manager.refresh(force = true)
                assertEquals(listOf("prompt.history.add"), fixture.methods.drop(initial))
                assertEquals(
                    "本轮新提问",
                    fixture.frames
                        .last()
                        .getJSONObject("params")
                        .getString("text"),
                )
                now += 121_000L
                manager.refresh(force = true)
                assertEquals(listOf("prompt.history.add", "prompt.history.list"), fixture.methods.drop(initial))
                assertTrue(manager.controller.syncedRemote)
                assertTrue("远端问题" in manager.controller.entries)
                services.restrictProfiles(emptySet())
                manager.refresh(force = true)
                requireNotNull(manager.afterAcceptance("撤权后禁止联网"))()
                assertEquals(initial + 2, fixture.frames.size)
            } finally {
                handle.close()
                retained.close()
                services.retire()
            }
        }

    private suspend fun withHistorySocket(
        services: ServiceAvailability,
        reply: (String) -> JSONObject,
        beforeReturn: suspend () -> Unit = {},
        checkResult: suspend (ComposerHistory, AuthoritySocketFixture, Int) -> Unit,
    ) {
        val wire =
            AuthoritySocketFixture(owner = NativeUploadOwner(scope.accountKey, scope.profile)) { method, _ ->
                reply(method)
            }
        val retained = wire.attach()
        val handle = wire.socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools(scope.profile))
        try {
            val manager =
                composerHistoryForProfile(scope, store, 1L, services, { true }, { true }) { method, params, before ->
                    val result = handle.call(method, boundRpcInput(method, params, scope.profile), before)
                    beforeReturn()
                    result
                }
            manager.set(accepted)
            assertTrue(store.save(scope, listOf("原有提问")))
            manager.controller.readLocal()
            checkResult(manager, wire, wire.frames.size)
        } finally {
            handle.close()
            retained.close()
            services.retire()
        }
    }

    private fun historyReply(method: String): JSONObject =
        when (method) {
            "prompt.history.list" -> JSONObject().put("entries", JSONArray().put("远端记录"))
            "prompt.history.add" -> JSONObject().put("remembered", true)
            else -> error("Unexpected history RPC")
        }

    @Test fun foreignBotResultsRejectedByEitherSocketOrDecoderCannotPopulateLocalHistory() =
        runBlocking {
            val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true))
            var decorate: (JSONObject) -> JSONObject = { it }
            withHistorySocket(
                services = ServiceAvailability(routes = routes),
                reply = { decorate(historyReply(it)) },
            ) { manager, wire, initial ->
                val prior = listOf("原有提问")
                var frames = initial
                for (key in listOf("profile", "profile_name", "profile_id", "bot_profile")) {
                    for (nested in listOf(false, true)) {
                        decorate = { reply ->
                            if (nested) {
                                reply.put("ref", JSONObject().put(key, "other"))
                            } else {
                                reply.put(key, "other")
                            }
                        }
                        manager.refresh(force = true)
                        assertFalse(manager.controller.syncedRemote)
                        assertEquals(prior, manager.controller.entries)
                        assertEquals(prior, store.load(scope))
                        assertTrue(
                            manager.controller.notice
                                .orEmpty()
                                .contains("核对"),
                        )
                        requireNotNull(manager.afterAcceptance("新的提问"))()
                        assertEquals(prior, manager.controller.entries)
                        assertEquals(prior, store.load(scope))
                        assertTrue(
                            manager.controller.notice
                                .orEmpty()
                                .contains("核对"),
                        )
                        assertEquals(listOf("prompt.history.list", "prompt.history.add"), wire.methods.drop(frames))
                        frames += 2
                    }
                }
                decorate = { it.put("profile_name", scope.profile).put("ref", JSONObject().put("profile_name", scope.profile)) }
                manager.refresh(force = true)
                assertTrue(manager.controller.syncedRemote)
                requireNotNull(manager.afterAcceptance("明确的新提问"))()
                assertEquals(listOf("明确的新提问", "远端记录") + prior, store.load(scope))
                assertEquals(listOf("prompt.history.list", "prompt.history.add"), wire.methods.drop(frames))
            }
        }

    @Test fun historyResponsesMustStillBelongToTheOriginalRouteAndGrantBeforePublication() =
        runBlocking {
            val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
            val routes = MutableStateFlow(wifi)
            val services = ServiceAvailability(routes = routes)
            var pause: suspend () -> Unit = {}
            withHistorySocket(services, ::historyReply, { pause() }) { manager, wire, initial ->
                var frames = initial
                for (method in listOf("prompt.history.list", "prompt.history.add")) {
                    val operation = services.rpc(method, scope.profile)
                    for (change in listOf("replacement", "same-network-again", "revoked", "denied", "limited")) {
                        val sent = CompletableDeferred<Unit>()
                        val resume = CompletableDeferred<Unit>()
                        pause = {
                            sent.complete(Unit)
                            resume.await()
                        }
                        val pending =
                            async {
                                if (method == "prompt.history.list") {
                                    manager.refresh(force = true)
                                } else {
                                    requireNotNull(manager.afterAcceptance("尚未核实"))()
                                }
                            }
                        kotlinx.coroutines.withTimeout(5_000L) { sent.await() }
                        assertEquals(listOf(method), wire.methods.drop(frames))
                        when (change) {
                            "replacement" -> routes.value = routes.value.transition(wifi.copy(kind = RouteKind.MOBILE), true)
                            "same-network-again" -> {
                                routes.value = routes.value.transition(wifi.copy(blocked = true), false)
                                routes.value = routes.value.transition(wifi, false)
                            }
                            "revoked" -> services.restrictProfiles(emptySet())
                            "denied" -> services.begin(operation).failure(ServiceIssue.PERMISSION)
                            "limited" -> services.begin(operation).failure(ServiceIssue.RATE_LIMITED, 120_000L)
                        }
                        resume.complete(Unit)
                        pending.await()
                        assertFalse(manager.controller.loading)
                        assertFalse(manager.controller.syncedRemote)
                        assertEquals(listOf("原有提问"), manager.controller.entries)
                        assertEquals(listOf("原有提问"), store.load(scope))
                        assertTrue(
                            manager.controller.notice
                                .orEmpty()
                                .contains("变化"),
                        )
                        services.restrictProfiles(setOf(scope.profile))
                        services.forget(operation)
                        frames++
                        assertEquals(frames, wire.frames.size)
                    }
                }
                pause = {}
                manager.refresh(force = true)
                assertEquals(listOf("prompt.history.list"), wire.methods.drop(frames))
                assertEquals(listOf("远端记录", "原有提问"), manager.controller.entries)
                assertEquals(manager.controller.entries, store.load(scope))
            }
        }

    @Test fun phoneNetworkChangesCannotInvalidateALocalGatewayHistoryLookup() =
        runBlocking {
            val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
            val routes = MutableStateFlow(wifi)
            withHistorySocket(
                services = ServiceAvailability(local = true, routes = routes),
                reply = ::historyReply,
                beforeReturn = { routes.value = routes.value.transition(NetworkEnvironment(RouteKind.NONE), true) },
            ) { manager, wire, initial ->
                manager.refresh(force = true)
                assertTrue(manager.controller.syncedRemote)
                assertEquals(listOf("远端记录", "原有提问"), store.load(scope))
                assertEquals(listOf("prompt.history.list"), wire.methods.drop(initial))
            }
        }

    @Test fun cannotRecordBeforeConsentOrAfterRevocationAndNeverBackfills() =
        runBlocking {
            val requests = mutableListOf<String>()
            var allowed = true
            val manager =
                owner({ allowed }) { _, params ->
                    requests += params.getString("text")
                    JSONObject().put("ok", true).put("remembered", true)
                }
            assertNull(manager.afterAcceptance("不应记录"))
            manager.set(ComposerHistoryOptions(local = true))
            requireNotNull(manager.afterAcceptance("本机"))()
            assertEquals(listOf("本机"), store.load(scope))
            assertTrue(requests.isEmpty())
            manager.set(accepted)
            assertEquals(accepted, store.options(scope))
            assertEquals(ComposerHistoryOptions(), store.options(scope.copy(profile = "beta")))
            assertEquals(ComposerHistoryOptions(), store.options(scope.copy(originKey = "https://elsewhere.invalid")))
            assertNull(manager.afterAcceptance(" /plan 未确认"))
            assertNull(manager.afterAcceptance("Authorization: Bearer synthetic-example-only"))
            assertNull(manager.afterAcceptance("甲".repeat(2001)))
            val first = requireNotNull(manager.afterAcceptance("仅这条"))
            first()
            first()
            val disabled = requireNotNull(manager.afterAcceptance("停用前"))
            manager.set(accepted.copy(local = false))
            assertFalse(manager.options.share)
            manager.set(accepted)
            disabled()
            val stale = requireNotNull(manager.afterAcceptance("撤销前"))
            allowed = false
            stale()
            assertEquals(listOf("仅这条"), requests)
            assertEquals(listOf("仅这条", "本机"), store.load(scope))
            assertTrue(store.retainProfiles(setOf("beta")))
            assertTrue(store.load(scope).isEmpty())
            assertEquals(ComposerHistoryOptions(), store.options(scope))
        }

    @Test fun aHistoryReadOnlyCachesRemoteEntriesWhenLocalSavingWasEnabled() =
        runBlocking {
            val manager = owner { _, _ -> JSONObject().put("entries", JSONArray().put("从终端提问")) }
            manager.refresh()
            assertEquals(listOf("从终端提问"), manager.controller.entries)
            assertTrue(store.load(scope).isEmpty())
            manager.set(accepted.copy(share = false))
            manager.refresh(force = true)
            assertEquals(listOf("从终端提问"), store.load(scope))
            manager.set(ComposerHistoryOptions())
            assertEquals(listOf("从终端提问"), store.load(scope))
            manager.clear()
            assertTrue(store.load(scope).isEmpty())
        }

    @Test fun failedStorageCannotGrantNewConsentOrKeepAWriterAlive() =
        runBlocking {
            var writable = true
            val guarded =
                object : InputHistoryStorage by storage {
                    override fun commitFields(fields: Map<String, Any?>): Boolean = writable && storage.commitFields(fields)
                }
            val manager = ComposerHistory(scope, CrossDeviceInputHistoryStore(guarded), null, 1L, { true }, { false })
            manager.set(accepted)
            val previousWriter = requireNotNull(manager.afterAcceptance("尚未保存"))
            writable = false
            manager.set(ComposerHistoryOptions())
            assertNotNull(manager.issue)
            assertFalse(manager.options.share)
            previousWriter()
            assertNull(manager.afterAcceptance("已停用"))
            manager.set(accepted)
            assertFalse(manager.options.local)
            assertTrue(store.load(scope).isEmpty())
        }

    @Test fun revokedHistoryCannotCrossToANewGrantEvenWhenXmlRollsBack() =
        runBlocking {
            var writable = true
            val rollback =
                object : InputHistoryStorage by storage {
                    override fun commitFields(fields: Map<String, Any?>): Boolean {
                        val prior = fields.keys.associateWith(storage::getString)
                        storage.commitFields(fields)
                        if (!writable) storage.commitFields(prior)
                        return writable
                    }
                }
            val first = CrossDeviceInputHistoryStore(rollback)
            val other = scope.copy(profile = "beta")
            assertTrue(first.setOptions(other, accepted))
            assertTrue(first.save(other, listOf("另一个 Bot")))
            assertTrue(first.save(scope, listOf("旧提问")))
            val services =
                ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)))
            val socket = AuthoritySocketFixture(owner = NativeUploadOwner(scope.accountKey, scope.profile))
            val shared = socket.attach()
            val handle = socket.socket.acquire(receivePrompts = false, workspace = NativeWorkspaceAccess.ParityTools(scope.profile))
            var grant = 1L

            fun book(
                table: CrossDeviceInputHistoryStore,
                id: Long,
            ) = composerHistoryForProfile(
                scope,
                table,
                id,
                services,
                { grant == id },
                { true },
            ) { method, params, before ->
                handle.call(method, boundRpcInput(method, params, scope.profile), before)
            }
            try {
                val before = socket.frames.size
                val prior = book(first, grant)
                prior.set(accepted)
                prior.controller.readLocal()
                assertEquals(listOf("旧提问"), prior.controller.entries)
                val late = requireNotNull(prior.afterAcceptance("已发送，迟到回执"))
                writable = false
                grant++
                prior.invalidate()
                assertFalse(first.retainProfiles(setOf(other.profile)))
                assertTrue(prior.controller.entries.isEmpty())
                // Both stale values are deliberately present in the simulated restored XML.
                assertTrue(storage.getString(scope.storageKey)!!.contains("旧提问"))
                assertTrue(JSONObject(storage.getString("history-options:" + scope.storageKey)!!).getBoolean("share"))
                late()
                val reopened = CrossDeviceInputHistoryStore(rollback)
                assertTrue(reopened.retainProfiles(setOf(other.profile, scope.profile)))
                val fresh = book(reopened, grant)
                assertTrue(fresh.locked)
                assertFalse(fresh.active())
                assertEquals(ComposerHistoryOptions(), fresh.options)
                assertTrue(reopened.load(scope).isEmpty())
                assertFalse(reopened.save(scope, listOf("禁止落盘")))
                fresh.refresh(force = true)
                fresh.set(accepted)
                assertNull(fresh.afterAcceptance("同名 Bot"))
                fresh.discardLocked()
                assertTrue(fresh.locked)
                assertNotNull(fresh.issue)
                assertTrue(fresh.controller.entries.isEmpty())
                assertEquals(before, socket.frames.size)
                writable = true
                fresh.discardLocked()
                assertTrue(fresh.active())
                assertNull(fresh.afterAcceptance("仍需用户主动授权"))
                assertNull(storage.getString(scope.storageKey))
                assertNull(storage.getString("history-options:" + scope.storageKey))
                assertEquals(listOf("另一个 Bot"), reopened.load(other))
                assertEquals(accepted, reopened.options(other))
                assertEquals(before, socket.frames.size)
            } finally {
                handle.close()
                shared.close()
                services.retire()
            }
        }

    @Test fun aFailedPreferenceWithdrawalSurvivesNewOwnerWithoutDestroyingLocalEntries() =
        runBlocking {
            val local = listOf("本机记录")
            assertTrue(store.save(scope, local))
            assertTrue(store.setOptions(scope, accepted))
            val full =
                object : InputHistoryStorage by storage {
                    override fun commitFields(fields: Map<String, Any?>): Boolean = false
                }
            val failed = CrossDeviceInputHistoryStore(full)
            assertFalse(failed.setOptions(scope, accepted.copy(share = false)))
            val reopened = CrossDeviceInputHistoryStore(storage)
            assertEquals(ComposerHistoryOptions(), reopened.options(scope))
            val next = ComposerHistory(scope, reopened, null, 1L, { true }, { true })
            assertNotNull(next.issue)
            assertNull(next.afterAcceptance("不能沿用旧授权"))
            next.controller.readLocal()
            assertEquals(local, next.controller.entries)
            next.set(accepted.copy(share = false))
            assertNull(next.issue)
            requireNotNull(next.afterAcceptance("新问题"))()
            assertEquals(listOf("新问题") + local, reopened.load(scope))
        }

    @Test fun rejectedDuplicateLeavesThePriorLocalQuestionInItsOriginalPosition() =
        runBlocking {
            val original = listOf("较新的问题", "同一段内容")
            assertTrue(store.save(scope, original))
            val controller =
                CrossDeviceInputHistoryController(
                    scope,
                    store,
                    CrossDeviceInputHistoryClient { _, _ ->
                        JSONObject().put("remembered", false)
                    },
                )
            val status = controller.rememberSubmittedPrompt("  同一段内容  ")
            assertEquals(RememberPromptStatus.REFUSED_BY_SERVER, status.status)
            assertFalse(status.cachedLocally)
            assertEquals(original, controller.entries)
            assertEquals(original, store.load(scope))
        }

    @Test fun preConsentBuildsRetainOnlyLocalRowsThroughTheOneTimeImport() {
        val previous = InMemoryInputHistoryStorage()
        previous.commitFields(
            mapOf(
                scope.storageKey to
                    JSONObject()
                        .put("profile_tag", scope.profileTag)
                        .put("entries", JSONArray().put("升级前的问题"))
                        .toString(),
            ),
        )
        val table = CrossDeviceInputHistoryStore(previous)
        assertEquals(listOf("升级前的问题"), table.load(scope))
        assertEquals(ComposerHistoryOptions(), table.options(scope))
        previous.permissions.revoke(scope.storageKey)
        assertTrue(CrossDeviceInputHistoryStore(previous).locked(scope))
    }

    @Test fun legacyImportRunsLazilyOnceAndRetriesAfterTransientGrantFailure() {
        val backing = mutableMapOf<String, String>()
        val proofs = mutableMapOf<String, String>()
        var legacyMatchCalls = 0
        var legacyGrantCalls = 0
        var allKeysCalls = 0
        var failLegacyMarker = true
        val spiedPermissions =
            InputHistoryPermissions(
                verify = { key, value ->
                    if (key == "legacy-import") legacyMatchCalls++
                    proofs[key] == value
                },
                issue = { key, value ->
                    if (key == "legacy-import") {
                        legacyGrantCalls++
                        if (failLegacyMarker) return@InputHistoryPermissions false
                    }
                    proofs[key] = value
                    true
                },
                remove = { key ->
                    proofs.remove(key)
                    true
                },
            )
        val spiedStorage =
            object : InputHistoryStorage {
                override val permissions = spiedPermissions

                override fun getString(key: String): String? = backing[key]

                override fun allKeys(): Set<String> {
                    allKeysCalls++
                    return backing.keys.toSet()
                }

                override fun commitFields(fields: Map<String, Any?>): Boolean {
                    for ((k, v) in fields) {
                        if (v == null) backing.remove(k) else backing[k] = v.toString()
                    }
                    return true
                }
            }
        val otherScope = scope.copy(profile = "beta")
        spiedStorage.commitFields(
            mapOf(
                scope.storageKey to
                    JSONObject()
                        .put("profile_tag", scope.profileTag)
                        .put("entries", JSONArray().put("alpha-legacy"))
                        .toString(),
                otherScope.storageKey to
                    JSONObject()
                        .put("profile_tag", otherScope.profileTag)
                        .put("entries", JSONArray().put("beta-legacy"))
                        .toString(),
            ),
        )

        // Construction performs zero DeliveryEvidence checks, grants, or key scans.
        val firstStore = CrossDeviceInputHistoryStore(spiedStorage)
        assertEquals(0, legacyMatchCalls)
        assertEquals(0, legacyGrantCalls)
        assertEquals(0, allKeysCalls)

        // First access attempts legacy-import; transient marker grant failure leaves retry enabled.
        assertFalse(firstStore.locked(scope))
        assertEquals(1, legacyMatchCalls)
        assertEquals(1, legacyGrantCalls)
        assertEquals(1, allKeysCalls)

        // Retry succeeds once legacy-import grant is writable again.
        failLegacyMarker = false
        assertEquals(listOf("alpha-legacy"), firstStore.load(scope))
        assertEquals(2, legacyMatchCalls)
        assertEquals(2, legacyGrantCalls)
        assertEquals(2, allKeysCalls)

        // Subsequent operations on the same store never re-check or re-scan.
        legacyMatchCalls = 0
        legacyGrantCalls = 0
        allKeysCalls = 0
        assertFalse(firstStore.locked(scope))
        assertFalse(firstStore.optionsUnverified(scope))
        assertEquals(ComposerHistoryOptions(), firstStore.options(scope))
        assertEquals(listOf("alpha-legacy"), firstStore.load(scope))
        assertEquals(0, legacyMatchCalls)
        assertEquals(0, legacyGrantCalls)
        assertEquals(0, allKeysCalls)

        // Reopened store checks marker once on first access and skips scanning allKeys().
        val reopened = CrossDeviceInputHistoryStore(spiedStorage)
        assertEquals(0, legacyMatchCalls)
        assertTrue(reopened.retainProfiles(setOf(scope.profile)))
        assertEquals(1, legacyMatchCalls)
        assertEquals(0, legacyGrantCalls)
        assertEquals(1, allKeysCalls) // retainProfiles' own scan only
        assertEquals(listOf("alpha-legacy"), reopened.load(scope))
        assertEquals(emptyList<String>(), reopened.load(otherScope))
    }

    @Test fun aOneOffReadCannotLeakIntoALaterLocalWriteOrExceedTheDisplayLimit() =
        runBlocking {
            val manager = owner { _, _ -> JSONObject().put("entries", JSONArray().put("内存提问")) }
            manager.refresh(force = true)
            manager.set(ComposerHistoryOptions(local = true))
            assertNull(manager.omission("🙂".repeat(2_000)))
            assertNotNull(manager.omission("🙂".repeat(2_001)))
            requireNotNull(manager.afterAcceptance("本机提问"))()
            assertEquals(listOf("本机提问", "内存提问"), manager.controller.entries)
            assertEquals(listOf("本机提问"), store.load(scope))
            val batch = List(1_002) { "第 $it 条" }
            assertTrue(store.save(scope, batch))
            assertEquals(batch.take(1_000), store.load(scope))
        }

    @Test fun clearAndDisableWhileSendingPreventLateWrites() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val manager =
                owner { _, _ ->
                    started.complete(Unit)
                    finish.await()
                    JSONObject().put("ok", true).put("remembered", true)
                }
            manager.set(accepted)
            val receipt = requireNotNull(manager.afterAcceptance("已发送的提问"))
            val saving = async { receipt() }
            started.await()
            assertTrue(manager.controller.entries.isEmpty())
            manager.clear()
            manager.set(ComposerHistoryOptions())
            finish.complete(Unit)
            saving.await()
            assertTrue(manager.controller.entries.isEmpty())
            assertTrue(store.load(scope).isEmpty())
        }

    @Test fun responseNeedsPositiveBooleanAndRefusalNeverLeaksIntoAnotherDraft() =
        runBlocking {
            for (result in listOf(
                JSONObject(),
                JSONObject().put("remembered", "true"),
                JSONObject().put("ok", false).put("remembered", true),
                JSONObject().put("remembered", false),
            )) {
                val controller = CrossDeviceInputHistoryController(scope, store, CrossDeviceInputHistoryClient { _, _ -> result })
                val outcome = controller.rememberSubmittedPrompt("已发问题")
                val expected =
                    if (result.opt("remembered") == false) {
                        RememberPromptStatus.REFUSED_BY_SERVER
                    } else {
                        RememberPromptStatus.NOT_SAVED
                    }
                assertEquals(expected, outcome.status)
                assertTrue(controller.entries.isEmpty())
                assertTrue(store.load(scope).isEmpty())
            }
        }

    @Test fun contradictoryHistoryRepliesCannotRevealAnotherBotOrEraseEarlierData() =
        runBlocking {
            val existing = listOf("本机提问")
            assertTrue(store.save(scope, existing))
            val conflicts =
                listOf(
                    JSONObject().put("success", false),
                    JSONObject().put("ok", "true"),
                    JSONObject().put("ok", 1),
                    JSONObject().put("accepted", false),
                    JSONObject().put("profile", "beta").put("session_id", "same"),
                    JSONObject().put("profile_id", "beta"),
                    JSONObject().put("profile_name", "beta"),
                    JSONObject().put("profile_name", JSONObject.NULL),
                    JSONObject().put("ref", JSONObject().put("profile_name", "beta")),
                    JSONObject().put("ref", JSONObject().put("profile_name", false)),
                    JSONObject().put("profile", "alpha").put("ref", JSONObject().put("profile", "beta").put("session_id", "same")),
                    JSONObject().put("ref", JSONObject().put("ok", false)),
                    JSONObject().put("ref", JSONObject().put("ok", "true")),
                    JSONObject().put("ref", JSONObject().put("success", false)),
                    JSONObject().put("ref", JSONObject().put("remembered", false)),
                    JSONObject().put("ref", JSONObject().put("ref", JSONObject().put("profile", "beta"))),
                    JSONObject().put("ref", "beta"),
                )
            for (conflict in conflicts) {
                val client =
                    CrossDeviceInputHistoryClient { method, _ ->
                        val reply = JSONObject(conflict.toString())
                        if (method == "prompt.history.list") {
                            reply.put("entries", JSONArray().put("另一档案"))
                        } else {
                            reply.put("remembered", true)
                        }
                    }
                val controller = CrossDeviceInputHistoryController(scope, store, client)
                assertEquals(existing, controller.refresh(force = true))
                assertFalse(controller.syncedRemote)
                assertEquals(existing, store.load(scope))
                assertEquals(RememberPromptStatus.NOT_SAVED, controller.rememberSubmittedPrompt("本机提问").status)
                assertEquals(existing, controller.entries)
                assertEquals(existing, store.load(scope))
            }
            val matching =
                CrossDeviceInputHistoryClient { method, _ ->
                    val result = JSONObject().put("ref", JSONObject().put("profile", "alpha").put("success", true))
                    if (method == "prompt.history.list") {
                        result.put("entries", JSONArray().put("已核实"))
                    } else {
                        result.put("remembered", true)
                    }
                }
            assertEquals(listOf("已核实"), matching.list("alpha"))
            assertTrue(matching.add("alpha", "已核实"))
        }

    @Test fun failedHistoryReadKeepsLocalDataAndDoesNotClaimFreshness() =
        runBlocking {
            var read = 0
            val history =
                owner { _, _ ->
                    when (read++) {
                        0 -> JSONObject().put("entries", JSONArray().put("已有问题"))
                        1 -> JSONObject().put("ok", false)
                        else -> JSONObject().put("entries", JSONArray().put("新问题"))
                    }
                }
            history.refresh()
            assertTrue(history.controller.syncedRemote)
            history.refresh(force = true)
            assertFalse(history.controller.syncedRemote)
            assertEquals(listOf("已有问题"), history.controller.entries)
            assertNotNull(history.controller.notice)
            history.refresh(force = true)
            assertTrue(history.controller.syncedRemote)
            assertNull(history.controller.notice)
            assertEquals(listOf("新问题", "已有问题"), history.controller.entries)
        }

    @Test fun browseAndCompletionPreserveInputUntilExplicitlyAccepted() =
        runBlocking {
            val manager = owner()
            manager.set(accepted.copy(share = false))
            requireNotNull(manager.afterAcceptance("上次问题"))()
            requireNotNull(manager.afterAcceptance("检查手机"))()
            val session =
                SessionState("editor").apply {
                    botProfile = "alpha"
                    input = "检查"
                }
            val preview = HistoryPreview(manager, session, session.composerEditor.text)
            preview.suggest()
            assertEquals("手机", preview.preview)
            assertEquals("检查", session.input)
            assertTrue(preview.step(true))
            assertTrue(preview.step(true))
            assertEquals("上次问题", preview.preview)
            assertEquals("检查", session.input)
            assertTrue(preview.step(false))
            assertTrue(preview.step(false))
            assertNull(preview.preview)
            val candidate = HistoryPreview(manager, session, session.composerEditor.text)
            candidate.suggest()
            assertTrue(candidate.accept())
            assertFalse(candidate.accept())
            assertEquals("检查手机", session.input)
            assertTrue(session.queue.entries.isEmpty())
        }

    @Test fun changedCursorBotAndDeletedHistoryCannotReceiveStaleSuggestions() =
        runBlocking {
            val manager = owner()
            manager.set(accepted.copy(share = false))
            requireNotNull(manager.afterAcceptance("汇总进展"))()
            val session =
                SessionState("editor").apply {
                    botProfile = "alpha"
                    input = "汇总"
                }
            val item = HistoryPreview(manager, session, session.composerEditor.text)
            item.suggest()
            session.composerEditor.edit { selection = TextRange(0) }
            assertFalse(item.accept())
            session.composerEditor.edit { selection = TextRange(2) }
            session.botProfile = "beta"
            assertFalse(item.accept())
            session.botProfile = "alpha"
            manager.clear()
            assertFalse(item.accept())
            assertEquals("汇总", session.input)
        }

    @Test fun pasteRespectsSelectionAndRejectsLateClipboardReads() {
        val session = SessionState("editor").apply { input = "abc" }
        session.composerEditor.edit { selection = TextRange(2, 1) }
        val captured = PasteTarget(session)
        assertTrue(captured.insert("🙂"))
        assertEquals("a🙂c", session.input)
        assertEquals(TextRange(3), session.composerEditor.selection)
        assertFalse(captured.insert("第二次"))
        val stale = PasteTarget(session)
        session.holdForAccessLoss()
        assertFalse(stale.insert("旧值"))
        assertEquals("a🙂c", session.input)
    }

    @Test fun inputHistoryGrantForTargetEnforcesEveryScopeAndRevocationGuard() {
        val target =
            SessionState("s-1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
            }
        val other =
            SessionState("s-2").apply {
                botProfile = "alpha"
                sessionId = "sid-2"
            }

        fun grant(
            session: SessionState = target,
            current: SessionState = session,
            mode: UsageMode = UsageMode.Standard,
            canEdit: Boolean = true,
            slot: String? = "draft-1",
            hasRoom: Boolean = false,
            avatarGrant: Long? = 42L,
            canReceive: Boolean = true,
        ): Long? =
            inputHistoryGrantForTarget(
                target = session,
                currentSession = current,
                activeMode = mode,
                canEditTarget = { canEdit },
                roomSlot = { slot },
                hasRoomForDraft = { hasRoom },
                avatarGrant = { avatarGrant },
                canReceiveChat = { _, g -> canReceive && g == 42L },
            )

        assertEquals(42L, grant())
        assertNull(grant(session = SessionState("no-profile")))
        assertNull(grant(mode = UsageMode.Minimal))
        assertNull(grant(current = other))
        assertNull(grant(canEdit = false))
        assertNull(
            grant(
                session =
                    SessionState("stale").apply {
                        botProfile = "alpha"
                        stale = true
                    },
            ),
        )
        assertNull(
            grant(
                session =
                    SessionState("room").apply {
                        botProfile = "alpha"
                        hostedRoomKey = "group:alpha:r1"
                    },
            ),
        )
        assertNull(grant(slot = "draft-room", hasRoom = true))
        assertEquals(42L, grant(slot = null, hasRoom = true))
        assertNull(grant(avatarGrant = null))
        assertNull(grant(canReceive = false))
    }
}
