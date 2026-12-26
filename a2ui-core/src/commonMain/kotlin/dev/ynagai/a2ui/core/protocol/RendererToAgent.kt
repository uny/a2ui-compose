package dev.ynagai.a2ui.core.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A message from the renderer to the agent.
 *
 * Travels in the same two-key envelope as [AgentToRendererMessage].
 */
@Serializable(with = RendererToAgentMessageSerializer::class)
public sealed interface RendererToAgentMessage

/**
 * Reports a user-initiated action back to the agent.
 *
 * [context] holds the component's `action.event.context` with every binding already resolved, so
 * its values are plain JSON rather than [DynamicValue]s.
 *
 * [catalogId] names the catalog that owns the source component, and is set only when that differs
 * from the surface's default.
 *
 * [additional] carries keys outside the ones modelled here. `renderer_to_agent.json` left this
 * object open until upstream #4798 closed it, so an agent on a later revision refuses an action
 * that carries any.
 */
@Serializable(with = ActionMessageSerializer::class)
public data class ActionMessage(
    public val name: String,
    public val surfaceId: String,
    public val sourceComponentId: ComponentId,
    public val timestamp: String,
    public val context: JsonObject,
    public val userMessage: String? = null,
    public val metadata: Metadata? = null,
    public val additional: Map<String, JsonElement> = emptyMap(),
    public val catalogId: String? = null,
) : RendererToAgentMessage

/** Asks the agent to run a function remotely on the renderer's behalf. */
@Serializable
public data class CallAgentFunctionMessage(
    public val surfaceId: String,
    public val functionCallId: CallId,
    public val callFunction: FunctionCall,
) : RendererToAgentMessage

/** The renderer's response to a `callRendererFunction` the agent sent. */
@Serializable(with = RendererFunctionResponseMessageSerializer::class)
public data class RendererFunctionResponseMessage(
    public val response: FunctionResponse,
) : RendererToAgentMessage

/** The three reserved codes that select the structured error shape. */
@Serializable
public enum class ValidationErrorCode(public val wireName: String) {
    @SerialName("VALIDATION_FAILED")
    VALIDATION_FAILED("VALIDATION_FAILED"),

    @SerialName("UNALLOWED_PARENT")
    UNALLOWED_PARENT("UNALLOWED_PARENT"),

    @SerialName("UNALLOWED_CHILD")
    UNALLOWED_CHILD("UNALLOWED_CHILD"),
    ;

    public companion object {
        internal val byWireName: Map<String, ValidationErrorCode> =
            entries.associateBy { it.wireName }
    }
}

/**
 * A renderer-side error.
 *
 * The schema splits this by `code`: the three reserved codes take a shape that must locate the
 * failure in the message ([Validation]), and any other code takes a shape that must name either
 * the surface or the call it belongs to, but not both ([Generic]).
 */
@Serializable(with = RendererErrorMessageSerializer::class)
public sealed interface RendererErrorMessage : RendererToAgentMessage {
    /** The wire value of `code`. */
    public val code: String

    /** A sentence or two on what went wrong. */
    public val message: String

    /** A message the renderer refused, located by [path] within it. */
    public data class Validation(
        public val validationCode: ValidationErrorCode,
        public val surfaceId: String,
        public val path: String,
        override val message: String,
    ) : RendererErrorMessage {
        override val code: String get() = validationCode.wireName
    }

    /**
     * Any other failure, attributed to exactly one of a surface or a function call.
     *
     * [additional] carries keys outside the modelled ones: this is the one object in the v1.0
     * schemas that sets `additionalProperties: true` outright.
     */
    public data class Generic(
        override val code: String,
        override val message: String,
        public val scope: Scope,
        public val additional: Map<String, JsonElement> = emptyMap(),
    ) : RendererErrorMessage {
        init {
            if (code in ValidationErrorCode.byWireName) {
                throw A2uiFormatException(
                    "error: `$code` is reserved for the structured validation error shape.",
                )
            }
        }
    }

    /** What a [Generic] error is about. Exactly one of the two, never both and never neither. */
    public sealed interface Scope {
        /** The error concerns a surface. */
        public data class OnSurface(public val surfaceId: String) : Scope

        /** The error concerns an in-flight function call. */
        public data class OnCall(public val functionCallId: CallId) : Scope
    }
}

// --- serializers ---------------------------------------------------------------------------

internal object ActionMessageSerializer : KSerializer<ActionMessage> {
    private val MODELLED = setOf(
        "name", "surfaceId", "sourceComponentId", "catalogId", "timestamp", "context", "userMessage",
        "metadata",
    )

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    override val descriptor: SerialDescriptor = SerialDescriptor(
        "dev.ynagai.a2ui.core.protocol.ActionMessage",
        JsonElement.serializer().descriptor,
    )

    override fun deserialize(decoder: Decoder): ActionMessage {
        val json = (decoder as JsonDecoder).json
        val obj = decoder.jsonObjectOrFail("action")
        return ActionMessage(
            name = obj.requiredString("name", "action"),
            surfaceId = obj.requiredString("surfaceId", "action"),
            sourceComponentId = obj.requiredString("sourceComponentId", "action"),
            timestamp = obj.requiredString("timestamp", "action"),
            context = obj.optionalObject("context", "action")
                ?: throw A2uiFormatException("action: `context` is required and must be an object."),
            userMessage = obj.optionalString("userMessage", "action"),
            metadata = obj["metadata"]?.let {
                json.decodeFromJsonElement(Metadata.serializer(), it)
            },
            additional = obj.filterKeys { it !in MODELLED },
            catalogId = obj.optionalString("catalogId", "action"),
        )
    }

