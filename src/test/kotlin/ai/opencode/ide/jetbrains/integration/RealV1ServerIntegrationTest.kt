package ai.opencode.ide.jetbrains.integration

import ai.opencode.ide.jetbrains.api.ApiProtocol
import ai.opencode.ide.jetbrains.api.OpenCodeApiClient
import ai.opencode.ide.jetbrains.util.PortFinder
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.junit.Assume
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression coverage against a real archived V1 binary. Set OPENCODE_V1_BINARY to enable.
 */
class RealV1ServerIntegrationTest : BasePlatformTestCase() {

    private var process: Process? = null
    private var tempHome: File? = null
    private var port: Int = 0
    private val password = "testsecret"

    override fun setUp() {
        super.setUp()
        val binary = System.getenv("OPENCODE_V1_BINARY")
        Assume.assumeTrue("OPENCODE_V1_BINARY not set; skipping real V1 regression", !binary.isNullOrBlank())
        val exe = File(binary ?: "")
        Assume.assumeTrue("OPENCODE_V1_BINARY is not executable", exe.exists() && exe.canExecute())

        port = PortFinder.findAvailablePort()
        val home = File(System.getProperty("java.io.tmpdir"), "ocui-real-v1-" + System.nanoTime())
        home.mkdirs()
        tempHome = home
        File(home, ".config/opencode").mkdirs()
        File(home, ".local/share").mkdirs()
        File(home, ".cache").mkdirs()

        val projectDir = File(project.basePath ?: home.absolutePath)
        projectDir.mkdirs()
        val pb = ProcessBuilder(exe.absolutePath, "serve", "--hostname", "127.0.0.1", "--port", "$port")
        pb.directory(projectDir)
        pb.redirectErrorStream(true)
        pb.environment().apply {
            put("HOME", home.absolutePath)
            put("XDG_CONFIG_HOME", File(home, ".config").absolutePath)
            put("XDG_DATA_HOME", File(home, ".local/share").absolutePath)
            put("XDG_CACHE_HOME", File(home, ".cache").absolutePath)
            remove("OPENCODE_CONFIG")
            remove("OPENCODE_CONFIG_CONTENT")
            remove("OPENCODE_PASSWORD")
            put("OPENCODE_SERVER_PASSWORD", password)
        }
        process = pb.start()
        Thread {
            try {
                process?.inputStream?.bufferedReader()?.use { it.forEachLine { line -> println("[RealV1] $line") } }
            } catch (_: Exception) {
            }
        }.start()
        assertTrue(
            "V1 server failed to start on port $port",
            PortFinder.waitForPort(port, "127.0.0.1", 15000, true)
        )
    }

    override fun tearDown() {
        try {
            process?.destroy()
            if (process?.isAlive == true) process?.destroyForcibly()
            tempHome?.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testV1ProtocolDetectionSessionsAndSse() {
        val directory = project.basePath ?: "."
        val client = OpenCodeApiClient("127.0.0.1", port, "opencode", password)
        val sessions = client.getSessions(directory)
        assertNotNull(sessions)
        assertEquals(ApiProtocol.V1, client.cachedProtocolOrNull())

        val connected = CountDownLatch(1)
        val listener = client.createEventListener(directory, {}, {}, { connected.countDown() })
        try {
            listener.connect()
            assertTrue("V1 SSE did not connect", connected.await(5, TimeUnit.SECONDS))
        } finally {
            listener.disconnect()
        }
    }
}
