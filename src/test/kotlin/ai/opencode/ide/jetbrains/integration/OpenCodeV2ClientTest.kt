package ai.opencode.ide.jetbrains.integration

import ai.opencode.ide.jetbrains.api.ApiProtocol
import ai.opencode.ide.jetbrains.api.OpenCodeApiClient
import ai.opencode.ide.jetbrains.api.models.MessagePartUpdatedEvent
import ai.opencode.ide.jetbrains.api.models.OpenCodeEvent
import ai.opencode.ide.jetbrains.api.models.SessionStatusEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OpenCodeV2ClientTest {

    @Test
    fun detectsV2AndMapsAllEndpoints() {
        val projectDir = File(System.getProperty("java.io.tmpdir"), "ocui-v2-api-test").absolutePath
        File(projectDir).mkdirs()
        val server = FakeOpenCodeV2Server(0, projectDir)
        server.start()
        val client = OpenCodeApiClient("127.0.0.1", server.activePort, "opencode", "testsecret")
        try {
            val sessions = client.getSessions(projectDir)
            assertEquals(ApiProtocol.V2, client.cachedProtocolOrNull())
            assertEquals(listOf("s1", "s2"), sessions.map { it.id })
            assertEquals(projectDir, sessions.first().directory)
            assertEquals("s1", sessions.last().parentID)

            val statuses = client.getSessionStatuses(projectDir)
            assertEquals(1, statuses.size)
            assertEquals("s2", statuses.first().sessionID)
            assertTrue(statuses.first().status.isBusy())
            assertEquals("s2", client.findBusySession(projectDir)?.sessionID)

            val child = client.getSession("s2", projectDir)
            assertNotNull(child)
            assertEquals("s1", child?.parentID)
            assertEquals("Child", child?.title)

            val tail = client.getSessionTailState("s1", projectDir)
            assertNotNull(tail)
            assertEquals("msg-final", tail?.messageId)
            assertTrue(tail?.completed == true)
            assertEquals(0, tail?.runningTools)
            assertEquals("stop", tail?.finishReason)
            assertEquals(29L, tail?.completedAt)

            val diffs = client.getSessionDiff("s1", projectDir, "assistant-msg-id")
            assertEquals(1, diffs.size)
            assertEquals("mock-change.txt", diffs.first().file)
            assertEquals("line1\nold line\nline3\n", diffs.first().before)
            assertEquals("line1\nnew line\nline3\n", diffs.first().after)
            assertTrue(server.requestedUris.any { it == "/api/session/s1/diff" })
            assertFalse(server.requestedUris.any { it.contains("/session/s1/diff?") })

            // V2 has no append-prompt HTTP endpoint; the client must report failure instead of
            // pretending the request worked.
            assertFalse(client.tuiAppendPrompt("@file "))
        } finally {
            server.stop()
        }
    }

    @Test
    fun translatesV2EventsAndFiltersOtherProjectLocations() {
        val projectDir = File(System.getProperty("java.io.tmpdir"), "ocui-v2-events-test").absolutePath
        File(projectDir).mkdirs()
        val server = FakeOpenCodeV2Server(0, projectDir)
        server.start()
        val client = OpenCodeApiClient("127.0.0.1", server.activePort, "opencode", "testsecret")
        val events = CopyOnWriteArrayList<OpenCodeEvent>()
        val connected = CountDownLatch(1)
        val listener = client.createEventListener(projectDir, { events.add(it) }, {}, { connected.countDown() })
        try {
            listener.connect()
            assertTrue("SSE did not connect to /api/event", connected.await(5, TimeUnit.SECONDS))
            assertTrue(server.requestedUris.any { it == "/api/event" })

            // Another project's event must be ignored on the server-wide V2 stream.
            server.broadcastV2("""{"id":"e0","type":"session.status","location":{"directory":"/some/other/project"},"data":{"sessionID":"s9","status":{"type":"busy"}}}""")
            server.broadcastV2("""{"id":"e1","type":"session.execution.started","location":{"directory":"$projectDir"},"data":{"sessionID":"s1"}}""")
            server.broadcastV2("""{"id":"e2","type":"session.step.started","location":{"directory":"$projectDir"},"data":{"sessionID":"s1","assistantMessageID":"msg-1","agent":"build","model":{"providerID":"mock","id":"mock"},"started":1}}""")
            server.broadcastV2("""{"id":"e3","type":"session.execution.succeeded","location":{"directory":"$projectDir"},"data":{"sessionID":"s1"}}""")

            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline) {
                val statuses = events.filterIsInstance<SessionStatusEvent>()
                if (statuses.any { it.properties.status.isBusy() } &&
                    statuses.any { it.properties.status.isIdle() } &&
                    events.any { it is MessagePartUpdatedEvent }
                ) break
                Thread.sleep(50)
            }
            val statusEvents = events.filterIsInstance<SessionStatusEvent>()
            assertTrue(statusEvents.any { it.properties.sessionID == "s1" && it.properties.status.isBusy() })
            assertTrue(statusEvents.any { it.properties.sessionID == "s1" && it.properties.status.isIdle() })
            assertTrue(events.any { it is MessagePartUpdatedEvent })
            Thread.sleep(200)
            assertFalse(events.any { event ->
                event is SessionStatusEvent && event.properties.sessionID == "s9"
            })
        } finally {
            listener.disconnect()
            server.stop()
        }
    }
}
