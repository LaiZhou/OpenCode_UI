package ai.opencode.ide.jetbrains.util

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service

/**
 * Application-wide owner for completion speech. All open projects share one speaker so only one
 * `say` process runs at a time and pending phrases coalesce across projects. The platform
 * disposes this service when the application shuts down, not when an individual project closes.
 */
@Service(Service.Level.APP)
class CompletionSpeechService : Disposable {
    private val speaker = CompletionSpeaker()

    fun speak(text: String) {
        speaker.speak(text)
    }

    override fun dispose() {
        speaker.dispose()
    }

    internal fun isDisposedForTest(): Boolean = speaker.isDisposedForTest()

    companion object {
        fun getInstance(): CompletionSpeechService =
            ApplicationManager.getApplication().getService(CompletionSpeechService::class.java)
    }
}
