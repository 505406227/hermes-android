package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TemplateRoutingTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private val pdf = ComposerAttachment("document", "review.pdf", "application/pdf", 40L)
    private val image = ComposerAttachment("picture", "plan.png", "image/png", 32L)

    @Test
    fun storesBothTextAndFilesOnlyInTheExplicitRecipientWithoutSending() {
        val store = ComposerDraftStore(SectionGhFakeSharedPreferences())
        val state = ChatState(store).apply { logged = true }
        val a = state.newChatFor("a", false)
        assertTrue(a.saveComposer(a.queue, "keep A"))
        val b = state.privateDraftSlot("b")
        assertTrue(store.save(b, ComposerQueue(), "keep B", listOf(image)))
        val template = TaskTemplate("t", "review", "{{材料}} / {{重点}}", "a", null)
        val draft = template.draft("check {{重点}}", "links", listOf(pdf.name))
        assertEquals("check {{重点}}\nreview.pdf / links", draft)
        val prior = state.currentKey
        val target = state.preparePrivateDraft("b", b) { it.addPreparedDraft(draft, listOf(pdf), 0) }
        assertSame(state.composer, target)
        assertEquals(prior, state.currentKey)
        assertEquals("keep A", store.read(a.composerSlot))
        assertEquals("keep B\n\n$draft", store.read(b))
        assertEquals(listOf(image, pdf), store.readAttachments(b))
        assertTrue(
            state.composer.queue.entries
                .isEmpty(),
        )
        assertNull(state.composer.live)
    }

    @Test
    fun anUnwritableRecipientNeverConsumesAStagedAttachmentOrChangesTheEditor() {
        val backing = SectionGhFakeSharedPreferences()
        val prefs =
            object : SharedPreferences by backing {
                override fun edit(): SharedPreferences.Editor =
                    object : SharedPreferences.Editor by backing.edit() {
                        override fun commit() = false
                    }
            }
        val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        val current = state.newChatFor("a", false)
        val b = state.privateDraftSlot("b")
        assertNull(state.preparePrivateDraft("b", b) { it.addPreparedDraft("document", listOf(pdf), 1) })
        assertSame(current, state.current)
        assertTrue(current.draftAttachments.isEmpty())
        assertNull(state.preparePrivateDraft("a", b) { error("other Bot") })
        state.logged = false
        assertNull(state.preparePrivateDraft("b", b) { error("signed out") })
    }

    @Test
    fun aReadOnlyEditorAndAnExhaustedImageLimitRefuseTheEntirePlacement() {
        val state = SessionState("target")
        state.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        assertFalse(state.addPreparedDraft("text", listOf(pdf), 1))
        state.writePolicy = SessionWritePolicy.Writable
        assertFalse(state.addPreparedDraft("text", listOf(image, pdf), 0))
        assertTrue(state.input.isEmpty() && state.draftAttachments.isEmpty())
    }

    @Test
    fun aReusedBotNameCannotInheritAnOldPrivateRecipientOrAccessProtectedTemplates() {
        val disk = SectionGhFakeSharedPreferences()
        val open = TaskTemplateStore(disk)
        val personal = TaskTemplate("draft", "计划", "私人模板正文", "rose", null)
        val room = personal.copy(id = "group", room = "same")
        val session = personal.copy(id = "session", session = profileSessionKey("rose", "same"))
        val other = personal.copy(id = "other", profile = "dawn")
        listOf(personal, room, session, other).forEach { assertTrue(open.save(it)) }
        assertTrue(open.current(personal))
        TaskTemplateStore(disk).retainProfiles(setOf("dawn"))
        assertFalse(open.current(personal))
        assertFalse(open.current(room))
        assertFalse(open.current(session))
        open.retainProfiles(setOf("rose", "dawn"))
        assertSame(other, open.entries.single { it.id == "other" })
        assertEquals(setOf("draft", "other"), open.entries.map { it.id }.toSet())
        val restored = TaskTemplateStore(disk)
        val detached = restored.entries.single { it.id == personal.id }
        assertTrue(detached.ownerRetired && detached.profile == null)
        assertEquals(personal.body, detached.body)
        assertTrue(restored.current(detached))
        assertFalse(restored.save(personal))
        assertTrue(restored.save(session.copy(id = "fresh")))
        assertFalse(canReadTaskTemplate(room.copy(ownerRetired = true), setOf("rose")))
        assertFalse(canReadTaskTemplate(session.copy(ownerRetired = true), setOf("rose")))
        assertFalse(canReadTaskTemplate(session.copy(profile = null), setOf("rose")))
    }

    @Test
    fun confirmingOneRoomRemovalDoesNotAffectOtherBotTemplatesOrPrivateDrafts() {
        val disk = SectionGhFakeSharedPreferences()
        val templates = TaskTemplateStore(disk)
        val original = TaskTemplate("a", "计划", "材料", "rose", "same")
        val other = original.copy(id = "b", profile = "dawn")
        val personal = original.copy(id = "c", room = null)
        listOf(original, other, personal).forEach { assertTrue(templates.save(it)) }
        templates.retireRoom("rose", "same")
        templates.retainProfiles(setOf("rose", "dawn"))
        assertFalse(templates.current(original))
        assertTrue(templates.current(other))
        assertTrue(templates.current(personal))
        assertEquals(setOf(other, personal), TaskTemplateStore(disk).entries.toSet())
        assertTrue(disk.getString("a", null)!!.contains("材料"))
    }

    @Test
    fun revokingASessionForgetsOnlyTemplatesOwnedByThatProfileAndSession() {
        val store = TaskTemplateStore(SectionGhFakeSharedPreferences())
        assertTrue(store.save(TaskTemplate("a", "review", "text", "a", null, "s")))
        assertTrue(store.save(TaskTemplate("b", "review", "text", "b", null, "s")))
        assertTrue(store.save(TaskTemplate("a-new", "review", "text", "a", null, profileSessionKey("a", "s"))))
        store.forget(profileSessionKey("a", "s"))
        assertEquals(listOf("b"), store.entries.map { it.id })
    }
}
