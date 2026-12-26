package dev.ynagai.a2ui.core.conformance

import dev.ynagai.a2ui.core.protocol.A2uiJson
import dev.ynagai.a2ui.core.protocol.AgentToRendererMessage
import dev.ynagai.a2ui.core.protocol.Component
import dev.ynagai.a2ui.core.protocol.DynamicString
import dev.ynagai.a2ui.core.protocol.UpdateComponentsMessage
import dev.ynagai.a2ui.core.validation.MessageDirection
import dev.ynagai.a2ui.core.validation.ValidationLimits
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What upstream's Agent SDK builders write for v1.0, read by this library. */
class AgentGoldenTest {
    @Test
    fun every_golden_message_validates_decodes_and_encodes_back_to_itself() {
        assertEquals(11, GOLDENS.size)
        val validator = validatorAt(ValidationLimits.DEFAULT)
        for ((file, messages) in GOLDENS) for (message in messages) {
            // The published schema alone, so nothing here passes through the bare-key transition.
            val result = validator.validateAgainstSchema(message, MessageDirection.AGENT_TO_RENDERER, BASIC.catalogId)
            assertTrue(result.isValid, "$file: ${result.violations.take(3)}")
            assertEquals(emptySet(), result.unsupportedKeywords, file)
            val decoded = A2uiJson.strict.decodeFromJsonElement(AgentToRendererMessage.serializer(), message)
            assertEquals(message, A2uiJson.strict.encodeToJsonElement(AgentToRendererMessage.serializer(), decoded), file)
        }
    }

    @Test
    fun the_envelope_keys_land_in_the_envelope() {
        // An unrecognised key is kept as a catalog property, so decoding alone proves nothing about
        // whether it was understood.
        for ((file, _) in GOLDENS) for (component in components(file)) {
            assertEquals(BASIC.catalogId, component.catalogId, "$file ${component.id}")
            val stray = component.properties.keys.filter { it.startsWith("@") && it != "@checks" }
            assertEquals(emptyList(), stray, "$file ${component.id}")
        }
        val button = components("05_accessibility_attributes.json").single { it.component == "Button" }
        assertEquals(DynamicString.Literal("Submit Application"), assertNotNull(button.accessibility).label)
        assertTrue("@checks" in components("10_validation_rules.json").single().properties)
    }

    private fun components(file: String): List<Component> = GOLDENS.getValue(file)
        .map { A2uiJson.strict.decodeFromJsonElement(AgentToRendererMessage.serializer(), it) }
        .filterIsInstance<UpdateComponentsMessage>()
        .flatMap { it.components }

    private companion object {
        val GOLDENS: Map<String, List<JsonElement>> =
            AgentGoldenSources.ALL.mapValues { (_, source) -> Json.parseToJsonElement(source) as JsonArray }
    }
}
