package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Isolated app-private storage, no real credentials or Android calendar data. */
class BotProfileRetirementTest {
    private val now = System.currentTimeMillis()
    private val original = MobileGrantSubject("https://a.example/", "acct-a", "phone-1", "planner")
    private val sibling = original.copy(botProfile = "writer")
    private val differentUser = original.copy(accountIdentity = "acct-b")
    private val otherSite = original.copy(serverOrigin = "https://b.example/")
    private val removed = MobileProfileExit(original.normalizedOrigin, original.accountIdentity) { it == original.botProfile }
    private val unlocked =
        object : PhoneLock {
            override fun unlocked() = true

            override fun observe(onLock: () -> Unit) = AutoCloseable {}
        }

    private fun grant(subject: MobileGrantSubject) =
        MobileCapabilityGrant(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            allowedOperations = setOf(MobileOperationType.CREATE, MobileOperationType.READ),
            dataScope = MobileDataScope(calendarIds = setOf("7"), allCalendars = false),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
            allowBackground = true,
            createdAtWallMs = now,
        )

    private fun request(subject: MobileGrantSubject) =
        MobileActionAccessRequest(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            operation = MobileOperationType.CREATE,
            actionName = "calendar.create",
            requestId = "same-request-id",
            nowWallMs = now,
            requestedCalendarIds = setOf("7"),
        )

    private class LocalTransport : ConnectorBackgroundTransport {
        var claims = 0
        val registrations = mutableListOf<ConnectorWireRegistration>()

        override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
            registrations += registration
        }

        override suspend fun claimPending(): List<MobileClaimedRequest> {
            claims++
            return emptyList()
        }

