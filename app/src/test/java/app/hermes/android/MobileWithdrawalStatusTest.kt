package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileWithdrawalStatusTest {
    @Test
    fun withdrawalAndTemporaryCleanupReportConnectorWaitsWithoutBlamingTheNetwork() {
        val cases =
            listOf(
                MobileConnectorRequestException(429, "private") to "请求过于频繁",
                ApiException("private", 429) to "请求过于频繁",
                ServiceReadDeferred(ServiceIssue.RATE_LIMITED, null) to "请求过于频繁",
                MobileConnectorBusyException("private", retryAfterMs = 1L) to "服务暂时繁忙",
                ApiException("private", 503, retryAfterHeader = "2") to "服务暂时繁忙",
                ServiceReadDeferred(ServiceIssue.SERVER, null) to "服务暂时繁忙",
            )
        for ((error, reason) in cases) {
            val stopped = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Stopped, error)
            val temporary = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Temporary, error)
            assertTrue(stopped.contains("此 Bot 的本机接收已停用"))
            assertTrue(stopped.contains("服务器撤销尚未确认"))
            assertFalse(stopped.contains("临时登记"))
            assertTrue(temporary.contains("临时登记尚未确认撤销"))
            assertTrue(temporary.contains("原有共享文件夹未受影响"))
            assertFalse(temporary.contains("已停用"))
            for (text in listOf(stopped, temporary)) {
                assertTrue(text.contains(reason))
                assertTrue(text.contains("手动重试确认"))
                assertFalse(text.contains("网络") || text.contains("联网") || text.contains("private"))
            }
        }
    }

    @Test
    fun missingOrInvalidRetryAfterDoesNotInventAWaitOrADisconnection() {
        val unavailable =
            listOf(
                MobileConnectorBusyException(),
                MobileConnectorBusyException(retryAfterMs = 0L),
                ApiException("private", 503, retryAfterHeader = "0"),
                ApiException("private", 503, retryAfterHeader = "invalid"),
                ApiException("private", 503, retryAfterHeader = "Wed, 21 Oct 2015 07:28:00 GMT"),
            )
        for (error in unavailable) {
            val text = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Stopped, error)
            assertTrue(text.contains("服务暂时不可用"))
            assertFalse(text.contains("繁忙") || text.contains("网络") || text.contains("联网"))
        }
    }

    @Test
    fun accessErrorsLeaveTheDeviceStateAndServerConfirmationSeparate() {
        val login = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Stopped, MobileDeviceTokenRequiredException())
        val denied = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Temporary, MobileDeviceTokenRejectedException())
        assertTrue(login.contains("本机接收已停用") && login.contains("重新登录"))
        assertTrue(denied.contains("无权操作服务器登记") && denied.contains("共享文件夹未受影响"))
        val unknown = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Unconfirmed, IllegalStateException("private"))
        assertFalse(unknown.contains("已停用") || unknown.contains("private"))
        assertTrue(unknown.contains("手动撤销"))
        val confirmed = formatMobileWithdrawalFailureStatus(MobileWithdrawalState.Confirmed, IllegalStateException("private"))
        assertTrue(confirmed.contains("服务器已确认撤销") && confirmed.contains("检查本机授权"))
        assertFalse(confirmed.contains("重试确认"))
    }
}
