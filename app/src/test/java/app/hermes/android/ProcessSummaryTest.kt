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
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertEquals("Running command", localizeLiveProcessLabel("正在执行命令", enRes))
        assertEquals("Using tool", localizeLiveProcessLabel("正在使用工具", enRes))
        assertEquals("Thinking", localizeLiveProcessLabel("思考中", enRes))
        assertEquals("Waiting for reply", localizeLiveProcessLabel("等待回复", enRes))
        assertEquals("Custom status", localizeLiveProcessLabel("Custom status", enRes))
        assertEquals("جارٍ تنفيذ أمر", localizeLiveProcessLabel("正在执行命令", arRes))
        assertEquals("جارٍ استخدام أداة", localizeLiveProcessLabel("正在使用工具", arRes))
        assertEquals("جارٍ التفكير", localizeLiveProcessLabel("思考中", arRes))
        assertEquals("بانتظار الرد", localizeLiveProcessLabel("等待回复", arRes))
        assertEquals("正在执行命令", localizeLiveProcessLabel("正在执行命令", zhRes))
        assertEquals("思考中", localizeLiveProcessLabel("思考中", zhRes))
        assertEquals("等待回复", localizeLiveProcessLabel("等待回复", zhRes))
    }
}
