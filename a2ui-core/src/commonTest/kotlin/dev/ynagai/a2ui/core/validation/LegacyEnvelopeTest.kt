package dev.ynagai.a2ui.core.validation

import dev.ynagai.a2ui.core.protocol.A2uiFormatException
import dev.ynagai.a2ui.core.protocol.A2uiJson
import dev.ynagai.a2ui.core.protocol.CatalogDefinition
import dev.ynagai.a2ui.core.protocol.Component
import dev.ynagai.a2ui.core.protocol.DynamicString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bare envelope keys v1.0 used before upstream #4044, beside the `@` keys that replaced them.
 *
 * The validation cases follow upstream's `conformance/core/validator_v1_0.yaml`.
 */
class LegacyEnvelopeTest {
    @Test
    fun both_spellings_decode_to_the_same_component_and_the_current_one_is_written() {
        fun wire(at: String) =
            """{"id":"t","component":"Text","${at}catalogId":"urn:c","${at}accessibility":{"label":"L"},
                "${at}metadata":{"extensions":{"k":1}},"text":"x"}"""
        val current = decode(wire("@"))
        assertEquals("urn:c", current.catalogId)
        assertEquals(DynamicString.Literal("L"), current.accessibility?.label)
        assertEquals(setOf("text"), current.properties.keys)
        assertEquals(current, decode(wire("")))
        assertEquals(Json.parseToJsonElement(wire("@")), encode(current))
    }

    @Test
    fun a_bare_key_beside_its_current_form_is_a_property() {
        val wire = """{"id":"t","component":"T","@metadata":{},"metadata":"mine"}"""
        val component = decode(wire)
        assertEquals(mapOf("metadata" to JsonPrimitive("mine")), component.properties.toMap())
        assertEquals(Json.parseToJsonElement(wire), encode(component))
    }

    @Test
    fun a_bare_key_whose_value_is_not_the_envelope_s_is_a_property() {
        // #4044 freed these names for catalogs, so a value the old envelope could not have held is a
        // catalog's own. Refusing it would lose every other component in the message with it.
        for ((key, value) in listOf(
            "metadata" to "\"gold\"",
            "metadata" to """{"tier":"gold"}""",
            "metadata" to "null",
            "accessibility" to "3",
        )) {
            val wire = """{"id":"t","component":"T","$key":$value}"""
            val component = decode(wire)
            assertEquals(mapOf(key to Json.parseToJsonElement(value)), component.properties.toMap(), wire)
            assertEquals(Component("t", "T", properties = component.properties), component, wire)
            assertEquals(Json.parseToJsonElement(wire), encode(component), wire)
            // Under its `@` form the key can only be the envelope.
            assertFailsWith<SerializationException>(wire) { decode(wire.replace("\"$key\"", "\"@$key\"")) }
        }
    }

    @Test
    fun a_wrong_typed_catalog_is_refused_under_either_key() {
        for (key in listOf("@catalogId", "catalogId")) for (value in listOf("null", "42")) {
            assertFailsWith<A2uiFormatException>(key) { decode("""{"id":"t","component":"T","$key":$value}""") }
        }
        // Beside its `@` form the bare key is the catalog's own, whatever it holds.
        val own = decode("""{"id":"t","component":"T","@catalogId":"urn:c","catalogId":42}""")
        assertEquals("urn:c", own.catalogId)
        assertEquals(setOf("catalogId"), own.properties.keys)
    }

    @Test
    fun a_malformed_bare_envelope_is_refused_by_the_validator() {
        for (property in listOf(""""metadata":"gold"""", """"accessibility":3""")) {
            val component = """{"id":"t","component":"Text","text":"x",$property}"""
            assertFalse(check(component).isValid, property)
            assertFalse(VALIDATOR.validate(decode(component), BASIC.catalogId).isValid, property)
        }
    }

    @Test
    fun a_message_validates_under_either_spelling() {
        for (at in listOf("@", "")) {
            val result = check(
                """{"id":"f","component":"TextField","label":"Email","value":"",
                    "${at}accessibility":{"label":"Email address"},
                    "${at}metadata":{"extensions":{"com_example_field":"email"}},
                    "${at}checks":[{"condition":{"@call":"required","args":{"value":""}},"message":"m"}]}""",
            )
            assertTrue(result.isValid, "`$at`: ${result.violations}")
        }
    }

    @Test
    fun a_component_carrying_both_spellings_is_refused() {
        for (key in listOf("metadata", "accessibility")) {
            assertFalse(check("""{"id":"t","component":"Text","text":"x","@$key":{},"$key":{}}""").isValid, key)
        }
    }

    @Test
    fun checks_are_refused_on_a_component_that_is_not_checkable() {
        for (key in listOf("@checks", "checks")) {
            assertFalse(check("""{"id":"t","component":"Text","text":"x","$key":[]}""").isValid, key)
        }
    }

