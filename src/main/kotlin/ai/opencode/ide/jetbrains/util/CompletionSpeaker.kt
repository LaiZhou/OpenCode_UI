package ai.opencode.ide.jetbrains.util

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.TimeUnit

/**
 * Speaks short completion phrases through macOS `say` while owning the child process.
 *
 * IntelliJ's own notification announcer runs `say` on a single-threaded executor and waits
 * forever for it. When macOS `say` occasionally wedges, every later announcement queues
 * behind the wedged process and all of them play at once when it finally exits. This class
 * keeps at most one utterance in flight, replaces pending utterances with the latest one,
 * and kills a hung process after a short timeout (retrying once) so voice can never block
 * later completions or accumulate a backlog.
 */
class CompletionSpeaker(
    private val enabled: Boolean = isEnabledByDefault(),
    private val command: List<String> = listOf("/usr/bin/say"),
    private val timeoutMs: Long = 6000L,
    private val startProcess: (List<String>) -> SpeechProcess = ::launchProcess,
    private val log: (String) -> Unit = { Logger.getInstance(CompletionSpeaker::class.java).info(it) }
) : Disposable {

    interface SpeechProcess {
        /** Returns true when the process exited within the timeout. */
        fun await(timeoutMs: Long): Boolean
        fun kill()
    }

    private val lock = Any()
    private var pendingText: String? = null
    private var activeText: String? = null
    private var activeProcess: SpeechProcess? = null
    private var worker: Thread? = null
    @Volatile private var disposed = false

    fun speak(text: String) {
        if (!enabled || disposed || text.isBlank()) return
        synchronized(lock) {
            // A completion arriving while the same phrase is already being spoken is covered by
            // that phrase; do not queue a second identical announcement.
            if (activeText == text || pendingText == text) return
            pendingText = text
            if (worker == null) {
                worker = Thread({ runLoop() }, "OpenCode Completion Speaker").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private fun runLoop() {
        while (true) {
            val text = synchronized(lock) {
                if (disposed) {
                    worker = null
                    activeText = null
                    return
                }
                val next = pendingText
                if (next == null) {
                    worker = null
                    activeText = null
                    return
                }
                pendingText = null
                activeText = next
                next
            }
            speakWithRetry(text)
            synchronized(lock) {
                if (activeText == text) activeText = null
            }
        }
    }

    private fun speakWithRetry(text: String) {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS && !disposed) {
            attempt++
            val exited = runOnce(text)
            if (exited) return
            synchronized(lock) {
                // A newer phrase is already waiting: let the loop pick it up instead of
                // retrying stale text. Drop retries once disposed.
                if (disposed || pendingText != null) return
            }
            if (attempt < MAX_ATTEMPTS) {
                log("[OpenCode] Completion speech timed out after ${timeoutMs}ms; retrying once")
            } else {
                log("[OpenCode] Completion speech gave up after ${MAX_ATTEMPTS} timed-out attempts")
            }
        }
    }

    private fun runOnce(text: String): Boolean {
        var process: SpeechProcess? = null
        return try {
            process = startProcess(command + text)
            synchronized(lock) {
                if (disposed) {
                    process.kill()
                    return true
                }
                activeProcess = process
            }
            if (process.await(timeoutMs)) {
                true
            } else {
                log("[OpenCode] Completion speech timed out after ${timeoutMs}ms; killing hung say process")
                process.kill()
                process.await(KILL_GRACE_MS)
                false
            }
        } catch (e: Throwable) {
            log("[OpenCode] Completion speech failed: ${e.message}")
            try { process?.kill() } catch (_: Throwable) {}
            true
        } finally {
            synchronized(lock) {
                if (activeProcess === process) activeProcess = null
            }
        }
    }

    override fun dispose() {
        synchronized(lock) {
            disposed = true
            pendingText = null
            activeProcess?.kill()
        }
    }

    internal fun isDisposedForTest(): Boolean = disposed
    internal fun isEnabledForTest(): Boolean = enabled

    companion object {
        private const val MAX_ATTEMPTS = 2
        private const val KILL_GRACE_MS = 200L

        fun isPlatformSupported(): Boolean =
            System.getProperty("os.name").orEmpty().lowercase().contains("mac")

        private fun isEnabledByDefault(): Boolean {
            if (!isPlatformSupported()) return false
            if (isRunningInUnitTestMode()) return false
            return true
        }

        private fun isRunningInUnitTestMode(): Boolean = try {
            val application = ApplicationManager.getApplication()
            application == null || application.isUnitTestMode
        } catch (_: Throwable) {
            true
        }

        private fun launchProcess(command: List<String>): SpeechProcess {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            return object : SpeechProcess {
                override fun await(timeoutMs: Long): Boolean =
                    process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                override fun kill() {
                    process.destroyForcibly()
                }
            }
        }
    }
}
