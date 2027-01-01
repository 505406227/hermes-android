package app.hermes.android

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryInteractionsTest {
    private fun receipt(
        path: String = "/work/result.csv",
        row: Long = 9L,
        size: Long = 3L,
    ) = Part.Tool(
        "call",
        "write_file",
        "completed",
        "",
        """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":$size}""",
        1L,
        false,
        serverMessageId = row,
    )

    private fun entry(
        tool: Part.Tool = receipt(),
        profile: String = "rose",
        session: String = "s1",
    ) = requireNotNull(ServerDelivery.from(tool)?.artifact(profile, session, "预算", 1L))

    @Test
    fun matchingReplyRequiresItsProfileSessionReceiptVersionAndOriginalProof() {
        val reply = entry()
        val stamped = reply.copy(writeDigest = "d".repeat(64), kept = true, sessionTitle = "更名", timestampMs = 2L)
        assertTrue(stamped.sameDeliveryAs(reply))
        assertTrue(stamped.sameDeliveryAs(stamped))
        val fresh = stamped.copy(indexOwner = "replacement")
        assertFalse(fresh.sameDeliveryAs(reply))
        assertFalse(stamped.sameDeliveryAs(fresh))
        assertFalse(fresh.sameDeliveryAs(fresh.copy(indexOwner = "third-owner")))
        assertTrue(fresh.sameDeliveryAs(reply.copy(indexOwner = fresh.indexOwner)))
        assertFalse(reply.sameDeliveryAs(stamped))
        for (other in listOf(
            entry(profile = "lily"),
            entry(session = "s2"),
            entry(receipt(row = 10L)),
            entry(receipt("/work/sub/result.csv")),
            entry(receipt(size = 4L)),
            stamped.copy(writeDigest = "b".repeat(64)),
            stamped.copy(title = "else.csv"),
        )) {
            assertFalse(stamped.sameDeliveryAs(other))
        }
    }

    @Test
    fun aNewOwnerCannotAdoptAnEarlierSaveReceiptOrPickerResult() {
        val original = entry()
        val previous = original.saveOwner("fixture")
        assertEquals("fixture:delivery:${original.id}:${original.messageId}", previous)
        val replacement = original.copy(indexOwner = "new-owner")
        val current = replacement.saveOwner("fixture")
        assertFalse(previous == current)
        assertFalse(current == replacement.saveOwner("another-account"))
        assertFalse(current == original.copy(indexOwner = "third-owner").saveOwner("fixture"))
        assertFalse(original.saveOwner("fixture", delivery = false) == replacement.saveOwner("fixture", delivery = false))

        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val old = DocumentSaveJournal(prefs, previous)
        val ticket = old.begin()
        assertTrue(old.finish(ticket, complete = false))
        val renewed = DocumentSaveJournal(prefs, current)
        assertNull(renewed.pending())
        assertFalse(renewed.acknowledge(ticket))
        val next = renewed.begin()
        assertTrue(renewed.finish(next, complete = true))
        assertEquals(ticket, DocumentSaveJournal(prefs, previous).pending())

        val result = PendingDelivery(previous, byteArrayOf(1), { true }, null)
        assertTrue(result.allowed(previous))
        assertFalse(result.allowed(current))
        val saved = result.access { current }
        assertFalse(saved())
        assertTrue(old.acknowledge(ticket))
    }

    @Test
    fun linkedFileUsesTheVerifiedToolEvenIfItsLaterAnswerArrivesFirst() =
        runTest {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val index = ArtifactDiscoveryTracker(prefs, "fixture")
            val scope = ArtifactSession("fixture", "https://localhost", "rose", "s1")

            fun answer(id: Long) =
                ChatMsg(
                    "assistant",
                    listOf(Part.Text("[预算](/api/fs/download?path=/work/result.csv&session_id=s1)")),
                    sentAt = id,
                    serverId = id,
                )
            val weak = index.observe(scope, "", listOf(answer(10))) { true }.single()
            assertEquals(ArtifactSourceKind.API_FILE_URL, weak.latest.sourceKind)
            val proof = index.recordVerifiedTools(scope, "", listOf(receipt())).single()
            assertFalse(index.setDismissed(weak, true))
            assertEquals(9L, proof.latest.messageId)
            assertEquals(ArtifactSourceKind.TOOL_OUTPUT, proof.latest.sourceKind)
            assertTrue(index.observe(scope, "", listOf(answer(10), answer(11))) { true }.isEmpty())
            assertSame(proof, index.get(scope, weak.slug))
            assertTrue(index.recordVerifiedTools(scope, "", listOf(receipt(row = 8L))).isEmpty())
            assertTrue(index.setDismissed(proof, true))
            val fresh = index.recordVerifiedTools(scope, "", listOf(receipt(row = 12L))).single()
            assertTrue(fresh.isCardVisible)
            assertEquals(12L, fresh.latest.messageId)
            assertSame(fresh, index.get(scope, weak.slug))
        }

    @Test
    fun previewAndEditorRequireTheSameMessageAndBytesEvenWhenTheSizeMatches() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val row = receipt(SAMPLE_FILE)
                val card = entry(row)
                val edition = f.tracker.recordVerifiedTools(f.source, "合成", listOf(row)).single()
                val original = SessionMessage("tool", row.result, serverId = 9L, toolName = "write_file")
                f.message = ExpandedMessageResult.Loaded(original)
                var allowed = true
                val stamped = card.copy(writeDigest = phoneTextDigest("old"))
                val actions = f.fromLibrary(stamped) { allowed }
                // Neither stat nor a new workspace read may grant itself an attachment pin.
                assertTrue(runCatching { actions.locate(edition) {} }.isFailure)
                assertEquals(0, f.server.requestCount)
                assertEquals("old", f.readDelivery(stamped, "old").decodeToString())

                suspend fun preview(
                    files: WorkspaceFileOperations,
                    body: String,
                ): WorkspaceDocument {
                    f.botDocument(body)
                    return files.preview(files.locate(edition) {}, {})
                }
                assertTrue(runCatching { preview(actions, "bad") }.isFailure)
                assertEquals("old", preview(actions, "old").draft)
                val sameRow = f.fromLibrary(card) { allowed }
                assertTrue(runCatching { preview(sameRow, "new") }.isFailure)
                val before = f.server.requestCount
                f.message = ExpandedMessageResult.Loaded(original.copy(serverId = 10L))
                assertTrue(runCatching { actions.locate(edition) {} }.isFailure)
                f.message = ExpandedMessageResult.Loaded(original)
                val other = f.fromLibrary(entry(row, profile = "lily")) { true }
                assertTrue(runCatching { other.locate(edition) {} }.isFailure)
                allowed = false
                assertTrue(runCatching { actions.locate(edition) {} }.isFailure)
                assertEquals(before, f.server.requestCount)
                val requests = f.requests()
                assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/api/files" })
                assertEquals(1, requests.count { it.requestUrl!!.encodedPath == "/api/fs/download" })
                assertTrue(
                    requests.all {
                        val url = requireNotNull(it.requestUrl)
                        it.method == "GET" && (url.encodedPath == "/api/files" || url.queryParameter("session_id") == "s1")
                    },
                )
            }
        }

    @Test
    fun csvAndTabSeparatedValuesPreserveQuotedDataWithinTheTableBudget() {
        val csv = "\uFEFF项目,价格\r\n\"住宿,海边\",\"1,000\"\r\n\"a\"\"b\",\"1\n2\"\r\n"
        val preview = textDeliveryPreview(csv.encodeToByteArray(), "text/csv")
        assertFalse(preview.partial)
        val table = requireNotNull(preview.table)
        assertEquals(2, table.rows.size)
        assertEquals(
            "住宿,海边",
            table.rows
                .first()
                .first()
                .single()
                .text,
        )
        assertEquals(
            "1,000",
            table.rows
                .first()
                .last()
                .single()
                .text,
        )
        assertEquals(
            "a\"b",
            table.rows
                .last()
                .first()
                .single()
                .text,
        )
        assertEquals(
            "1\n2",
            table.rows
                .last()
                .last()
                .single()
                .text,
        )
        val tsv = "项目\t价格\n住宿\t300"
        assertEquals(
            "300",
            requireNotNull(textDeliveryPreview(tsv.encodeToByteArray(), "text/tab-separated-values").table)
                .rows
                .single()
                .last()
                .single()
                .text,
        )
        val emptyCells = "\t指标\t值\r\n一\t二\t\r\n"
        val edges = textDeliveryPreview(emptyCells.encodeToByteArray(), "text/tab-separated-values")
        assertEquals(emptyCells, edges.text)
        val edgeTable = requireNotNull(edges.table)
        assertEquals(
            "",
            edgeTable.header
                .first()
                .single()
                .text,
        )
        assertEquals(
            "",
            edgeTable.rows
                .single()
                .last()
                .single()
                .text,
        )
        val privateBody = "\t/home/user/report.txt\n"
        val cleaned = textDeliveryPreview(privateBody.encodeToByteArray(), "text/plain").text
        assertTrue(cleaned.startsWith('\t') && cleaned.endsWith('\n'))
        assertFalse(cleaned.contains("report.txt"))
        for (input in listOf("x,y\nbad", "a,\"b", "a,b\n".repeat(65), List(25) { "x" }.joinToString(","))) {
            val plain = textDeliveryPreview(input.encodeToByteArray(), "text/csv")
            assertEquals(input, plain.text)
            assertNull(plain.table)
        }
    }

    @Test
    fun partialTextBinaryAndUnsupportedFormatsNeverPretendToBeCompleteTables() {
        val whole = "a".repeat(MAX_LIBRARY_PAYLOAD_CHARS - 1) + "🍋"
        val preview = textDeliveryPreview(whole.encodeToByteArray(), "text/csv")
        assertTrue(preview.partial)
        assertNull(preview.table)
        assertFalse(preview.text.last().isHighSurrogate())
        for (input in listOf(byteArrayOf(-1), byteArrayOf(0, 1, 2))) {
            assertTrue(runCatching { textDeliveryPreview(input, "text/plain") }.isFailure)
        }
        for (extension in listOf("pdf", "docx", "xlsx", "pptx")) {
            assertFalse(requireNotNull(entry(receipt("/work/sample.$extension")).deliveryReference()).hasLibraryPreview)
        }
        assertTrue(requireNotNull(entry().deliveryReference()).hasLibraryPreview)
        assertFalse(requireNotNull(entry(receipt(size = MAX_COMPOSER_ATTACHMENT_BYTES + 1L)).deliveryReference()).hasLibraryPreview)
    }

    @Test
    fun reportPreviewBudgetIsIndependentOfTheDraftTransferCap() {
        for (size in listOf(MAX_COMPOSER_ATTACHMENT_BYTES + 1L, MAX_REPORT_SOURCE_BYTES)) {
            val report = entry(receipt("/work/notes.md", size = size))
            val reference = requireNotNull(report.deliveryReference())
            assertTrue(reference.large && reference.canStage)
            assertTrue(reference.canPreviewReport && reference.hasLibraryPreview)
            assertTrue(reference.canEditPreview)
            assertNull(report.transferContent())
            val plain = requireNotNull(entry(receipt("/work/notes.txt", size = size)).deliveryReference())
            assertFalse(plain.hasLibraryPreview)
            assertFalse(plain.canEditPreview)
        }
        val tooLarge = entry(receipt("/work/notes.md", size = MAX_REPORT_SOURCE_BYTES + 1L))
        val reference = requireNotNull(tooLarge.deliveryReference())
        assertFalse(reference.canPreviewReport)
        assertFalse(reference.canEditPreview)
        assertFalse(reference.hasLibraryPreview)
        assertTrue(reference.canStage)
        assertNull(tooLarge.transferContent())
    }

    @Test
    fun onlyReceiptBoundMediaCanDeferSizeAndTheAttachmentCapStillApplies() {
        val tool =
            Part.Tool(
                "call",
                "image_generate",
                "completed",
                "",
                """{"success":true,"image":"/work/images/result.png"}""",
                1L,
                false,
                serverMessageId = 9L,
            )
        val image = entry(tool)
        assertFalse(image.autoPreview(NetworkEnvironment(kind = RouteKind.WIFI, metered = false)))
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        assertTrue(LibraryArtifactIndex(prefs, "fixture").recordDeliveries(listOf(image)))
        val restored = LibraryArtifactIndex(prefs, "fixture").all().single()
        assertTrue(restored.sameDeliveryAs(image))
        val transfer = requireNotNull(image.transferContent())
        assertEquals(transfer, restored.transferContent())
        for (invalid in listOf(
            image.copy(messageId = 10L),
            image.copy(id = "other"),
            image.copy(subtitle = "MEDIA:/work/images/result.png"),
            image.copy(sessionTitle = "file:///private/secret"),
            image.copy(kind = LibraryArtifactKind.TEXT),
            image.copy(payloadText = image.payloadText + ":MEDIA:foo"),
            image.copy(payloadText = "MEDIA:/work/images/result.png"),
            image.copy(payloadText = image.payloadText.replace("media:0:", "media:1:")),
        )) {
            assertNull(sanitizeLibraryArtifactForDisplay(invalid))
            assertNull(invalid.transferContent())
        }
        val bytes = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 1)
        assertEquals(bytes.size.toLong(), transfer.verifiedSize(bytes))
        assertTrue(runCatching { transfer.verifiedSize(byteArrayOf(-1, -40, -1)) }.isFailure)
        assertTrue(runCatching { transfer.verifiedSize(bytes.copyOf(MAX_COMPOSER_ATTACHMENT_BYTES + 1)) }.isFailure)
        assertTrue(runCatching { LibraryTransferContent(image.title, "image/png").verifiedSize(bytes) }.isFailure)
        val namedFile = requireNotNull(entry(receipt("/work/result.png")).transferContent())
        assertTrue(runCatching { namedFile.verifiedSize(bytes) }.isFailure)
    }

    @Test
    fun thumbnailBudgetDefersUnknownMeteredAndBlockedNetworks() {
        val item = entry(receipt("/work/photo.png", size = 512L * 1024))
        val wifi = NetworkEnvironment(kind = RouteKind.WIFI, metered = false)
        assertTrue(item.autoPreview(wifi))
        assertTrue(item.autoPreview(null))
        for (network in listOf(
            NetworkEnvironment(),
            wifi.copy(metered = true),
            wifi.copy(blocked = true),
            wifi.copy(kind = RouteKind.NONE),
        )) {
            assertFalse(item.autoPreview(network))
        }
        assertFalse(entry(receipt("/work/photo.png", size = 512L * 1024 + 1L)).autoPreview(wifi))
    }

    @Test
    fun aNewGrantCannotFinishAnOldChooserOrChangeItsAccount() {
        val document = entry().copy(id = "x", kind = LibraryArtifactKind.TEXT, payloadText = "计划", title = "正文")
        val grants = DeliveryRevocations()

        fun actions(account: String) =
            LibraryActions(
                owner = account,
                canRead = { true },
                jump = { error("no jump") },
                setKept = { _, _ -> false },
                dismiss = { false },
                undo = { false },
                downloadable = { false },
                download = { error("no download") },
                capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
            )
        val owner = actions("one")

        fun draft() = LibraryDraft(document, requireNotNull(document.transferContent()), owner)
        val first = draft()
        assertTrue(first.available(owner))
        assertFalse(first.available(actions("other")))
        grants.revoke(document.profile, document.sessionId)
        assertFalse(first.available(owner))
        val second = draft()
        assertTrue(second.available(owner))
        grants.revoke(document.profile)
        assertFalse(second.available(owner))
        val third = draft()
        grants.reset()
        assertFalse(third.available(owner))
    }

    @Test
    fun editedLargeAndSmallDeliveriesRevokeDirectTransferAndInFlightCaptures() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val report = entry(receipt("/work/report.md", row = 15L, size = MAX_REPORT_SOURCE_BYTES))
                val small = entry(receipt("/work/notes.md", row = 16L, size = 12L))
                val reportRef = requireNotNull(report.deliveryReference())
                assertTrue(reportRef.large && reportRef.canPreviewReport && reportRef.canEditPreview)
                assertNull(report.transferContent())
                assertFalse(requireNotNull(small.deliveryReference()).large)

                val grants = DeliveryRevocations()
                var allowed = true
                var edited = false
                val actions =
                    LibraryActions(
                        owner = "fixture",
                        canRead = { allowed && (it == report || it == small) },
                        jump = { error("no jump") },
                        setKept = { _, _ -> false },
                        dismiss = { false },
                        undo = { false },
                        downloadable = { item -> !requireNotNull(item.deliveryReference()).large && allowed && !edited },
                        download = {
                            check(!edited) { "edited original must not download" }
                            byteArrayOf(1, 2, 3)
                        },
                        deliveries = f.delivery,
                        editor = { item ->
                            if (item == report || item == small) LibraryFileLink(edited, { allowed }) { allowed } else null
                        },
                        capture = { profile, sid -> grants.capture(profile, setOf(sid)) },
                    )

                val inFlightReportTransfer = actions.captureItem(report, transfer = true)
                val reportPreviewGrant = actions.captureItem(report, transfer = false)
                val pendingSave =
                    PendingDelivery(report.saveOwner("fixture"), byteArrayOf(1), inFlightReportTransfer, null)
                        .access { report.saveOwner("fixture") }
                val smallDraft = LibraryDraft(small, requireNotNull(small.transferContent()), actions)
                assertTrue(inFlightReportTransfer())
                assertTrue(reportPreviewGrant())
                assertTrue(pendingSave())
                assertTrue(smallDraft.available(actions))
                assertTrue(actions.downloadable(small))

                edited = true
                assertFalse(inFlightReportTransfer())
                assertFalse(pendingSave())
                assertFalse(actions.captureItem(report, transfer = true)())
                assertFalse(actions.captureItem(small, transfer = true)())
                assertFalse(smallDraft.available(actions))
                assertFalse(actions.downloadable(small))
                assertTrue(runCatching { actions.download(small) }.isFailure)
                assertTrue(reportPreviewGrant())
                grants.revoke(report.profile, report.sessionId)
                assertFalse(reportPreviewGrant())
            }
        }

    @Test
    fun pendingDraftStateHonorsRevocationAndIdentityClear() {
        val item = entry().copy(id = "p1", kind = LibraryArtifactKind.TEXT, payloadText = "正文", title = "草稿")
        var allowed = true
        val actions =
            LibraryActions(
                owner = "fixture",
                canRead = { allowed && it == item },
                jump = {},
                setKept = { _, _ -> false },
                dismiss = { false },
                undo = { false },
                downloadable = { false },
                download = { error("no download") },
                capture = { _, _ -> { allowed } },
            )
        val pending = LibraryPendingDraftState(actions.canRead)
        val first = LibraryDraft(item, requireNotNull(item.transferContent()), actions)
        assertTrue(pending.requestForward(first))
        assertTrue(pending.hasPendingDraft)
        val second = LibraryDraft(item, requireNotNull(item.transferContent()), actions)
        assertTrue(pending.requestForward(second))
        pending.clearPendingDraft(first)
        assertSame(second, pending.pendingDraft)
        allowed = false
        assertFalse(pending.requestForward(LibraryDraft(item, requireNotNull(item.transferContent()), actions)))
        assertSame(second, pending.pendingDraft)
        pending.clearPendingDraft(second)
        assertNull(pending.pendingDraft)
    }

    @Test
    fun routeRootLibraryArtifactDistinguishesGroupRoomMissingRoomAndPrivateItem() {
        val groupSource = LibraryGroupSource(eventId = "evt-1", sequence = 3L, memberId = "rose")
        val groupItem = entry().copy(group = groupSource)
        val room =
            HostedGroupRoom(
                profile = "rose",
                id = "room-1",
                name = "Team",
                members = listOf(HostedGroupMember("rose")),
                created = true,
                updatedAt = 1L,
            )
        val openedRooms = mutableListOf<HostedGroupRoom>()
        val requestedEvents = mutableListOf<GroupEventLocation>()
        var reveals = 0
        val workspaceOpens = mutableListOf<Triple<String, Long?, String>>()

        routeRootLibraryArtifact(
            item = groupItem,
            roomFor = { room },
            openGroup = { openedRooms += it },
            requestGroupEvent = { requestedEvents += it },
            revealDestinationChat = { reveals++ },
            openWorkspaceSession = { id, rowId, profile -> workspaceOpens += Triple(id, rowId, profile) },
        )
        assertEquals(listOf(room), openedRooms)
        assertEquals(listOf(GroupEventLocation(room.key, "evt-1")), requestedEvents)
        assertEquals(1, reveals)
        assertTrue(workspaceOpens.isEmpty())

        // Missing room for group artifact does nothing and never falls through to private session open.
        routeRootLibraryArtifact(
            item = groupItem,
            roomFor = { null },
            openGroup = { openedRooms += it },
            requestGroupEvent = { requestedEvents += it },
            revealDestinationChat = { reveals++ },
            openWorkspaceSession = { id, rowId, profile -> workspaceOpens += Triple(id, rowId, profile) },
        )
        assertEquals(1, openedRooms.size)
        assertEquals(1, reveals)
        assertTrue(workspaceOpens.isEmpty())

        // Private artifact opens workspace session with exact sessionId, messageId, and profile.
        val privateItem = entry()
        routeRootLibraryArtifact(
            item = privateItem,
            roomFor = { room },
            openGroup = { openedRooms += it },
            requestGroupEvent = { requestedEvents += it },
            revealDestinationChat = { reveals++ },
            openWorkspaceSession = { id, rowId, profile -> workspaceOpens += Triple(id, rowId, profile) },
        )
        assertEquals(
            listOf(Triple(privateItem.sessionId, privateItem.messageId, privateItem.profile)),
            workspaceOpens,
        )
        assertEquals(1, reveals)
    }
}
