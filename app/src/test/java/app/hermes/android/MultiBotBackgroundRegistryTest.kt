package app.hermes.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class MultiBotBackgroundRegistryTest {
    private val baseWallMs = 1_700_000_000_000L

    private val botA =
        MobileGrantSubject(
            serverOrigin = "https://hermes.example.com",
            accountIdentity = "acct-1",
            deviceId = "dev_phone_a",
            botProfile = "bot-a",
        )

    private val botB =
        MobileGrantSubject(
            serverOrigin = "https://hermes.example.com",
            accountIdentity = "acct-1",
            deviceId = "dev_phone_b",
            botProfile = "bot-b",
        )

    private class FakePhoneLock(
        initialUnlocked: Boolean = true,
    ) : PhoneLock {
        @Volatile
        var isUnlocked: Boolean = initialUnlocked
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable {
            listeners.add(onLock)
            return AutoCloseable { listeners.remove(onLock) }
        }
    }

    private fun noopTransport(): ConnectorBackgroundTransport =
        object : ConnectorBackgroundTransport {
            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

            override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

            override suspend fun executeAndSubmit(
                request: MobileClaimedRequest,
                screenUnlocked: Boolean,
            ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
        }

    private fun grantFor(
        subject: MobileGrantSubject,
        id: String,
        capability: MobileCapability,
        calendarIds: Set<String> = emptySet(),
        allReminders: Boolean = false,
        allowBackground: Boolean = true,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = id,
            subject = subject,
            capability = capability,
            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
            dataScope =
                MobileDataScope(
                    calendarIds = calendarIds,
                    allReminders = allReminders,
                    allCalendars = false,
                ),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
            allowBackground = allowBackground,
            allowScreenLocked = false,
            createdAtWallMs = baseWallMs - 1_000L,
        )

    private fun claimedRequestFor(
        subject: MobileGrantSubject,
        id: String,
        operation: String,
    ): MobileClaimedRequest =
        MobileClaimedRequest(
            id = id,
            profile = subject.botProfile,
            deviceId = subject.deviceId,
            operation = operation,
            arguments = JSONObject(),
            status = "running",
            createdAt = baseWallMs / 1_000.0,
            expiresAt = (baseWallMs / 1_000.0) + 300.0,
            lease = "a".repeat(32),
        )

    private fun newBinding(
        subject: MobileGrantSubject,
        store: MobileGrantStore,
        coordinator: MobileExecutionCoordinator,
        lock: PhoneLock,
        transport: ConnectorBackgroundTransport = noopTransport(),
        availableCalendars: Set<String> = emptySet(),
        writableCalendars: Set<String> = emptySet(),
        isRegistrationActive: () -> Boolean = { true },
        isPaused: () -> Boolean = { false },
    ): ConnectorBackgroundBinding =
        ConnectorBackgroundBinding(
            subject = subject,
            deviceId = subject.deviceId,
            store = store,
            coordinator = coordinator,
            transport = transport,
            phoneLock = lock,
            availableCalendarIds = { availableCalendars },
            writableCalendarIds = { writableCalendars },
            isRegistrationActive = isRegistrationActive,
            isPaused = isPaused,
        )

    @Test
    fun botBNonDestructiveAttachAndRestoreDoNotDisplaceActiveOrRunningBotA() =
        runTest {
            val storage = InMemoryMobileGrantStorage()
            val store = MobileGrantStore(storage) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val staleBotBMetaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botA, "ga-cal", MobileCapability.CALENDAR, calendarIds = setOf("cal-a")))
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))

            val bindingA =
                newBinding(
                    subject = botA,
                    store = store,
                    coordinator = coordinator,
                    lock = lock,
                    availableCalendars = setOf("cal-a"),
                    writableCalendars = setOf("cal-a"),
                )
            val bindingB = newBinding(subject = botB, store = store, coordinator = coordinator, lock = lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
            val metaA = ConnectorPersistedBindingMeta.fromSubject(botA, botA.deviceId)
            val metaB = ConnectorPersistedBindingMeta.fromSubject(botB, botB.deviceId)

            try {
                // Case 1: Bot A holds an active binding even before its runtime starts.
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                val seqA = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
                assertTrue(MobileConnectorBackgroundRegistry.isSlotHeldByAnother(botB))
                assertFalse(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))
                assertSame(bindingA, MobileConnectorBackgroundRegistry.currentBinding())
                assertEquals(metaA, metaStore.load())
                assertEquals(seqA to botA, MobileConnectorBackgroundRegistry.latestStartState())

                // Case 2: Bot A is active AND running; Bot B tries attachBindingIfSlotAvailable and metadata refresh.
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                assertTrue(MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(botA))
                assertFalse(MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(botB))
                assertEquals(botA, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)

                assertFalse(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))
                assertFalse(
                    MobileConnectorBackgroundRegistry.refreshMetadataIfSameBinding(
                        subject = botB,
                        deviceId = botB.deviceId,
                        store = store,
                        metadataStore = metaStore,
                    ),
                )

                // Even if a stale disk metadata entry names Bot B, cold-start restore must not kill Bot A.
                assertTrue(staleBotBMetaStore.save(metaB))
                assertNull(
                    MobileConnectorBackgroundRegistry.restoreBindingFromPersistedMeta(
                        metadataStore = staleBotBMetaStore,
                        grantStore = store,
                        accountOrigin = botB.normalizedOrigin,
                        accountIdentity = botB.accountIdentity,
                        registrationWithdrawnOrPending = false,
                        deviceBindingResolver = { MobileBinding(botB.deviceId, "t".repeat(40)) },
                        phoneLock = lock,
                        transportBuilder = { _, _, _, _, _ -> noopTransport() },
                        expectedDeviceId = botB.deviceId,
                        expectedProfile = botB.botProfile,
                        clockWallMs = { baseWallMs },
                    ),
                )

                // Bot A's binding, running runtime, persisted metadata, and start intents remain completely untouched.
                assertSame(bindingA, MobileConnectorBackgroundRegistry.currentBinding())
                assertTrue(runtimeA.isRunning)
                assertTrue(MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(botA))
                assertEquals(botA, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(metaA, metaStore.load())
                assertEquals(seqA to botA, MobileConnectorBackgroundRegistry.latestStartState())
            } finally {
                runtimeA.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun botBGrantsAndWireRegistrationStayStrictlyIsolatedFromBotA() =
        runTest {
            val sharedStorage = InMemoryMobileGrantStorage()
            val store = MobileGrantStore(sharedStorage) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)

            store.upsert(grantFor(botA, "ga-cal", MobileCapability.CALENDAR, calendarIds = setOf("cal-a")))
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))
            val fgOnlyBotC = botB.copy(deviceId = "dev_phone_c", botProfile = "bot-c")
            store.upsert(
                grantFor(
                    fgOnlyBotC,
                    "gc-fg",
                    MobileCapability.CALENDAR,
                    calendarIds = setOf("cal-c"),
                    allowBackground = false,
                ),
            )

            val bindingA =
                newBinding(
                    subject = botA,
                    store = store,
                    coordinator = coordinator,
                    lock = lock,
                    availableCalendars = setOf("cal-a", "cal-c"),
                    writableCalendars = setOf("cal-a", "cal-c"),
                )
            val bindingB =
                newBinding(
                    subject = botB,
                    store = store,
                    coordinator = coordinator,
                    lock = lock,
                    availableCalendars = setOf("cal-a", "cal-c"),
                    writableCalendars = setOf("cal-a", "cal-c"),
                )
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })

            try {
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)

                // Bot B cannot steal Bot A's active background slot, and its own isolated grants stay intact.
                assertFalse(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))

                assertEquals(listOf("ga-cal"), store.activeGrantsFor(botA).map { it.grantId })
                assertEquals(listOf("gb-rem"), store.activeGrantsFor(botB).map { it.grantId })
                assertEquals(listOf("gc-fg"), store.activeGrantsFor(fgOnlyBotC).map { it.grantId })

                val eligibilityA =
                    evaluateConnectorBackgroundEligibility(
                        store = store,
                        subject = botA,
                        screenUnlocked = true,
                        nowWallMs = baseWallMs,
                        availableCalendarIds = setOf("cal-a", "cal-c"),
                        writableCalendarIds = setOf("cal-a", "cal-c"),
                    )
                val eligibilityB =
                    evaluateConnectorBackgroundEligibility(
                        store = store,
                        subject = botB,
                        screenUnlocked = true,
                        nowWallMs = baseWallMs,
                        availableCalendarIds = setOf("cal-a", "cal-c"),
                        writableCalendarIds = setOf("cal-a", "cal-c"),
                    )
                val eligibilityC =
                    evaluateConnectorBackgroundEligibility(
                        store = store,
                        subject = fgOnlyBotC,
                        screenUnlocked = true,
                        nowWallMs = baseWallMs,
                        availableCalendarIds = setOf("cal-a", "cal-c"),
                        writableCalendarIds = setOf("cal-a", "cal-c"),
                    )

                assertEquals(setOf(MobileCapability.CALENDAR), eligibilityA.eligibleCapabilities)
                assertTrue(eligibilityA.wireRegistration.grants.all { it.startsWith("calendar.") })
                assertEquals(setOf(MobileCapability.REMINDERS), eligibilityB.eligibleCapabilities)
                assertEquals(
                    setOf("reminders.read", "reminders.write", "alarms.manage"),
                    eligibilityB.wireRegistration.grants,
                )
                assertTrue(eligibilityB.wireRegistration.grants.none { it.startsWith("calendar.") })
                assertFalse(eligibilityC.canRunInBackground)
                assertTrue(eligibilityC.eligibleCapabilities.isEmpty())
            } finally {
                runtimeA.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun sameBotARefreshAndReattachUpdatesCleanlyWithoutInvalidatingOwnStartIntent() =
        runTest {
            val storageA1 = InMemoryMobileGrantStorage()
            val storageA2 = InMemoryMobileGrantStorage()
            val storeA1 = MobileGrantStore(storageA1) { baseWallMs }
            val storeA2 = MobileGrantStore(storageA2) { baseWallMs }
            val coordinatorA1 = MobileExecutionCoordinator(storeA1) { baseWallMs }
            val coordinatorA2 = MobileExecutionCoordinator(storeA2) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)

            storeA1.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            storeA2.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            val bindingA1 = newBinding(subject = botA, store = storeA1, coordinator = coordinatorA1, lock = lock)
            val bindingA2 = newBinding(subject = botA, store = storeA2, coordinator = coordinatorA2, lock = lock)
            val runtimeA1 = ConnectorBackgroundRuntime(bindingA1, backgroundScope, clockWallMs = { baseWallMs })
            val runtimeA2 = ConnectorBackgroundRuntime(bindingA2, backgroundScope, clockWallMs = { baseWallMs })
            val metaA = ConnectorPersistedBindingMeta.fromSubject(botA, botA.deviceId)

            try {
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA1, metadataStore = metaStore))
                assertTrue(runtimeA1.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA1)
                val seqA = MobileConnectorBackgroundRegistry.beginStartIntent(botA)

                // Same backing store: fast-path metadata refresh keeps existing binding & running runtime.
                assertFalse(MobileConnectorBackgroundRegistry.isSlotHeldByAnother(botA))
                assertTrue(
                    MobileConnectorBackgroundRegistry.refreshMetadataIfSameBinding(
                        subject = botA,
                        deviceId = botA.deviceId,
                        store = storeA1,
                        metadataStore = metaStore,
                    ),
                )
                assertSame(bindingA1, MobileConnectorBackgroundRegistry.currentBinding())
                assertTrue(runtimeA1.isRunning)
                assertEquals(metaA, metaStore.load())

                // Different backing store instance: fast-path declines so caller re-attaches cleanly.
                assertFalse(
                    MobileConnectorBackgroundRegistry.refreshMetadataIfSameBinding(
                        subject = botA,
                        deviceId = botA.deviceId,
                        store = storeA2,
                        metadataStore = metaStore,
                    ),
                )
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA2, metadataStore = metaStore))
                assertSame(bindingA2, MobileConnectorBackgroundRegistry.currentBinding())
                assertFalse(runtimeA1.isRunning)
                assertEquals(metaA, metaStore.load())
                assertEquals(seqA to botA, MobileConnectorBackgroundRegistry.latestStartState())

                assertTrue(runtimeA2.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA2)
                assertTrue(runtimeA2.isRunning)
                assertEquals(botA, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
            } finally {
                runtimeA1.close()
                runtimeA2.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun pausingOrClearingBotAStopsOnlyBotAPreservesBotBAndFreesSlot() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)

            store.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))

            val bindingA = newBinding(subject = botA, store = store, coordinator = coordinator, lock = lock)
            val bindingB = newBinding(subject = botB, store = store, coordinator = coordinator, lock = lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
            val runtimeB = ConnectorBackgroundRuntime(bindingB, backgroundScope, clockWallMs = { baseWallMs })
            val metaA = ConnectorPersistedBindingMeta.fromSubject(botA, botA.deviceId)
            val metaB = ConnectorPersistedBindingMeta.fromSubject(botB, botB.deviceId)

            try {
                // 1. Pause Bot A (clearPersisted = false): stops Bot A, preserves Bot A meta & Bot B grants/handoff, frees slot.
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                val epochABeforePause = store.sessionEpochFor(botA)
                val epochBBeforePause = store.sessionEpochFor(botB)
                val reqB = claimedRequestFor(botB, "req-b-1", "reminders.list")
                MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(botB, reqB, claimedSessionEpoch = epochBBeforePause)

                MobileConnectorBackgroundRegistry.clearBinding(subject = botA, metadataStore = metaStore, clearPersisted = false)

                assertFalse(runtimeA.isRunning)
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(metaA, metaStore.load())
                assertTrue(store.sessionEpochFor(botA) > epochABeforePause)
                assertEquals(epochBBeforePause, store.sessionEpochFor(botB))
                assertEquals(listOf("gb-rem"), store.activeGrantsFor(botB).map { it.grantId })
                assertEquals(
                    listOf("req-b-1"),
                    MobileConnectorBackgroundRegistry.drainForegroundHandoff(botB, nowWallMs = baseWallMs).map { it.id },
                )

                // Slot is now free: Bot B activates cleanly without touching Bot A's grants.
                assertFalse(MobileConnectorBackgroundRegistry.isSlotHeldByAnother(botB))
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))
                val seqB = MobileConnectorBackgroundRegistry.beginStartIntent(botB)
                assertTrue(runtimeB.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeB)
                assertEquals(metaB, metaStore.load())
                assertEquals(botB, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(listOf("ga-rem"), store.activeGrantsFor(botA).map { it.grantId })

                // 2. Clearing Bot A while Bot B owns the slot must not touch Bot B's runtime, metadata, epoch, or start intent.
                val epochBOwned = store.sessionEpochFor(botB)
                val reqB2 = claimedRequestFor(botB, "req-b-2", "reminders.list")
                MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(botB, reqB2, claimedSessionEpoch = epochBOwned)

                MobileConnectorBackgroundRegistry.clearBinding(subject = botA, metadataStore = metaStore, clearPersisted = true)

                assertSame(bindingB, MobileConnectorBackgroundRegistry.currentBinding())
                assertTrue(runtimeB.isRunning)
                assertEquals(botB, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(metaB, metaStore.load())
                assertEquals(epochBOwned, store.sessionEpochFor(botB))
                assertEquals(seqB to botB, MobileConnectorBackgroundRegistry.latestStartState())
                assertTrue(
                    shouldApplyConnectorBgStart(
                        intentOrigin = botB.normalizedOrigin,
                        intentAccountIdentity = botB.accountIdentity,
                        intentDeviceId = botB.deviceId,
                        intentBotProfile = botB.botProfile,
                        intentStartSequence = seqB,
                        intentSessionEpoch = epochBOwned,
                        binding = bindingB,
                        expectedLatestSubject = MobileConnectorBackgroundRegistry.latestStartState().second,
                        latestStartSequence = MobileConnectorBackgroundRegistry.latestStartState().first,
                    ),
                )
                assertEquals(
                    listOf("req-b-2"),
                    MobileConnectorBackgroundRegistry.drainForegroundHandoff(botB, nowWallMs = baseWallMs).map { it.id },
                )

                // 3. Clearing Bot B (revoke/clearPersisted = true) clears Bot B metadata and preserves Bot A's grants.
                MobileConnectorBackgroundRegistry.clearBinding(subject = botB, metadataStore = metaStore, clearPersisted = true)
                assertFalse(runtimeB.isRunning)
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(metaStore.load())
                assertEquals(listOf("ga-rem"), store.activeGrantsFor(botA).map { it.grantId })
            } finally {
                runtimeA.close()
                runtimeB.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun inactiveStoppedBotAFreesSlotWhileStillRunningOtherBotIsProtected() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))

            val botAActive = AtomicBoolean(true)
            val bindingA =
                newBinding(
                    subject = botA,
                    store = store,
                    coordinator = coordinator,
                    lock = lock,
                    isRegistrationActive = { botAActive.get() },
                )
            val bindingB = newBinding(subject = botB, store = store, coordinator = coordinator, lock = lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })

            try {
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)

                // Even if bindingA.current just flipped false while runtimeA has not finished closing, do not kill runtimeA.
                botAActive.set(false)
                assertTrue(MobileConnectorBackgroundRegistry.isSlotHeldByAnother(botB))
                assertFalse(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))
                assertTrue(runtimeA.isRunning)

                // Once runtimeA stops and bindingA is no longer current, Bot B cleanly acquires the freed slot.
                runtimeA.close()
                assertFalse(MobileConnectorBackgroundRegistry.isSlotHeldByAnother(botB))
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))
                assertSame(bindingB, MobileConnectorBackgroundRegistry.currentBinding())
                assertEquals(ConnectorPersistedBindingMeta.fromSubject(botB, botB.deviceId), metaStore.load())
            } finally {
                runtimeA.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun invalidateStartIntentsOnlyBumpsSequenceForMatchingOrGlobalTarget() {
        val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
        try {
            val seqA = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
            MobileConnectorBackgroundRegistry.invalidateStartIntents(botB)
            assertEquals(seqA to botA, MobileConnectorBackgroundRegistry.latestStartState())

            MobileConnectorBackgroundRegistry.invalidateStartIntents(botA)
            val (afterMatchSeq, afterMatchTarget) = MobileConnectorBackgroundRegistry.latestStartState()
            assertTrue(afterMatchSeq > seqA)
            assertNull(afterMatchTarget)

            val seqB = MobileConnectorBackgroundRegistry.beginStartIntent(botB)
            MobileConnectorBackgroundRegistry.clearBinding(subject = null, metadataStore = metaStore)
            val (afterGlobalSeq, afterGlobalTarget) = MobileConnectorBackgroundRegistry.latestStartState()
            assertTrue(afterGlobalSeq > seqB)
            assertNull(afterGlobalTarget)
        } finally {
            MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
            MobileConnectorBackgroundRegistry.clearForegroundHandoff()
            MobileConnectorBackgroundRegistry.invalidateStartIntents()
        }
    }
}
