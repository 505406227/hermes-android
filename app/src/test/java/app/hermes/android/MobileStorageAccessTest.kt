package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MobileStorageAccessTest {
    private class FakeStorageBackend : StorageGrantBackend {
        var rawJson: String? = null
        val osPermissions = LinkedHashMap<String, PersistedUriPermissionState>()
        var allFilesGranted: Boolean = false
        var failWrite = false

        override fun loadRawJson(): String? = rawJson

        override fun saveRawJson(serialized: String): Boolean {
            if (failWrite) return false
            rawJson = serialized
            return true
        }

        override fun persistedUriPermissions(): List<PersistedUriPermissionState> = osPermissions.values.toList()

        override fun takePersistablePermission(
            treeUri: String,
            writable: Boolean,
        ) {
            val prev = osPermissions[treeUri]
            osPermissions[treeUri] =
                PersistedUriPermissionState(
                    uri = treeUri,
                    read = true,
                    write = writable || (prev?.write == true),
                )
        }

        override fun releasePersistablePermission(
            treeUri: String,
            releaseRead: Boolean,
            releaseWrite: Boolean,
        ) {
            val prev = osPermissions[treeUri] ?: return
            val nextRead = if (releaseRead) false else prev.read
            val nextWrite = if (releaseWrite) false else prev.write
            if (!nextRead && !nextWrite) {
                osPermissions.remove(treeUri)
            } else {
                osPermissions[treeUri] = prev.copy(read = nextRead, write = nextWrite)
            }
        }

        override fun isAllFilesAccessGranted(): Boolean = allFilesGranted
    }

    @Test
    fun removingEitherSingleOrMultipleGrantReleasesOnlyUnreferencedAndroidUriFlags() {
        for (single in listOf(emptyList(), listOf(false), listOf(true), listOf(false, true))) {
            for (multiple in listOf(emptyList(), listOf(false), listOf(true), listOf(true, false))) {
                for (read in listOf(true, false)) {
                    for (write in listOf(true, false)) {
                        val references = single + multiple
                        val actual = unusedFolderPermissions(single, multiple, read, write)
                        assertEquals(read && references.isEmpty(), actual.read)
                        assertEquals(write && true !in references, actual.write)
                    }
                }
            }
        }
    }

    @Test
    fun rosterShrinkAndLogoutKeepOtherOwnersEvenWhenUriAndSiteMatch() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val uri = "content://provider/tree/shared"
        val site = "https://example.invalid"
        manager.grantFolder("first", "a", uri, "A", true, site)
        manager.grantFolder("first", "b", uri, "B", false, site)
        manager.grantFolder("other", "a", uri, "A", false, site)
        backend.failWrite = true
        assertTrue(runCatching { manager.retainProfiles("first", setOf("b")) }.isFailure)
        assertTrue(backend.osPermissions.getValue(uri).write)
        assertEquals(1, manager.listFolders("first", "a").size)
        backend.failWrite = false
        assertEquals(1, manager.retainProfiles("first", setOf("b")))
        assertFalse(backend.osPermissions.getValue(uri).write)
        assertTrue(backend.osPermissions.getValue(uri).read)
        assertTrue(manager.listFolders("first", "a").isEmpty())
        assertEquals(1, manager.retainProfiles("first", emptySet()))
        assertEquals(1, manager.listFolders("other", "a").size)
        assertTrue(backend.osPermissions.getValue(uri).read)
        assertEquals(1, manager.revokeAllForProfile("other", "a"))
        assertTrue(backend.osPermissions.isEmpty())
    }

    @Test
    fun unreadableFolderLedgerNeverOverwritesAnotherUsersReferences() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val uri = "content://provider/tree/shared"
        backend.rawJson = "damaged"
        backend.takePersistablePermission(uri, true)
        assertTrue(runCatching { manager.revokeAllForProfile("first", "a") }.isFailure)
        assertTrue(runCatching { manager.grantFolder("first", "a", uri, "A", false, "site") }.isFailure)
        assertEquals("damaged", backend.rawJson)
        assertEquals(null, manager.referencesForTree(uri))
        assertTrue(backend.osPermissions.getValue(uri).write)
    }

    @Test
    fun supportsMultipleSimultaneousFoldersAndStrictProfileSiteIsolation() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend, clock = { Instant.parse("2026-05-10T00:00:00Z") })

        val f1 =
            manager.grantFolder(
                owner = "acct-1",
                profile = "bot-a",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments",
                label = "Documents",
                writable = true,
                siteKey = "https://srv-a.example",
            )
        val f2 =
            manager.grantFolder(
                owner = "acct-1",
                profile = "bot-a",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownloads",
                label = "Downloads",
                writable = true,
                siteKey = "https://srv-a.example",
            )
        val f3 =
            manager.grantFolder(
                owner = "acct-1",
                profile = "bot-a",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AWork",
                label = "Work",
                writable = false,
                siteKey = "https://srv-a.example",
            )
        manager.grantFolder(
            owner = "acct-1",
            profile = "bot-b",
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3ANotes",
            label = "Notes",
            writable = true,
            siteKey = "https://srv-b.example",
        )

        assertEquals(listOf(f1.id, f2.id, f3.id), manager.listFolders("acct-1", "bot-a").map { it.id })
        assertEquals(1, manager.listFolders("acct-1", "bot-b").size)
        assertEquals(0, manager.listFolders("acct-2", "bot-a").size)

        // Revoking site B leaves site A untouched.
        assertEquals(1, manager.revokeAllForSite("https://srv-b.example"))
        assertEquals(3, manager.listFolders("acct-1", "bot-a").size)
        assertEquals(0, manager.listFolders("acct-1", "bot-b").size)
    }

    @Test
    fun referenceCountedUriReleasePreservesSharedReadWhenWritableBotRevokes() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val sharedUri = "content://com.android.externalstorage.documents/tree/primary%3AShared"

        val writableGrant =
            manager.grantFolder("acct-1", "bot-writer", sharedUri, "Shared", writable = true, siteKey = "site-1")
        val readOnlyGrant =
            manager.grantFolder("acct-1", "bot-reader", sharedUri, "Shared", writable = false, siteKey = "site-1")

        assertTrue(backend.osPermissions[sharedUri]?.read == true)
        assertTrue(backend.osPermissions[sharedUri]?.write == true)

        // Revoking writable bot releases write permission but keeps read for bot-reader.
        assertTrue(manager.revokeFolder(writableGrant.id))
        assertTrue(backend.osPermissions[sharedUri]?.read == true)
        assertFalse(backend.osPermissions[sharedUri]?.write == true)

        // Revoking last holder releases read permission completely.
        assertTrue(manager.revokeFolder(readOnlyGrant.id))
        assertFalse(backend.osPermissions.containsKey(sharedUri))

        // Re-granting an existing writable folder as read-only releases OS write permission immediately.
        val soloUri = "content://com.android.externalstorage.documents/tree/primary%3ASolo"
        manager.grantFolder("acct-1", "bot-solo", soloUri, "Solo", writable = true, siteKey = "site-1")
        assertTrue(backend.osPermissions[soloUri]?.write == true)
        manager.grantFolder("acct-1", "bot-solo", soloUri, "Solo", writable = false, siteKey = "site-1")
        assertTrue(backend.osPermissions[soloUri]?.read == true)
        assertFalse(backend.osPermissions[soloUri]?.write == true)

        // When another bot still holds write on the same URI, re-granting one bot read-only preserves OS write.
        manager.grantFolder("acct-1", "bot-a", soloUri, "Solo", writable = true, siteKey = "site-1")
        manager.grantFolder("acct-1", "bot-b", soloUri, "Solo", writable = true, siteKey = "site-1")
        manager.grantFolder("acct-1", "bot-a", soloUri, "Solo", writable = false, siteKey = "site-1")
        assertTrue(backend.osPermissions[soloUri]?.write == true)
    }

    @Test
    fun reconcileDetectsSystemRevocationsAndWriteDowngrades() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val uriKeep = "content://docs/tree/keep"
        val uriDowngrade = "content://docs/tree/downgrade"
        val uriRevoked = "content://docs/tree/revoked"

        manager.grantFolder("u1", "p1", uriKeep, "Keep", writable = true, siteKey = "s1")
        manager.grantFolder("u1", "p1", uriDowngrade, "Downgrade", writable = true, siteKey = "s1")
        manager.grantFolder("u1", "p1", uriRevoked, "Revoked", writable = true, siteKey = "s1")

        // Simulate external OS revocation & write strip + All-Files toggle enabled.
        backend.osPermissions.remove(uriRevoked)
        backend.osPermissions[uriDowngrade] = PersistedUriPermissionState(uriDowngrade, read = true, write = false)
        backend.allFilesGranted = true

        val report = manager.reconcile("u1", "p1")
        assertTrue(report.allFilesAccessGranted)
        assertEquals(2, report.activeFolders.size)
        assertEquals(listOf(uriRevoked), report.revokedBySystem.map { it.treeUri })
        assertEquals(listOf(uriDowngrade), report.downgradedToReadOnly.map { it.treeUri })
        assertFalse(report.activeFolders.first { it.treeUri == uriDowngrade }.writable)
    }

    @Test
    fun batchWriteLifts6MiBAndSingleFileCapsWhileBlockingTraversalAndDisallowedWrites() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val uri = "content://docs/tree/project"

        val folder =
            manager.grantFolder(
                owner = "u1",
                profile = "p1",
                treeUri = uri,
                label = "Project",
                writable = true,
                siteKey = "s1",
                maxFileBytes = null,
                allowBatchWrites = true,
            )

        // 15 files including a 50 MiB asset (> 6 MiB) are allowed when authorized!
        val largeBatch =
            (1..15).map { idx ->
                StorageBatchWriteItem(
                    relativePath = "exports/asset_$idx.bin",
                    byteSize = if (idx == 1) 50L * 1024L * 1024L else 128L * 1024L,
                )
            }
        val allowed = manager.authorizeBatchWrite("u1", "p1", folder.id, largeBatch)
        assertTrue(allowed is StorageBatchWriteDecision.Allowed)
        assertEquals(15, (allowed as StorageBatchWriteDecision.Allowed).items.size)
        assertTrue(allowed.totalBytes > 50L * 1024L * 1024L)

        // Path traversal rejected.
        val traversal =
            manager.authorizeBatchWrite(
                "u1",
                "p1",
                folder.id,
                listOf(StorageBatchWriteItem("../escape.txt", 10L)),
            )
        assertTrue(traversal is StorageBatchWriteDecision.Denied)

        // User-configured maxFileBytes respected.
        val capped =
            manager.grantFolder(
                owner = "u1",
                profile = "p1",
                treeUri = "content://docs/tree/capped",
                label = "Capped",
                writable = true,
                siteKey = "s1",
                maxFileBytes = 1024L,
                allowBatchWrites = false,
            )
        assertTrue(
            manager.authorizeBatchWrite(
                "u1",
                "p1",
                capped.id,
                listOf(StorageBatchWriteItem("big.txt", 2048L)),
            ) is StorageBatchWriteDecision.Denied,
        )
        assertTrue(
            manager.authorizeBatchWrite(
                "u1",
                "p1",
                capped.id,
                listOf(
                    StorageBatchWriteItem("a.txt", 100L),
                    StorageBatchWriteItem("b.txt", 100L),
                ),
            ) is StorageBatchWriteDecision.Denied,
        )

        // Downgrading folder to read-only blocks subsequent writes immediately.
        manager.downgradeFolderToReadOnly(folder.id)
        assertTrue(
            manager.authorizeBatchWrite(
                "u1",
                "p1",
                folder.id,
                listOf(StorageBatchWriteItem("ok.txt", 10L)),
            ) is StorageBatchWriteDecision.Denied,
        )
    }

    @Test
    fun permissionReturnTrackerAndChannelGuidanceReportExactTransitions() {
        var granted = false
        val tracker = StoragePermissionReturnTracker { granted }

        assertEquals(StorageSettingsReturnOutcome.Unchanged, tracker.onReturnToForeground())

        tracker.markLaunched(PendingStorageSettingsAction.ALL_FILES_ACCESS)
        assertTrue(tracker.hasPendingCheck)
        assertEquals(StorageSettingsReturnOutcome.CancelledOrDenied, tracker.onReturnToForeground())
        assertFalse(tracker.hasPendingCheck)

        tracker.markLaunched(PendingStorageSettingsAction.ALL_FILES_ACCESS)
        granted = true
        assertEquals(StorageSettingsReturnOutcome.Granted, tracker.onReturnToForeground())

        tracker.markLaunched(PendingStorageSettingsAction.ALL_FILES_ACCESS)
        granted = false
        assertEquals(StorageSettingsReturnOutcome.Revoked, tracker.onReturnToForeground())

        val sideload = storageChannelGuidance(StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE)
        assertTrue(sideload.allFilesAccessAllowed)
        assertEquals(StorageGrantMode.SAF_TREE_PERSISTED, sideload.recommendedPrimaryMode)

        val play = storageChannelGuidance(StorageDistributionChannel.GOOGLE_PLAY_STORE)
        assertFalse(play.allFilesAccessAllowed)
        assertEquals(StorageGrantMode.SAF_TREE_PERSISTED, play.recommendedPrimaryMode)

        val unknown = storageChannelGuidance(StorageDistributionChannel.UNKNOWN_OR_RESTRICTED)
        assertFalse(unknown.allFilesAccessAllowed)
        assertEquals(StorageGrantMode.SAF_TREE_PERSISTED, unknown.recommendedPrimaryMode)
    }

    @Test
    fun classifyStorageDistributionChannelFailsClosedOnLookupFailureAndDetectsPlayInAllFields() {
        // Lookup failure (e.g. NameNotFoundException / SecurityException / RuntimeException) MUST fail closed.
        assertEquals(
            StorageDistributionChannel.UNKNOWN_OR_RESTRICTED,
            classifyStorageDistributionChannel(lookupSucceeded = false, installerPackages = emptyList()),
        )
        assertEquals(
            StorageDistributionChannel.UNKNOWN_OR_RESTRICTED,
            classifyStorageDistributionChannel(lookupSucceeded = false, installerPackages = listOf(null, null, null)),
        )
        assertFalse(
            storageChannelGuidance(
                classifyStorageDistributionChannel(lookupSucceeded = false, installerPackages = listOf("com.example.installer")),
            ).allFilesAccessAllowed,
        )

        // Play Store detected in ANY of installing / initiating / originating fields.
        assertEquals(
            StorageDistributionChannel.GOOGLE_PLAY_STORE,
            classifyStorageDistributionChannel(lookupSucceeded = true, installerPackages = listOf("com.android.vending", null, null)),
        )
        assertEquals(
            StorageDistributionChannel.GOOGLE_PLAY_STORE,
            classifyStorageDistributionChannel(lookupSucceeded = true, installerPackages = listOf(null, "com.android.vending", null)),
        )
        assertEquals(
            StorageDistributionChannel.GOOGLE_PLAY_STORE,
            classifyStorageDistributionChannel(
                lookupSucceeded = true,
                installerPackages = listOf("com.example.mdm", null, "com.android.vending"),
            ),
        )

        // Successful lookup with null (adb/sideload) or non-Play installer allows sideload guidance.
        assertEquals(
            StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE,
            classifyStorageDistributionChannel(lookupSucceeded = true, installerPackages = listOf(null, null, null)),
        )
        assertEquals(
            StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE,
            classifyStorageDistributionChannel(lookupSucceeded = true, installerPackages = listOf("com.example.mdm", null, null)),
        )
    }

    @Test
    fun revokeMatchingProfilesClearsUnpairedBotFoldersWhilePreservingOtherBotsAndSharedUri() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val sharedUri = "content://docs/tree/shared"
        val exclusiveUri = "content://docs/tree/ghost-only"

        manager.grantFolder("acct-1", "ghost", sharedUri, "Shared", writable = true, siteKey = "https://srv.invalid")
        manager.grantFolder("acct-1", "ghost", exclusiveUri, "GhostOnly", writable = true, siteKey = "https://srv.invalid")
        manager.grantFolder("acct-1", "keeper", sharedUri, "Shared", writable = false, siteKey = "https://srv.invalid")
        manager.grantFolder("acct-2", "ghost", sharedUri, "Shared", writable = false, siteKey = "https://srv.invalid")

        val removed = manager.revokeMatchingProfiles("acct-1") { it == "ghost" }
        assertEquals(setOf("ghost"), removed)
        assertTrue(manager.listFolders("acct-1", "ghost").isEmpty())
        assertEquals(1, manager.listFolders("acct-1", "keeper").size)
        assertEquals(1, manager.listFolders("acct-2", "ghost").size)
        // Exclusive URI released completely; shared URI downgraded to read-only while keeper & acct-2 remain active.
        assertFalse(backend.osPermissions.containsKey(exclusiveUri))
        assertTrue(backend.osPermissions[sharedUri]?.read == true)
        assertFalse(backend.osPermissions[sharedUri]?.write == true)
    }

    @Test
    fun recreatedSameNameUnpairedBotDoesNotRegainRevokedFolderWhileSiblingRetainsSharedUri() {
        val backend = FakeStorageBackend()
        val manager = MultiFolderStorageManager(backend)
        val sharedUri = "content://docs/tree/team-shared"
        val exclusiveUri = "content://docs/tree/alpha-private"
        val site = "https://srv.invalid"

        manager.grantFolder("owner-1", "alpha", sharedUri, "Team", writable = true, siteKey = site)
        manager.grantFolder("owner-1", "alpha", exclusiveUri, "AlphaOnly", writable = true, siteKey = site)
        manager.grantFolder("owner-1", "beta", sharedUri, "Team", writable = false, siteKey = site)
        manager.grantFolder("owner-2", "alpha", sharedUri, "Team", writable = true, siteKey = site)

        // Roster shrink removes "alpha" for owner-1 while keeping "beta" and owner-2's same-name "alpha".
        assertEquals(2, manager.retainProfiles("owner-1", setOf("beta")))
        assertTrue(manager.listFolders("owner-1", "alpha").isEmpty())
        assertEquals(1, manager.listFolders("owner-1", "beta").size)
        assertEquals(1, manager.listFolders("owner-2", "alpha").size)
        assertFalse(backend.osPermissions.containsKey(exclusiveUri))
        assertTrue(backend.osPermissions[sharedUri]?.read == true)
        assertTrue(backend.osPermissions[sharedUri]?.write == true)

        // When a brand-new Bot named "alpha" reappears in owner-1's roster, it has zero inherited folders.
        assertEquals(0, manager.retainProfiles("owner-1", setOf("alpha", "beta")))
        assertTrue(manager.listFolders("owner-1", "alpha").isEmpty())
        assertEquals(1, manager.listFolders("owner-1", "beta").size)
        assertEquals(1, manager.listFolders("owner-2", "alpha").size)
    }

    @Test
    fun resolveEffectiveFilesBridgeScopeHandlesAllFilesSpecificFoldersDeniedAndWireExclusion() {
        val nowWall = 1_776_200_000_000L
        val site = "https://srv.invalid"
        val subject =
            MobileGrantSubject(
                serverOrigin = site,
                accountIdentity = "acct-ph08",
                deviceId = "dev-ph08",
                botProfile = "default",
            )
        val rootA = "content://docs/tree/primary%3ARootA"
        val rootB = "content://docs/tree/primary%3ARootB"

        val allFilesReadOnly =
            MobileCapabilityGrant(
                grantId = "all-files-read",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.ALL_FILES),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowWall,
            )
        // Missing OS MANAGE_EXTERNAL_STORAGE permission fails closed (default and explicit false).
        assertNull(resolveEffectiveFilesBridgeScope(listOf(allFilesReadOnly), nowWall, site))
        assertNull(resolveEffectiveFilesBridgeScope(listOf(allFilesReadOnly), nowWall, site, hasAllFilesOsPermission = false))

        // Granted OS MANAGE_EXTERNAL_STORAGE bridges ALL_FILES explicitly with exact write flag.
        val allReadScope =
            requireNotNull(resolveEffectiveFilesBridgeScope(listOf(allFilesReadOnly), nowWall, site, hasAllFilesOsPermission = true))
        assertTrue(allReadScope.allFilesGranted)
        assertFalse(allReadScope.allFilesWritable)
        assertTrue(allReadScope.authorizedRoots.isEmpty())
        assertTrue(allReadScope.writableRoots.isEmpty())
        assertEquals(site, allReadScope.siteOrigin)

        val allFilesWritable =
            allFilesReadOnly.copy(
                grantId = "all-files-write",
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                createdAtWallMs = nowWall + 10L,
            )
        val allWriteScope =
            requireNotNull(resolveEffectiveFilesBridgeScope(listOf(allFilesWritable), nowWall, site, hasAllFilesOsPermission = true))
        assertTrue(allWriteScope.allFilesGranted)
        assertTrue(allWriteScope.allFilesWritable)

        // Expired ALL_FILES grant returns null even with OS permission granted.
        val expiredAllFiles =
            allFilesReadOnly.copy(
                grantId = "all-files-expired",
                duration = MobileGrantDuration.TIMED_CUSTOM,
                expiresAtWallMs = nowWall + 50L,
            )
        assertNull(resolveEffectiveFilesBridgeScope(listOf(expiredAllFiles), nowWall + 50L, site, hasAllFilesOsPermission = true))

        // SPECIFIC_FOLDERS stays strictly scoped even when an ALL_FILES grant lacks OS permission.
        val specificReadA =
            MobileCapabilityGrant(
                grantId = "specific-read-a",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(rootA)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowWall + 1L,
            )
        val specificWriteB =
            specificReadA.copy(
                grantId = "specific-write-b",
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(rootB)),
                createdAtWallMs = nowWall + 2L,
            )
        val mixedNoOs =
            requireNotNull(
                resolveEffectiveFilesBridgeScope(
                    activeFilesGrants = listOf(allFilesReadOnly, specificReadA, specificWriteB),
                    nowWallMs = nowWall + 5L,
                    normalizedOrigin = site,
                    hasAllFilesOsPermission = false,
                ),
            )
        assertFalse(mixedNoOs.allFilesGranted)
        assertFalse(mixedNoOs.allFilesWritable)
        assertEquals(setOf(rootA, rootB), mixedNoOs.authorizedRoots)
        assertEquals(setOf(rootB), mixedNoOs.writableRoots)

        // FileAccessTier.DENIED and explicit DENY always return null even with OS permission granted.
        val tierDenied =
            allFilesReadOnly.copy(
                grantId = "tier-denied",
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.DENIED),
                createdAtWallMs = nowWall + 20L,
            )
        assertNull(
            resolveEffectiveFilesBridgeScope(listOf(allFilesWritable, tierDenied), nowWall + 20L, site, hasAllFilesOsPermission = true),
        )
        val explicitDeny =
            allFilesReadOnly.copy(
                grantId = "explicit-deny",
                allowedOperations = emptySet(),
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = nowWall + 30L,
            )
        assertNull(
            resolveEffectiveFilesBridgeScope(
                listOf(allFilesWritable, specificReadA, explicitDeny),
                nowWall + 30L,
                site,
                hasAllFilesOsPermission = true,
            ),
        )

        // Connector v2.0.4 wire registration intentionally excludes FILES, NOTIFICATIONS, and DEVICE_EXECUTION.
        val notificationsGrant =
            MobileCapabilityGrant(
                grantId = "notif-read",
                subject = subject,
                capability = MobileCapability.NOTIFICATIONS,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowWall,
            )
        val deviceExecGrant =
            MobileCapabilityGrant(
                grantId = "device-exec",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(screenReadAll = true, screenControlAll = true),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowWall,
            )
        val locationGrant =
            MobileCapabilityGrant(
                grantId = "loc-read",
                subject = subject,
                capability = MobileCapability.LOCATION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowWall,
            )
        val wire =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(allFilesWritable, notificationsGrant, deviceExecGrant, locationGrant),
                nowWallMs = nowWall,
            )
        assertEquals(setOf("location.read"), wire.grants)
        assertNotNull(resolveEffectiveFilesBridgeScope(listOf(allFilesWritable), nowWall, site, hasAllFilesOsPermission = true))
    }
}
