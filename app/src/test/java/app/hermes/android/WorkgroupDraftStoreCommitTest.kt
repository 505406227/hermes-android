package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkgroupDraftStoreCommitTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun rejectedHandoffCannotAddUnseenFilesToTheMeetingOrSurviveTheNextEdit() {
        val phone = DeliveryPersistenceTest.Device(files.newFolder())
        val store = WorkgroupDraftStore(phone, "account")
        val source = "manual:design"
        val plan = WorkgroupProposal("界面", WorkgroupStage.DESIGN, "评审", handoff = "原交接单")
        val first = ComposerAttachment("original", "original.jpg", "image/jpeg", 10L)
        val other = ComposerAttachment("incoming", "other.jpg", "image/jpeg", 12L)
        store.save(source, plan)
        store.saveMaterials(source, listOf(first))

        phone.failures = 1
        assertThrows(IllegalStateException::class.java) {
            store.appendHandoff(source, plan, "追加事项", listOf(first, other))
        }
        assertEquals(plan, store.plan(source))
        assertEquals(listOf(first), store.materials(source))
        assertFalse(other.id in store.attachmentIds())

        val edited = plan.copy(brief = "修改议题")
        store.save(source, edited)
        val restored = WorkgroupDraftStore(phone.reboot(), "account")
        assertEquals(edited, restored.plan(source))
        assertEquals(listOf(first), restored.materials(source))
        val retry = restored.appendHandoff(source, edited, "追加事项", listOf(first, other))
        assertEquals("原交接单\n\n追加事项", retry.handoff)
        assertEquals(listOf(first, other), WorkgroupDraftStore(phone.reboot(), "account").materials(source))
    }
}
