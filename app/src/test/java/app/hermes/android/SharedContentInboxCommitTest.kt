package app.hermes.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import app.hermes.android.DeliveryPersistenceTest.Device
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedContentInboxCommitTest {
    @get:Rule val files = TemporaryFolder()

    private val image = ComposerAttachment("image", "photo.jpg", "image/jpeg", 23L)
    private val batch = SharedContentBatch("share", listOf(image), "随图文字")

    private fun Device.prefs() = getSharedPreferences("inbox", Context.MODE_PRIVATE)

    private fun Device.inbox(scope: CoroutineScope) = SharedContentInbox(this, prefs(), scope)

    private fun Device.restored(scope: CoroutineScope) = reboot().inbox(scope)

    private fun source(): Device =
        Device(files.newFolder()).also { device ->
            val initial = SharedContentLedger(listOf(batch)).record(batch.id)
            check(
                device
                    .prefs()
                    .edit()
                    .putString(SHARED_INBOX, initial.encode())
                    .commit(),
            )
        }

    @Test fun destinationUsesOnlyTheSignedInAccountOnThisServer() {
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val server = "https://work.example:8443/".toHttpUrl()
        val account = AuthAccountInfo(true, "阿兰", "a@example.test", "alice", server.host)
        assertEquals("本机", formatShareAccount(phoneOrigin, "device-home", account, zhCtx))
        assertEquals("账号 阿兰（a@example.test） · https://work.example:8443", formatShareAccount(server, "alice", account, zhCtx))
        assertEquals("账号 bob · https://work.example:8443", formatShareAccount(server, "bob", account, zhCtx))
        val expected = "账号 alice · https://work.example:8443"
        assertEquals(expected, formatShareAccount(server, "alice", null, zhCtx))
        assertEquals(expected, formatShareAccount(server, "alice", account.copy(serverHost = "elsewhere.example"), zhCtx))
        assertEquals(expected, formatShareAccount(server, "alice", account.copy(authenticated = false), zhCtx))
        val opaqueId = "6bda705d-7740-4a9a-8310-521775f378e6"
        assertEquals("账号 6bda705d…78e6 · https://work.example:8443", formatShareAccount(server, opaqueId, null, zhCtx))
        val named = account.copy(subject = opaqueId)
        assertEquals("账号 阿兰（a@example.test） · https://work.example:8443", formatShareAccount(server, opaqueId, named, zhCtx))
    }

    @Test fun destinationDisambiguatesMatchingNamesWithoutUnsafeMetadata() {
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val site = "https://work.example".toHttpUrl()
        val account = AuthAccountInfo(true, "سلمى", "a@example.test", "alice", site.host)

        fun label(info: AuthAccountInfo) = formatShareAccount(site, info.subject, info, zhCtx)

        assertEquals("账号 سلمى（a@example.test） · https://work.example", label(account))
        val other = account.copy(subject = "bob", email = "b@example.test")
        assertEquals("账号 سلمى（b@example.test） · https://work.example", label(other))
        assertEquals("账号 a@example.test · https://work.example", label(account.copy(displayName = null)))
        for (control in listOf("\n", "\r", "\u2028", "\u202e", "\u2067")) {
            val unsafe = "a" + control + "b"
            assertEquals("账号 a@example.test · https://work.example", label(account.copy(displayName = unsafe)))
            assertEquals("账号 سلمى · https://work.example", label(account.copy(email = unsafe + "@example.test")))
            assertEquals("账号未确认 · https://work.example", formatShareAccount(site, unsafe, null, zhCtx))
            assertEquals("账号 سلمى（a@example.test） · https://work.example", label(account.copy(subject = unsafe)))
        }
    }

    @Test fun accountAndSessionLabelsIsolateEveryFieldAndRespectTheActiveLogin() {
        val site = "https://work.example:8443".toHttpUrl()
        val account = AuthAccountInfo(true, "سلمى", "a@example.test", "alice", site.host)
        val ar = HermesLocale.AR
        val en = HermesLocale.EN
        val arCtx = TestXmlResources.contextFor(ar)
        val enCtx = TestXmlResources.contextFor(en)
        assertEquals("هذا الجهاز", formatShareAccount(phoneOrigin, null, account, arCtx, ar))
        assertEquals("هذا الجهاز · الروبوت \u2068alpha\u2069", ar.questionDestination("هذا الجهاز", "alpha", arCtx))
        assertEquals("This device · Bot alpha", en.questionDestination("This device", "alpha", enCtx))
        assertEquals("This device", formatShareAccount(phoneOrigin, null, account, enCtx, en))
        assertEquals("Account سلمى (a@example.test) · https://work.example:8443", formatShareAccount(site, "alice", account, enCtx, en))
        val origin = "\u2068https://work.example:8443\u2069"
        assertEquals(
            "الحساب \u2068سلمى\u2069 (\u2068a@example.test\u2069) · $origin",
            formatShareAccount(site, "alice", account, arCtx, ar),
        )
        assertEquals("الحساب \u2068bob\u2069 · $origin", formatShareAccount(site, "bob", account, arCtx, ar))
        assertEquals("لم يتم التحقق من الحساب · $origin", formatShareAccount(site, null, account, arCtx, ar))
        assertEquals("\u2068سلمى\u2069 · \u2068…445566\u2069", formatShareChoiceSubtitle("سلمى", "secret-445566", true, ar))
        assertEquals("\u2068سلمى\u2069", formatShareChoiceSubtitle("سلمى", "secret-445566", false, ar))
    }

    @Test fun messagesCoverAllShareErrorsWithoutShowingPrivatePathsOrChangingUserText() {
        val chinese = Regex("[一-鿿]")
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)
        val arCtx = TestXmlResources.contextFor(HermesLocale.AR)
        for (message in ShareText.entries) {
            assertFalse(message.localized(zhCtx, HermesLocale.ZH_CN).isBlank())
            for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
                val label = message.localized(TestXmlResources.contextFor(locale), locale)
                assertTrue(label.isNotBlank())
                assertFalse(chinese.containsMatchIn(label))
            }
        }
        assertEquals(ShareText.SPACE, sharedAttachmentFailure(java.io.IOException("/private/photo.jpg ENOSPC")))
        assertEquals(ShareText.FILE_READ, sharedAttachmentFailure(java.io.IOException("/private/photo.jpg")))
        assertEquals(ShareText.DUPLICATE.localized(enCtx, HermesLocale.EN), batch.versionNotice(enCtx, listOf(image), HermesLocale.EN))
        assertEquals(
            ShareText.VERSIONS.localized(arCtx, HermesLocale.AR),
            batch.versionNotice(arCtx, listOf(image.copy(id = "other")), HermesLocale.AR),
        )
        assertEquals("随图文字", batch.text)
    }

    @Test fun partialImportsRetainFactsAcrossReopenAndLocaleChanges() {
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)
        val arCtx = TestXmlResources.contextFor(HermesLocale.AR)
        val skipped =
            SkippedAttachments(2, linkedSetOf(sharedAttachmentFailure(SecurityException()), sharedAttachmentFailure(AttachmentTooLarge())))
        val partial = batch.copy(skipped = skipped)
        val old = batch.copy(importNotice = "1 个附件未加入")
        val ledger = SharedContentLedger(listOf(partial, old))
        val restored = SharedContentLedger.decode(ledger.encode())
        assertEquals(ledger, restored)
        val saved = restored.batches.first()
        assertTrue(saved.importMessage(zhCtx, HermesLocale.ZH_CN)!!.contains("2 个附件"))
        assertTrue(saved.importMessage(enCtx, HermesLocale.EN)!!.contains("permission"))
        assertTrue(saved.importMessage(arCtx, HermesLocale.AR)!!.contains("أصغر"))
        assertEquals(old.importNotice, old.importMessage(zhCtx, HermesLocale.ZH_CN))
        assertEquals(ShareText.MISSING.localized(enCtx, HermesLocale.EN), old.importMessage(enCtx, HermesLocale.EN))
        assertEquals(ShareText.MISSING.localized(arCtx, HermesLocale.AR), old.importMessage(arCtx, HermesLocale.AR))
    }

    @Test fun anUnreadableLoginLedgerReportsToTheOpenAccountWithoutDeliveringToIt() =
        runBlocking {
            val source = source()
            val original = source.inbox(this)
            val target = Device(files.newFolder()).inbox(this)
            source
                .prefs()
                .edit()
                .putString(SHARED_INBOX, "{")
                .apply()
            val intent =
                object : Intent() {
                    override fun getAction() = Intent.ACTION_SEND
                }
            assertTrue(original.receive(intent, "unreadable"))
            assertEquals(ShareText.READ, original.loginNotice(null)?.message)
            target.acceptUnassigned(original, "A")
            assertEquals(ShareText.READ, target.notice)
            assertNull(original.incomingNotice)
            assertNull(original.loginNotice(null))
            assertTrue(target.batches.isEmpty())
            assertFalse(source.prefs().contains("recipient:share"))
            assertEquals("{", source.prefs().getString(SHARED_INBOX, null))
            assertNull(original.loginNotice(target))
            assertTrue(
                requireNotNull(target.notice)
                    .localized(TestXmlResources.contextFor(HermesLocale.EN), HermesLocale.EN)
                    .contains("pending"),
            )
            assertTrue(
                requireNotNull(target.notice)
                    .localized(TestXmlResources.contextFor(HermesLocale.AR), HermesLocale.AR)
                    .contains("المشاركات"),
            )
            val restarted = source.inbox(this)
            assertEquals(ShareText.READ, restarted.loginNotice(null)?.message)
            target.dismissNotice()
            target.acceptUnassigned(restarted, "A")
            assertEquals(ShareText.READ, target.notice)
        }

    @Test fun failedDestinationCannotConsumeAnAttachmentEvenAfterRetryAndAccountSwitch() =
        runBlocking {
            val source = source()
            val first = Device(files.newFolder())
            val second = Device(files.newFolder())
            val original = source.inbox(this)
            val target = first.inbox(this)
            first.failures = 10
            repeat(2) {
                target.acceptUnassigned(original, "A")
                assertFalse(first.prefs().contains("received:share"))
                assertTrue(target.batches.isEmpty())
                assertEquals(listOf(batch), source.restored(this).batches)
            }
            first.failures = 0
            first
                .prefs()
                .edit()
                .putString("other", "saved")
                .apply()
            assertTrue(first.restored(this).batches.isEmpty())
            val reopened = source.restored(this)
            second.inbox(this).acceptUnassigned(reopened, "B")
            assertTrue(second.restored(this).batches.isEmpty())
            target.acceptUnassigned(reopened, "A")
            assertEquals(listOf(batch), first.restored(this).batches)
            assertTrue(source.restored(this).batches.isEmpty())
        }

    @Test fun failedInitialBindingDoesNotDeliverToAnotherLoginOrClaimDurability() =
        runBlocking {
            val source = source()
            val first = Device(files.newFolder()).inbox(this)
            val other = Device(files.newFolder()).inbox(this)
            source.failures = 2
            first.acceptUnassigned(source.inbox(this), "A")
            assertNotNull(first.notice)
            assertFalse(source.reboot().prefs().contains("recipient:share"))
            val pendingRevision = source.prefs().getString("delivery-revision", null)
            assertNotNull(pendingRevision)
            assertTrue(first.batches.isEmpty())
            other.acceptUnassigned(source.inbox(this), "B")
            assertTrue(other.batches.isEmpty())
            assertEquals(listOf(batch), source.restored(this).batches)
            var confirmed = false
            source.onCommitted = {
                val saved = source.reboot().prefs()
                confirmed = saved.getString("recipient:share", null) == "A" && saved.getString("delivery-revision", null) != pendingRevision
            }
            first.acceptUnassigned(source.inbox(this), "A")
            assertTrue(confirmed)
            assertEquals(listOf(batch), first.batches)
        }

    @Test fun rejectedFirstCommitRetriesOwnershipBeforeCopyingAndSurvivesColdLogin() =
        runBlocking {
            val source = source()
            val target = Device(files.newFolder())
            val other = Device(files.newFolder()).inbox(this)
            source.failures = 1
            target.failures = 1
            target.inbox(this).acceptUnassigned(source.inbox(this), "A")
            assertEquals("A", source.reboot().prefs().getString("recipient:share", null))
            val cold = source.restored(this)
            other.acceptUnassigned(cold, "B")
            assertTrue(other.batches.isEmpty())
            target.inbox(this).acceptUnassigned(cold, "A")
            assertEquals(listOf(batch), target.restored(this).batches)
        }

    @Test fun anotherLoginCanOnlyCreateASeparateQuestionWhileTheFirstBindIsPending() =
        runBlocking {
            val source = Device(files.newFolder())
            val original = source.inbox(this)
            val first = Device(files.newFolder()).inbox(this)
            val second = Device(files.newFolder()).inbox(this)
            assertTrue(original.saveFirstQuestion(null, "甲的问题"))
            val question = requireNotNull(original.firstQuestion)
            source.failures = 2
            first.acceptUnassigned(original, "A")
            val reopened = source.inbox(this)
            assertNull(reopened.firstQuestion)
            assertFalse(reopened.saveFirstQuestion(question, "乙的问题"))
            assertFalse(reopened.removeFirstQuestion(question))
            assertTrue(reopened.saveFirstQuestion(null, "乙的问题"))
            val cold = source.restored(this)
            second.acceptUnassigned(cold, "B")
            first.acceptUnassigned(cold, "A")
            assertEquals("甲的问题", first.firstQuestion?.text)
            assertEquals("乙的问题", second.firstQuestion?.text)
        }

    @Test fun secondItemDoesNotChangeAccountsWhenTheFirstTransferFails() =
        runBlocking {
            for (failBinding in listOf(true, false)) {
                val source = source()
                val first = Device(files.newFolder())
                val second = Device(files.newFolder())
                val original = source.inbox(this)
                assertTrue(original.saveFirstQuestion(null, "同一次登录的第二项"))
                val all = original.batches
                if (failBinding) source.failures = 2 else first.failures = 1
                first.inbox(this).acceptUnassigned(original, "A")
                assertEquals(0, original.unassignedCount)
                second.inbox(this).acceptUnassigned(source.inbox(this), "B")
                assertTrue(second.restored(this).batches.isEmpty())
                first.inbox(this).acceptUnassigned(source.inbox(this), "A")
                assertEquals(all, first.restored(this).batches)
                assertTrue(source.restored(this).batches.isEmpty())
            }
        }

    @Test fun retryAfterSourceCleanupFailureDoesNotResurrectAConsumedShare() =
        runBlocking {
            val source = source()
            val destination = Device(files.newFolder())
            val original = source.inbox(this)
            val target = destination.inbox(this)
            destination.onCommitted = { source.failures = 1 }
            target.acceptUnassigned(original, "A")
            assertEquals(listOf(batch), target.batches)
            assertEquals(listOf(batch), original.batches)
            assertNull(original.incomingNotice)
            assertEquals(ShareText.CLEANUP, target.notice)
            assertEquals("A", source.prefs().getString("recipient:share", null))
            assertTrue(target.discard(batch.id))
            target.acceptUnassigned(original, "A")
            assertTrue(source.restored(this).batches.isEmpty())
            assertTrue(destination.restored(this).batches.isEmpty())
            assertFalse(destination.prefs().contains("received:share"))
        }

    @Test fun rejectedEditAndDiscardRemainRetryableAfterUnrelatedWrites() =
        runBlocking {
            val source = source()
            val inbox = source.inbox(this)
            assertTrue(inbox.saveFirstQuestion(null, "原稿"))
            val before = requireNotNull(inbox.firstQuestion)
            source.failures = 1
            assertFalse(inbox.saveFirstQuestion(before, "未保存"))
            assertNull(inbox.incomingNotice)
            assertEquals(before, source.inbox(this).firstQuestion)
            source.failures = 1
            assertFalse(inbox.discard(batch.id))
            source
                .prefs()
                .edit()
                .putString("other", "saved")
                .apply()
            val restored = source.restored(this)
            assertEquals(before, restored.firstQuestion)
            assertEquals(setOf(image.id), sharedAttachmentIds(source.prefs().all))
            assertEquals(listOf(batch, before), restored.batches)
            assertTrue(inbox.saveFirstQuestion(before, "重试"))
            assertTrue(inbox.discard(batch.id))
            val saved = requireNotNull(inbox.firstQuestion)
            source.failures = 1
            assertFalse(inbox.removeFirstQuestion(saved))
            assertEquals("重试", source.restored(this).firstQuestion?.text)
            assertTrue(inbox.removeFirstQuestion(saved))
            assertNull(source.restored(this).firstQuestion)
        }

    @Test fun failedImportCanRetryTheSameDeliveryIdExactlyOnce() =
        runBlocking {
            val phone = Device(files.newFolder())
            val inbox = phone.inbox(this)
            val textDescription =
                object : ClipDescription("text", arrayOf("text/plain")) {
                    override fun hasMimeType(mimeType: String): Boolean = mimeType == "text/plain"
                }
            val textClip =
                object : ClipData(textDescription, ClipData.Item("文字")) {
                    override fun getDescription(): ClipDescription = textDescription
                }
            val intent =
                object : Intent() {
                    override fun getClipData(): ClipData = textClip

                    override fun getAction() = Intent.ACTION_SEND

                    override fun getCharSequenceExtra(name: String): CharSequence? = if (name == Intent.EXTRA_TEXT) "文字" else null
                }

            suspend fun deliver() {
                assertTrue(inbox.receive(intent, "id"))
                withTimeout(3_000) { while (inbox.importing) delay(1) }
            }

            phone.failures = 1
            deliver()
            val old = requireNotNull(inbox.incomingNotice)
            assertEquals(inbox.notice, old.message)
            assertEquals(ShareText.IMPORT_SAVE, old.message)
            assertTrue(old.message.localized(TestXmlResources.contextFor(HermesLocale.EN), HermesLocale.EN).contains("storage"))
            assertTrue(old.message.localized(TestXmlResources.contextFor(HermesLocale.AR), HermesLocale.AR).contains("التخزين"))
            val current = Device(files.newFolder()).also { it.failures = 1 }.inbox(this)
            assertFalse(current.saveFirstQuestion(null, "问题"))
            assertNull(inbox.loginNotice(current))
            current.dismissNotice()
            assertTrue(inbox.loginNotice(current) === old)
            assertFalse(old.message.localized(TestXmlResources.contextFor(HermesLocale.ZH_CN), HermesLocale.ZH_CN).contains("文字"))
            phone.failures = 1
            assertFalse(inbox.saveFirstQuestion(null, "独立问题"))
            assertTrue(inbox.incomingNotice === old)
            assertFalse(SharedContentLedger.read(phone.prefs()).handled("id"))
            phone
                .prefs()
                .edit()
                .putString("other", "saved")
                .apply()
            assertTrue(phone.restored(this).batches.isEmpty())
            phone.failures = 1
            deliver()
            inbox.dismissIncomingNotice(old)
            val newer = requireNotNull(inbox.incomingNotice)
            inbox.dismissIncomingNotice(newer)
            assertNull(inbox.notice)
            phone.failures = 1
            deliver()
            assertNotNull(inbox.incomingNotice)
            repeat(2) { deliver() }
            assertNull(inbox.notice)
            assertNull(inbox.incomingNotice)
            assertEquals(
                "文字",
                phone
                    .restored(this)
                    .batches
                    .single()
                    .text,
            )
        }
}
