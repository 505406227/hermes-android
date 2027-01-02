package app.hermes.android

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

class PhotoIntakeTest {
    private val original =
        ComposerAttachment("file", "截图.png", "image/png", 100, "content://camera/a")
    private val copy = original.copy(id = "small", processedCopy = true)

    @Test fun oldAttachmentsAreUnchangedAndOnlyActualProcessingSurvivesEveryCheckpoint() {
        val items = listOf(original, copy)
        val json = items.toAttachmentJson()
        assertFalse(json.getJSONObject(0).has("processedCopy"))
        assertEquals(items, decodeComposerAttachments(json))
        val checkpoint = NativeCheckpoint(attachments = items)
        assertEquals(items, NativeCheckpoint.decode(checkpoint.encode()).attachments)
        val batch = SharedContentBatch("share", items, "附言", "1 个附件未加入")
        val ledger = SharedContentLedger(listOf(batch))
        assertEquals(ledger, SharedContentLedger.decode(ledger.encode()))
    }

    @Test fun onlyProvenDuplicatesAreCollapsedAndLegacyFilesArePreserved() {
        val first = original.copy(contentDigest = "a".repeat(64))
        val fresh = first.copy(id = "next", contentDigest = "b".repeat(64))
        val duplicate = fresh.copy(id = "again")
        val other = fresh.copy(id = "other", sourceUri = "content://camera/b")
        val merged = listOf(first).addingImports(listOf(fresh, duplicate, other))
        assertEquals(listOf(first, fresh, other), merged)
        assertEquals("第 1 份 · 截图.png", merged.selectionLabel(first))
        assertEquals("第 2 份 · 截图.png", merged.selectionLabel(fresh))
        assertEquals(merged, decodeComposerAttachments(merged.toAttachmentJson()))
        assertEquals(merged + duplicate, merged.addingImports(listOf(duplicate)) { it !== fresh })
        assertEquals(merged, NativeCheckpoint.decode(NativeCheckpoint(attachments = merged).encode()).attachments)
        val legacy = first.copy(id = "old", contentDigest = null)
        assertEquals(listOf(legacy, fresh), listOf(legacy).addingImports(listOf(fresh)))
        val damaged = listOf(first).toAttachmentJson()
        damaged.getJSONObject(0).put("contentDigest", "unverified")
        assertNull(decodeComposerAttachments(damaged).single().contentDigest)
        val batch = SharedContentBatch("id", listOf(duplicate))
        val context = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        assertEquals(
            "草稿中已有的相同附件不会重复加入。",
            batch.versionNotice(context, merged, HermesLocale.ZH_CN),
        )
        assertEquals(
            "将保留新旧附件。可在草稿中逐份预览或移除。",
            batch.versionNotice(context, listOf(legacy), HermesLocale.ZH_CN),
        )
        assertEquals(
            "将保留新旧附件。可在草稿中逐份预览或移除。",
            batch.versionNotice(context, merged, HermesLocale.ZH_CN) { it !== fresh },
        )
        assertNull(batch.versionNotice(context, emptyList(), HermesLocale.ZH_CN))
    }

    @Test fun reselectingTheSameVersionRepairsOnlyTheUnreadableCopyInPlace() {
        val file = original.copy(contentDigest = "a".repeat(64))
        val other = file.copy(id = "other", sourceUri = "content://camera/b")
        val changed = file.copy(id = "changed", contentDigest = "b".repeat(64))
        val fresh = file.copy(id = "again")
        val before = listOf(other, file, changed)
        assertEquals(before, before.mergeDraftImports(listOf(fresh)) { true })
        val repaired = before.mergeDraftImports(listOf(fresh, fresh.copy(id = "duplicate"))) { it.id != file.id }
        assertEquals(listOf(other, fresh, changed), repaired)
        for (different in listOf(other, changed, file.copy(name = "other.png"), file.copy(contentDigest = null))) {
            assertEquals(listOf(different, fresh), listOf(different).mergeDraftImports(listOf(fresh)) { false })
        }
    }

    @Test fun recentPhotoRetryExplainsHowToReplaceOnlyTheDraftCopy() {
        assertTrue(
            recentPhotoVersionNotice(
                TestXmlResources.contextFor(HermesLocale.ZH_CN),
                HermesLocale.ZH_CN,
            ).contains("草稿"),
        )
        assertTrue(
            recentPhotoVersionNotice(TestXmlResources.contextFor(HermesLocale.AR), HermesLocale.AR).contains("المسودة"),
        )
        assertTrue(
            recentPhotoVersionNotice(TestXmlResources.contextFor(HermesLocale.EN), HermesLocale.EN).contains("draft"),
        )
    }

    @Test fun recentPhotoMarksSkipLostCopiesWithoutRenumberingTheRestOfTheDraft() {
        val hidden = original.copy(id = "hidden")
        val other = original.copy(id = "other", sourceUri = "content://camera/b")
        val document = original.copy(id = "document", mime = "application/pdf")
        val marks = listOf(hidden, document, other).recentPhotoMarks { it.id != hidden.id }
        assertEquals(listOf(null, other), marks)
        assertEquals(listOf(hidden, other), listOf(hidden, document, other).recentPhotoMarks { true })
    }

