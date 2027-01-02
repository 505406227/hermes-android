package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
class PhonePermissionsCancellationTest {
    private val baseWallMs = 1_776_000_000_000L
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.local",
            accountIdentity = "acct-cancel-1",
            deviceId = "dev-cancel-1",
            botProfile = "rose",
        )
    private val rootUriA = "content://tree/root-a"
    private val rootUriB = "content://tree/root-b"
    private val folderA = allocateFolder(label = "RootA", edit = true, revision = "rev-a")
    private val folderB = allocateFolder(label = "RootB", edit = true, revision = "rev-b")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        PhonePermissions.bindPolicyProvider(null)
        pendingPrompts().clear()
        activeLeasesMap().clear()
        Dispatchers.resetMain()
    }

    private fun allocateFolder(
        label: String,
        edit: Boolean,
        revision: String,
    ): PhoneFolder {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val folder =
            unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, PhoneFolder::class.java) as PhoneFolder

        fun setField(
            name: String,
            value: Any?,
        ) {
            PhoneFolder::class.java
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .set(folder, value)
        }
        setField("owner", subject.accountIdentity)
        setField("profile", subject.botProfile)
        setField("label", label)
        setField("deviceId", subject.deviceId)
        setField("edit", edit)
        setField("revision", revision)
        setField("siteKey", phoneTextDigest(subject.normalizedOrigin))
        return folder
    }

    private fun newFixture(): Pair<MobileGrantStore, MobileExecutionCoordinator> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val engine = MobileGrantPolicyEngine(store, coordinator)
        PhonePermissions.bindPolicyProvider { folder ->
            val root =
                when {
                    folder === folderA -> rootUriA
                    folder === folderB -> rootUriB
                    else -> null
                }
            root?.let { resolvedRoot ->
                PhoneFilePolicyContext(
                    subject = subject,
                    policyEngine = engine,
                    coordinator = coordinator,
                    sessionId = { "sess-1" },
                    nowWallMs = { baseWallMs },
                    rootOverride = resolvedRoot,
                    store = store,
                )
            }
        }
        return store to coordinator
    }

    @Suppress("UNCHECKED_CAST")
    private fun pendingPrompts(): MutableList<Any> {
        val field = PhonePermissions::class.java.getDeclaredField("pending").apply { isAccessible = true }
        return field.get(PhonePermissions) as MutableList<Any>
    }

    @Suppress("UNCHECKED_CAST")
    private fun activeLeasesMap(): ConcurrentHashMap<String, PhoneFileExecutionLease> {
        val field = PhonePermissions::class.java.getDeclaredField("activeLeases").apply { isAccessible = true }
        return field.get(PhonePermissions) as ConcurrentHashMap<String, PhoneFileExecutionLease>
    }

    @Suppress("UNCHECKED_CAST")
    private fun decisionDeferred(choice: Any): CompletableDeferred<Any> {
        val field = choice.javaClass.getDeclaredField("decision").apply { isAccessible = true }
        return field.get(choice) as CompletableDeferred<Any>
    }

    private fun decidedResult(decision: PhonePromptDecision): Any {
        val decidedClass =
            Class.forName("app.hermes.android.PhonePermissions\$PhonePromptResult\$Decided")
        return decidedClass
            .getDeclaredConstructor(PhonePromptDecision::class.java)
            .apply { isAccessible = true }
            .newInstance(decision)
    }

    private fun ledgerEntryFor(
        coordinator: MobileExecutionCoordinator,
        requestId: String,
    ): MobileExecutionLedgerEntry = coordinator.ledgerFlow.value.single { it.requestId == requestId }

    private fun multiRoots(): List<PhoneMountedRoot> =
        listOf(
            PhoneMountedRoot("RootA", folderA),
            PhoneMountedRoot("RootB", folderB),
        )

    private fun searchRequest(): PhoneFileRequest =
        requireNotNull(PhoneFileRequest.parse("search_files", "search", """{"pattern":"TODO","path":"."}""", false))

    @Test
    fun beginMultiRootAccessRevocationDismissesModalAndRecordsRevocation() =
        runTest {
            val (store, coordinator) = newFixture()
            var revoked = false
            var result: PhoneFileExecutionLease? = null
            val job =
                launch {
                    result =
                        PhonePermissions.beginMultiRootAccess(
                            roots = multiRoots(),
                            access = searchRequest(),
                            deadline = Long.MAX_VALUE,
                            requestId = "multi-revoke-1",
                            onRevoked = { revoked = true },
                            sessionId = "sess-1",
                        )
                }
            runCurrent()

            assertEquals(1, pendingPrompts().size)
            assertEquals(
                MobileExecutionStatus.AWAITING_CONFIRMATION,
                ledgerEntryFor(coordinator, "multi-revoke-1").status,
            )

            coordinator.revokeCapability(subject, MobileCapability.FILES, baseWallMs + 10L)
            job.join()

            assertTrue(revoked)
            assertTrue(pendingPrompts().isEmpty())
            assertFalse(requireNotNull(result).allowed)
            assertEquals(
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                ledgerEntryFor(coordinator, "multi-revoke-1").status,
            )
            assertTrue(store.activeGrantsFor(subject, baseWallMs + 10L).isEmpty())
        }

    @Test
    fun beginMultiRootAccessStaleApprovalAfterDenyCannotPersistAllowGrant() =
        runTest {
            val (store, coordinator) = newFixture()
            var result: PhoneFileExecutionLease? = null
            val job =
                launch {
                    result =
                        PhonePermissions.beginMultiRootAccess(
                            roots = multiRoots(),
                            access = searchRequest(),
                            deadline = Long.MAX_VALUE,
                            requestId = "multi-deny-race",
                            sessionId = "sess-1",
                        )
                }
            runCurrent()

            val choice = pendingPrompts().single()
            val deferred = decisionDeferred(choice)
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = emptySet(),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs + 1L,
                ),
            )
            deferred.complete(decidedResult(PhonePromptDecision.ALLOW_PERSISTENT))
            job.join()

            assertTrue(pendingPrompts().isEmpty())
            assertFalse(requireNotNull(result).allowed)
            assertEquals(
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                ledgerEntryFor(coordinator, "multi-deny-race").status,
            )
            assertTrue(
                store
                    .activeGrantsFor(subject, baseWallMs + 1L)
                    .all { it.duration == MobileGrantDuration.DENY },
            )
        }

    @Test
    fun beginMultiRootAccessStaleApprovalAfterStoreRevocationCannotPersistAllowGrant() =
        runTest {
            val (store, coordinator) = newFixture()
            var result: PhoneFileExecutionLease? = null
            val job =
                launch {
                    result =
                        PhonePermissions.beginMultiRootAccess(
                            roots = multiRoots(),
                            access = searchRequest(),
                            deadline = Long.MAX_VALUE,
                            requestId = "multi-rev-race",
                            sessionId = "sess-1",
                        )
                }
            runCurrent()

            val choice = pendingPrompts().single()
            val deferred = decisionDeferred(choice)
            store.revokeCapability(subject, MobileCapability.FILES, baseWallMs + 5L)
            deferred.complete(decidedResult(PhonePromptDecision.ALLOW_PERSISTENT))
            job.join()

            assertTrue(pendingPrompts().isEmpty())
            assertFalse(requireNotNull(result).allowed)
            assertEquals(
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                ledgerEntryFor(coordinator, "multi-rev-race").status,
            )
            assertTrue(store.activeGrantsFor(subject, baseWallMs + 5L).isEmpty())
        }

    @Test
    fun beginAccessCancellationRecordsCancelledByUserNotTimedOut() =
        runTest {
            val (_, coordinator) = newFixture()
            val access = requireNotNull(PhoneFileRequest.parse("read_file", "Read notes.txt", "notes.txt", false))
            val job =
                launch {
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = access,
                        deadline = Long.MAX_VALUE,
                        requestId = "single-access-cancel",
                        sessionId = "sess-1",
                    )
                }
            runCurrent()

            assertEquals(1, pendingPrompts().size)
            assertEquals(
                MobileExecutionStatus.AWAITING_CONFIRMATION,
                ledgerEntryFor(coordinator, "single-access-cancel").status,
            )

            job.cancel()
            job.join()

            val entry = ledgerEntryFor(coordinator, "single-access-cancel")
            assertTrue(pendingPrompts().isEmpty())
            assertEquals(MobileExecutionStatus.CANCELLED_BY_USER, entry.status)
            assertNotEquals(MobileExecutionStatus.TIMED_OUT, entry.status)
            assertEquals("文件访问确认已取消", entry.error)
        }

    @Test
    fun beginSaveCancellationRecordsCancelledByUserNotTimedOut() =
        runTest {
            val (_, coordinator) = newFixture()
            val write = PhoneWrite("notes.txt", "hello".encodeToByteArray(), previous = null, previousVersion = null)
            val job =
                launch {
                    PhonePermissions.beginSave(
                        folder = folderA,
                        write = write,
                        deadline = Long.MAX_VALUE,
                        requestId = "single-save-cancel",
                        sessionId = "sess-1",
                    )
                }
            runCurrent()

            assertEquals(1, pendingPrompts().size)
            assertEquals(
                MobileExecutionStatus.AWAITING_CONFIRMATION,
                ledgerEntryFor(coordinator, "single-save-cancel").status,
            )

            job.cancel()
            job.join()

            val entry = ledgerEntryFor(coordinator, "single-save-cancel")
            assertTrue(pendingPrompts().isEmpty())
            assertEquals(MobileExecutionStatus.CANCELLED_BY_USER, entry.status)
            assertNotEquals(MobileExecutionStatus.TIMED_OUT, entry.status)
            assertEquals("文件保存确认已取消", entry.error)
        }

    @Test
    fun beginMultiRootAccessCancellationRecordsCancelledByUserNotTimedOut() =
        runTest {
            val (_, coordinator) = newFixture()
            val job =
                launch {
                    PhonePermissions.beginMultiRootAccess(
                        roots = multiRoots(),
                        access = searchRequest(),
                        deadline = Long.MAX_VALUE,
                        requestId = "multi-access-cancel",
                        sessionId = "sess-1",
                    )
                }
            runCurrent()

            assertEquals(1, pendingPrompts().size)
            assertEquals(
                MobileExecutionStatus.AWAITING_CONFIRMATION,
                ledgerEntryFor(coordinator, "multi-access-cancel").status,
            )

            job.cancel()
            job.join()

            val entry = ledgerEntryFor(coordinator, "multi-access-cancel")
            assertTrue(pendingPrompts().isEmpty())
            assertEquals(MobileExecutionStatus.CANCELLED_BY_USER, entry.status)
            assertNotEquals(MobileExecutionStatus.TIMED_OUT, entry.status)
            assertEquals("文件访问确认已取消", entry.error)
        }

    @Test
    fun revocationBeforeCancellationPreservesCancelledByRevocationStatus() =
        runTest {
            val (_, coordinator) = newFixture()
            val job =
                launch {
                    PhonePermissions.beginMultiRootAccess(
                        roots = multiRoots(),
                        access = searchRequest(),
                        deadline = Long.MAX_VALUE,
                        requestId = "multi-rev-then-cancel",
                        sessionId = "sess-1",
                    )
                }
            runCurrent()

            assertEquals(1, pendingPrompts().size)
            coordinator.revokeCapability(subject, MobileCapability.FILES, baseWallMs + 10L)
            job.cancel()
            job.join()

            val entry = ledgerEntryFor(coordinator, "multi-rev-then-cancel")
            assertEquals(MobileExecutionStatus.CANCELLED_BY_REVOCATION, entry.status)
        }

    @Test
    fun requestFailureCompletesPromptHandleAsFailedAndRethrowsAcrossAllEntryPoints() =
        runTest {
            val (_, coordinator) = newFixture()
            val access = requireNotNull(PhoneFileRequest.parse("read_file", "Read notes.txt", "notes.txt", false))
            val write = PhoneWrite("notes.txt", "hello".encodeToByteArray(), previous = null, previousVersion = null)
            val cases =
                listOf<Pair<String, suspend () -> PhoneFileExecutionLease>>(
                    "single-access-fail" to {
                        PhonePermissions.beginAccess(
                            folder = folderA,
                            access = access,
                            deadline = Long.MAX_VALUE,
                            requestId = "single-access-fail",
                            sessionId = "sess-1",
                        )
                    },
                    "single-save-fail" to {
                        PhonePermissions.beginSave(
                            folder = folderA,
                            write = write,
                            deadline = Long.MAX_VALUE,
                            requestId = "single-save-fail",
                            sessionId = "sess-1",
                        )
                    },
                    "multi-access-fail" to {
                        PhonePermissions.beginMultiRootAccess(
                            roots = multiRoots(),
                            access = searchRequest(),
                            deadline = Long.MAX_VALUE,
                            requestId = "multi-access-fail",
                            sessionId = "sess-1",
                        )
                    },
                )
            for ((requestId, block) in cases) {
                var caught: Throwable? = null
                val job =
                    launch {
                        try {
                            block()
                            Unit
                        } catch (error: Throwable) {
                            caught = error
                        }
                    }
                runCurrent()
                assertEquals(1, pendingPrompts().size)
                assertEquals(
                    MobileExecutionStatus.AWAITING_CONFIRMATION,
                    ledgerEntryFor(coordinator, requestId).status,
                )

                val boom = IllegalStateException("prompt failed: $requestId")
                decisionDeferred(pendingPrompts().single()).completeExceptionally(boom)
                job.join()

                assertTrue("Expected IllegalStateException(${boom.message}), got $caught", caught is IllegalStateException)
                assertEquals(boom.message, caught?.message)
                assertTrue(pendingPrompts().isEmpty())
                val entry = ledgerEntryFor(coordinator, requestId)
                assertEquals(MobileExecutionStatus.FAILED, entry.status)
                assertEquals("prompt failed: $requestId", entry.error)
            }
        }
}
