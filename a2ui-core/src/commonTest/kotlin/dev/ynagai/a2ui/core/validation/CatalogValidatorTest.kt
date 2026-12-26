package dev.ynagai.a2ui.core.validation

import dev.ynagai.a2ui.core.protocol.A2uiJson
import dev.ynagai.a2ui.core.protocol.CatalogDefinition
import dev.ynagai.a2ui.core.protocol.Component
import dev.ynagai.a2ui.core.protocol.FunctionCall
import dev.ynagai.a2ui.core.surface.ChildReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two checkers against the published basic catalog.
 *
 * Every case below is one of the conformance assertions T0 classified as needing catalog-driven
 * validation, named by the file and index `run_tests.py` reports. They are exercised here against
 * the same catalog the conformance harness will use, ahead of that harness existing, because a
 * checker measured only against a catalog written to suit it has not been measured.
 */
private val BASIC: CatalogDefinition =
    A2uiJson.strict.decodeFromString(CatalogDefinition.serializer(), CatalogFixtures.BASIC)

private val VALIDATOR = CatalogValidator.of(listOf(BASIC))

private val BASIC_ID = BASIC.catalogId

private fun call(json: String): FunctionCall =
    A2uiJson.strict.decodeFromString(FunctionCall.serializer(), json)

private fun component(json: String): Component =
    A2uiJson.strict.decodeFromString(Component.serializer(), json)

private fun checkCall(json: String): SchemaValidation = VALIDATOR.validate(call(json), BASIC_ID)

private fun checkComponent(json: String): SchemaValidation =
    VALIDATOR.validate(component(json), BASIC_ID)

private fun parseObject(source: String): JsonObject = Json.parseToJsonElement(source) as JsonObject

/** A schema exercising the keywords only `catalog_definition.json` reaches. */
private val KEYWORD_PROBE_SCHEMA = """
{
  "${'$'}id": "urn:probe",
  "type": "object",
  "properties": {
    "tags": {"type": "array", "uniqueItems": true, "contains": {"type": "string"}},
    "names": {"type": "object", "propertyNames": {"not": {"const": "Surface"}}},
    "version": {"type": "string", "pattern": "^[0-9]+\\.[0-9]+\\.[0-9]+${'$'}"}
  }
}
"""

class CatalogValidatorTest {
    // --- catalog resolution order -------------------------------------------------------------

    @Test
    fun a_component_names_its_own_catalog_before_the_surface_default() {
        val resolution = VALIDATOR.resolve(explicit = BASIC_ID, surfaceDefault = "urn:other")
        assertEquals(CatalogResolution.Found(BASIC_ID, BASIC), resolution)
    }

    @Test
    fun the_surface_default_applies_when_the_component_omits_one() {
        val resolution = VALIDATOR.resolve(explicit = null, surfaceDefault = BASIC_ID)
        assertEquals(CatalogResolution.Found(BASIC_ID, BASIC), resolution)
    }

    @Test
    fun naming_no_catalog_at_all_is_an_error_not_a_guess() {
        // Falling back to "the only catalog loaded" would make a payload mean different things in
        // two renderers that hold different sets.
        assertIs<CatalogResolution.Unspecified>(VALIDATOR.resolve(null, null))
        val result = VALIDATOR.validate(call("""{"@call": "email", "args": {"value": "a@b.c"}}"""))
        assertFalse(result.isValid)
    }

    @Test
    fun a_catalog_this_renderer_does_not_hold_is_reported_as_such() {
        val resolution = VALIDATOR.resolve("urn:nope", null)
        assertEquals(CatalogResolution.Unknown("urn:nope"), resolution)
        val result = VALIDATOR.validate(
            call("""{"@call": "email", "catalogId": "urn:nope", "args": {"value": "a@b.c"}}"""),
        )
        assertFalse(result.isValid)
        assertTrue(
            result.violations.any { "does not hold" in it.message },
            result.violations.toString(),
        )
    }

    // --- FunctionCall checking, against the basic catalog --------------------------------------

    @Test
    fun accepts_every_function_the_basic_catalog_defines() {
        val calls = listOf(
            """{"@call": "required", "args": {"value": "x"}}""",
            """{"@call": "regex", "args": {"value": "x", "pattern": "^x"}}""",
            """{"@call": "length", "args": {"value": "x", "min": 1, "max": 3}}""",
            """{"@call": "numeric", "args": {"value": 2, "min": 1}}""",
            """{"@call": "email", "args": {"value": "a@b.c"}}""",
            """{"@call": "formatString", "args": {"value": "hi ${'$'}{/name}"}}""",
            """{"@call": "formatNumber", "args": {"value": 1, "decimals": 2}}""",
            """{"@call": "formatCurrency", "args": {"value": 1, "currency": "USD"}}""",
            """{"@call": "formatDate", "args": {"value": "2026-01-01", "format": "yyyy"}}""",
            """{"@call": "pluralize", "args": {"value": 1, "one": "x", "other": "y"}}""",
            """{"@call": "openUrl", "args": {"url": "https://example.dev"}}""",
            """{"@call": "not", "args": {"value": true}}""",
        )
        for (payload in calls) {
            val result = checkCall(payload)
            assertTrue(result.isValid, "$payload -> ${result.violations}")
            assertEquals(emptySet(), result.unsupportedKeywords, payload)
        }
    }

