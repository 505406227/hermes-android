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
        assertTrue(attachmentFailure(IOException("/private/photo.jpg ENOSPC")).contains("释放空间"))
        assertTrue(attachmentFailure(SecurityException(), sharing = true).contains("重新分享"))
        assertFalse(attachmentFailure(IOException("/private/photo.jpg")).contains("private"))
    }
}