    @Test fun recentPhotoRepairRequiresTheSameSourceVersionAndOriginalSelection() {
        val first = original.copy(contentDigest = "a".repeat(64))
        val second = first.copy(id = "second", contentDigest = "b".repeat(64))
        val source = requireNotNull(first.sourceUri)
        val photo = RecentPhotoSelection(source, listOf(first, second))
        val fresh = first.copy(id = "fresh")
        assertTrue(photo.usesExistingSlot)
        assertFalse(RecentPhotoSelection(source, emptyList()).usesExistingSlot)
        assertTrue(photo.accepts(fresh))
        assertTrue(photo.accepts(second.copy(id = "recent")))
        val alternatives =
            listOf(
                fresh.copy(name = "other.png"),
                fresh.copy(mime = "image/jpeg"),
                fresh.copy(size = 99),
                fresh.copy(sourceUri = "content://camera/b"),
                fresh.copy(contentDigest = "c".repeat(64)),
                fresh.copy(contentDigest = null),
            )
        alternatives.forEach { assertFalse(photo.accepts(it)) }
        assertTrue(photo.current(listOf(first, second, fresh.copy(sourceUri = "content://camera/b"))))
        assertFalse(photo.current(listOf(second)))
        assertFalse(photo.current(listOf(fresh, second)))
        assertFalse(RecentPhotoSelection(source, listOf(original)).accepts(fresh))
        assertFalse(RecentPhotoSelection(source, listOf(first, copy.copy(contentDigest = first.contentDigest))).accepts(fresh))
    }

    @Test fun noSubmissionBeforeTheVisibleReviewAndTheFirstAnswerWins() =
        runBlocking {
            val review = PhotoDropReview()
            val choice = async(start = CoroutineStart.UNDISPATCHED) { review.confirm(copy) }
            assertEquals(copy, review.file)
            assertNull(review.confirm(original))
            review.choose(original, PhotoDropDelivery.Send)
            review.choose(copy, PhotoDropDelivery.Unavailable)
            assertFalse(choice.isCompleted)
            review.choose(copy, PhotoDropDelivery.Queue)
            review.choose(copy, PhotoDropDelivery.Send)
            assertEquals(PhotoDropDelivery.Queue, choice.await())
            assertNull(review.file)
        }

    @Test fun cancellationOrChangingTheRecipientCannotSend() =
        runBlocking {
            val review = PhotoDropReview()
            val first = async(start = CoroutineStart.UNDISPATCHED) { review.confirm(copy) }
            review.choose(copy, null)
            assertNull(first.await())
            val second = async(start = CoroutineStart.UNDISPATCHED) { review.confirm(original) }
            review.dispose()
            review.choose(original, PhotoDropDelivery.Send)
            assertNull(second.await())
            assertNull(review.confirm(copy))
        }

    @Test fun pixelBudgetKeepsNarrowScreenshotsLegibleAndDoesNotGrowSmallImages() {
        assertEquals(73 to 98, photoTargetDimensions(73, 98, 7_000_000, 16_384))
        val (width, height) = photoTargetDimensions(1080, 18_000, 7_000_000L, 16_384)
        assertTrue(width > 600 && height > 10_000 && width.toLong() * height <= 7_000_000)
        assertEquals(1 to 16_384, photoTargetDimensions(1, Int.MAX_VALUE, 7_000_000, 16_384))
    }

    @Test fun animatedPngIsRecognisedByChunksNotByAnIncidentalTextMatch() {
        fun bytes(chunk: String): ByteArray {
            val data = ByteArrayOutputStream()
            DataOutputStream(data).use {
                it.writeLong(0)
                it.writeInt(4)
                it.writeBytes("tEXtacTL")
                it.writeInt(0)
                it.writeInt(0)
                it.writeBytes(chunk)
            }
            return data.toByteArray()
        }
        assertTrue(hasPngAnimation(bytes("acTL").inputStream()))
        assertFalse(hasPngAnimation(bytes("IDAT").inputStream()))
        assertTrue(
            runCatching {
                hasPngAnimation(bytes("IDAT").copyOf(12).inputStream())
            }.isFailure,
        )
    }

    @Test fun guidanceDoesNotLeakProviderPaths() {
        val context = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        assertTrue(
            attachmentFailure(context, IOException("/private/photo.jpg ENOSPC"), HermesLocale.ZH_CN)
                .contains("释放空间"),
        )
        assertTrue(
            attachmentFailure(context, SecurityException(), HermesLocale.ZH_CN, sharing = true)
                .contains("重新分享"),
        )
        assertFalse(
            attachmentFailure(context, IOException("/private/photo.jpg"), HermesLocale.ZH_CN)
                .contains("private"),
        )
    }
}