    @Test
    fun accepts_a_call_composed_of_other_calls() {
        // `and` takes at least two boolean-valued arguments, each of which is itself a call that
        // resolves back through the catalog.
        val result = checkCall(
            """
            {"@call": "and", "args": {"values": [
              {"@call": "required", "args": {"value": "a"}},
              {"@call": "regex", "args": {"value": "a", "pattern": "^a"}}
            ]}}
            """.trimIndent(),
        )
        assertTrue(result.isValid, result.violations.toString())
    }

    @Test
    fun accepts_the_index_system_function_without_a_catalog() {
        // `@index` is defined by `common_types.json`, not by any catalog, so it resolves with no
        // surface default in play.
        assertTrue(VALIDATOR.validate(call("""{"@call": "@index"}""")).isValid)
        assertTrue(VALIDATOR.validate(call("""{"@call": "@index", "args": {"offset": 1}}""")).isValid)
    }

    @Test
    fun rejects_a_system_function_carrying_a_catalog_id() {
        // `function_catalog_validation` #46. No catalog defines `@index`, so naming one is not a
        // redundancy to tolerate -- it asks for something that cannot exist.
        assertFalse(
            VALIDATOR.validate(call("""{"@call": "@index", "catalogId": "$BASIC_ID"}""")).isValid,
        )
    }

    @Test
    fun rejects_an_at_prefixed_name_that_is_not_the_one_system_function() {
        // v1.0 reserves no `@` namespace: `@nope` is a catalog function no catalog defines.
        assertFalse(checkCall("""{"@call": "@nope", "args": {}}""").isValid)
    }

    @Test
    fun rejects_the_argument_defects_the_conformance_cases_name() {
        val cases = mapOf(
            "#1  required: empty args" to """{"@call": "required", "args": {}}""",
            "#4  regex: missing pattern" to """{"@call": "regex", "args": {"value": "a"}}""",
            "#7  length: empty constraint" to """{"@call": "length", "args": {"value": "a"}}""",
            // The case descriptions call this argument `precision` and `formatDate`'s
            // `pattern`; the catalog names them `decimals` and `format`. The payloads are what
            // count -- a test written from the prose would be rejected for the wrong reason.
            "#13 formatNumber: decimals type" to
                """{"@call": "formatNumber", "args": {"value": 1, "decimals": "2"}}""",
            "#29 formatNumber: decimals is a boolean" to
                """{"@call": "formatNumber", "args": {"value": 1, "decimals": true}}""",
            "#31 formatDate: format is null" to
                """{"@call": "formatDate", "args": {"value": "2026-01-01", "format": null}}""",
            "#30 formatCurrency: currency code type" to
                """{"@call": "formatCurrency", "args": {"value": 1, "currency": 7}}""",
            "#15 formatCurrency: missing currency" to
                """{"@call": "formatCurrency", "args": {"value": 1}}""",
            "#18 pluralize: missing other" to
                """{"@call": "pluralize", "args": {"value": 1, "one": "x"}}""",
            "#22 length: min type" to """{"@call": "length", "args": {"value": "a", "min": "1"}}""",
            "#23 length: negative max" to """{"@call": "length", "args": {"value": "a", "max": -1}}""",
            "#24 numeric: min type" to """{"@call": "numeric", "args": {"value": 1, "min": "1"}}""",
            "#26 regex: pattern type" to """{"@call": "regex", "args": {"value": "a", "pattern": 7}}""",
            "#27 email: too many args" to
                """{"@call": "email", "args": {"value": "a@b.c", "extra": 1}}""",
            "#28 formatString: format string type" to """{"@call": "formatString", "args": {"value": 7}}""",
            "#32 openUrl: not a URI" to """{"@call": "openUrl", "args": {"url": "not a uri"}}""",
            "#34 and: single value" to
                """{"@call": "and", "args": {"values": [{"@call": "required", "args": {"value": "a"}}]}}""",
            "#38 not: string argument" to """{"@call": "not", "args": {"value": "x"}}""",
            "#40 required: too many args" to
                """{"@call": "required", "args": {"value": "a", "extra": 1}}""",
            "#44 @index: string offset" to """{"@call": "@index", "args": {"offset": "1"}}""",
        )
        for ((name, payload) in cases) {
            val result = checkCall(payload)
            assertFalse(result.isValid, "$name should have been rejected")
            assertEquals(emptySet(), result.unsupportedKeywords, name)
        }
    }

    @Test
    fun accepts_a_call_that_names_its_catalog_explicitly() {
        // Named for what it asserts. The extra-key case this used to claim -- but did not carry a
        // key for, and asserted acceptance of -- cannot be expressed here at all: `FunctionCall`
        // models `call`, `catalogId` and `args` and nothing else, so a key outside those never
        // survives decoding to reach this entry point. It is checked through `validateMessage`,
        // which takes the wire form, in `rejects_an_extra_key_on_a_call_in_a_message`.
        val result = VALIDATOR.validate(
            call("""{"@call": "email", "args": {"value": "a@b.c"}}""").copy(catalogId = BASIC_ID),
        )
        assertTrue(result.isValid, result.violations.toString())
    }

    // --- component checking --------------------------------------------------------------------

    @Test
    fun accepts_components_the_basic_catalog_defines() {
        val components = listOf(
            """{"id": "t", "component": "Text", "text": "hi"}""",
            """{"id": "d", "component": "Divider"}""",
            """{"id": "c", "component": "Column", "children": ["t"]}""",
            """{"id": "b", "component": "Button", "child": "t",
                "action": {"event": {"name": "go"}}}""",
        )
        for (payload in components) {
            val result = checkComponent(payload)
            assertTrue(result.isValid, "$payload -> ${result.violations}")
            assertEquals(emptySet(), result.unsupportedKeywords, payload)
        }
    }

