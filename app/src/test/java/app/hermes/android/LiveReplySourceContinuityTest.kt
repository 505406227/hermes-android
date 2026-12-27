package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LiveReplySourceContinuityTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "rose"
    private val history = profileSessionKey(profile, "stored")
    private val attachment = NativeAttachment("runtime", "stored", JSONObject())
    private val aliases = setOf("before", "runtime", "stored")
    private val checkpoint = NativeCheckpoint("a".repeat(32), 1L, "turn", maybeAccepted = true)
    private val tool =
        Part.Tool(
            "call",
            "write_file",
            "completed",
            "",
            """{"resolved_path":"/work/result.csv","files_modified":["/work/result.csv"],"bytes_written":3}""",
            1L,
            false,
        )
    private val answer = ChatMsg("assistant", listOf(tool, Part.Text("done")), serverId = 43L, nativeAdmissionId = "turn")
    private var roster = listOf(profile, "other")
    private val profiles =
        BotProfileStore(
            BotProfileClient { _, _, _ -> error("No profile requests") },
            loadDirectory = { NativeProfileDirectory(roster.first(), roster) },
            dispatcher = Dispatchers.Unconfined,
        )
    private val origin = "https://example.invalid/".toHttpUrl()
    private val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
    private val auth =
        HermesNativeAuth(
            origin,
            client,
            object : NativeCredentialStore {
                override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                override fun write(credentials: NativeCredentials?) = error("No credential changes")
            },
        )
    private val api = Api(origin, client, auth)
    private val account = requireNotNull(api.taskAccountKey())
    private val index by lazy { LibraryArtifactIndex(DeliveryPersistenceTest.Device(temp.newFolder()), account) }
    private lateinit var state: ChatState
    private lateinit var session: SessionState
    private lateinit var access: TaskAccess
    private lateinit var owner: String

    private fun replaceOwner(): String {
        index.retireProfile(profile)
        index.verifiedProfiles(setOf(profile))
        return requireNotNull(index.sourceOwner(profile)).also { assertTrue(it.isNotBlank()) }
    }

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking { profiles.refreshDirectory() }
        state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply { logged = true }
        val sprint =
            SprintWorkspaceController(OfflineComposerFixture(), api, account, state.appScope, { state.authGeneration }, { state.logged })
        access = TaskAccess(api, state, profiles, sprint)
        session = state.trackSession("before", profile, fromNativeCreate = true)
        state.currentKey = session.key
        owner = replaceOwner()
        assertNotNull(access.locate(session))
    }

    @After
    fun release() {
        if (::state.isInitialized) state.appScope.cancel()
        profiles.close()
        api.deactivate()
        Dispatchers.resetMain()
    }

    private fun capture() = requireNotNull(ReplyArtifactSource.capture(session, access, index))

    private fun restoreProfile() {
        runBlocking {
            roster = listOf("other")
            profiles.refreshDirectory()
            assertNull(access.locate(session))
            roster = listOf(profile, "other")
            profiles.refreshDirectory()
            assertNotNull(access.locate(session))
        }
    }

    private fun completed(source: ReplyArtifactSource?): LiveTurn =
        LiveTurn().apply {
            artifactSource = source
            native = NativeTurnStream(checkpoint).apply { completion = NativeCompletion("completed", assistantRowId = 43L) }
            parts = answer.parts
            endedStatus = "completed"
            finished = true
            session.live = this
        }

    @Test
    fun aPlainCaptureCannotSurviveARouteChangeOrReviveAfterRegrant() {
        val old = capture()
        session.useDirectoryAttachment(attachment)
        assertNull(old.verified(session, access, index))
        val source = capture()
        val row = requireNotNull(source.verified(session, access, index))(answer)
        assertTrue(row.matchesArtifactSource(history, owner))
        assertEquals("turn", row.nativeAdmissionId)
        restoreProfile()
        assertNull(source.verified(session, access, index))
        val fresh = capture()
        assertNotEquals(owner, replaceOwner())
        assertNull(fresh.verified(session, access, index))
    }

    @Test
    fun onlyTheStampedRowAndToolCanResolveAStreamedCallForARecreatedBot() {
        session.useDirectoryAttachment(attachment)
        val source = capture()
        val live = completed(source)
        val row = requireNotNull(source.verified(session, access, index))(answer)
        val key = requireNotNull((row.parts.first() as Part.Tool).deliveryLookup(profile, "stored", row))
        assertEquals(DeliveryLookup(profile, "stored", 43L, "write_file", "call", false, owner), key)
        assertNull(tool.deliveryLookup(profile, "stored", row))
        assertTrue(privateReplyRows(emptyList(), live.parts, profile, "stored", local = false, officeOwner = owner).isEmpty())
    }

    private val reconciler by lazy { SessionArtifactReconciler(index, ConfirmedDeliveries(index::sourceOwner)) }

    private fun anchor(
        existing: ReplyArtifactSource?,
        requested: String = "before",
        verifiedResume: Boolean = false,
    ) = reconciler.reanchorAfterAttachment(existing, session, attachment, requested, aliases, access, verifiedResume)

    @Test
    fun anExplicitAttachmentCanReanchorTheSameGrantedTurnToItsConfirmedTranscriptOnly() {
        val before = capture()
        session.useDirectoryAttachment(attachment)
        assertNull(anchor(before, requested = "sibling"))
        val source = requireNotNull(anchor(before))
        val row = requireNotNull(source.verified(session, access, index))(answer)
        assertTrue(row.matchesArtifactSource(history, owner))
        assertEquals("stored", reconciler.canonicalHistorySessionId(session, listOf(row)))
        assertEquals("runtime", session.sessionId)
        session.storedSessionId = "sibling"
        assertNull(source.verified(session, access, index))
        assertNull(anchor(before))
        session.storedSessionId = "stored"
        session.holdForAccessLoss()
        assertNull(anchor(before, verifiedResume = true))
    }

    @Test
    fun aRestoredCheckpointByItselfDoesNotSupplyFreshEvidence() {
        session.observedNative = checkpoint
        assertNull(anchor(null))
        session.useDirectoryAttachment(attachment)
        assertNull(anchor(null))
        assertNull(anchor(null, requested = "sibling", verifiedResume = true))
        val resumed = requireNotNull(anchor(null, verifiedResume = true))
        assertTrue(requireNotNull(resumed.verified(session, access, index))(answer).matchesArtifactSource(history, owner))
        assertEquals(checkpoint, session.observedNative)
    }

    @Test
    fun verifiedResumeCannotRecaptureAnExistingTurnAcrossGrantOrOwnerReplacement() {
        val original = capture()
        session.useDirectoryAttachment(attachment)
        restoreProfile()
        assertNull(anchor(original, verifiedResume = true))
        val next = capture()
        assertNotEquals(owner, replaceOwner())
        assertNull(anchor(next, requested = "runtime", verifiedResume = true))
    }

    @Test
    fun aVerifiedCompletedStreamCanUseTheToolReceiptBeforeTheFinalRowIsAppended() {
        session.useDirectoryAttachment(attachment)
        val live = completed(capture())
        val result = requireNotNull(reconciler.buildVerifiedLiveReply(session, live, live.parts, access, owner))
        val row = requireNotNull(result.row)
        assertTrue(row.matchesArtifactSource(history, owner))
        assertEquals(43L, row.serverId)
        assertEquals("turn", row.nativeAdmissionId)
        val card =
            requireNotNull(
                ServerDelivery.from(tool.copy(serverMessageId = 42L))?.artifact(profile, "stored", "Budget", 1L),
            ).copy(indexOwner = owner)
        val reads = mutableListOf<DeliveryLookup>()
        val rows =
            privateReplyRows(
                emptyList(),
                result.parts,
                profile,
                "stored",
                local = false,
                confirmed = {
                    reads.add(it)
                    card
                },
                officeOwner = owner,
                liveRow = row,
            )
        assertEquals(listOf(DeliveryLookup(profile, "stored", 43L, "write_file", "call", false, owner)), reads)
        assertEquals(card, rows.getValue(0).generated.single())
        assertTrue(session.messages.isEmpty())
    }

    @Test
    fun aFailedUnfinishedUnattributedOrRevokedStreamCannotSupplyALiveRow() {
        session.useDirectoryAttachment(attachment)
        val live = completed(null)

        fun row(expected: String = owner) = reconciler.buildVerifiedLiveReply(session, live, live.parts, access, expected)?.row
        assertNull(row())
        live.artifactSource = capture()
        assertNotNull(row())
        assertNull(row(expected = "unrelated"))
        live.finished = false
        assertNull(row())
        live.finished = true
        live.endedStatus = "failed"
        assertNull(row())
        live.endedStatus = "completed"
        restoreProfile()
        assertNull(row())
        live.artifactSource = capture()
        assertNotNull(row())
        val newOwner = replaceOwner()
        assertNull(row())
        assertNull(row(expected = newOwner))
    }

    private fun introduceFork() {
        val root = profileSessionKey(profile, "before")
        val row = DirectorySession(history, setOf(root, history), "Child", 12L, false, branchedFrom = "before")
        state.directory = SessionDirectory(stored = listOf(row))
        assertTrue(sessionCrossesForkBoundary(session.knownSessionKeys(), setOf(history), listOf(row)))
    }

    @Test
    fun searchMustNotExposeAParentTranscriptUnderItsNewlyConfirmedChild() {
        session.storedSessionId = "stored"
        session.messages = listOf(answer)
        assertEquals(listOf(answer), access.paletteHistories().single().messages)
        introduceFork()
        assertTrue(access.paletteHistories().isEmpty())
        assertEquals(listOf(answer), session.messages)
    }

    @Test
    fun anAlreadyVisibleSearchResultLosesItsNavigationTargetWhenAForkAppears() {
        session.storedSessionId = "stored"
        session.messages = listOf(answer)
        val selected = access.paletteHistories().single()
        assertEquals(session, selected.resolve(access))
        introduceFork()
        assertNull(selected.resolve(access))
    }

    @Test
    fun locatingAChildMustNotReturnTheOriginalMixedEditor() {
        session.storedSessionId = "stored"
        assertEquals(session, access.locate(profile, "stored")?.let { access.resolve(it) })
        introduceFork()
        assertNull(access.locate(profile, "stored"))
    }

    @Test
    fun aVerifiedPairBelongingToOnePhysicalForkRemainsSearchable() {
        session.storedSessionId = "stored"
        session.messages = listOf(answer)
        val runtime = profileSessionKey(profile, "before")
        val row =
            DirectorySession(runtime, setOf(runtime, history), "Child", 12L, false, storedSessionId = history, branchedFrom = "ancestor")
        state.directory = SessionDirectory(stored = listOf(row))
        val selected = access.paletteHistories().single()
        assertEquals(listOf(answer), selected.messages)
        assertEquals(session, selected.resolve(access))
    }
}
