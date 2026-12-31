package app.hermes.android

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundHandoffWakeTest {
    private val owner = MobileGrantSubject("https://example.test/", "owner", "device", "bot")
    private var now = 200_000L
    private val storage = InMemoryMobileGrantStorage()
    private val store = MobileGrantStore(storage) { now }
    private val coordinator = MobileExecutionCoordinator(store) { now }
    private val foreground = MobileExecutionCoordinator(MobileGrantStore(storage) { now }) { now }
    private val registry = MobileConnectorBackgroundRegistry
    private val binding =
        ConnectorBackgroundBinding(
            subject = owner,
            deviceId = owner.deviceId,
            store = store,
            coordinator = coordinator,
            transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending() = error("No fresh claim is needed to take a handoff")

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ) = error("A hint cannot execute a request")
                },
            phoneLock =
                object : PhoneLock {
                    override fun unlocked() = false

                    override fun observe(onLock: () -> Unit) = AutoCloseable {}
                },
        )

    private fun grant(
        capability: MobileCapability = MobileCapability.CONTACTS,
        id: String = capability.name,
    ) = MobileCapabilityGrant(
        grantId = id,
        subject = owner,
        capability = capability,
        allowedOperations = setOf(MobileOperationType.READ),
        dataScope = MobileDataScope(allReminders = true, contactFields = setOf("phone")),
        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        allowBackground = true,
        allowScreenLocked = capability == MobileCapability.REMINDERS,
        createdAtWallMs = 1_000L,
    )

    private fun request(id: String) =
        MobileClaimedRequest(
            id = id,
            profile = owner.botProfile,
            deviceId = owner.deviceId,
            operation = "contacts.search",
            arguments = JSONObject().put("query", "private text"),
            status = "running",
            createdAt = 199.0,
            expiresAt = 210.0,
            lease = "a".repeat(32),
            claimedAt = 200.0,
        )

    private fun add(request: MobileClaimedRequest) {
        coordinator.registerClaimedLease(owner, request.id, request.lease, now)
        assertNull(
            registry.enqueueForegroundHandoff(
                owner,
                request,
                store.sessionEpochFor(owner),
                binding.sessionEpochProvider,
                binding,
                clockWallMs = { now },
            ),
        )
    }

    private fun summary(
        subject: MobileGrantSubject = owner,
        epoch: Long = store.sessionEpochFor(owner),
    ) = registry.foregroundHandoffSummary(subject, epoch, foreground, now)

    private fun allowed(
        queued: Boolean,
        privateChat: Boolean = true,
        unlocked: Boolean = true,
        paused: Boolean = false,
        activeChat: Boolean = false,
        receiptPending: Boolean = false,
    ) = shouldKeepForegroundGrantReceiverAlive(
        store = store,
        coordinator = foreground,
        subject = owner,
        inPrivateChatForeground = privateChat,
        screenUnlocked = unlocked,
        registered = true,
        paused = paused,
        withdrawnOrPending = false,
        retired = false,
        hasPendingReceiptsOrUnconfirmedEffects = receiptPending,
        hasExplicitActionChatSession = activeChat,
        bgRuntimeActiveForSubject = true,
        hasForegroundHandoff = queued,
        nowWallMs = now,
    )

    @Test
    fun bothPollingAndWakeKeepTheOriginalLeaseWhenTheOtherCapabilityCanRunLocked() =
        runTest {
            store.upsert(grant())
            store.upsert(grant(MobileCapability.REMINDERS))
            var next = request("poll")
            val transport =
                object : ConnectorBackgroundTransport by binding.transport {
                    override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(next)
                }
            val live = binding.copy(transport = transport)
            val runtime = ConnectorBackgroundRuntime(live, backgroundScope, clockWallMs = { now })
            try {
                assertEquals(0, runtime.pollOnce())
                assertEquals(ForegroundHandoffSummary(1, 235_000L), summary())
                assertEquals(listOf(next), registry.drainForegroundHandoff(owner, now))
                next = request("wake").copy(lease = "c".repeat(32))
                val payload = ConnectorWakePayload(owner.deviceId, owner.botProfile)
                assertEquals(
                    ConnectorWakeRunResult.Processed(0),
                    MobileConnectorWakeHandler.executeWakePass(payload, live) { now },
                )
                assertTrue(allowed(summary() != null))
                assertEquals(listOf(next), registry.drainForegroundHandoff(owner, now))
                assertTrue(registry.drainForegroundHandoff(owner, now).isEmpty())
            } finally {
                runtime.close()
                registry.clearForegroundHandoff(owner)
            }
        }

    @Test
    fun unlockAcceptsOnlyLiveQueueWhileBackgroundCanStillRunOtherOperations() {
        store.upsert(grant())
        store.upsert(grant(MobileCapability.REMINDERS))
        val first = request("first")
        val second = request("second").copy(expiresAt = 260.0)
        try {
            assertFalse(allowed(false))
            val before = registry.foregroundHandoffRevision.value
            add(first)
            val added = registry.foregroundHandoffRevision.value
            assertTrue(added > before)
            add(first)
            assertEquals(added, registry.foregroundHandoffRevision.value)
            add(second)
            assertTrue(registry.hasForegroundHandoff(owner))
            assertEquals(ForegroundHandoffSummary(2, 235_000L), summary())
            assertTrue(allowed(summary() != null))
            assertFalse(allowed(true, privateChat = false))
            assertFalse(allowed(true, unlocked = false))
            assertFalse(allowed(true, paused = true))
            assertFalse(allowed(true, activeChat = true))
            assertFalse(allowed(true, receiptPending = true))
            val revision = registry.foregroundHandoffRevision.value
            var taking = false
            val taken =
                registry.drainForegroundHandoff(
                    owner,
                    now,
                    store.sessionEpochFor(owner),
                    limit = 1,
                    onTaken = { taking = registry.foregroundHandoffRevision.value == revision },
                )
            assertEquals(listOf(first), taken)
            assertTrue(taking)
            assertTrue(registry.foregroundHandoffRevision.value > revision)
            assertEquals(ForegroundHandoffSummary(1, 260_000L), summary())
            assertEquals(listOf(second), registry.drainForegroundHandoff(owner, now))
            assertNull(summary())
            assertFalse(allowed(false))
        } finally {
            registry.clearForegroundHandoff(owner)
        }
    }

    @Test
    fun unrelatedOwnersUnknownLeasesAndStaleEpochsCannotOpenTheQueue() {
        store.upsert(grant())
        val claim = request("private-request")
        try {
            add(claim)
            assertEquals(summary(), summary(owner.copy(serverOrigin = owner.normalizedOrigin)))
            assertNull(summary(owner.copy(serverOrigin = "https://elsewhere.test")))
            assertNull(summary(owner.copy(accountIdentity = "another")))
            assertNull(summary(owner.copy(deviceId = "other-device")))
            assertNull(summary(owner.copy(botProfile = "other-bot")))
            assertNull(summary(epoch = 1L))
            val afterRestart = MobileExecutionCoordinator(MobileGrantStore(InMemoryMobileGrantStorage()))
            assertNull(registry.foregroundHandoffSummary(owner, 0L, afterRestart, now))
            assertTrue(registry.drainForegroundHandoff(owner.copy(accountIdentity = "other"), now).isEmpty())
            assertTrue(registry.hasForegroundHandoff(owner))
            store.bumpSessionEpoch(owner)
            assertNull(summary())
            assertTrue(registry.drainForegroundHandoff(owner, now, store.sessionEpochFor(owner)).isEmpty())
        } finally {
            registry.clearForegroundHandoff(owner)
        }
    }

    @Test
    fun leaseRotationDoesNotFenceReplacementAndRevocationNeverReplaysAfterRegrant() {
        store.upsert(grant())
        val first = request("rotate")
        val replacement = first.copy(lease = "b".repeat(32))
        try {
            add(first)
            val revision = registry.foregroundHandoffRevision.value
            add(replacement)
            assertTrue(registry.foregroundHandoffRevision.value > revision)
            assertFalse(foreground.isRequestRevoked(owner, replacement.id, now))
            // The older batch reports late. Its stale lease must not evict the valid replacement.
            val latest = registry.foregroundHandoffRevision.value
            assertNull(registry.enqueueForegroundHandoff(owner, first, source = binding, clockWallMs = { now }))
            assertEquals(latest, registry.foregroundHandoffRevision.value)
            assertEquals(listOf(replacement), registry.drainForegroundHandoff(owner, now))
            add(request("revoked"))
            val added = registry.foregroundHandoffRevision.value
            store.revokeCapability(owner, MobileCapability.CONTACTS, now)
            assertTrue(registry.foregroundHandoffRevision.value > added)
            store.upsert(grant(id = "renewed"))
            assertTrue(foreground.isRequestRevoked(owner, "revoked", now))
            assertNull(summary())
            assertTrue(registry.drainForegroundHandoff(owner, now).isEmpty())
            add(request("explicit-stop"))
            coordinator.recordRevokedFence(owner, listOf("explicit-stop"), now)
            assertFalse(registry.hasForegroundHandoff(owner))
        } finally {
            registry.clearForegroundHandoff(owner)
        }
    }

    @Test
    fun staleHeadDoesNotHideNextItemAndChangingGrantsDuringReceiptLookupStopsIt() {
        store.upsert(grant())
        val first = request("old")
        val next = request("current").copy(expiresAt = 270.0)
        try {
            add(first)
            add(next)
            now = 235_001L
            assertEquals(ForegroundHandoffSummary(1, 270_000L), summary())
            var handoff: HandoffClaimEntry? = null
            val taken = registry.drainForegroundHandoff(owner, now, limit = 1, onAccepted = { handoff = it })
            assertEquals(listOf(next), taken)
            store.revokeCapability(owner, MobileCapability.CONTACTS, now)
            store.upsert(grant(id = "new-grant"))
            assertFalse(requireNotNull(handoff).readyForReservation(now))
            assertTrue(foreground.isRequestRevoked(owner, next.id, now))
            assertFalse(foreground.isRequestRevoked(owner, first.id, now))
        } finally {
            registry.clearForegroundHandoff(owner)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun expiryWithdrawsTheHintWithoutAConsumerAndReleasesSubscriptions() =
        runTest {
            store.upsert(grant())
            val queue = ForegroundHandoffs(1, backgroundScope)
            val claim = request("expires")
            coordinator.registerClaimedLease(owner, claim.id, claim.lease, now)
            val item = HandoffClaimEntry(owner, claim, 0L, binding) { now }
            queue.add(item, binding.sessionEpochProvider) {}
            runCurrent()
            val revision = queue.revision.value
            assertEquals(ForegroundHandoffSummary(1, 235_000L), queue.summary(owner, 0L, foreground, now))
            now = 235_000L
            advanceTimeBy(35_000L)
            runCurrent()
            assertTrue(queue.revision.value > revision)
            assertTrue(queue.take(owner).isEmpty())
            assertTrue(store.runtime.listeners.isEmpty())
            assertTrue(store.runtime.fenceListeners.isEmpty())
            assertFalse(foreground.isRequestRevoked(owner, claim.id, now))
        }

    @Test
    fun replacingAGrantDuringClaimDropsOnlyRequestsForThatCapability() =
        runTest {
            store.upsert(grant())
            store.upsert(grant(MobileCapability.REMINDERS))
            var round = "poll"
            val executed = mutableListOf<String>()
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> {
                        store.revokeCapability(owner, MobileCapability.CONTACTS, now)
                        store.upsert(grant(id = "new-$round"))
                        return listOf(request(round), request("keep-$round").copy(operation = "reminders.list"))
                    }

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        executed += request.id
                        return ConnectorBackgroundExecResult.Completed
                    }
                }
            val live = binding.copy(transport = transport)
            val runtime = ConnectorBackgroundRuntime(live, backgroundScope, clockWallMs = { now })
            try {
                assertEquals(1, runtime.pollOnce())
                assertNull(summary())
                assertTrue(coordinator.isRequestRevoked(owner, round, now))
                round = "wake"
                val payload = ConnectorWakePayload(owner.deviceId, owner.botProfile)
                assertEquals(
                    ConnectorWakeRunResult.Processed(1),
                    MobileConnectorWakeHandler.executeWakePass(payload, live) { now },
                )
                assertNull(summary())
                assertTrue(coordinator.isRequestRevoked(owner, round, now))
                assertEquals(listOf("keep-poll", "keep-wake"), executed)
            } finally {
                runtime.close()
                registry.clearForegroundHandoff(owner)
            }
        }

    @Test
    fun aLaterFirstGrantCannotApplyToAnAlreadyPendingClaim() {
        val snapshot = store.claimGrants(owner, now)
        val claim = request("no-access-at-start")
        store.upsert(grant())
        coordinator.registerClaimedLease(owner, claim.id, claim.lease, now, snapshot.forCapability(MobileCapability.CONTACTS))
        assertFalse(foreground.acceptClaim(owner, claim.id, claim.lease, now))
        assertTrue(foreground.isRequestRevoked(owner, claim.id, now))
    }

    @Test
    fun retryIsExplicitSingleUseAndCannotTakeAReplacementLease() {
        store.upsert(grant())
        val original = request("retry")
        try {
            add(original)
            val ticket = requireNotNull(registry.foregroundHandoffTicket(owner, 0L, foreground, now))
            val attempt = ForegroundHandoffAttempt(ticket) { ticket === registry.foregroundHandoffTicket(owner, 0L, foreground, now) }
            val failure = foregroundHandoffFailure(java.net.UnknownHostException("private"), now)
            var starts = 0
            ticket.failure = failure
            val restored = registry.foregroundHandoffTicket(owner, 0L, foreground, now)
            assertEquals(failure, restored?.failure)
            val notice = failure.notice(failure.waitMs(now, 0L)) { if (attempt.start()) starts++ }
            assertEquals(ForegroundHandoffRetryReason.NETWORK, notice.reason)
            assertEquals(0, starts)
            assertEquals(1, summary()?.count)
            requireNotNull(notice.retry).invoke()
            notice.retry.invoke()
            assertEquals(1, starts)
            val replacement = original.copy(lease = "b".repeat(32))
            add(replacement)
            assertFalse(attempt.stillCurrent())
            assertTrue(registry.drainForegroundHandoff(owner, now, limit = 1, retryTicket = ticket).isEmpty())
            assertEquals(1, summary()?.count)
            val fresh = requireNotNull(registry.foregroundHandoffTicket(owner, 0L, foreground, now))
            assertNull(fresh.failure)
            assertEquals(listOf(replacement), registry.drainForegroundHandoff(owner, now, limit = 1, retryTicket = fresh))
            assertTrue(registry.drainForegroundHandoff(owner, now, retryTicket = fresh).isEmpty())
        } finally {
            registry.clearForegroundHandoff(owner)
        }
    }

    @Test
    fun registerFailureUsesServerWaitAndDoesNotMistakeProtocolProblemsForOffline() {
        val failure = foregroundHandoffFailure(MobileConnectorBusyException(retryAfterMs = 2_001L), now)
        val paused = failure.notice(failure.waitMs(now, 0L)) { error("Not yet") }
        assertEquals(ForegroundHandoffRetryReason.SERVER_BUSY, paused.reason)
        assertEquals(3L, paused.remainingSeconds)
        assertNull(paused.retry)
        assertNull(failure.notice(failure.waitMs(now + 2_001L, 100L)) { error("Still waiting") }.retry)
        assertEquals(0L, failure.notice(failure.waitMs(now + 2_001L, 0L)) {}.remainingSeconds)
        assertEquals(ForegroundHandoffRetryReason.LOGIN, foregroundHandoffFailure(MobileDeviceTokenRequiredException(), now).reason)
        assertEquals(ForegroundHandoffRetryReason.ACCESS, foregroundHandoffFailure(MobileDeviceTokenRejectedException(), now).reason)
        assertEquals(
            ForegroundHandoffRetryReason.UNAVAILABLE,
            foregroundHandoffFailure(MobileConnectorMalformedResponseException("private"), now).reason,
        )
    }

    @Test
    fun interruptedVisitsDiscardClicksBeforeLaunchAndWhileRegistering() =
        runTest {
            val recomposer = Recomposer(coroutineContext)
            val applier =
                object : AbstractApplier<Unit>(Unit) {
                    override fun insertBottomUp(
                        index: Int,
                        instance: Unit,
                    ) {}

                    override fun insertTopDown(
                        index: Int,
                        instance: Unit,
                    ) {}

                    override fun move(
                        from: Int,
                        to: Int,
                        count: Int,
                    ) {}

                    override fun remove(
                        index: Int,
                        count: Int,
                    ) {}

                    override fun onClear() {}
                }
            val surface = Composition(applier, recomposer)
            try {
                lateinit var visit: ForegroundHandoffRetryWindow

                fun display(
                    running: Boolean = true,
                    privateChat: Boolean = true,
                    resumed: Boolean = true,
                    unlocked: Boolean = true,
                    takeover: Boolean = false,
                    receipt: Boolean = false,
                ) {
                    surface.setContent {
                        visit = rememberForegroundHandoffRetryWindow(running, privateChat, resumed, unlocked, takeover, receipt)
                    }
                }
                val interruptions =
                    listOf<() -> Unit>(
                        { display(takeover = true) },
                        { display(privateChat = false) },
                        { display(resumed = false) },
                        { display(unlocked = false) },
                        { display(receipt = true) },
                        { display(running = false) },
                    )
                val problem = ForegroundHandoffFailure(ForegroundHandoffRetryReason.NETWORK, 0L)
                display()
                for (interrupt in interruptions) {
                    val ticket = ForegroundHandoffTicket()
                    val previous = visit
                    assertTrue(previous.request(ticket, problem) { true })
                    display()
                    assertTrue(visit === previous)
                    interrupt()
                    assertFalse(visit.request(ticket, problem) { true })
                    display()
                    assertNull(previous.take())
                    assertNull(visit.take())
                    assertFalse(previous.request(ticket, problem) { true })
                    assertTrue(ticket.failure === problem)
                    assertTrue(visit.request(ticket, problem) { true })
                    val registering = requireNotNull(visit.take())
                    assertTrue(registering.start())
                    assertNull(visit.take())
                    interrupt()
                    display()
                    assertFalse(registering.stillCurrent())
                    assertNull(visit.take())
                }
            } finally {
                surface.dispose()
                recomposer.close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pendingPostBackoffDisablesTheVisibleButtonAndNeverRestartsTheListener() =
        runTest {
            val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI))
            val services = ServiceAvailability(routes = routes, elapsed = { testScheduler.currentTime })
            val problem = ForegroundHandoffFailure(ForegroundHandoffRetryReason.NETWORK, 0L)
            val pending = "/api/plugins/hermes-mobile-app-connector/devices/device/pending"
            val poll = services.rest(pending, "POST", owner.botProfile)
            val visit = ForegroundHandoffRetryWindow(true)
            val ticket = ForegroundHandoffTicket()
            lateinit var notice: ForegroundHandoffRetry
            backgroundScope.launch {
                services.observeHandoffWaitMs(owner, problem) { testScheduler.currentTime }.collect { wait ->
                    notice = problem.notice(wait) { visit.request(ticket, problem) { services.handoffWaitMs(owner) == 0L } }
                }
            }
            runCurrent()
            val stale = requireNotNull(notice.retry)
            services.begin(services.rest(pending, "GET", owner.botProfile)).failure(ServiceIssue.SERVER, 20_000L)
            services.begin(services.rest(pending, "POST", "other")).failure(ServiceIssue.RATE_LIMITED, 20_000L)
            services
                .begin(
                    services.rest(pending.replace("device/", "other/"), "POST", owner.botProfile),
                ).failure(ServiceIssue.SERVER, 20_000L)
            runCurrent()
            assertEquals(0L, services.handoffWaitMs(owner))
            services.begin(poll).failure(ServiceIssue.SERVER, 4_501L)
            stale()
            assertNull(visit.take())
            runCurrent()
            assertEquals(5L, notice.remainingSeconds)
            assertNull(notice.retry)
            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(3L, notice.remainingSeconds)
            assertFalse(services.mayRead(poll))
            advanceTimeBy(2_501L)
            runCurrent()
            assertTrue(services.mayRead(poll))
            assertEquals(0L, notice.remainingSeconds)
            assertNull(visit.take())
            requireNotNull(notice.retry).invoke()
            val clicked = requireNotNull(visit.take())
            services.begin(services.mobileSetupTarget()).failure(ServiceIssue.RATE_LIMITED, 7_000L)
            assertFalse(clicked.start())
            runCurrent()
            assertNull(notice.retry)
            assertEquals(7L, notice.remainingSeconds)
        }

    @Test
    fun retryUsesTheLongestSharedWaitButAllowsTokenRenewal() {
        val services = ServiceAvailability(loopback = true, elapsed = { now })
        val device = "/api/plugins/hermes-mobile-app-connector/devices/device"
        val post = services.rest("$device/pending", "POST", owner.botProfile)
        services.begin(post).failure(ServiceIssue.PERMISSION)
        assertEquals(0L, services.handoffWaitMs(owner))
        services.forget(post)
        services.begin(post).failure(ServiceIssue.TIMEOUT)
        assertEquals(3_000L, services.handoffWaitMs(owner))
        services.begin(services.rest(device, "PUT", owner.botProfile)).failure(ServiceIssue.SERVER, 8_000L)
        services.begin(services.rest("/api/profiles")).failure(ServiceIssue.RATE_LIMITED, 4_000L)
        services.begin(services.rest("/api/profiles/active")).failure(ServiceIssue.SERVER, 6_000L)
        assertEquals(8_000L, services.handoffWaitMs(owner))
        now += 8_000L
        assertEquals(0L, services.handoffWaitMs(owner))
    }

    @Test
    fun maximalDelaysDoNotWrapAtEitherEndOfTheElapsedClock() {
        val busy = MobileConnectorBusyException(retryAfterMs = Long.MAX_VALUE)
        val beforeZero = foregroundHandoffFailure(busy, -100L)
        assertEquals(Long.MAX_VALUE, beforeZero.waitMs(-100L, 0L))
        assertEquals(Long.MAX_VALUE - 100L, beforeZero.waitMs(0L, 0L))
        val late = foregroundHandoffFailure(busy, Long.MAX_VALUE - 12L)
        assertEquals(12L, late.waitMs(Long.MAX_VALUE - 12L, 0L))
        assertEquals(0L, late.waitMs(Long.MAX_VALUE, 0L))
        val absolute = ForegroundHandoffFailure(ForegroundHandoffRetryReason.SERVER_BUSY, Long.MAX_VALUE)
        val wait = absolute.waitMs(-1L, 0L)
        assertEquals(Long.MAX_VALUE, wait)
        assertEquals(1L + (Long.MAX_VALUE - 1L) / 1_000L, absolute.notice(wait) {}.remainingSeconds)
        assertNull(absolute.notice(wait) {}.retry)
        assertEquals(0L, ForegroundHandoffFailure(ForegroundHandoffRetryReason.NETWORK, Long.MIN_VALUE).waitMs(1L, 0L))
    }
}