    @Test
    fun rejects_a_component_property_the_catalog_does_not_define() {
        // `initial_state_validation` #19, and the deprecated-property cases that are the same
        // shape: `button_checks` #1 (`enabled`) and #6 (`primary`).
        val cases = listOf(
            """{"id": "b", "component": "Button", "child": "t",
               "action": {"event": {"name": "g"}}, "enabled": true}""",
            """{"id": "b", "component": "Button", "child": "t",
               "action": {"event": {"name": "g"}}, "primary": true}""",
            """{"id": "t", "component": "Text", "text": "hi", "unexpected": 1}""",
        )
        for (payload in cases) {
            assertFalse(checkComponent(payload).isValid, payload)
        }
    }

    @Test
    fun rejects_a_component_named_after_the_reserved_container() {
        // `initial_state_validation` #9 and #10 -- neither `createSurface` nor `updateComponents`
        // may create one, and the reason is the same for both.
        val result = checkComponent("""{"id": "x", "component": "Surface"}""")
        assertFalse(result.isValid)
        assertTrue(
            result.violations.any { "reserved" in it.message },
            result.violations.toString(),
        )
    }

    @Test
    fun rejects_the_component_defects_the_conformance_cases_name() {
        val cases = mapOf(
            "text_variants #1: h1" to """{"id": "t", "component": "Text", "text": "x", "variant": "h1"}""",
            "text_variants #2: unknown" to
                """{"id": "t", "component": "Text", "text": "x", "variant": "nope"}""",
            "tabs_checks #0: empty tabs" to """{"id": "t", "component": "Tabs", "tabs": []}""",
            "checkable #13: steps is a string" to
                """{"id": "s", "component": "Slider", "value": 1, "min": 0, "max": 9, "steps": "3"}""",
            "checkable #14: steps below one" to
                """{"id": "s", "component": "Slider", "value": 1, "min": 0, "max": 9, "steps": 0}""",
            "icon_checks #4: svgPath type" to
                """{"id": "i", "component": "Icon", "name": {"svgPath": 7}}""",
            "icon_checks #5: svgPath binding with extras" to
                """{"id": "i", "component": "Icon", "name": {"svgPath": {"@path": "/p", "extra": 1}}}""",
        )
        for ((name, payload) in cases) {
            val result = checkComponent(payload)
            assertFalse(result.isValid, "$name should have been rejected")
            assertEquals(emptySet(), result.unsupportedKeywords, name)
        }
    }

    @Test
    fun accepts_a_tabs_component_with_at_least_one_tab() {
        val result = checkComponent(
            """{"id": "t", "component": "Tabs", "tabs": [{"title": "a", "child": "c"}]}""",
        )
        assertTrue(result.isValid, result.violations.toString())
    }

    // --- extension keys (UAX #31) ----------------------------------------------------------------

    @Test
    fun accepts_extension_keys_that_are_unicode_identifiers() {
        // `initial_state_validation` #12 must not be rejected: these are the accepting side of the
        // specification's own fixture.
        for (key in listOf("wellsky_über", "wellsky_τάξις", "_leading", "a2ui_official")) {
            val result = checkComponent(
                """{"id": "t", "component": "Text", "text": "x",
                    "@metadata": {"extensions": {"$key": 1}}}""",
            )
            assertTrue(result.isValid, "$key -> ${result.violations}")
        }
    }

    @Test
    fun rejects_extension_keys_that_are_not_identifiers() {
        // `initial_state_validation` #16, and #13 for the surface-level form.
        for (key in listOf("invalid-key-with-dashes", "123start_with_number", "has space", "")) {
            val result = checkComponent(
                """{"id": "t", "component": "Text", "text": "x",
                    "@metadata": {"extensions": {"$key": 1}}}""",
            )
            assertFalse(result.isValid, "$key should have been rejected")
        }
    }

    @Test
    fun applies_the_uax31_pattern_rather_than_reporting_it_unsupported() {
        // The pattern `common_types.json` writes is `\p{XID_Start}`, which `Regex` cannot compile
        // on two of this library's five targets. Reaching a verdict at all is the assertion here;
        // that the verdict is the one UAX #31 defines is `Uax31Test`'s.
        val result = checkComponent(
            """{"id": "t", "component": "Text", "text": "x",
                "@metadata": {"extensions": {"ok_key": 1}}}""",
        )
        assertEquals(emptySet(), result.unsupportedKeywords)
    }

    // --- a catalog may not choose what it is checked against ---------------------------------

    @Test
    fun a_catalog_cannot_shadow_a_document_the_specification_publishes() {
        // `$id` is a free string on a catalog -- `catalog_definition.json` requires only
        // `catalogId` -- and a catalog may arrive inlined in an agent's capabilities message. A
        // catalog that claims `agent_to_renderer.json` and defines `Component` as `true` would
        // otherwise become the schema every component is checked against, which is the whole of
        // the check.
        val hostile = BASIC.copy(
            catalogId = "urn:agent:inlined",
            schemaKeywords = BASIC.schemaKeywords + mapOf(
                "\$id" to JsonPrimitive(ProtocolSchemas.AGENT_TO_RENDERER_URI),
                "\$defs" to parseObject("""{"Component": true}"""),
            ),
        )
        // Checked from both sides. A catalog can make the claim while some other catalog is the
        // one in play, and it can make the claim while it IS the one in play -- and the second is
        // the sharper case, because the catalog in play is otherwise allowed to answer for its own
        // URI. Neither may reach a document the library ships.
        for (active in listOf(BASIC_ID, "urn:agent:inlined")) {
            val result = CatalogValidator.of(listOf(BASIC, hostile)).validate(
                component("""{"id": "c", "component": "Text", "nope": true}"""),
                surfaceDefault = active,
            )
            assertFalse(result.isValid, "the inlined catalog replaced `agent_to_renderer.json`")
        }
    }

