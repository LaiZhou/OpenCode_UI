package ai.opencode.ide.jetbrains.api.models

import com.google.gson.*
import com.google.gson.annotations.SerializedName
import java.lang.reflect.Type

/**
 * Base class for OpenCode SSE events.
 */
sealed class OpenCodeEvent {
    abstract val type: String
}

/**
 * Event fired when a session produces new diffs.
 */
data class SessionDiffEvent(
    @SerializedName("type")
    override val type: String = "session.diff",
    val properties: SessionDiffProperties
) : OpenCodeEvent()

data class SessionDiffProperties(
    val sessionID: String,
    val diff: List<FileDiff>
)

/**
 * Event fired when a session becomes idle (conversation turn complete).
 */
data class SessionIdleEvent(
    @SerializedName("type")
    override val type: String = "session.idle",
    val properties: SessionIdleProperties
) : OpenCodeEvent()

data class SessionIdleProperties(
    val sessionID: String
)

/**
 * Event fired when a file is edited.
 */
data class FileEditedEvent(
    @SerializedName("type")
    override val type: String = "file.edited",
    val properties: FileEditedProperties
) : OpenCodeEvent()

data class FileEditedProperties(
    val file: String
)

/**
 * Event fired when session status changes (busy/idle/retry).
 */
data class SessionStatusEvent(
    @SerializedName("type")
    override val type: String = "session.status",
    val properties: SessionStatusProperties
) : OpenCodeEvent()

data class SessionStatusProperties(
    val sessionID: String,
    val status: SessionStatusType
)

/**
 * Event fired when session is updated.
 */
data class SessionUpdatedEvent(
    @SerializedName("type")
    override val type: String = "session.updated",
    val properties: SessionUpdatedProperties
) : OpenCodeEvent()

data class SessionUpdatedProperties(
    val info: Session
)

/**
 * Event fired when assistant produces/updates a message part.
 */
data class MessagePartUpdatedEvent(
    @SerializedName("type")
    override val type: String = "message.part.updated",
    val properties: MessagePartUpdatedProperties
) : OpenCodeEvent()

data class MessagePartUpdatedProperties(
    val part: JsonElement,
    val delta: String? = null
)

/**
 * Event fired when a message part is removed.
 */
data class MessagePartRemovedEvent(
    @SerializedName("type")
    override val type: String = "message.part.removed",
    val properties: MessagePartRemovedProperties
) : OpenCodeEvent()

data class MessagePartRemovedProperties(
    val sessionID: String,
    val messageID: String,
    val partID: String
)

/**
 * Event fired when a message is updated.
 */
data class MessageUpdatedEvent(
    @SerializedName("type")
    override val type: String = "message.updated",
    val properties: MessageUpdatedProperties
) : OpenCodeEvent()

data class MessageUpdatedProperties(
    val info: MessageInfo
)

data class MessageInfo(
    val id: String,
    val sessionID: String,
    val role: String? = null
)

/**
 * Event fired when a command is executed.
 */
data class CommandExecutedEvent(
    @SerializedName("type")
    override val type: String = "command.executed",
    val properties: CommandExecutedProperties
) : OpenCodeEvent()

data class CommandExecutedProperties(
    val name: String,
    val sessionID: String,
    val arguments: String,
    val messageID: String
)

/**
 * Unknown event type - for events we don't specifically handle.
 */
data class UnknownEvent(
    override val type: String
) : OpenCodeEvent()

/**
 * Custom Gson deserializer for OpenCodeEvent.
 * Routes to the appropriate event class based on the "type" field.
 */
