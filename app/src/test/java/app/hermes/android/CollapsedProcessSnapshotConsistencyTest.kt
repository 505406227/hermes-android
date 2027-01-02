package app.hermes.android

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CollapsedProcessSnapshotConsistencyTest {
    private fun toolPart(
        index: Int,
        name: String = "terminal",
        status: String = "completed",
        failed: Boolean = false,
    ): Part.Tool =
        Part.Tool(
            callId = "call-$index",
            name = name,
            status = status,
            preview = "cmd-$index",
            result = if (status == "started") "" else "ok-$index",
            durationMs = if (status == "started") 0L else 10L,
            failed = failed,
        )

    private fun approvalPart(
        id: String,
        resolved: String? = null,
    ): Part.Approval =
        Part.Approval(
            requestId = id,
            command = "echo $id",
            description = "approve $id",
            choices = listOf("allow", "deny"),
            resolved = resolved,
        )

    private fun liveTurn(
        admissionId: String = "adm-1394",
        parts: List<Part> = emptyList(),
        finished: Boolean = false,
    ): LiveTurn =
        LiveTurn().apply {
            native = NativeTurnStream(NativeCheckpoint("epoch-1394", 1L, admissionId)).apply { bind(admissionId, 1L) }
            this.parts = parts
            this.finished = finished
        }

    private fun userTimelineRow(
        serverId: Long = 10L,
        admissionId: String = "adm-1394",
    ): SubagentTimelineMessage =
        SubagentTimelineMessage(
            message =
                ChatMsg(
                    role = "user",
                    parts = listOf(Part.Text("开始执行")),
                    serverId = serverId,
                    nativeAdmissionId = admissionId,
                ),
            historyIndex = 0,
            admissionId = admissionId,
        )

    private fun storedToolRow(
        serverId: Long,
        callIndex: Int,
        historyIndex: Int,
        name: String = "terminal",
    ): SubagentTimelineMessage =
        SubagentTimelineMessage(
            message =
                ChatMsg(
                    role = "assistant",
                    parts = listOf(toolPart(callIndex, name = name).copy(serverMessageId = serverId)),
                    serverId = serverId,
                ),
            historyIndex = historyIndex,
        )

    @Test
    fun aFailedAttemptAndLaterCallsHaveOneGroupAndKeepTheirOwnDetails() {
        val parts = (0 until 9).map { toolPart(it, failed = it == 2) }
        val opened = mutableMapOf<String, Boolean>()
        val fold = buildLiveFoldedRow(emptyList(), buildLiveProcessShape(liveTurn(), parts), opened)
        val group = requireNotNull(fold.header(0))
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        assertEquals("执行过程 · 9 步中有 1 步失败", group.processSummaryText(zhRes, HermesLocale.ZH_CN))
        assertEquals("Process · 1 of 9 steps failed", group.processSummaryText(enRes, HermesLocale.EN))
        val ar = group.processSummaryText(arRes, HermesLocale.AR)
        assertTrue(ar.contains("خطوات فشلت"))
        assertEquals(listOf(1, 9), ar.filter(Char::isDigit).map(Char::digitToInt))
        assertEquals(2, ar.count { it == '\u2068' })
        assertEquals(2, ar.count { it == '\u2069' })
        assertFalse(fold.showsDetail(2))
        fold.toggle(group)
        for (index in parts.indices) assertTrue(fold.showsDetail(index))
        assertFalse(group.processSummaryText(enRes, HermesLocale.EN).contains("cmd-"))
    }

    @Test
    fun repeatedOrMissingCallIdsNeverInventAnAttemptCountOrHideAFailure() {
        val failed = toolPart(1, status = "failed")
        for (parts in listOf(
            listOf(failed, failed),
            listOf(toolPart(1), failed),
            listOf(failed, toolPart(1, name = "read_file")),
            listOf(failed.copy(callId = ""), toolPart(2)),
            listOf(failed.copy(callId = "msg:23", serverMessageId = 23L), toolPart(2)),
        )) {
            val shape = buildLiveProcessShape(liveTurn(), parts)
            val fold = buildLiveFoldedRow(emptyList(), shape, mutableMapOf())
            val group = requireNotNull(fold.header(0))
            assertEquals(
                "执行过程 · 有步骤未成功",
                group.processSummaryText(TestXmlResources.resourcesFor(HermesLocale.ZH_CN), HermesLocale.ZH_CN),
            )
            assertEquals(
                "Process · A step failed",
                group.processSummaryText(TestXmlResources.resourcesFor(HermesLocale.EN), HermesLocale.EN),
            )
            assertEquals(
                "التنفيذ · لم تنجح إحدى الخطوات",
                group.processSummaryText(TestXmlResources.resourcesFor(HermesLocale.AR), HermesLocale.AR),
            )
            fold.toggle(group)
            for (index in parts.indices) assertTrue(fold.showsDetail(index))
        }
    }

    @Test
    fun aLiveStatusCorrectionReplacesThatCallOnlyAndKeepsItsStoredDisclosure() {
        val history = listOf(userTimelineRow(), storedToolRow(11, 1, 1))
        val stored = buildStoredProcessSources(history, pending = null)
        val opened = mutableMapOf<String, Boolean>()
        val turn = liveTurn(parts = listOf(toolPart(2, status = "started")))

        fun rows() = buildStoredFoldedRows(stored, buildLiveProcessShape(turn, turn.parts), opened)

        fun header() = requireNotNull(rows()[1].header(0))

        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val initial = header()
        assertEquals("Process · 2 steps", initial.processSummaryText(enRes, HermesLocale.EN))
        rows()[1].toggle(initial)
        turn.toolCompleted("call-2", "terminal", 1.0, true, "private result")
        assertEquals("Process · 1 of 2 steps failed", header().processSummaryText(enRes, HermesLocale.EN))
        turn.parts += toolPart(3, status = "failed")
        assertEquals("Process · 2 of 3 steps failed", header().processSummaryText(enRes, HermesLocale.EN))
        turn.toolCompleted("call-2", "terminal", 1.0, false, "updated result")
        assertEquals("Process · 1 of 3 steps failed", header().processSummaryText(enRes, HermesLocale.EN))
        assertEquals(initial.key, header().key)
        assertTrue(rows()[1].showsDetail(0))
    }

    @Test
    fun aPausedOrDeclinedCallIsNotAFailureAndDelegatedStepsBelongToTheirOwnSection() {
        val parts =
            listOf(
                toolPart(1, status = "paused", failed = true),
                toolPart(2, status = "declined"),
                Part.Reasoning(0, "private reasoning", 0L, done = true),
                Part.Interim("working"),
            )
        val shape = buildLiveProcessShape(liveTurn(), parts)
        val delegated = ProcessStep(toolId = "child", failed = true, delegated = true)
        val child = ProcessSource("child", listOf(delegated))
        val failed = buildLiveProcessShape(liveTurn(), listOf(toolPart(3, status = "failed")))
        val cells = foldProcessRows(listOf(shape.source, child, failed.source), null)
        val initial = requireNotNull(buildLiveFoldedRow(emptyList(), shape, mutableMapOf()).header(0))
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        assertEquals("Process · 4 steps", initial.processSummaryText(enRes, HermesLocale.EN))
        assertEquals(
            "Process · 1 of 5 steps failed",
            requireNotNull(cells[0][0]).processSummaryText(enRes, HermesLocale.EN),
        )
        assertNull(cells[1][0])
        assertSame(cells[0][0], cells[2][0])
    }

    @Test
    fun growthFrom168To169AndShrinkAndEmptyKeepSnapshotMatchedAndSafe() {
        val opened = mutableMapOf<String, Boolean>()
        val tools168 = (0 until 168).map { toolPart(it) }
        val turn = liveTurn(parts = tools168)

        val snap168 =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = turn,
                projection = LivePartProjection(tools168, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val fold168 = requireNotNull(snap168.fold)
        assertTrue(fold168.matches(snap168.projection.parts))
        assertEquals(168, requireNotNull(fold168.header(0)).steps)
        assertFalse(fold168.showsDetail(167))

        // Stale fold accessed at out-of-bounds index 168 never throws and fails open (showsDetail = true).
        val tools169 = tools168 + toolPart(168)
        assertFalse(fold168.matches(tools169))
        assertNull(fold168.header(168))
        assertTrue(fold168.showsDetail(168))
        assertNull(fold168.header(-1))
        assertTrue(fold168.showsDetail(-1))
        assertTrue(fold168.isVisible(tools169))

        // Atomic 168 -> 169 snapshot stays fully aligned.
        turn.parts = tools169
        val snap169 =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = turn,
                projection = LivePartProjection(tools169, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val fold169 = requireNotNull(snap169.fold)
        assertTrue(fold169.matches(snap169.projection.parts))
        assertEquals(169, requireNotNull(fold169.header(0)).steps)
        assertFalse(fold169.showsDetail(168))

        // 0 -> 1 growth.
        val emptySnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = emptyList()),
                projection = LivePartProjection(emptyList(), emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val emptyFold = requireNotNull(emptySnap.fold)
        assertTrue(emptyFold.matches(emptyList()))
        assertTrue(emptyFold.isVisible())
        val onePart = listOf(toolPart(0))
        val oneSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = onePart),
                projection = LivePartProjection(onePart, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        assertTrue(requireNotNull(oneSnap.fold).matches(onePart))
        assertEquals(1, requireNotNull(oneSnap.fold?.header(0)).steps)

        // Shrink 169 -> 160 and 169 -> 0.
        val tools160 = tools169.take(160)
        val snap160 =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = tools160),
                projection = LivePartProjection(tools160, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        assertTrue(requireNotNull(snap160.fold).matches(tools160))
        assertEquals(160, requireNotNull(snap160.fold?.header(0)).steps)

        val snap0 =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = emptyList()),
                projection = LivePartProjection(emptyList(), emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        assertTrue(requireNotNull(snap0.fold).matches(emptyList()))
        assertTrue(requireNotNull(snap0.fold).isVisible())
    }

    @Test
    fun sameLengthContentSwapIsDetectedAndNeverHidesTextOrApproval() {
        val opened = mutableMapOf<String, Boolean>()
        val tools168 = (0 until 168).map { toolPart(it) }
        val toolSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = tools168),
                projection = LivePartProjection(tools168, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val toolFold = requireNotNull(toolSnap.fold)
        assertTrue(toolFold.matches(tools168))
        assertFalse(toolFold.showsDetail(167))

        // Swap index 167 from Tool -> Text while keeping length == 168.
        val swappedText = tools168.dropLast(1) + Part.Text("可见正文")
        assertFalse(toolFold.matches(swappedText))
        val textSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = swappedText),
                projection = LivePartProjection(swappedText, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val textFold = requireNotNull(textSnap.fold)
        assertTrue(textFold.matches(swappedText))
        assertTrue(textFold.showsDetail(167))
        assertEquals(167, requireNotNull(textFold.header(0)).steps)

        // Swap index 167 from Tool -> Approval while keeping length == 168.
        val swappedApproval = tools168.dropLast(1) + approvalPart("req-167")
        assertFalse(toolFold.matches(swappedApproval))
        val approvalSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = liveTurn(parts = swappedApproval),
                projection = LivePartProjection(swappedApproval, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val approvalFold = requireNotNull(approvalSnap.fold)
        assertTrue(approvalFold.matches(swappedApproval))
        assertTrue(approvalFold.showsDetail(167))
        assertEquals(167, requireNotNull(approvalFold.header(0)).steps)

        // Swap tool callId at the same length -> matches() must still catch the change.
        val swappedCallId = tools168.dropLast(1) + toolPart(999)
        assertFalse(toolFold.matches(swappedCallId))
    }

    @Test
    fun crossRowDisclosureAndOpenedToggleSurviveLiveGrowthAndHistoryReplacement() {
        val opened = mutableMapOf<String, Boolean>()
        val historyBefore = listOf(userTimelineRow(serverId = 10L), storedToolRow(serverId = 11L, callIndex = 0, historyIndex = 1))
        val liveParts1 = listOf(toolPart(1, status = "started"))
        val turn = liveTurn(parts = liveParts1)
        val storedSources = buildStoredProcessSources(historyBefore, turn.native)
        val liveShape1 = buildLiveProcessShape(turn, liveParts1)

        val storedRows1 = buildStoredFoldedRows(storedSources, liveShape1, opened)
        val liveSnap1 =
            buildLiveFoldedDisplaySnapshot(
                storedSources = storedSources,
                live = turn,
                projection = LivePartProjection(liveParts1, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val storedHeader = requireNotNull(storedRows1[1].header(0))
        assertEquals("user/row/10/process/0", storedHeader.key)
        assertEquals(2, storedHeader.steps)
        assertNull(requireNotNull(liveSnap1.fold).header(0))
        assertFalse(storedRows1[1].showsDetail(0))
        assertFalse(requireNotNull(liveSnap1.fold).showsDetail(0))

        // Toggle disclosure on the stored row header -> live row immediately sees opened == true.
        storedRows1[1].toggle(storedHeader)
        assertTrue(storedRows1[1].showsDetail(0))
        assertTrue(requireNotNull(liveSnap1.fold).showsDetail(0))

        // Grow live turn from 1 -> 2 parts: group key and opened state remain preserved.
        val liveParts2 = listOf(toolPart(1), toolPart(2, status = "started"))
        turn.parts = liveParts2
        val liveShape2 = buildLiveProcessShape(turn, liveParts2)
        val storedRows2 = buildStoredFoldedRows(storedSources, liveShape2, opened)
        val liveSnap2 =
            buildLiveFoldedDisplaySnapshot(
                storedSources = storedSources,
                live = turn,
                projection = LivePartProjection(liveParts2, emptyMap()),
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        val header2 = requireNotNull(storedRows2[1].header(0))
        assertEquals(storedHeader.key, header2.key)
        assertEquals(3, header2.steps)
        assertTrue(requireNotNull(liveSnap2.fold).showsDetail(0))
        assertTrue(requireNotNull(liveSnap2.fold).showsDetail(1))

        // Replace live turn with persisted history rows -> same key keeps disclosure open.
        val historyReplaced =
            historyBefore +
                listOf(
                    storedToolRow(serverId = 12L, callIndex = 1, historyIndex = 2),
                    storedToolRow(serverId = 13L, callIndex = 2, historyIndex = 3),
                )
        val replacedSources = buildStoredProcessSources(historyReplaced, pending = null)
        val replacedRows = buildStoredFoldedRows(replacedSources, liveShape = null, opened = opened)
        val replacedHeader = requireNotNull(replacedRows[1].header(0))
        assertEquals(storedHeader.key, replacedHeader.key)
        assertEquals(3, replacedHeader.steps)
        assertTrue(replacedRows[1].showsDetail(0))
        assertTrue(replacedRows[2].showsDetail(0))
        assertTrue(replacedRows[3].showsDetail(0))
    }

    @Test
    fun expandedAndPartialModesAndNullLiveReturnNullFoldWhilePreservingSourceIndex() {
        val opened = mutableMapOf<String, Boolean>()
        val original = listOf(toolPart(0), toolPart(1, name = "web_search"), Part.Text("回答"))
        val matched = mapOf("call-0" to toolPart(0).copy(serverMessageId = 11L))
        val projection = LivePartProjection(original, matched)

        assertEquals(listOf(original[1], original[2]), projection.parts)
        assertEquals(1, projection.sourceIndex(0))
        assertEquals(2, projection.sourceIndex(1))
        assertSame(original[1], original[projection.sourceIndex(0)])
        assertSame(original[2], original[projection.sourceIndex(1)])

        val turn = liveTurn(parts = original)
        val expandedSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = turn,
                projection = projection,
                mode = TranscriptDisplayMode.Expanded,
                opened = opened,
            )
        assertNull(expandedSnap.fold)
        assertSame(projection, expandedSnap.projection)

        val partialSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = turn,
                projection = projection,
                mode = TranscriptDisplayMode.Partial,
                opened = opened,
            )
        assertNull(partialSnap.fold)
        assertSame(projection, partialSnap.projection)

        val nullLiveSnap =
            buildLiveFoldedDisplaySnapshot(
                storedSources = emptyList(),
                live = null,
                projection = projection,
                mode = TranscriptDisplayMode.Collapsed,
                opened = opened,
            )
        assertNull(nullLiveSnap.fold)
        assertNotNull(nullLiveSnap.projection)
    }

    @Test
    fun liveProcessShapeIgnoresTextDeltasAndDetectsStatusFailedAndTargetChanges() {
        val opened = mutableMapOf<String, Boolean>()
        val tools168 = (0 until 168).map { toolPart(it) }
        val turn = liveTurn(parts = tools168 + Part.Text("a"))

        // Text deltas inside an existing Part.Text preserve structural equality and hashCode.
        val shapeBeforeDelta = buildLiveProcessShape(turn, tools168 + Part.Text("a"))
        val shapeAfterDelta = buildLiveProcessShape(turn, tools168 + Part.Text("abcdef"))
        assertEquals(shapeBeforeDelta, shapeAfterDelta)
        assertEquals(shapeBeforeDelta.hashCode(), shapeAfterDelta.hashCode())

        // Status transition (running -> completed) updates live activity and LiveProcessShape.
        val running = listOf(toolPart(0, status = "started"))
        val completed = listOf(toolPart(0, status = "completed"))
        val shapeRunning = buildLiveProcessShape(turn, running)
        val shapeCompleted = buildLiveProcessShape(turn, completed)
        assertEquals("正在执行命令", shapeRunning.activity)
        assertEquals("等待回复", shapeCompleted.activity)
        assertNotEquals(shapeRunning, shapeCompleted)

        // Same-length failed flag and ToolTarget changes must change LiveProcessShape and fail matches().
        val baseTool = toolPart(0, name = "terminal", status = "completed", failed = false)
        val baseParts = listOf(baseTool)
        val baseShape = buildLiveProcessShape(turn, baseParts)
        val baseFold = buildLiveFoldedRow(emptyList(), baseShape, opened)
        assertTrue(baseFold.matches(baseParts))

        val variants =
            listOf(
                baseTool.copy(failed = true),
                baseTool.copy(name = "read_file"),
                baseTool.copy(device = ToolDevice.Phone),
                baseTool.copy(device = ToolDevice.User),
                baseTool.copy(serverMessageId = 42L),
                baseTool.copy(deviceTurn = "epoch-1394:adm-1394:1"),
            )
        for (variant in variants) {
            val variantParts = listOf(variant)
            assertNotEquals(baseShape, buildLiveProcessShape(turn, variantParts))
            assertFalse(baseFold.matches(variantParts))
        }
    }

    @Test
    fun snapshotDerivedStateStaysAtomicOn168To169AndReusesFoldOnTextDelta() {
        val opened = mutableMapOf<String, Boolean>()
        val tools168 = (0 until 168).map { toolPart(it) }
        val turn = liveTurn(parts = tools168)
        var foldRecomputeCount = 0

        val projection = derivedStateOf { LivePartProjection(turn.parts, emptyMap()) }
        val liveShapeState =
            derivedStateOf(structuralEqualityPolicy()) {
                buildLiveProcessShape(turn, projection.value.parts)
            }
        val liveFoldState =
            derivedStateOf {
                foldRecomputeCount++
                buildLiveFoldedRow(emptyList(), liveShapeState.value, opened)
            }
        val liveSnapshot =
            derivedStateOf {
                LiveFoldedDisplaySnapshot(
                    projection = projection.value,
                    fold = liveFoldState.value,
                )
            }

        val snap168 = liveSnapshot.value
        val fold168 = requireNotNull(snap168.fold)
        assertEquals(168, snap168.projection.parts.size)
        assertTrue(fold168.matches(snap168.projection.parts))
        assertEquals(168, requireNotNull(fold168.header(0)).steps)
        assertEquals(1, foldRecomputeCount)

        Snapshot.withMutableSnapshot {
            turn.parts = tools168 + toolPart(168)
        }
        Snapshot.sendApplyNotifications()
        val snap169 = liveSnapshot.value
        val fold169 = requireNotNull(snap169.fold)
        assertEquals(169, snap169.projection.parts.size)
        assertTrue(fold169.matches(snap169.projection.parts))
        assertEquals(169, requireNotNull(fold169.header(0)).steps)
        assertEquals(2, foldRecomputeCount)

        Snapshot.withMutableSnapshot {
            turn.appendText("alpha", newSegment = true)
        }
        Snapshot.sendApplyNotifications()
        val snapTextStart = liveSnapshot.value
        val foldTextStart = requireNotNull(snapTextStart.fold)
        assertEquals(170, snapTextStart.projection.parts.size)
        assertTrue(foldTextStart.matches(snapTextStart.projection.parts))
        assertEquals(3, foldRecomputeCount)

        Snapshot.withMutableSnapshot {
            turn.appendText(" beta")
        }
        Snapshot.sendApplyNotifications()
        val snapTextDelta = liveSnapshot.value
        assertEquals("alpha beta", (snapTextDelta.projection.parts.last() as Part.Text).text)
        assertSame(foldTextStart, snapTextDelta.fold)
        assertTrue(requireNotNull(snapTextDelta.fold).matches(snapTextDelta.projection.parts))
        assertEquals(3, foldRecomputeCount)
    }
}
