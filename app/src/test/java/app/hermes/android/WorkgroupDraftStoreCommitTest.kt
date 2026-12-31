package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkgroupDraftStoreCommitTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun rejectedRoomCreationKeepsTheDraftAndItsReservation() {
        val phone = DeliveryPersistenceTest.Device(files.newFolder())
        val store = WorkgroupDraftStore(phone, "account")
        val source = "manual:design"
        val plan = WorkgroupProposal("界面", WorkgroupStage.DESIGN, "评审")
        val room = HostedGroupRoom("alpha", "room", "讨论", emptyList(), true, 1L)
        store.save(source, plan)
        phone.failures = 1
        assertThrows(IllegalStateException::class.java) { store.draftId(source, "rejected") }
        assertEquals("kept", store.draftId(source, "kept"))
        phone.failures = 1
        assertThrows(IllegalStateException::class.java) { store.link(source, room, plan) }
        store.save("another", plan)
        val restored = WorkgroupDraftStore(phone.reboot(), "account")
        assertEquals(plan, restored.plan(source))
        assertEquals("kept", restored.draftId(source, "replacement"))
        assertEquals(null, restored.plan(room.key))
    }

    @Test fun rejectedReviewAndDecisionEditsCannotLeakThroughAnUnrelatedWrite() {
        val phone = DeliveryPersistenceTest.Device(files.newFolder())
        val store = WorkgroupDraftStore(phone, "account")
        val room = HostedGroupRoom("alpha", "room", "讨论", emptyList(), true, 1L)
        val event = HostedGroupEvent(1L, "message", "member", "作者", "记录", false, "", emptyList())
        val review = IndependentReview("original", "内容", listOf(ReviewLane("alpha", "request")))
        store.saveDecision(room, event, "保留")
        store.addReview(room.key, review)
        phone.failures = 1
        assertThrows(IllegalStateException::class.java) { store.saveDecision(room, event, null) }
        phone.failures = 1
        assertThrows(IllegalStateException::class.java) { store.addReview(room.key, review.copy(id = "rejected")) }
        assertEquals(1, store.decisionRevision)
        assertEquals(1, store.reviewRevision)
        store.save("another", WorkgroupProposal("复盘", WorkgroupStage.DESIGN, "留存"))
        val restored = WorkgroupDraftStore(phone.reboot(), "account")
        assertEquals("保留", restored.decisions(room).single().text)
        assertEquals(listOf(review), restored.reviews(room.key))
    }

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