    @Test
    fun a_violation_is_located_under_the_key_the_agent_wrote() {
        for (at in listOf("@", "")) {
            val component = """{"id":"f","component":"TextField","label":"x","value":"",
                "${at}checks":[{"condition":{"@path":"/a"},"message":7}]}"""
            val inMessage = check(component).violations.map { it.location }
            assertTrue("/updateComponents/components/0/${at}checks/0/message" in inMessage, "$inMessage")
            val alone = VALIDATOR.validate(decode(component), BASIC.catalogId).violations.map { it.location }
            assertTrue("/${at}checks/0/message" in alone, "$alone")
        }
    }

    @Test
    fun a_property_the_catalog_declares_under_a_bare_name_stays_a_property() {
        // The name is what #4044 freed: `checks` here is the catalog's own, and a number.
        val component = """{"id":"g","component":"Gauge","checks":3}"""
        assertTrue(VALIDATOR.validate(decode(component), GAUGE_ID).isValid)
        assertTrue(check(component, GAUGE_ID).isValid)
        assertFalse(check("""{"id":"g","component":"Gauge","checks":[]}""", GAUGE_ID).isValid)
    }

    @Test
    fun a_component_id_has_to_be_a_unicode_identifier() {
        for (id in listOf("root", "_a1", "über", "action_col__btn")) {
            val result = check("""{"id":"$id","component":"Text","text":"x"}""")
            assertTrue(result.isValid, "$id: ${result.violations}")
            assertEquals(emptySet(), result.unsupportedKeywords)
        }
        // The last is past `maxSubjectLength`, which bounds the regex engine and not this check.
        for (id in listOf("user-card", "1st", "a b", "", "a-" + "x".repeat(ValidationLimits.DEFAULT.maxSubjectLength))) {
            assertFalse(check("""{"id":"$id","component":"Text","text":"x"}""").isValid, id)
        }
    }

    @Test
    fun reading_what_a_type_declares_is_bounded_and_done_once() {
        val branches = (1..50).joinToString(",") { """{"title":"$it"}""" }
        val catalog = Json.parseToJsonElement(
            """{"catalogId":"urn:test:wide","components":{
                "Wide":{"anyOf":[$branches]},
                "Owner":{"allOf":[{"properties":{"checks":{}}},{"anyOf":[$branches]}]}}}""",
        ).jsonObject
        val registry = SchemaRegistry.of(ProtocolSchemas.documents, activeCatalog = catalog)
        fun wire(type: String) = Json.parseToJsonElement("""{"id":"c","component":"$type","checks":[]}""")
        val clean = SchemaValidation(emptyList())

        // Enough for one reading of `Wide` and not for two, however many components name it.
        val once = LegacyEnvelope(registry, ValidationLimits(maxSteps = 60))
        repeat(10) { assertTrue("@checks" in once.component(wire("Wide")).jsonObject, "component $it") }
        assertFalse(once.restore(clean).truncated)

        // The budget covers every type together, and what does not fit is left as it was written.
        assertEquals(wire("Owner"), once.component(wire("Owner")))
        assertTrue(once.restore(clean).truncated)
        for (limits in listOf(ValidationLimits(maxSteps = 10), ValidationLimits(maxDepth = 0))) {
            val short = LegacyEnvelope(registry, limits)
            assertEquals(wire("Wide"), short.component(wire("Wide")), "$limits")
            assertTrue(short.restore(clean).truncated, "$limits")
        }
    }

    private fun check(component: String, catalogId: String = BASIC.catalogId): SchemaValidation =
        VALIDATOR.validateMessage(
            Json.parseToJsonElement(
                """{"version":"1.0","updateComponents":{"surfaceId":"s","components":[$component]}}""",
            ),
            catalogId = catalogId,
        )

    private fun decode(wire: String): Component =
        A2uiJson.strict.decodeFromString(Component.serializer(), wire)

    private fun encode(component: Component) =
        A2uiJson.strict.encodeToJsonElement(Component.serializer(), component).jsonObject

    private companion object {
        const val GAUGE_ID = "urn:test:gauge"

        val BASIC = A2uiJson.strict.decodeFromString(CatalogDefinition.serializer(), CatalogFixtures.BASIC)

        val GAUGE = A2uiJson.strict.decodeFromString(
            CatalogDefinition.serializer(),
            """{"catalogId":"$GAUGE_ID",
                "components":{"Gauge":{"type":"object",
                  "properties":{"component":{"const":"Gauge"},"checks":{"type":"number"}}}},
                "${'$'}defs":{"anyComponent":{"oneOf":[{"${'$'}ref":"#/components/Gauge"}]}}}""",
        )

        val VALIDATOR = CatalogValidator.of(listOf(BASIC, GAUGE))
    }
}
