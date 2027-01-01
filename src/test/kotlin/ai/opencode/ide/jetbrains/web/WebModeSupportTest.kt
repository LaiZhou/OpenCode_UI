package ai.opencode.ide.jetbrains.web

import ai.opencode.ide.jetbrains.api.ApiProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

class WebModeSupportTest {

    @Test
    fun v2WebUrlUsesAuthTokenAndNoLegacyDirectoryQuery() {
        val url = WebModeSupport.buildWebUrl("0.0.0.0", 4096, "/tmp/project", "p a:ss", ApiProtocol.V2)
        assertTrue(url.startsWith("http://127.0.0.1:4096/?auth_token="))
        assertFalse(url.contains("directory="))
        val rawToken = URI(url).rawQuery.substringAfter("auth_token=")
        val token = URLDecoder.decode(rawToken, "UTF-8")
        assertEquals("opencode:p a:ss", String(Base64.getDecoder().decode(token), Charsets.UTF_8))
    }

    @Test
    fun v1WebUrlKeepsLegacyDirectoryQuery() {
        val url = WebModeSupport.buildWebUrl("127.0.0.1", 4096, "/tmp/project", "secret", ApiProtocol.V1)
        assertTrue(url.startsWith("http://127.0.0.1:4096/?directory="))
        assertFalse(url.contains("auth_token="))
    }
}