class OpenCodeEventDeserializer : JsonDeserializer<OpenCodeEvent> {
    override fun deserialize(
        json: JsonElement,
        typeOfT: Type,
        context: JsonDeserializationContext
    ): OpenCodeEvent {
        val jsonObject = json.asJsonObject
        val eventType = jsonObject.get("type")?.asString ?: return UnknownEvent("unknown")

        // V2 events carry their payload under `data`; V1 events use `properties`.
        // The two envelopes are unambiguous, so route V2 to the translator regardless of
        // which protocol created the listener.
        if (!jsonObject.has("properties") && jsonObject.get("data")?.isJsonObject == true) {
            return translateV2Event(eventType, jsonObject.getAsJsonObject("data"))
        }

        return when (eventType) {
            "session.diff" -> context.deserialize(json, SessionDiffEvent::class.java)
            "session.idle" -> context.deserialize(json, SessionIdleEvent::class.java)
            "session.status" -> context.deserialize(json, SessionStatusEvent::class.java)
            "session.updated" -> context.deserialize(json, SessionUpdatedEvent::class.java)
            "file.edited" -> context.deserialize(json, FileEditedEvent::class.java)
            "message.updated" -> context.deserialize(json, MessageUpdatedEvent::class.java)
            "message.part.updated" -> context.deserialize(json, MessagePartUpdatedEvent::class.java)
            "message.part.removed" -> context.deserialize(json, MessagePartRemovedEvent::class.java)
            "command.executed" -> context.deserialize(json, CommandExecutedEvent::class.java)
            else -> UnknownEvent(eventType)
        }
    }

    private fun translateV2Event(eventType: String, data: JsonObject): OpenCodeEvent {
        return when (eventType) {
            "session.status" -> {
                val sessionID = data.stringOrNull("sessionID") ?: return UnknownEvent(eventType)
                val statusObj = data.get("status")?.takeIf { it.isJsonObject }?.asJsonObject
                    ?: return UnknownEvent(eventType)
                val status = SessionStatusType(
                    type = statusObj.stringOrNull("type") ?: "idle",
                    attempt = statusObj.get("attempt")?.takeIf { it.isJsonPrimitive }?.asInt,
                    message = statusObj.stringOrNull("message"),
                    next = statusObj.get("next")?.takeIf { it.isJsonPrimitive }?.asLong
                )
                SessionStatusEvent(properties = SessionStatusProperties(sessionID, status))
            }
            "session.idle" -> {
                val sessionID = data.stringOrNull("sessionID") ?: return UnknownEvent(eventType)
                SessionIdleEvent(properties = SessionIdleProperties(sessionID))
            }
            "session.execution.started" -> {
                val sessionID = data.stringOrNull("sessionID") ?: return UnknownEvent(eventType)
                SessionStatusEvent(
                    properties = SessionStatusProperties(sessionID, SessionStatusType("busy"))
                )
            }
            "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" -> {
                // V2 signals turn completion with session.execution.* (its streaming event log
                // does not emit V1's session.status idle/session.idle pair for normal turns).
                val sessionID = data.stringOrNull("sessionID") ?: return UnknownEvent(eventType)
                SessionStatusEvent(
                    properties = SessionStatusProperties(sessionID, SessionStatusType("idle"))
                )
            }
            "session.step.started", "session.step.ended", "session.step.failed",
            "session.step.first-token", "session.step.streamed" -> {
                val sessionID = data.stringOrNull("sessionID") ?: return UnknownEvent(eventType)
                val messageID = data.stringOrNull("assistantMessageID") ?: return UnknownEvent(eventType)
                val part = JsonObject().apply {
                    addProperty("type", "step")
                    addProperty("sessionID", sessionID)
                    addProperty("messageID", messageID)
                }
                MessagePartUpdatedEvent(properties = MessagePartUpdatedProperties(part))
            }
            "session.message.content.updated" -> {
                val sessionID = data.stringOrNull("sessionID") ?: return UnknownEvent(eventType)
                val messageID = data.stringOrNull("messageID") ?: return UnknownEvent(eventType)
                val part = JsonObject().apply {
                    addProperty("type", "content")
                    addProperty("sessionID", sessionID)
                    addProperty("messageID", messageID)
                }
                MessagePartUpdatedEvent(properties = MessagePartUpdatedProperties(part))
            }
            "filesystem.changed" -> {
                val file = data.stringOrNull("file") ?: return UnknownEvent(eventType)
                FileEditedEvent(properties = FileEditedProperties(file))
            }
            else -> UnknownEvent(eventType)
        }
    }

    private fun JsonObject.stringOrNull(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString
}
