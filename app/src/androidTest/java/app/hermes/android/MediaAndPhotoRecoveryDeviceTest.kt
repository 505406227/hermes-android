package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Synthetic API 34 recovery checks for sent-photo receipts, composer attachment blobs, and Bot avatar books. */
@RunWith(AndroidJUnit4::class)
class MediaAndPhotoRecoveryDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun solidPng(color: Int): ByteArray =
        Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(color)
                avatarPng(bitmap)
            } finally {
                bitmap.recycle()
            }
        }

    private fun tinyAnimatedGif(): ByteArray {
        val header = "GIF89a".encodeToByteArray() + byteArrayOf(2, 0, 2, 0, -128, 0, 0, -1, 0, 0, 0, 0, -1)
        val block = byteArrayOf(33, -7, 4, 0, 28, 0, 0, 0, 44, 0, 0, 0, 0, 2, 0, 2, 0, 0, 2, 4)
        val red = block + byteArrayOf(4, 65, 16, 5, 0)
        val blue = block + byteArrayOf(12, -61, 48, 5, 0)
        return header + red + blue + 59.toByte()
    }

    private fun blobFile(item: ComposerAttachment): File =
        File(context.applicationContext.filesDir, "composer-attachments/blobs/${item.id}")

    private fun sentPhotoCheckpoint(
        owner: NativeUploadOwner,
        uploadSession: String,
        admissionId: String,
        image: ComposerAttachment,
        digest: String,
        uploadName: String,
    ): NativeCheckpoint {
        val receipt =
            NativeUploadReceipt(
                localId = image.id,
                reference = "uploads/$uploadName",
                imageMime = image.mime,
                imageDigest = digest,
            )
        val uploads =
            NativeUploadState(
                sessionId = uploadSession,
                receipts = listOf(receipt),
                owner = owner,
            )
        return NativeCheckpoint(
            admissionId = admissionId,
            maybeAccepted = true,
            attachments = listOf(image),
            uploads = uploads,
        )
    }

    private fun artifactFor(
        id: String,
        profile: String,
        session: String,
        row: Long,
        source: LibrarySentPhoto?,
    ) = SafeLibraryArtifact(
        id = id,
        kind = LibraryArtifactKind.ATTACHMENT,
        title = "测试图片",
        subtitle = "image/png",
        sessionId = session,
        profile = profile,
        sessionTitle = "测试会话",
        timestampMs = System.currentTimeMillis(),
        messageId = row,
        picture = source,
    )

    @Test
    fun sentPhotoStoreLookupSourceReadPruneAndClearHandleMissingAndCorruptData() {
        val runId = UUID.randomUUID().toString()
        val prefsName = "sent-photo-recovery-$runId"
        val account = "acct-$runId"
        val profile = "bot-$runId"
        val session = "sess-$runId"
        val uploadSession = "up-$runId"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val store = ComposerAttachmentStore(context)
        val photoStore = SentPhotoStore(account, prefs, store)
        val created = mutableListOf<ComposerAttachment>()
        try {
            val png1 = solidPng(Color.GREEN)
            val digest1 = imageDigest(png1)
            val item1 = store.importFile("shot1-$runId.png", "image/png", png1.size.toLong(), png1, "test:$runId")
            created += item1
            val cp1 =
                sentPhotoCheckpoint(NativeUploadOwner(account, profile), uploadSession, "adm1-$runId", item1, digest1, "upload_shot01.png")
            photoStore.remember(profile, session, uploadSession, 42L, cp1, "你好照片")

            val history1 = NativeImageHistory("你好照片", listOf(RetainedImage(digest1, "upload_shot01.png")), native = false)
            val preview1 = requireNotNull(photoStore.lookup(profile, session)(42L, history1))
            assertEquals(1, preview1.photos.size)
            assertNotNull(preview1.photos.single().localUri)

            val previewMessage =
                ChatMsg(
                    role = "user",
                    parts = listOf(Part.Text("你好照片")),
                    serverId = 42L,
                    attachmentNames = listOf(item1.name),
                    hasHiddenOriginalAttachments = true,
                    photoPreview = preview1,
                )
            val previewSource = requireNotNull(photoStore.source(profile, session, previewMessage, preview1.photos.single()))
            val livePhoto = UserBubbleAttachment(item1.id, item1.name, true, preview1.photos.single().localUri)
            val liveMessage =
                ChatMsg(
                    role = "user",
                    parts = listOf(Part.Text("你好照片")),
                    serverId = 42L,
                    attachmentNames = listOf(item1.name),
                    attachmentIds = listOf(item1.id),
                )
            val liveSource = requireNotNull(photoStore.source(profile, session, liveMessage, livePhoto))
            assertEquals(previewSource, liveSource)

            val artifact1 = artifactFor("art1-$runId", profile, session, 42L, liveSource)
            assertTrue(photoStore.available(artifact1))
            assertArrayEquals(png1, photoStore.read(artifact1))

            // Corrupt and non-string metadata never crash lookup/source/available/read.
            val corruptTarget = SentPhotoTarget(NativeUploadOwner(account, profile), "corrupt-$runId", 99L)
            prefs
                .edit()
                .putString(corruptTarget.key, "not-a-valid-receipt")
                .putInt("corrupt-int-$runId", 7)
                .commit()
            assertNull(photoStore.lookup(profile, "corrupt-$runId")(99L, history1))
            assertNull(photoStore.lookup(profile, session)(0L, history1))
            val corruptMsg = liveMessage.copy(serverId = 99L)
            assertNull(photoStore.source(profile, "corrupt-$runId", corruptMsg, livePhoto))
            val corruptArtifact = artifactFor("art-corrupt-$runId", profile, "corrupt-$runId", 99L, liveSource)
            assertFalse(photoStore.available(corruptArtifact))
            assertTrue(runCatching { photoStore.read(corruptArtifact) }.isFailure)

            // Missing backing file degrades lookup URI to null and fails read cleanly.
            assertTrue(blobFile(item1).delete())
            val missingPreview = requireNotNull(photoStore.lookup(profile, session)(42L, history1))
            assertNull(missingPreview.photos.single().localUri)
            assertTrue(runCatching { photoStore.read(artifact1) }.exceptionOrNull() is IOException)

            // Truncated backing file degrades lookup URI to null and fails read cleanly.
            val png2 = solidPng(Color.BLUE)
            val digest2 = imageDigest(png2)
            val item2 = store.importFile("shot2-$runId.png", "image/png", png2.size.toLong(), png2, "test:$runId")
            created += item2
            val cp2 =
                sentPhotoCheckpoint(NativeUploadOwner(account, profile), uploadSession, "adm2-$runId", item2, digest2, "upload_shot02.png")
            photoStore.remember(profile, session, uploadSession, 43L, cp2, "第二张")
            val history2 = NativeImageHistory("第二张", listOf(RetainedImage(digest2, "upload_shot02.png")), native = false)
            val preview2 = requireNotNull(photoStore.lookup(profile, session)(43L, history2))
            val artifact2 = artifactFor("art2-$runId", profile, session, 43L, preview2.photos.single().source)
            blobFile(item2).writeBytes(png2.copyOf(8))
            val truncatedPreview = requireNotNull(photoStore.lookup(profile, session)(43L, history2))
            assertNull(truncatedPreview.photos.single().localUri)
            assertTrue(runCatching { photoStore.read(artifact2) }.exceptionOrNull() is IOException)

            // Prune discards expired, corrupt, and non-string entries while preserving fresh receipts.
            val expiredTime = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)
            val expiredKey = SentPhotoTarget(NativeUploadOwner(account, profile), session, 44L).key
            val expiredReceipt = "0".repeat(64) + "$expiredTime:{}"
            prefs
                .edit()
                .putString(expiredKey, expiredReceipt)
                .putString("garbage-$runId", "<<<broken>>>")
                .commit()
            photoStore.prune()
            assertFalse(prefs.contains(corruptTarget.key))
            assertFalse(prefs.contains("corrupt-int-$runId"))
            assertFalse(prefs.contains(expiredKey))
            assertFalse(prefs.contains("garbage-$runId"))
            assertTrue(prefs.contains(SentPhotoTarget(NativeUploadOwner(account, profile), session, 42L).key))
            assertTrue(prefs.contains(SentPhotoTarget(NativeUploadOwner(account, profile), session, 43L).key))

            // Clear refuses stale snapshots and clears only when snapshot matches current state.
            val staleSnapshot = photoStore.review()
            val png3 = solidPng(Color.RED)
            val digest3 = imageDigest(png3)
            val item3 = store.importFile("shot3-$runId.png", "image/png", png3.size.toLong(), png3, "test:$runId")
            created += item3
            val cp3 =
                sentPhotoCheckpoint(NativeUploadOwner(account, profile), uploadSession, "adm3-$runId", item3, digest3, "upload_shot03.png")
            photoStore.remember(profile, session, uploadSession, 45L, cp3, "第三张")
            assertFalse(photoStore.clear(staleSnapshot))
            assertTrue(prefs.contains(SentPhotoTarget(NativeUploadOwner(account, profile), session, 45L).key))

            val currentSnapshot = photoStore.review()
            assertTrue(photoStore.clear(currentSnapshot))
            assertTrue(prefs.all.isEmpty())
        } finally {
            created.forEach(store::discard)
            context.deleteSharedPreferences(prefsName)
        }
    }

    @Test
    fun composerAttachmentStoreHandlesDeletedAndTruncatedBlobsWithoutAffectingSiblings() {
        val runId = UUID.randomUUID().toString()
        val store = ComposerAttachmentStore(context)
        val created = mutableListOf<ComposerAttachment>()
        try {
            val pngBytes = solidPng(Color.CYAN)
            val pngDigest = imageDigest(pngBytes)
            val textBytes = "合成文档内容-$runId-验证完整性".encodeToByteArray()
            val siblingPngBytes = solidPng(Color.MAGENTA)
            val siblingPngDigest = imageDigest(siblingPngBytes)
            val siblingTextBytes = "完好的旁路文本-$runId".encodeToByteArray()

            val deletedPng = store.importFile("deleted-$runId.png", "image/png", pngBytes.size.toLong(), pngBytes, "test:$runId")
            created += deletedPng
            val truncatedDoc = store.importFile("truncated-$runId.txt", "text/plain", textBytes.size.toLong(), textBytes, "test:$runId")
            created += truncatedDoc
            val siblingPng =
                store.importFile(
                    "sibling-$runId.png",
                    "image/png",
                    siblingPngBytes.size.toLong(),
                    siblingPngBytes,
                    "test:$runId",
                )
            created += siblingPng
            val siblingDoc =
                store.importFile(
                    "sibling-$runId.txt",
                    "text/plain",
                    siblingTextBytes.size.toLong(),
                    siblingTextBytes,
                    "test:$runId",
                )
            created += siblingDoc

            assertTrue(store.hasFile(deletedPng))
            assertTrue(store.matchesPhoto(deletedPng, pngDigest))
            assertTrue(store.hasFile(truncatedDoc))
            assertFalse(store.matchesPhoto(truncatedDoc, imageDigest(textBytes)))
            assertArrayEquals(textBytes, store.read(truncatedDoc))

            assertTrue(blobFile(deletedPng).delete())
            blobFile(truncatedDoc).writeBytes(textBytes.copyOf(textBytes.size / 2))

            assertFalse(store.hasFile(deletedPng))
            assertFalse(store.matchesPhoto(deletedPng, pngDigest))
            assertTrue(runCatching { store.read(deletedPng) }.exceptionOrNull() is IOException)
            val deletedUri = store.previewUri(deletedPng)
            assertEquals("content", deletedUri.scheme)
            assertTrue(runCatching { context.contentResolver.openInputStream(deletedUri)?.use { it.readBytes() } }.isFailure)

            assertFalse(store.hasFile(truncatedDoc))
            assertTrue(runCatching { store.read(truncatedDoc) }.exceptionOrNull() is IOException)
            assertEquals("content", store.previewUri(truncatedDoc).scheme)

            val badId = ComposerAttachment("../escape-$runId", "evil.txt", "text/plain", 4L)
            assertTrue(runCatching { store.hasFile(badId) }.exceptionOrNull() is IllegalArgumentException)

            assertTrue(store.hasFile(siblingPng))
            assertTrue(store.matchesPhoto(siblingPng, siblingPngDigest))
            assertArrayEquals(siblingPngBytes, store.read(siblingPng))
            assertTrue(store.hasFile(siblingDoc))
            assertArrayEquals(siblingTextBytes, store.read(siblingDoc))
        } finally {
            created.forEach(store::discard)
        }
    }

    @Test
    fun botAvatarBookRecoversFromMissingFilesAndCorruptPrefsWithoutAffectingSibling() {
        val runId = UUID.randomUUID().toString()
        val prefsName = "avatar-recovery-$runId"
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val directory = File(context.cacheDir, "avatar-recovery-$runId").apply { check(mkdirs()) }
        val siblingBot = "sibling-$runId"
        val deletedPngBot = "deleted-png-$runId"
        val emptyPngBot = "empty-png-$runId"
        val brokenGifBot = "broken-gif-$runId"
        val brokenCoverBot = "broken-cover-$runId"
        val corruptJsonBot = "corrupt-json-$runId"
        val garbageBot = "garbage-$runId"
        val badPathBot = "bad-path-$runId"
        val badPlaybackBot = "bad-playback-$runId"
        val badTypeBot = "bad-type-$runId"
        try {
            val initialBook = BotAvatarBook(prefs, directory)
            runBlocking(Dispatchers.Main) {
                initialBook.update(siblingBot) {
                    val file = create("png").apply { writeBytes(solidPng(Color.GREEN)) }
                    it.copy(still = file.name)
                }
                initialBook.update(deletedPngBot) {
                    val file = create("png").apply { writeBytes(solidPng(Color.RED)) }
                    it.copy(still = file.name)
                }
                initialBook.update(emptyPngBot) {
                    val file = create("png").apply { writeBytes(solidPng(Color.YELLOW)) }
                    it.copy(still = file.name)
                }
                initialBook.update(brokenGifBot) {
                    val id = UUID.randomUUID()
                    val clip = create("gif", id).apply { writeBytes(tinyAnimatedGif()) }
                    create("png", id).apply { writeBytes(solidPng(Color.BLUE)) }
                    it.copy(motion = listOf(clip.name), playback = AvatarPlayback.Always)
                }
                initialBook.update(brokenCoverBot) {
                    val id = UUID.randomUUID()
                    val clip = create("gif", id).apply { writeBytes(tinyAnimatedGif()) }
                    create("png", id).apply { writeBytes(solidPng(Color.MAGENTA)) }
                    it.copy(motion = listOf(clip.name), playback = AvatarPlayback.Always)
                }
            }

            val siblingStill = requireNotNull(initialBook.choice(siblingBot).still)
            val deletedPngName = requireNotNull(initialBook.choice(deletedPngBot).still)
            val emptyPngName = requireNotNull(initialBook.choice(emptyPngBot).still)
            val brokenGifName = requireNotNull(initialBook.choice(brokenGifBot).clip)
            val brokenCoverGifName = requireNotNull(initialBook.choice(brokenCoverBot).clip)
            val brokenCoverPngName = requireNotNull(initialBook.choice(brokenCoverBot).cover)

            assertTrue(File(directory, deletedPngName).delete())
            File(directory, emptyPngName).writeBytes(ByteArray(0))
            File(directory, brokenGifName).writeBytes(tinyAnimatedGif().copyOf(10))
            File(directory, brokenCoverGifName).delete()
            File(directory, brokenCoverPngName).writeBytes(byteArrayOf(1, 2, 3, 4))

            prefs
                .edit()
                .putString("gallery.$corruptJsonBot", "{invalid json")
                .putString("gallery.$garbageBot", "<<<garbage>>>")
                .putString("gallery.$badPathBot", """{"still":"../evil.png","motion":[],"playback":"Working"}""")
                .putString("gallery.$badPlaybackBot", """{"motion":[],"playback":"UnknownMode"}""")
                .putInt("gallery.$badTypeBot", 12345)
                .commit()

            val reopened = BotAvatarBook(prefs, directory)
            for (bot in listOf(corruptJsonBot, garbageBot, badPathBot, badPlaybackBot, badTypeBot)) {
                assertEquals(AvatarSettings(), reopened.choice(bot))
            }
            assertEquals(initialBook.choice(siblingBot), reopened.choice(siblingBot))

            runBlocking {
                assertNull(reopened.thumbnails.read(deletedPngName))
                assertNull(reopened.thumbnails.read(emptyPngName))
                assertNull(reopened.thumbnails.read(brokenCoverPngName))
                assertTrue(runCatching { playAvatarClip(File(directory, brokenGifName)) {} }.isFailure)
                assertTrue(runCatching { playAvatarClip(File(directory, brokenCoverGifName)) {} }.isFailure)
                val siblingBitmap = requireNotNull(reopened.thumbnails.read(siblingStill))
                assertTrue(Color.green(siblingBitmap.getPixel(0, 0)) > 220)
            }

            // A Bot whose gallery.* entry held corrupt JSON recovers cleanly on subsequent save.
            runBlocking(Dispatchers.Main) {
                reopened.update(corruptJsonBot) {
                    val file = create("png").apply { writeBytes(solidPng(Color.CYAN)) }
                    it.copy(still = file.name)
                }
            }
            assertNotNull(reopened.choice(corruptJsonBot).still)
            assertEquals(reopened.choice(corruptJsonBot), BotAvatarBook(prefs, directory).choice(corruptJsonBot))
            assertEquals(initialBook.choice(siblingBot), BotAvatarBook(prefs, directory).choice(siblingBot))

            ui.setContent {
                HermesTheme {
                    CompositionLocalProvider(LocalAvatarBook provides reopened) {
                        Row {
                            BotAvatar(deletedPngBot, 48.dp, Modifier.testTag("deleted-png"))
                            BotAvatar(emptyPngBot, 48.dp, Modifier.testTag("empty-png"))
                            BotAvatar(brokenGifBot, 48.dp, Modifier.testTag("broken-gif"), working = true)
                            BotAvatar(brokenCoverBot, 48.dp, Modifier.testTag("broken-cover"), working = true)
                            BotAvatar(garbageBot, 48.dp, Modifier.testTag("garbage-pref"))
                            BotAvatar(siblingBot, 48.dp, Modifier.testTag("sibling-ok"))
                        }
                    }
                }
            }
            ui.waitForIdle()
            for (tag in listOf("deleted-png", "empty-png", "broken-gif", "broken-cover", "garbage-pref", "sibling-ok")) {
                ui.onNodeWithTag(tag).assertExists()
            }
        } finally {
            context.deleteSharedPreferences(prefsName)
            directory.deleteRecursively()
        }
    }
}