    override fun serialize(encoder: Encoder, value: ActionMessage) {
        val json = encoder as JsonEncoder
        json.encodeJsonElement(
            buildJsonObject {
                put("name", JsonPrimitive(value.name))
                value.userMessage?.let { put("userMessage", JsonPrimitive(it)) }
                put("surfaceId", JsonPrimitive(value.surfaceId))
                put("sourceComponentId", JsonPrimitive(value.sourceComponentId))
                value.catalogId?.let { put("catalogId", JsonPrimitive(it)) }
                put("timestamp", JsonPrimitive(value.timestamp))
                put("context", value.context)
                value.metadata?.let {
                    put("metadata", json.json.encodeToJsonElement(Metadata.serializer(), it))
                }
                value.additional.carryThrough(MODELLED).forEach { (key, element) ->
                    put(key, element)
                }
            },
        )
    }
}

/** Carries a [FunctionResponse] as the whole envelope body, with no wrapper object of its own. */
internal object RendererFunctionResponseMessageSerializer :
    KSerializer<RendererFunctionResponseMessage> {
    override val descriptor: SerialDescriptor = FunctionResponseSerializer.descriptor

    override fun deserialize(decoder: Decoder): RendererFunctionResponseMessage =
        RendererFunctionResponseMessage(FunctionResponseSerializer.deserialize(decoder))

    override fun serialize(encoder: Encoder, value: RendererFunctionResponseMessage) {
        FunctionResponseSerializer.serialize(encoder, value.response)
    }
}

internal object RendererErrorMessageSerializer : KSerializer<RendererErrorMessage> {
    private val VALIDATION_KEYS = setOf("code", "surfaceId", "path", "message")
    private val GENERIC_MODELLED = setOf("code", "message", "surfaceId", "functionCallId")

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    override val descriptor: SerialDescriptor = SerialDescriptor(
        "dev.ynagai.a2ui.core.protocol.RendererErrorMessage",
        JsonElement.serializer().descriptor,
    )

    override fun deserialize(decoder: Decoder): RendererErrorMessage {
        val obj = decoder.jsonObjectOrFail("error")
        val code = obj.requiredString("code", "error")
        val message = obj.requiredString("message", "error")
        val reserved = ValidationErrorCode.byWireName[code]
        if (reserved != null) {
            obj.rejectUnknownKeys(VALIDATION_KEYS, "error", decoder)
            val surfaceId = obj.optionalString("surfaceId", "error")
                ?: throw A2uiFormatException("error: `$code` requires `surfaceId`.")
            val path = obj.optionalString("path", "error")
                ?: throw A2uiFormatException("error: `$code` requires `path`.")
            return RendererErrorMessage.Validation(reserved, surfaceId, path, message)
        }
        // Exclusivity is decided by which keys are PRESENT, not by which of them happened to
        // parse as a string. Reading a wrong-typed `surfaceId` as absent would let a payload
        // carrying both keys through the `oneOf` and then drop the offending one on re-encode.
        val scope = when {
            "surfaceId" in obj && "functionCallId" in obj -> throw A2uiFormatException(
                "error: `surfaceId` and `functionCallId` are mutually exclusive.",
            )
            "surfaceId" in obj -> RendererErrorMessage.Scope.OnSurface(
                obj.requiredString("surfaceId", "error"),
            )
            "functionCallId" in obj -> RendererErrorMessage.Scope.OnCall(
                obj.requiredString("functionCallId", "error"),
            )
            else -> throw A2uiFormatException(
                "error: requires either `surfaceId` or `functionCallId`.",
            )
        }
        return RendererErrorMessage.Generic(
            code = code,
            message = message,
            scope = scope,
            additional = obj.filterKeys { it !in GENERIC_MODELLED },
        )
    }

    override fun serialize(encoder: Encoder, value: RendererErrorMessage) {
        val json = encoder as JsonEncoder
        json.encodeJsonElement(
            buildJsonObject {
                put("code", JsonPrimitive(value.code))
                when (value) {
                    is RendererErrorMessage.Validation -> {
                        put("surfaceId", JsonPrimitive(value.surfaceId))
                        put("path", JsonPrimitive(value.path))
                        put("message", JsonPrimitive(value.message))
                    }
                    is RendererErrorMessage.Generic -> {
                        put("message", JsonPrimitive(value.message))
                        when (val scope = value.scope) {
                            is RendererErrorMessage.Scope.OnSurface ->
                                put("surfaceId", JsonPrimitive(scope.surfaceId))
                            is RendererErrorMessage.Scope.OnCall ->
                                put("functionCallId", JsonPrimitive(scope.functionCallId))
                        }
                        value.additional.carryThrough(GENERIC_MODELLED).forEach { (key, element) ->
                            put(key, element)
                        }
                    }
                }
            },
        )
    }
}

internal object RendererToAgentMessageSerializer :
    EnvelopeSerializer<RendererToAgentMessage>("renderer-to-agent message") {

    override val variants: Map<String, KSerializer<out RendererToAgentMessage>> = mapOf(
        "action" to ActionMessageSerializer,
        "callAgentFunction" to CallAgentFunctionMessage.serializer(),
        "rendererFunctionResponse" to RendererFunctionResponseMessageSerializer,
        "error" to RendererErrorMessageSerializer,
    )

    override fun keyOf(value: RendererToAgentMessage): String = when (value) {
        is ActionMessage -> "action"
        is CallAgentFunctionMessage -> "callAgentFunction"
        is RendererFunctionResponseMessage -> "rendererFunctionResponse"
        is RendererErrorMessage -> "error"
    }
}
