package app.hermes.android

import org.junit.Assert.*
import org.junit.Test

class ProcessSummaryTest {
    private val tool = Part.Tool("id", "terminal", "running", "private command", "private result", 0L, false)

    @Test fun foldedActivityOnlyUsesKnownOperationsAndNeverTheirContent() {
        assertEquals("正在执行命令", liveProcessLabel(listOf(tool)))
        assertEquals("正在使用工具", liveProcessLabel(listOf(tool.copy(name = "private extension"))))
        assertEquals("思考中", liveProcessLabel(listOf(Part.Reasoning(1, "private text", 0L, false))))
        assertEquals("等待回复", liveProcessLabel(listOf(Part.Interim("private note"))))
        assertNull(liveProcessLabel(listOf(tool, Part.Text("正文"))))
        assertNull(liveProcessLabel(emptyList()))
    }
}