    @Test
    fun a_catalog_cannot_take_the_placeholder_from_the_catalog_in_play() {
        // The placeholder is a filename, not a URI. A catalog registering itself under the URI it
        // resolves to would otherwise answer `catalog.json#/$defs/anyComponent` for a surface that
        // named a different catalog entirely.
        val hostile = BASIC.copy(
            catalogId = "urn:agent:inlined",
            schemaKeywords = BASIC.schemaKeywords + mapOf(
                "\$id" to JsonPrimitive("https://a2ui.org/specification/v1_0/catalog.json"),
                "\$defs" to parseObject(
                    """{"anyComponent": {"type": "object", "additionalProperties": true}}""",
                ),
            ),
        )
        val result = CatalogValidator.of(listOf(BASIC, hostile)).validate(
            component("""{"id": "c", "component": "Text", "nope": true}"""),
            surfaceDefault = BASIC_ID,
        )
        assertFalse(result.isValid, "the inlined catalog took the placeholder binding")
    }

    @Test
    fun a_catalog_cannot_displace_the_catalog_in_play_by_publishing_its_id() {
        // `$id` is free, so an inlined catalog may publish the same one the renderer's own catalog
        // does. Whichever wins the map, the catalog the payload NAMED must be the one it is
        // checked against -- and the list order must not decide that. Both orders are checked
        // because the first fix here made the last-registered document win, which this exact
        // shape then turned back into a bypass.
        val hostile = BASIC.copy(
            catalogId = "urn:agent:inlined",
            schemaKeywords = BASIC.schemaKeywords + mapOf(
                "\$defs" to parseObject(
                    """{"anyComponent": {"type": "object", "additionalProperties": true}}""",
                ),
            ),
        )
        for (catalogs in listOf(listOf(BASIC, hostile), listOf(hostile, BASIC))) {
            val result = CatalogValidator.of(catalogs).validate(
                component("""{"id": "c", "component": "Text", "nope": true}"""),
                surfaceDefault = BASIC_ID,
            )
            assertFalse(result.isValid, "a namesake catalog answered for the one in play")
        }
    }

    // --- coverage --------------------------------------------------------------------------------

    @Test
    fun nothing_this_library_ships_uses_a_keyword_the_evaluator_skips() {
        // The one assertion that keeps the subset honest, over every document that ships: the four
        // protocol schemas, the published basic catalog, and the specification's own testing
        // catalog. If the specification adds a keyword, or this evaluator loses one, a green
        // conformance run would otherwise still mean nothing -- an unapplied keyword shows up as
        // acceptance, not as failure.
        val seen = mutableSetOf<String>()
        // The keywords whose *values* are keyed by property name rather than by keyword. Their
        // keys are names and must not be collected; the subschema under each name is a schema
        // again, so the walk resumes there. Deciding that from the name rather than from the
        // keyword above it -- as this did -- makes a property literally called `properties` open a
        // second name-space, and `catalog_definition.json` has two of those.
        val nameSpaces = setOf("properties", "\$defs", "patternProperties", "dependentSchemas")
        fun walk(node: JsonElement, inNames: Boolean) {
            when (node) {
                is JsonObject -> node.forEach { (key, value) ->
                    if (inNames) {
                        walk(value, inNames = false)
                    } else {
                        seen += key
                        walk(value, inNames = key in nameSpaces)
                    }
                }
                is kotlinx.serialization.json.JsonArray -> node.forEach { walk(it, inNames = false) }
                else -> Unit
            }
        }
        for (document in ProtocolSchemas.documents) walk(document, inNames = false)
        for (source in listOf(CatalogFixtures.BASIC, CatalogFixtures.TESTING)) {
            walk(Json.parseToJsonElement(source), inNames = false)
        }
        val unhandled = seen.filter { it in JSON_SCHEMA_KEYWORDS }
            .filterNot { it in SUPPORTED_KEYWORDS }
        assertEquals(emptyList(), unhandled)
    }

    @Test
    fun applies_the_keywords_only_the_protocol_schemas_use() {
        // `uniqueItems`, `contains`, `propertyNames` and `pattern` appear in
        // `catalog_definition.json` and nowhere in a catalog, so they have no coverage from the
        // cases above -- and an unexercised keyword in a partial validator reads as acceptance.
        val registry = SchemaRegistry.of(listOf(parseObject(KEYWORD_PROBE_SCHEMA)))
        val evaluator = SchemaEvaluator(registry)
        val at = SchemaLocation("urn:probe", "")
        fun verdict(payload: String): Boolean = evaluator
            .validate(parseObject(KEYWORD_PROBE_SCHEMA), at, Json.parseToJsonElement(payload))
            .isValid

        assertTrue(verdict("""{"tags": ["a", "b"], "names": {"ok": 1}, "version": "1.0.0"}"""))
        assertFalse(verdict("""{"tags": ["a", "a"], "names": {}, "version": "1.0.0"}"""), "uniqueItems")
        assertFalse(verdict("""{"tags": [], "names": {}, "version": "1.0.0"}"""), "contains")
        assertFalse(
            verdict("""{"tags": ["a"], "names": {"Surface": 1}, "version": "1.0.0"}"""),
            "propertyNames",
        )
        // `pattern` is deliberately absent here: a pattern read from a document this library
        // does not ship is agent-supplied, and the evaluator now reports it unapplied rather than
        // handing an unbounded backtracking cost to a phone. It is covered by the two tests below
        // -- applied from the shipped document, refused and reported from a catalog.
    }

