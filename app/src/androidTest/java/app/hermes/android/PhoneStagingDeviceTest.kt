package app.hermes.android

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Real Android descriptors in this test's private cache. No picker or storage permission. */
class PhoneStagingDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val payload = ByteArray(90_000) { (it % 251).toByte() }
    private val first = payload.copyOf(32 * 1024)

    private fun scratch(test: (File, File) -> Unit) {
        val file = File.createTempFile("stage-test-", ".tmp", context.cacheDir)
        val moved = File(file.parentFile, file.name + ".moved")
        try {
            test(file, moved)
        } finally {
            file.delete()
            moved.delete()
        }
    }

    private fun File.stage() = PhoneStagingFile(Uri.fromFile(this), context.contentResolver::openFileDescriptor)

    @Test
    fun smallAndEmptyDocumentsAreVerifiedAndAnInterruptedFirstBlockIsStillRecognizable() {
        for (bytes in listOf(ByteArray(0), payload.copyOf(19), payload)) {
            scratch { file, _ ->
                val stage = file.stage()
                try {
                    val stop = FolderProblem("已停止共享", "Access ended")
                    val failure =
                        runCatching {
                            stage.write(bytes) {
                                if (file.length() == first.size.toLong()) throw stop
                            }
                        }.exceptionOrNull()
                    if (bytes === payload) {
                        assertTrue(failure === stop)
                        assertArrayEquals(first, file.readBytes())
                    } else {
                        assertTrue(failure == null)
                        stage.verify {}
                        assertArrayEquals(bytes, file.readBytes())
                    }
                    assertTrue(stage.matches(Uri.fromFile(file), file.length(), bytes))
                } finally {
                    stage.close()
                }
            }
        }
    }

    @Test
    fun sameUriReboundJustBeforeOpeningForWriteIsNeverTruncated() =
        scratch { file, moved ->
            val user = "user-created".encodeToByteArray()
            val stage =
                PhoneStagingFile(Uri.fromFile(file)) { uri, mode ->
                    if (mode != "r") {
                        assertTrue(file.renameTo(moved))
                        file.writeBytes(user)
                    }
                    context.contentResolver.openFileDescriptor(uri, mode)
                }
            try {
                val failure = runCatching { stage.write(payload) {} }.exceptionOrNull()
                assertTrue(failure is FolderProblem)
                assertTrue(moved.exists())
                assertEquals(0L, moved.length())
                assertArrayEquals(user, file.readBytes())
                assertFalse(stage.matches(Uri.fromFile(file), file.length(), payload))
            } finally {
                stage.close()
            }
        }

    @Test
    fun replacingOrEditingTheFirstBlockStopsAllFurtherWrites() {
        for (replace in listOf(false, true)) {
            scratch { file, moved ->
                val stage = file.stage()
                var changed = false
                val user = first.copyOf().also { if (!replace) it[0]++ }
                try {
                    val failure =
                        runCatching {
                            stage.write(payload) {
                                if (!changed && file.length() == first.size.toLong()) {
                                    changed = true
                                    if (replace) assertTrue(file.renameTo(moved))
                                    Thread.sleep(30)
                                    file.writeBytes(user)
                                }
                            }
                        }.exceptionOrNull()
                    assertTrue(changed)
                    assertTrue(failure is FolderProblem)
                    assertArrayEquals(user, file.readBytes())
                    if (replace) assertArrayEquals(first, moved.readBytes())
                    assertFalse(stage.matches(Uri.fromFile(file), file.length(), payload))
                } finally {
                    stage.close()
                }
            }
        }
    }

    @Test
    fun exactReplacementAfterTheLastBlockCannotBeInstalledOrDeleted() =
        scratch { file, moved ->
            val stage = file.stage()
            try {
                stage.write(payload) {}
                stage.verify {}
                assertArrayEquals(payload, file.readBytes())
                assertTrue(stage.matches(Uri.fromFile(file), file.length(), payload))
                assertTrue(file.renameTo(moved))
                file.writeBytes(payload)
                assertTrue(runCatching { stage.verify {} }.exceptionOrNull() is FolderProblem)
                assertFalse(stage.matches(Uri.fromFile(file), file.length(), payload))
                assertArrayEquals(payload, moved.readBytes())
                assertArrayEquals(payload, file.readBytes())
            } finally {
                stage.close()
            }
        }

    @Test
    fun noTruncatingFallbackWhenTheProviderDoesNotSupportReadWrite() =
        scratch { file, _ ->
            val modes = mutableListOf<String>()
            val stage =
                PhoneStagingFile(Uri.fromFile(file)) { _, mode ->
                    modes += mode
                    if (mode == "r") ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) else null
                }
            try {
                assertTrue(runCatching { stage.write(payload) {} }.exceptionOrNull() is FolderProblem)
                assertEquals(listOf("rw"), modes.filterNot { it == "r" })
                assertTrue(file.exists())
                assertEquals(0L, file.length())
                assertFalse(stage.matches(Uri.fromFile(file), 0L, payload))
            } finally {
                stage.close()
            }
        }
}
