package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated API 34 verification for #1362 startup-chain wrong-typed SharedPreferences recovery.
 * Uses dedicated temporary SharedPreferences files that are deleted in finally.
 */
class StartupBadPrefRecoveryDeviceTest {
    private class FakePhoneLock(
        @Volatile var isUnlocked: Boolean = true,
    ) : PhoneLock {
        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable = AutoCloseable {}
    }

    private fun appContext(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun botProfilePrefName(accountKey: String): String {
        val account = UUID.nameUUIDFromBytes(accountKey.trimEnd('/').toByteArray(Charsets.UTF_8)).toString()
        return "mo.bot-profiles.$account"
    }

    private fun withIsolatedAccount(
        remote: Boolean = false,
        block: (context: Context, home: String, storage: AccountStorageScope) -> Unit,
    ) {
        val context = appContext()
        val home = "w8c-${UUID.randomUUID().toString().replace("-", "")}"
        val storage =
            if (remote) {
                AccountStorageScope.forAccount("https://$home.example.invalid/".toHttpUrl(), NativeAccountIdentity(home, "local"))
            } else {
                AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity(home, "device"))
            }
        try {
            block(context, home, storage)
        } finally {
            DeliveryEvidence(context, storage.key, "profile-cache").revoke("directory:restricted")
            DeliveryEvidence(context, storage.key, "profile-cache").revoke("default")
            context.deleteSharedPreferences(storage.chatFile)
            context.deleteSharedPreferences(storage.avatarFile)
            context.deleteSharedPreferences(botProfilePrefName(storage.key))
            val accountUuid = UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
            val features =
                listOf(
                    "groups",
                    "deniedPhysicalSessions",
                    "sessionDirectoryAccess",
                    "personalAccess",
                    "templates",
                    "shelves",
                    "readingPositions",
                    "library_artifacts",
                )
            for (feature in features) {
                context.deleteSharedPreferences(accountPreferenceName(feature, accountUuid))
            }
            context.deleteDatabase(storage.searchDatabaseName)
        }
    }

    private fun withIsolatedPrefFile(block: (context: Context, name: String, prefs: SharedPreferences) -> Unit) {
        val context = appContext()
        val name = "w8c-raw-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            block(context, name, prefs)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    private fun emptyHistorySearch(onBegin: (() -> Unit)? = null): SessionHistorySearch =
        object : SessionHistorySearch {
            override fun beginHistoryRead(
                storedId: String,
                offset: Int,
            ): TranscriptPreviewRead {
                onBegin?.invoke()
                return TranscriptPreviewReads.forOwner("w8c-test").begin(storedId, offset)
            }

            override fun forgetSession(
                scope: CoroutineScope,
                storedId: String,
            ) = Unit

            override suspend fun restoreKnownNotices(
                storedId: String,
                messages: List<SessionMessage>,
            ): List<SessionMessage> = messages

            override suspend fun recordHistory(
                storedId: String,
                messages: List<SessionMessage>,
                latestPageHasMore: Boolean,
                read: TranscriptPreviewRead,
            ) = Unit
        }

    private fun newCoordinator(
        prefs: SharedPreferences,
        storage: AccountStorageScope,
        context: Context,
        state: ChatState,
        scope: CoroutineScope,
        canDisplayProfile: (String?) -> Boolean = { false },
        prepareSavedRoom: (String) -> (() -> String)? = { null },
        awaiting: () -> Boolean = { false },
        chatAllowed: () -> Boolean = { true },
        onHistoryBegin: (() -> Unit)? = null,
    ): ColdStartRestoreCoordinator {
        val origin = "https://w8c.invalid/".toHttpUrl()
        val transport = OkHttpClient.Builder().addInterceptor { error("Synthetic test must not use network") }.build()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val creds =
            object : NativeCredentialStore {
                private val value =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read() = value

                override fun write(credentials: NativeCredentials?) = error("Synthetic test must not persist credentials")
            }
        val api = Api(origin, transport, HermesNativeAuth(origin, transport, creds))
        val loader =
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = scope,
                authGeneration = state.authGeneration,
                localSearch = emptyHistorySearch(onHistoryBegin),
                canDisplayProfile = canDisplayProfile,
                onUnauthorized = {},
            )
        val persistence =
            WorkspacePersistenceCoordinator(
                prefs = prefs,
                accountKey = storage.key,
                isLogged = { state.logged },
                isRestored = { state.restored },
                currentSession = { state.current },
                composerSession = { state.composer },
                sessionOrder = { state.order },
                sessions = { state.sessions },
                saveReadingPosition = {},
                returningCheckpoints = state.returnedDrafts::returningCheckpoints,
                commitReturnedDraftsIfWaiting = { writeIndex ->
                    if (state.returnedDrafts.waiting) state.returnedDrafts.commit(prefs, state.drafts, writeIndex) else null
                },
            )
        val observation =
            SessionObservationCoordinator(
                readStoredReceipt = { _, _, _, _ -> org.json.JSONObject() },
                onClearedStaleObserved = { _, _ -> },
                onTerminalObserved = { _, _, _ -> },
                onUnauthorized = {},
            )
        val savedRoomProvider = prepareSavedRoom
        val chatStateAdapter = ChatStateColdStartAdapter(state, prefs, warnReturnedDraft = {})
        return ColdStartRestoreCoordinator(
            prefs = prefs,
            accountKey = storage.key,
            scope = scope,
            persistence = persistence,
            historyLoader = loader,
            observationCoordinator = observation,
            sessionHost = chatStateAdapter,
            recovery = chatStateAdapter,
            access =
                object : ColdStartAccessAndRooms {
                    override fun prepareSavedRoom(draftKey: String): (() -> String)? = savedRoomProvider(draftKey)

                    override fun hasRoomForDraft(draftKey: String): Boolean = false

                    override fun isPhysicalSessionDenied(
                        profile: String?,
                        sessionId: String?,
                    ): Boolean = false

                    override fun isSessionDenied(session: SessionState): Boolean = false

                    override fun awaitingVerification(session: SessionState): Boolean = awaiting()

                    override fun crossesForkBoundary(session: SessionState): Boolean = false

                    override fun canDisplayProfile(profile: String?): Boolean = true

                    override fun canChat(profile: String?): Boolean = chatAllowed()

                    override fun nextRoute(): String? = "default"
                },
            effects =
                object : ColdStartSideEffects {
                    override fun hydrateReadingPosition(
                        session: SessionState,
                        touch: Boolean,
                    ) {}

                    override fun touchReadingPosition(session: SessionState) {}

                    override fun watchSubagents(session: SessionState) {}

                    override fun holdDesktopDelivery(session: SessionState) {}

                    override suspend fun startNativeRestoring(
                        session: SessionState,
                        text: String,
                        key: String,
                    ): Boolean = false
                },
        )
    }

    @Test
    fun chatPreferencesAndAccountStorageScopeQuarantineOnlyWrongTypedKeysAcrossAllTypes() {
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val chat = storage.chatPreferences(context)
            assertTrue(
                raw
                    .edit()
                    .putInt("bad_str", 42)
                    .putBoolean("bad_set", true)
                    .putFloat("bad_int", 1.5f)
                    .putStringSet("bad_long", setOf("x"))
                    .putString("bad_float", "not-a-float")
                    .putLong("bad_bool", 9L)
                    .putString("good_str", "sibling-value")
                    .putStringSet("good_set", setOf("a", "b"))
                    .putInt("good_int", 123)
                    .putLong("good_long", 456L)
                    .putFloat("good_float", 2.5f)
                    .putBoolean("good_bool", true)
                    .commit(),
            )

            assertEquals("fallback", chat.getString("bad_str", "fallback"))
            assertEquals(setOf("def"), chat.getStringSet("bad_set", mutableSetOf("def")))
            assertEquals(7, chat.getInt("bad_int", 7))
            assertEquals(8L, chat.getLong("bad_long", 8L))
            assertEquals(3.25f, chat.getFloat("bad_float", 3.25f), 0.0f)
            assertFalse(chat.getBoolean("bad_bool", false))

            for (badKey in listOf("bad_str", "bad_set", "bad_int", "bad_long", "bad_float", "bad_bool")) {
                assertFalse("Expected $badKey to be removed", raw.contains(badKey))
            }
            assertEquals("sibling-value", raw.getString("good_str", null))
            assertEquals(setOf("a", "b"), raw.getStringSet("good_set", null))
            assertEquals(123, raw.getInt("good_int", -1))
            assertEquals(456L, raw.getLong("good_long", -1L))
            assertEquals(2.5f, raw.getFloat("good_float", -1f), 0.0f)
            assertTrue(raw.getBoolean("good_bool", false))
            assertEquals(
                setOf("good_str", "good_set", "good_int", "good_long", "good_float", "good_bool"),
                raw.all.keys,
            )
        }

