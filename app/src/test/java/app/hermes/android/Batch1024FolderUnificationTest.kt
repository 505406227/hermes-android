package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class Batch1024FolderUnificationTest {
    private val baseWallMs = Instant.parse("2026-06-01T08:00:00Z").toEpochMilli()
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes-b2.example",
            accountIdentity = "acct-b2",
            deviceId = "dev-b2",
            botProfile = "default",
        )
    private val folderA = "content://com.android.externalstorage.documents/tree/primary%3AFolderA"
    private val folderB = "content://com.android.externalstorage.documents/tree/primary%3AFolderB"

    @Test
    fun createAndEditAreStrictlySeparatedAcrossToolMappingApprovalAndEvaluation() {
        assertEquals(MobileOperationType.CREATE, phoneToolOperation("write_file", targetExists = false))
        assertEquals(MobileOperationType.UPDATE, phoneToolOperation("write_file", targetExists = true))
        assertEquals(MobileOperationType.UPDATE, phoneToolOperation("write_file", targetExists = null))
        assertEquals(MobileOperationType.UPDATE, phoneToolOperation("patch", targetExists = false))
        assertEquals(MobileOperationType.READ, phoneToolOperation("read_file", targetExists = null))
        assertEquals(MobileOperationType.EXECUTE, phoneToolOperation("terminal", targetExists = null))

        assertEquals(setOf(MobileOperationType.CREATE), approvedOperationsForAccess("write_file", true, targetExists = false))
        assertEquals(setOf(MobileOperationType.UPDATE), approvedOperationsForAccess("write_file", true, targetExists = true))
        assertEquals(emptySet<MobileOperationType>(), approvedOperationsForAccess("write_file", true, targetExists = null))
        assertEquals(setOf(MobileOperationType.UPDATE), approvedOperationsForAccess("patch", true))
        assertEquals(emptySet<MobileOperationType>(), approvedOperationsForAccess("patch", false))

        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val policyEngine = MobileGrantPolicyEngine(store, coordinator)
        val policyCtx =
            PhoneFilePolicyContext(
                subject = subject,
                policyEngine = policyEngine,
                store = store,
                coordinator = coordinator,
                nowWallMs = { baseWallMs },
                inForeground = { true },
                screenUnlocked = { true },
            )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "files-mode-1",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        val writeReq = requireNotNull(PhoneFileRequest.parse("write_file", "Write notes.md", "notes.md", true))
        val patchReq = requireNotNull(PhoneFileRequest.parse("patch", "Patch notes.md", "notes.md", true))

        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = false)
                is PhoneFileAccessDecision.AllowAutonomous,
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = true)
                is PhoneFileAccessDecision.PromptUser,
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, patchReq, policyCtx)
                is PhoneFileAccessDecision.PromptUser,
        )

        // Replace the same grantId to switch from CREATE to UPDATE.
        store.upsert(
            MobileCapabilityGrant(
                grantId = "files-mode-1",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs + 10L,
            ),
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = false)
                is PhoneFileAccessDecision.PromptUser,
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = true)
                is PhoneFileAccessDecision.AllowAutonomous,
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, patchReq, policyCtx)
                is PhoneFileAccessDecision.AllowAutonomous,
        )

        // Two coexisting grants combine their permitted operations until one is revoked.
        val createGrant =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "files-coexist-create",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.CREATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 20L,
                ),
            )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = false)
                is PhoneFileAccessDecision.AllowAutonomous,
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = true)
                is PhoneFileAccessDecision.AllowAutonomous,
        )
        store.revokeGrant(subject, createGrant.grantId, baseWallMs + 30L)
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = false)
                is PhoneFileAccessDecision.PromptUser,
        )
        assertTrue(
            evaluatePhoneFileAccess(folderA, true, writeReq, policyCtx, targetExists = true)
                is PhoneFileAccessDecision.AllowAutonomous,
        )
    }

    @Test
    fun filesEditorPreservesMultiFolderRootsDisablesBatchFileWriteAndDropsDelete() {
        assertFalse(MobileOperationType.DELETE in supportedOperationsFor(MobileCapability.FILES))
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        val sanitized =
            buildSanitizedEditorGrant(
                grantId = "files-1",
                subject = subject,
                capability = MobileCapability.FILES,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.DELETE),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = linkedSetOf(folderA, folderB, folderC),
                        allowMultiFileWrite = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                nowWallMs = baseWallMs,
            )
        assertNotNull(sanitized)
        val grant = requireNotNull(sanitized)
        assertEquals(setOf(MobileOperationType.READ, MobileOperationType.CREATE), grant.allowedOperations)
        assertEquals(setOf(folderA, folderB, folderC), grant.dataScope.fileRoots)
        // Multi-root folder access is independent of single-approval multi-file write.
        assertFalse(grant.dataScope.allowMultiFileWrite)
        assertFalse(
            formatScopeSummary(
                MobileCapability.FILES,
                grant.dataScope,
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            ).contains("批量修改"),
        )
    }

    @Test
    fun evaluateFilesPermissionsGuidesReadOnlyFolderWithoutBreakingReadAccess() {
        val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val emptyScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = emptySet())
        val missingFolder =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.FILES,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = emptyScope,
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(),
                availableFolderRootsCount = 0,
                context = zhContext,
            )
        assertEquals("files.folders", missingFolder.single().id)
        assertEquals("选择共享文件夹", missingFolder.single().actionLabel)

        val folderScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA))
        val readOnlyForRead =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.FILES,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope = folderScope,
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(),
                availableFolderRootsCount = 1,
                selectedFolderWritable = false,
                context = zhContext,
            )
        assertTrue(readOnlyForRead.isEmpty())

        val readOnlyForCreate =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.FILES,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = folderScope,
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(),
                availableFolderRootsCount = 1,
                selectedFolderWritable = false,
                context = zhContext,
            )
        assertEquals("files.folders.write", readOnlyForCreate.single().id)
        assertEquals("重新选择并授予写入权限", readOnlyForCreate.single().actionLabel)
    }

    private class FakeStorageGrantBackend(
        var failSave: Boolean = false,
        var failTakePermission: Boolean = false,
        var failReleasePermission: Boolean = false,
    ) : StorageGrantBackend {
        var rawJson: String? = null
        val persisted = linkedMapOf<String, PersistedUriPermissionState>()

        override fun loadRawJson(): String? = rawJson

        override fun saveRawJson(serialized: String): Boolean {
            if (failSave) return false
            rawJson = serialized
            return true
        }

        override fun persistedUriPermissions(): List<PersistedUriPermissionState> = persisted.values.toList()

        override fun takePersistablePermission(
            treeUri: String,
            writable: Boolean,
        ) {
            if (failTakePermission) throw SecurityException("simulated takePersistablePermission failure")
            val existing = persisted[treeUri]
            persisted[treeUri] =
                PersistedUriPermissionState(
                    uri = treeUri,
                    read = true,
                    write = writable || existing?.write == true,
                )
        }

        override fun releasePersistablePermission(
            treeUri: String,
            releaseRead: Boolean,
            releaseWrite: Boolean,
        ) {
            if (failReleasePermission) throw SecurityException("simulated releasePersistablePermission failure")
            val existing = persisted[treeUri] ?: return
            val nextRead = existing.read && !releaseRead
            val nextWrite = existing.write && !releaseWrite
            if (!nextRead && !nextWrite) {
                persisted.remove(treeUri)
            } else {
                persisted[treeUri] = PersistedUriPermissionState(treeUri, nextRead, nextWrite)
            }
        }

        override fun isAllFilesAccessGranted(): Boolean = false
    }

    @Test
    fun crossServerFolderOriginHelpersAndSingleGrantRevokePreserveOtherGrantsAndServers() {
        val siteADigest = phoneTextDigest("https://hermes-a.example")
        assertTrue(folderMatchesSiteOrigin(siteADigest, "https://hermes-a.example"))
        assertTrue(folderMatchesSiteOrigin(siteADigest, "https://hermes-a.example/"))
        assertFalse(folderMatchesSiteOrigin(siteADigest, "https://hermes-b.example"))
        assertTrue(folderMatchesSiteOrigin(siteADigest, null))
        assertTrue(rawSiteMatchesOrigin("https://hermes-a.example/", "https://hermes-a.example"))
        assertFalse(rawSiteMatchesOrigin("https://hermes-b.example", "https://hermes-a.example"))

        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val g1 =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        val g2 =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 100L,
                ),
            )
        assertEquals(g2.grantId, selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 200L)?.grantId)

        // Revoking G2 leaves G1 active and selected.
        store.revokeGrant(subject, g2.grantId, baseWallMs + 300L)
        assertEquals(g1.grantId, selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 300L)?.grantId)

        // Adding a DENY grant overrides G1 and yields null.
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs + 400L,
            ),
        )
        assertNull(selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 400L))

        // Revoking the final DENY grant and G1 leaves null.
        store.revokeCapability(subject, MobileCapability.FILES, baseWallMs + 500L)
        assertNull(selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 500L))
    }

    @Test
    fun alignMultiFolderEntriesSurfacesFailuresAndNeverTouchesOtherServerOrigin() {
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = "https://hermes-a.example")
        multi.grantFolder("acct-b2", "default", folderB, "FolderB", writable = true, siteKey = "https://hermes-b.example")

        // Downgrade failure fails closed (throws instead of swallowing).
        backend.failSave = true
        try {
            alignMultiFolderEntries(
                multi = multi,
                owner = "acct-b2",
                profile = "default",
                selectedUri = folderA,
                selectedLabel = "FolderA",
                selectedEditable = false,
                site = "https://hermes-a.example",
            )
            fail("Expected downgrade failure to throw")
        } catch (_: IllegalStateException) {
        }
        assertTrue(multi.listFolders("acct-b2", "default").first { it.treeUri == folderA }.writable)

        // Successful downgrade on server A leaves server B's writable entry untouched.
        backend.failSave = false
        alignMultiFolderEntries(
            multi = multi,
            owner = "acct-b2",
            profile = "default",
            selectedUri = folderA,
            selectedLabel = "FolderA",
            selectedEditable = false,
            site = "https://hermes-a.example",
        )
        val after = multi.listFolders("acct-b2", "default")
        assertFalse(after.first { it.treeUri == folderA }.writable)
        assertTrue(after.first { it.treeUri == folderB }.writable)

        // Grant failure throws instead of silently drifting.
        val newUri = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        backend.failTakePermission = true
        try {
            alignMultiFolderEntries(
                multi = multi,
                owner = "acct-b2",
                profile = "default",
                selectedUri = newUri,
                selectedLabel = "FolderC",
                selectedEditable = true,
                site = "https://hermes-a.example",
            )
            fail("Expected grant failure to throw")
        } catch (_: IllegalStateException) {
        }
        backend.failTakePermission = false
    }

    @Test
    fun multiFolderAddModeEditAndSingleRevokePreserveSiblingScopesAndNeverGuessRoot() {
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        val site = "https://hermes-b2.example"
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        // Simulate upgraded v50/v52 state: A is read-only, B is read-write.
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = false, siteKey = site)
        multi.grantFolder("acct-b2", "default", folderB, "FolderB", writable = true, siteKey = site)

        // 1. Adding C preserves A (read-only) and B (read-write).
        val addedGrant =
            MobileCapabilityGrant(
                grantId = "multi-1",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = linkedSetOf(folderA, folderB, folderC),
                    ),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        syncMultiFolderRootsForGrant(
            multi = multi,
            owner = "acct-b2",
            profile = "default",
            grant = addedGrant,
            site = site,
            hasOsWritePermission = { it == folderC },
        )
        val afterAdd = multi.listFolders("acct-b2", "default").associateBy { it.treeUri }
        assertEquals(setOf(folderA, folderB, folderC), afterAdd.keys)
        assertFalse(afterAdd.getValue(folderA).writable)
        assertTrue(afterAdd.getValue(folderB).writable)
        assertTrue(afterAdd.getValue(folderC).writable)

        // 2. Confirmation-mode-only edit preserves A (read-only), B (writable), C (writable).
        val modeOnlyEdit = addedGrant.copy(confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE)
        syncMultiFolderRootsForGrant(
            multi = multi,
            owner = "acct-b2",
            profile = "default",
            grant = modeOnlyEdit,
            site = site,
            hasOsWritePermission = { true },
        )
        val afterModeEdit = multi.listFolders("acct-b2", "default").associateBy { it.treeUri }
        assertFalse(afterModeEdit.getValue(folderA).writable)
        assertTrue(afterModeEdit.getValue(folderB).writable)
        assertTrue(afterModeEdit.getValue(folderC).writable)

        // 3. Root resolution never guesses first() when multiple roots are authorized.
        assertNull(resolveAuthorizedRoot(afterModeEdit.values.toList(), modeOnlyEdit, null, site, baseWallMs))
        assertEquals(
            folderB,
            resolveAuthorizedRoot(afterModeEdit.values.toList(), modeOnlyEdit, folderB, site, baseWallMs)?.treeUri,
        )

        // 4. Revoking only B removes B and leaves A (read-only) and C (writable) intact.
        val revokedB = modeOnlyEdit.copy(dataScope = modeOnlyEdit.dataScope.copy(fileRoots = linkedSetOf(folderA, folderC)))
        syncMultiFolderRootsForGrant(
            multi = multi,
            owner = "acct-b2",
            profile = "default",
            grant = revokedB,
            site = site,
            hasOsWritePermission = { true },
        )
        val afterRevokeB = multi.listFolders("acct-b2", "default").associateBy { it.treeUri }
        assertEquals(setOf(folderA, folderC), afterRevokeB.keys)
        assertFalse(afterRevokeB.getValue(folderA).writable)
        assertTrue(afterRevokeB.getValue(folderC).writable)
        assertNull(resolveAuthorizedRoot(afterRevokeB.values.toList(), revokedB, folderB, site, baseWallMs))

        // 5. alignMultiFolderEntries adding a single root also preserves existing siblings.
        alignMultiFolderEntries(multi, "acct-b2", "default", folderB, "FolderB", selectedEditable = false, site = site)
        val afterReAdd = multi.listFolders("acct-b2", "default").associateBy { it.treeUri }
        assertEquals(setOf(folderA, folderB, folderC), afterReAdd.keys)
    }

    @Test
    fun bridgeFolderSelectionAndPathRoutingNeverFallbackOrGuessAmbiguousRoot() {
        val site = "https://hermes-b2.example"
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"

        // Only A authorized; automation targeting B must never silently fall back to A.
        assertNull(resolveBridgeFolderSelection(folderB, setOf(folderA)))
        assertEquals(folderA, resolveBridgeFolderSelection(folderA, setOf(folderA)))
        assertNull(resolveBridgeFolderSelection(null, setOf(folderA, folderB)))
        assertEquals(folderA, resolveBridgeFolderSelection(folderA, setOf(folderA, folderB)))
        assertEquals(folderB, resolveBridgeFolderSelection(null, setOf(folderA, folderB), requestedRootUri = folderB))
        assertNull(resolveBridgeFolderSelection(null, setOf(folderA, folderB), requestedRootUri = folderC))

        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = site)
        multi.grantFolder("acct-b2", "default", folderB, "FolderB", writable = true, siteKey = site)
        val entries = multi.listFolders("acct-b2", "default")

        val dualGrant =
            MobileCapabilityGrant(
                grantId = "dual-1",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        // Explicit subdir matching unique root label routes unambiguously to B.
        assertEquals(
            folderB,
            resolveRootForRequestPath(entries, storedRootUri = null, "FolderB/notes.md", site, dualGrant, baseWallMs)?.treeUri,
        )
        assertEquals(
            folderB,
            resolveRootForRequestPath(entries, storedRootUri = folderA, "folderb/sub/notes.md", site, dualGrant, baseWallMs)?.treeUri,
        )
        // Ambiguous path with no stored root refuses.
        assertNull(resolveRootForRequestPath(entries, storedRootUri = null, "notes.md", site, dualGrant, baseWallMs))
        // Explicit stored root B resolves; unauthorized stored root C refuses.
        assertEquals(
            folderB,
            resolveRootForRequestPath(entries, storedRootUri = folderB, "notes.md", site, dualGrant, baseWallMs)?.treeUri,
        )
        assertNull(resolveRootForRequestPath(entries, storedRootUri = folderC, "notes.md", site, dualGrant, baseWallMs))

        val singleAGrant = dualGrant.copy(dataScope = dualGrant.dataScope.copy(fileRoots = setOf(folderA)))
        assertNull(resolveRootForRequestPath(entries, storedRootUri = folderB, "notes.md", site, singleAGrant, baseWallMs))
    }

    @Test
    fun downgradeAllMultiFoldersAndStripWriteOpsSyncAcrossAllAuthorizedFolders() {
        val siteA = "https://hermes-a.example"
        val siteB = "https://hermes-b.example"
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = siteA)
        multi.grantFolder("acct-b2", "default", folderB, "FolderB", writable = true, siteKey = siteA)
        multi.grantFolder("acct-b2", "default", folderC, "FolderC", writable = true, siteKey = siteB)

        // Fail closed when downgrading fails.
        backend.failSave = true
        try {
            downgradeAllMultiFoldersForOrigin(multi, "acct-b2", "default", siteA)
            fail("Expected downgradeAllMultiFoldersForOrigin to throw on save failure")
        } catch (_: IllegalStateException) {
        }
        assertTrue(multi.listFolders("acct-b2", "default").first { it.treeUri == folderA }.writable)
        assertTrue(multi.listFolders("acct-b2", "default").first { it.treeUri == folderB }.writable)

        // Downgrading site A affects both A and B on site A, leaving site B's C writable.
        backend.failSave = false
        downgradeAllMultiFoldersForOrigin(multi, "acct-b2", "default", siteA)
        val after = multi.listFolders("acct-b2", "default").associateBy { it.treeUri }
        assertFalse(after.getValue(folderA).writable)
        assertFalse(after.getValue(folderB).writable)
        assertTrue(after.getValue(folderC).writable)

        val subjectA = subject.copy(serverOrigin = siteA)
        val subjectB = subject.copy(serverOrigin = siteB)
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val mixedGrant =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "mixed-a",
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.EXECUTE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        val writeOnlyGrant =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "write-only-a",
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.CREATE, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 10L,
                ),
            )
        val otherSiteGrant =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "mixed-b",
                    subject = subjectB,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderC)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 20L,
                ),
            )

        stripWriteOperationsFromFilesGrants(store, coordinator, subjectA, baseWallMs + 50L)
        val activeA = store.activeGrantsFor(subjectA, baseWallMs + 50L)
        assertEquals(listOf(mixedGrant.grantId), activeA.map { it.grantId })
        assertEquals(setOf(MobileOperationType.READ, MobileOperationType.EXECUTE), activeA.single().allowedOperations)
        assertTrue(activeA.none { it.grantId == writeOnlyGrant.grantId })
        val activeB = store.activeGrantsFor(subjectB, baseWallMs + 50L)
        assertEquals(listOf(otherSiteGrant.grantId), activeB.map { it.grantId })
        assertEquals(setOf(MobileOperationType.READ, MobileOperationType.CREATE), activeB.single().allowedOperations)
    }

    @Test
    fun bridgeDeniesCrossOriginMultiEntryAndProtectsStagedRootsAndPropagatesWriteStripFailure() {
        val siteA = "https://hermes-a.example"
        val siteB = "https://hermes-b.example"
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = siteA)
        val entries = multi.listFolders("acct-b2", "default")

        // folderA is registered under siteA; siteB must be denied even when resolveRootForRequestPath returns null.
        assertFalse(bridgeMultiEntryAllowsOrigin(entries, folderA, siteB, resolvedRoot = null))
        assertTrue(bridgeMultiEntryAllowsOrigin(entries, folderA, siteA, resolvedRoot = entries.single()))
        assertFalse(bridgeMultiEntryAllowsOrigin(entries, folderA, siteA, resolvedRoot = null))

        // Implicit writable fallback only applies when entries are absent or have blank siteKey AND writable=true.
        assertFalse(effectiveBridgeFolderEdit(true, true, entries, folderA, siteB))
        assertTrue(effectiveBridgeFolderEdit(true, true, entries, folderA, siteA))
        assertTrue(effectiveBridgeFolderEdit(true, true, emptyList(), folderC, siteB))
        val legacyBlankWritable = listOf(entries.single().copy(siteKey = "", writable = true))
        val legacyBlankReadOnly = listOf(entries.single().copy(siteKey = "", writable = false))
        assertTrue(effectiveBridgeFolderEdit(true, true, legacyBlankWritable, folderA, siteB))
        assertFalse(effectiveBridgeFolderEdit(true, true, legacyBlankReadOnly, folderA, siteB))

        // Staged URI release protects saved grant roots, live grant roots (even with higher-ts sibling), and all roots on failure.
        val subjectA = subject.copy(serverOrigin = siteA)
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val siblingNewer =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "sibling-newer",
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 200L,
                ),
            )
        val savedOlder =
            MobileCapabilityGrant(
                grantId = "saved-older",
                subject = subjectA,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        assertEquals(siblingNewer.grantId, selectEffectiveFilesGrantForSync(store, subjectA, baseWallMs + 300L)?.grantId)
        assertTrue(
            stagedFolderRootsToReleaseAfterSave(
                stagedRoots = listOf(folderA, folderB, folderC),
                savedGrant = savedOlder,
                store = store,
                subject = subjectA,
                nowWallMs = baseWallMs + 300L,
                saveAndSyncSucceeded = false,
            ).isEmpty(),
        )
        assertEquals(
            listOf(folderC),
            stagedFolderRootsToReleaseAfterSave(
                stagedRoots = listOf(folderA, folderB, folderC),
                savedGrant = savedOlder,
                store = store,
                subject = subjectA,
                nowWallMs = baseWallMs + 300L,
                saveAndSyncSucceeded = true,
            ),
        )

        // Fail-closed write-strip propagation across origin subjects when grant storage commit fails.
        val failingStorage =
            object : MobileGrantStorage {
                private val delegate = InMemoryMobileGrantStorage()
                var failWrite = false

                override fun read(namespace: String): String? = delegate.read(namespace)

                override fun write(
                    namespace: String,
                    payload: String,
                ): Boolean {
                    if (failWrite) return false
                    return delegate.write(namespace, payload)
                }

                override fun remove(namespace: String): Boolean {
                    if (failWrite) return false
                    return delegate.remove(namespace)
                }

                override fun namespaces(): Set<String> = delegate.namespaces()
            }
        val failingStore = MobileGrantStore(failingStorage) { baseWallMs }
        val failingCoordinator = MobileExecutionCoordinator(failingStore) { baseWallMs }
        failingStore.upsert(
            MobileCapabilityGrant(
                grantId = "write-a",
                subject = subjectA,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        failingStorage.failWrite = true
        try {
            stripWriteOperationsForOrigin(failingStore, failingCoordinator, "acct-b2", "default", siteA, baseWallMs + 10L)
            fail("Expected stripWriteOperationsForOrigin to propagate storage failure")
        } catch (_: IllegalStateException) {
        }
        failingStorage.failWrite = false
        stripWriteOperationsForOrigin(failingStore, failingCoordinator, "acct-b2", "default", siteA, baseWallMs + 10L)
        assertEquals(
            setOf(MobileOperationType.READ),
            failingStore.activeGrantsFor(subjectA, baseWallMs + 10L).single().allowedOperations,
        )
    }

    @Test
    fun exclusiveRootDisableModifyThenRepickSameRootWritableDoesNotTouchSibling() {
        val site = "https://hermes-b2.example"
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = site)
        multi.grantFolder("acct-b2", "default", folderB, "FolderB", writable = false, siteKey = site)
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val grant =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "regrant-a",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )

        // Disable modify: A downgraded to read-only and grant stripped to READ.
        downgradeAllMultiFoldersForOrigin(multi, "acct-b2", "default", site)
        stripWriteOperationsForOrigin(store, coordinator, "acct-b2", "default", site, baseWallMs + 10L)
        assertFalse(multi.listFolders("acct-b2", "default").first { it.treeUri == folderA }.writable)
        assertEquals(setOf(MobileOperationType.READ), store.activeGrantsFor(subject, baseWallMs + 10L).single().allowedOperations)

        // Explicit re-pick of same root A with write restores A writable while untouched sibling B stays read-only.
        val regrant =
            grant.copy(
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                createdAtWallMs = baseWallMs + 20L,
            )
        syncMultiFolderRootsForGrant(
            multi = multi,
            owner = "acct-b2",
            profile = "default",
            grant = regrant,
            site = site,
            hasOsWritePermission = { it == folderA },
            writableRegrantRoots = setOf(folderA),
        )
        val after = multi.listFolders("acct-b2", "default").associateBy { it.treeUri }
        assertTrue(after.getValue(folderA).writable)
        assertFalse(after.getValue(folderB).writable)

        // Mode-only edit without re-picking B never widens B even if OS permission reports writable.
        syncMultiFolderRootsForGrant(
            multi = multi,
            owner = "acct-b2",
            profile = "default",
            grant = regrant.copy(confirmationMode = MobileConfirmationMode.ALWAYS_ASK),
            site = site,
            hasOsWritePermission = { true },
            writableRegrantRoots = emptySet(),
        )
        assertFalse(multi.listFolders("acct-b2", "default").first { it.treeUri == folderB }.writable)
    }

    @Test
    fun mountNamesDeduplicateAndDisambiguateSubfoldersAndRefuseAmbiguousPaths() {
        val site = "https://hermes-b2.example"
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "Notes", writable = false, siteKey = site)
        multi.grantFolder("acct-b2", "default", folderB, "Notes", writable = true, siteKey = site)
        val entries = multi.listFolders("acct-b2", "default")
        val named = assignUniqueMountNames(entries)
        assertEquals(2, named.map { it.first }.toSet().size)
        val mountA = named.first { it.second.treeUri == folderA }.first
        val mountB = named.first { it.second.treeUri == folderB }.first
        assertTrue(mountA != mountB)

        // Unprefixed paths and unknown prefixes refuse; nested same-name subfolder resolves under parent mount.
        val mounts = listOf(mountA, mountB)
        assertNull(resolveMountPrefix(mounts, "doc.md"))
        assertNull(resolveMountPrefix(mounts, "Unknown/doc.md"))
        assertNull(resolveMountPrefix(mounts, "$mountA/"))
        assertEquals(mountB to "doc.md", resolveMountPrefix(mounts, "$mountB/doc.md"))
        assertEquals(mountA to "$mountB/doc.md", resolveMountPrefix(mounts, "$mountA/$mountB/doc.md"))
        assertEquals(mountB to null, resolveMountPrefix(mounts, mountB))

        // Test mount path scoping via PhoneFileRequest.scopedToRoot.
        val reqB = requireNotNull(PhoneFileRequest.parse("write_file", "Write $mountB/doc.md", "$mountB/doc.md", true))
        val scopedB = requireNotNull(reqB.scopedToRoot("doc.md"))
        assertEquals("doc.md", scopedB.path)
        assertTrue(reqB.visible(mountB, directory = true))
        assertFalse(reqB.visible(mountA, directory = true))
        assertTrue(reqB.visible("$mountB/doc.md", directory = false))
        assertFalse(reqB.visible("$mountA/$mountB/doc.md", directory = false))
    }

    @Test
    fun unscopedMultiRootPolicyUsesStrictestDecisionAndNeverLeaksWriteToReadOnlyRoot() {
        val termReq = requireNotNull(PhoneFileRequest.parse("terminal", "Run ls", "ls", true))
        val patchReq = requireNotNull(PhoneFileRequest.parse("patch", "Apply a patch", "@@ diff @@", true))
        val roots = listOf(folderA to false, folderB to true)

        // 1. Root A AUTO read/execute + Root B DENY -> DENY wins and A's autonomous handle is stopped.
        run {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val ctx = PhoneFilePolicyContext(subject, engine, coordinator, nowWallMs = { baseWallMs }, store = store)
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "auto-a",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "deny-all",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = emptySet(),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs + 1L,
                ),
            )
            assertTrue(evaluateUnscopedMultiRootDecisions(roots, termReq, ctx) is PhoneFileAccessDecision.Deny)
            assertTrue(coordinator.ledgerFlow.value.none { !it.status.terminal })
        }

        // 2. Root A AUTO read/execute + Root B ALWAYS_ASK -> PromptUser wins (strictest) and A's handle is stopped.
        run {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val ctx = PhoneFilePolicyContext(subject, engine, coordinator, nowWallMs = { baseWallMs }, store = store)
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "auto-a",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "ask-b",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 1L,
                ),
            )
            assertTrue(evaluateUnscopedMultiRootDecisions(roots, termReq, ctx) is PhoneFileAccessDecision.PromptUser)
            assertTrue(coordinator.ledgerFlow.value.none { !it.status.terminal })
        }

        // 3. Unscoped patch across read-only A + writable B never leaks B's write onto A (A denies -> DENY wins).
        run {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val ctx = PhoneFilePolicyContext(subject, engine, coordinator, nowWallMs = { baseWallMs }, store = store)
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "auto-both",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
            assertTrue(evaluateUnscopedMultiRootDecisions(roots, patchReq, ctx) is PhoneFileAccessDecision.Deny)
            assertTrue(coordinator.ledgerFlow.value.none { !it.status.terminal })
            // Terminal executes autonomously across both roots when both authorize READ+EXECUTE.
            assertTrue(evaluateUnscopedMultiRootDecisions(roots, termReq, ctx) is PhoneFileAccessDecision.AllowAutonomous)
        }
    }

    @Test
    fun firstTimeSaveSyncFailureReusesSameGrantIdOnRetryAndRollsBackUnmodifiedOnCancel() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val initialState = GrantEditorCommitState(expectedGeneration = store.subjectGenerationFor(subject))
        val firstDraft =
            MobileCapabilityGrant(
                grantId = "first-id-a",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )

        // 1. First-time save A writable commits grant, then folder sync fails.
        val failOutcome =
            commitGrantSaveWithSync(
                store = store,
                coordinator = coordinator,
                subject = subject,
                capability = MobileCapability.FILES,
                updated = firstDraft,
                priorState = initialState,
                hadExistingGrant = false,
                nowWallMs = baseWallMs,
                syncFolder = { Result.failure(IllegalStateException("同步失败")) },
            )
        assertFalse(failOutcome.succeeded)
        assertTrue(failOutcome.grantSaved)
        assertEquals("first-id-a", failOutcome.state.committedGrantId)
        assertTrue(failOutcome.state.createdNewGrant)
        assertTrue(
            failOutcome.state.lastError
                .orEmpty()
                .contains("授权规则已保存"),
        )

        // 2. Retry with B read-only (even if UI minted a different grantId) replaces the SAME grantId — no leftover writable A.
        val retryDraft =
            firstDraft.copy(
                grantId = "minted-new-id-b",
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
                createdAtWallMs = baseWallMs + 10L,
            )
        val retryOutcome =
            commitGrantSaveWithSync(
                store = store,
                coordinator = coordinator,
                subject = subject,
                capability = MobileCapability.FILES,
                updated = retryDraft,
                priorState = failOutcome.state,
                hadExistingGrant = false,
                nowWallMs = baseWallMs + 10L,
                syncFolder = { Result.success(Unit) },
            )
        assertTrue(retryOutcome.succeeded)
        val activeAfterRetry = store.activeGrantsFor(subject, baseWallMs + 10L)
        assertEquals(listOf("first-id-a"), activeAfterRetry.map { it.grantId })
        assertEquals(setOf(folderB), activeAfterRetry.single().dataScope.fileRoots)
        assertEquals(setOf(MobileOperationType.READ), activeAfterRetry.single().allowedOperations)

        // 3. Cancel after unmodified first-time partial save rolls back the newly created grant cleanly.
        val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coord2 = MobileExecutionCoordinator(store2) { baseWallMs }
        val partial =
            commitGrantSaveWithSync(
                store = store2,
                coordinator = coord2,
                subject = subject,
                capability = MobileCapability.FILES,
                updated = firstDraft.copy(grantId = "partial-only"),
                priorState = GrantEditorCommitState(expectedGeneration = store2.subjectGenerationFor(subject)),
                hadExistingGrant = false,
                nowWallMs = baseWallMs,
                syncFolder = { Result.failure(IllegalStateException("同步失败")) },
            )
        assertTrue(rollbackUnmodifiedFirstTimeGrant(store2, coord2, subject, partial.state, baseWallMs + 5L))
        assertTrue(store2.activeGrantsFor(subject, baseWallMs + 5L).isEmpty())
    }

    @Test
    fun multiRootCancelOnSecondRootCleansUpFirstRootAndPropagatesCancellation() =
        runBlocking {
            withTimeout(5_000L) {
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
                val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
                val engine = MobileGrantPolicyEngine(store, coordinator)
                val ctx = PhoneFilePolicyContext(subject, engine, coordinator, nowWallMs = { baseWallMs }, store = store)
                // Single grant covering both A and B.
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "single-ab",
                        subject = subject,
                        capability = MobileCapability.FILES,
                        allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                        dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        createdAtWallMs = baseWallMs,
                    ),
                )
                val termReq = requireNotNull(PhoneFileRequest.parse("terminal", "Run ls", "ls", true))
                val activeLeases = ConcurrentHashMap<String, PhoneFileExecutionLease>()
                var caughtCancel = false
                try {
                    executeMultiRootAcquisition(
                        roots = listOf(folderA to false, folderB to true),
                        requestId = "multi-cancel-1",
                        activeLeases = activeLeases,
                        onRevoked = {},
                        acquireOne = { idx, rootUri, editable, childId, onChildRevoked ->
                            if (idx == 1) {
                                throw CancellationException("timed out waiting on root B")
                            }
                            val decision =
                                evaluatePhoneFileAccess(
                                    folderRoot = rootUri,
                                    folderEditable = editable,
                                    access = termReq,
                                    policyContext = ctx,
                                    requestId = childId,
                                    onCancel = onChildRevoked,
                                ) as PhoneFileAccessDecision.AllowAutonomous
                            PhoneFileExecutionLease(
                                allowed = true,
                                autonomous = true,
                                requestId = childId,
                                handle = decision.handle,
                                coordinator = coordinator,
                                nowWallMs = { baseWallMs },
                                onFinish = { activeLeases.remove(childId) },
                            ).also { activeLeases[childId] = it }
                        },
                        deniedFallback = {
                            PhoneFileExecutionLease(false, false, "multi-cancel-1", null, coordinator, nowWallMs = { baseWallMs })
                        },
                    )
                } catch (_: CancellationException) {
                    caughtCancel = true
                }
                assertTrue(caughtCancel)
                assertTrue(activeLeases.isEmpty())
                assertTrue(coordinator.ledgerFlow.value.none { !it.status.terminal })
            }
        }

    @Test
    fun firstTimeMultiRootPartialSyncRollbackRemovesOnlyNewlyAddedEntriesAndPanelStateMatches() {
        val site = "https://hermes-b2.example"
        val folderPre = "content://com.android.externalstorage.documents/tree/primary%3APreExisting"
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        val preEntry = multi.grantFolder("acct-b2", "default", folderPre, "PreExisting", writable = false, siteKey = site)
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val releasedUris = mutableListOf<String>()

        val firstGrant =
            MobileCapabilityGrant(
                grantId = "first-ab",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )

        // First-time A+B: A succeeds in multi-folder store, B fails.
        val failOutcome =
            commitGrantSaveWithSync(
                store = store,
                coordinator = coordinator,
                subject = subject,
                capability = MobileCapability.FILES,
                updated = firstGrant,
                priorState = GrantEditorCommitState(expectedGeneration = store.subjectGenerationFor(subject)),
                hadExistingGrant = false,
                nowWallMs = baseWallMs,
                snapshotMultiIds = {
                    multi
                        .listFolders("acct-b2", "default")
                        .filter { rawSiteMatchesOrigin(it.siteKey, site) }
                        .mapTo(mutableSetOf()) { it.id }
                },
                syncFolder = {
                    multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = site)
                    Result.failure(IllegalStateException("FolderB failed"))
                },
            )
        assertFalse(failOutcome.succeeded)
        assertEquals(setOf(preEntry.id), failOutcome.state.preExistingMultiIds)

        // Cancel rolls back the new grant AND removes only newly added A (leaving preExisting untouched).
        assertTrue(rollbackUnmodifiedFirstTimeGrant(store, coordinator, subject, failOutcome.state, baseWallMs + 5L))
        val removed =
            cleanupNewlyAddedMultiEntriesOnRollback(
                multi = multi,
                store = store,
                owner = "acct-b2",
                profile = "default",
                serverOrigin = site,
                preExistingIds = requireNotNull(failOutcome.state.preExistingMultiIds),
                nowWallMs = baseWallMs + 5L,
                releaseUnusedUri = { releasedUris.add(it) },
            )
        assertEquals(listOf(folderA), removed)
        assertEquals(listOf(folderA), releasedUris)
        assertEquals(listOf(preEntry.id), multi.listFolders("acct-b2", "default").map { it.id })

        // Panel summary matches empty binding when revoked, and reflects binding consistently without fallback.
        val offState = summarizeEffectiveFolderPanelState(binding = null, storedFallback = null)
        assertFalse(offState.isEnabled)
        assertEquals(0, offState.authorizedCount)
    }

    @Test
    fun singleMultiRootPersistUpdatesGrantAtomicallyAndRevokeReleasesOnlyUnreferencedStagedRoots() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val ctx =
            PhoneFilePolicyContext(
                subject = subject,
                policyEngine = engine,
                coordinator = coordinator,
                nowWallMs = { baseWallMs },
                sessionId = { "sess-multi" },
                store = store,
                allowPersistentPrompt = true,
            )
        val readReq = requireNotNull(PhoneFileRequest.parse("search_files", "Search", """{"pattern":"todo"}""", false))
        val patchReq = requireNotNull(PhoneFileRequest.parse("patch", "Apply a patch", "@@ diff @@", true))
        val mixedRoots = listOf(folderA to false, folderB to true)
        assertEquals(setOf(MobileOperationType.READ), resolveMultiRootPersistOps(mixedRoots, readReq))
        assertTrue(resolveMultiRootPersistOps(mixedRoots, patchReq).isEmpty())

        val prior =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "prior-ask-ab",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DURING_TASK,
                    boundTaskId = "$SESSION_BOUND_TASK_PREFIX" + "sess-multi",
                    boundSessionId = "sess-multi",
                    createdAtWallMs = baseWallMs - 10L,
                ),
            )
        val saved =
            persistFilesGrantForRoots(
                policyContext = ctx,
                targetRoots = setOf(folderA, folderB),
                allEditable = false,
                decision = PhonePromptDecision.ALLOW_SESSION,
                sessionId = "sess-multi",
                approvedOperations = resolveMultiRootPersistOps(mixedRoots, readReq),
            )
        assertNotNull(saved)
        // Explicit ALWAYS_ASK grant remains untouched; new AUTO_IN_SCOPE grant covers A+B in one atomic write.
        assertTrue(requireNotNull(saved).grantId != prior.grantId)
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, requireNotNull(store.grantById(subject, prior.grantId)).confirmationMode)
        assertEquals(setOf(folderA, folderB), saved.dataScope.fileRoots)
        assertEquals(setOf(MobileOperationType.READ), saved.allowedOperations)
        assertTrue(evaluateUnscopedMultiRootDecisions(mixedRoots, readReq, ctx, "sess-multi") is PhoneFileAccessDecision.AllowAutonomous)

        // Merging a second operation into the exact same AUTO_IN_SCOPE A+B grant bumps revocationGeneration once.
        val merged =
            requireNotNull(
                persistFilesGrantForRoots(
                    policyContext = ctx,
                    targetRoots = setOf(folderA, folderB),
                    allEditable = false,
                    decision = PhonePromptDecision.ALLOW_SESSION,
                    sessionId = "sess-multi",
                    approvedOperations = setOf(MobileOperationType.EXECUTE),
                ),
            )
        assertEquals(saved.grantId, merged.grantId)
        assertEquals(saved.revocationGeneration + 1L, merged.revocationGeneration)
        assertEquals(setOf(MobileOperationType.READ, MobileOperationType.EXECUTE), merged.allowedOperations)

        // Revoking clears unreferenced staged B while protecting any root still referenced by another live grant.
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        val siblingGrant =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "sibling-keeps-b",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs + 1L,
                ),
            )
        store.revokeGrant(subject, saved.grantId, baseWallMs + 2L)
        assertEquals(
            listOf(folderC),
            stagedFolderRootsToReleaseAfterSave(
                stagedRoots = listOf(folderB, folderC),
                savedGrant = siblingGrant,
                store = store,
                subject = subject,
                nowWallMs = baseWallMs + 2L,
                saveAndSyncSucceeded = true,
            ),
        )
        store.revokeSubject(subject, baseWallMs + 3L)
        assertEquals(
            listOf(folderB, folderC),
            stagedFolderRootsToReleaseAfterSave(
                stagedRoots = listOf(folderB, folderC),
                savedGrant = null,
                store = store,
                subject = subject,
                nowWallMs = baseWallMs + 3L,
                saveAndSyncSucceeded = true,
            ),
        )
    }

    @Test
    fun scopedAllowUnionBridgeScopeAndAddBeforeRemovePreserveUnshownAndExistingRoots() {
        val site = "https://hermes-b2.example"
        // #1153①: persistent allow shown only for A must not mutate broader A+B ALWAYS_ASK grant.
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val ctx =
            PhoneFilePolicyContext(
                subject = subject,
                policyEngine = engine,
                coordinator = coordinator,
                nowWallMs = { baseWallMs },
                sessionId = { "sess-scoped" },
                store = store,
                allowPersistentPrompt = true,
            )
        val sharedAsk =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "shared-ab-ask",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        val scopedA =
            persistFilesGrantForRoots(
                policyContext = ctx,
                targetRoots = setOf(folderA),
                allEditable = false,
                decision = PhonePromptDecision.ALLOW_PERSISTENT,
                sessionId = "sess-scoped",
                approvedOperations = setOf(MobileOperationType.READ),
            )
        assertNotNull(scopedA)
        assertTrue(requireNotNull(scopedA).grantId != sharedAsk.grantId)
        val preservedShared = requireNotNull(store.grantById(subject, sharedAsk.grantId))
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, preservedShared.confirmationMode)
        val readAReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.md", "a.md", false))
        val readBReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read b.md", "b.md", false))
        assertTrue(evaluatePhoneFileAccess(folderA, false, readAReq, ctx) is PhoneFileAccessDecision.AllowAutonomous)
        assertTrue(evaluatePhoneFileAccess(folderB, false, readBReq, ctx) is PhoneFileAccessDecision.PromptUser)

        // #1153②: adding a newer session READ grant never downgrades existing writable A+B grant.
        val sessionRead =
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "session-read-ab",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.DURING_TASK,
                    boundTaskId = "$SESSION_BOUND_TASK_PREFIX" + "sess-scoped",
                    boundSessionId = "sess-scoped",
                    createdAtWallMs = baseWallMs + 50L,
                ),
            )
        val scopeWithRead =
            requireNotNull(resolveEffectiveFilesBridgeScope(store.activeGrantsFor(subject, baseWallMs + 50L), baseWallMs + 50L, site))
        assertEquals(setOf(folderA, folderB), scopeWithRead.authorizedRoots)
        assertEquals(setOf(folderA, folderB), scopeWithRead.writableRoots)
        // Explicit DENY immediately revokes effective bridge scope.
        store.upsert(
            MobileCapabilityGrant(
                grantId = "deny-now",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs + 60L,
            ),
        )
        assertNull(resolveEffectiveFilesBridgeScope(store.activeGrantsFor(subject, baseWallMs + 60L), baseWallMs + 60L, site))
        store.revokeGrant(subject, "deny-now", baseWallMs + 70L)
        // Revoking original writable grant drops writableRoots to empty while session READ remains.
        store.revokeGrant(subject, sharedAsk.grantId, baseWallMs + 70L)
        val scopeAfterRevokeWrite =
            requireNotNull(resolveEffectiveFilesBridgeScope(store.activeGrantsFor(subject, baseWallMs + 70L), baseWallMs + 70L, site))
        assertEquals(setOf(folderA, folderB), scopeAfterRevokeWrite.authorizedRoots)
        assertTrue(scopeAfterRevokeWrite.writableRoots.isEmpty())
        assertEquals(sessionRead.grantId, scopeAfterRevokeWrite.newestPermittingGrant.grantId)

        // #1153③: replacing A with B must preserve A when adding B fails.
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder("acct-b2", "default", folderA, "FolderA", writable = true, siteKey = site)
        backend.failTakePermission = true
        val replaceWithB =
            sharedAsk.copy(
                grantId = "replace-b",
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderB)),
            )
        try {
            syncMultiFolderRootsForGrant(
                multi = multi,
                owner = "acct-b2",
                profile = "default",
                grant = replaceWithB,
                site = site,
                hasOsWritePermission = { true },
            )
            fail("Expected syncMultiFolderRootsForGrant to throw when adding B fails")
        } catch (_: IllegalStateException) {
        }
        assertEquals(listOf(folderA), multi.listFolders("acct-b2", "default").map { it.treeUri })
        assertTrue(multi.listFolders("acct-b2", "default").single().writable)
    }

    @Test
    fun subsetModifyOnANeverWidensOntoBWhenSearchingABInSameSessionOrPersistently() {
        val searchReq = requireNotNull(PhoneFileRequest.parse("search_files", "Search", """{"pattern":"todo"}""", false))
        val readAReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.md", "a.md", false))
        val readBReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read b.md", "b.md", false))
        val patchAReq = requireNotNull(PhoneFileRequest.parse("patch", "Edit a.md", "a.md", true))
        val patchBReq = requireNotNull(PhoneFileRequest.parse("patch", "Edit b.md", "b.md", true))
        val bothWritable = listOf(folderA to true, folderB to true)

        for (decision in listOf(PhonePromptDecision.ALLOW_SESSION, PhonePromptDecision.ALLOW_PERSISTENT)) {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
            val engine = MobileGrantPolicyEngine(store, coordinator)
            val ctx =
                PhoneFilePolicyContext(
                    subject = subject,
                    policyEngine = engine,
                    coordinator = coordinator,
                    nowWallMs = { baseWallMs },
                    sessionId = { "sess-1159" },
                    store = store,
                    allowPersistentPrompt = true,
                )
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "base-ab-ask",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA, folderB)),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )

            // Step 1: allow modifying existing files in A only.
            val grantModA =
                requireNotNull(
                    persistFilesGrantForRoots(
                        policyContext = ctx,
                        targetRoots = setOf(folderA),
                        allEditable = true,
                        decision = decision,
                        sessionId = "sess-1159",
                        approvedOperations = setOf(MobileOperationType.UPDATE),
                    ),
                )
            // Step 2: allow ONLY searching/reading A+B — must NOT merge into grantModA!
            val grantSearchAb =
                requireNotNull(
                    persistFilesGrantForRoots(
                        policyContext = ctx,
                        targetRoots = setOf(folderA, folderB),
                        allEditable = true,
                        decision = decision,
                        sessionId = "sess-1159",
                        approvedOperations = setOf(MobileOperationType.READ),
                    ),
                )
            assertTrue(grantSearchAb.grantId != grantModA.grantId)
            assertTrue(grantSearchAb.grantId != "base-ab-ask")
            assertEquals(MobileConfirmationMode.ALWAYS_ASK, requireNotNull(store.grantById(subject, "base-ab-ask")).confirmationMode)
            assertEquals(setOf(MobileOperationType.READ), grantSearchAb.allowedOperations)
            assertEquals(setOf(folderA, folderB), grantSearchAb.dataScope.fileRoots)
            // Verify single-root reuse still merges when root set is identical ({A}).
            val grantReadA =
                requireNotNull(
                    persistFilesGrantForRoots(
                        policyContext = ctx,
                        targetRoots = setOf(folderA),
                        allEditable = true,
                        decision = decision,
                        sessionId = "sess-1159",
                        approvedOperations = setOf(MobileOperationType.READ),
                    ),
                )
            assertEquals(grantModA.grantId, grantReadA.grantId)
            assertEquals(setOf(MobileOperationType.UPDATE, MobileOperationType.READ), grantReadA.allowedOperations)

            // Verify resulting policy: A+B read/search = auto, A modify = auto, B modify = STILL PromptUser!
            assertTrue(
                evaluateUnscopedMultiRootDecisions(bothWritable, searchReq, ctx, "sess-1159")
                    is PhoneFileAccessDecision.AllowAutonomous,
            )
            assertTrue(
                evaluatePhoneFileAccess(folderA, true, readAReq, ctx, sessionIdOverride = "sess-1159")
                    is PhoneFileAccessDecision.AllowAutonomous,
            )
            assertTrue(
                evaluatePhoneFileAccess(folderB, true, readBReq, ctx, sessionIdOverride = "sess-1159")
                    is PhoneFileAccessDecision.AllowAutonomous,
            )
            assertTrue(
                evaluatePhoneFileAccess(folderA, true, patchAReq, ctx, sessionIdOverride = "sess-1159")
                    is PhoneFileAccessDecision.AllowAutonomous,
            )
            assertTrue(
                evaluatePhoneFileAccess(folderB, true, patchBReq, ctx, sessionIdOverride = "sess-1159")
                    is PhoneFileAccessDecision.PromptUser,
            )
        }

        // Merging into an existing PERSISTENT AUTO_IN_SCOPE grant preserves allowBackground and allowScreenLocked.
        val bgStore = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val bgCoordinator = MobileExecutionCoordinator(bgStore) { baseWallMs }
        val bgEngine = MobileGrantPolicyEngine(bgStore, bgCoordinator)
        val bgCtx =
            PhoneFilePolicyContext(
                subject = subject,
                policyEngine = bgEngine,
                coordinator = bgCoordinator,
                nowWallMs = { baseWallMs },
                store = bgStore,
                allowPersistentPrompt = true,
            )
        val existingBg =
            bgStore.upsert(
                MobileCapabilityGrant(
                    grantId = "persist-bg-a",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderA)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    allowScreenLocked = true,
                    createdAtWallMs = baseWallMs,
                ),
            )
        val mergedBg =
            requireNotNull(
                persistFilesGrantForRoots(
                    policyContext = bgCtx,
                    targetRoots = setOf(folderA),
                    allEditable = true,
                    decision = PhonePromptDecision.ALLOW_PERSISTENT,
                    sessionId = null,
                    approvedOperations = setOf(MobileOperationType.UPDATE),
                ),
            )
        assertEquals(existingBg.grantId, mergedBg.grantId)
        assertTrue(mergedBg.allowBackground)
        assertTrue(mergedBg.allowScreenLocked)
    }

    @Test
    fun allFilesSavePreservesSafFoldersDowngradesReadOnlyAndRespectsDenyAndOsPermission() {
        val site = subject.normalizedOrigin
        val otherSite = "https://other-server.example"
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        val folderD = "content://com.android.externalstorage.documents/tree/primary%3AFolderD"
        val folderOther = "content://com.android.externalstorage.documents/tree/primary%3AOther"
        val backend = FakeStorageGrantBackend()
        val multi = MultiFolderStorageManager(backend)
        multi.grantFolder(subject.accountIdentity, subject.botProfile, folderA, "FolderA", writable = true, siteKey = site)
        multi.grantFolder(subject.accountIdentity, subject.botProfile, folderB, "FolderB", writable = false, siteKey = site)
        multi.grantFolder(subject.accountIdentity, subject.botProfile, folderOther, "Other", writable = true, siteKey = otherSite)

        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val allFilesRw =
            requireNotNull(
                buildSanitizedEditorGrant(
                    grantId = "all-files-rw",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.ALL_FILES, fileRoots = setOf(folderA)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    nowWallMs = baseWallMs,
                ),
            )
        assertEquals(FileAccessTier.ALL_FILES, allFilesRw.dataScope.fileAccessTier)
        assertTrue(allFilesRw.dataScope.fileRoots.isEmpty())
        store.upsert(allFilesRw)

        val selectedRw = requireNotNull(selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 10L))
        assertEquals(allFilesRw.grantId, selectedRw.grantId)
        syncMultiFolderRootsForAllFilesGrant(
            multi = multi,
            owner = subject.accountIdentity,
            profile = subject.botProfile,
            grant = selectedRw,
            site = site,
            hasOsWritePermission = { it == folderB || it == folderC },
            regrantedWritableRoots = linkedSetOf(folderB, folderC),
        )
        val afterRw = multi.listFolders(subject.accountIdentity, subject.botProfile).associateBy { it.treeUri }
        assertEquals(setOf(folderA, folderB, folderC, folderOther), afterRw.keys)
        assertTrue(afterRw.getValue(folderA).writable)
        assertTrue(afterRw.getValue(folderB).writable)
        assertTrue(afterRw.getValue(folderC).writable)
        assertTrue(afterRw.getValue(folderOther).writable)

        val persistedForSite =
            multi
                .listFolders(subject.accountIdentity, subject.botProfile)
                .filter { rawSiteMatchesOrigin(it.siteKey, site) }
                .mapTo(mutableSetOf()) { it.treeUri }
        assertEquals(
            listOf(folderD),
            stagedFolderRootsToReleaseAfterSave(
                stagedRoots = listOf(folderB, folderC, folderD),
                savedGrant = allFilesRw,
                store = store,
                subject = subject,
                nowWallMs = baseWallMs + 10L,
                saveAndSyncSucceeded = true,
                persistedMultiRoots = persistedForSite,
            ),
        )

        val activeGrants = store.activeGrantsFor(subject, baseWallMs + 10L)
        assertNull(
            resolveEffectiveFilesBridgeScope(
                activeFilesGrants = activeGrants,
                nowWallMs = baseWallMs + 10L,
                normalizedOrigin = site,
                hasAllFilesOsPermission = false,
            ),
        )
        val bridgeScope =
            requireNotNull(
                resolveEffectiveFilesBridgeScope(
                    activeFilesGrants = activeGrants,
                    nowWallMs = baseWallMs + 10L,
                    normalizedOrigin = site,
                    hasAllFilesOsPermission = true,
                ),
            )
        assertTrue(bridgeScope.allFilesGranted)
        assertTrue(bridgeScope.allFilesWritable)
        assertEquals(folderA, resolveBridgeFolderSelection(folderA, persistedForSite))

        // Saving a read-only ALL_FILES grant preserves all SAF folders for this origin and downgrades them to read-only.
        val allFilesRo =
            requireNotNull(
                buildSanitizedEditorGrant(
                    grantId = "all-files-rw",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.ALL_FILES),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    nowWallMs = baseWallMs + 20L,
                ),
            )
        store.upsert(allFilesRo)
        val selectedRo = requireNotNull(selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 20L))
        syncMultiFolderRootsForAllFilesGrant(
            multi = multi,
            owner = subject.accountIdentity,
            profile = subject.botProfile,
            grant = selectedRo,
            site = site,
            hasOsWritePermission = { true },
            regrantedWritableRoots = emptySet(),
        )
        val afterRo = multi.listFolders(subject.accountIdentity, subject.botProfile).associateBy { it.treeUri }
        assertEquals(setOf(folderA, folderB, folderC, folderOther), afterRo.keys)
        assertFalse(afterRo.getValue(folderA).writable)
        assertFalse(afterRo.getValue(folderB).writable)
        assertFalse(afterRo.getValue(folderC).writable)
        assertTrue(afterRo.getValue(folderOther).writable)

        // FileAccessTier.DENIED and explicit DENY still return null.
        store.upsert(
            allFilesRo.copy(
                grantId = "files-tier-denied",
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.DENIED),
                createdAtWallMs = baseWallMs + 30L,
            ),
        )
        assertNull(selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 30L))
        assertNull(
            resolveEffectiveFilesBridgeScope(
                activeFilesGrants = store.activeGrantsFor(subject, baseWallMs + 30L),
                nowWallMs = baseWallMs + 30L,
                normalizedOrigin = site,
                hasAllFilesOsPermission = true,
            ),
        )
        store.revokeGrant(subject, "files-tier-denied", baseWallMs + 35L)
        store.upsert(
            allFilesRo.copy(
                grantId = "files-explicit-deny",
                allowedOperations = emptySet(),
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs + 40L,
            ),
        )
        assertNull(selectEffectiveFilesGrantForSync(store, subject, baseWallMs + 40L))
        assertNull(
            resolveEffectiveFilesBridgeScope(
                activeFilesGrants = store.activeGrantsFor(subject, baseWallMs + 40L),
                nowWallMs = baseWallMs + 40L,
                normalizedOrigin = site,
                hasAllFilesOsPermission = true,
            ),
        )
    }

    @Test
    fun syncMultiFolderRootsForAllFilesGrantRollsBackOnPartialFailure() {
        val site = subject.normalizedOrigin
        val folderC = "content://com.android.externalstorage.documents/tree/primary%3AFolderC"
        val folderD = "content://com.android.externalstorage.documents/tree/primary%3AFolderD"
        val failOnThirdBackend =
            object : StorageGrantBackend {
                val delegate = FakeStorageGrantBackend()
                var failUri: String? = null

                override fun loadRawJson(): String? = delegate.loadRawJson()

                override fun saveRawJson(serialized: String): Boolean = delegate.saveRawJson(serialized)

                override fun persistedUriPermissions(): List<PersistedUriPermissionState> = delegate.persistedUriPermissions()

                override fun takePersistablePermission(
                    treeUri: String,
                    writable: Boolean,
                ) {
                    if (treeUri == failUri) throw SecurityException("simulated failure on $treeUri")
                    delegate.takePersistablePermission(treeUri, writable)
                }

                override fun releasePersistablePermission(
                    treeUri: String,
                    releaseRead: Boolean,
                    releaseWrite: Boolean,
                ) = delegate.releasePersistablePermission(treeUri, releaseRead, releaseWrite)

                override fun isAllFilesAccessGranted(): Boolean = delegate.isAllFilesAccessGranted()
            }
        val multi = MultiFolderStorageManager(failOnThirdBackend)
        multi.grantFolder(subject.accountIdentity, subject.botProfile, folderA, "FolderA", writable = true, siteKey = site)
        multi.grantFolder(subject.accountIdentity, subject.botProfile, folderB, "FolderB", writable = false, siteKey = site)

        val allFilesRw =
            requireNotNull(
                buildSanitizedEditorGrant(
                    grantId = "all-files-rollback-rw",
                    subject = subject,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.ALL_FILES),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    nowWallMs = baseWallMs,
                ),
            )
        failOnThirdBackend.failUri = folderD
        try {
            syncMultiFolderRootsForAllFilesGrant(
                multi = multi,
                owner = subject.accountIdentity,
                profile = subject.botProfile,
                grant = allFilesRw,
                site = site,
                hasOsWritePermission = { true },
                regrantedWritableRoots = linkedSetOf(folderB, folderC, folderD),
            )
            fail("Expected partial failure to throw IllegalStateException")
        } catch (_: IllegalStateException) {
        }

        // Orphan FolderC removed, FolderB restored to read-only, FolderA preserved as writable.
        val afterRollback = multi.listFolders(subject.accountIdentity, subject.botProfile).associateBy { it.treeUri }
        assertEquals(setOf(folderA, folderB), afterRollback.keys)
        assertTrue(afterRollback.getValue(folderA).writable)
        assertFalse(afterRollback.getValue(folderB).writable)

        // Read-only downgrade failure restores previously downgraded writable entries.
        val allFilesRo = allFilesRw.copy(allowedOperations = setOf(MobileOperationType.READ))
        failOnThirdBackend.failUri = null
        val flakySaveBackend =
            object : StorageGrantBackend {
                val delegate = failOnThirdBackend.delegate
                var saves = 0
                var failAtSave = -1

                override fun loadRawJson(): String? = delegate.loadRawJson()

                override fun saveRawJson(serialized: String): Boolean {
                    saves++
                    if (saves == failAtSave) return false
                    return delegate.saveRawJson(serialized)
                }

                override fun persistedUriPermissions(): List<PersistedUriPermissionState> = delegate.persistedUriPermissions()

                override fun takePersistablePermission(
                    treeUri: String,
                    writable: Boolean,
                ) = delegate.takePersistablePermission(treeUri, writable)

                override fun releasePersistablePermission(
                    treeUri: String,
                    releaseRead: Boolean,
                    releaseWrite: Boolean,
                ) = delegate.releasePersistablePermission(treeUri, releaseRead, releaseWrite)

                override fun isAllFilesAccessGranted(): Boolean = delegate.isAllFilesAccessGranted()
            }
        val flakyMulti = MultiFolderStorageManager(flakySaveBackend)
        flakyMulti.grantFolder(subject.accountIdentity, subject.botProfile, folderC, "FolderC", writable = true, siteKey = site)
        flakySaveBackend.saves = 0
        flakySaveBackend.failAtSave = 2
        try {
            syncMultiFolderRootsForAllFilesGrant(
                multi = flakyMulti,
                owner = subject.accountIdentity,
                profile = subject.botProfile,
                grant = allFilesRo,
                site = site,
                hasOsWritePermission = { true },
            )
            fail("Expected downgrade failure to throw IllegalStateException")
        } catch (_: IllegalStateException) {
        }
        val afterDowngradeRollback = flakyMulti.listFolders(subject.accountIdentity, subject.botProfile).associateBy { it.treeUri }
        assertTrue(afterDowngradeRollback.getValue(folderA).writable)
        assertTrue(afterDowngradeRollback.getValue(folderC).writable)
    }
}
