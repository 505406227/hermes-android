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
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneFolderTest {
    private val ph09BaseWallMs = 1_776_100_000_000L
    private val ph09Subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.local",
            accountIdentity = "acct-ph09-1",
            deviceId = "dev-ph09-1",
            botProfile = "rose",
        )
    private val ph09RootA = "content://tree/ph09-root-a"
    private val ph09RootB = "content://tree/ph09-root-b"

    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownPermissionsState() {
        PhonePermissions.bindPolicyProvider(null)
        PhonePermissions.dismissOwner(ph09Subject.accountIdentity)
        pendingPrompts().clear()
        activeLeasesMap().clear()
        Dispatchers.resetMain()
    }

    private fun allocatePh09Folder(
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
        setField("owner", ph09Subject.accountIdentity)
        setField("profile", ph09Subject.botProfile)
        setField("label", label)
        setField("deviceId", ph09Subject.deviceId)
        setField("edit", edit)
        setField("revision", revision)
        setField("siteKey", phoneTextDigest(ph09Subject.normalizedOrigin))
        return folder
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

    private fun setChoiceField(
        choice: Any,
        name: String,
        value: Any?,
    ) {
        choice.javaClass
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .set(choice, value)
    }

    private fun ph09Grant(
        grantId: String,
        tier: FileAccessTier = FileAccessTier.ALL_FILES,
        roots: Set<String> = emptySet(),
        ops: Set<MobileOperationType> = setOf(MobileOperationType.READ),
        mode: MobileConfirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        expiresAtWallMs: Long? = null,
        createdAtWallMs: Long = ph09BaseWallMs,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = grantId,
            subject = ph09Subject,
            capability = MobileCapability.FILES,
            allowedOperations = ops,
            dataScope = MobileDataScope(fileAccessTier = tier, fileRoots = roots),
            confirmationMode = mode,
            duration = duration,
            createdAtWallMs = createdAtWallMs,
            expiresAtWallMs = expiresAtWallMs,
        )

    @Test fun interruptedScratchCleanupRequiresOriginalInodeVersionAndExactCommittedPrefix() {
        val planned = ByteArray(100_000) { (it % 251).toByte() }
        val written = 32_768
        val original = StageVersion(3, 19, written.toLong(), 123, 101, 123, 99)
        val partial = planned.copyOf(written)
        assertTrue(original.ownsPrefix(original, written, planned, partial))
        assertFalse(original.ownsPrefix(null, written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(inode = 20), written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(device = 4), written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(nanos = 102), written, planned, partial))
        assertFalse(original.ownsPrefix(original.copy(modifiedNanos = 100), written, planned, partial))
        assertFalse(original.ownsPrefix(original, written, planned, partial.copyOf(written - 1)))
        assertFalse(original.ownsPrefix(original, written, planned, partial.copyOf(written + 1)))
        partial[100]++
        assertFalse(original.ownsPrefix(original, written, planned, partial))
    }

    @Test fun temporaryAndRecoveryFilesAreNeverShared() {
        val command = checkNotNull(PhoneFileRequest.parse("terminal", "ls", "ls", true))
        val suffix = "838f95ea-50a6-4672-92be-e15428440ca9"
        for (path in listOf("folder/Hermes-original-$suffix-private", "Hermes-$suffix.tmp")) {
            assertFalse(command.visible(path, false))
            assertFalse(command.canSave(path))
            assertNull(PhoneFileRequest.parse("read_file", "Read $path", path, false))
        }
        assertTrue(command.visible("Hermes-original-notes.txt", false))
    }

    @Test fun pathsStayWithinTheirSelectedTree() {
        for (path in listOf("../escape", "a/../b", ".", "/root", "a//b", "a\\b", "a\u0000b", "a\u202efile", "./test", "test/")) {
            assertFalse(phonePath(path))
        }
        for (path in listOf(".test", "文稿/周一报告.md", "two words.txt", "A folder/1.csv")) assertTrue(phonePath(path))
        assertNotEquals(PhoneFolders.key("a", "b"), PhoneFolders.key("b", "a"))
        assertNotEquals(PhoneFolders.key("a", "b"), PhoneFolders.key("a", "B"))
    }

    @Test fun fileConsentCoversExactlyThatLeafAndItsAncestors() {
        val read = checkNotNull(PhoneFileRequest.parse("read_file", "Read a", "/home/phone/文稿/a.txt", true))
        assertEquals("文稿/a.txt", read.detail)
        assertTrue(read.visible("文稿", true))
        assertTrue(read.visible("文稿/a.txt", false))
        assertFalse(read.visible("文稿", false))
        assertFalse(read.visible("文稿/a.txt", true))
        assertFalse(read.visible("文稿/a.txt.bak", false))
        assertFalse(read.visible("文稿/b.txt", false))
        assertFalse(read.canSave("文稿/a.txt"))
        val write = checkNotNull(PhoneFileRequest.parse("write_file", "Write 文稿/a.txt", "contents", true))
        assertTrue(write.canSave("文稿/a.txt"))
        assertFalse(write.canSave("文稿/b.txt"))
        assertNull(PhoneFileRequest.parse("write_file", "Write a", "contents", false))
        assertNull(PhoneFileRequest.parse("read_file", "Read a", "/data/private", false))
        assertNull(PhoneFileRequest.parse("read_file", "Read a", "../a", false))
        assertNull(PhoneFileRequest.parse("read_file", "Read a", "a\nb", false))
    }

    @Test fun folderWideApprovalsDoNotSilentlyGetWriteAccess() {
        val search = checkNotNull(PhoneFileRequest.parse("search_files", "search", """{"pattern":"时间","path":"."}""", true))
        assertEquals("时间", search.detail)
        assertNull(search.path)
        assertFalse(search.canSave("a"))
        val command = checkNotNull(PhoneFileRequest.parse("terminal", "Run a command", "pwd", false))
        assertEquals("pwd", command.detail)
        assertTrue(command.visible("notes", true))
        assertFalse(command.canSave("a"))
        assertNull(PhoneFileRequest.parse("unknown", "unknown", "", true))
    }

    @Test fun truncationIsInBytesAndKeepsTheTail() {
        val output = deviceOutput("你好".repeat(200000) + "OK", 0, false)
        assertTrue(output.getBoolean("truncated"))
        assertTrue(output.getString("output").encodeToByteArray().size <= 1024 * 1024)
        assertFalse(output.getString("output").contains('\uFFFD'))
        assertTrue(output.getString("output").endsWith("OK"))
    }

    @Test fun phoneFolderMatchesOwnerProfileIsolatesOwnerProfileAndLegacyRecords() {
        val ownerA = "https://site-a.invalid|nous|user-a"
        val ownerB = "https://site-a.invalid|nous|user-b"
        val ghostKey = PhoneFolders.key(ownerA, "ghost")
        val keeperKey = PhoneFolders.key(ownerA, "keeper")
        val otherOwnerKey = PhoneFolders.key(ownerB, "ghost")

        fun record(
            owner: String,
            profile: String?,
        ): JSONObject =
            JSONObject()
                .put("tree", "content://docs/tree/shared")
                .put("label", "Shared")
                .put("edit", true)
                .put("revision", "rev-1")
                .put("owner", phoneTextDigest(owner))
                .put("site", phoneTextDigest("https://site-a.invalid"))
                .put("id", "dev-1")
                .apply { if (profile != null) put("profile", profile) }

        val ghostRecord = record(ownerA, "ghost")
        val keeperRecord = record(ownerA, "keeper")
        val otherOwnerRecord = record(ownerB, "ghost")
        val legacyWithoutProfile = record(ownerA, null)

        assertTrue(phoneFolderMatchesOwnerProfile(ghostKey, ghostRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(ghostKey, ghostRecord, ownerA) { it == "keeper" })
        assertFalse(phoneFolderMatchesOwnerProfile(keeperKey, keeperRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(otherOwnerKey, otherOwnerRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(keeperKey, ghostRecord, ownerA) { it == "ghost" })
        assertFalse(phoneFolderMatchesOwnerProfile(ghostKey, legacyWithoutProfile, ownerA) { true })
    }

    @Test
    fun bindSubjectPolicyImmediatelyDismissesPromptAndCancelsLeaseOnFilesRevocationWithoutRetire() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-a")
            val cancelledIds = mutableListOf<String>()
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                    allFilesOsPermissionGranted = { true },
                )
            try {
                store.upsert(ph09Grant("g-rev-auto", ops = setOf(MobileOperationType.READ), mode = MobileConfirmationMode.AUTO_IN_SCOPE))
                store.upsert(ph09Grant("g-rev-ask", ops = setOf(MobileOperationType.EXECUTE), mode = MobileConfirmationMode.ALWAYS_ASK))
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val shellReq = requireNotNull(PhoneFileRequest.parse("terminal", "pwd", "pwd", false))
                val liveLease =
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = readReq,
                        deadline = Long.MAX_VALUE,
                        requestId = "ph09-rev-lease",
                        sessionId = "sess-ph09",
                    )
                var promptResult: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        promptResult =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = shellReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "ph09-rev-prompt",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                assertTrue(liveLease.allowed)
                assertEquals(1, pendingPrompts().size)
                assertTrue(PhonePermissions.hasActiveLease("ph09-rev-lease"))
                assertFalse(store.isRetired(ph09Subject))

                store.revokeCapability(ph09Subject, MobileCapability.FILES, nowWall + 10L)
                promptJob.join()

                assertFalse(store.isRetired(ph09Subject))
                assertTrue(pendingPrompts().isEmpty())
                assertFalse(requireNotNull(promptResult).allowed)
                assertEquals(PHONE_OUTCOME_INVALID_CODE, requireNotNull(promptResult).denialCode)
                assertFalse(PhonePermissions.hasActiveLease("ph09-rev-lease"))
                assertFalse(liveLease.isStillValid())
                assertEquals(listOf("ph09-rev-lease"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-rev-lease" }
                        .status,
                )
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-rev-prompt" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun bindSubjectPolicyImmediatelyDismissesPromptAndCancelsLeaseOnDenyWithoutRetire() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-deny")
            val cancelledIds = mutableListOf<String>()
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                    allFilesOsPermissionGranted = { true },
                )
            try {
                store.upsert(ph09Grant("g-deny-allow", ops = setOf(MobileOperationType.READ), mode = MobileConfirmationMode.AUTO_IN_SCOPE))
                store.upsert(ph09Grant("g-deny-ask", ops = setOf(MobileOperationType.EXECUTE), mode = MobileConfirmationMode.ALWAYS_ASK))
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val shellReq = requireNotNull(PhoneFileRequest.parse("terminal", "pwd", "pwd", false))
                val liveLease =
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = readReq,
                        deadline = Long.MAX_VALUE,
                        requestId = "ph09-deny-lease",
                        sessionId = "sess-ph09",
                    )
                var promptResult: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        promptResult =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = shellReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "ph09-deny-prompt",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                assertTrue(liveLease.allowed)
                assertEquals(1, pendingPrompts().size)
                assertTrue(PhonePermissions.hasActiveLease("ph09-deny-lease"))

                store.upsert(
                    ph09Grant(
                        grantId = "g-explicit-deny",
                        ops = emptySet(),
                        mode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.DENY,
                        createdAtWallMs = nowWall + 5L,
                    ),
                )
                promptJob.join()

                assertFalse(store.isRetired(ph09Subject))
                assertTrue(pendingPrompts().isEmpty())
                assertFalse(requireNotNull(promptResult).allowed)
                assertFalse(PhonePermissions.hasActiveLease("ph09-deny-lease"))
                assertFalse(liveLease.isStillValid())
                assertEquals(listOf("ph09-deny-lease"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-deny-lease" }
                        .status,
                )
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-deny-prompt" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun bindSubjectPolicyImmediatelyDismissesPromptAndCancelsLeaseOnExpirationWithoutRetire() =
        runTest {
            var nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-exp")
            val cancelledIds = mutableListOf<String>()
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                    allFilesOsPermissionGranted = { true },
                )
            try {
                store.upsert(
                    ph09Grant(
                        grantId = "g-exp-auto",
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.TIMED_CUSTOM,
                        expiresAtWallMs = nowWall + 1_000L,
                    ),
                )
                store.upsert(
                    ph09Grant(
                        grantId = "g-exp-ask",
                        ops = setOf(MobileOperationType.EXECUTE),
                        mode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.TIMED_CUSTOM,
                        expiresAtWallMs = nowWall + 1_000L,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val shellReq = requireNotNull(PhoneFileRequest.parse("terminal", "pwd", "pwd", false))
                val liveLease =
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = readReq,
                        deadline = Long.MAX_VALUE,
                        requestId = "ph09-exp-lease",
                        sessionId = "sess-ph09",
                    )
                var promptResult: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        promptResult =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = shellReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "ph09-exp-prompt",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                assertTrue(liveLease.allowed)
                assertEquals(1, pendingPrompts().size)
                assertTrue(PhonePermissions.hasActiveLease("ph09-exp-lease"))

                // Advance past expiresAtWallMs and trigger store listener without bumping generations or retiring.
                nowWall += 1_500L
                store.pruneInactive(ph09Subject, nowWall)
                promptJob.join()

                assertFalse(store.isRetired(ph09Subject))
                assertTrue(pendingPrompts().isEmpty())
                assertFalse(requireNotNull(promptResult).allowed)
                assertFalse(PhonePermissions.hasActiveLease("ph09-exp-lease"))
                assertFalse(liveLease.isStillValid())
                assertEquals(listOf("ph09-exp-lease"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-exp-lease" }
                        .status,
                )
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-exp-prompt" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun bindSubjectPolicyAndRevocationObserverCancelNarrowedRootScopeWithoutRetire() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-narrow")
            val cancelledIds = mutableListOf<String>()
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                )
            try {
                val initialGrant =
                    ph09Grant(
                        grantId = "g-narrow",
                        tier = FileAccessTier.SPECIFIC_FOLDERS,
                        roots = setOf(ph09RootA, ph09RootB),
                        ops = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ).copy(operationConfirmationOverrides = mapOf(MobileOperationType.EXECUTE to MobileConfirmationMode.ALWAYS_ASK))
                store.upsert(initialGrant)
                assertTrue(
                    filesGrantStateAllowsScope(store, ph09Subject, setOf(ph09RootA), MobileOperationType.READ, null, "sess-ph09", nowWall),
                )
                assertTrue(
                    filesGrantStateAllowsScope(
                        store,
                        ph09Subject,
                        setOf(ph09RootA),
                        MobileOperationType.EXECUTE,
                        null,
                        "sess-ph09",
                        nowWall,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val shellReq = requireNotNull(PhoneFileRequest.parse("terminal", "pwd", "pwd", false))
                val policyCtx =
                    PhoneFilePolicyContext(
                        subject = ph09Subject,
                        policyEngine = engine,
                        coordinator = coordinator,
                        sessionId = { "sess-ph09" },
                        nowWallMs = { nowWall },
                        rootOverride = ph09RootA,
                        onCancelActive = { cancelledIds.add(it) },
                        store = store,
                    )
                val decision =
                    evaluatePhoneFileAccess(ph09RootA, false, readReq, policyCtx, requestId = "ph09-narrow-lease")
                        as PhoneFileAccessDecision.AllowAutonomous
                val rootALease =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = true,
                        requestId = "ph09-narrow-lease",
                        handle = decision.handle,
                        coordinator = coordinator,
                        nowWallMs = { nowWall },
                        onFinish = { activeLeasesMap().remove("ph09-narrow-lease") },
                        folder = folderA,
                        subject = ph09Subject,
                        requestedRoots = setOf(ph09RootA),
                        operation = MobileOperationType.READ,
                        sessionId = "sess-ph09",
                        onCancelActive = { cancelledIds.add(it) },
                        requiresPermittingGrant = true,
                    )
                activeLeasesMap()["ph09-narrow-lease"] = rootALease

                var promptResult: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        promptResult =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = shellReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "ph09-narrow-prompt",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                val choice = pendingPrompts().single()
                setChoiceField(choice, "requestedRoots", setOf(ph09RootA))
                setChoiceField(choice, "hadPermittingFilesGrant", true)

                // Narrow scope so ONLY rootB remains permitted.
                store.upsert(
                    initialGrant.copy(
                        dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(ph09RootB)),
                    ),
                )
                assertFalse(
                    filesGrantStateAllowsScope(store, ph09Subject, setOf(ph09RootA), MobileOperationType.READ, null, "sess-ph09", nowWall),
                )
                assertTrue(
                    filesGrantStateAllowsScope(store, ph09Subject, setOf(ph09RootB), MobileOperationType.READ, null, "sess-ph09", nowWall),
                )
                promptJob.join()
                assertFalse(store.isRetired(ph09Subject))
                assertTrue(pendingPrompts().isEmpty())
                assertFalse(requireNotNull(promptResult).allowed)
                assertFalse(PhonePermissions.hasActiveLease("ph09-narrow-lease"))
                assertFalse(rootALease.isStillValid())
                assertEquals(listOf("ph09-narrow-lease"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-narrow-lease" }
                        .status,
                )
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-narrow-prompt" }
                        .status,
                )

                // Verify attachRevocationObserver cancels a handle-less lease strictly via narrowed scope.
                val storeNarrow = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
                val observerCancelled = mutableListOf<String>()
                val observer =
                    PhonePermissions.attachRevocationObserver(
                        store = storeNarrow,
                        subject = ph09Subject,
                        folder = folderA,
                        nowWallMs = { nowWall },
                        onCancelActive = { observerCancelled.add(it) },
                    )
                try {
                    storeNarrow.upsert(
                        ph09Grant(
                            grantId = "g-only-roots",
                            tier = FileAccessTier.SPECIFIC_FOLDERS,
                            roots = setOf(ph09RootA, ph09RootB),
                            mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        ),
                    )
                    val leaseA =
                        PhoneFileExecutionLease(
                            allowed = true,
                            autonomous = true,
                            requestId = "obs-lease-a",
                            handle = null,
                            coordinator = null,
                            onFinish = { activeLeasesMap().remove("obs-lease-a") },
                            folder = folderA,
                            subject = ph09Subject,
                            requestedRoots = setOf(ph09RootA),
                            operation = MobileOperationType.READ,
                            onCancelActive = { observerCancelled.add(it) },
                            requiresPermittingGrant = true,
                        )
                    activeLeasesMap()["obs-lease-a"] = leaseA
                    storeNarrow.upsert(
                        ph09Grant(
                            grantId = "g-only-roots",
                            tier = FileAccessTier.SPECIFIC_FOLDERS,
                            roots = setOf(ph09RootB),
                            mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        ),
                    )
                    assertFalse(
                        filesGrantStateAllowsScope(
                            storeNarrow,
                            ph09Subject,
                            setOf(ph09RootA),
                            MobileOperationType.READ,
                            null,
                            null,
                            nowWall,
                        ),
                    )
                    assertTrue(
                        filesGrantStateAllowsScope(
                            storeNarrow,
                            ph09Subject,
                            setOf(ph09RootB),
                            MobileOperationType.READ,
                            null,
                            null,
                            nowWall,
                        ),
                    )
                    assertFalse(PhonePermissions.hasActiveLease("obs-lease-a"))
                    assertEquals(listOf("obs-lease-a"), observerCancelled)
                } finally {
                    observer.close()
                }
            } finally {
                binding.close()
            }
        }

    @Test
    fun bindSubjectPolicyDoesNotDismissNoGrantPromptOnUnrelatedCapabilityChange() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-unrelated")
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                )
            try {
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                var promptResult: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        promptResult =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = readReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "ph09-no-grant-prompt",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                assertEquals(1, pendingPrompts().size)

                // Updating an unrelated capability must not dismiss an open NO_GRANT FILES prompt.
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "g-unrelated-location",
                        subject = ph09Subject,
                        capability = MobileCapability.LOCATION,
                        allowedOperations = setOf(MobileOperationType.READ),
                        dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        createdAtWallMs = nowWall + 1L,
                    ),
                )
                assertEquals(1, pendingPrompts().size)

                val decidedClass =
                    Class.forName("app.hermes.android.PhonePermissions\$PhonePromptResult\$Decided")
                val allowOnce =
                    decidedClass
                        .getDeclaredConstructor(PhonePromptDecision::class.java)
                        .apply { isAccessible = true }
                        .newInstance(PhonePromptDecision.ALLOW_ONCE)
                decisionDeferred(pendingPrompts().single()).complete(allowOnce)
                promptJob.join()
                assertTrue(requireNotNull(promptResult).allowed)
            } finally {
                binding.close()
            }
        }

    @Test
    fun coordinatorRevokeCapabilityReturnsOneWhenBindSubjectPolicyIsActive() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-coord-count")
            val cancelledIds = mutableListOf<String>()
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                    allFilesOsPermissionGranted = { true },
                )
            try {
                store.upsert(ph09Grant("g-coord-count", ops = setOf(MobileOperationType.READ), mode = MobileConfirmationMode.AUTO_IN_SCOPE))
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val lease =
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = readReq,
                        deadline = Long.MAX_VALUE,
                        requestId = "ph09-coord-count-lease",
                        sessionId = "sess-ph09",
                    )
                assertTrue(lease.allowed)
                assertTrue(PhonePermissions.hasActiveLease("ph09-coord-count-lease"))

                val cancelledCount = coordinator.revokeCapability(ph09Subject, MobileCapability.FILES, nowWall + 10L)

                assertEquals(1, cancelledCount)
                assertFalse(store.isRetired(ph09Subject))
                assertFalse(PhonePermissions.hasActiveLease("ph09-coord-count-lease"))
                assertFalse(lease.isStillValid())
                assertEquals(listOf("ph09-coord-count-lease"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "ph09-coord-count-lease" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun consumedOnceLeaseSurvivesSelfConsumptionAndCancelsOnGenBumpScopeCapDenyAndRevoke() =
        runTest {
            val cases = listOf("bump_cap_gen", "scope_cap", "deny", "explicit_revoke")
            val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
            for (invalidation in cases) {
                val nowWall = ph09BaseWallMs
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
                val coordinator = MobileExecutionCoordinator(store) { nowWall }
                val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-once-$invalidation")
                val cancelledIds = mutableListOf<String>()
                val requestId = "ph09-once-$invalidation"
                val grantId = "g-once-$invalidation"
                val binding =
                    PhonePermissions.bindSubjectPolicy(
                        store = store,
                        coordinator = coordinator,
                        subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                        sessionId = { "sess-ph09" },
                        nowWallMs = { nowWall },
                        onCancelActive = { cancelledIds.add(it) },
                        allFilesOsPermissionGranted = { true },
                    )
                try {
                    store.upsert(
                        ph09Grant(
                            grantId = grantId,
                            ops = setOf(MobileOperationType.READ),
                            mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                            duration = MobileGrantDuration.ONCE,
                        ),
                    )
                    val lease =
                        PhonePermissions.beginAccess(
                            folder = folderA,
                            access = readReq,
                            deadline = Long.MAX_VALUE,
                            requestId = requestId,
                            sessionId = "sess-ph09",
                        )
                    assertTrue(invalidation, lease.allowed)
                    assertTrue(invalidation, requireNotNull(lease.handle).consumedBySelf.get())
                    assertTrue(invalidation, lease.isStillValid())
                    assertTrue(invalidation, PhonePermissions.hasActiveLease(requestId))

                    when (invalidation) {
                        "bump_cap_gen" -> store.bumpCapabilityGeneration(ph09Subject, MobileCapability.FILES)
                        "scope_cap" ->
                            coordinator.activateSessionScopeCap(
                                ph09Subject,
                                MobileSessionScopeCap(
                                    allowedOperations = emptySet(),
                                    allowedCapabilities = emptySet(),
                                ),
                                nowWall + 5L,
                            )
                        "deny" ->
                            store.upsert(
                                ph09Grant(
                                    grantId = "g-once-deny-$invalidation",
                                    ops = emptySet(),
                                    mode = MobileConfirmationMode.ALWAYS_ASK,
                                    duration = MobileGrantDuration.DENY,
                                    createdAtWallMs = nowWall + 5L,
                                ),
                            )
                        "explicit_revoke" -> store.revokeGrant(ph09Subject, grantId, nowWall + 5L)
                    }

                    assertFalse(invalidation, PhonePermissions.hasActiveLease(requestId))
                    assertFalse(invalidation, lease.isStillValid())
                    assertEquals(invalidation, listOf(requestId), cancelledIds)
                    assertEquals(
                        invalidation,
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                        coordinator.ledgerFlow
                            .value
                            .single { it.requestId == requestId }
                            .status,
                    )
                } finally {
                    binding.close()
                }
            }
        }

    @Test
    fun compositeCancelFromRevocationMarksAllChildrenCancelledByRevocation() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-comp-a")
            val folderB = allocatePh09Folder("RootB", edit = false, revision = "rev-comp-b")
            val cancelledCallbacks = mutableListOf<String>()
            store.upsert(
                ph09Grant(
                    grantId = "g-comp",
                    tier = FileAccessTier.SPECIFIC_FOLDERS,
                    roots = setOf(ph09RootA, ph09RootB),
                    ops = setOf(MobileOperationType.READ),
                    mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                ),
            )
            val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
            var siblingLease: PhoneFileExecutionLease? = null
            val ctxA =
                PhoneFilePolicyContext(
                    subject = ph09Subject,
                    policyEngine = engine,
                    coordinator = coordinator,
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    rootOverride = ph09RootA,
                    store = store,
                )
            val ctxB =
                PhoneFilePolicyContext(
                    subject = ph09Subject,
                    policyEngine = engine,
                    coordinator = coordinator,
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    rootOverride = ph09RootB,
                    store = store,
                )
            val decisionA =
                evaluatePhoneFileAccess(
                    folderRoot = ph09RootA,
                    folderEditable = false,
                    access = readReq,
                    policyContext = ctxA,
                    requestId = "comp-child-a",
                    onCancel = {
                        cancelledCallbacks.add("comp-child-a")
                        // Simulate executeMultiRootAcquisition cleanupChildren calling finish(false) on sibling.
                        siblingLease?.finish(succeeded = false, error = "sibling cleanup")
                    },
                ) as PhoneFileAccessDecision.AllowAutonomous
            val decisionB =
                evaluatePhoneFileAccess(
                    folderRoot = ph09RootB,
                    folderEditable = false,
                    access = readReq,
                    policyContext = ctxB,
                    requestId = "comp-child-b",
                    onCancel = { cancelledCallbacks.add("comp-child-b") },
                ) as PhoneFileAccessDecision.AllowAutonomous
            val childA =
                PhoneFileExecutionLease(
                    allowed = true,
                    autonomous = true,
                    requestId = "comp-child-a",
                    handle = decisionA.handle,
                    coordinator = coordinator,
                    nowWallMs = { nowWall },
                    onFinish = { activeLeasesMap().remove("comp-child-a") },
                    folder = folderA,
                    subject = ph09Subject,
                    requestedRoots = setOf(ph09RootA),
                    operation = MobileOperationType.READ,
                    requiresPermittingGrant = true,
                )
            val childB =
                PhoneFileExecutionLease(
                    allowed = true,
                    autonomous = true,
                    requestId = "comp-child-b",
                    handle = decisionB.handle,
                    coordinator = coordinator,
                    nowWallMs = { nowWall },
                    onFinish = { activeLeasesMap().remove("comp-child-b") },
                    folder = folderB,
                    subject = ph09Subject,
                    requestedRoots = setOf(ph09RootB),
                    operation = MobileOperationType.READ,
                    requiresPermittingGrant = true,
                )
            siblingLease = childB
            val composite =
                PhoneFileExecutionLease(
                    allowed = true,
                    autonomous = true,
                    requestId = "comp-parent",
                    handle = null,
                    coordinator = null,
                    childLeases = listOf(childA, childB),
                    onFinish = {
                        activeLeasesMap().remove("comp-parent")
                        activeLeasesMap().remove("comp-child-a")
                        activeLeasesMap().remove("comp-child-b")
                    },
                )
            activeLeasesMap()["comp-child-a"] = childA
            activeLeasesMap()["comp-child-b"] = childB
            activeLeasesMap()["comp-parent"] = composite

            composite.cancelFromRevocation(nowWall + 10L)

            assertTrue(activeLeasesMap().isEmpty())
            assertFalse(childA.isStillValid())
            assertFalse(childB.isStillValid())
            assertEquals(listOf("comp-child-a", "comp-child-b"), cancelledCallbacks)
            assertEquals(
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                coordinator.ledgerFlow
                    .value
                    .single { it.requestId == "comp-child-a" }
                    .status,
            )
            assertEquals(
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                coordinator.ledgerFlow
                    .value
                    .single { it.requestId == "comp-child-b" }
                    .status,
            )
        }

    @Test
    fun bindSubjectPolicyRevokeCapabilityRunsTwoPassFenceAcrossChildrenAndComposite() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-2p-a")
            val folderB = allocatePh09Folder("RootB", edit = false, revision = "rev-2p-b")
            val cancelledCallbacks = mutableListOf<String>()
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target ->
                        if (target === folderA || target === folderB) ph09Subject else null
                    },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                )
            try {
                store.upsert(
                    ph09Grant(
                        grantId = "g-2p",
                        tier = FileAccessTier.SPECIFIC_FOLDERS,
                        roots = setOf(ph09RootA, ph09RootB),
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                var leaseA: PhoneFileExecutionLease? = null
                var leaseB: PhoneFileExecutionLease? = null
                val ctxA =
                    PhoneFilePolicyContext(
                        subject = ph09Subject,
                        policyEngine = engine,
                        coordinator = coordinator,
                        sessionId = { "sess-ph09" },
                        nowWallMs = { nowWall },
                        rootOverride = ph09RootA,
                        store = store,
                    )
                val ctxB =
                    PhoneFilePolicyContext(
                        subject = ph09Subject,
                        policyEngine = engine,
                        coordinator = coordinator,
                        sessionId = { "sess-ph09" },
                        nowWallMs = { nowWall },
                        rootOverride = ph09RootB,
                        store = store,
                    )
                // Regardless of ConcurrentHashMap iteration order, neither sibling may mark the other FAILED.
                val decisionA =
                    evaluatePhoneFileAccess(
                        folderRoot = ph09RootA,
                        folderEditable = false,
                        access = readReq,
                        policyContext = ctxA,
                        requestId = "twopass-child-a",
                        onCancel = {
                            cancelledCallbacks.add("twopass-child-a")
                            leaseB?.finish(succeeded = false, error = "sibling cleanup from A")
                        },
                    ) as PhoneFileAccessDecision.AllowAutonomous
                val decisionB =
                    evaluatePhoneFileAccess(
                        folderRoot = ph09RootB,
                        folderEditable = false,
                        access = readReq,
                        policyContext = ctxB,
                        requestId = "twopass-child-b",
                        onCancel = {
                            cancelledCallbacks.add("twopass-child-b")
                            leaseA?.finish(succeeded = false, error = "sibling cleanup from B")
                        },
                    ) as PhoneFileAccessDecision.AllowAutonomous
                val childA =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = true,
                        requestId = "twopass-child-a",
                        handle = decisionA.handle,
                        coordinator = coordinator,
                        nowWallMs = { nowWall },
                        onFinish = { activeLeasesMap().remove("twopass-child-a") },
                        folder = folderA,
                        subject = ph09Subject,
                        requestedRoots = setOf(ph09RootA),
                        operation = MobileOperationType.READ,
                        requiresPermittingGrant = true,
                    )
                val childB =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = true,
                        requestId = "twopass-child-b",
                        handle = decisionB.handle,
                        coordinator = coordinator,
                        nowWallMs = { nowWall },
                        onFinish = { activeLeasesMap().remove("twopass-child-b") },
                        folder = folderB,
                        subject = ph09Subject,
                        requestedRoots = setOf(ph09RootB),
                        operation = MobileOperationType.READ,
                        requiresPermittingGrant = true,
                    )
                leaseA = childA
                leaseB = childB
                val composite =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = true,
                        requestId = "twopass-parent",
                        handle = null,
                        coordinator = null,
                        childLeases = listOf(childA, childB),
                        onFinish = {
                            activeLeasesMap().remove("twopass-parent")
                            activeLeasesMap().remove("twopass-child-a")
                            activeLeasesMap().remove("twopass-child-b")
                        },
                    )
                activeLeasesMap()["twopass-child-a"] = childA
                activeLeasesMap()["twopass-child-b"] = childB
                activeLeasesMap()["twopass-parent"] = composite

                store.revokeCapability(ph09Subject, MobileCapability.FILES, nowWall + 10L)

                assertFalse(store.isRetired(ph09Subject))
                assertTrue(activeLeasesMap().isEmpty())
                assertFalse(childA.isStillValid())
                assertFalse(childB.isStillValid())
                assertFalse(composite.isStillValid())
                assertEquals(listOf("twopass-child-a", "twopass-child-b"), cancelledCallbacks.sorted())
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "twopass-child-a" }
                        .status,
                )
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "twopass-child-b" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun allFilesGrantWithoutOsPermissionFailsClosedAndCancelsOnOsFlip() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-all-files-os")
            val cancelledIds = mutableListOf<String>()
            var hasOsPermission = false
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                    allFilesOsPermissionGranted = { hasOsPermission },
                )
            try {
                store.upsert(
                    ph09Grant(
                        grantId = "g-all-auto",
                        tier = FileAccessTier.ALL_FILES,
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.ONCE,
                    ),
                )
                assertFalse(
                    filesGrantStateAllowsScope(
                        store = store,
                        subject = ph09Subject,
                        roots = setOf(ph09RootA),
                        operation = MobileOperationType.READ,
                        taskId = null,
                        sessionId = "sess-ph09",
                        nowWallMs = nowWall,
                        hasAllFilesOsPermission = false,
                    ),
                )
                assertFalse(
                    filesGrantStateAllowsScope(
                        store = store,
                        subject = ph09Subject,
                        roots = emptySet(),
                        operation = MobileOperationType.READ,
                        taskId = null,
                        sessionId = "sess-ph09",
                        nowWallMs = nowWall,
                        hasAllFilesOsPermission = false,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val deniedCtx =
                    PhoneFilePolicyContext(
                        subject = ph09Subject,
                        policyEngine = engine,
                        coordinator = coordinator,
                        sessionId = { "sess-ph09" },
                        nowWallMs = { nowWall },
                        rootOverride = ph09RootA,
                        store = store,
                        allFilesOsPermissionGranted = { false },
                    )
                val decisionOff = evaluatePhoneFileAccess(ph09RootA, false, readReq, deniedCtx, requestId = "all-off")
                assertTrue(decisionOff is PhoneFileAccessDecision.PromptUser)
                assertEquals(ConfirmationReason.OUT_OF_SCOPE, (decisionOff as PhoneFileAccessDecision.PromptUser).reason)

                hasOsPermission = true
                assertTrue(
                    filesGrantStateAllowsScope(
                        store = store,
                        subject = ph09Subject,
                        roots = setOf(ph09RootA),
                        operation = MobileOperationType.READ,
                        taskId = null,
                        sessionId = "sess-ph09",
                        nowWallMs = nowWall,
                        hasAllFilesOsPermission = true,
                    ),
                )
                val liveLease =
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = readReq,
                        deadline = Long.MAX_VALUE,
                        requestId = "all-once-live",
                        sessionId = "sess-ph09",
                    )
                assertTrue(liveLease.allowed)
                assertTrue(liveLease.autonomous)
                assertTrue(liveLease.isStillValid())

                // Flip OS permission off and notify store -> self-consumed ONCE ALL_FILES lease cancels immediately.
                hasOsPermission = false
                store.pruneInactive(ph09Subject, nowWall + 5L)
                assertFalse(PhonePermissions.hasActiveLease("all-once-live"))
                assertFalse(liveLease.isStillValid())
                assertEquals(listOf("all-once-live"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "all-once-live" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun mixedSpecificAlwaysAskAndAllFilesAutoWithoutOsPermissionNeverEscalates() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-mixed-no-os")
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    allFilesOsPermissionGranted = { false },
                )
            try {
                store.upsert(
                    ph09Grant(
                        grantId = "g-specific-ask",
                        tier = FileAccessTier.SPECIFIC_FOLDERS,
                        roots = setOf(ph09RootA),
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.ALWAYS_ASK,
                        createdAtWallMs = nowWall,
                    ),
                )
                store.upsert(
                    ph09Grant(
                        grantId = "g-all-auto-no-os",
                        tier = FileAccessTier.ALL_FILES,
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        createdAtWallMs = nowWall + 10L,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val policyCtx =
                    PhoneFilePolicyContext(
                        subject = ph09Subject,
                        policyEngine = engine,
                        coordinator = coordinator,
                        sessionId = { "sess-ph09" },
                        nowWallMs = { nowWall },
                        rootOverride = ph09RootA,
                        store = store,
                        allFilesOsPermissionGranted = { false },
                    )
                val decision = evaluatePhoneFileAccess(ph09RootA, false, readReq, policyCtx, requestId = "mixed-no-os")
                assertTrue(decision is PhoneFileAccessDecision.PromptUser)
                assertEquals(ConfirmationReason.USER_ALWAYS_ASK, (decision as PhoneFileAccessDecision.PromptUser).reason)

                var promptResult: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        promptResult =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = readReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "mixed-no-os-prompt",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                assertEquals(1, pendingPrompts().size)
                val deny =
                    Class
                        .forName("app.hermes.android.PhonePermissions\$PhonePromptResult\$Decided")
                        .getDeclaredConstructor(PhonePromptDecision::class.java)
                        .apply { isAccessible = true }
                        .newInstance(PhonePromptDecision.DENY)
                decisionDeferred(pendingPrompts().single()).complete(deny)
                promptJob.join()
                assertFalse(requireNotNull(promptResult).allowed)
            } finally {
                binding.close()
            }
        }

    @Test
    fun leaseIsStillValidAndRecheckFilesPolicyCatchMidSessionAllFilesOsRevocation() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-mid-os-revoke")
            val cancelledIds = mutableListOf<String>()
            var hasOsPermission = true
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    onCancelActive = { cancelledIds.add(it) },
                    allFilesOsPermissionGranted = { hasOsPermission },
                )
            try {
                store.upsert(
                    ph09Grant(
                        grantId = "g-all-persistent",
                        tier = FileAccessTier.ALL_FILES,
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                val lease =
                    PhonePermissions.beginAccess(
                        folder = folderA,
                        access = readReq,
                        deadline = Long.MAX_VALUE,
                        requestId = "all-persist-live",
                        sessionId = "sess-ph09",
                    )
                assertTrue(lease.allowed)
                assertTrue(lease.isStillValid())

                // Flip OS permission off WITHOUT calling store.pruneInactive(...).
                hasOsPermission = false
                assertFalse(lease.isStillValid())

                // ON_RESUME recheck cancels active lease immediately without needing a store mutation.
                PhonePermissions.recheckFilesPolicy()
                assertFalse(PhonePermissions.hasActiveLease("all-persist-live"))
                assertEquals(listOf("all-persist-live"), cancelledIds)
                assertEquals(
                    MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    coordinator.ledgerFlow
                        .value
                        .single { it.requestId == "all-persist-live" }
                        .status,
                )
            } finally {
                binding.close()
            }
        }

    @Test
    fun explicitAllowOnceLeaseRemainsValidWhenAllFilesOsPermissionIsOff() =
        runTest {
            val nowWall = ph09BaseWallMs
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { nowWall }
            val coordinator = MobileExecutionCoordinator(store) { nowWall }
            val folderA = allocatePh09Folder("RootA", edit = false, revision = "rev-allow-once-all")
            val binding =
                PhonePermissions.bindSubjectPolicy(
                    store = store,
                    coordinator = coordinator,
                    subjectForFolder = { target -> if (target === folderA) ph09Subject else null },
                    sessionId = { "sess-ph09" },
                    nowWallMs = { nowWall },
                    allFilesOsPermissionGranted = { false },
                )
            try {
                store.upsert(
                    ph09Grant(
                        grantId = "g-all-no-os",
                        tier = FileAccessTier.ALL_FILES,
                        ops = setOf(MobileOperationType.READ),
                        mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    ),
                )
                val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", false))
                var onceLease: PhoneFileExecutionLease? = null
                val promptJob =
                    launch {
                        onceLease =
                            PhonePermissions.beginAccess(
                                folder = folderA,
                                access = readReq,
                                deadline = Long.MAX_VALUE,
                                requestId = "all-allow-once",
                                sessionId = "sess-ph09",
                            )
                    }
                runCurrent()
                assertEquals(1, pendingPrompts().size)
                val allowOnce =
                    Class
                        .forName("app.hermes.android.PhonePermissions\$PhonePromptResult\$Decided")
                        .getDeclaredConstructor(PhonePromptDecision::class.java)
                        .apply { isAccessible = true }
                        .newInstance(PhonePromptDecision.ALLOW_ONCE)
                decisionDeferred(pendingPrompts().single()).complete(allowOnce)
                promptJob.join()

                val approved = requireNotNull(onceLease)
                assertTrue(approved.allowed)
                assertFalse(approved.autonomous)
                assertFalse(approved.requiresPermittingGrant)
                assertFalse(requireNotNull(approved.handle).consumedBySelf.get())
                assertTrue(approved.isStillValid())

                // By contrast, an autonomous ALL_FILES lease without OS permission stays invalid.
                val autoLease =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = true,
                        requestId = "all-auto-no-os",
                        handle = approved.handle,
                        coordinator = coordinator,
                        nowWallMs = { nowWall },
                        folder = folderA,
                        subject = ph09Subject,
                        requestedRoots = setOf(ph09RootA),
                        operation = MobileOperationType.READ,
                        requiresPermittingGrant = true,
                        allFilesOsPermissionGranted = { false },
                        revocationStore = store,
                    )
                assertFalse(autoLease.isStillValid())
            } finally {
                binding.close()
            }
        }
}
