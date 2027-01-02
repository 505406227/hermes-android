package app.hermes.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class PhotoIntakeDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun removingAGroupOrChangingAnUncreatedGroupCannotReuseAPickerResult() {
        val id = UUID.randomUUID().toString()
        val groups = HostedGroups(context, id) { error("No network") }
        val state = ChatState().apply { logged = true }
        val room = HostedGroupRoom("host", "r", "讨论", listOf(HostedGroupMember("one")), true, 0)
        val intake =
            AttachmentIntake(
                state,
                ComposerAttachmentStore(context),
                roomScope = { groups.attachmentScope(it.hostedRoomKey ?: it.composerSlot) },
            ) { _, _ -> false }
        try {
            groups.retainProfiles(setOf("host"))
            groups.bind(room.key, room)
            val a = state.groupSession(room.key, "host")
            val captured = requireNotNull(intake.dropOwner(a))
            groups.retainProfiles(emptySet())
            groups.retainProfiles(setOf("host"))
            assertFalse(intake.owns(captured))
            assertTrue(intake.owns(requireNotNull(intake.dropOwner(a))))
            val editor = state.composer
            val draft = room.copy(id = "draft", created = false)
            groups.bind(editor.composerSlot, draft)
            val selected = requireNotNull(intake.dropOwner(editor))
            groups.bind(editor.composerSlot, null)
            groups.bind(editor.composerSlot, draft)
            assertFalse(intake.owns(selected))
        } finally {
            groups.close()
            groups.resultInbox.deactivate()
            context
                .accountPreferences("groups", id)
                .edit()
                .clear()
                .commit()
            state.dispose()
        }
    }

    @Test fun cameraReadsKeepTheOriginalOwnerButNeverSurviveAccessRevocation() =
        runBlocking {
            val state = ChatState().apply { logged = true }
            val a = state.trackSession("same", "alpha")
            val b = state.trackSession("same", "beta")
            val store = ComposerAttachmentStore(context)
            val received = mutableListOf<String>()
            val intake =
                AttachmentIntake(state, store) { session, _ ->
                    received += session.key
                    false
                }
            try {
                for (revoked in listOf(true, false)) {
                    val photo = store.newCapture()
                    val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
                    requireNotNull(context.contentResolver.openOutputStream(photo)).use {
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
                    }
                    bitmap.recycle()
                    val jobs =
                        withContext(Dispatchers.Main.immediate) {
                            state.currentKey = a.key
                            val owner = requireNotNull(intake.dropOwner(a))
                            state.currentKey = b.key
                            assertTrue(intake.accept(owner, listOf(photo), photoOnly = true, captured = true))
                            if (revoked) {
                                a.clearUnavailableHistory()
                                a.previewUnavailable = false
                            }
                            state.appScope.coroutineContext.job.children
                                .toList()
                        }
                    jobs.joinAll()
                    assertEquals(if (revoked) emptyList() else listOf(a.key), received)
                }
            } finally {
                state.dispose()
            }
        }

    @Test fun lastRowsOfALongPngAreDecodedAtReadingWidth() {
        val bitmap = Bitmap.createBitmap(540, 9000, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        bitmap.setPixel(539, 8999, Color.BLUE)
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        bitmap.recycle()
        PhotoPixels.fromLibrary(bytes.toByteArray()).open().use { strips ->
            assertEquals(540, strips.size.width)
            assertEquals(9000, strips.size.height)
            assertTrue(strips.stripHeight < 1000)
            val last = strips.read(8999 / strips.stripHeight)
            assertEquals(Color.BLUE, last.getPixel(539, last.height - 1))
            last.recycle()
        }
    }

    @Test fun oneProviderAddressCanReturnDistinctDocumentsOfTheSameLength() {
        val store = ComposerAttachmentStore(context)
        val uri = store.newCapture()
        val target = File.createTempFile("incoming", ".part", context.cacheDir)
        try {
            fun stage(text: String): String {
                val bytes = text.encodeToByteArray()
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                val staged = stageComposerContent(context, uri, "application/pdf", false, target, pdfOnly = true)
                assertEquals("application/pdf", staged.mime)
                assertArrayEquals(bytes, target.readBytes())
                return requireNotNull(staged.contentDigest).also { assertEquals(phoneTextDigest(text), it) }
            }
            val previous = stage("%PDF-1.4\nalpha")
            val current = stage("%PDF-1.4\nbravo")
            assertFalse(previous == current)
            assertEquals(current, stage("%PDF-1.4\nbravo"))
        } finally {
            store.discardCapture(uri)
            target.delete()
        }
    }

    @Test fun validHeaderAloneNeverBecomesAPhoto() {
        val store = ComposerAttachmentStore(context)
        val uri = store.newCapture()
        try {
            val truncated = byteArrayOf(-1, -40, -1, -32, 0, 16, 74, 70, 73, 70)
            requireNotNull(context.contentResolver.openOutputStream(uri)).use {
                it.write(truncated)
            }
            assertEquals("image/jpeg", imageMime(truncated))
            val error =
                runCatching {
                    store.importUri(uri, photoOnly = true, captured = true)
                }.exceptionOrNull()
            assertTrue(error is Exception && attachmentFailure(context, error, HermesLocale.ZH_CN).contains("重选"))
        } finally {
            store.discardCapture(uri)
        }
    }

    @Test fun copiedBytesRemainIdenticalAndConvertingAPrivateCopyPreservesTransparency() {
        val file = File.createTempFile("photo", ".part", context.cacheDir)
        try {
            val image = Bitmap.createBitmap(96, 320, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.TRANSPARENT)
            image.setPixel(0, 0, Color.BLUE)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
            val bytes = file.readBytes()
            assertEquals(StagedAttachment("image/png"), preparePhoto(file, "image/png"))
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(
                StagedAttachment("image/png", processedCopy = true),
                preparePhoto(file, null),
            )
            val result = requireNotNull(BitmapFactory.decodeFile(file.path))
            assertEquals(Color.TRANSPARENT, result.getPixel(1, 1))
            assertEquals(Color.BLUE, result.getPixel(0, 0))
            result.recycle()
        } finally {
            file.delete()
        }
    }
}
