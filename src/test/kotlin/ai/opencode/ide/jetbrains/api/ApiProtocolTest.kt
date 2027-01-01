package ai.opencode.ide.jetbrains.api

import org.junit.Assert.assertEquals
import org.junit.Test

class ApiProtocolTest {

    @Test
    fun resolvesV2ForReleaseAndDevBuilds() {
        assertEquals(ApiProtocol.V2, ApiProtocol.fromCliVersion("opencode v2.5.1\n"))
        assertEquals(ApiProtocol.V2, ApiProtocol.fromCliVersion("opencode v3.0.0"))
        assertEquals(ApiProtocol.V2, ApiProtocol.fromCliVersion("opencode v0.0.0-dev-1466"))
    }

    @Test
    fun resolvesV1ForLegacyVersions() {
        assertEquals(ApiProtocol.V1, ApiProtocol.fromCliVersion("opencode 0.15.18"))
        assertEquals(ApiProtocol.V1, ApiProtocol.fromCliVersion("opencode v1.9.0"))
        assertEquals(ApiProtocol.V1, ApiProtocol.fromCliVersion(""))
    }
}
