package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftTableEditTest {
    private val prefs = ChatPreferences.of(ChatReadingPositionStoreTest.InMemoryReadingPrefs())

    private fun table() = JSONObject(requireNotNull(prefs.getString(KEY_DRAFT, null)))

    private fun put(draft: PendingDraft): PendingDraft =
        prefs.writing {
            val editor = prefs.edit()
            val saved = requireNotNull(editor.putDraftSlot(prefs, draft))
            assertTrue(editor.commit())
            saved
        }

    private fun remove(vararg drafts: PendingDraft) =
        prefs.writing {
            val editor = prefs.edit()
            editor.removeMatchingDrafts(prefs, drafts.toList())
            assertTrue(editor.commit())
        }

    @Test
    fun appendAndRemoveKeepUnknownFieldsAndUndecodableSiblings() {
        val original =
            JSONObject(
                """{"v":3,"future":{"x":7},"slots":{"corrupt":false,"empty":{},"deleted":null,"other":{
                    "text":"keep","ck":"shared","futureRow":["ok"],"attachments":[{"id":"private-file","size":"bad"}]}}}""",
            )
        prefs.edit().putString(KEY_DRAFT, original.toString()).commit()
        val added = put(PendingDraft("new", "shared", slot = "new-slot"))
        val remaining = readDraftTableWithout(prefs, "").single { it.slot == "other" }
        assertEquals(listOf(damagedComposerAttachment), remaining.attachments)
        remove(added)
        assertEquals(original.toString(), table().toString())
        val old = put(PendingDraft("old", "id", slot = "replace"))
        val replacement = put(old.copy(botProfile = "rose", fromQueue = true))
        remove(old, replacement.copy(attachments = listOf(damagedComposerAttachment)))
        assertTrue(replacement in readDraftTableWithout(prefs, ""))
        remove(replacement)
        assertEquals(original.toString(), table().toString())
    }

    @Test
    fun staleConfirmationCannotClearAnEditOrAStagedReplacement() {
        val old = put(PendingDraft("same", "A", 1L, "A", botProfile = "rose"))
        val another = PendingDraft("second", "B", slot = "B")
        prefs.writing {
            val editor = prefs.edit()
            val changed = old.copy(phonePrompt = "snapshot", phonePromptFingerprint = "new", phonePromptFirst = true)
            assertEquals(changed, editor.putDraftSlot(prefs, changed))
            assertEquals(another, editor.putDraftSlot(prefs, another))
            editor.removeMatchingDrafts(prefs, listOf(old, another))
            assertEquals(old, readDraftTableWithout(prefs, "").single())
            assertTrue(editor.commit())
            assertEquals(changed, readDraftTableWithout(prefs, "").single())
            remove(changed)
            assertFalse(prefs.contains(KEY_DRAFT))
        }
    }

    @Test
    fun legacyRootMovesIntactAndUsesTheExistingSlotReplacementRule() {
        val legacy = encodeDraft(PendingDraft("first", "shared")).put("future", "keep")
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        val second = put(PendingDraft("second", "shared", slot = "separate"))
        assertEquals(legacy.toString(), table().getJSONObject("slots").getJSONObject("shared").toString())
        val replacement = put(PendingDraft("third", "shared"))
        assertEquals("shared", replacement.slot)
        assertEquals(setOf(second, replacement), readDraftTableWithout(prefs, "").toSet())
        remove(second, replacement)
        assertFalse(prefs.contains(KEY_DRAFT))
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        remove(PendingDraft("first", "shared", slot = "shared"))
        assertEquals(legacy.toString(), prefs.getString(KEY_DRAFT, null))
        remove(PendingDraft("first", "shared"))
        assertFalse(prefs.contains(KEY_DRAFT))
    }

    @Test
    fun legacyConfirmationCannotRemoveAKeyedRowInAnEmptyPhysicalSlot() {
        val legacy = encodeDraft(PendingDraft("same", "id"))
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        val snapshot = readDraftTableWithout(prefs, "").single()
        assertEquals("", snapshot.slot)
        val slots = JSONObject().put("", legacy.put("unknown", true))
        val raw = JSONObject().put("v", 2).put("slots", slots).toString()
        prefs.edit().putString(KEY_DRAFT, raw).commit()
        val other = put(PendingDraft("other", "id", slot = "active"))
        remove(snapshot, other)
        assertEquals(raw, prefs.getString(KEY_DRAFT, null))
    }

    @Test
    fun migrateLegacyEditByTextAndPreserveRootExtensionsAfterLastRemoval() {
        val legacy = JSONObject("""{"text":"未发送","future":"keep"}""")
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        val added = put(PendingDraft("later", "id"))
        val slot = "text:${"未发送".hashCode()}"
        assertEquals(legacy.toString(), table().getJSONObject("slots").getJSONObject(slot).toString())
        val old = readDraftTableWithout(prefs, "").single { it.slot == slot }
        prefs.edit().putString(KEY_DRAFT, table().put("feature", true).toString()).commit()
        remove(old, added)
        assertTrue(table().getBoolean("feature"))
        assertEquals(0, table().getJSONObject("slots").length())
    }

    @Test
    fun malformedRootDoesNotBlockNewContentOrDestroyItOnEmptyInput() {
        val damaged = """{"v":2,"slots":"""
        prefs.edit().putString(KEY_DRAFT, damaged).commit()
        remove(PendingDraft("unrelated", slot = "A"))
        assertEquals(damaged, prefs.getString(KEY_DRAFT, null))
        val draft = put(PendingDraft("null", botProfile = " rose ", phonePromptFirst = true))
        assertEquals(PendingDraft("null", slot = "text:${"null".hashCode()}", botProfile = "rose"), draft)
        assertEquals(draft, readDraftTableWithout(prefs, "").single())
        val editor = prefs.edit()
        assertNull(editor.putDraftSlot(prefs, PendingDraft("", slot = draft.slot)))
        assertTrue(editor.commit())
        assertEquals(draft, readDraftTableWithout(prefs, "").single())
    }

    @Test
    fun damagedSlotContainerKeepsReadableMetadataOrLegacyContent() {
        prefs.edit().putString(KEY_DRAFT, """{"v":3,"future":true,"slots":false}""").commit()
        val fresh = put(PendingDraft("new", "key"))
        assertEquals(fresh, readDraftTableWithout(prefs, "").single())
        assertEquals(3, table().getInt("v"))
        assertTrue(table().getBoolean("future"))
        val legacy = JSONObject("""{"text":"earlier","ck":"key","slots":"broken"}""")
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        put(PendingDraft("next", "key", slot = "separate"))
        assertEquals(legacy.toString(), table().getJSONObject("slots").getJSONObject("key").toString())
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        assertEquals(fresh, put(fresh))
        assertEquals(fresh, readDraftTableWithout(prefs, "").single())
    }

    @Test
    fun wrongPreferenceTypeDoesNotBlockNewDraftOrAffectOtherKeys() {
        val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        memory.edit().putString("other", "keep").commit()
        val strict =
            object : SharedPreferences by memory {
                override fun getString(
                    key: String?,
                    defValue: String?,
                ): String? = (memory.all[key] as String?) ?: defValue
            }
        val expected = PendingDraft("fresh", "id", slot = "id")
        for (store in listOf(strict, ChatPreferences.of(strict))) {
            memory.edit().putInt(KEY_DRAFT, 17).commit()
            val storage = ChatPreferences.of(store)
            storage.writing {
                val editor = storage.edit()
                assertEquals(expected, editor.putDraftSlot(store, expected))
                assertTrue(editor.commit())
            }
            assertEquals(expected, readDraftTableWithout(store, "").single())
            assertEquals(setOf(KEY_DRAFT, "other"), store.all.keys)
            assertEquals("keep", store.getString("other", null))
        }
    }

    @Test
    fun recoverBlankSlotRollsBackOnFailureAndKeepsUnknownRowsOnRetry() {
        var commit = true
        val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs { commit }
        val raw = """{"v":2,"slots":{"":{"text":"legacy"},"other":{"ck":"other","attachments":"damaged"},"future":42}}"""
        memory.edit().putString(KEY_DRAFT, raw).commit()
        val store = ComposerDraftStore(memory)
        val slot = store.newSlot("rose")
        val draft = requireNotNull(store.legacyDraft("rose"))
        val offer = LegacyDraftOffer(SessionState("test"), slot, "rose", 0L, draft)
        commit = false
        assertNull(store.recoverLegacy(offer, ComposerQueue()))
        assertEquals(raw, memory.getString(KEY_DRAFT, null))
        assertTrue(store.readQueue(slot).entries.isEmpty())
        commit = true
        val next = requireNotNull(store.recoverLegacy(offer, ComposerQueue()))
        assertTrue(next.paused && next.entries.single().draftOnly)
        assertEquals("legacy", next.entries.single().text)
        val slots = JSONObject(requireNotNull(memory.getString(KEY_DRAFT, null))).getJSONObject("slots")
        assertFalse(slots.has(""))
        assertEquals("damaged", slots.getJSONObject("other").getString("attachments"))
        assertEquals(42, slots.getInt("future"))
    }

    @Test
    fun corruptionIsArchivedByContentOnceInTheSameEditor() {
        for (raw in listOf("{bad", "[1,2]", """{"slots":false,"future":4}""", "null", """{"v":2}""")) {
            repeat(2) {
                prefs.edit().putString(KEY_DRAFT, raw).commit()
                prefs.writing {
                    val edit = prefs.edit()
                    assertTrue(edit.putDraftSlot(prefs, PendingDraft("safe", "A")) != null)
                    assertEquals(raw, prefs.getString(KEY_DRAFT, null))
                    if (it == 0) assertFalse(prefs.all.any { (key, value) -> key != KEY_DRAFT && value == raw })
                    assertTrue(edit.commit())
                }
                assertEquals(1, prefs.all.count { (key, value) -> key != KEY_DRAFT && value == raw })
                assertEquals("safe", readDraftTableWithout(prefs, "").single().text)
            }
        }
    }

    @Test
    fun noMatchAndReadOnlyLookupNeverQuarantineTheWrongPreferenceType() {
        val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val raw =
            object : SharedPreferences by memory {
                override fun getString(
                    key: String?,
                    defValue: String?,
                ): String? = (memory.all[key] as String?) ?: defValue
            }
        val wrapped = ChatPreferences.of(raw)
        for (store in listOf(raw, wrapped)) {
            memory.edit().putInt(KEY_DRAFT, 17).commit()
            assertTrue(readDraftTableWithout(store, "").isEmpty())
            assertEquals(17, memory.all[KEY_DRAFT])
            wrapped.writing {
                val edit = wrapped.edit()
                edit.removeMatchingDrafts(store, listOf(PendingDraft("unrelated", "a")))
                assertTrue(edit.commit())
            }
            assertEquals(17, memory.all[KEY_DRAFT])
        }
    }

    @Test
    fun twoEditsUseTheSameWriterEvenWhenTheCallerSuppliedPlainPreferences() {
        val plain = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val wrapped = ChatPreferences.of(plain)
        wrapped.writing {
            val edit = wrapped.edit()
            val first = checkNotNull(edit.putDraftSlot(plain, PendingDraft("first", "a")))
            checkNotNull(edit.putDraftSlot(plain, PendingDraft("second", "b")))
            edit.removeMatchingDrafts(plain, listOf(PendingDraft("obsolete", "a", slot = "a")))
            assertTrue(edit.commit())
            assertEquals(setOf("first", "second"), readDraftTableWithout(plain, "").map { it.text }.toSet())
            val stale = plain.edit()
            assertNull(stale.putDraftSlot(plain, first.copy(text = "stale")))
            stale.removeMatchingDrafts(plain, listOf(first))
            assertTrue(stale.commit())
            assertEquals(2, readDraftTableWithout(plain, "").size)
        }
    }

    @Test
    fun aSubmissionCannotTakeAnotherBotsSlotAndUnkeyedAttachmentsCannotEraseEachOther() {
        val legacy = encodeDraft(PendingDraft("old", "same", botProfile = "a")).put("future", "keep")
        prefs.edit().putString(KEY_DRAFT, legacy.toString()).commit()
        prefs.writing {
            for (slot in listOf("", "same")) {
                val editor = prefs.edit()
                assertNull(editor.putDraftSlot(prefs, PendingDraft("new", "same", botProfile = "b", slot = slot)))
                assertTrue(editor.commit())
                assertEquals(legacy.toString(), prefs.peekDraftRaw())
            }
        }
        assertEquals("a", readDraftTableWithout(prefs, "").single().botProfile)
        val a = PendingDraft("", attachments = listOf(ComposerAttachment("file-a", "a", "text/plain", 3)))
        val b = PendingDraft("", attachments = listOf(ComposerAttachment("file-b", "b", "text/plain", 3)))
        val first = put(a)
        val second = put(b)
        assertFalse(first.slot == second.slot)
        assertEquals(first.slot, put(a.copy(updatedAt = 4L)).slot)
        assertEquals(2, decodeDraftTable(encodeDraftTable(listOf(a, b))).size)
        assertEquals(3, readDraftTableWithout(prefs, "").size)
    }

    @Test
    fun recoveringDamagedAttachmentsProtectsOriginalIdsAndFieldsWithoutRepeatedOffers() {
        val raw = """{"text":"keep","attachments":[{"id":"original-copy","size":"bad"}],"unknown":{"text":"future"}}"""
        prefs.edit().putString(KEY_DRAFT, raw).commit()
        val store = ComposerDraftStore(prefs)
        val draft = requireNotNull(store.legacyDraft("rose"))
        assertEquals(listOf(damagedComposerAttachment), draft.attachments)
        remove(draft)
        assertEquals(raw, prefs.getString(KEY_DRAFT, null))
        val offer = requireNotNull(store.legacyOffer(SessionState("test"), store.newSlot("rose"), "rose", 0L))
        val queue = requireNotNull(store.recoverLegacy(offer, ComposerQueue()))
        assertTrue(queue.paused && queue.entries.single().draftOnly)
        assertEquals(listOf(damagedComposerAttachment), queue.entries.single().attachments)
        assertNull(store.legacyDraft("rose"))
        assertTrue(prefs.all.any { (key, value) -> key != KEY_DRAFT && value == raw })
        assertTrue("original-copy" in retainedComposerAttachmentIds(prefs.all))
    }

    @Test
    fun quarantineIsBoundedWithoutEvictingOldCopiesOrBlockingHealthyWrites() {
        repeat(DRAFT_BACKUP_LIMIT) {
            prefs.edit().putString(KEY_DRAFT, "{broken-$it").commit()
            put(PendingDraft("safe", "edit"))
        }
        val reviewed = inspectDraftCopies("active", prefs.all)
        assertEquals(DRAFT_BACKUP_LIMIT, reviewed.size)
        assertFalse(prefs.draftBackupBlocked())
        val valid = put(PendingDraft("healthy", "ok"))
        remove(valid)
        prefs.edit().putString(KEY_DRAFT, "{broken-0").commit()
        assertFalse(prefs.draftBackupBlocked())
        put(PendingDraft("retry", "edit"))
        assertEquals(reviewed.size, inspectDraftCopies("active", prefs.all).size)
        prefs.edit().putString(KEY_DRAFT, "{unreviewed").commit()
        assertTrue(prefs.draftBackupBlocked())
        val before = prefs.all
        prefs.writing {
            val editor = prefs.edit()
            assertNull(editor.putDraftSlot(prefs, PendingDraft("cannot overwrite", "id")))
            assertTrue(editor.commit())
        }
        assertEquals(before, prefs.all)
        val result = prefs.cleanDraftCopies("active", reviewed) { true }
        assertEquals(DRAFT_BACKUP_LIMIT, result.removedItems)
        assertEquals("{unreviewed", prefs.peekDraftRaw())
        assertFalse(prefs.draftBackupBlocked())
        put(PendingDraft("retry", "edit"))
        assertEquals("{unreviewed", prefs.all[draftBackupKey("{unreviewed")])
    }

    @Test
    fun oldConfirmationCannotDeleteAnotherAccountChangedCopiesNewArrivalsOrTheActiveTable() {
        val raw = """{"slots":null,"attachments":[{"id":"truncated-copy"}"""
        val other = "{broken-secondary"
        val alien = "new"
        prefs.edit().putString(KEY_DRAFT, raw).commit()
        put(PendingDraft("now", "active"))
        prefs.edit().putString(draftBackupKey(other), other).commit()
        assertTrue("truncated-copy" in retainedComposerAttachmentIds(prefs.all))
        val reviewed = inspectDraftCopies("active", prefs.all)
        assertEquals(2, reviewed.size)
        val active = prefs.peekDraftRaw()
        prefs
            .edit()
            .putString(draftBackupKey(other), "changed")
            .putString(draftBackupKey(alien), alien)
            .commit()
        assertEquals(0, prefs.cleanDraftCopies("another", reviewed) { true }.removedItems)
        var reads = 0
        assertEquals(0, prefs.cleanDraftCopies("active", reviewed) { ++reads == 1 }.removedItems)
        val result = prefs.cleanDraftCopies("active", reviewed) { true }
        assertEquals(1, result.removedItems)
        assertEquals(1, result.protectedOrChangedItems)
        assertFalse(prefs.contains(draftBackupKey(raw)))
        assertEquals("changed", prefs.getString(draftBackupKey(other), null))
        assertEquals(alien, prefs.getString(draftBackupKey(alien), null))
        assertEquals(active, prefs.peekDraftRaw())
        assertEquals(0, prefs.cleanDraftCopies("active", reviewed) { true }.removedItems)
    }

    @Test
    fun failedCleanupRestoresTheReviewedCopyInMemory() {
        var committed = true
        val storage = ChatPreferences.of(ChatReadingPositionStoreTest.InMemoryReadingPrefs { committed })
        val raw = "{broken"
        storage.edit().putString(draftBackupKey(raw), raw).commit()
        val reviewed = inspectDraftCopies("active", storage.all)
        committed = false
        val result = storage.cleanDraftCopies("active", reviewed) { true }
        assertEquals(1, result.failedItems)
        assertEquals(raw, storage.all[draftBackupKey(raw)])
    }

    @Test
    fun collidingTextHashesUnparseableSlotsAndForeignEditorsDoNotEraseRows() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val first = put(PendingDraft("Aa"))
        val second = put(PendingDraft("BB"))
        assertFalse(first.slot == second.slot)
        assertEquals(2, decodeDraftTable(encodeDraftTable(listOf(PendingDraft("Aa"), PendingDraft("BB")))).size)
        val original = table()
        original.getJSONObject("slots").put("protected", false)
        prefs.edit().putString(KEY_DRAFT, original.toString()).commit()
        prefs.writing {
            val editor = prefs.edit()
            assertNull(editor.putDraftSlot(prefs, PendingDraft("new", "protected", slot = "protected")))
            assertTrue(editor.commit())
        }
        assertEquals(original.toString(), table().toString())
        val other = ChatPreferences.of(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
        other.edit().putString(KEY_DRAFT, "other").commit()
        prefs.writing {
            val foreign = other.edit()
            assertNull(foreign.putDraftSlot(prefs, first))
            assertFalse(foreign.removeMatchingDrafts(prefs, listOf(second)))
            assertTrue(foreign.commit())
        }
        assertEquals("other", other.peekDraftRaw())
        assertEquals(original.toString(), table().toString())
    }

    @Test
    fun damagedPhysicalRowIsArchivedAloneAndKeepsUnknownFieldsWithoutCopyingSiblings() {
        val broken = JSONObject("""{"text":"mine","unknown":45,"attachments":[{"id":"local-blob","size":false}]}""")
        val table =
            JSONObject().put(
                "slots",
                JSONObject().put("stable", broken).put("other", JSONObject().put("text", "unrelated").put("ck", "k")),
            )
        prefs.edit().putString(KEY_DRAFT, table.toString()).commit()
        val store = ComposerDraftStore(prefs)
        val offer = requireNotNull(store.legacyOffer(SessionState("test"), store.newSlot("rose"), "rose", 0L))
        assertTrue(store.recoverLegacy(offer, ComposerQueue()) != null)
        val copy = inspectDraftCopies("active", prefs.all).single()
        assertEquals(broken.toString(), prefs.all[copy.key])
        assertEquals("unrelated", readDraftTableWithout(prefs, "").single().text)
        assertTrue("local-blob" in retainedComposerAttachmentIds(prefs.all))
        assertNull(store.legacyDraft("rose"))
    }

    @Test
    fun samePlaceholderCannotAcknowledgeAnotherDamagedAttachmentAfterReview() {
        val old = """{"text":"mine","attachments":[{"id":"one","size":false}],"future":"one"}"""
        val newer = old.replace("one", "two")
        prefs.edit().putString(KEY_DRAFT, old).commit()
        val store = ComposerDraftStore(prefs)
        val owner = SessionState("editor")
        val slot = store.newSlot("rose")
        val offer = requireNotNull(store.legacyOffer(owner, slot, "rose", 1L))
        prefs.edit().putString(KEY_DRAFT, newer).commit()
        assertEquals(offer.draft, store.legacyDraft("rose"))
        assertNull(store.recoverLegacy(offer, ComposerQueue()))
        assertEquals(newer, prefs.peekDraftRaw())
        assertTrue(store.readQueue(slot).entries.isEmpty())
        assertTrue(inspectDraftCopies("active", prefs.all).isEmpty())
    }
}
