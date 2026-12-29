package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AppUpdateStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = "sample installer content".encodeToByteArray()
    private val release =
        ClientRelease(
            requireNotNull(StableBuild.from("v1.0.4-36")),
            bytes.size.toLong(),
            bytes.toByteString().sha256().hex(),
            "检查更新",
        )

    private fun response(
        data: ByteArray,
        start: Long = 0,
        range: String = "bytes $start-${bytes.size - 1}/${bytes.size}",
    ) = Response
        .Builder()
        .request(Request.Builder().url(release.apkUrl).build())
        .protocol(Protocol.HTTP_1_1)
        .code(if (start == 0L) 200 else 206)
        .message("ok")
        .header("Content-Range", range)
        .body(data.toResponseBody())
        .build()

    @Test
    fun aPartialDownloadSurvivesRestartAndResumesBeforeBecomingInstallable() =
        runBlocking {
            val dir = folder.newFolder()
            val offsets = mutableListOf<Long>()
            val store =
                AppUpdateStore(dir, { _, offset, _ ->
                    offsets += offset
                    response(bytes.copyOfRange(0, 9))
                }) { _, _ -> true }
            store.save(release)
            assertTrue(runCatching { store.fetch(release, { true }) {} }.isFailure)
            assertFalse(store.ready(release))
            val next =
                AppUpdateStore(dir, { _, offset, _ ->
                    offsets += offset
                    response(bytes.copyOfRange(9, bytes.size), 9)
                }) { _, _ -> true }
            assertEquals(release, next.cached(35))
            val result = next.fetch(release, { true }) {}
            assertEquals(listOf(0L, 9L), offsets)
            assertTrue(result.readBytes().contentEquals(bytes))
            assertTrue(next.ready(release))
            assertNull(next.cached(36))
            next.prune(null)
            assertFalse(result.exists())
        }

    @Test
    fun tamperedContentWrongSignerAndCorruptedCacheNeverReachInstaller() =
        runBlocking {
            var valid = false
            var correctSigner = false
            val store =
                AppUpdateStore(folder.newFolder(), { _, _, _ ->
                    response(if (valid) bytes else ByteArray(bytes.size))
                }) { _, _ -> correctSigner }
            repeat(2) {
                assertTrue(runCatching { store.fetch(release, { true }) {} }.isFailure)
                assertFalse(store.ready(release))
                valid = true
            }
            correctSigner = true
            val downloaded = store.fetch(release, { true }) {}
            assertEquals(downloaded, store.checked(release))
            downloaded.writeBytes(ByteArray(bytes.size))
            assertEquals(UpdateIssue.Digest, (runCatching { store.checked(release) }.exceptionOrNull() as UpdateFailure).issue)
            assertFalse(store.ready(release))
        }

    @Test
    fun switchingToMobileDataPausesAnAutomaticFetchAndResumesAtTheSavedOffset() =
        runBlocking {
            val payload = ByteArray(720_000) { it.toByte() }
            val target = release.copy(bytes = payload.size.toLong(), sha256 = payload.toByteString().sha256().hex())
            val offsets = mutableListOf<Long>()
            val store =
                AppUpdateStore(folder.newFolder(), { _, offset, _ ->
                    offsets += offset
                    response(
                        payload.copyOfRange(offset.toInt(), payload.size),
                        offset,
                        "bytes $offset-${payload.lastIndex}/${payload.size}",
                    )
                }) { _, _ -> true }
            var unmetered = true
            assertTrue(runCatching { store.fetch(target, { unmetered }) { unmetered = false } }.isFailure)
            assertFalse(store.ready(target))
            val file = store.fetch(target, { true }) {}
            assertEquals(2, offsets.size)
            assertTrue(offsets.last() in 1L until target.bytes)
            assertTrue(file.readBytes().contentEquals(payload))
        }

    @Test
    fun ignoredRangeAndAnInterruptedReplacementPreserveTheSavedPrefix() =
        runBlocking {
            val dir = folder.newFolder()
            val offsets = mutableListOf<Long>()
            val store =
                AppUpdateStore(dir, { _, offset, _ ->
                    offsets += offset
                    when (offsets.size) {
                        1 -> response(bytes.copyOf(9))
                        2 -> response(bytes.copyOf(3))
                        else -> response(bytes)
                    }
                }) { _, _ -> true }
            repeat(2) { assertTrue(runCatching { store.fetch(release, { true }) {} }.isFailure) }
            assertTrue(store.fetch(release, { true }) {}.readBytes().contentEquals(bytes))
            assertEquals(listOf(0L, 9L, 9L), offsets)
        }

    @Test
    fun diskFullDoesNotStartTransfer() =
        runBlocking {
            val directory =
                object : java.io.File(folder.newFolder().absolutePath) {
                    override fun getUsableSpace(): Long = 0
                }
            var calls = 0
            val store =
                AppUpdateStore(directory, { _, _, _ ->
                    calls++
                    response(bytes)
                }) { _, _ -> true }
            assertTrue(runCatching { store.fetch(release, { true }) {} }.isFailure)
            assertEquals(0, calls)
            assertTrue(store.spaceLow(release))
        }

    @Test
    fun meteringAndWrongRangeCannotAppendBadBytes() =
        runBlocking {
            var opened = 0
            val store =
                AppUpdateStore(folder.newFolder(), { _, offset, _ ->
                    when (++opened) {
                        1 -> response(bytes.copyOfRange(0, 4))
                        2 -> response(bytes.copyOfRange(4, bytes.size), offset, "bytes 3-22/23")
                        3 -> response(bytes)
                        else -> throw IOException()
                    }
                }) { _, _ -> true }
            assertTrue(runCatching { store.fetch(release, { false }) {} }.isFailure)
            assertEquals(0, opened)
            repeat(2) {
                assertTrue(runCatching { store.fetch(release, { true }) {} }.isFailure)
                assertFalse(store.ready(release))
            }
            assertTrue(store.fetch(release, { true }) {}.readBytes().contentEquals(bytes))
        }

    @Test
    fun userPausedMarkerPersistsAnd404Or410MapsToWithdrawn() =
        runBlocking {
            val dir = folder.newFolder()
            val other = release.copy(build = requireNotNull(StableBuild.from("v1.0.4-37")))
            var responseCode = 404
            val store =
                AppUpdateStore(dir, { _, _, _ ->
                    Response
                        .Builder()
                        .request(Request.Builder().url(release.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(responseCode)
                        .message("err")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                }) { _, _ -> true }

            store.markUserPaused(release)
            assertTrue(store.isUserPaused(release))
            assertFalse(store.isUserPaused(other))
            store.prune(other)
            assertFalse(store.isUserPaused(release))

            val err404 = runCatching { store.fetch(release, { true }) {} }.exceptionOrNull() as? UpdateFailure
            assertEquals(UpdateIssue.Withdrawn, err404?.issue)
            assertEquals(404, err404?.http)

            responseCode = 410
            val err410 = runCatching { store.fetch(release, { true }) {} }.exceptionOrNull() as? UpdateFailure
            assertEquals(UpdateIssue.Withdrawn, err410?.issue)
            assertEquals(410, err410?.http)
        }
}
