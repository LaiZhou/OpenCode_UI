package ai.opencode.ide.jetbrains.integration

import ai.opencode.ide.jetbrains.OpenCodeService
import ai.opencode.ide.jetbrains.api.ApiProtocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end plugin logic test for V2 event envelopes and patch-based diffs using the fake
 * V2 server. Verifies that execution.* turn boundaries, step message IDs and FileDiff.Info
 * patches flow through OpenCodeService/SessionManager into the IDE diff viewer.
 */
class OpenCodeV2LogicTest {

    @Before
    fun setUp() {
        OpenCodeService.DEBOUNCE_MS = 0L
    }

    @After
    fun tearDown() {
    }

    @Test
    fun testV2TurnProducesDiffFromPatch() {
        val tempDir = System.getProperty("java.io.tmpdir")
        val server = FakeOpenCodeV2Server(0, tempDir)
        server.start()
        val runner = TestRunner(server.activePort)
        try {
            runner.openCodeService.invokeLater = { r -> r.run() }

            Thread.sleep(500)
            runner.resetState()

            // V2 execution events omit their location. A shared server's event for another
            // project's session (s9) must be rejected by the service's ownership check.
            server.broadcastV2("""{"id":"evt-0","type":"session.execution.started","data":{"sessionID":"s9"}}""")
            Thread.sleep(250)
            assertEquals(0, runner.sessionManager.getCurrentTurnNumber())

            // Use the same service flow as V1: busy -> file edit -> message id -> idle.
            // V2 server-wide events require the plugin's project location.
            server.broadcastV2("""{"id":"evt-1","type":"session.execution.started","location":{"directory":"$tempDir"},"data":{"sessionID":"s1"}}""")
            Thread.sleep(100)
            runner.sessionManager.simulateServerEdited("mock-change.txt")
            server.broadcastV2("""{"id":"evt-2","type":"session.step.started","location":{"directory":"$tempDir"},"data":{"sessionID":"s1","assistantMessageID":"msg-1","agent":"build","model":{"providerID":"mock","id":"mock"},"started":1}}""")
            server.broadcastV2("""{"id":"evt-3","type":"session.step.ended","location":{"directory":"$tempDir"},"data":{"sessionID":"s1","assistantMessageID":"msg-1","finish":"stop","cost":0,"tokens":{"input":0,"output":0,"reasoning":0,"cache":{"read":0,"write":0}}}}""")
            server.broadcastV2("""{"id":"evt-4","type":"session.execution.succeeded","data":{"sessionID":"s1"}}""")

            runner.waitForDiffs(1)
            assertEquals(1, runner.sessionManager.getCurrentTurnNumber())
            val shown = runner.mockDiffViewer.shownDiffs.lastOrNull()
            assertTrue(shown != null && shown.isNotEmpty())
            val diff = shown!!.first()
            assertEquals("mock-change.txt", diff.file)
            assertEquals("line1\nold line\nline3\n", diff.beforeContent)
            assertEquals("line1\nnew line\nline3\n", diff.diff.after)
            assertTrue(server.requestedUris.any { it == "/api/session/s1/diff" })
        } finally {
            server.stop()
        }
    }
}
