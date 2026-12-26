package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class GuideRouteTest {
    @Test fun preV111BridgeRequiresUpgradeAndAnAbsentBridgeIsUnsupported() {
        val legacy = JSONObject().put("device_bridge", true)
        assertEquals(GuideRouteStatus.UpgradeRequired, PhoneProtocol.read(legacy).route())
        val v108Scoped =
            JSONObject()
                .put("device_bridge", true)
                .put("device_bridge_profiles", true)
                .put("device_bridge_connections", true)
        assertEquals(GuideRouteStatus.UpgradeRequired, PhoneProtocol.read(v108Scoped).route())
        val v111 =
            JSONObject()
                .put("device_bridge", true)
                .put("device_bridge_profiles", true)
                .put("device_bridge_connections", true)
                .put("device_bridge_allowlist", true)
        assertEquals(GuideRouteStatus.Ready, PhoneProtocol.read(v111).route())
        assertEquals(
            GuideRouteStatus.Unsupported,
            PhoneProtocol.read(JSONObject()).route(),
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
