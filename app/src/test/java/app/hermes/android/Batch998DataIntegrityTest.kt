package app.hermes.android

import android.content.SharedPreferences
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Batch998DataIntegrityTest {
    @Test
    fun savedSessionIndexPreservesUnparsedV2RowsCorruptRawAndUnmigratedLegacyKeys() {
        val prefs = SectionGhFakeSharedPreferences()
        val validRow =
            encodeSavedSession(
                SavedSession(sid = "sid-valid", updatedAt = 100L, title = "正常会话"),
            )
        // Corrupt entry missing required fields / wrong type so decodeSavedSession returns null
        val unparsedRow = JSONObject().put("bad_future", "keep-me")
        prefs
            .edit()
            .putString(KEY_SESSIONS, JSONArray().put(validRow).put(unparsedRow).toString())
            .putString("session_id", "legacy-sid-1")
            .putString("last_run_id", "legacy-run-1")
            .commit()

        val snap = readSavedSessionIndex(prefs, now = 200L)
        assertEquals(SavedSessionSource.V2, snap.source)
        assertNull(snap.migratedLegacySessionId)
        assertEquals(1, snap.preservedUnparsedV2Rows.size)

        val editor = prefs.edit()
        writeSavedSessionIndex(editor, snap.entries, snap)
        assertTrue(editor.commit())

        val persisted = JSONArray(requireNotNull(prefs.getString(KEY_SESSIONS, null)))
        assertEquals(2, persisted.length())
        assertEquals("keep-me", persisted.getJSONObject(1).getString("bad_future"))
        assertEquals("legacy-sid-1", prefs.getString("session_id", null))
        assertEquals("legacy-run-1", prefs.getString("last_run_id", null))

        // claimEntries must not strip session_id/last_run_id when source != LEGACY.
        val claimed = LegacySessionData.claimEntries(prefs, prefs.all)
        assertEquals("legacy-sid-1", claimed["session_id"])
        assertEquals("legacy-run-1", claimed["last_run_id"])

        // Corrupt non-array KEY_SESSIONS with empty sessions must remain untouched on disk.
        val corruptPrefs = SectionGhFakeSharedPreferences()
        corruptPrefs
            .edit()
            .putString(KEY_SESSIONS, "{not-an-array")
            .putString("session_id", "")
            .commit()
        val corruptSnap = readSavedSessionIndex(corruptPrefs, now = 300L)
        assertTrue(corruptSnap.hasCorruptRawV2)
        val corruptEditor = corruptPrefs.edit()
        writeSavedSessionIndex(corruptEditor, emptyList(), corruptSnap)
        assertTrue(corruptEditor.commit())
        assertEquals("{not-an-array", corruptPrefs.getString(KEY_SESSIONS, null))

        // Legacy migration clears single-slot keys only when migrated sid is present and preserves unparsed V2 rows.
        val legacyPrefs = SectionGhFakeSharedPreferences()
        legacyPrefs
            .edit()
            .putString(KEY_SESSIONS, JSONArray().put(unparsedRow).toString())
            .putString("session_id", "legacy-migrated")
            .putString("last_run_id", "run-42")
            .commit()
        val legacySnap = readSavedSessionIndex(legacyPrefs, now = 400L)
        assertEquals(SavedSessionSource.LEGACY, legacySnap.source)
        assertEquals("legacy-migrated", legacySnap.migratedLegacySessionId)
        val legEditor = legacyPrefs.edit()
        writeSavedSessionIndex(legEditor, legacySnap.entries, legacySnap)
        assertTrue(legEditor.commit())
        assertNull(legacyPrefs.getString("session_id", null))
        assertNull(legacyPrefs.getString("last_run_id", null))
        val migratedArr = JSONArray(requireNotNull(legacyPrefs.getString(KEY_SESSIONS, null)))
        assertEquals(2, migratedArr.length())
        assertEquals("keep-me", migratedArr.getJSONObject(1).getString("bad_future"))
    }

    @Test
    fun safeWallpaperPruneKeepSetReturnsNullOnAnyCorruptManifest() {
        val validSha = "a".repeat(64)
        val validSpec =
            HermesThemePackSpec(
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = validSha,
            )
        val validJson = validSpec.toManifestJson(local = true).toString()

        // Corrupt active manifest blocks pruning.
        val badActiveStorage = SectionGhFakeSharedPreferences()
        badActiveStorage.edit().putString("active_spec", "{bad-json").commit()
        val badActivePrefs = HermesThemePreferences(badActiveStorage) { true }
        val cleanLib = ThemeLibrary(badActivePrefs)
        assertNull(safeWallpaperPruneKeepSet(badActivePrefs, cleanLib))

        // Partial corrupt installed manifest blocks pruning.
        val badLibStorage = SectionGhFakeSharedPreferences()
        val installedArr =
            JSONArray()
                .put(validSpec.toManifestJson(local = true))
                .put(JSONObject().put("broken", 1))
        badLibStorage
            .edit()
            .putString("active_spec", validJson)
            .putString("installed_specs", installedArr.toString())
            .commit()
        val okPrefs = HermesThemePreferences(badLibStorage) { true }
        val badLib = ThemeLibrary(okPrefs)
        assertNull(safeWallpaperPruneKeepSet(okPrefs, badLib))

        // Clean manifests return full keep union.
        val goodStorage = SectionGhFakeSharedPreferences()
        goodStorage.edit().putString("active_spec", validJson).commit()
        val goodPrefs = HermesThemePreferences(goodStorage) { true }
        val goodLib = ThemeLibrary(goodPrefs)
        val keep = safeWallpaperPruneKeepSet(goodPrefs, goodLib, extraKeep = setOf("extra-sha"))
        assertEquals(setOf(validSha, "extra-sha"), keep)
    }

    @Test
    fun quickReplyRejectsOverLimitWithoutTruncatingOrConsumingNonce() =
        runBlocking {
            withTimeout(5_000L) {
                val prefs = SectionGhFakeSharedPreferences()
                val nonceStore = QuickReplyNonceStore(prefs = prefs)
                val nonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
                val target =
                    QuickReplyTarget(
                        accountKeyHash = "acct-A",
                        origin = "https://srv.example.com/",
                        profile = "rose",
                        sessionId = "sess-1",
                        nonce = nonce,
                        notificationTag = "tag-1",
                        notificationId = 1,
                    )
                var sendCount = 0
                val sender = QuickReplySender { _, _, _ -> sendCount++ }
                val overLimit = "x".repeat(MAX_QUICK_REPLY_CHARS + 1)

                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = overLimit,
                        nonceStore = nonceStore,
                        activeScopeProvider = {
                            QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                        },
                        sender = sender,
                    )
                assertTrue(outcome is QuickReplyOutcome.Rejected)
                assertEquals(0, sendCount)
                // Nonce remains unconsumed so a valid reply can still be sent.
                val ok =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "ok",
                        nonceStore = nonceStore,
                        activeScopeProvider = {
                            QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                        },
                        sender = sender,
                    )
                assertTrue(ok is QuickReplyOutcome.Sent)
                assertEquals(1, sendCount)
            }
        }

    @Test
    fun retainedCameraCaptureIdsAndLocalStorageSearchEntriesStayDistinct() {
        val records =
            JSONArray().put(
                JSONObject()
                    .put("requestId", "req-1")
                    .put("captureUri", "content://app.hermes.android.composer/camera/abc.jpg")
                    .put("targetSlot", "slot-1")
                    .put("stagedAttachment", JSONObject().put("id", "blob-cam-1")),
            )
        assertEquals(
            setOf("blob-cam-1"),
            retainedPendingCameraCaptureAttachmentIds(mapOf(KEY_PENDING_CAMERA_CAPTURES to records.toString())),
        )
        assertTrue(
            retainedPendingCameraCaptureAttachmentIds(mapOf(KEY_PENDING_CAMERA_CAPTURES to "{broken")).isEmpty(),
        )

        val ctx = TestXmlResources.multiLocaleContext(HermesLocale.ZH_CN)
        val legacyHits = filterLocalSettingsEntries("清理旧记录", ctx, HermesLocale.ZH_CN)
        assertEquals(STORAGE_LEGACY_PAGE, legacyHits.first().localPage)
        assertEquals("storage-legacy", STORAGE_LEGACY_PAGE)
        val usageHits = filterLocalSettingsEntries("存储空间占用", ctx, HermesLocale.ZH_CN)
        assertEquals(STORAGE_USAGE_PAGE, usageHits.first().localPage)
        assertEquals("storage-usage", STORAGE_USAGE_PAGE)
        assertFalse(legacyHits.first().localPage == "storage")
        assertFalse(usageHits.first().localPage == "storage")
    }

    @Test
    fun transcodedPhotoNoticeReflectsWhetherOriginalSourceRemains() {
        assertEquals(ProcessedPhotoOriginalState.UNKNOWN, classifyProcessedPhotoOriginal(null))
        assertEquals(ProcessedPhotoOriginalState.UNKNOWN, classifyProcessedPhotoOriginal("   "))
        assertEquals(
            ProcessedPhotoOriginalState.UNKNOWN,
            classifyProcessedPhotoOriginal("file:///data/user/0/app.hermes.android/cache/shot.jpg"),
        )
        assertEquals(
            ProcessedPhotoOriginalState.IN_APP_DELETED,
            classifyProcessedPhotoOriginal("content://app.hermes.android.composer/camera/shot.jpg"),
        )
        val pickerUri = "content://media/picker/0/com.android.providers.media.photopicker/media/42"
        assertEquals(ProcessedPhotoOriginalState.EXTERNAL_SOURCE, classifyProcessedPhotoOriginal(pickerUri))

        val processedUnknown =
            ComposerAttachment(
                id = "unk-1",
                name = "拍摄或标注.jpg",
                mime = "image/jpeg",
                size = 1024L,
                sourceUri = null,
                processedCopy = true,
            )
        val processedDeletedTemp =
            processedUnknown.copy(
                id = "tmp-1",
                sourceUri = "content://app.hermes.android.composer/camera/shot.jpg",
            )
        val processedPicker =
            ComposerAttachment(
                id = "pick-1",
                name = "photo.jpg",
                mime = "image/jpeg",
                size = 1024L,
                sourceUri = pickerUri,
                processedCopy = true,
            )
        val unprocessedUnknown = processedUnknown.copy(id = "unk-2", processedCopy = false)

        // Gallery markup also stores sourceUri == null, so unknown survival uses neutral copy.
        assertEquals(PROCESSED_PHOTO_UNKNOWN_ORIGINAL_NOTICE, processedPhotoNoticeFor(processedUnknown))
        assertEquals(PROCESSED_PHOTO_NO_ORIGINAL_NOTICE, processedPhotoNoticeFor(processedDeletedTemp))
        assertEquals(PROCESSED_PHOTO_NOTICE, processedPhotoNoticeFor(processedPicker))
        assertEquals(PROCESSED_PHOTO_NOTICE, processedPhotoNoticeFor(listOf(processedPicker, unprocessedUnknown)))
        assertEquals(PROCESSED_PHOTO_UNKNOWN_ORIGINAL_NOTICE, processedPhotoNoticeFor(listOf(processedPicker, processedUnknown)))
        assertEquals(PROCESSED_PHOTO_NO_ORIGINAL_NOTICE, processedPhotoNoticeFor(listOf(processedDeletedTemp)))
        assertEquals(PROCESSED_PHOTO_MIXED_ORIGINAL_NOTICE, processedPhotoNoticeFor(listOf(processedPicker, processedDeletedTemp)))
    }

    private class FailCommitSharedPreferences(
        private val delegate: SectionGhFakeSharedPreferences = SectionGhFakeSharedPreferences(),
        var failCommit: Boolean = false,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor {
            val inner = delegate.edit()
            return object : SharedPreferences.Editor by inner {
                override fun commit(): Boolean {
                    if (failCommit) return false
                    return inner.commit()
                }
            }
        }
    }

    @Test
    fun pendingCameraCaptureChecksPersistenceLaunchedRecoveryAndAccountIsolation() {
        val raw = FailCommitSharedPreferences()
        val prefs = ChatPreferences.of(raw)
        val uriA = "content://app.hermes.android.composer/camera/aaa.jpg"
        val uriEmpty = "content://app.hermes.android.composer/camera/empty.jpg"
        val sessionA =
            SessionState("sess-a").apply {
                botProfile = "rose"
                sessionId = "hist-a"
            }
        val sessionB =
            SessionState("sess-b").apply {
                botProfile = "rose"
                sessionId = "hist-b"
            }
        val capA =
            PendingCameraCapture(
                requestId = "req-a",
                captureUri = uriA,
                targetSlot = sessionA.composerSlot,
                botProfile = sessionA.botProfile,
                sessionId = sessionA.historySessionId,
                hostedRoomKey = sessionA.hostedRoomKey,
                status = PendingCaptureStatus.LAUNCHED,
                accountKey = "acct-A",
            )

        // 1. recordLaunch returning false aborts cleanly and leaves no persisted record.
        assertEquals(CameraLaunchOutcome.LAUNCH, decideCameraLaunch(hasPrefs = false, recordLaunchSaved = false))
        assertEquals(CameraLaunchOutcome.ABORT_PERSIST_FAILED, decideCameraLaunch(hasPrefs = true, recordLaunchSaved = false))
        raw.failCommit = true
        assertFalse(PendingCameraCaptureStore.recordLaunch(prefs, capA))
        assertTrue(PendingCameraCaptureStore.allPending(prefs).isEmpty())

        // 2. Successful recordLaunch persists accountKey across JSON round-trip.
        raw.failCommit = false
        assertTrue(PendingCameraCaptureStore.recordLaunch(prefs, capA))
        assertEquals("acct-A", PendingCameraCaptureStore.allPending(prefs).single().accountKey)

        // 3. markCaptured returning false does not pretend photo is retained.
        raw.failCommit = true
        assertNull(PendingCameraCaptureStore.markCaptured(prefs, "req-a", expectedAccountKey = "acct-A"))
        assertEquals(PendingCaptureStatus.LAUNCHED, PendingCameraCaptureStore.allPending(prefs).single().status)
        assertEquals(
            CameraResultAction.FAIL_MARK_CAPTURED,
            decideCameraResult(
                saved = true,
                hasOutputUri = true,
                hasPrefsAndRequestId = true,
                originAccountKey = "acct-A",
                currentAccountKey = "acct-A",
                markCapturedSucceeded = false,
                ownerMatches = true,
            ),
        )

        // 4. RESULT_CANCELED is never treated as captured.
        assertEquals(
            CameraResultAction.DISCARD_CANCELLED,
            decideCameraResult(
                saved = false,
                hasOutputUri = true,
                hasPrefsAndRequestId = true,
                originAccountKey = "acct-A",
                currentAccountKey = "acct-A",
                markCapturedSucceeded = true,
                ownerMatches = true,
            ),
        )

        // 5. LAUNCHED recovery surfaces real non-empty file for matching account+draft, never empty/missing file.
        raw.failCommit = false
        assertTrue(
            PendingCameraCaptureStore
                .pendingForDraft(prefs, sessionA, expectedAccountKey = "acct-A", hasNonEmptyCapture = { false })
                .isEmpty(),
        )
        assertEquals(
            listOf("req-a"),
            PendingCameraCaptureStore
                .pendingForDraft(prefs, sessionA, expectedAccountKey = "acct-A", hasNonEmptyCapture = { it == uriA })
                .map { it.requestId },
        )
        val capEmpty = capA.copy(requestId = "req-empty", captureUri = uriEmpty)
        assertTrue(PendingCameraCaptureStore.recordLaunch(prefs, capEmpty))
        assertEquals(
            listOf("req-a"),
            PendingCameraCaptureStore
                .pendingForDraft(prefs, sessionA, expectedAccountKey = "acct-A", hasNonEmptyCapture = { it == uriA })
                .map { it.requestId },
        )

        // 6. Cross-account isolation and request ID verification; single removal prevents duplicate return.
        assertEquals(
            CameraResultAction.REJECT_ACCOUNT_MISMATCH,
            decideCameraResult(
                saved = true,
                hasOutputUri = true,
                hasPrefsAndRequestId = true,
                originAccountKey = "acct-A",
                currentAccountKey = "acct-B",
                markCapturedSucceeded = true,
                ownerMatches = true,
            ),
        )
        assertTrue(
            PendingCameraCaptureStore
                .pendingForDraft(prefs, sessionA, expectedAccountKey = "acct-B", hasNonEmptyCapture = { true })
                .isEmpty(),
        )
        assertTrue(
            PendingCameraCaptureStore
                .pendingForDraft(prefs, sessionB, expectedAccountKey = "acct-A", hasNonEmptyCapture = { true })
                .isEmpty(),
        )
        raw.failCommit = false
        assertNull(PendingCameraCaptureStore.markCaptured(prefs, "req-a", expectedAccountKey = "acct-B"))
        assertNull(PendingCameraCaptureStore.removeRecord(prefs, "req-a", expectedAccountKey = "acct-B"))
        assertNull(PendingCameraCaptureStore.markCaptured(prefs, "req-a", expectedAccountKey = null))
        assertNull(PendingCameraCaptureStore.removeRecord(prefs, "req-a", expectedAccountKey = null))
        assertEquals(
            CameraResultAction.REJECT_ACCOUNT_MISMATCH,
            decideCameraResult(
                saved = true,
                hasOutputUri = true,
                hasPrefsAndRequestId = true,
                originAccountKey = null,
                currentAccountKey = "acct-B",
                markCapturedSucceeded = true,
                ownerMatches = true,
            ),
        )
        assertFalse(verifyCaptureHandoffTarget(capA, "req-a", expectedAccountKey = null, expectedRequestId = "req-a"))
        assertFalse(verifyCaptureHandoffTarget(capA, "req-a", expectedAccountKey = "acct-B", expectedRequestId = "req-a"))
        assertFalse(verifyCaptureHandoffTarget(capA, "req-a", expectedAccountKey = "acct-A", expectedRequestId = "req-other"))
        assertTrue(verifyCaptureHandoffTarget(capA, "req-a", expectedAccountKey = "acct-A", expectedRequestId = "req-a"))

        // Check real non-empty vs 0-byte vs missing capture file check.
        val tempDir =
            kotlin.io.path
                .createTempDirectory("hermes-cap-test")
                .toFile()
        try {
            val missing = File(tempDir, "missing.jpg")
            val zero = File(tempDir, "zero.jpg").apply { createNewFile() }
            val nonEmpty = File(tempDir, "photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertFalse(isNonEmptyExistingFile(missing))
            assertFalse(isNonEmptyExistingFile(zero))
            assertTrue(isNonEmptyExistingFile(nonEmpty))
        } finally {
            tempDir.deleteRecursively()
        }

        val marked = PendingCameraCaptureStore.markCaptured(prefs, "req-a", expectedAccountKey = "acct-A")
        assertEquals(PendingCaptureStatus.CAPTURED_PENDING, requireNotNull(marked).status)
        assertEquals("req-a", PendingCameraCaptureStore.removeRecord(prefs, "req-a", expectedAccountKey = "acct-A")?.requestId)
        assertNull(PendingCameraCaptureStore.removeRecord(prefs, "req-a", expectedAccountKey = "acct-A"))
        assertEquals(0, sessionA.queue.entries.size)
    }

    @Test
    fun mergePendingCameraCapturesPrefersStagedAndNewerWithoutConflict() {
        val oldArr =
            JSONArray()
                .put(
                    JSONObject()
                        .put("requestId", "req-only-old")
                        .put("captureUri", "content://cam/old.jpg")
                        .put("targetSlot", "slot-1")
                        .put("createdAtMs", 10L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-staged-old")
                        .put("captureUri", "content://cam/staged.jpg")
                        .put("targetSlot", "slot-1")
                        .put("stagedAttachment", JSONObject().put("id", "blob-1"))
                        .put("createdAtMs", 5L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-newer-old")
                        .put("captureUri", "content://cam/new.jpg")
                        .put("targetSlot", "slot-1")
                        .put("createdAtMs", 50L),
                )
        val currentArr =
            JSONArray()
                .put(
                    JSONObject()
                        .put("requestId", "req-only-cur")
                        .put("captureUri", "content://cam/cur.jpg")
                        .put("targetSlot", "slot-2")
                        .put("createdAtMs", 20L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-staged-old")
                        .put("captureUri", "content://cam/staged.jpg")
                        .put("targetSlot", "slot-1")
                        .put("createdAtMs", 100L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-newer-old")
                        .put("captureUri", "content://cam/new-older.jpg")
                        .put("targetSlot", "slot-1")
                        .put("createdAtMs", 10L),
                )
        val mergedJson =
            mergeAccountPreference("chat", KEY_PENDING_CAMERA_CAPTURES, oldArr.toString(), currentArr.toString()) as String
        val merged = JSONArray(mergedJson)
        val byId = (0 until merged.length()).associate { i -> merged.getJSONObject(i).let { it.getString("requestId") to it } }
        assertEquals(setOf("req-only-cur", "req-only-old", "req-staged-old", "req-newer-old"), byId.keys)
        assertTrue(byId.getValue("req-staged-old").has("stagedAttachment"))
        assertEquals(50L, byId.getValue("req-newer-old").getLong("createdAtMs"))
    }

    @Test
    fun writeSavedSessionIndexQuarantinesCorruptRawV2BeforeOverwriteAndMergeAllowsBackupKey() {
        val prefs = SectionGhFakeSharedPreferences()
        prefs
            .edit()
            .putString(KEY_SESSIONS, "{corrupt-v2-raw")
            .commit()
        val corruptSnap = readSavedSessionIndex(prefs, now = 100L)
        assertTrue(corruptSnap.hasCorruptRawV2)
        assertEquals("{corrupt-v2-raw", corruptSnap.corruptRawV2)

        val editor = prefs.edit()
        writeSavedSessionIndex(editor, listOf(SavedSession(sid = "sid-new", updatedAt = 200L, title = "新会话")), corruptSnap, now = 12345L)
        assertTrue(editor.commit())
        assertEquals("{corrupt-v2-raw", prefs.getString("${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}12345", null))
        assertEquals("sid-new", readSavedSessionIndex(prefs).entries.single().sid)
        assertEquals(
            "cur-raw",
            mergeAccountPreference("chat", "${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}123", "cur-raw", "cur-raw"),
        )
        assertThrows(LocalDataMigrationException::class.java) {
            mergeAccountPreference("chat", "${KEY_SESSIONS_CORRUPT_BACKUP_PREFIX}123", "old-raw", "cur-raw")
        }
    }

    @Test
    fun mergePendingCameraCapturesBreaksEqualTimestampTieByStatusPrecedence() {
        val oldArr =
            JSONArray()
                .put(
                    JSONObject()
                        .put("requestId", "req-old-captured")
                        .put("captureUri", "content://cam/old-captured.jpg")
                        .put("targetSlot", "slot-1")
                        .put("status", PendingCaptureStatus.CAPTURED_PENDING.name)
                        .put("createdAtMs", 100L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-old-failed")
                        .put("captureUri", "content://cam/old-failed.jpg")
                        .put("targetSlot", "slot-1")
                        .put("status", PendingCaptureStatus.FAILED_RETRYABLE.name)
                        .put("createdAtMs", 100L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-cur-captured")
                        .put("captureUri", "content://cam/old-launched.jpg")
                        .put("targetSlot", "slot-1")
                        .put("status", PendingCaptureStatus.LAUNCHED.name)
                        .put("createdAtMs", 100L),
                )
        val currentArr =
            JSONArray()
                .put(
                    JSONObject()
                        .put("requestId", "req-old-captured")
                        .put("captureUri", "content://cam/cur-launched.jpg")
                        .put("targetSlot", "slot-1")
                        .put("status", PendingCaptureStatus.LAUNCHED.name)
                        .put("createdAtMs", 100L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-old-failed")
                        .put("captureUri", "content://cam/cur-launched-2.jpg")
                        .put("targetSlot", "slot-1")
                        .put("status", PendingCaptureStatus.LAUNCHED.name)
                        .put("createdAtMs", 100L),
                ).put(
                    JSONObject()
                        .put("requestId", "req-cur-captured")
                        .put("captureUri", "content://cam/cur-captured.jpg")
                        .put("targetSlot", "slot-1")
                        .put("status", PendingCaptureStatus.CAPTURED_PENDING.name)
                        .put("createdAtMs", 100L),
                )
        val merged =
            JSONArray(
                mergeAccountPreference("chat", KEY_PENDING_CAMERA_CAPTURES, oldArr.toString(), currentArr.toString()) as String,
            )
        val byId = (0 until merged.length()).associate { i -> merged.getJSONObject(i).let { it.getString("requestId") to it } }
        assertEquals(PendingCaptureStatus.CAPTURED_PENDING.name, byId.getValue("req-old-captured").getString("status"))
        assertEquals(PendingCaptureStatus.FAILED_RETRYABLE.name, byId.getValue("req-old-failed").getString("status"))
        assertEquals(PendingCaptureStatus.CAPTURED_PENDING.name, byId.getValue("req-cur-captured").getString("status"))
    }

    @Test
    fun migratePendingCameraCapturesRewritesMatchingAccountKeyPreservesUnknownFieldsAndRejectsCorruptJson() {
        val staged =
            JSONObject()
                .put("id", "blob-1")
                .put("name", "photo.jpg")
                .put("mime", "image/jpeg")
                .put("size", 12)
        val rows =
            JSONArray()
                .put(
                    JSONObject()
                        .put("requestId", "req-1")
                        .put("captureUri", "content://cam/1.jpg")
                        .put("targetSlot", "slot-1")
                        .put("accountKey", "acct-old")
                        .put("stagedAttachment", staged)
                        .put("futureField", "keep-me"),
                ).put(
                    JSONObject()
                        .put("requestId", "req-2")
                        .put("captureUri", "content://cam/2.jpg")
                        .put("targetSlot", "slot-2")
                        .put("accountKey", "acct-other")
                        .put("futureCount", 7),
                )
        val migrated = JSONArray(migratePendingCameraCapturesValue(rows.toString(), "acct-old", "acct-new"))
        assertEquals(2, migrated.length())
        assertEquals("acct-new", migrated.getJSONObject(0).getString("accountKey"))
        assertEquals("keep-me", migrated.getJSONObject(0).getString("futureField"))
        assertEquals("blob-1", migrated.getJSONObject(0).getJSONObject("stagedAttachment").getString("id"))
        assertEquals("acct-other", migrated.getJSONObject(1).getString("accountKey"))
        assertEquals(7, migrated.getJSONObject(1).getInt("futureCount"))

        for (invalid in listOf<Any?>(
            null,
            42,
            "{broken",
            """[123]""",
            """[{}]""",
            """[{"requestId":"r1","captureUri":"content://cam/1.jpg","targetSlot":"s1","accountKey":99}]""",
            """[{"requestId":"r1","captureUri":"content://cam/1.jpg","targetSlot":"s1","stagedAttachment":{"id":"bad"}}]""",
        )) {
            assertTrue(
                "Expected LocalDataMigrationException for $invalid",
                runCatching { migratePendingCameraCapturesValue(invalid, "acct-old", "acct-new") }.exceptionOrNull()
                    is LocalDataMigrationException,
            )
        }
    }
}