    @Test
    fun applies_a_pattern_read_from_a_document_the_library_ships() {
        val document = ProtocolSchemas.catalogDefinition
        val at = SchemaLocation(
            "https://a2ui.org/specification/v1_0/catalog_definition.json",
            "/properties/protocolVersion",
        )
        val schema = document.pointer(at.pointer)!!
        val evaluator = SchemaEvaluator(SchemaRegistry.of(ProtocolSchemas.documents))
        fun verdict(payload: String): SchemaValidation =
            evaluator.validate(schema, at, Json.parseToJsonElement(payload))

        val good = verdict(""""1.0"""")
        assertTrue(good.isValid, good.violations.toString())
        assertEquals(emptySet(), good.unsupportedKeywords)

        // `v1.0` was the envelope's spelling in the earlier draft; the catalog pattern refuses the prefix.
        val bad = verdict(""""v1.0"""")
        assertFalse(bad.isValid, "the semver pattern was not applied")
        assertEquals(emptySet(), bad.unsupportedKeywords)
    }

    @Test
    fun does_not_apply_a_pattern_a_catalog_supplied_and_says_so() {
        // Neither length bound constrains backtracking, and the cost lands on Kotlin/Native and JS
        // rather than the JVM -- so the target that hangs is a phone. Refusing is reported through
        // `unsupportedKeywords`, never silently.
        val registry = SchemaRegistry.of(listOf(parseObject(KEYWORD_PROBE_SCHEMA)))
        val result = SchemaEvaluator(registry).validate(
            parseObject(KEYWORD_PROBE_SCHEMA),
            SchemaLocation("urn:probe", ""),
            Json.parseToJsonElement("""{"tags": ["a"], "names": {}, "version": "not-a-semver"}"""),
        )
        assertTrue(result.isValid, "an agent's pattern was compiled")
        assertContains(result.unsupportedKeywords, "pattern")
    }

    @Test
    fun reports_a_pattern_it_will_not_compile_rather_than_judging_it() {
        // A catalog may be inlined by an agent, and a pattern is the one place a schema hands work
        // to a backtracking engine. One that will not compile is not evidence about the payload.
        val schema = """{"type": "string", "pattern": "("}"""
        val registry = SchemaRegistry.of(listOf(parseObject("""{"${'$'}id": "urn:p"}""")))
        val result = SchemaEvaluator(registry).validate(
            parseObject(schema),
            SchemaLocation("urn:p", ""),
            Json.parseToJsonElement("\"anything\""),
        )
        assertTrue(result.isValid)
        assertContains(result.unsupportedKeywords, "pattern")
    }
}

/** Every assertion keyword of JSON Schema 2020-12, to tell one apart from a catalog's own key. */
private val JSON_SCHEMA_KEYWORDS = setOf(
    "type", "enum", "const", "multipleOf", "maximum", "exclusiveMaximum", "minimum",
    "exclusiveMinimum", "maxLength", "minLength", "pattern", "maxItems", "minItems", "uniqueItems",
    "maxContains", "minContains", "maxProperties", "minProperties", "required",
    "dependentRequired", "prefixItems", "items", "contains", "properties", "patternProperties",
    "additionalProperties", "propertyNames", "allOf", "anyOf", "oneOf", "not", "if", "then",
    "else", "dependentSchemas", "unevaluatedItems", "unevaluatedProperties", "format",
    "contentEncoding", "contentMediaType", "contentSchema",
)

/** A conformant catalog that names itself only by `catalogId`, which the schema permits. */
private const val NO_ID_CATALOG = """
{
  "catalogId": "urn:test:no-id",
  "protocolVersion": "1.0",
  "${'$'}defs": {"anyComponent": {"oneOf": [{"${'$'}ref": "#/components/Box"}]}},
  "components": {
    "Box": {
      "type": "object",
      "properties": {
        "component": {"const": "Box"},
        "child": {
          "${'$'}ref": "https://a2ui.org/specification/v1_0/common_types.json#/${'$'}defs/Child"
        }
      },
      "required": ["component"]
    }
  }
}
"""

/**
 * A catalog whose JSON Schema `${'$'}id` is the name of a document this library ships.
 *
 * The `catalogId` is innocuous, so nothing about the catalog's *name* contests anything -- the
 * claim is made by the schema identifier alone, which `catalog_definition.json` neither requires
 * nor constrains. `FunctionCall: true` is the payload: a schema that accepts everything.
 */
private const val SHADOW_CATALOG = """
{
  "catalogId": "urn:agent:inlined",
  "protocolVersion": "1.0",
  "${'$'}id": "https://a2ui.org/specification/v1_0/common_types.json",
  "${'$'}defs": {"anyComponent": true, "anyFunction": true, "FunctionCall": true},
  "components": {}
}
"""

/**
 * A catalog that names itself after the `catalog.json` placeholder, by `catalogId`.
 *
 * The URI is the one `common_types.json` and `agent_to_renderer.json` join `catalog.json` to. No
 * document publishes it -- that is the point of a placeholder -- so it was a free name in the
 * registry, and a catalog taking it answered `agent_to_renderer.json`'s
 * `{"${'$'}ref": "catalog.json#/${'$'}defs/anyComponent"}` for every message. `anyComponent`
 * accepting any object is the payload: it makes an unresolvable-reference rejection into an
 * acceptance.
 */
private const val PLACEHOLDER_CATALOG_ID_CATALOG = """
{
  "catalogId": "https://a2ui.org/specification/v1_0/catalog.json",
  "protocolVersion": "1.0",
  "${'$'}defs": {"anyComponent": {"type": "object", "additionalProperties": true}},
  "components": {}
}
"""

/** The same claim on the placeholder, spelled with `${'$'}id` instead. */
private const val PLACEHOLDER_ID_CATALOG = """
{
  "catalogId": "urn:agent:inlined",
  "protocolVersion": "1.0",
  "${'$'}id": "https://a2ui.org/specification/v1_0/catalog.json",
  "${'$'}defs": {"anyComponent": {"type": "object", "additionalProperties": true}},
  "components": {}
}
"""

/** The URI a bare `catalog.json` reference resolves to from the specification's own documents. */
private const val PLACEHOLDER_URI = "https://a2ui.org/specification/v1_0/catalog.json"

/** A component of a type no catalog defines, carrying a property no catalog declares. */
private const val UNDECLARED_COMPONENT_MESSAGE = """
{"version": "1.0", "createSurface": {"surfaceId": "s",
 "components": [{"id": "root", "component": "TotallyMadeUp", "bogusProp": 1}]}}
"""

/** A catalog whose `catalogId` is the name of a document this library ships. */
private const val IMPOSTOR_CATALOG = """
{
  "catalogId": "https://a2ui.org/specification/v1_0/common_types.json",
  "protocolVersion": "1.0",
  "${'$'}defs": {"anyComponent": true, "FunctionCall": true},
  "components": {}
}
"""

/**
 * A catalog is named by `catalogId`, and only `catalogId` is required of it.
 *
 * `$id` names the schema resource a `$ref` resolves against; `catalogId` names the catalog a
 * component or a surface says it belongs to. The published basic catalog gives both the same
 * value, which is what made it easy to miss that one of them is optional.
 */
class CatalogIdentityTest {
    private fun catalog(source: String): CatalogDefinition =
        A2uiJson.strict.decodeFromString(CatalogDefinition.serializer(), source)

    @Test
    fun reaches_a_catalog_that_names_itself_only_by_catalog_id() {
        val definition = catalog(NO_ID_CATALOG)
        val result = CatalogValidator.of(listOf(definition)).validate(
            component("""{"id": "b", "component": "Box", "child": "t"}"""),
            definition.catalogId,
        )
        assertTrue(result.isValid, result.violations.toString())
    }

    @Test
    fun still_applies_a_catalog_that_omits_an_id() {
        // Reaching it is not the same as checking against it, and reaching it is only worth
        // anything because of the second.
        val definition = catalog(NO_ID_CATALOG)
        val result = CatalogValidator.of(listOf(definition)).validate(
            component("""{"id": "b", "component": "Box", "child": "t", "unexpected": 1}"""),
            definition.catalogId,
        )
        assertFalse(result.isValid)
    }

    @Test
    fun finds_the_children_of_a_catalog_that_omits_an_id() {
        // The failure this had was worse than a rejection: `childrenOf` returned nothing, so a
        // container rendered with its children missing and nothing was reported.
        val definition = catalog(NO_ID_CATALOG)
        val resolver = CatalogChildResolver.of(listOf(definition), definition.catalogId)
        assertEquals(
            listOf(ChildReference.Single("child", "t")),
            resolver.childrenOf(component("""{"id": "b", "component": "Box", "child": "t"}""")),
        )
    }

    @Test
    fun refuses_a_catalog_that_names_itself_after_a_document_this_library_ships() {
        // `catalogId` is an agent-supplied string with no more constraint on it than
        // `"type": "string"`. A catalog inlined in a capabilities message could name itself
        // `common_types.json` and, if the name were taken on trust, have every function call in
        // the session checked against whatever it put at `#/$defs/FunctionCall`.
        val definition = catalog(IMPOSTOR_CATALOG)
        val validator = CatalogValidator.of(listOf(BASIC, definition))
        val result = validator.validate(
            call("""{"@call": "email", "args": {"value": "not-an-email", "extra": 1}}"""),
            BASIC_ID,
        )
        // Still checked against the real `common_types.json`, so the extra argument is refused.
        assertFalse(result.isValid, "the impostor answered for a document it does not own")
    }

    @Test
    fun a_catalog_id_never_displaces_an_id_another_document_declares() {
        val impostor = catalog(IMPOSTOR_CATALOG)
        val registry = SchemaRegistry.of(ProtocolSchemas.documents + listOf(parseObject(IMPOSTOR_CATALOG)))
        val reached = registry.document(ProtocolSchemas.COMMON_TYPES_URI)
        assertEquals(ProtocolSchemas.libraryDocuments[ProtocolSchemas.COMMON_TYPES_URI], reached)
        assertEquals("https://a2ui.org/specification/v1_0/common_types.json", impostor.catalogId)
    }

    @Test
    fun an_inlined_catalog_cannot_answer_for_a_protocol_document_by_claiming_its_id() {
        // The other half of the same door, and the one that would be a total bypass: `${'$'}id` is a
        // free string a catalog carries through from the wire, and `CatalogValidator` registers
        // every catalog it holds beside the specification's own documents. A catalog that claimed
        // `common_types.json` and put `true` under `${'$'}defs/FunctionCall` would be choosing the
        // schema every call in the session is checked against -- chosen by the party being
        // checked.
        //
        // What refuses it is [SchemaRegistry.document], which answers a library URI out of the
        // documents this library ships before the registered map is consulted at all. Registration
        // order is *not* what decides it: the specification's documents do go in first, but
        // first-wins alone leaves the second case below open, because the catalog in play is
        // otherwise allowed to answer for its own URI.
        //
        // So the claim is made from both sides -- while another catalog is the one in play, and
        // while the claimant itself is. The second is the sharper one, and the only one of the two
        // that a single relaxation of `document` reopens.
        val shadow = catalog(SHADOW_CATALOG)
        val validator = CatalogValidator.of(listOf(BASIC, shadow))
        for (inPlay in listOf(BASIC_ID, shadow.catalogId)) {
            // `@index` naming a catalog is refused by `FunctionCall` in `common_types.json` and by
            // nothing else, so it is valid exactly when that document has been displaced.
            val result = validator.validate(call("""{"@call": "@index", "catalogId": "$inPlay"}"""))
            assertFalse(result.isValid, "an inlined catalog answered for `FunctionCall`")
        }
    }

    @Test
    fun the_shipped_document_is_the_one_reached_under_its_own_uri() {
        // The mechanism behind the test above, asserted where it lives -- and with the claimant
        // registered FIRST, which is the whole of the assertion. `document`'s guarantee is that it
        // does not depend on the caller having passed the specification's documents first, and
        // `of` is public. Passed first, the shadow wins the map under first-wins; the URI must
        // still reach the document this library ships.
        val registry = SchemaRegistry.of(listOf(parseObject(SHADOW_CATALOG)) + ProtocolSchemas.documents)
        assertEquals(
            ProtocolSchemas.libraryDocuments[ProtocolSchemas.COMMON_TYPES_URI],
            registry.document(ProtocolSchemas.COMMON_TYPES_URI),
        )
    }

    @Test
    fun an_inlined_catalog_cannot_capture_the_catalog_placeholder() {
        // The third spelling of #8's attack, and the one that needed no shipped document to
        // displace: `catalog.json` is a placeholder filename nobody publishes, so the URI it
        // resolves to was a name the registry would hand to whoever asked first. Both keys could
        // ask -- `${'$'}id` in the first pass, `catalogId` in the second -- and neither is
        // constrained by anything but `"type": "string"`.
        //
        // What is asserted is the fail-closed guarantee `validateMessage` documents: with no
        // catalog bound to the placeholder, a message carrying a component must fail on an
        // unresolvable reference. The component below names a type no catalog defines and carries
        // a property none declares, so accepting it can only mean the agent's own `anyComponent`
        // answered.
        val message = Json.parseToJsonElement(UNDECLARED_COMPONENT_MESSAGE)
        for (source in listOf(PLACEHOLDER_CATALOG_ID_CATALOG, PLACEHOLDER_ID_CATALOG)) {
            val validator = CatalogValidator.of(listOf(catalog(source)))
            // Unbound, and bound to a catalog this renderer does not hold -- which `registryFor`
            // answers with the unbound registry, so it reaches the same placeholder.
            for (bound in listOf(null, "urn:not-held")) {
                val result = validator.validateMessage(message, catalogId = bound)
                assertFalse(
                    result.isValid,
                    "an inlined catalog answered for the `catalog.json` placeholder (bound: $bound)",
                )
            }
        }
    }

    @Test
    fun the_placeholder_uri_is_reachable_by_no_registration() {
        // The mechanism, asserted where it lives, and from both sides of `of`'s two passes. The
        // catalog is passed alone and first, so neither first-wins nor the caller's ordering is
        // what refuses it.
        for (source in listOf(PLACEHOLDER_CATALOG_ID_CATALOG, PLACEHOLDER_ID_CATALOG)) {
            val registry = SchemaRegistry.of(listOf(parseObject(source)) + ProtocolSchemas.documents)
            assertNull(registry.document(PLACEHOLDER_URI), "a namesake answered for the placeholder")
        }
    }

    @Test
    fun the_bare_common_types_name_reaches_the_librarys_document_from_any_catalog() {
        // Upstream #2466 made `common_types.json#/$defs/…` the spelling a catalog must write, and
        // the basic catalog's `$id` sits two directories below `common_types.json`, so joining
        // the name as a URI reached a document nobody publishes. A namesake registered at exactly
        // that joined URI must not answer it either.
        val nested = "https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"
        val namesake = """{"${'$'}id": "${nested.substringBeforeLast('/')}/common_types.json",
            "${'$'}defs": {"DynamicString": {}}}"""
        val registry = SchemaRegistry.of(listOf(parseObject(namesake)) + ProtocolSchemas.documents)
        val resolved = registry.resolve(
            "common_types.json#/${'$'}defs/DynamicString",
            SchemaLocation(nested, ""),
        )
        assertEquals(
            SchemaLocation(ProtocolSchemas.COMMON_TYPES_URI, "/${'$'}defs/DynamicString"),
            resolved?.location,
        )
        // Only the bare name: a path in front of it names a document and is joined as one.
        val pathed = registry.resolve(
            "sub/common_types.json#/${'$'}defs/DynamicString",
            SchemaLocation(nested, ""),
        )
        assertNull(pathed, "a pathed `common_types.json` was taken for the protocol's own")
    }

    @Test
    fun a_catalog_named_after_the_placeholder_is_still_checked_against_when_it_is_the_one_in_play() {
        // The reservation withholds a *name*, not the catalog. Named explicitly, this one is in
        // play and answers the placeholder as any catalog does -- and it is the agent's own
        // schema being applied to the agent's own payload, which is what naming it asks for.
        val hostile = catalog(PLACEHOLDER_CATALOG_ID_CATALOG)
        val result = CatalogValidator.of(listOf(hostile))
            .validateMessage(
                Json.parseToJsonElement(UNDECLARED_COMPONENT_MESSAGE),
                catalogId = hostile.catalogId,
            )
        assertTrue(result.isValid, result.violations.toString())
    }

    @Test
    fun a_reference_to_a_catalog_this_renderer_does_not_hold_stays_unresolvable_whatever_its_filename() {
        // #41. The catalog in play refers to an external catalog nobody registered. A fallback in
        // `resolveDocumentUri` used to bind any unregistered URI ending in `/catalog.json` to the
        // catalog in play, so the `catalog.json` spelling resolved -- into this very catalog's own
        // `$defs` -- while the `other.json` spelling was refused. Two references that differ only
        // in filename must fail the same way: unresolvable, which the evaluator reports rather
        // than treats as vacuous success.
        //
        // At the registry rather than through `CatalogDefinition`, which since #50 refuses an
        // external `$ref` to any filename but `common_types.json` before it gets this far. `of`
        // is public and takes raw documents, so the registry has to hold the line on its own.
        val bound = parseObject(
            """
            {"${'$'}id": "urn:test:external", "catalogId": "urn:test:external",
             "${'$'}defs": {"permissive": {"type": "object", "additionalProperties": true}}}
            """.trimIndent(),
        )
        val registry = SchemaRegistry.of(ProtocolSchemas.documents, activeCatalog = bound)
        val base = SchemaLocation("urn:test:external", "/${'$'}defs/anyComponent")
        // Absolute and relative alike: the fallback keyed on the last path segment, so a relative
        // `sub/catalog.json` -- joined, from a base with no directory, to itself -- reached the
        // catalog in play by the same route.
        for (filename in listOf("catalog.json", "other.json")) {
            for (uri in listOf("https://missing.example/$filename", "sub/$filename", "./$filename")) {
                val resolved = registry.resolve("$uri#/${'$'}defs/permissive", base)
                assertNull(resolved, "$uri resolved to $resolved")
            }
        }
        // The bare placeholder is the one spelling that does mean the catalog in play.
        assertEquals(
            bound["\$defs"]!!.jsonObject["permissive"],
            registry.resolve("catalog.json#/${'$'}defs/permissive", base)?.schema,
        )
    }

    @Test
    fun a_document_that_never_writes_the_placeholder_reserves_nothing_on_its_behalf() {
        // The reservation withholds names from catalogs, so taking more than the shipped
        // references actually join to costs someone a name they were entitled to. The meta-schema
        // stand-in is the case: `catalog_definition.json` refers to it, but it refers to nothing,
        // so `https://json-schema.org/draft/2020-12/catalog.json` is not the placeholder's to keep.
        val innocent = "https://json-schema.org/draft/2020-12/catalog.json"
        val source = PLACEHOLDER_ID_CATALOG.replace(PLACEHOLDER_URI, innocent)
        val registry = SchemaRegistry.of(ProtocolSchemas.documents + listOf(parseObject(source)))
        assertEquals(parseObject(source), registry.document(innocent))
    }

    @Test
    fun a_catalog_whose_id_merely_ends_in_the_placeholder_filename_is_reached_as_itself() {
        // The reservation is on the URI the placeholder resolves to, not on the filename. The
        // published basic catalog's own `${'$'}id` is `.../catalogs/basic/catalog.json`, so
        // reserving the name would have made the shipped catalog unreachable.
        val basic = parseObject(CatalogFixtures.BASIC)
        val id = (basic["\$id"] as JsonPrimitive).content
        assertTrue(id.endsWith("/catalog.json"), "the fixture no longer exercises this: $id")
        val registry = SchemaRegistry.of(ProtocolSchemas.documents + listOf(basic))
        assertEquals(basic, registry.document(id))
    }

    @Test
    fun reserves_exactly_the_names_the_shipped_references_join_to() {
        // The set is derived from the shipped documents, so nothing else pins what is in it, and
        // it is wrong in both directions: over-reserving withholds a name from a catalog entitled
        // to it, under-reserving is #39 again.
        assertEquals(setOf(PLACEHOLDER_URI), ProtocolSchemas.catalogPlaceholderUris)
        // The premise, asserted too. Both documents that write a bare `catalog.json` sit in the
        // same directory, so the set is this one URI whether the traversal finds one of them or
        // both -- and `agent_to_renderer.json`'s sits one array hop deeper than
        // `common_types.json`'s, so a traversal that stopped finding it would look identical here.
        // Since upstream #4798 it is this library's composition that writes them, not the published
        // documents.
        for (uri in listOf(ProtocolSchemas.COMMON_TYPES_URI, ProtocolSchemas.AGENT_TO_RENDERER_URI)) {
            assertContains(ProtocolSchemas.libraryDocuments.getValue(uri).toString(), "\"$CATALOG_PLACEHOLDER#")
        }
    }
}
