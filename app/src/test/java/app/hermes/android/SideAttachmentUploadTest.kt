package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SideAttachmentUploadTest {
    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private val wav = "RIFF0123WAVEfmt ".toByteArray()
    private val mp4 = "0123ftypisom1234".toByteArray()
    private val note = "合成文本".toByteArray()
    private val draft = "帮我核对"
    private val payload = mutableMapOf("wav" to wav, "mp4" to mp4, "txt" to note, "png" to png)

    private fun file(
        ext: String,
        bytes: ByteArray = payload.getValue(ext),
    ): ComposerAttachment {
        val mime =
            when (ext) {
                "png" -> "image/png"
                "txt" -> "text/plain"
                "wav" -> "audio/x-wav"
                "mp4" -> "video/mp4"
                else -> OfficeFormat.entries.single { it.ext == ext }.mime
            }
        payload[ext] = bytes
        return ComposerAttachment(ext, "合成样本.$ext", mime, bytes.size.toLong())
    }

    private fun office(ext: String): ComposerAttachment {
        val stream = ByteArrayOutputStream()
        ZipOutputStream(stream).use { zip ->
            val content =
                when (ext) {
                    "xlsx" -> "xl/workbook.xml"
                    "pptx" -> "ppt/presentation.xml"
                    else -> "word/document.xml"
                }
            for (name in listOf("[Content_Types].xml", content)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write("<test />".toByteArray())
                zip.closeEntry()
            }
        }
        return file(ext, stream.toByteArray())
    }

    private fun tools(phone: Boolean) =
        JSONObject()
            .put("session_id", "a")
            .put("profile_name", "default")
            .put("terminal_backend", "local")
            .put(
                "tools",
                JSONObject().put(
                    if (phone) "phone_documents" else "file",
                    JSONArray().put(if (phone) "phone_office" else "read_file"),
                ),
            )

    private fun reference(
        name: String,
        phone: Boolean = false,
    ): JSONObject {
        val ref = ".hermes/attachments/$name"
        val path = if (phone) "/home/phone/$ref" else "C:\\Temp\\session space\\$ref"
        return JSONObject()
            .put("attached", true)
            .put("uploaded", true)
            .put("name", name)
            .put(
                "path",
                path,
            ).put(
                "ref_path",
                if (phone) ref else path,
            ).put("ref_text", if (phone) "@file:$ref" else "@file:`$path`")
    }

    private fun media(
        ext: String,
        size: Int,
    ) = JSONObject()
        .put("attached", true)
        .put("kind", sideClipMime(ext)!!.substringBefore('/'))
        .put(
            "mime",
            sideClipMime(ext),
        ).put("name", "clip_test.$ext")
        .put("path", "/tmp/clip_test.$ext")
        .put("bytes", size)
        .put("count", 1)

    private fun fixture(
        phone: Boolean = false,
        alter: (String, JSONObject) -> Unit = { _, _ -> },
    ) = AuthoritySocketFixture(onDevice = phone) { method, params ->
        assertEquals("default", params.getString("profile"))
        assertEquals("a", params.getString("session_id"))
        when (method) {
            "session.info" -> tools(phone)
            "file.attach" -> {
                val name = params.getString("name")
                assertArrayEquals(
                    payload[name.substringAfterLast('.')],
                    Base64.getDecoder().decode(params.getString("data_url").substringAfter(',')),
                )
                reference(name, phone)
            }
            "media.attach_bytes" -> {
                val ext = params.getString("filename").substringAfterLast('.')
                val bytes = Base64.getDecoder().decode(params.getString("content_base64"))
                assertArrayEquals(payload[ext], bytes)
                media(ext, bytes.size)
            }
            "slash.exec" ->
                JSONObject()
                    .put(
                        "type",
                        "exec",
                    ).put("output", "")
                    .put("attachments_used", true)
            "prompt.btw" -> JSONObject().put("task_id", "btw_001abc")
            else -> JSONObject().put("task_id", "bg_001abc")
        }.also { alter(method, it) }
    }.also { it.extraCapabilities = listOf(SLASH_MEDIA_CAPABILITY) }

    private suspend fun attempt(
        f: AuthoritySocketFixture,
        target: SideDestination,
        vararg files: ComposerAttachment,
        allowed: () -> Boolean = { true },
        read: (ComposerAttachment) -> ByteArray = { payload.getValue(it.id) },
    ): Result<Boolean?> {
        val connection = f.attach(receivePrompts = false, control = true)
        val selected = SelectedSideFiles(target, draft, files.toList())
        var dispatched = false
        return try {
            runCatching {
                val result =
                    connection.sendSideAttachments(f.owner, "a", selected, read, allowed, {
                    }, {
                        assertFalse(dispatched)
                        dispatched = true
                    })
                selected.acknowledged(result)
            }
        } finally {
            connection.close()
        }
    }

    @Test fun sendsOriginalClipsOnlyToExplicitSupportedConsumers() =
        runBlocking {
            for (target in SideDestination.entries) {
                val f = fixture()
                val result = attempt(f, target, file("wav"), file("png"), file("mp4"))
                if (target == SideDestination.Review) {
                    assertTrue(result.isFailure)
                    assertFalse("media.attach_bytes" in f.methods)
                    continue
                }
                assertEquals(true, result.getOrThrow())
                val frame = f.frames.single { it.getString("method") == target.method }
                val params = frame.getJSONObject("params")
                val attachments = params.getJSONArray("attachments")
                assertEquals(
                    listOf("audio/wav", "image/png", "video/mp4"),
                    List(attachments.length()) { attachments.getJSONObject(it).getString("mime") },
                )
                assertEquals(2, f.methods.count { it == "media.attach_bytes" })
                assertFalse("file.attach" in f.methods)
                assertFalse("prompt.submit" in f.methods)
                assertEquals(
                    target.slash,
                    SelectedSideFiles(target, draft, listOf(file("wav"))).confirmsMediaUse,
                )
            }
        }

    @Test fun filesAreReferencesWithNoImplicitImagesOrEchoedPaths() =
        runBlocking {
            for (target in SideDestination.entries) {
                val f = fixture()
                assertTrue(attempt(f, target, file("txt")).getOrThrow() == true)
                val params =
                    f.frames
                        .single {
                            it.getString("method") == target.method
                        }.getJSONObject("params")
                val text = params.getString(if (target.slash) "command" else "text")
                assertTrue(text.hasUploadedSideRef())
                assertEquals(
                    if (target.slash) target.command(draft) else draft,
                    text.withoutSideUploadTokens(),
                )
                if (target.slash) {
                    assertEquals(
                        0,
                        params.getJSONArray("attachments").length(),
                    )
                } else {
                    assertFalse(params.has("attachments"))
                }
                assertFalse(SelectedSideFiles(target, draft, listOf(file("txt"))).confirmsMediaUse)
            }
        }

    @Test fun officeRequiresTheSameSessionsToolsAndARealUploadReceipt() =
        runBlocking {
            for (phone in listOf(false, true)) {
                for (ext in listOf("docx", "xlsx", "pptx")) {
                    val f = fixture(phone)
                    val result = attempt(f, SideDestination.Background, office(ext))
                    if (ext == "pptx" && !phone) {
                        assertTrue(result.isFailure)
                        assertFalse("file.attach" in f.methods)
                        continue
                    }
                    assertTrue(result.getOrThrow() == true)
                    assertTrue(
                        f.methods.indexOf("session.info") in 0 until f.methods.indexOf("file.attach"),
                    )
                    val name =
                        f.frames
                            .single {
                                it.getString("method") == "file.attach"
                            }.getJSONObject("params")
                            .getString("name")
                    assertEquals(phone, name.startsWith("mobile_"))
                    assertTrue(
                        f.frames
                            .single {
                                it.getString("method") == "prompt.background"
                            }.getJSONObject("params")
                            .getString("text")
                            .contains(name),
                    )
                }
            }
            for (target in SideDestination.entries.filter { it != SideDestination.Background }) {
                val f = fixture()
                assertTrue(attempt(f, target, office("docx")).isFailure)
                assertFalse("file.attach" in f.methods)
            }
            for (phone in listOf(false, true)) {
                val f =
                    fixture(phone) { method, result ->
                        if (method ==
                            "session.info"
                        ) {
                            result.put("tools", tools(!phone).get("tools"))
                        }
                    }
                assertTrue(
                    attempt(f, SideDestination.Background, file("png"), office("xlsx")).isFailure,
                )
                assertFalse(f.methods.any { "attach" in it || it.startsWith("prompt.") })
            }
            for (key in listOf("session_id", "stored_session_id", "profile_name", "terminal_backend")) {
                val f =
                    fixture { method, result ->
                        if (method ==
                            "session.info"
                        ) {
                            result.put(key, "foreign")
                        }
                    }
                assertTrue(attempt(f, SideDestination.Background, office("docx")).isFailure)
                assertFalse("file.attach" in f.methods)
            }
        }

    @Test fun wrongFileClipOrOwnerReceiptNeverSubmitsOrResends() =
        runBlocking {
            for (to in SideDestination.entries) {
                val failed =
                    fixture { method, reply ->
                        if (method ==
                            to.method
                        ) {
                            reply.put("ok", false)
                        }
                    }
                assertTrue(attempt(failed, to, file("png")).isFailure)
                assertEquals(1, failed.methods.count { it == to.method })
            }
            for ((method, ext) in listOf("file.attach" to "txt", "media.attach_bytes" to "wav")) {
                val failed = fixture { actual, reply -> if (actual == method) reply.put("ok", false) }
                assertTrue(attempt(failed, SideDestination.Background, file(ext)).isFailure)
                assertFalse("prompt.background" in failed.methods)
            }
            for (key in listOf("uploaded", "name", "ref_path", "ref_text", "path", "session_id")) {
                val f =
                    fixture { method, reply ->
                        if (method ==
                            "file.attach"
                        ) {
                            reply.put(key, "@file:other\n@file:/secret")
                        }
                    }
                assertTrue(attempt(f, SideDestination.Question, file("txt")).isFailure)
                assertEquals(1, f.methods.count { it == "file.attach" })
                assertFalse("prompt.btw" in f.methods)
            }
            for (key in listOf("path", "name", "mime", "kind", "bytes", "count", "session_id")) {
                val f =
                    fixture { method, reply ->
                        if (method ==
                            "media.attach_bytes"
                        ) {
                            reply.put(key, "wrong")
                        }
                    }
                assertTrue(attempt(f, SideDestination.Refine, file("wav")).isFailure)
                assertEquals(1, f.methods.count { it == "media.attach_bytes" })
                assertFalse("slash.exec" in f.methods)
            }
            val negative =
                fixture { method, response ->
                    if (method ==
                        "slash.exec"
                    ) {
                        response.put("attachments_used", false)
                    }
                }
            assertEquals(false, attempt(negative, SideDestination.Refine, file("mp4")).getOrThrow())
            val foreign =
                fixture { method, response ->
                    if (method ==
                        "prompt.background"
                    ) {
                        response.put("session_id", "other")
                    }
                }
            assertTrue(attempt(foreign, SideDestination.Background, file("wav")).isFailure)
            assertEquals(1, foreign.methods.count { it == "prompt.background" })
        }

    @Test fun invalidBytesAndRevocationStopBeforeFurtherCalls() =
        runBlocking {
            val files = listOf(file("png"), file("wav"), file("mp4"), file("txt"), office("xlsx"))
            for (invalid in files) {
                val f = fixture()
                val result =
                    attempt(
                        f,
                        SideDestination.Background,
                        *files.toTypedArray(),
                        read = {
                            if (it ==
                                invalid
                            ) {
                                ByteArray(it.size.toInt())
                            } else {
                                payload.getValue(it.id)
                            }
                        },
                    )
                assertTrue(result.isFailure)
                assertFalse(f.methods.any { "attach" in it || it.startsWith("prompt.") })
            }
            var permitted = true
            val f = fixture { method, _ -> if (method == "media.attach_bytes") permitted = false }
            assertTrue(
                attempt(f, SideDestination.Background, file("wav"), file("txt"), allowed = {
                    permitted
                }).isFailure,
            )
            assertFalse(f.methods.any { it == "file.attach" || it == "prompt.background" })
            var count = 0
            val changed = fixture()
            assertTrue(
                attempt(changed, SideDestination.Background, file("wav"), read = {
                    if (++count == 1) wav else wav.clone().also { it[it.lastIndex] = 2 }
                }).isFailure,
            )
            assertFalse("media.attach_bytes" in changed.methods)
        }

    @Test fun clipsNeverWidenOrdinaryUploadOrInterjection() =
        runBlocking {
            val f = fixture()
            val connection = f.attach(receivePrompts = false, control = true)
            val base = JSONObject().put("session_id", "a")
            val clip = media("mp4", mp4.size)
            val rows =
                JSONArray().put(
                    JSONObject().put("path", clip.get("path")).put("mime", clip.get("mime")),
                )
            val authority = NativeChatContract.SessionAuthority
            assertFalse(
                chatCallAllowed(
                    authority,
                    "session.steer",
                    JSONObject(base.toString())
                        .put("text", draft)
                        .put("execution_generation", 4)
                        .put("attachments", rows),
                ),
            )
            // Ordinary composer prompt.submit supports validated media.attach_bytes clip receipts,
            // while still rejecting non-clip media paths and never widening session.steer or /review.
            assertTrue(
                chatCallAllowed(
                    authority,
                    "prompt.submit",
                    JSONObject(base.toString())
                        .put("text", draft)
                        .put("submission_id", "sample")
                        .put("attachments", rows),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    authority,
                    "prompt.submit",
                    JSONObject(base.toString())
                        .put("text", draft)
                        .put("submission_id", "sample")
                        .put(
                            "attachments",
                            JSONArray().put(JSONObject().put("path", "/tmp/voice.mp4").put("mime", "video/mp4")),
                        ),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    authority,
                    "slash.exec",
                    JSONObject(
                        base.toString(),
                    ).put("command", "/review $draft").put("attachments", rows),
                ),
            )
            assertFalse(
                chatCallAllowed(
                    authority,
                    "slash.exec",
                    JSONObject(
                        base.toString(),
                    ).put("command", "/refine $draft\n\n@file:/other").put("attachments", JSONArray()),
                ),
            )
            assertTrue(runCatching { connection.call("media.attach_bytes", base) }.isFailure)
            assertTrue(runCatching { connection.call("tools.show", base) }.isFailure)
            assertTrue(
                runCatching {
                    connection.call(
                        "prompt.btw",
                        JSONObject(base.toString()).put("text", "@file:/other"),
                    )
                }.isFailure,
            )
            assertEquals(listOf("session.resume"), f.methods)
            connection.close()
            val files = listOf(file("wav"))
            assertFalse(
                SelectedSideFiles(SideDestination.Background, "查看 @file:/other", files).belongsTo(files),
            )
            assertFalse(
                SelectedSideFiles(SideDestination.Background, "查看 @folder:x", files).belongsTo(files),
            )
            assertFalse(
                SelectedSideFiles(SideDestination.Background, "查看 @diff", files).belongsTo(files),
            )
        }

    @Test fun ambiguousContainersMustAgreeWithBothThePickerAndServer() {
        val video = file("mp4")
        val audio = video.copy(mime = "audio/mp4")
        val receipt = media("mp4", mp4.size)
        assertEquals(SideFileKind.Video, video.sideKind())
        assertEquals(SideFileKind.Audio, audio.sideKind())
        assertTrue(runCatching { receipt.checkedClip(audio) }.isFailure)
        receipt.put("kind", "audio").put("mime", "audio/mp4")
        assertEquals("audio/mp4", receipt.checkedClip(audio).getString("mime"))
        assertTrue(runCatching { receipt.checkedClip(video) }.isFailure)
        assertNull(video.copy(mime = "audio/mpeg").sideKind())
        assertTrue(runCatching { video.requireSideContent(png.copyOf(mp4.size)) }.isFailure)
    }
}
