package app.hermes.android

import org.junit.Assert.*
import org.junit.Test

class ScreenGuidePlanTest {
    @Test fun privateSiblingsAndSplitCodesBlockTheWholePageBeforeSorting() {
        for (labels in listOf(
            listOf("验证码", "123456"), listOf("Reset password", "123456"),
            listOf("付款", "交易密码", "123456"), listOf("token", "API key"),
            listOf("1", "2", "3", "4", "5", "6"),
        )) {
            assertTrue(privateGuidePage(labels.asSequence()))
        }
        assertFalse(privateGuidePage(sequenceOf("商城", "蓝莓")))
    }

    @Test fun navigationAndFinalCommitAreDifferent() {
        assertTrue(mayClickGuideLabel("规格"))
        for (label in listOf("发送", "确认支付", "保存", "删除", "验证码", "Sign in", "Delete")) {
            assertFalse(mayClickGuideLabel(label))
        }
    }
}
