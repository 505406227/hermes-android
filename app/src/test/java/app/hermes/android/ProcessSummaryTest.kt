package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun localizeLiveProcessLabelTranslatesKnownActivityLabelsForEnglishAndArabic() {
        assertEquals("Running command", localizeLiveProcessLabel("正在执行命令", HermesLocale.EN))
        assertEquals("Using tool", localizeLiveProcessLabel("正在使用工具", HermesLocale.EN))
        assertEquals("Thinking", localizeLiveProcessLabel("思考中", HermesLocale.EN))
        assertEquals("Waiting for reply", localizeLiveProcessLabel("等待回复", HermesLocale.EN))
        assertEquals("Custom status", localizeLiveProcessLabel("Custom status", HermesLocale.EN))
        assertEquals("جارٍ تنفيذ أمر", localizeLiveProcessLabel("正在执行命令", HermesLocale.AR))
        assertEquals("جارٍ استخدام أداة", localizeLiveProcessLabel("正在使用工具", HermesLocale.AR))
        assertEquals("جارٍ التفكير", localizeLiveProcessLabel("思考中", HermesLocale.AR))
        assertEquals("بانتظار الرد", localizeLiveProcessLabel("等待回复", HermesLocale.AR))
        assertEquals("正在执行命令", localizeLiveProcessLabel("正在执行命令", HermesLocale.ZH_CN))
        assertEquals("思考中", localizeLiveProcessLabel("思考中", HermesLocale.ZH_CN))
        assertEquals("等待回复", localizeLiveProcessLabel("等待回复", HermesLocale.ZH_CN))
    }
}
