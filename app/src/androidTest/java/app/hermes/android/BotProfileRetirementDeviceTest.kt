package app.hermes.android

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Tests actual app-private persistence with a unique owner. No provider, calendar or server is used. */
class BotProfileRetirementDeviceTest {
    @Test
    fun lateRegistrationAndOldReceiptCannotCrossRetirementAndExplicitEmptyRePair() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "account-" + UUID.randomUUID().toString().padEnd(43, 't')
        val account = AccountStorageScope.registered(id)
        val binding = MobileBinding("local-fixture", "test".repeat(10))
        val old = MobileGrantSubject("https://retired.invalid", id, binding.id, "planner")
        val sibling = old.copy(botProfile = "another")
        val repository = MobileGrantStore.forContext(app)
        val origin = old.normalizedOrigin
        val exit = MobileProfileExit(origin, id) { it == old.botProfile }

        fun registration(profile: String) =
            MobileRegistration(app, account, profile, false, MobileProfileSessions.capture(origin, id, profile))
        val staleRegistration = registration(old.botProfile)
        val oldReceipts = MobileReceiptLog(app, account, old.botProfile)

        fun grant(subject: MobileGrantSubject) =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("fixture")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = true,
                createdAtWallMs = System.currentTimeMillis(),
            )
        try {
            val otherGrant = repository.upsert(grant(sibling))
            repository.upsert(grant(old))
            registration(sibling.botProfile).run {
                prepare(binding.id, withdrawing = false)
                acknowledge(binding.id, withdrawn = false)
            }
            staleRegistration.prepare(binding.id, withdrawing = false)
            val task = MobileTask("old", "lease", "calendar.events", JSONObject())
            val answer = JSONObject().put("status", "succeeded")
            oldReceipts.prepare(binding, task, answer)
            app.retireMobileProfiles(exit)
            assertTrue(runCatching { staleRegistration.acknowledge(binding.id, withdrawn = false) }.isFailure)
            assertTrue(registration(sibling.botProfile).registered)
            val reopened = MobileGrantStore.forContext(app)
            assertTrue(reopened.isGrantStillActive(sibling, otherGrant.grantId))
            assertTrue(reopened.isRequestRevoked(old, task.id))
            assertTrue(reopened.activeGrantsFor(old).isEmpty())
            val pairing = registration(old.botProfile)
            assertTrue(pairing.retired)
            assertNull(pairing.deviceId)
            assertTrue(runCatching { pairing.prepare(binding.id, withdrawing = false) }.isFailure)
            assertTrue(reopened.resetRetiredPairing(old, pairing.retired))
            val epoch = reopened.subjectGenerationFor(old)
            pairing.prepare(binding.id, withdrawing = false, resetting = true)
            assertTrue(registration(old.botProfile).retired)
            assertNull(registration(old.botProfile).deviceId)
            assertTrue(ConnectorWireRegistration.fromActiveGrants(reopened.activeGrantsFor(old)).grants.isEmpty())
            pairing.acknowledge(binding.id, withdrawn = false) { reopened.pairedEmpty(old, epoch) }
            assertTrue(pairing.registered)
            assertTrue(MobileGrantStore.forContext(app).activeGrantsFor(old).isEmpty())
            assertTrue(runCatching { oldReceipts.prepare(binding, task, answer) }.isFailure)
            assertFalse(MobileReceiptLog(app, account, old.botProfile).hasPending)
            assertTrue(registration(sibling.botProfile).registered)
            assertTrue(MobileGrantStore.forContext(app).isGrantStillActive(sibling, otherGrant.grantId))
        } finally {
            MobileProfileSessions.retire(MobileProfileExit(origin, id) { true })
            val policies = SharedPreferencesMobileGrantStorage(app)
            for (subject in listOf(old, sibling)) {
                policies.remove(subject.storageKey())
                val key = UUID.nameUUIDFromBytes(subject.storageKey().encodeToByteArray())
                app.deleteSharedPreferences(accountPreferenceName("mobile_grant_policy_v2", key))
            }
            app.deleteSharedPreferences(accountPreferenceName("calendar_registration", UUID.nameUUIDFromBytes(id.encodeToByteArray())))
        }
    }

    /** Real app-private preferences. A fresh index stands in for reopening the screen. */
    @Test
    fun explicitContinuationAfterAnUnconfirmedChangeKeepsTheHeldRowAndStartsASeparateOwner() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val key = "account-" + UUID.randomUUID()
        val proof = DeliveryEvidence(app, key, "library-owners")
        val prefs = app.accountPreferences("library_artifacts", key)
        val body = "保留这一段"

        fun note(owner: String) =
            requireNotNull(
                keptPrivateText("planner", "sid", "记录", ChatMsg("assistant", listOf(Part.Text(body)), serverId = 10L, sentAt = 15L), body),
            ).copy(indexOwner = owner)
        try {
            val library = LibraryArtifactIndex(app, key)
            assertTrue(library.keepFromMessage(note("")))
            val artifacts = ProfileArtifacts(app, key, "https://retired.invalid")
            val hold = requireNotNull(artifacts.beginReview("planner"))
            val held = requireNotNull(artifacts.heldIdentity("planner"))
            assertFalse(artifacts.continueAsNew("planner", HeldArtifactOwner("${held.owner}-stale", held.request)))
            assertTrue(LibraryArtifactIndex(app, key).underReview("planner"))
            assertTrue(LibraryArtifactIndex(app, key).unsettledOwners("planner").isEmpty())
            assertTrue(artifacts.continueAsNew("planner", held))
            assertFalse(library.releaseRejected("planner", hold))
            val reopened = LibraryArtifactIndex(app, key)
            assertFalse(reopened.underReview("planner"))
            val next = requireNotNull(reopened.sourceOwner("planner"))
            assertTrue(next.isNotEmpty())
            assertTrue(reopened.all().isEmpty())
            assertFalse(reopened.keepFromMessage(note("")))
            assertEquals(listOf(held.owner), reopened.unsettledOwners("planner"))
            assertTrue(prefs.getString(botPreferencePrefix(key) + "items_v1", null).orEmpty().contains(body))
            assertFalse(artifacts.continueAsNew("planner", held))
            assertTrue(reopened.keepFromMessage(note(next)))
        } finally {
            listOf("review", "active", "retired").forEach { proof.revoke("$it:planner") }
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun continuationGuardProtectsDiscoveryCardsAndLeavesIndependentPhoneGrantsUntouched() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "account-" + UUID.randomUUID().toString().padEnd(43, 'c')
        val account = AccountStorageScope.registered(id)
        val origin = "https://retired.invalid"
        val binding = MobileBinding("local-fixture", "test".repeat(10))
        val subject = MobileGrantSubject(origin, id, binding.id, "planner")
        val repository = MobileGrantStore.forContext(app)
        val libraryProof = DeliveryEvidence(app, id, "library-owners")
        val discoveryProof = DeliveryEvidence(app, id, "artifact-sessions")
        val libraryPrefs = app.accountPreferences("library_artifacts", id)
        val discoveryPrefs = app.accountPreferences("artifact_discovery", id)
        val session = ArtifactSession(id, origin, "planner", "sid")
        val body = "保留这一段"

        fun note(owner: String) =
            requireNotNull(
                keptPrivateText("planner", "sid", "记录", ChatMsg("assistant", listOf(Part.Text(body)), serverId = 10L, sentAt = 15L), body),
            ).copy(indexOwner = owner)

        fun grant() =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("fixture")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = true,
                createdAtWallMs = System.currentTimeMillis(),
            )

        fun registration() = MobileRegistration(app, account, "planner", false, MobileProfileSessions.capture(origin, id, "planner"))
        try {
            val oldGrant = repository.upsert(grant())
            registration().run {
                prepare(binding.id, withdrawing = false)
                acknowledge(binding.id, withdrawn = false)
            }
            val library = LibraryArtifactIndex(app, id)
            val tracker = ArtifactDiscoveryTracker(app, id)
            assertTrue(library.keepFromMessage(note("")))
            val oldCard = tracker.recordMessage(session, "local", "MEDIA:/workspace/plan.md", messageId = 8L).single()
            app.retireMobileProfiles(MobileProfileExit(origin, id) { it == "planner" })
            val artifacts = ProfileArtifacts(app, id, origin)
            val hold = requireNotNull(artifacts.beginReview("planner"))
            val held = requireNotNull(artifacts.heldIdentity("planner"))
            // User personally re-pairs empty and grants a fresh independent phone permission while pending.
            val pairing = registration()
            assertTrue(repository.resetRetiredPairing(subject, pairing.retired))
            val epoch = repository.subjectGenerationFor(subject)
            pairing.prepare(binding.id, withdrawing = false, resetting = true)
            pairing.acknowledge(binding.id, withdrawn = false) { repository.pairedEmpty(subject, epoch) }
            val currentGrant = MobileGrantStore.forContext(app).upsert(grant())

            assertTrue(runCatching { artifacts.continueAsNew("planner", held) { throw IllegalStateException("cancelled") } }.isFailure)
            assertTrue(artifacts.pending("planner"))
            val probeBefore = ArtifactDiscoveryTracker(discoveryPrefs, id, evidence = discoveryProof)
            assertEquals(listOf(oldCard.slug), probeBefore.allTrackedArtifacts({ it == session }).map { it.slug })

            assertTrue(artifacts.continueAsNew("planner", held))
            assertFalse(artifacts.pending("planner"))
            assertFalse(artifacts.releaseRejected("planner", hold))
            val probeAfter = ArtifactDiscoveryTracker(discoveryPrefs, id, evidence = discoveryProof)
            assertTrue(probeAfter.allTrackedArtifacts({ it == session }).isEmpty())
            val reopened = LibraryArtifactIndex(app, id)
            assertTrue(reopened.sourceOwner("planner")?.isNotEmpty() == true)
            assertEquals(listOf(held.owner), reopened.unsettledOwners("planner"))
            assertTrue(libraryPrefs.getString(botPreferencePrefix(id) + "items_v1", null).orEmpty().contains(body))

            val grantsAfter = MobileGrantStore.forContext(app)
            assertFalse(grantsAfter.isGrantStillActive(subject, oldGrant.grantId))
            assertTrue(grantsAfter.isGrantStillActive(subject, currentGrant.grantId))
            assertTrue(registration().registered)
        } finally {
            MobileProfileSessions.retire(MobileProfileExit(origin, id) { true })
            listOf("review", "active", "retired").forEach { libraryProof.revoke("$it:planner") }
            discoveryProof.revoke(taskKey(origin, "planner", "sid"))
            libraryPrefs.edit().clear().commit()
            discoveryPrefs.edit().clear().commit()
            SharedPreferencesMobileGrantStorage(app).remove(subject.storageKey())
            val policyKey = UUID.nameUUIDFromBytes(subject.storageKey().encodeToByteArray())
            app.deleteSharedPreferences(accountPreferenceName("mobile_grant_policy_v2", policyKey))
            app.deleteSharedPreferences(accountPreferenceName("calendar_registration", UUID.nameUUIDFromBytes(id.encodeToByteArray())))
        }
    }

    @Test
    fun unpairedSingleFolderBotRevokedThroughRetirementEntriesNeverReinheritsFolderAndPreservesSharedUri() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://unpaired-folders.invalid"
        val ownerA = "acct-a-" + UUID.randomUUID().toString().padEnd(36, 'a')
        val ownerB = "acct-b-" + UUID.randomUUID().toString().padEnd(36, 'b')
        val sharedUri = "content://fixture.documents/tree/shared-${UUID.randomUUID()}"
        val folderPrefs = app.getSharedPreferences("phone_bot_folders", Context.MODE_PRIVATE)
        val folders = PhoneFolders(app)
        val createdKeys = mutableListOf<String>()

        fun seedSingleFolder(
            owner: String,
            profile: String,
            edit: Boolean,
            includeProfileField: Boolean,
        ) {
            val k = PhoneFolders.key(owner, profile)
            createdKeys += k
            val payload =
                JSONObject()
                    .put("tree", sharedUri)
                    .put("label", "SharedDocs")
                    .put("edit", edit)
                    .put("revision", UUID.randomUUID().toString())
                    .put("owner", phoneTextDigest(owner))
                    .put("site", phoneTextDigest(origin))
                    .put("id", UUID.randomUUID().toString())
                    .apply { if (includeProfileField) put("profile", profile) }
            assertTrue(folderPrefs.edit().putString(k, payload.toString()).commit())
        }

        try {
            // Unpaired Bots (no MobileRegistration, no MobileGrantStore entry) sharing one SAF URI with sibling & another user.
            seedSingleFolder(ownerA, "ghost", edit = true, includeProfileField = true)
            seedSingleFolder(ownerA, "legacy-del", edit = true, includeProfileField = false)
            seedSingleFolder(ownerA, "legacy-shrink", edit = true, includeProfileField = false)
            seedSingleFolder(ownerA, "keeper", edit = false, includeProfileField = true)
            seedSingleFolder(ownerB, "ghost", edit = true, includeProfileField = true)

            assertNotNull(folders.folder(ownerA, "ghost"))
            assertNotNull(folders.folder(ownerA, "legacy-del"))
            assertNotNull(folders.folder(ownerA, "legacy-shrink"))
            assertNotNull(folders.folder(ownerA, "keeper"))
            assertNotNull(folders.folder(ownerB, "ghost"))

            // 1. Direct predicate retirement clears unpaired Bot's single folder without touching sibling or ownerB.
            app.retireMobileProfiles(MobileProfileExit(origin, ownerA) { it == "ghost" })
            assertNull(folders.folder(ownerA, "ghost"))
            assertNotNull(folders.folder(ownerA, "keeper"))
            assertNotNull(folders.folder(ownerB, "ghost"))

            // 2. NativeGateway.commitBotIdentityChange entry clears legacy single-folder record without "profile" field.
            app.retireMobileProfiles(
                MobileProfileExit(origin, ownerA) { it == "legacy-del" },
                removedProfiles = listOf("legacy-del"),
            )
            assertNull(folders.folder(ownerA, "legacy-del"))
            assertNotNull(folders.folder(ownerA, "keeper"))
            assertNotNull(folders.folder(ownerB, "ghost"))

            // 3. NativeGateway.restrictRoutes entry clears omitted legacy single-folder Bot and protects sibling + ownerB.
            app.retireMobileProfiles(
                MobileProfileExit(origin, ownerA) { it !in setOf("keeper") },
                retainedProfiles = listOf("keeper"),
            )
            assertNull(folders.folder(ownerA, "legacy-shrink"))
            assertNotNull(folders.folder(ownerA, "keeper"))
            assertNotNull(folders.folder(ownerB, "ghost"))

            // 4. Same-name Bot "ghost" recreated under ownerA does NOT inherit old single folder.
            app.retireMobileProfiles(
                MobileProfileExit(origin, ownerA) { it !in setOf("ghost", "keeper") },
                retainedProfiles = listOf("ghost", "keeper"),
            )
            assertNull(folders.folder(ownerA, "ghost"))
            assertNotNull(folders.folder(ownerA, "keeper"))
            assertNotNull(folders.folder(ownerB, "ghost"))
            // Shared URI still referenced by ownerA/keeper (read) and ownerB/ghost (write) -> neither OS flag released.
            assertEquals(
                FolderRelease(read = false, write = false),
                unusedFolderPermissions(listOf(false, true), emptyList(), read = true, write = true),
            )

            // 5. DashboardSessions.clearLoginAndPhoneAccess entry clears ownerA completely while preserving ownerB.
            app.retireMobileProfiles(
                MobileProfileExit(origin, ownerA) { true },
                retainedProfiles = emptyList(),
            )
            assertNull(folders.folder(ownerA, "keeper"))
            assertNotNull(folders.folder(ownerB, "ghost"))
        } finally {
            MobileProfileSessions.retire(MobileProfileExit(origin, ownerA) { true })
            MobileProfileSessions.retire(MobileProfileExit(origin, ownerB) { true })
            val editor = folderPrefs.edit()
            createdKeys.forEach(editor::remove)
            editor.commit()
            for (owner in listOf(ownerA, ownerB)) {
                app.deleteSharedPreferences(
                    accountPreferenceName("calendar_registration", UUID.nameUUIDFromBytes(owner.encodeToByteArray())),
                )
            }
        }
    }
}
