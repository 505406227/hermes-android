package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveBRegressionTest {
    @Test
    fun accountStorageScopeOwnsPrimaryRecoveringAndRecoveredOnly() {
        val origin = "https://hermes.example.com/".toHttpUrl()
        val identityA = NativeAccountIdentity("nous", "user-a")
        val identityB = NativeAccountIdentity("nous", "user-b")
        val primaryA = AccountStorageScope.forAccount(origin, identityA)
        val recoveringA = primaryA.recovering()
        val recoveredA = primaryA.recovered()
        val legacyA = primaryA.legacyImport()
        val primaryB = AccountStorageScope.forAccount(origin, identityB)

        assertTrue(primaryA.owns(primaryA.key))
        assertTrue(primaryA.owns(recoveringA.key))
        assertTrue(primaryA.owns(recoveredA.key))
        assertTrue(recoveredA.owns(primaryA.key))
        assertTrue(recoveringA.owns(recoveredA.key))
        assertFalse(primaryA.owns(legacyA.key))
        assertFalse(primaryA.owns(primaryB.key))
    }

    @Test
    fun sentPhotoRecordPairsAttachmentsWithReceiptsAndIgnoresPdfAndMediaImageMimes() {
        val owner = NativeUploadOwner("acct-1", "rose")
        val target = SentPhotoTarget(owner, "sess-1", row = 7L)
        val image = ComposerAttachment("img-1", "photo.png", "image/png", 12)
        val pdf = ComposerAttachment("pdf-1", "report.pdf", "application/pdf", 24)
        val audio = ComposerAttachment("aud-1", "voice.mp3", "audio/mpeg", 16)
        val digestA = "a".repeat(64)
        val digestB = "b".repeat(64)
        val digestC = "c".repeat(64)
        val checkpoint =
            NativeCheckpoint(
                admissionId = "adm-1",
                maybeAccepted = true,
                attachments = listOf(image, pdf, audio),
                uploads =
                    NativeUploadState(
                        owner = owner,
                        sessionId = "sess-1",
                        receipts =
                            listOf(
                                NativeUploadReceipt(
                                    localId = "img-1",
                                    reference = "/cache/upload_abcdef12.png",
                                    imageMime = "image/png",
                                    imageDigest = digestA,
                                ),
                                NativeUploadReceipt(
                                    localId = "pdf-1",
                                    reference = "/cache/report_p1.png",
                                    imageMime = "image/png",
                                    imageDigest = digestB,
                                    mediaPaths = listOf("/cache/report_p1.png"),
                                ),
                                NativeUploadReceipt(
                                    localId = "aud-1",
                                    reference = "/cache/clip_01234567.mp3",
                                    imageMime = "audio/mpeg",
                                    imageDigest = digestC,
                                ),
                            ),
                    ),
            )
        val now = 1_000_000L
        val encoded = target.record("sess-1", checkpoint, "hi", now)
        assertNotNull("PDF and media receipts must not drop the real sent photo record", encoded)
        assertNotNull(target.liveSource(encoded!!, "img-1", now))
        assertNull(target.liveSource(encoded, "pdf-1", now))
        assertNull(target.liveSource(encoded, "aud-1", now))
    }

    @Test
    fun quickReplyPreservableRpcUsesExplicitPreAcceptanceAllowlistAndFailsClosed() =
        runBlocking {
            for (unknownCode in listOf(-32000, 4009, 5000, 5001, 5002, 5003, -32603, 4003)) {
                assertFalse(
                    "RPC code $unknownCode must fail closed",
                    isQuickReplyPreservableRpc(NativeGatewayRpcException(unknownCode, "unknown")),
                )
            }
            assertFalse(isQuickReplyPreservableRpc(NativeGatewayRpcException(4001, "")))
            assertFalse(isQuickReplyPreservableRpc(NativeGatewayRpcException(4001, "mystery_reason")))
            for (allowedCode in listOf(-32700, -32600, -32601, -32602, 4004)) {
                assertTrue(
                    "Pre-acceptance RPC code $allowedCode should remain preservable",
                    isQuickReplyPreservableRpc(NativeGatewayRpcException(allowedCode, "bad_request")),
                )
            }
            assertTrue(isQuickReplyPreservableRpc(NativeGatewayRpcException(4001, "session_busy")))
            // #1246: runtime_draining, overloaded, and admission_conflict must agree with NativeTurn and fail closed.
            for (uncertainReason in listOf("runtime_draining", "overloaded", "admission_conflict")) {
                val rpc = NativeGatewayRpcException(4001, uncertainReason)
                assertFalse("Reason $uncertainReason must stay unconfirmed", rpc.isDefinitePreAdmissionRejection())
                assertFalse("Reason $uncertainReason must not preserve editable draft", isQuickReplyPreservableRpc(rpc))
            }
            for (authCode in listOf(401, 403, 4401, 4403)) {
                val rpc = NativeGatewayRpcException(authCode, "")
                assertFalse("Auth code $authCode must not preserve editable draft", isQuickReplyPreservableRpc(rpc))
            }

            for (postSendCode in listOf(-32000, 4009, 5000, 5002, 5003)) {
                val nonceStore = QuickReplyNonceStore()
                val nonce = nonceStore.issue("acct-A", "https://srv.example.com/", "rose", "sess-1")
                val target = QuickReplyTarget("acct-A", "https://srv.example.com/", "rose", "sess-1", nonce, "tag", 10)
                var dispatched = false
                var preserved = false
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = "hello",
                        nonceStore = nonceStore,
                        activeScopeProvider = {
                            QuickReplyActiveScope("acct-A", "https://srv.example.com/", true, setOf("rose"))
                        },
                        sender = { _, _, _ ->
                            dispatched = true
                            throw NativeGatewayRpcException(postSendCode, "post_send_error")
                        },
                        wasSubmitDispatched = { dispatched },
                        onPreserveUnsentText = {
                            preserved = true
                            true
                        },
                    )
                assertTrue(outcome is QuickReplyOutcome.Failed)
                assertFalse("Code $postSendCode must not preserve unsent draft post-send", preserved)
                assertTrue((outcome as QuickReplyOutcome.Failed).reason.contains("未确认"))
            }
        }

    @Test
    fun externalContentAuthorityAndClipboardUriStripUserInfoAndRejectOwnProvider() {
        val own = "app.hermes.android.composer"
        assertNull(normalizedContentAuthority(null))
        assertNull(normalizedContentAuthority(""))
        assertNull(normalizedContentAuthority("user@"))
        assertNull(normalizedContentAuthority("user@   "))
        assertEquals(own, normalizedContentAuthority("user@$own"))
        assertFalse(isAllowedExternalContentAuthority(own, own))
        assertFalse(isAllowedExternalContentAuthority("user@$own", own))
        assertFalse(isAllowedExternalContentAuthority("user@APP.HERMES.ANDROID.COMPOSER", own))
        assertFalse(isAllowedExternalContentAuthority("user@", own))
        assertTrue(isAllowedExternalContentAuthority("user@com.example.photos", own))
        assertTrue(isSameProcessContentProvider(10123, 10123))
        assertFalse(isSameProcessContentProvider(10456, 10123))
        assertFalse(isSameProcessContentProvider(null, 10123))

        assertFalse(SmartPastePolicy.isSafeClipboardImageUri("content://user@/img.png", own))
        assertFalse(SmartPastePolicy.isSafeClipboardImageUri("content://#frag", own))
        assertFalse(SmartPastePolicy.isSafeClipboardImageUri("content://$own/selected/1", own))
        assertFalse(SmartPastePolicy.isSafeClipboardImageUri("content://user@$own/selected/1", own))
        assertTrue(SmartPastePolicy.isSafeClipboardImageUri("content://com.android.providers.media.documents/document/1", own))
    }
}
