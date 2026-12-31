package ai.opencode.ide.jetbrains.integration

import ai.opencode.ide.jetbrains.OpenCodeService
import ai.opencode.ide.jetbrains.api.OpenCodeApiClient
import ai.opencode.ide.jetbrains.api.models.MessagePartUpdatedEvent
import ai.opencode.ide.jetbrains.api.models.MessagePartUpdatedProperties
import ai.opencode.ide.jetbrains.api.models.OpenCodeEvent
import ai.opencode.ide.jetbrains.api.models.SessionStatusEvent
import ai.opencode.ide.jetbrains.api.models.SessionStatusProperties
import ai.opencode.ide.jetbrains.api.models.SessionStatusType
import ai.opencode.ide.jetbrains.util.CompletionSpeechService
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class CompletionTimingTest : BasePlatformTestCase() {

    private var server: FakeOpenCodeV2Server? = null
    private var testService: OpenCodeService? = null

    override fun tearDown() {
        try {
            server?.stop()
            // The light project and its service instance are reused by later test classes;
            // restore UI dispatch so tests that rely on invokeLater are not silently skipped.
            testService?.invokeLater = { ApplicationManager.getApplication().invokeLater(it) }
        } finally {
            super.tearDown()
        }
    }

    private fun setupService(): Pair<OpenCodeService, FakeOpenCodeV2Server> {
        val projectDir = project.basePath ?: error("no project base path")
        val srv = FakeOpenCodeV2Server(0, projectDir)
        srv.activeSessionIds = emptySet()
        srv.start()
        server = srv
        val service = project.service<OpenCodeService>()
        testService = service
        // UI notification dispatch is not what this timing test covers.
        service.invokeLater = {}
        service.setTestDeps(
            TestSessionManager(project),
            MockDiffViewerService(project),
            OpenCodeApiClient("127.0.0.1", srv.activePort, "opencode", "testsecret")
        )
        return service to srv
    }

    private fun fire(service: OpenCodeService, event: OpenCodeEvent) {
        val method = OpenCodeService::class.java.getDeclaredMethod("handleEvent", OpenCodeEvent::class.java)
        method.isAccessible = true
        method.invoke(service, event)
    }

    private fun status(sessionID: String, type: String) =
        SessionStatusEvent(properties = SessionStatusProperties(sessionID, SessionStatusType(type)))

    private fun part(sessionID: String, messageID: String) =
        MessagePartUpdatedEvent(properties = MessagePartUpdatedProperties(JsonObject().apply {
            addProperty("sessionID", sessionID)
            addProperty("messageID", messageID)
        }))

    @Test
    fun testAnnouncesShortlyAfterCompletionWithServerTime() {
        val (service, srv) = setupService()
        val completedAt = System.currentTimeMillis() - 6000L
        srv.finalCompletedAt = completedAt
        val latch = CountDownLatch(1)
        val announcedAt = AtomicLong(0L)
        val observedFinishedAt = AtomicReference<Long?>(null)
        service.onCompletionAnnounced = { _, _, finishedAt ->
            announcedAt.set(System.currentTimeMillis())
            observedFinishedAt.set(finishedAt)
            latch.countDown()
        }

        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-final"))
        val idleAt = System.currentTimeMillis()
        fire(service, status("s1", "idle"))

        assertTrue("Completion announcement did not arrive in time", latch.await(7, TimeUnit.SECONDS))
        val delay = announcedAt.get() - idleAt
        assertTrue("Announcement fired too early (${delay}ms after idle)", delay >= 2200L)
        assertTrue("Announcement fired too late (${delay}ms after idle)", delay <= 6000L)
        assertEquals("Notification must use the server-side completion time", completedAt, observedFinishedAt.get())
    }

    @Test
    fun testStaleTailFromPreviousTurnDoesNotAnnounceTwice() {
        val (service, srv) = setupService()
        val firstCompletedAt = System.currentTimeMillis() - 6000L
        srv.finalCompletedAt = firstCompletedAt
        srv.latestAssistantId = "msg-turn-1"
        val announcements = CopyOnWriteArrayList<Long?>()
        val first = CountDownLatch(1)
        service.onCompletionAnnounced = { _, _, finishedAt ->
            announcements.add(finishedAt)
            first.countDown()
        }

        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-turn-1"))
        fire(service, status("s1", "idle"))
        assertTrue("First completion was not announced in time", first.await(7, TimeUnit.SECONDS))

        // A new turn ends while the server still reports the previous assistant message.
        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-turn-2"))
        fire(service, status("s1", "idle"))
        Thread.sleep(4500)
        assertEquals("A stale tail from the previous turn must not be announced again", 1, announcements.size)

        // Once the server catches up with the new assistant message, it is announced once.
        val secondCompletedAt = System.currentTimeMillis() - 1000L
        srv.finalCompletedAt = secondCompletedAt
        srv.latestAssistantId = "msg-turn-2"
        val deadline = System.currentTimeMillis() + 10_000L
        while (announcements.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        assertEquals("Fresh turn should be announced once", 2, announcements.size)
        assertEquals("Fresh turn must use its own completion time", secondCompletedAt, announcements[1])
    }

    @Test
    fun testAnnouncesWhenMessagePartEventMissed() {
        val (service, srv) = setupService()
        val completedAt = System.currentTimeMillis() - 6000L
        srv.finalCompletedAt = completedAt
        srv.latestAssistantId = "msg-final"
        val latch = CountDownLatch(1)
        val observedFinishedAt = AtomicReference<Long?>(null)
        service.onCompletionAnnounced = { _, _, finishedAt ->
            observedFinishedAt.set(finishedAt)
            latch.countDown()
        }

        fire(service, status("s1", "busy"))
        // No message/part SSE event for this turn; the idle event still schedules the check.
        fire(service, status("s1", "idle"))

        assertTrue("Completion without a message SSE event must still be announced", latch.await(8, TimeUnit.SECONDS))
        assertEquals("Notification must use the server-side completion time", completedAt, observedFinishedAt.get())
    }

    @Test
    fun testBusyEventMissedStillAnnouncesFreshTurn() {
        val (service, srv) = setupService()
        val firstCompletedAt = System.currentTimeMillis() - 6000L
        srv.finalCompletedAt = firstCompletedAt
        srv.latestAssistantId = "msg-turn-1"
        val announcements = CopyOnWriteArrayList<Long?>()
        val first = CountDownLatch(1)
        service.onCompletionAnnounced = { _, _, finishedAt ->
            announcements.add(finishedAt)
            first.countDown()
        }

        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-turn-1"))
        fire(service, status("s1", "idle"))
        assertTrue("First completion was not announced in time", first.await(7, TimeUnit.SECONDS))

        // The second turn's busy status is missed; only a new message part and idle arrive.
        val secondCompletedAt = System.currentTimeMillis() - 1000L
        srv.finalCompletedAt = secondCompletedAt
        srv.latestAssistantId = "msg-turn-2"
        fire(service, part("s1", "msg-turn-2"))
        fire(service, status("s1", "idle"))

        val deadline = System.currentTimeMillis() + 16_000L
        while (announcements.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        assertEquals("A turn whose busy event was missed must still be announced", 2, announcements.size)
        assertEquals("Fresh turn must use its own completion time", secondCompletedAt, announcements[1])
    }

    @Test
    fun testLatePreviousTurnMessageEventDoesNotSuppressFreshTurn() {
        val (service, srv) = setupService()
        val firstCompletedAt = System.currentTimeMillis() - 6000L
        srv.finalCompletedAt = firstCompletedAt
        srv.latestAssistantId = "msg-turn-1"
        val announcements = CopyOnWriteArrayList<Long?>()
        val first = CountDownLatch(1)
        service.onCompletionAnnounced = { _, _, finishedAt ->
            announcements.add(finishedAt)
            first.countDown()
        }

        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-turn-1"))
        fire(service, status("s1", "idle"))
        assertTrue("First completion was not announced in time", first.await(7, TimeUnit.SECONDS))

        // A late part event for the previous turn arrives after busy cleared the turn state,
        // and no SSE event arrives for the new assistant message before idle.
        val secondCompletedAt = System.currentTimeMillis() - 1000L
        srv.finalCompletedAt = secondCompletedAt
        srv.latestAssistantId = "msg-turn-2"
        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-turn-1"))
        fire(service, status("s1", "idle"))

        val deadline = System.currentTimeMillis() + 16_000L
        while (announcements.size < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        assertEquals("A late previous-turn SSE event must not suppress the fresh turn", 2, announcements.size)
        assertEquals("Fresh turn must use its own completion time", secondCompletedAt, announcements[1])
    }

    @Test
    fun testDuplicateIdleAfterAnnouncementDoesNotRecheck() {
        val (service, srv) = setupService()
        val firstCompletedAt = System.currentTimeMillis() - 6000L
        srv.finalCompletedAt = firstCompletedAt
        srv.latestAssistantId = "msg-turn-1"
        val announcements = CopyOnWriteArrayList<Long?>()
        val first = CountDownLatch(1)
        service.onCompletionAnnounced = { _, _, finishedAt ->
            announcements.add(finishedAt)
            first.countDown()
        }

        // First turn completes via the server tail fallback (no SSE message event before idle).
        fire(service, status("s1", "busy"))
        fire(service, status("s1", "idle"))
        assertTrue("First completion was not announced in time", first.await(7, TimeUnit.SECONDS))
        assertEquals(1, announcements.size)

        // A late SSE event for the already resolved message and a duplicate idle for the same
        // turn must not create a new pending completion key or a re-check loop.
        fire(service, part("s1", "msg-turn-1"))
        fire(service, status("s1", "idle"))
        assertFalse("Duplicate idle must not schedule a completion recheck", service.hasPendingCompletionTask("s1"))
        Thread.sleep(2500)
        assertEquals("Duplicate idle must not announce again", 1, announcements.size)
        assertFalse("No completion recheck may remain scheduled", service.hasPendingCompletionTask("s1"))
    }

    @Test
    fun testProjectCloseDoesNotDisposeSharedSpeechService() {
        val speechService = CompletionSpeechService.getInstance()
        assertFalse("Shared speech service should be alive before project close", speechService.isDisposedForTest())
        val serviceForClosedProject = OpenCodeService(project)
        serviceForClosedProject.dispose()
        assertEquals(
            "All projects must share the same application speech service instance",
            speechService,
            CompletionSpeechService.getInstance()
        )
        assertFalse(
            "Closing one project must not dispose the shared speech service",
            speechService.isDisposedForTest()
        )
    }

    @Test
    fun testResumedTurnCancelsPendingAnnouncement() {
        val (service, _) = setupService()
        val announced = AtomicBoolean(false)
        service.onCompletionAnnounced = { _, _, _ -> announced.set(true) }

        fire(service, status("s1", "busy"))
        fire(service, part("s1", "msg-final"))
        fire(service, status("s1", "idle"))
        Thread.sleep(600)
        fire(service, status("s1", "busy"))
        Thread.sleep(4000)
        assertFalse("Pending completion must be cancelled when a new turn starts", announced.get())
    }
}