        override suspend fun executeAndSubmit(
            request: MobileClaimedRequest,
            screenUnlocked: Boolean,
        ): ConnectorBackgroundExecResult = error("No task was submitted")
    }

    private fun coldStore(disk: MobileGrantStorage): MobileGrantStore {
        // New backend facade forces a separate runtime, unlike two components sharing one app.
        return MobileGrantStore(object : MobileGrantStorage by disk {})
    }

    private fun assertColdWakeRejected(
        store: MobileGrantStore,
        metadata: ConnectorBindingMetadataStore,
    ) {
        // The OS killed the app before it could delete its stale background metadata.
        assertTrue(metadata.save(ConnectorPersistedBindingMeta.fromSubject(original, original.deviceId)))
        assertNull(
            MobileConnectorBackgroundRegistry.restoreBindingFromPersistedMeta(
                metadataStore = metadata,
                grantStore = store,
                accountOrigin = original.serverOrigin,
                accountIdentity = original.accountIdentity,
                registrationWithdrawnOrPending = false,
                deviceBindingResolver = { error("No key should be requested") },
                phoneLock = unlocked,
                transportBuilder = { _, _, _, _, _ -> error("No connector should start") },
                expectedProfile = original.botProfile,
                expectedDeviceId = original.deviceId,
            ),
        )
        assertNull(metadata.load())
    }

    @Test
    fun removingAnIdentityCancelsOtherComponentsAndNewBotCannotInheritOrReplayAfterColdStart() =
        runTest {
            val disk = InMemoryMobileGrantStorage()
            val panel = MobileGrantStore(disk)
            val roster = MobileGrantStore(disk)
            val metadata = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val initialGeneration = panel.subjectGenerationFor(original)
            val old = panel.upsert(grant(original))
            val unaffected = listOf(sibling, differentUser, otherSite).associateWith { panel.upsert(grant(it)) }
            val observed = mutableListOf<MobileGrantSubject?>()
            val watch = panel.addListener { observed.add(it) }
            val chat = MobileExecutionCoordinator(panel)
            val background = MobileExecutionCoordinator(roster)
            var stops = 0
            val task = requireNotNull(chat.begin(request(original), old, true, "日历") { stops++ })
            val other = requireNotNull(chat.begin(request(sibling), unaffected.getValue(sibling), true, "日历"))
            val transport = LocalTransport()
            val binding =
                ConnectorBackgroundBinding(
                    original,
                    original.deviceId,
                    panel,
                    chat,
                    transport,
                    unlocked,
                    availableCalendarIds = { setOf("7") },
                )
            val poller = ConnectorBackgroundRuntime(binding, this)
            val ended = MobileProfileSessions.capture(original.serverOrigin, original.accountIdentity, original.botProfile)
            try {
                MobileConnectorBackgroundRegistry.attachBinding(binding, metadataStore = metadata)
                assertEquals(0, poller.pollOnce())
                assertEquals(1, transport.claims)
                assertTrue(
                    transport.registrations
                        .single()
                        .grants
                        .isNotEmpty(),
                )
                assertEquals(1, background.activeEntriesFor(original).size)
                retireMobileSubjects(removed, roster, metadata)
                assertFalse(ended.current)
                assertFalse(binding.current)
                assertTrue(observed.any { it?.matches(original) == true })
                assertTrue(observed.none { it?.matches(sibling) == true })
                assertEquals(1, stops)
                assertFalse(chat.isHandleValid(task))
                assertTrue(background.isHandleValid(other))
                assertEquals(1, background.activeCount())
                assertEquals(MobileExecutionStatus.CANCELLED_BY_REVOCATION, background.entriesFor(original).single().status)
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(metadata.load())
                assertTrue(panel.activeGrantsFor(original).isEmpty())
                assertTrue(runCatching { panel.upsert(grant(original), initialGeneration) }.isFailure)
                val restarted = coldStore(disk)
                assertTrue(restarted.isRetired(original))
                assertColdWakeRejected(restarted, metadata)
                assertTrue(restarted.resetRetiredPairing(original, retiredRegistration = true))
                val generation = restarted.subjectGenerationFor(original)
                val registration = ConnectorWireRegistration.fromActiveGrants(restarted.activeGrantsFor(original), setOf("7"))
                assertTrue(registration.grants.isEmpty())
                assertTrue(registration.calendarAliases.isEmpty())
                restarted.pairedEmpty(original, generation)
                assertFalse(restarted.isRetired(original))
                assertTrue(restarted.activeGrantsFor(original).isEmpty())
                assertTrue(runCatching { panel.upsert(old, initialGeneration) }.isFailure)
                val sameName = coldStore(disk)
                assertColdWakeRejected(sameName, metadata)
                val fresh = sameName.upsert(grant(original))
                val newCoordinator = MobileExecutionCoordinator(sameName)
                assertNull(newCoordinator.begin(request(original), fresh, true, "日历"))
                val next = request(original).copy(requestId = "new-request")
                assertTrue(MobileGrantPolicyEngine(sameName, newCoordinator).evaluate(next) is MobileGrantDecision.AllowAutonomous)
                assertTrue(runCatching { MobileConnectorBackgroundRegistry.attachBinding(binding, metadataStore = metadata) }.isFailure)
                assertEquals(0, poller.pollOnce())
                assertEquals(1, transport.claims)
                assertEquals(1, transport.registrations.size)
                unaffected.forEach { (subject, grant) ->
                    assertTrue(sameName.isGrantStillActive(subject, grant.grantId))
                    assertFalse(sameName.isRequestRevoked(subject, request(subject).requestId))
                }
            } finally {
                watch.close()
                poller.close()
                MobileConnectorBackgroundRegistry.clearBinding(subject = original, metadataStore = metadata)
            }
        }

    @Test
    fun logoutCoversOnlyThatAccountAndSiteEvenWhenDeviceProfileAndRequestNamesCoincide() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val metadata = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
        val grants = listOf(original, sibling, differentUser, otherSite).associateWith { store.upsert(grant(it)) }
        val otherMeta = ConnectorPersistedBindingMeta.fromSubject(differentUser, differentUser.deviceId)
        assertTrue(metadata.save(otherMeta))
        val cleared = mutableSetOf<String>()
        val logout = MobileProfileExit(original.serverOrigin, original.accountIdentity) { true }
        retireMobileSubjects(logout, store, metadata, listOf(original, differentUser)) { cleared.add(it.botProfile) }
        assertEquals(setOf(original.botProfile, sibling.botProfile), cleared)
        assertEquals(otherMeta, metadata.load())
        for ((subject, grant) in grants) {
            assertEquals(subject == differentUser || subject == otherSite, store.isGrantStillActive(subject, grant.grantId))
        }
    }

    @Test
    fun stalePairingReceiptAndLatePolicyEditorAreRejectedOnRepeatedRemoval() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        store.upsert(grant(original))
        store.retire(original)
        val first = store.subjectGenerationFor(original)
        store.retire(original)
        assertTrue(runCatching { store.pairedEmpty(original, first) }.isFailure)
        assertTrue(store.isRetired(original))
        assertTrue(MobileGrantPolicyEngine(store).evaluate(request(original)) is MobileGrantDecision.Deny)
        val second = store.subjectGenerationFor(original)
        store.pairedEmpty(original, second)
        assertTrue(runCatching { store.upsert(grant(original), second) }.isFailure)
        assertTrue(store.activeGrantsFor(original).isEmpty())
    }

    @Test
    fun failedPolicyWriteStopsInFlightAndRegistrationMarkerForcesEmptyRepairAfterRestart() {
        val disk = InMemoryMobileGrantStorage()
        val unreliable =
            object : MobileGrantStorage by disk {
                var fail = false

                override fun write(
                    namespace: String,
                    payload: String,
                ) = !fail && disk.write(namespace, payload)
            }
        val store = MobileGrantStore(unreliable)
        val metadata = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
        val old = store.upsert(grant(original))
        metadata.save(ConnectorPersistedBindingMeta.fromSubject(original, original.deviceId))
        val chat = MobileExecutionCoordinator(store)
        var cancelled = false
        var marked = false
        requireNotNull(chat.begin(request(original), old, true, "日历") { cancelled = true })
        unreliable.fail = true
        val result =
            runCatching {
                retireMobileSubjects(removed, store, metadata, listOf(original)) { marked = true }
            }
        assertTrue(result.isFailure)
        assertTrue(marked)
        assertTrue(cancelled)
        assertNull(metadata.load())
        assertFalse(store.isGrantStillActive(original, old.grantId))
        assertTrue(runCatching { store.resetRetiredPairing(original, marked) }.isFailure)
        val reopened = coldStore(disk)
        assertTrue(reopened.resetRetiredPairing(original, marked))
        assertTrue(reopened.activeGrantsFor(original).isEmpty())
        reopened.pairedEmpty(original, reopened.subjectGenerationFor(original))
        assertFalse(reopened.isGrantStillActive(original, old.grantId))
        assertColdWakeRejected(coldStore(disk), metadata)
    }

    @Test
    fun failedMetadataRemovalIsReportedButCannotAuthorizeACachedWake() {
        val grantStore = MobileGrantStore(InMemoryMobileGrantStorage())
        grantStore.upsert(grant(original))
        val disk = InMemoryConnectorBindingMetadataStorage()
        val metadata =
            ConnectorBindingMetadataStore(
                object : ConnectorBindingMetadataStorage by disk {
                    override fun clear() = false
                },
            )
        metadata.save(ConnectorPersistedBindingMeta.fromSubject(original, original.deviceId))
        assertTrue(runCatching { retireMobileSubjects(removed, grantStore, metadata) }.isFailure)
        assertTrue(grantStore.isRetired(original))
        assertColdWakeRejected(grantStore, ConnectorBindingMetadataStore(disk))
    }
}
