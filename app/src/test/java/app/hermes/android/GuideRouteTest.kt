package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class GuideRouteTest {
    @Test fun legacyBridgeNeedsOneVerifiedBotAndAnAbsentBridgeIsUnsupported() {
        val legacy = JSONObject().put("device_bridge", true)
        assertEquals(GuideRouteStatus.Ready, PhoneProtocol.read(legacy).route(onlyProfile = true))
        assertEquals(
            GuideRouteStatus.Ambiguous,
            PhoneProtocol.read(legacy).route(onlyProfile = false),
        )
        val scoped = legacy.put("device_bridge_profiles", true)
        assertEquals(GuideRouteStatus.Ready, PhoneProtocol.read(scoped).route(onlyProfile = false))
        assertEquals(
            GuideRouteStatus.Unsupported,
            PhoneProtocol.read(JSONObject()).route(onlyProfile = true),
        )
    }

    @Test fun networkFailureDoesNotDeclareAnUnsupportedOrUnauthorizedService() {
        assertEquals(GuideRouteStatus.Offline, phoneRouteFailure(IOException()))
        assertEquals(GuideRouteStatus.Offline, phoneRouteFailure(ApiException("", httpCode = 503)))
        assertEquals(GuideRouteStatus.Denied, phoneRouteFailure(ApiException("", httpCode = 403)))
        assertEquals(
            GuideRouteStatus.Denied,
            phoneRouteFailure(NativeGatewayRpcException(4403, "forbidden")),
        )
        assertEquals(
            GuideRouteStatus.Reselect,
            phoneRouteFailure(NativeGatewayRpcException(4003, "profile_mismatch")),
        )
        assertEquals(
            GuideRouteStatus.Unsupported,
            phoneRouteFailure(NativeGatewayRpcException(-32601, "method_not_found")),
        )
        assertThrows(CancellationException::class.java) {
            phoneRouteFailure(CancellationException())
        }
    }
}
