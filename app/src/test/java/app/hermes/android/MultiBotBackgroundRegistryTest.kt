package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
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

    @Test
    fun multiBotAwarenessCopyAndExplicitSwitchPreserveBothBotsWithoutMerging() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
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
            val runtimeB = ConnectorBackgroundRuntime(bindingB, backgroundScope, clockWallMs = { baseWallMs })
            val metaA = ConnectorPersistedBindingMeta.fromSubject(botA, botA.deviceId)
            val metaB = ConnectorPersistedBindingMeta.fromSubject(botB, botB.deviceId)
            var stopServiceCalls = 0

            try {
                // Bot A owns and runs the single background slot.
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)

                // Bot B saves persistent background rules: awareness & copy must stay honest.
                val awarenessB =
                    resolveMobileBackgroundAwareness(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        otherBgState = BackgroundHolderRuntimeState.RUNNING,
                    )
                assertEquals(BotBackgroundSlotState.HELD_BY_OTHER, awarenessB.slotState)
                assertEquals("bot-a", awarenessB.otherBgProfile)
                assertEquals(BackgroundHolderRuntimeState.RUNNING, awarenessB.otherBgState)

                val stateB =
                    formatMobileStateSummary(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        availability = SharingAvailability.Ready,
                        otherBgState = BackgroundHolderRuntimeState.RUNNING,
                    )
                assertTrue(stateB.contains("bot-a"))
                assertTrue(stateB.contains("当前未接收"))
                assertTrue(stateB.contains("正在后台接收"))
                assertFalse(stateB.contains("槽位"))
                assertFalse(stateB.contains("确认运行"))

                val capsB =
                    formatMobileCapabilitiesSummary(
                        paired = true,
                        activeCapabilityLabels = listOf("提醒"),
                        grantedFolderCount = 0,
                        awareness = awarenessB,
                    )
                assertTrue(capsB.contains("已保存规则"))
                assertTrue(capsB.contains("当前未接收"))

                val noticeBWithSwitch = formatPersistentBackgroundNotice(awarenessB, canSwitchBackground = true)
                assertTrue(noticeBWithSwitch.contains("bot-a"))
                assertTrue(noticeBWithSwitch.contains("不会自动接管"))
                assertFalse(noticeBWithSwitch.contains("请返回手机共享页"))
                assertFalse(noticeBWithSwitch.contains("离开当前私聊后仍"))

                val noticeBWithoutSwitch = formatPersistentBackgroundNotice(awarenessB, canSwitchBackground = false)
                assertTrue(noticeBWithoutSwitch.contains("不会自动接管"))
                assertFalse(noticeBWithoutSwitch.contains("请返回手机共享页"))
                assertFalse(noticeBWithoutSwitch.contains("离开当前私聊后仍"))

                val resumeWithBtn =
                    formatResumeWhileOtherRunningStatus(
                        "bot-a",
                        switchButtonVisible = true,
                        otherState = BackgroundHolderRuntimeState.RUNNING,
                    )
                assertTrue(resumeWithBtn.contains("正在后台接收"))
                assertTrue(resumeWithBtn.contains("尚未开始接收"))
                assertFalse(resumeWithBtn.contains("下方按钮"))
                val resumeWithoutBtn =
                    formatResumeWhileOtherRunningStatus(
                        "bot-a",
                        switchButtonVisible = false,
                        otherState = BackgroundHolderRuntimeState.RUNNING,
                    )
                assertTrue(resumeWithoutBtn.contains("正在后台接收"))
                assertFalse(resumeWithoutBtn.contains("下方按钮"))

                val refusedResume = formatBackgroundStartRefusedStatus()
                assertTrue(refusedResume.contains("启动失败"))
                assertTrue(refusedResume.contains("未在后台接收"))

                val activeSelfNotice =
                    formatPersistentBackgroundNotice(
                        MobileBackgroundAwareness(BotBackgroundSlotState.ACTIVE_SELF),
                        canSwitchBackground = false,
                    )
                assertTrue(activeSelfNotice.contains("当前由本 Bot 在后台接收"))

                val notRunningNotice =
                    formatPersistentBackgroundNotice(
                        MobileBackgroundAwareness(BotBackgroundSlotState.READY_NOT_RUNNING),
                        canSwitchBackground = false,
                    )
                assertTrue(notRunningNotice.contains("当前尚未开始接收"))
                assertFalse(notRunningNotice.contains("离开当前私聊后仍"))

                val pausedNotice =
                    formatPersistentBackgroundNotice(
                        MobileBackgroundAwareness(BotBackgroundSlotState.PAUSED_SELF),
                        canSwitchBackground = false,
                    )
                assertTrue(pausedNotice.contains("当前已暂停接收"))
                assertFalse(pausedNotice.contains("离开当前私聊后仍"))

                // Ineligible target (locked without allowScreenLocked) must NOT stop Bot A.
                val ineligible =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = false,
                        metadataStore = metaStore,
                        onStopService = { stopServiceCalls++ },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, ineligible.outcome)
                assertFalse(ineligible.attached)
                assertFalse(ineligible.stoppedPrevious)
                assertEquals(0, stopServiceCalls)
                assertTrue(runtimeA.isRunning)
                assertSame(bindingA, MobileConnectorBackgroundRegistry.currentBinding())
                assertEquals(metaA, metaStore.load())
                assertTrue(formatBackgroundSwitchResultStatus(ineligible, "bot-a").contains("未停止「bot-a」"))

                // Unexpected holder mismatch must NOT stop Bot A.
                val botC = botA.copy(deviceId = "dev_phone_c", botProfile = "bot-c")
                val wrongHolder =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botC,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopServiceCalls++ },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.HELD_BY_OTHER_BOT, wrongHolder.outcome)
                assertFalse(wrongHolder.attached)
                assertEquals("bot-a", wrongHolder.previousHolderProfile)
                assertFalse(wrongHolder.stoppedPrevious)
                assertEquals(0, stopServiceCalls)
                assertTrue(runtimeA.isRunning)

                // If startTarget fails after stopping Bot A, report START_REFUSED honestly while keeping A's grants.
                val refusedStart =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopServiceCalls++ },
                        startTarget = { false },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, refusedStart.outcome)
                assertTrue(refusedStart.attached)
                assertTrue(refusedStart.stoppedPrevious)
                assertFalse(refusedStart.startRequested)
                assertFalse(refusedStart.saveFailed)
                assertEquals(1, stopServiceCalls)
                assertFalse(runtimeA.isRunning)
                assertSame(bindingB, MobileConnectorBackgroundRegistry.currentBinding())
                assertEquals(metaB, metaStore.load())
                assertEquals(listOf("ga-cal"), store.activeGrantsFor(botA).map { it.grantId })
                assertEquals(listOf("gb-rem"), store.activeGrantsFor(botB).map { it.grantId })
                val refusedSwitchText = formatBackgroundSwitchResultStatus(refusedStart, "bot-a")
                assertTrue(refusedSwitchText.contains("已停止「bot-a」"))
                assertTrue(refusedSwitchText.contains("启动失败"))
                assertTrue(refusedSwitchText.contains("未在后台接收"))

                // Restore Bot A runtime, then execute a successful explicit switch A -> B -> A.
                MobileConnectorBackgroundRegistry.clearBinding(subject = botB, metadataStore = metaStore, clearPersisted = false)
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                val runtimeA2 = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
                try {
                    assertTrue(runtimeA2.start())
                    MobileConnectorBackgroundRegistry.attachRuntime(runtimeA2)

                    val switchedToB =
                        switchBackgroundReceiverSlot(
                            targetBinding = bindingB,
                            expectedPreviousHolder = botA,
                            screenUnlocked = true,
                            metadataStore = metaStore,
                            onStopService = { stopServiceCalls++ },
                            startTarget = { true },
                            nowWallMs = baseWallMs,
                        )
                    assertEquals(BackgroundSlotOutcome.ACQUIRED, switchedToB.outcome)
                    assertTrue(switchedToB.attached)
                    assertTrue(switchedToB.startRequested)
                    assertTrue(switchedToB.stoppedPrevious)
                    assertEquals("bot-a", switchedToB.previousHolderProfile)
                    assertFalse(runtimeA2.isRunning)
                    assertSame(bindingB, MobileConnectorBackgroundRegistry.currentBinding())
                    assertEquals(metaB, metaStore.load())
                    assertEquals(listOf("ga-cal"), store.activeGrantsFor(botA).map { it.grantId })
                    assertEquals(listOf("gb-rem"), store.activeGrantsFor(botB).map { it.grantId })
                    val switchToBText = formatBackgroundSwitchResultStatus(switchedToB, "bot-a")
                    assertTrue(switchToBText.contains("已停止「bot-a」"))
                    assertTrue(switchToBText.contains("正在启动本 Bot"))
                    assertFalse(switchToBText.contains("已切换到本 Bot 后台接收"))
                    assertFalse(switchToBText.contains("槽位"))
                    assertFalse(switchToBText.contains("确认运行"))

                    assertTrue(runtimeB.start())
                    MobileConnectorBackgroundRegistry.attachRuntime(runtimeB)

                    // Switch back B -> A: Bot B's runtime stops cleanly, grants stay isolated, Bot A resumes.
                    val switchedBackToA =
                        switchBackgroundReceiverSlot(
                            targetBinding = bindingA,
                            expectedPreviousHolder = botB,
                            screenUnlocked = true,
                            metadataStore = metaStore,
                            onStopService = { stopServiceCalls++ },
                            startTarget = { true },
                            nowWallMs = baseWallMs,
                        )
                    assertEquals(BackgroundSlotOutcome.ACQUIRED, switchedBackToA.outcome)
                    assertTrue(switchedBackToA.attached)
                    assertTrue(switchedBackToA.startRequested)
                    assertTrue(switchedBackToA.stoppedPrevious)
                    assertEquals("bot-b", switchedBackToA.previousHolderProfile)
                    assertFalse(runtimeB.isRunning)
                    assertSame(bindingA, MobileConnectorBackgroundRegistry.currentBinding())
                    assertEquals(metaA, metaStore.load())
                    assertEquals(listOf("ga-cal"), store.activeGrantsFor(botA).map { it.grantId })
                    assertEquals(listOf("gb-rem"), store.activeGrantsFor(botB).map { it.grantId })
                } finally {
                    runtimeA2.close()
                }
            } finally {
                runtimeA.close()
                runtimeB.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun freeSlotStartRefusedReportsAttachedWithoutClaimingIneligible() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))
            val bindingB = newBinding(subject = botB, store = store, coordinator = coordinator, lock = lock)
            var stopServiceCalls = 0

            try {
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                val result =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = null,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopServiceCalls++ },
                        startTarget = { false },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, result.outcome)
                assertTrue(result.attached)
                assertFalse(result.startRequested)
                assertFalse(result.stoppedPrevious)
                assertEquals(0, stopServiceCalls)
                assertSame(bindingB, MobileConnectorBackgroundRegistry.currentBinding())
                assertEquals(
                    "本 Bot 启动失败，当前未在后台接收。",
                    formatBackgroundSwitchResultStatus(result, null),
                )
            } finally {
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun boundButNotRunningBotAndStartRequestedStateNeverReportAsRunningOrReceiving() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            val bindingA = newBinding(subject = botA, store = store, coordinator = coordinator, lock = lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })

            try {
                // Bound idle Bot A: activeRuntimeSubject and pendingStartSubject are both null.
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)

                val selfIdleState =
                    resolveSubjectBackgroundState(
                        subject = botA,
                        activeRuntimeSubject = MobileConnectorBackgroundRegistry.activeRuntimeSubject.value,
                        pendingStartSubject = MobileConnectorBackgroundRegistry.pendingStartSubject.value,
                        currentBindingSubject = MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { it.current }?.subject,
                    )
                assertEquals(BackgroundHolderRuntimeState.BOUND_IDLE, selfIdleState)
                val (otherForBIdle, otherIdleState) =
                    resolveOtherBackgroundHolder(
                        selfSubject = botB,
                        activeRuntimeSubject = MobileConnectorBackgroundRegistry.activeRuntimeSubject.value,
                        pendingStartSubject = MobileConnectorBackgroundRegistry.pendingStartSubject.value,
                        currentBindingSubject = MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { it.current }?.subject,
                    )
                assertEquals(botA, otherForBIdle)
                assertEquals(BackgroundHolderRuntimeState.BOUND_IDLE, otherIdleState)

                val selfIdleSummary =
                    formatMobileStateSummary(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = null,
                        availability = SharingAvailability.Ready,
                        bgBoundIdle = true,
                    )
                assertTrue(selfIdleSummary.contains("已保存，尚未开始接收"))
                assertFalse(selfIdleSummary.contains("正在接收"))
                assertFalse(selfIdleSummary.contains("后台运行中"))
                assertFalse(selfIdleSummary.contains("后台接收中"))
                assertFalse(selfIdleSummary.contains("槽位"))

                val otherIdleSummary =
                    formatMobileStateSummary(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        availability = SharingAvailability.Ready,
                        otherBgState = BackgroundHolderRuntimeState.BOUND_IDLE,
                    )
                assertTrue(otherIdleSummary.contains("bot-a"))
                assertTrue(otherIdleSummary.contains("尚未开始接收"))
                assertFalse(otherIdleSummary.contains("正在接收"))
                assertFalse(otherIdleSummary.contains("后台接收中"))
                assertFalse(otherIdleSummary.contains("槽位"))

                // Fail-closed default when caller omits otherBgState.
                val defaultOtherSummary =
                    formatMobileStateSummary(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        availability = SharingAvailability.Ready,
                    )
                assertFalse(defaultOtherSummary.contains("正在接收"))
                assertFalse(defaultOtherSummary.contains("后台接收中"))

                val otherIdleResume = formatResumeWhileOtherRunningStatus("bot-a", switchButtonVisible = true)
                assertTrue(otherIdleResume.contains("尚未开始接收"))
                assertFalse(otherIdleResume.contains("正在接收"))
                assertFalse(otherIdleResume.contains("后台接收中"))

                // Requested start (startForegroundService accepted): START_REQUESTED, NOT RUNNING.
                MobileConnectorBackgroundRegistry.beginStartIntent(botA)
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)

                val selfPendingAwareness =
                    resolveMobileBackgroundAwareness(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = null,
                        bgStartPending = true,
                    )
                assertEquals(BotBackgroundSlotState.STARTING_SELF, selfPendingAwareness.slotState)
                val selfPendingSummary =
                    formatMobileStateSummary(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = null,
                        availability = SharingAvailability.Ready,
                        bgStartPending = true,
                    )
                assertTrue(selfPendingSummary.contains("正在启动后台…"))
                assertFalse(selfPendingSummary.contains("后台接收中"))
                assertFalse(selfPendingSummary.contains("确认运行"))
                assertTrue(formatBackgroundStartRequestedStatus().contains("正在启动后台…"))
                assertFalse(formatBackgroundStartRequestedStatus().contains("已恢复后台接收"))

                // Caps and persistent notice reflect starting vs bound-idle honestly.
                val boundIdleAwareness =
                    resolveMobileBackgroundAwareness(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = null,
                        bgBoundIdle = true,
                    )
                assertEquals(BotBackgroundSlotState.BOUND_IDLE_SELF, boundIdleAwareness.slotState)
                assertTrue(
                    formatMobileCapabilitiesSummary(
                        paired = true,
                        activeCapabilityLabels = listOf("提醒"),
                        grantedFolderCount = 0,
                        awareness = boundIdleAwareness,
                    ).contains("尚未开始接收"),
                )
                assertTrue(
                    formatPersistentBackgroundNotice(selfPendingAwareness, canSwitchBackground = false)
                        .contains("正在启动后台…"),
                )
                val otherIdleAwareness =
                    resolveMobileBackgroundAwareness(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        otherBgState = BackgroundHolderRuntimeState.BOUND_IDLE,
                    )
                val otherIdleNotice = formatPersistentBackgroundNotice(otherIdleAwareness, canSwitchBackground = true)
                assertTrue(otherIdleNotice.contains("尚未开始接收"))
                assertFalse(otherIdleNotice.contains("正在接收"))

                // Only confirmed running runtime transitions to RUNNING and clears pendingStartSubject.
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                assertEquals(botA, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            } finally {
                runtimeA.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun pendingStartSubjectLifecycleIsRaceSafeAcrossBotsAndInvalidation() =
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

            try {
                // beginStartIntent sets pendingStartSubject; invalidateStartIntents for another bot leaves it intact.
                val seqA = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
                assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
                MobileConnectorBackgroundRegistry.invalidateStartIntents(botB)
                assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)

                // invalidateStartIntentsIfLatest ignores stale seq and clears matching latest seq.
                MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(botA, seqA - 1L)
                assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
                MobileConnectorBackgroundRegistry.invalidateStartIntentsIfLatest(botA, seqA)
                assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)

                // Bot A runtime starts; Bot B begins a pending start intent; Bot A stopping must NOT wipe Bot B's pending start.
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                assertEquals(botA, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)

                val seqB = MobileConnectorBackgroundRegistry.beginStartIntent(botB)
                assertEquals(botB, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
                runtimeA.close()
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertEquals(botB, MobileConnectorBackgroundRegistry.pendingStartSubject.value)

                // Switching to Bot B and starting runtimeB clears Bot B's pendingStartSubject.
                MobileConnectorBackgroundRegistry.clearBinding(subject = botA, metadataStore = metaStore, clearPersisted = false)
                assertEquals(botB, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingB, metadataStore = metaStore))
                assertTrue(runtimeB.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeB)
                assertEquals(botB, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)
                assertEquals(seqB, MobileConnectorBackgroundRegistry.latestStartState().first)

                // Global invalidateStartIntents clears any pending start subject.
                MobileConnectorBackgroundRegistry.beginStartIntent(botB)
                assertEquals(botB, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
                assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            } finally {
                runtimeA.close()
                runtimeB.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun switchFailureReportsDualSideTruthfullyBeforeAndAfterStoppingPreviousWithoutAutoResume() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))

            val failSave = AtomicBoolean(false)
            val throwOnSave = AtomicBoolean(false)
            val metaStorage =
                object : ConnectorBindingMetadataStorage {
                    private var raw: String? = null

                    override fun read(): String? = raw

                    override fun write(serialized: String): Boolean {
                        if (throwOnSave.get()) throw IllegalStateException("disk full")
                        if (failSave.get()) return false
                        raw = serialized
                        return true
                    }

                    override fun clear(): Boolean {
                        raw = null
                        return true
                    }
                }
            val metaStore = ConnectorBindingMetadataStore(metaStorage)
            val bindingA = newBinding(subject = botA, store = store, coordinator = coordinator, lock = lock)
            val bindingB = newBinding(subject = botB, store = store, coordinator = coordinator, lock = lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
            val runtimeA2 = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
            val runtimeA3 = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
            var stopCalls = 0

            try {
                // 1. Failure BEFORE stopping A (free slot save returns false): stoppedPrevious = false.
                failSave.set(true)
                val beforeStopSaveFail =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = null,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopCalls++ },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, beforeStopSaveFail.outcome)
                assertFalse(beforeStopSaveFail.stoppedPrevious)
                assertFalse(beforeStopSaveFail.attached)
                assertFalse(beforeStopSaveFail.startRequested)
                assertTrue(beforeStopSaveFail.saveFailed)
                assertEquals(0, stopCalls)
                assertTrue(formatBackgroundSwitchResultStatus(beforeStopSaveFail, null).contains("本 Bot 保存失败"))
                assertTrue(
                    formatBackgroundSwitchFailureStatus(
                        availability = SharingAvailability.Offline,
                        previousProfile = "bot-a",
                        lastResult = null,
                        stoppedPrevious = false,
                        errorMessage = null,
                    ).contains("未停止「bot-a」"),
                )

                // 2. Failure AFTER stopping A (save returns false): stoppedPrevious = true, saveFailed = true, no auto-resume of A.
                failSave.set(false)
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                failSave.set(true)
                val afterStopSaveFalse =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopCalls++ },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, afterStopSaveFalse.outcome)
                assertTrue(afterStopSaveFalse.stoppedPrevious)
                assertFalse(afterStopSaveFalse.attached)
                assertFalse(afterStopSaveFalse.startRequested)
                assertTrue(afterStopSaveFalse.saveFailed)
                assertEquals("bot-a", afterStopSaveFalse.previousHolderProfile)
                assertEquals(1, stopCalls)
                assertFalse(runtimeA.isRunning)
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                val saveFalseMsg = formatBackgroundSwitchResultStatus(afterStopSaveFalse, "bot-a")
                assertTrue(saveFalseMsg.contains("已停止「bot-a」"))
                assertTrue(saveFalseMsg.contains("本 Bot 保存失败"))
                assertFalse(saveFalseMsg.contains("未受影响"))
                val saveFalseCatchMsg =
                    formatBackgroundSwitchFailureStatus(
                        availability = SharingAvailability.Offline,
                        previousProfile = "bot-a",
                        lastResult = afterStopSaveFalse,
                        stoppedPrevious = true,
                        errorMessage = "raw save exception text",
                    )
                assertTrue(saveFalseCatchMsg.contains("已停止「bot-a」"))
                assertFalse(saveFalseCatchMsg.contains("raw save exception text"))
                assertFalse(saveFalseCatchMsg.contains("未受影响"))

                // 3. Failure AFTER stopping A (save throws exception): caught cleanly, stoppedPrevious = true, saveFailed = true.
                failSave.set(false)
                throwOnSave.set(false)
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA2.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA2)
                throwOnSave.set(true)
                val afterStopSaveThrow =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopCalls++ },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, afterStopSaveThrow.outcome)
                assertTrue(afterStopSaveThrow.stoppedPrevious)
                assertFalse(afterStopSaveThrow.attached)
                assertFalse(afterStopSaveThrow.startRequested)
                assertTrue(afterStopSaveThrow.saveFailed)
                assertFalse(runtimeA2.isRunning)
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertFalse(formatBackgroundSwitchResultStatus(afterStopSaveThrow, "bot-a").contains("未受影响"))

                // 4. Failure AFTER stopping A and attaching B (startTarget throws): keeps stoppedPrevious = true, no auto-resume.
                throwOnSave.set(false)
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA3.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA3)
                val afterStopStartThrow =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { stopCalls++ },
                        startTarget = { throw IllegalStateException("fgs blocked") },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, afterStopStartThrow.outcome)
                assertTrue(afterStopStartThrow.stoppedPrevious)
                assertTrue(afterStopStartThrow.attached)
                assertFalse(afterStopStartThrow.startRequested)
                assertFalse(afterStopStartThrow.saveFailed)
                assertEquals("fgs blocked", afterStopStartThrow.failureReason)
                assertFalse(runtimeA3.isRunning)
                assertSame(bindingB, MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                val startThrowMsg = formatBackgroundSwitchResultStatus(afterStopStartThrow, "bot-a")
                assertTrue(startThrowMsg.contains("已停止「bot-a」"))
                assertTrue(startThrowMsg.contains("本 Bot 启动失败"))
                assertTrue(startThrowMsg.contains("未在后台接收"))
                assertFalse(startThrowMsg.contains("fgs blocked"))
                assertFalse(startThrowMsg.contains("未受影响"))
            } finally {
                runtimeA.close()
                runtimeA2.close()
                runtimeA3.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun switchHandlesOnStopServiceAndRecordRevokedFenceFailuresAfterStoppingPrevious() =
        runTest {
            val delegate = InMemoryMobileGrantStorage()
            val failFenceWrite = AtomicBoolean(false)
            val storage =
                object : MobileGrantStorage {
                    override fun read(namespace: String): String? = delegate.read(namespace)

                    override fun write(
                        namespace: String,
                        payload: String,
                    ): Boolean {
                        if (failFenceWrite.get()) throw IllegalStateException("fence write failed")
                        return delegate.write(namespace, payload)
                    }

                    override fun remove(namespace: String): Boolean = delegate.remove(namespace)

                    override fun namespaces(): Set<String> = delegate.namespaces()
                }
            val store = MobileGrantStore(storage) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botA, "ga-rem", MobileCapability.REMINDERS, allReminders = true))
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))
            val bindingA = newBinding(subject = botA, store = store, coordinator = coordinator, lock = lock)
            val bindingB = newBinding(subject = botB, store = store, coordinator = coordinator, lock = lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })
            val runtimeA2 = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { baseWallMs })

            try {
                // 1. onStopService throws after clearBinding: keeps stoppedPrevious = true, no auto-resume.
                var stopCallbackSeen = false
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                val stopThrowRes =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onStopService = { throw IllegalStateException("stop failed") },
                        onPreviousStopped = { stopCallbackSeen = true },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, stopThrowRes.outcome)
                assertTrue(stopThrowRes.stoppedPrevious)
                assertTrue(stopCallbackSeen)
                assertFalse(stopThrowRes.attached)
                assertFalse(stopThrowRes.startRequested)
                assertFalse(stopThrowRes.saveFailed)
                assertEquals("bot-a", stopThrowRes.previousHolderProfile)
                assertEquals("stop failed", stopThrowRes.failureReason)
                assertFalse(runtimeA.isRunning)
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)

                // 2. clearBinding throws during recordRevokedFence after clearing bindingRef & runtimeRef (M2).
                var fenceCallbackSeen = false
                assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(bindingA, metadataStore = metaStore))
                assertTrue(runtimeA2.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA2)
                val epochA = store.sessionEpochFor(botA)
                MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                    botA,
                    claimedRequestFor(botA, "req-fence-1", "reminders.list"),
                    claimedSessionEpoch = epochA,
                )
                failFenceWrite.set(true)
                val fenceThrowRes =
                    switchBackgroundReceiverSlot(
                        targetBinding = bindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        onPreviousStopped = { fenceCallbackSeen = true },
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, fenceThrowRes.outcome)
                assertTrue(fenceThrowRes.stoppedPrevious)
                assertTrue(fenceCallbackSeen)
                assertFalse(fenceThrowRes.attached)
                assertFalse(fenceThrowRes.startRequested)
                assertFalse(fenceThrowRes.saveFailed)
                assertEquals("bot-a", fenceThrowRes.previousHolderProfile)
                assertEquals("fence write failed", fenceThrowRes.failureReason)
                assertFalse(runtimeA2.isRunning)
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                val fenceMsg = formatBackgroundSwitchResultStatus(fenceThrowRes, "bot-a")
                assertTrue(fenceMsg.contains("已停止「bot-a」"))
                assertTrue(fenceMsg.contains("本 Bot 启动失败"))
                assertFalse(fenceMsg.contains("fence write failed"))
                assertFalse(fenceMsg.contains("未停止"))
                assertFalse(fenceMsg.contains("未受影响"))

                // 3. oldRuntime.close() throws during fenceRemainingBatch after bindingRef & runtimeRef are cleared.
                failFenceWrite.set(false)
                val gate = CompletableDeferred<Unit>()
                val inFlightTransport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> =
                            listOf(claimedRequestFor(botA, "req-close-1", "reminders.list"))

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            gate.await()
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val inFlightBindingA =
                    newBinding(
                        subject = botA,
                        store = store,
                        coordinator = coordinator,
                        lock = lock,
                        transport = inFlightTransport,
                    )
                val runtimeA3 = ConnectorBackgroundRuntime(inFlightBindingA, backgroundScope, clockWallMs = { baseWallMs })
                var pollJob: Job? = null
                var closeCallbackSeen = false
                try {
                    assertTrue(MobileConnectorBackgroundRegistry.attachBindingIfSlotAvailable(inFlightBindingA, metadataStore = metaStore))
                    assertTrue(runtimeA3.start())
                    MobileConnectorBackgroundRegistry.attachRuntime(runtimeA3)
                    pollJob = launch { runtimeA3.pollOnce() }
                    runCurrent()
                    assertEquals(1, runtimeA3.inFlightCount)
                    failFenceWrite.set(true)
                    val closeThrowRes =
                        switchBackgroundReceiverSlot(
                            targetBinding = bindingB,
                            expectedPreviousHolder = botA,
                            screenUnlocked = true,
                            metadataStore = metaStore,
                            onPreviousStopped = { closeCallbackSeen = true },
                            startTarget = { true },
                            nowWallMs = baseWallMs,
                        )
                    assertEquals(BackgroundSlotOutcome.START_REFUSED, closeThrowRes.outcome)
                    assertTrue(closeThrowRes.stoppedPrevious)
                    assertTrue(closeCallbackSeen)
                    assertFalse(closeThrowRes.attached)
                    assertFalse(closeThrowRes.startRequested)
                    assertFalse(closeThrowRes.saveFailed)
                    assertEquals("bot-a", closeThrowRes.previousHolderProfile)
                    assertEquals("fence write failed", closeThrowRes.failureReason)
                    assertFalse(runtimeA3.isRunning)
                    assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                    assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                } finally {
                    failFenceWrite.set(false)
                    gate.complete(Unit)
                    pollJob?.cancel()
                    runtimeA3.close()
                }
            } finally {
                failFenceWrite.set(false)
                runtimeA.close()
                runtimeA2.close()
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }

    @Test
    fun rejectedStartIntentAndConcurrentStartDispatchInvalidateOnlyMatchingLatestSequence() {
        try {
            // H1: binding == null uses intent extras to clear pendingStartSubject for matching seq only.
            val seq1 = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
            assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            invalidateConnectorBgStartIfRejected(
                intentOrigin = "/",
                intentAccountIdentity = botA.accountIdentity,
                intentDeviceId = botA.deviceId,
                intentBotProfile = botA.botProfile,
                intentStartSequence = seq1,
                bindingSubject = null,
            )
            assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            invalidateConnectorBgStartIfRejected(
                intentOrigin = botA.normalizedOrigin,
                intentAccountIdentity = botA.accountIdentity,
                intentDeviceId = botA.deviceId,
                intentBotProfile = botA.botProfile,
                intentStartSequence = seq1,
                bindingSubject = null,
            )
            assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)

            // H1/L2: mismatched intent identity extras do not wipe bindingSubject's start intent.
            val seq2 = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
            invalidateConnectorBgStartIfRejected(
                intentOrigin = botB.normalizedOrigin,
                intentAccountIdentity = botB.accountIdentity,
                intentDeviceId = botB.deviceId,
                intentBotProfile = botB.botProfile,
                intentStartSequence = seq2,
                bindingSubject = botA,
            )
            assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            invalidateConnectorBgStartIfRejected(
                intentOrigin = botA.normalizedOrigin,
                intentAccountIdentity = botA.accountIdentity,
                intentDeviceId = botA.deviceId,
                intentBotProfile = botA.botProfile,
                intentStartSequence = seq1,
                bindingSubject = botA,
            )
            assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            invalidateConnectorBgStartIfRejected(
                intentOrigin = botA.normalizedOrigin,
                intentAccountIdentity = botA.accountIdentity,
                intentDeviceId = botA.deviceId,
                intentBotProfile = botA.botProfile,
                intentStartSequence = seq2,
                bindingSubject = botA,
            )
            assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)

            // M1: concurrent same-bot seq1 failing does NOT wipe seq2.
            var capturedSeq2 = 0L
            val firstStarted =
                dispatchConnectorBgStartIntent(
                    subject = botA,
                    resetEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch(),
                ) {
                    capturedSeq2 = MobileConnectorBackgroundRegistry.beginStartIntent(botA)
                    throw IllegalStateException("fgs rejected")
                }
            assertFalse(firstStarted)
            assertEquals(botA, MobileConnectorBackgroundRegistry.pendingStartSubject.value)
            assertEquals(capturedSeq2, MobileConnectorBackgroundRegistry.latestStartState().first)

            // M1: sole seq failing with SecurityException clears pendingStartSubject.
            val secFailed =
                dispatchConnectorBgStartIntent(
                    subject = botA,
                    resetEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch(),
                ) {
                    throw SecurityException("denied")
                }
            assertFalse(secFailed)
            assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)

            // M1: unexpected RuntimeException invalidates matching seq and rethrows.
            var threw = false
            try {
                dispatchConnectorBgStartIntent(
                    subject = botA,
                    resetEpoch = MobileConnectorBackgroundRegistry.currentFgsResetEpoch(),
                ) {
                    throw RuntimeException("unexpected")
                }
            } catch (_: RuntimeException) {
                threw = true
            }
            assertTrue(threw)
            assertNull(MobileConnectorBackgroundRegistry.pendingStartSubject.value)
        } finally {
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            MobileConnectorBackgroundRegistry.invalidateStartIntents()
        }
    }

    @Test
    fun otherStartRequestedNonSaveAttachErrorAndRunningPrecedenceBehaveTruthfully() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val lock = FakePhoneLock(initialUnlocked = true)
            store.upsert(grantFor(botB, "gb-rem", MobileCapability.REMINDERS, allReminders = true))
            var currentChecks = 0
            val flappingBindingB =
                newBinding(
                    subject = botB,
                    store = store,
                    coordinator = coordinator,
                    lock = lock,
                    isRegistrationActive = { ++currentChecks <= 2 },
                )

            try {
                // Non-save exception in attachBindingIfSlotAvailable on empty slot ignores stale expectedPreviousHolder (L2).
                val attachFail =
                    switchBackgroundReceiverSlot(
                        targetBinding = flappingBindingB,
                        expectedPreviousHolder = botA,
                        screenUnlocked = true,
                        metadataStore = metaStore,
                        startTarget = { true },
                        nowWallMs = baseWallMs,
                    )
                assertEquals(BackgroundSlotOutcome.START_REFUSED, attachFail.outcome)
                assertFalse(attachFail.stoppedPrevious)
                assertFalse(attachFail.attached)
                assertFalse(attachFail.saveFailed)
                assertNull(attachFail.previousHolderProfile)
                assertEquals("原 Bot 的本机授权已停用", attachFail.failureReason)
                val attachFailMsg = formatBackgroundSwitchResultStatus(attachFail, null)
                assertTrue(attachFailMsg.contains("本 Bot 启动失败"))
                assertFalse(attachFailMsg.contains("原 Bot 的本机授权已停用"))
                assertFalse(attachFailMsg.contains("未停止「bot-a」"))

                // resolveOtherBackgroundHolder reports START_REQUESTED when pendingStartSubject is set.
                MobileConnectorBackgroundRegistry.beginStartIntent(botA)
                val (holder, holderState) =
                    resolveOtherBackgroundHolder(
                        selfSubject = botB,
                        activeRuntimeSubject = null,
                        pendingStartSubject = MobileConnectorBackgroundRegistry.pendingStartSubject.value,
                        currentBindingSubject = botA,
                    )
                assertEquals(botA, holder)
                assertEquals(BackgroundHolderRuntimeState.START_REQUESTED, holderState)

                // L3: confirmed RUNNING other Bot takes precedence over unconfirmed self bgStartPending.
                val awareness =
                    resolveMobileBackgroundAwareness(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        bgStartPending = true,
                        otherBgState = BackgroundHolderRuntimeState.RUNNING,
                    )
                assertEquals(BotBackgroundSlotState.HELD_BY_OTHER, awareness.slotState)
                val summary =
                    formatMobileStateSummary(
                        paired = true,
                        paused = false,
                        hasPersistentBgGrant = true,
                        bgServiceRunning = false,
                        otherBgProfile = botA.botProfile,
                        availability = SharingAvailability.Ready,
                        bgStartPending = true,
                        otherBgState = BackgroundHolderRuntimeState.RUNNING,
                    )
                assertTrue(summary.contains("当前未接收"))
                assertTrue(summary.contains("正在后台接收"))
                assertFalse(summary.contains("正在启动后台"))
                assertFalse(summary.contains("槽位"))
                assertFalse(summary.contains("确认运行"))
            } finally {
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
                MobileConnectorBackgroundRegistry.clearForegroundHandoff()
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }
}