        // Verify non-ClassCastException failures are NOT swallowed.
        withIsolatedPrefFile { _, _, raw ->
            val throwing =
                object : SharedPreferences by raw {
                    override fun getString(
                        key: String?,
                        defValue: String?,
                    ): String? = throw IllegalStateException("non-type-failure")
                }
            val wrapped = ChatPreferences.of(throwing)
            val caught =
                runCatching { wrapped.getString("any", "fallback") }.exceptionOrNull()
            assertTrue(caught is IllegalStateException)
            assertEquals("non-type-failure", caught?.message)
        }
    }

    @Test
    fun savedSessionIndexQuarantinesWrongTypedKeySessionsWithoutLosingLegacyOrDrafts() {
        val writers: List<Pair<String, (SharedPreferences.Editor) -> Unit>> =
            listOf(
                "int" to { it.putInt(KEY_SESSIONS, 42) },
                "boolean" to { it.putBoolean(KEY_SESSIONS, true) },
                "float" to { it.putFloat(KEY_SESSIONS, 1.25f) },
                "stringSet" to { it.putStringSet(KEY_SESSIONS, setOf("bad")) },
            )
        val draftTableJson =
            encodeDraftTable(
                listOf(
                    PendingDraft(
                        text = "keep-pending-draft",
                        createKey = "ck-1",
                        updatedAt = 100L,
                        slot = "pending:ck-1",
                    ),
                ),
            ).toString()

        for ((label, seedCorrupt) in writers) {
            for (useWrapper in listOf(false, true)) {
                withIsolatedPrefFile { _, _, raw ->
                    val editor =
                        raw
                            .edit()
                            .putString("session_id", "legacy-sid-$label")
                            .putString("last_run_id", "legacy-run-$label")
                            .putString("mo_composer_draft:new", "keep-composer-draft-$label")
                            .putString(KEY_DRAFT, draftTableJson)
                    seedCorrupt(editor)
                    assertTrue(editor.commit())

                    val target = if (useWrapper) ChatPreferences.of(raw) else raw
                    val snap = readSavedSessionIndex(target, now = 500L)
                    assertTrue("$label wrapped=$useWrapper should mark corrupt", snap.hasCorruptRawV2)
                    assertTrue("$label wrapped=$useWrapper should preserve diskHasEntries", snap.diskHasEntries)
                    assertNull("$label wrapped=$useWrapper corruptRawV2 must stay null for non-string", snap.corruptRawV2)
                    assertEquals(SavedSessionSource.LEGACY, snap.source)
                    assertEquals("legacy-sid-$label", snap.entries.single().sid)
                    assertTrue(snap.entries.single().localArchive)
                    assertFalse("$label wrapped=$useWrapper should remove KEY_SESSIONS", raw.contains(KEY_SESSIONS))
                    assertEquals("legacy-sid-$label", raw.getString("session_id", null))
                    assertEquals("legacy-run-$label", raw.getString("last_run_id", null))
                    assertEquals("keep-composer-draft-$label", raw.getString("mo_composer_draft:new", null))
                    assertEquals(draftTableJson, raw.getString(KEY_DRAFT, null))

                    // Writing an empty list with hasCorruptRawV2 must never stamp an empty array.
                    val emptyWrite = raw.edit()
                    writeSavedSessionIndex(emptyWrite, emptyList(), snap)
                    assertTrue(emptyWrite.commit())
                    assertFalse(raw.contains(KEY_SESSIONS))
                }
            }
        }

        // Wrong-typed KEY_SESSIONS with NO legacy keys preserves sibling drafts and refuses empty-list write.
        withIsolatedPrefFile { _, _, raw ->
            assertTrue(
                raw
                    .edit()
                    .putInt(KEY_SESSIONS, 99)
                    .putString("mo_composer_draft:new", "solo-draft")
                    .commit(),
            )
            val snap = readSavedSessionIndex(raw, now = 600L)
            assertTrue(snap.entries.isEmpty())
            assertTrue(snap.hasCorruptRawV2)
            assertTrue(snap.diskHasEntries)
            assertFalse(raw.contains(KEY_SESSIONS))
            assertEquals("solo-draft", raw.getString("mo_composer_draft:new", null))

            val emptyWrite = raw.edit()
            writeSavedSessionIndex(emptyWrite, emptyList(), snap)
            assertTrue(emptyWrite.commit())
            assertFalse(raw.contains(KEY_SESSIONS))
            assertEquals("solo-draft", raw.getString("mo_composer_draft:new", null))
        }

        // Inspection must not erase a wrong-typed table. Only a confirmed new draft may replace it.
        withIsolatedPrefFile { _, _, raw ->
            val validSessions =
                JSONArray()
                    .put(encodeSavedSession(SavedSession(sid = "sid-ok", botProfile = "default", updatedAt = 10L)))
                    .toString()
            assertTrue(
                raw
                    .edit()
                    .putInt(KEY_DRAFT, 77)
                    .putString(KEY_SESSIONS, validSessions)
                    .putString("mo_composer_draft:new", "draft-ok")
                    .commit(),
            )
            val storage = ChatPreferences.of(raw)
            val fresh = PendingDraft("新稿", "fresh", slot = "fresh", native = true, botProfile = "default")
            assertTrue(readDraftTableWithout(raw, "").isEmpty())
            assertTrue(readDraftTableWithout(storage, "").isEmpty())
            assertEquals(77, raw.getInt(KEY_DRAFT, -1))
            storage.writing {
                val stale = storage.edit()
                assertFalse(stale.removeMatchingDrafts(storage, listOf(fresh)))
                assertTrue(stale.commit())
                assertEquals(77, raw.getInt(KEY_DRAFT, -1))

                val writer = storage.edit()
                assertEquals(fresh, writer.putDraftSlot(storage, fresh))
                assertEquals(77, raw.getInt(KEY_DRAFT, -1))
                assertTrue(writer.commit())
            }
            assertEquals(listOf(fresh), readDraftTableWithout(raw, ""))
            assertEquals(listOf(fresh), readDraftTableWithout(storage, ""))
            assertEquals(validSessions, raw.getString(KEY_SESSIONS, null))
            assertEquals("draft-ok", raw.getString("mo_composer_draft:new", null))
        }

        // Wrong-typed last_run_id fails safe to localArchive=true without deleting the key on read.
        withIsolatedPrefFile { _, _, raw ->
            assertTrue(
                raw
                    .edit()
                    .putString("session_id", "legacy-safe")
                    .putBoolean("last_run_id", true)
                    .putString("mo_composer_draft:new", "draft-safe")
                    .commit(),
            )
            val entry = LegacySessionData.readSingleSlot(raw, now = 700L)
            assertNotNull(entry)
            assertEquals("legacy-safe", entry?.sid)
            assertTrue(entry?.localArchive == true)
            assertTrue(raw.contains("last_run_id"))
            val secondEntry = LegacySessionData.readSingleSlot(raw, now = 701L)
            assertNotNull(secondEntry)
            assertEquals("legacy-safe", secondEntry?.sid)
            assertTrue(secondEntry?.localArchive == true)
            assertTrue(raw.contains("last_run_id"))
            assertEquals("legacy-safe", raw.getString("session_id", null))
            assertEquals("draft-safe", raw.getString("mo_composer_draft:new", null))
        }
    }

    @Test
    fun phoneStartupCacheAndPrebindSurviveWrongTypedPointersAndFailClosedOnOwnerOrPersonal() {
        val lock = FakePhoneLock(true)

        // Subcase A: wrong-typed editor/current/room pointers are quarantined without touching valid sessions/drafts.
        withIsolatedAccount { context, home, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val prefs = storage.chatPreferences(context)
            val dir = NativeProfileDirectory("default", listOf("default"), activeProfile = "default")
            BotProfileCache(context, storage.key).saveDirectory(dir, complete = true)
            val slot = newComposerSlot("default")
            val validSessions =
                JSONArray()
                    .put(
                        encodeSavedSession(
                            SavedSession(
                                sid = "sid-sibling",
                                botProfile = "default",
                                title = "Sibling",
                                updatedAt = 100L,
                                sourceChannel = "local",
                            ),
                        ),
                    ).toString()
            assertTrue(
                raw
                    .edit()
                    .putInt("mo_current_editor:${storage.key}", 123)
                    .putBoolean(KEY_CURRENT, true)
                    .putFloat("mo_current_room:${storage.key}", 2.5f)
                    .putString(KEY_SESSIONS, validSessions)
                    .putString("mo_composer_draft:$slot", "preserve-me")
                    .commit(),
            )

            val drafts = ComposerDraftStore(context, storage)
            val chatState = ChatState(drafts)
            assertFalse(
                prebindPhoneStartupDestination(
                    context = context,
                    storage = storage,
                    prefs = prefs,
                    preferences = BotProfilePreferences(prefs, storage.key),
                    drafts = drafts,
                    state = chatState,
                    liveDirectory = null,
                    phoneLock = lock,
                ),
            )
            // Because mo_current_room is present (wrong-typed Float), prebind fails closed early before reading editor/current.
            val startup = PhoneStartupCache(context, home, lock)
            assertTrue(startup.resolution is PhoneStartupResolution.Unavailable)
            assertFalse(raw.contains("mo_current_editor:${storage.key}"))
            assertFalse(raw.contains(KEY_CURRENT))
            assertFalse(raw.contains("mo_current_room:${storage.key}"))
            assertEquals(validSessions, raw.getString(KEY_SESSIONS, null))
            assertEquals("preserve-me", raw.getString("mo_composer_draft:$slot", null))
        }

        // Subcase B: wrong-typed preview owner key must fail closed even when previewEpoch == "".
        withIsolatedAccount { context, home, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val prefs = storage.chatPreferences(context)
            val dir = NativeProfileDirectory("default", listOf("default"), activeProfile = "default")
            BotProfileCache(context, storage.key).saveDirectory(dir, complete = true)
            val slot = newComposerSlot("default")
            val ownerKey = "mo_phone_preview_owner:$slot"
            assertTrue(raw.edit().putString("mo_composer_draft:$slot", "owner-check-draft").commit())

            val drafts = ComposerDraftStore(context, storage)
            assertTrue(
                prebindPhoneStartupDestination(
                    context = context,
                    storage = storage,
                    prefs = prefs,
                    preferences = BotProfilePreferences(prefs, storage.key),
                    drafts = drafts,
                    state = ChatState(drafts),
                    liveDirectory = null,
                    phoneLock = lock,
                ),
            )
            assertTrue(PhoneStartupCache(context, home, lock).resolution is PhoneStartupResolution.Ready)

            assertTrue(raw.edit().putStringSet(ownerKey, setOf("bad-owner")).commit())
            assertFalse(
                prebindPhoneStartupDestination(
                    context = context,
                    storage = storage,
                    prefs = prefs,
                    preferences = BotProfilePreferences(prefs, storage.key),
                    drafts = drafts,
                    state = ChatState(drafts),
                    liveDirectory = null,
                    phoneLock = lock,
                ),
            )
            assertTrue("Corrupted preview owner key must remain intact to stay fail-closed", raw.contains(ownerKey))
            // Without re-seeding, subsequent cold reads must remain fail-closed (UNAUTHORIZED).
            val startup = PhoneStartupCache(context, home, lock)
            assertEquals(
                PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED),
                startup.resolution,
            )
            assertTrue("Corrupted preview owner key must remain intact across reads", raw.contains(ownerKey))
            assertEquals("owner-check-draft", raw.getString("mo_composer_draft:$slot", null))
        }

        // Subcase C: wrong-typed personalAccess["pending"] must fail closed without removing the fence key.
        withIsolatedAccount { context, home, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val prefs = storage.chatPreferences(context)
            val dir = NativeProfileDirectory("default", listOf("default"), activeProfile = "default")
            BotProfileCache(context, storage.key).saveDirectory(dir, complete = true)
            val session =
                SavedSession(
                    sid = "sid-guarded",
                    botProfile = "default",
                    title = "Guarded",
                    updatedAt = 200L,
                    sourceChannel = "local",
                )
            val validSessions = JSONArray().put(encodeSavedSession(session)).toString()
            assertTrue(
                raw
                    .edit()
                    .putString(KEY_SESSIONS, validSessions)
                    .putString(KEY_CURRENT, session.localSlot)
                    .putString("mo_composer_draft:${session.localSlot}", "session-draft")
                    .commit(),
            )
            val drafts = ComposerDraftStore(context, storage)
            assertTrue(
                prebindPhoneStartupDestination(
                    context = context,
                    storage = storage,
                    prefs = prefs,
                    preferences = BotProfilePreferences(prefs, storage.key),
                    drafts = drafts,
                    state = ChatState(drafts),
                    liveDirectory = null,
                    phoneLock = lock,
                ),
            )
            assertTrue(PhoneStartupCache(context, home, lock).resolution is PhoneStartupResolution.Ready)

            val personal = context.accountPreferences("personalAccess", storage.key)
            assertTrue(personal.edit().putInt("pending", 99).commit())
            assertFalse(
                prebindPhoneStartupDestination(
                    context = context,
                    storage = storage,
                    prefs = prefs,
                    preferences = BotProfilePreferences(prefs, storage.key),
                    drafts = drafts,
                    state = ChatState(drafts),
                    liveDirectory = null,
                    phoneLock = lock,
                ),
            )
            assertEquals(
                PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED),
                PhoneStartupCache(context, home, lock).resolution,
            )
            assertTrue("Fence key must remain intact when corrupt", personal.contains("pending"))
            assertNull(
                "Wrapped ChatPreferences must also keep pending fence fail-closed without removing it",
                ChatPreferences.of(personal).peekRawStringSetOrFailClosed("pending"),
            )
            assertTrue("Wrapped read must not delete corrupt pending fence", personal.contains("pending"))
            assertEquals(validSessions, raw.getString(KEY_SESSIONS, null))
            assertEquals("session-draft", raw.getString("mo_composer_draft:${session.localSlot}", null))
        }

        // Subcase D: wrong-typed KEY_SESSIONS during PhoneStartupCache init preserves legacy and draft entries.
        withIsolatedAccount { context, home, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            assertTrue(
                raw
                    .edit()
                    .putInt(KEY_SESSIONS, 777)
                    .putString("session_id", "legacy-preview")
                    .putString("mo_composer_draft:new", "preview-draft")
                    .commit(),
            )
            val startup = PhoneStartupCache(context, home, lock)
            assertTrue(startup.resolution is PhoneStartupResolution.Unavailable)
            assertFalse(raw.contains(KEY_SESSIONS))
            assertEquals("legacy-preview", raw.getString("session_id", null))
            assertEquals("preview-draft", raw.getString("mo_composer_draft:new", null))
        }
    }

    @Test
    fun remote52PersonalFenceReopensTwiceWithoutReleasingOrErasingDrafts() {
        withIsolatedAccount(remote = true) { context, _, storage ->
            val prefs = storage.chatPreferences(context)
            val personal = context.accountPreferences("personalAccess", storage.key)
            // Literal v1.1.1-52 wire keys. Only the personal fence is damaged.
            val rows =
                """[{"sid":"one","botProfile":"default","historySid":"physical","confirmedSid":"confirmed",""" +
                    """"ck":"old","pt":"unknown","ws":{"maybeAccepted":true}},""" +
                    """{"sid":"physical","botProfile":"other"}]"""
            val slot = localSessionSlot("default", "one", false)
            assertTrue(
                prefs
                    .edit()
                    .putString("mo_sessions_v2", rows)
                    .putString("mo_composer_draft:$slot", "new draft")
                    .commit(),
            )
            assertTrue(personal.edit().putInt("pending", 99).commit())
            repeat(2) {
                val access =
                    PersonalSessionAccess(personal, { readSavedSessionIndex(prefs).entries }) {
                        personalSessionSources(
                            SessionOrganization(context.accountPreferences("shelves", storage.key)),
                            TaskTemplateStore(context.accountPreferences("templates", storage.key)),
                        )
                    }
                assertTrue(access.recovering)
                assertTrue(access.awaitingRecovery("default", "physical"))
                assertTrue(access.awaitingRecovery("other", "physical"))
                access.resolved(profileSessionKey("default", "one"))
                assertTrue(access.awaitingRecovery("default", "physical"))
                access.resolved(profileSessionKey("default", "physical"))
                assertTrue(access.awaitingRecovery("default", "physical"))
                assertTrue(access.awaitingRecovery("default", "confirmed"))
                access.verifiedPhysical(profileSessionKey("default", "physical"), emptyList())
                assertTrue(access.awaitingRecovery("default", "physical"))
                access.verifiedPhysical(profileSessionKey("default", "one"), emptyList())
                assertTrue(access.awaitingRecovery("default", "one"))
                access.verifiedPhysical(profileSessionKey("default", "confirmed"), emptyList())
                assertFalse(access.awaitingRecovery("default", "physical"))
                assertFalse(access.awaitingRecovery("default", "one"))
                assertTrue(access.awaitingRecovery("other", "physical"))
                assertEquals(99, personal.getInt("pending", -1))
                assertNull(readPendingPersonalAccessOrNull(ChatPreferences.of(personal)))
                assertEquals(rows, prefs.getString(KEY_SESSIONS, null))
                assertEquals("new draft", ComposerDraftStore(prefs).read(slot))
            }
        }
    }

    @Test
    fun remote52WrongTypedProfileOwnerDenialAndDirectoryKeepCachedDataSealed() {
        for (key in listOf("login", "denied", "directory")) {
            withIsolatedAccount(remote = true) { context, _, storage ->
                val roster = NativeProfileDirectory("default", listOf("default"))
                BotProfileCache(context, storage.key).saveDirectory(roster)
                val raw = context.getSharedPreferences(botProfilePrefName(storage.key), Context.MODE_PRIVATE)
                assertTrue(
                    raw
                        .edit()
                        .putInt(key, 99)
                        .putString("draft.default.Model", "keep")
                        .commit(),
                )
                val before = raw.all
                repeat(2) {
                    val cache = BotProfileCache(context, storage.key)
                    cache.restrictDirectory(setOf("default"))
                    assertFalse(cache.captureDirectoryAccess().invoke())
                    assertFalse(cache.hasModelPreferenceReceipt("default"))
                    val store =
                        BotProfileStore(
                            client = BotProfileClient { _, _, _ -> error("Unexpected profile RPC") },
                            loadDirectory = { error("Offline") },
                            cache = cache,
                        )
                    try {
                        assertFalse(store.directoryDenied)
                        assertFalse(store.directoryVerified)
                        assertTrue(store.awaitingDirectoryCheck)
                        assertTrue(store.directory?.profiles?.isEmpty() == true)
                        assertFalse(canDisplayBotProfile("default", store.directory, store.directoryVerified, store.directoryDenied))
                        val session = SessionState("restored").apply { botProfile = "default" }
                        val checkpoint = NativeCheckpoint(maybeAccepted = true)
                        session.observedNative = checkpoint
                        clearRevokedProfileHistory(listOf(session), store.awaitingDirectoryCheck) { false }
                        assertEquals(checkpoint, session.observedNative)
                        assertFalse(session.previewUnavailable)
                        assertNull(store.avatarGrant("default"))
                        assertFalse(store.canStartChat("default"))
                    } finally {
                        store.close()
                    }
                    if (key == "directory") {
                        assertEquals(before, raw.all - "preview.reset")
                        assertTrue(raw.getString("preview.reset", null)?.isNotBlank() == true)
                    } else {
                        assertEquals(before, raw.all)
                    }
                }
            }
        }
    }

    @Test
    fun restrictedRosterCannotExposeAnAvatarBeforeACompleteRefresh() {
        withIsolatedAccount(remote = true) { context, _, storage ->
            val roster = NativeProfileDirectory("default", listOf("default"))
            val cache = BotProfileCache(context, storage.key)
            cache.saveDirectory(roster)
            val staging = cache.avatarStagingFile()
            val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                cache.stageAvatar(staging, bitmap)
                cache.publishAvatar("default", staging)
                requireNotNull(cache.avatar("default")).recycle()
                val raw = context.getSharedPreferences(botProfilePrefName(storage.key), Context.MODE_PRIVATE)
                assertTrue(raw.edit().putInt("denied", 99).commit())
                repeat(2) {
                    val reopened = BotProfileCache(context, storage.key)
                    reopened.restrictDirectory(setOf("default"))
                    assertNull(reopened.avatar("default"))
                    assertEquals(99, raw.getInt("denied", -1))
                }
                cache.saveDirectory(roster)
                requireNotNull(cache.avatar("default")).recycle()
            } finally {
                bitmap.recycle()
                cache.discardAvatarStaging(staging)
                cache.clear()
            }
        }
    }

    @Test
    fun malformedPreviewMarkersNeverBecomeTheLegacyEmptyEpoch() {
        for (key in listOf("preview.reset", "preview.removed.default")) {
            withIsolatedAccount { context, home, storage ->
                val cache = BotProfileCache(context, storage.key)
                cache.saveDirectory(NativeProfileDirectory("default", listOf("default")))
                val raw = context.getSharedPreferences(botProfilePrefName(storage.key), Context.MODE_PRIVATE)
                assertEquals("", cache.phonePreviewEpoch("default"))
                assertTrue(raw.edit().putBoolean(key, true).commit())
                assertNull(cache.phonePreviewEpoch("default"))
                assertNull(PhoneStartupCache(context, home, FakePhoneLock()).destination)
                assertTrue(raw.getBoolean(key, false))
            }
        }
    }

    @Test
    fun composerDraftStorePreservesWrongTypedKeySessionsForSubsequentIndexReads() {
        val lock = FakePhoneLock(true)

        // Mirrors cold-start order: ComposerDraftStore(context, storage) runs before prebindPhoneStartupDestination.
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val prefs = storage.chatPreferences(context)
            val dir = NativeProfileDirectory("default", listOf("default"), activeProfile = "default")
            BotProfileCache(context, storage.key).saveDirectory(dir, complete = true)
            val slot = newComposerSlot("default")
            assertTrue(
                raw
                    .edit()
                    .putInt(KEY_SESSIONS, 888)
                    .putString("mo_composer_draft:$slot", "cold-start-draft")
                    .commit(),
            )

            val drafts = ComposerDraftStore(context, storage)
            assertTrue("ComposerDraftStore.init must not erase wrong-typed KEY_SESSIONS", raw.contains(KEY_SESSIONS))
            assertFalse(
                "prebind must still see diskHasEntries=true and refuse single-bot guess",
                prebindPhoneStartupDestination(
                    context = context,
                    storage = storage,
                    prefs = prefs,
                    preferences = BotProfilePreferences(prefs, storage.key),
                    drafts = drafts,
                    state = ChatState(drafts),
                    liveDirectory = null,
                    phoneLock = lock,
                ),
            )
            assertFalse(raw.contains(KEY_SESSIONS))
            assertEquals("cold-start-draft", raw.getString("mo_composer_draft:$slot", null))
        }

        // ComposerDraftStore.init followed directly by readSavedSessionIndex retains hasCorruptRawV2=true.
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val prefs = storage.chatPreferences(context)
            assertTrue(
                raw
                    .edit()
                    .putInt(KEY_SESSIONS, 999)
                    .putString("mo_composer_draft:new", "keep-after-draft-store")
                    .commit(),
            )
            ComposerDraftStore(context, storage)
            assertTrue("ComposerDraftStore.init must not erase wrong-typed KEY_SESSIONS", raw.contains(KEY_SESSIONS))
            val snap = readSavedSessionIndex(prefs, now = 900L)
            assertTrue(snap.hasCorruptRawV2)
            assertTrue(snap.diskHasEntries)
            assertNull(snap.corruptRawV2)
            assertFalse(raw.contains(KEY_SESSIONS))
            assertEquals("keep-after-draft-store", raw.getString("mo_composer_draft:new", null))
        }
    }

    @Test
    fun coldStartRestoreCoordinatorSurvivesWrongTypedPointersAndResetsRestoringOnThrow() {
        // Subcase A: raw SharedPreferences with wrong-typed pointer keys and valid sibling session + draft.
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val validSessions =
                JSONArray()
                    .put(
                        encodeSavedSession(
                            SavedSession(
                                sid = "sid-sibling",
                                botProfile = "default",
                                title = "Sibling",
                                updatedAt = 300L,
                                sourceChannel = "local",
                            ),
                        ),
                    ).toString()
            assertTrue(
                raw
                    .edit()
                    .putString(KEY_SESSIONS, validSessions)
                    .putBoolean(KEY_CURRENT, true)
                    .putFloat("mo_current_room:${storage.key}", 3.5f)
                    .putStringSet("mo_current_editor:${storage.key}", setOf("default"))
                    .putString("mo_composer_draft:new", "draft-sibling")
                    .commit(),
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val state = ChatState(ComposerDraftStore(raw)).apply { logged = true }
            try {
                val coordinator = newCoordinator(raw, storage, context, state, scope)
                val job = coordinator.restoreOnce()
                runBlocking { job?.join() }
                assertFalse("restoring must not remain stuck true", state.restoring)
                assertTrue(state.sessions.values.any { it.sessionId == "sid-sibling" })
                assertFalse(raw.contains(KEY_CURRENT))
                assertFalse(raw.contains("mo_current_room:${storage.key}"))
                assertEquals(newComposerSlot(null), raw.getString("mo_current_editor:${storage.key}", null))
                assertEquals(validSessions, raw.getString(KEY_SESSIONS, null))
                assertEquals("draft-sibling", raw.getString("mo_composer_draft:new", null))
            } finally {
                state.dispose()
                scope.cancel()
            }
        }

        // Subcase B: raw SharedPreferences with wrong-typed KEY_SESSIONS and valid legacy session + draft.
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            assertTrue(
                raw
                    .edit()
                    .putInt(KEY_SESSIONS, 555)
                    .putBoolean(KEY_CURRENT, false)
                    .putString("session_id", "legacy-ok")
                    .putString("mo_composer_draft:new", "legacy-draft")
                    .commit(),
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val state = ChatState(ComposerDraftStore(raw)).apply { logged = true }
            try {
                val coordinator = newCoordinator(raw, storage, context, state, scope)
                val job = coordinator.restoreOnce()
                runBlocking { job?.join() }
                assertFalse("restoring must not remain stuck true", state.restoring)
                assertTrue(state.sessions.values.any { it.sessionId == "legacy-ok" })
                assertTrue(raw.getString(KEY_SESSIONS, null)?.contains("legacy-ok") == true)
                assertFalse(raw.contains(KEY_CURRENT))
                assertEquals("legacy-draft", raw.getString("mo_composer_draft:new", null))
            } finally {
                state.dispose()
                scope.cancel()
            }
        }

        // Subcase C: synchronous throw inside restoreOnce resets restoring via try/finally.
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            assertTrue(
                raw
                    .edit()
                    .putString("mo_current_room:${storage.key}", "room-throw")
                    .putString("mo_composer_draft:new", "keep-after-sync-throw")
                    .commit(),
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val state = ChatState(ComposerDraftStore(raw)).apply { logged = true }
            try {
                var shouldThrow = true
                val coordinator =
                    newCoordinator(
                        raw,
                        storage,
                        context,
                        state,
                        scope,
                        prepareSavedRoom = {
                            if (shouldThrow) throw IllegalStateException("sync-room-boom")
                            null
                        },
                    )
                val caught = runCatching { coordinator.restoreOnce() }.exceptionOrNull()
                assertTrue(caught is IllegalStateException)
                assertFalse("restoring must reset on synchronous throw", state.restoring)
                shouldThrow = false
                runBlocking { coordinator.restoreOnce()?.join() }
                assertFalse(state.restoring)
                assertTrue(state.restored)
                assertEquals("keep-after-sync-throw", raw.getString("mo_composer_draft:new", null))
            } finally {
                state.dispose()
                scope.cancel()
            }
        }

        // Subcase D: asynchronous throw inside history load resets restoring via inner finally.
        withIsolatedAccount { context, _, storage ->
            val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
            val validSessions =
                JSONArray()
                    .put(
                        encodeSavedSession(
                            SavedSession(
                                sid = "sid-async-throw",
                                botProfile = "default",
                                title = "AsyncThrow",
                                updatedAt = 400L,
                                sourceChannel = "local",
                            ),
                        ),
                    ).toString()
            assertTrue(
                raw
                    .edit()
                    .putString(KEY_SESSIONS, validSessions)
                    .putString(KEY_CURRENT, localSessionSlot("default", "sid-async-throw", false))
                    .commit(),
            )
            val asyncError = AtomicReference<Throwable?>(null)
            val handler = CoroutineExceptionHandler { _, throwable -> asyncError.set(throwable) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + handler)
            val state = ChatState(ComposerDraftStore(raw)).apply { logged = true }
            try {
                val coordinator =
                    newCoordinator(
                        raw,
                        storage,
                        context,
                        state,
                        scope,
                        canDisplayProfile = { true },
                        onHistoryBegin = { throw IllegalStateException("async-history-boom") },
                    )
                val job = coordinator.restoreOnce()
                assertNotNull(job)
                runBlocking { job?.join() }
                assertTrue(asyncError.get() is IllegalStateException)
                assertFalse("restoring must reset on asynchronous throw", state.restoring)
                assertFalse("restored must remain false after crash", state.restored)
            } finally {
                state.dispose()
                scope.cancel()
            }
        }
    }

    @Test
    fun inactiveOrQuarantinedEditorGetsNoDraftNotice() {
        withIsolatedAccount { context, _, storage ->
            val prefs = storage.chatPreferences(context)
            val draft = PendingDraft("原稿", "old", slot = "old", native = true, botProfile = "alpha")
            val row = SavedSession("chat", botProfile = "alpha", createKey = "old", pendingText = "修订")
            val edit = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
            writeSavedSessionIndex(edit, listOf(row, row.copy(sid = "other")), readSavedSessionIndex(prefs))
            assertTrue(edit.commit())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val state = ChatState(ComposerDraftStore(context, storage)).apply { logged = true }
            try {
                val coordinator = newCoordinator(prefs, storage, context, state, scope)
                val session = state.trackSession("chat", "alpha")
                session.lastCreateKey = "old"
                session.pendingText = "编辑中"
                coordinator.restorePending(session)
                assertFalse(session.feedback.hasIssue(SessionIssue.DraftStore))
                session.pendingText = "修订"
                session.forkQuarantined = true
                coordinator.restorePending(session)
                assertFalse(session.feedback.hasIssue(SessionIssue.DraftStore))
                session.forkQuarantined = false
                coordinator.restorePending(session)
                assertTrue(session.feedback.hasIssue(SessionIssue.DraftStore))
                assertTrue(session.queue.entries.isEmpty())
                assertEquals(listOf(draft), readDraftTableWithout(prefs, ""))
            } finally {
                state.dispose()
                scope.cancel()
            }
        }
    }

    @Test
    fun blockedEditorsAreNotRetriedOnEveryProfileRefresh() {
        withIsolatedAccount { context, _, storage ->
            runBlocking {
                val prefs = storage.chatPreferences(context)
                val edits =
                    listOf(
                        SavedSession("fork", botProfile = "alpha", forkQuarantined = true),
                        SavedSession("archive", botProfile = "alpha", archived = true),
                        SavedSession("desktop", botProfile = "alpha", desktopUnconfirmed = true),
                    )
                val rows = edits.map { it.copy(pendingText = "旧改动") } + edits.map { it.copy(createKey = "new", pendingText = "新内容") }
                val writer = prefs.edit()
                writeSavedSessionIndex(writer, rows, readSavedSessionIndex(prefs))
                assertTrue(writer.commit())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val state = ChatState(ComposerDraftStore(context, storage)).apply { logged = true }
                try {
                    val restore = newCoordinator(prefs, storage, context, state, scope, awaiting = { true })
                    restore.restoreOnce()?.join()
                    val blocked = state.sessions.values.filter { it.sessionId != null }
                    assertEquals(edits.size, blocked.size)
                    assertEquals(edits.size, readSavedSessionIndex(prefs).retainedEdits.size)
                    assertTrue(blocked.none { restore.hasDeferredDraft(it) || it.queue.entries.isNotEmpty() })
                } finally {
                    state.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun aMovedEditFollowsOnlyItsChatAfterVerification() = checkDisplacedEdit(moved = true)

    @Test
    fun aDisplacedEditAndItsOriginalStayWithTheSameChatAcrossRestart() = checkDisplacedEdit(moved = false)

    private fun checkDisplacedEdit(moved: Boolean) {
        withIsolatedAccount { context, _, storage ->
            runBlocking {
                val prefs = storage.chatPreferences(context)
                val draft = PendingDraft("原稿", "old", slot = "old", native = true, botProfile = "alpha")
                val older = SavedSession("chat", botProfile = "alpha", createKey = "old", pendingText = "修订")
                val newer =
                    older.copy(
                        updatedAt = 2L,
                        createKey = "new",
                        pendingText = "新消息",
                        nativePending = NativeCheckpoint(admissionId = "receipt"),
                    )
                val edit = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
                val legacy = older.copy(createKey = null, pendingText = "旧编辑")
                if (moved) {
                    val retained = older.copy(unmovedDraftSlot = "pending:old")
                    val before = readSavedSessionIndex(prefs).copy(unplacedEdits = listOf(retained))
                    writeSavedSessionIndex(edit, listOf(newer, legacy), before)
                } else {
                    writeSavedSessionIndex(edit, listOf(older, newer, legacy), readSavedSessionIndex(prefs))
                }
                assertTrue(edit.commit())
                // Each recovered group goes to the front. A moved edit is matched after the local edits.
                val expected = if (moved) listOf("原稿", "修订", "旧编辑") else listOf("旧编辑", "原稿", "修订")
                var firstIds = emptyList<String>()
                repeat(2) { attempt ->
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                    val state = ChatState(ComposerDraftStore(context, storage)).apply { logged = true }
                    try {
                        var waiting = attempt == 0
                        var chatAllowed = true
                        val coordinator =
                            newCoordinator(prefs, storage, context, state, scope, awaiting = { waiting }, chatAllowed = { chatAllowed })
                        coordinator.restoreOnce()?.join()
                        val editor = state.sessions.values.single { it.sessionId == "chat" }
                        if (waiting) {
                            assertTrue(editor.queue.entries.isEmpty())
                            assertTrue(coordinator.hasDeferredDraft(editor))
                            assertEquals(2, readSavedSessionIndex(prefs).retainedEdits.size)
                            waiting = false
                            editor.previewUnavailable = true
                            assertFalse(coordinator.hasDeferredDraft(editor))
                            chatAllowed = false
                            editor.previewUnavailable = false
                            assertFalse(coordinator.hasDeferredDraft(editor))
                            assertTrue(editor.queue.entries.isEmpty())
                            chatAllowed = true
                            assertTrue(coordinator.hasDeferredDraft(editor))
                            coordinator.restorePending(editor)
                            assertFalse(coordinator.hasDeferredDraft(editor))
                        }
                        assertEquals("receipt", editor.nativePending?.admissionId)
                        assertEquals("新消息", editor.pendingText)
                        assertEquals(expected, editor.queue.entries.map { it.text })
                        val ids = editor.queue.entries.map { it.id }
                        assertEquals(expected.size, ids.distinct().size)
                        if (attempt == 0) firstIds = ids else assertEquals(firstIds, ids)
                        assertTrue(editor.queue.paused && editor.queue.entries.all { it.draftOnly && it.separateDraft })
                        assertTrue(readSavedSessionIndex(prefs).retainedEdits.isEmpty())
                        assertTrue(readDraftTableWithout(prefs, "").isEmpty())
                        assertTrue(
                            state.composer.queue.entries
                                .isEmpty(),
                        )
                    } finally {
                        state.dispose()
                        scope.cancel()
                    }
                }
            }
        }
    }

    @Test
    fun admittedReceiptWithNoBodyLeavesTheOnlyDraftOnDiskAndNotifiesTheVisibleEditor() {
        withIsolatedAccount { context, _, storage ->
            runBlocking {
                val prefs = storage.chatPreferences(context)
                val draft = PendingDraft("原稿", "old", slot = "old", native = true, botProfile = "alpha")
                val older =
                    SavedSession(
                        "chat",
                        updatedAt = 1L,
                        botProfile = "alpha",
                        createKey = "old",
                        nativePending = NativeCheckpoint(admissionId = "first"),
                    )
                val newer =
                    older.copy(
                        updatedAt = 2L,
                        createKey = "new",
                        pendingText = "新消息",
                        nativePending = NativeCheckpoint(admissionId = "second"),
                    )
                val edit = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
                writeSavedSessionIndex(edit, listOf(older, newer), readSavedSessionIndex(prefs))
                assertTrue(edit.commit())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val state = ChatState(ComposerDraftStore(context, storage)).apply { logged = true }
                try {
                    newCoordinator(prefs, storage, context, state, scope).restoreOnce()?.join()
                    val entries = state.sessions.values.filter { it.sessionId == "chat" }
                    val editor = entries.single { it.receiptEditorKey == null }
                    assertTrue(editor.feedback.hasIssue(SessionIssue.DraftStore))
                    assertEquals("新消息", editor.pendingText)
                    assertTrue(entries.all { it.live == null && it.queue.entries.isEmpty() })
                    assertEquals(setOf("first", "second"), entries.map { it.nativePending?.admissionId }.toSet())
                    assertEquals(listOf(draft), readDraftTableWithout(prefs, ""))
                } finally {
                    state.dispose()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun coldStartRecoversTheOnlyFullCopyIntoTheOriginalPausedQueueExactlyOnce() {
        withIsolatedAccount { context, _, storage ->
            runBlocking {
                val prefs = storage.chatPreferences(context)
                val key = "request"
                val photo = ComposerAttachment("original", "original.png", "image/png", 80)
                val draft = PendingDraft("保留原图", key, slot = key, native = true, botProfile = "alpha", attachments = listOf(photo))
                val row = SavedSession("chat", botProfile = "alpha", createKey = key)
                val slot = localSessionSlot("alpha", "chat", false)
                val revision = QueuedPrompt(key, "另一份修订", uncertain = true)
                val queue = ComposerQueue(entries = listOf(revision), paused = true)
                assertTrue(ComposerDraftStore(context, storage).save(slot, queue, "另一条草稿", emptyList()))
                val edit = prefs.edit().putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
                writeSavedSessionIndex(edit, listOf(row), readSavedSessionIndex(prefs))
                assertTrue(edit.commit())
                repeat(2) {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                    val state = ChatState(ComposerDraftStore(context, storage)).apply { logged = true }
                    try {
                        newCoordinator(prefs, storage, context, state, scope).restoreOnce()?.join()
                        val session = state.sessions.values.single { it.sessionId == "chat" }
                        assertEquals("alpha", session.botProfile)
                        assertEquals("另一条草稿", session.input)
                        assertTrue(session.queue.paused)
                        assertEquals(2, session.queue.entries.size)
                        assertEquals(revision, session.queue.entries.last())
                        val recovered = session.queue.entries.first()
                        assertTrue(recovered.id != key)
                        assertTrue(recovered.draftOnly && recovered.separateDraft)
                        assertEquals(draft.text, recovered.text)
                        assertEquals(draft.attachments, recovered.attachments)
                        assertNull(session.live)
                        assertNull(session.nativePending)
                        assertTrue(readDraftTableWithout(prefs, "").isEmpty())
                        assertEquals(session.queue, ComposerDraftStore(context, storage).readQueue(slot))
                    } finally {
                        state.dispose()
                        scope.cancel()
                    }
                }
            }
        }
    }

    @Test
    fun wrongTypedLastRunIdStaysLocalArchiveAcrossTwoReadsAndRestart() {
        val lock = FakePhoneLock(true)

        // Subcase A: ChatPreferences wrapper + Boolean last_run_id: stays LEGACY localArchive across
        // 2 consecutive reads, ComposerDraftStore, PhoneStartupCache, and simulated pre-persist restart;
        // then ColdStartRestoreCoordinator atomically persists V2 localArchive=true and clears legacy keys.
        withIsolatedAccount { context, home, storage ->
            runBlocking {
                val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
                val prefs = storage.chatPreferences(context)
                val dir = NativeProfileDirectory("default", listOf("default"), activeProfile = "default")
                BotProfileCache(context, storage.key).saveDirectory(dir, complete = true)
                val archiveSlot = localSessionSlot(null, "legacy-1372", true)
                val writableSlot = localSessionSlot(null, "legacy-1372", false)
                assertTrue(
                    raw
                        .edit()
                        .putString("session_id", "legacy-1372")
                        .putBoolean("last_run_id", true)
                        .putString("mo_composer_draft:$archiveSlot", "keep-archive-draft")
                        .putString("mo_composer_draft:new", "keep-new-draft")
                        .commit(),
                )

                // Two consecutive reads without re-seeding must both keep last_run_id and report localArchive=true.
                val read1 = readSavedSessionIndex(prefs, now = 100L)
                assertEquals(SavedSessionSource.LEGACY, read1.source)
                assertEquals("legacy-1372", read1.entries.single().sid)
                assertTrue("Read 1 must keep localArchive=true", read1.entries.single().localArchive)
                assertTrue("Read 1 must not delete wrong-typed last_run_id", raw.contains("last_run_id"))

                val read2 = readSavedSessionIndex(prefs, now = 101L)
                assertEquals(SavedSessionSource.LEGACY, read2.source)
                assertEquals("legacy-1372", read2.entries.single().sid)
                assertTrue("Read 2 must stay localArchive=true", read2.entries.single().localArchive)
                assertTrue("Read 2 must not delete wrong-typed last_run_id", raw.contains("last_run_id"))

                // Open via ComposerDraftStore + PhoneStartupCache before restoreOnce() persists.
                ComposerDraftStore(context, storage)
                assertTrue("ComposerDraftStore must not delete wrong-typed last_run_id", raw.contains("last_run_id"))
                assertEquals("keep-archive-draft", raw.getString("mo_composer_draft:$archiveSlot", null))
                assertEquals("keep-new-draft", raw.getString("mo_composer_draft:new", null))
                assertNull(raw.getString("mo_composer_draft:$writableSlot", null))

                val startup = PhoneStartupCache(context, home, lock)
                assertTrue(startup.resolution is PhoneStartupResolution.Unavailable || startup.resolution is PhoneStartupResolution.Ready)
                assertTrue("PhoneStartupCache must not delete wrong-typed last_run_id", raw.contains("last_run_id"))
                assertTrue(readSavedSessionIndex(prefs, now = 102L).entries.single().localArchive)

                // Simulate pre-persist restart with zero re-seeding: must still retain last_run_id & localArchive=true.
                val drafts2 = ComposerDraftStore(context, storage)
                val startup2 = PhoneStartupCache(context, home, lock)
                assertTrue(startup2.resolution is PhoneStartupResolution.Unavailable || startup2.resolution is PhoneStartupResolution.Ready)
                assertTrue("Pre-persist restart must preserve last_run_id", raw.contains("last_run_id"))
                val prePersistRead = readSavedSessionIndex(prefs, now = 103L)
                assertEquals(SavedSessionSource.LEGACY, prePersistRead.source)
                assertTrue(prePersistRead.entries.single().localArchive)
                assertEquals("keep-archive-draft", raw.getString("mo_composer_draft:$archiveSlot", null))
                assertEquals("keep-new-draft", raw.getString("mo_composer_draft:new", null))

                // ColdStartRestoreCoordinator.restoreOnce() unconditionally calls persistence.persist(),
                // atomically writing V2 localArchive=true and clearing session_id + last_run_id.
                val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val state1 = ChatState(drafts2).apply { logged = true }
                try {
                    val coordinator1 = newCoordinator(prefs, storage, context, state1, scope1, canDisplayProfile = { true })
                    coordinator1.restoreOnce()?.join()
                    assertFalse(state1.restoring)
                    val session1 = state1.sessions.values.single { it.sessionId == "legacy-1372" }
                    assertTrue("First cold-start restore must keep placeholderSid=true", session1.placeholderSid)
                    assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), session1.writePolicy)
                    assertEquals(archiveSlot, session1.composerSlot)

                    val afterRestore = readSavedSessionIndex(prefs, now = 104L)
                    assertEquals(SavedSessionSource.V2, afterRestore.source)
                    assertTrue("Persisted V2 row must retain localArchive=true", afterRestore.entries.single().localArchive)
                    assertFalse("Atomic V2 migration must remove last_run_id", raw.contains("last_run_id"))
                    assertFalse("Atomic V2 migration must remove session_id", raw.contains("session_id"))
                    assertEquals("keep-archive-draft", raw.getString("mo_composer_draft:$archiveSlot", null))
                    assertEquals("keep-new-draft", raw.getString("mo_composer_draft:new", null))
                } finally {
                    state1.dispose()
                    scope1.cancel()
                }

                // Simulate post-persist restart: V2 row must stay read-only localArchive with draft intact.
                val drafts3 = ComposerDraftStore(context, storage)
                val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val state2 = ChatState(drafts3).apply { logged = true }
                try {
                    val coordinator2 = newCoordinator(prefs, storage, context, state2, scope2, canDisplayProfile = { true })
                    coordinator2.restoreOnce()?.join()
                    val session2 = state2.sessions.values.single { it.sessionId == "legacy-1372" }
                    assertTrue("Post-persist restart must remain localArchive", session2.placeholderSid)
                    assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), session2.writePolicy)
                    assertEquals(archiveSlot, session2.composerSlot)
                    assertEquals("keep-archive-draft", raw.getString("mo_composer_draft:$archiveSlot", null))
                    assertEquals("keep-new-draft", raw.getString("mo_composer_draft:new", null))
                } finally {
                    state2.dispose()
                    scope2.cancel()
                }
            }
        }

        // Subcase B: raw SharedPreferences + Int last_run_id + unsplit draft never flips to writable.
        withIsolatedAccount { context, _, storage ->
            runBlocking {
                val raw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
                val writableSlot = localSessionSlot(null, "legacy-raw", false)
                val archiveSlot = localSessionSlot(null, "legacy-raw", true)
                assertTrue(
                    raw
                        .edit()
                        .putString("session_id", "legacy-raw")
                        .putInt("last_run_id", 42)
                        .putString("mo_composer_draft:$writableSlot", "unsplit-raw-draft")
                        .commit(),
                )

                val read1 = readSavedSessionIndex(raw, now = 200L)
                val read2 = readSavedSessionIndex(raw, now = 201L)
                assertEquals(SavedSessionSource.LEGACY, read1.source)
                assertEquals(SavedSessionSource.LEGACY, read2.source)
                assertTrue(read1.entries.single().localArchive)
                assertTrue(read2.entries.single().localArchive)
                assertTrue("Raw SharedPreferences must not delete wrong-typed last_run_id", raw.contains("last_run_id"))

                val drafts = ComposerDraftStore(raw)
                assertTrue("ComposerDraftStore(raw) must keep wrong-typed last_run_id", raw.contains("last_run_id"))
                assertTrue(readSavedSessionIndex(raw, now = 202L).entries.single().localArchive)
                assertEquals("unsplit-raw-draft", raw.getString("mo_composer_draft:$archiveSlot", null))
                assertNull(raw.getString("mo_composer_draft:$writableSlot", null))

                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val state = ChatState(drafts).apply { logged = true }
                try {
                    val coordinator = newCoordinator(raw, storage, context, state, scope, canDisplayProfile = { true })
                    coordinator.restoreOnce()?.join()
                    val session = state.sessions.values.single { it.sessionId == "legacy-raw" }
                    assertTrue(session.placeholderSid)
                    assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), session.writePolicy)
                    assertEquals(archiveSlot, session.composerSlot)
                    assertEquals("unsplit-raw-draft", drafts.read(archiveSlot))
                    val afterRestore = readSavedSessionIndex(raw, now = 203L)
                    assertEquals(SavedSessionSource.V2, afterRestore.source)
                    assertTrue(afterRestore.entries.single().localArchive)
                    assertFalse("Atomic V2 migration must remove last_run_id", raw.contains("last_run_id"))
                    assertFalse("Atomic V2 migration must remove session_id", raw.contains("session_id"))
                } finally {
                    state.dispose()
                    scope.cancel()
                }

                // Post-persist restart on raw SharedPreferences must remain read-only localArchive with draft intact.
                val drafts2 = ComposerDraftStore(raw)
                val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val state2 = ChatState(drafts2).apply { logged = true }
                try {
                    val coordinator2 = newCoordinator(raw, storage, context, state2, scope2, canDisplayProfile = { true })
                    coordinator2.restoreOnce()?.join()
                    val session2 = state2.sessions.values.single { it.sessionId == "legacy-raw" }
                    assertTrue(session2.placeholderSid)
                    assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), session2.writePolicy)
                    assertEquals(archiveSlot, session2.composerSlot)
                    assertEquals("unsplit-raw-draft", drafts2.read(archiveSlot))
                } finally {
                    state2.dispose()
                    scope2.cancel()
                }
            }
        }
    }

    @Test
    fun offlineDoubleColdStartRecoversWrongTypedActiveSpecAndHealsOnlyBadKey() {
        withIsolatedAccount(remote = true) { context, _, storage ->
            withIsolatedPrefFile { _, _, themeRaw ->
                runBlocking {
                    val chatRaw = context.getSharedPreferences(storage.chatFile, Context.MODE_PRIVATE)
                    val chatPrefs = storage.chatPreferences(context)
                    val rows =
                        """[{"sid":"one","botProfile":"default","historySid":"physical","confirmedSid":"confirmed",""" +
                            """"ck":"old","pt":"unknown","ws":{"maybeAccepted":true}},""" +
                            """{"sid":"physical","botProfile":"other"}]"""
                    val slot = localSessionSlot("default", "one", false)
                    assertTrue(
                        chatRaw
                            .edit()
                            .putString("mo_sessions_v2", rows)
                            .putString("mo_composer_draft:$slot", "offline-draft")
                            .commit(),
                    )

                    val favoriteSha = "b".repeat(64)
                    val installedSha = "c".repeat(64)
                    val validFavorite =
                        HermesThemePackSpec(
                            name = "保留收藏",
                            themePack = HermesThemePack.Paper,
                            themeMode = HermesThemeMode.Dark,
                            wallpaperKind = HermesWallpaperKind.Photo,
                            wallpaperSha256 = favoriteSha,
                        )
                    val validInstalled =
                        InstalledThemeEntry(
                            spec =
                                HermesThemePackSpec(
                                    name = "保留已装",
                                    themePack = HermesThemePack.Forest,
                                    wallpaperKind = HermesWallpaperKind.Photo,
                                    wallpaperSha256 = installedSha,
                                ).forInstallation(ThemeApplyScope.FullPack),
                            scope = ThemeApplyScope.FullPack,
                            origin = ThemeOrigin(ThemeOriginKind.LocalPack),
                        )
                    val favoriteJson = validFavorite.toManifestJson(local = true).toString()
                    val installedJson = JSONArray().put(validInstalled.toLocalJson()).toString()
                    assertTrue(
                        themeRaw
                            .edit()
                            .putInt("active_spec", 42)
                            .putString("favorite_spec", favoriteJson)
                            .putString("installed_specs", installedJson)
                            .putString("legacy_theme_v1", "untouched")
                            .commit(),
                    )
                    val seededThemeSnapshot = themeRaw.all.toMap()
                    val themeChangedKeys = mutableListOf<String?>()
                    val themeListener =
                        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                            themeChangedKeys += key
                        }
                    themeRaw.registerOnSharedPreferenceChangeListener(themeListener)

                    suspend fun runOfflineColdStart() {
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                        val state = ChatState(ComposerDraftStore(context, storage)).apply { logged = true }
                        try {
                            val coordinator =
                                newCoordinator(
                                    chatPrefs,
                                    storage,
                                    context,
                                    state,
                                    scope,
                                    canDisplayProfile = { false },
                                    awaiting = { true },
                                )
                            coordinator.restoreOnce()?.join()
                            assertFalse("restoring must not remain stuck true", state.restoring)
                            assertTrue("offline restore should complete without sends", state.restored)
                            val restoredOne = state.sessions.values.single { it.sessionId == "one" }
                            assertTrue(restoredOne.nativePending?.maybeAccepted == true)
                            assertTrue(state.sessions.values.all { it.live == null && it.observedNative == null })
                            assertEquals("offline-draft", ComposerDraftStore(context, storage).read(slot))
                        } finally {
                            state.dispose()
                            scope.cancel()
                        }
                    }

                    try {
                        // Offline cold-start #1: zero crash, default fallback, valid siblings intact, fail-closed prune, zero writes.
                        val theme1 = HermesThemePreferences(themeRaw) { true }
                        val lib1 = ThemeLibrary(theme1)
                        runOfflineColdStart()
                        assertEquals(HermesThemePackSpec(), theme1.config)
                        assertEquals(validFavorite, theme1.favorite)
                        assertEquals(listOf(validInstalled), lib1.installedEntries.value)
                        assertTrue(theme1.hasCorruptStoredManifest())
                        assertFalse(lib1.hasCorruptInstalledManifest())
                        assertNull(safeWallpaperPruneKeepSet(theme1, lib1))
                        assertTrue(themeChangedKeys.isEmpty())
                        assertEquals(seededThemeSnapshot, themeRaw.all)
                        assertEquals(42, themeRaw.getInt("active_spec", -1))
                        assertEquals(favoriteJson, themeRaw.getString("favorite_spec", null))
                        assertEquals(installedJson, themeRaw.getString("installed_specs", null))
                        assertEquals("untouched", themeRaw.getString("legacy_theme_v1", null))

                        // Offline cold-start #2A unmodified: stays healthy with zero writes.
                        val theme2a = HermesThemePreferences(themeRaw) { true }
                        val lib2a = ThemeLibrary(theme2a)
                        runOfflineColdStart()
                        assertEquals(HermesThemePackSpec(), theme2a.config)
                        assertEquals(validFavorite, theme2a.favorite)
                        assertEquals(listOf(validInstalled), lib2a.installedEntries.value)
                        assertTrue(theme2a.hasCorruptStoredManifest())
                        assertFalse(lib2a.hasCorruptInstalledManifest())
                        assertNull(safeWallpaperPruneKeepSet(theme2a, lib2a))
                        assertTrue(themeChangedKeys.isEmpty())
                        assertEquals(seededThemeSnapshot, themeRaw.all)

                        // Explicit offline useAppearance(...) save heals ONLY active_spec while preserving siblings verbatim.
                        val healedTheme =
                            HermesThemePackSpec(
                                themePack = HermesThemePack.Forest,
                                themeMode = HermesThemeMode.Dark,
                                darkBase = HermesDarkBase.WarmBlack,
                            )
                        assertTrue(theme2a.useAppearance(healedTheme))
                        assertEquals(healedTheme, theme2a.config)
                        assertEquals(listOf<String?>("active_spec"), themeChangedKeys)
                        assertEquals(favoriteJson, themeRaw.getString("favorite_spec", null))
                        assertEquals(installedJson, themeRaw.getString("installed_specs", null))
                        assertEquals("untouched", themeRaw.getString("legacy_theme_v1", null))

                        // Offline cold-start #2B: saved theme persists, hasCorruptStoredManifest == false, zero extra writes.
                        val theme2b = HermesThemePreferences(themeRaw) { true }
                        val lib2b = ThemeLibrary(theme2b)
                        runOfflineColdStart()
                        assertEquals(healedTheme, theme2b.config)
                        assertEquals(validFavorite, theme2b.favorite)
                        assertEquals(listOf(validInstalled), lib2b.installedEntries.value)
                        assertFalse(theme2b.hasCorruptStoredManifest())
                        assertFalse(lib2b.hasCorruptInstalledManifest())
                        assertEquals(setOf(favoriteSha, installedSha), safeWallpaperPruneKeepSet(theme2b, lib2b))
                        assertEquals(listOf<String?>("active_spec"), themeChangedKeys)
                        assertEquals(favoriteJson, themeRaw.getString("favorite_spec", null))
                        assertEquals(installedJson, themeRaw.getString("installed_specs", null))
                        assertEquals("untouched", themeRaw.getString("legacy_theme_v1", null))
                    } finally {
                        themeRaw.unregisterOnSharedPreferenceChangeListener(themeListener)
                    }
                }
            }
        }
    }
}
