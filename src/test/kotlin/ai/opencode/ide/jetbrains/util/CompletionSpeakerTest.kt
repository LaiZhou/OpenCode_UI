package ai.opencode.ide.jetbrains.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CompletionSpeakerTest {

    @Test
    fun defaultSpeakerIsDisabledInUnitTests() {
        val speaker = CompletionSpeaker()
        assertFalse("Default speaker must stay silent in unit test mode", speaker.isEnabledForTest())
        speaker.dispose()
    }

    @Test
    fun coalescesPendingAnnouncementsToLatest() {
        val started = CopyOnWriteArrayList<String>()
        val firstStarted = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val latestDone = CountDownLatch(1)
        val launches = AtomicInteger(0)
        val speaker = CompletionSpeaker(
            enabled = true,
            command = listOf("say"),
            timeoutMs = 1000L,
            startProcess = { cmd ->
                started.add(cmd.last())
                when (launches.getAndIncrement()) {
                    0 -> object : CompletionSpeaker.SpeechProcess {
                        override fun await(timeoutMs: Long): Boolean {
                            firstStarted.countDown()
                            firstRelease.await(timeoutMs, TimeUnit.MILLISECONDS)
                            return true
                        }
                        override fun kill() { firstRelease.countDown() }
                    }
                    else -> object : CompletionSpeaker.SpeechProcess {
                        override fun await(timeoutMs: Long): Boolean {
                            latestDone.countDown()
                            return true
                        }
                        override fun kill() {}
                    }
                }
            },
            log = {}
        )

        speaker.speak("first")
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
        speaker.speak("stale-middle")
        speaker.speak("latest")
        firstRelease.countDown()
        assertTrue("Latest pending phrase should be spoken after current one", latestDone.await(3, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(listOf("first", "latest"), started)
        speaker.dispose()
    }

    @Test
    fun timedOutProcessIsKilledRetriedAndDoesNotBlockLaterSpeech() {
        val launched = CopyOnWriteArrayList<String>()
        val calls = AtomicInteger(0)
        val laterDone = CountDownLatch(1)
        val killed = AtomicInteger(0)
        val speaker = CompletionSpeaker(
            enabled = true,
            command = listOf("say"),
            timeoutMs = 50L,
            startProcess = { cmd ->
                launched.add(cmd.last())
                if (calls.getAndIncrement() < 2) {
                    object : CompletionSpeaker.SpeechProcess {
                        override fun await(timeoutMs: Long): Boolean = false // simulate hung say
                        override fun kill() { killed.incrementAndGet() }
                    }
                } else {
                    object : CompletionSpeaker.SpeechProcess {
                        override fun await(timeoutMs: Long): Boolean {
                            laterDone.countDown()
                            return true
                        }
                        override fun kill() {}
                    }
                }
            },
            log = {}
        )

        speaker.speak("hung")
        val deadline = System.currentTimeMillis() + 3000L
        while (killed.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            if (launched.size == 2 && killed.get() == 2) break
        }
        assertEquals("Hung process should be killed and retried once", 2, killed.get())
        speaker.speak("later")
        assertTrue("Later speech must not stay blocked behind hung attempts", laterDone.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("hung", "hung", "later"), launched)
        speaker.dispose()
    }
}
