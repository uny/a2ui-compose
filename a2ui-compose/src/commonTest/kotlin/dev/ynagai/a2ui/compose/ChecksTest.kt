package dev.ynagai.a2ui.compose

import dev.ynagai.a2ui.core.protocol.A2uiJson
import dev.ynagai.a2ui.core.protocol.AgentToRendererMessage
import dev.ynagai.a2ui.core.protocol.Severity
import dev.ynagai.a2ui.core.protocol.ValidationResult
import dev.ynagai.a2ui.core.surface.EvaluationScope
import dev.ynagai.a2ui.core.surface.JsonPointer
import dev.ynagai.a2ui.core.surface.iterate
import dev.ynagai.a2ui.core.surface.RenderLimits
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `@checks`, evaluated without a composition.
 *
 * The specification describes a check's condition two ways -- as a `ValidationResult` object and as
 * a bare boolean -- and its own examples use both, so most of what is settled here is which shapes
 * are recognised and what each one means. The half that needs a screen -- a disabled button, a
 * captioned field -- is in the Material 3 module's tests.
 */
class ChecksTest {
    @Test
    fun a_passing_check_reports_nothing() {
        assertEquals(emptyList(), scopeFor("valid_email").checkFailures())
    }

    @Test
    fun a_failing_validation_result_reports_the_rule_s_message() {
        // `required` against `/blank`, which holds "". The result carries a `code` and no
        // `message`, so the message shown is the rule's own -- the fallback the schema calls for.
        val failures = scopeFor("blank_field").checkFailures()
        assertEquals(1, failures.size)
        assertEquals("Value is required", failures.single().message)
        assertEquals("REQUIRED", failures.single().code)
        assertEquals(Severity.ERROR, failures.single().severity)
    }

    @Test
    fun a_result_that_carries_its_own_message_wins_over_the_rule_s() {
        // A condition that is a *binding* rather than a function call: the data model holds a whole
        // `ValidationResult`, which is the form the protocol documents for a domain-specific check
        // like `validateCreditCard`. Its message is more specific than the rule's fallback, so it
        // is the one shown.
        val failures = scopeFor("bound_result").checkFailures()
        assertEquals("The card expiration date has passed.", failures.single().message)
        assertEquals("EXPIRED_CARD", failures.single().code)
    }

    @Test
    fun a_severity_the_result_names_is_kept_and_does_not_disable() {
        val failures = scopeFor("warned").checkFailures()
        assertEquals(Severity.WARNING, failures.single().severity)
        // The distinction the severity exists for: a warning is shown and the action stays
        // available. A renderer that gated on "any failure" would take the button away for it.
        assertTrue(!failures.hasError(), "a warning alone should not disable anything")
        assertEquals("Looks unusual", failures.firstMessage()?.message)
    }

    @Test
    fun a_bare_boolean_condition_is_read_as_a_validity() {
        // The implementation guide's reading of the same five functions: `true`/`false` rather than
        // an object. Here the data model simply holds `false`, which a renderer that only
        // understood the object form would silently treat as unreadable and pass.
        val failures = scopeFor("bare_boolean").checkFailures()
        assertEquals("Not allowed", failures.single().message)
        assertEquals(Severity.ERROR, failures.single().severity)
    }

    @Test
    fun a_condition_with_nothing_behind_it_yet_does_not_fail() {
        // A path with nothing behind it is ordinary progressive rendering, before the
        // `updateDataModel` carrying it has arrived. A renderer that counted it as a failure would
        // disable a button for a payload that never said anything was wrong.
        assertEquals(emptyList(), scopeFor("absent_path").checkFailures())
    }

    @Test
    fun a_path_that_holds_an_explicit_null_fails_with_the_rule_s_message() {
        // #134. The agent wrote a value there, and `null` is not "valid": the upstream SDKs read it
        // as `false`. Skipping it, as this did before, removed the rule and left the `Button` it
        // gates enabled. The null is written inside the root object, because a write of `null` to
        // the member itself deletes it -- and then it is absent, not null (asserted first, so the
        // failure below is about an explicit null and not about a fixture that lost it).
        val scope = scopeFor("explicit_null")
        assertEquals(JsonNull, scope.surface!!.dataModel["explicitNull"])
        val failures = scope.checkFailures()
        assertEquals(listOf(A2uiCheckFailure("Check this", null, Severity.ERROR)), failures)
        assertTrue(failures.hasError(), "an explicit null must hold the gate shut")
    }

    @Test
    fun an_array_slot_that_holds_null_fails_and_one_past_the_end_is_absent() {
        // An array slot that exists and holds `null` -- what a deleted element or the padding
        // before a far index leaves behind (write rule 6) -- is a value, so it fails. An index past
        // the end reaches nothing, which is the progressive-rendering case and is still skipped.
        assertEquals(listOf("Check this"), scopeFor("array_hole").checkFailures().map { it.message })
        assertEquals(emptyList(), scopeFor("past_the_array").checkFailures())
    }

    @Test
    fun a_function_that_returns_null_fails() {
        // `formatNumber` over a value that has not arrived answers `null` rather than raising. The
        // condition is a call, not a path, so there is no "not arrived yet" to wait for: what came
        // back is not a validity, and the rule fails.
        val failures = scopeFor("function_returning_null").checkFailures()
        assertEquals(listOf("Check this"), failures.map { it.message })
        assertTrue(failures.hasError())
    }

    @Test
    fun a_relative_path_is_looked_up_in_the_template_scope_it_renders_in() {
        // Inside a list template a relative `@path` resolves against the item. The absent-or-null
        // question has to be asked there too: `flag` on item 0 is an explicit null and fails,
        // `missing` is not on the item at all and is skipped. Asked at the root instead, both
        // would be absent and both would be skipped.
        val item = EvaluationScope.Root.iterate(JsonPointer.parse("/rows"), 0)
        assertEquals(listOf("Check this"), scopeFor("relative_null", item).checkFailures().map { it.message })
        assertEquals(emptyList(), scopeFor("relative_absent", item).checkFailures())
    }

    @Test
    fun a_failing_result_with_null_or_unknown_fields_still_fails() {
        // #132. Each of these decoded strictly as nothing, and the rule was dropped -- an open
        // gate. Upstream's three `checks` binders (TS `extractValidationResult`, Python
        // `_process_rule_val`, Swift `makePathBoundCheck`) all read each one as a failure: a `null`
        // message falls back to the rule's, a non-string `code` is absent, and a severity the
        // protocol does not define is an error.
        val cases = mapOf(
            "null_message" to A2uiCheckFailure("Check this", null, Severity.ERROR),
            "unknown_severity" to A2uiCheckFailure("Check this", null, Severity.ERROR),
            "numeric_code" to A2uiCheckFailure("Own message", null, Severity.ERROR),
        )
        for ((id, expected) in cases) {
            val failures = scopeFor(id).checkFailures()
            assertEquals(listOf(expected), failures, id)
            assertTrue(failures.hasError(), "$id should disable the action it gates")
        }
    }

    @Test
    fun the_reader_takes_any_object_with_a_boolean_valid() {
        // Directly, so that the `null`s are certainly on the object: a data model write may treat a
        // `null` member differently from the value that reached `checks` in a real payload.
        fun read(json: String) = readValidationResult(A2uiJson.strict.parseToJsonElement(json).jsonObject)
        assertEquals(
            ValidationResult(valid = false),
            read("""{"valid":false,"message":null,"code":null,"severity":null}"""),
        )
        assertEquals(
            ValidationResult(valid = true, severity = Severity.ERROR),
            read("""{"valid":true,"severity":"fatal"}"""),
        )
        assertEquals(ValidationResult(valid = false, severity = Severity.ERROR), read("""{"valid":false,"severity":3}"""))
        assertEquals(
            ValidationResult(valid = false, message = "m", severity = Severity.WARNING,
                additional = mapOf("field" to JsonPrimitive("card"))),
            read("""{"valid":false,"code":5,"message":"m","severity":"warning","field":"card"}"""),
        )
        for (notOne in listOf("""{"valid":"true"}""", """{"valid":null}""", """{"message":"x"}""", """{"valid":1}""")) {
            assertEquals(null, read(notOne), notOne)
        }
    }

    @Test
    fun a_passing_result_with_null_or_unknown_fields_passes() {
        // The same leniency in the other direction: `valid` decides, the other fields do not. All
        // three upstream SDKs pass `null_message_passes`. `unknown_severity_passes` passes in TS
        // and Swift and the protocol prose; Python's strict `ValidationResult` model is the one
        // reading that rejects it.
        for (id in listOf("null_message_passes", "unknown_severity_passes")) {
            assertEquals(emptyList(), scopeFor(id).checkFailures(), id)
        }
    }

    @Test
    fun a_condition_that_is_not_a_validity_is_read_by_the_coercion_table() {
        // Before #132 every one of these dropped the rule, and a dropped rule is an open gate.
        // `a2ui_protocol.md`, "`DynamicBoolean` and `CheckRule` Coercion", rule 3, says what each
        // shape means, and a `false` reading takes the rule's message and `error` (rule 2).
        // Upstream does not agree here -- Swift fails all of them, TS and Python read JavaScript /
        // Python truthiness, which passes `"false"` and `[true]` -- so this follows the prose.
        for (id in listOf("not_a_validity", "string_false", "a_zero", "an_array", "object_without_valid", "string_valid")) {
            val failures = scopeFor(id).checkFailures()
            assertEquals(listOf("Check this"), failures.map { it.message }, id)
            assertTrue(failures.hasError(), "$id should disable the action it gates")
        }
        for (id in listOf("string_true_any_case", "a_number")) {
            assertEquals(emptyList(), scopeFor(id).checkFailures(), id)
        }
    }

    @Test
    fun a_zero_of_any_spelling_fails() {
        // Rule 3 says a number is `true` unless it is zero. `0.0` and `-0` are zero too, and a
        // reading that compared the literal instead of the value would let them through.
        for (id in listOf("a_float_zero", "a_negative_zero")) {
            val failures = scopeFor(id).checkFailures()
            assertEquals(listOf("Check this"), failures.map { it.message }, id)
            assertTrue(failures.hasError(), "$id should disable the action it gates")
        }
    }

    @Test
    fun a_logic_function_over_a_value_that_is_not_a_validity_fails_closed() {
        // The coercion table above applies to a bare condition only. `and`/`or`/`not` in core
        // accept a boolean or a validity and raise on anything else, so `"TRUE"` under `and` and
        // `0` under `not` -- which the table would read as passing -- raise, and a raising
        // condition fails. Pinned so that the divergence is visible, and so that it stays on the
        // closed side until the logic functions read the same table.
        for (id in listOf("and_of_a_string_true", "not_of_a_zero")) {
            val failures = scopeFor(id).checkFailures()
            assertEquals(listOf("Check this"), failures.map { it.message }, id)
            assertTrue(failures.hasError(), "$id should disable the action it gates")
        }
        // The control: the same bound shape over a boolean passes, so the two failures above come
        // from the value, not from `and`/`not` failing to resolve the `@path` inside them.
        assertEquals(emptyList(), scopeFor("and_of_a_true").checkFailures())
    }

    @Test
    fun a_condition_that_raises_is_a_failure_rather_than_a_skip() {
        // The other half, and the half the user controls. `regex` refuses a subject past
        // `maxSubjectLength`, so a rule gating a `Button` on a field's contents raises the moment
        // the user pastes more than the evaluator will look at. Skipping it -- which is what
        // "cannot be evaluated does not fail" used to mean -- deleted the rule and re-enabled the
        // button, letting anyone through the gate by typing past it.
        val failures = scopeFor("subject_too_long").checkFailures()
        assertEquals("Letters and digits only", failures.single().message)
        assertTrue(failures.hasError(), "a check the user broke must still hold the gate shut")

        // The same rule passes when the subject is short enough, so the failure above is the
        // limit talking and not the rule being permanently broken.
        assertEquals(emptyList(), scopeFor("subject_short_enough").checkFailures())

        // And the cost, stated: a function this evaluator does not have now disables the action
        // rather than being ignored. That is the agent's mistake failing safe and loudly.
        assertTrue(scopeFor("unknown_function").checkFailures().hasError())
    }

    @Test
    fun a_component_with_no_checks_reports_nothing() {
        assertEquals(emptyList(), scopeFor("plain").checkFailures())
    }

    @Test
    fun rules_under_the_key_older_agents_write_are_still_read() {
        assertEquals("Old key", scopeFor("legacy_checks").checkFailures().single().message)
        // The current key wins outright. Reading both would apply rules the validator refuses.
        assertEquals(listOf("New key"), scopeFor("both_checks").checkFailures().map { it.message })
    }

    @Test
    fun every_failing_rule_is_reported_in_the_order_it_was_written() {
        // Both rules on the field fail. The order matters because an input shows the first message
        // that has one, and the agent's order is the only ranking there is.
        val failures = scopeFor("two_failures").checkFailures()
        assertEquals(listOf("first", "second"), failures.map { it.message })
    }

    @Test
    fun a_rule_that_will_not_decode_costs_only_its_own_rule() {
        // The list is decoded one rule at a time, so an unreadable rule cannot take a readable one
        // down with it. Read as a whole `ListSerializer` this returns nothing at all -- and
        // "nothing failing" is what re-enables a `Button` the agent gated, which is a validation
        // bypass rather than the degradation the API promises.
        //
        // Two ways to be unreadable, both of which `A2uiJson.strict` refuses for the whole array:
        // a rule carrying a key `CheckRule` does not model, and a `condition` that is not a
        // `BoundValue`. Either one is written *before* the real rule, so an implementation that
        // stopped at the first failure would report nothing.
        for (id in listOf("unknown_key_first", "bad_condition_first")) {
            val failures = scopeFor(id).checkFailures()
            assertEquals(listOf("Value is required"), failures.map { it.message }, "$id")
            assertTrue(failures.hasError(), "$id should still disable the action it gates")
        }
    }

    @Test
    fun an_error_is_shown_ahead_of_a_warning_the_agent_happened_to_write_first() {
        // Both fail. The warning is written first, so the agent's own order would put it on screen
        // -- and the error, which is also what disables the `Button` this field feeds, would never
        // be shown at all: a greyed-out action with a field drawn as a mild remark beside it.
        // Within one severity the agent's order still decides; only an error jumps the queue.
        val failures = scopeFor("warning_before_error").checkFailures()
        assertEquals(listOf("Looks unusual", "Value is required"), failures.map { it.message })
        assertEquals("Value is required", failures.firstMessage()?.message)
        assertTrue(failures.hasError())
    }

    private fun scopeFor(
        componentId: String,
        evaluationScope: EvaluationScope = EvaluationScope.Root,
    ): A2uiComponentScope {
        val renderer = A2uiRenderer(A2uiRendererConfig.Default
            .withClock({ "2026-08-30T00:00:00Z" }),
        ).also { it.applyAll(MESSAGES) }
        return A2uiComponentScope(
            renderer = renderer,
            surfaceId = SURFACE,
            component = renderer.state.surfaces.getValue(SURFACE).components.getValue(componentId),
            evaluationScope = evaluationScope,
            budget = { RenderLimits.DEFAULT.maxInstances },
            onMessage = {},
        )
    }

    private companion object {
        const val SURFACE = "s"

        val MESSAGES: List<AgentToRendererMessage> = listOf(
            """{"version":"1.0","createSurface":{"surfaceId":"$SURFACE","catalogId":"CATALOG_ID"}}""",
            """
            {"version":"1.0","updateDataModel":{"surfaceId":"$SURFACE","value":{
              "email":"ada@example.com",
              "blank":"",
              "allowed":false,
              "card":{"valid":false,"code":"EXPIRED_CARD","message":"The card expiration date has passed."},
              "unusual":{"valid":false,"severity":"warning","message":"Looks unusual"},
              "note":"not a validity",
              "long":"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx",
              "short":"OK123",
              "nullMessage":{"valid":false,"message":null,"code":null,"severity":null},
              "unknownSeverity":{"valid":false,"severity":"fatal"},
              "numericCode":{"valid":false,"code":5,"message":"Own message"},
              "nullMessagePasses":{"valid":true,"message":null},
              "unknownSeverityPasses":{"valid":true,"severity":"fatal"},
              "noValid":{"message":"no verdict here"},
              "stringValid":{"valid":"true"},
              "aNumber":1,
              "aZero":0,
              "stringTrue":"TRUE",
              "stringFalse":"false",
              "anArray":[true],
              "aFloatZero":0.0,
              "aNegativeZero":-0,
              "aTrue":true,
              "explicitNull":null,
              "withHole":[true,null],
              "rows":[{"flag":null}]
            }}}
            """.trimIndent(),
            """
            {"version":"1.0","updateComponents":{"surfaceId":"$SURFACE","components":[
              {"id":"plain","component":"TextField","label":"Plain"},
              {"id":"legacy_checks","component":"TextField","label":"Old",
               "checks":[{"condition":{"@path":"/allowed"},"message":"Old key"}]},
              {"id":"both_checks","component":"TextField","label":"Both",
               "@checks":[{"condition":{"@path":"/allowed"},"message":"New key"}],
               "checks":[{"condition":{"@path":"/allowed"},"message":"Old key"}]},
              {"id":"valid_email","component":"TextField","label":"Email","value":{"@path":"/email"},
               "@checks":[{"condition":{"@call":"email","args":{"value":{"@path":"/email"}}},
                          "message":"Invalid email"}]},
              {"id":"blank_field","component":"TextField","label":"Name","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"required","args":{"value":{"@path":"/blank"}}},
                          "message":"Value is required"}]},
              {"id":"bound_result","component":"TextField","label":"Card","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/card"},"message":"Check your card"}]},
              {"id":"warned","component":"TextField","label":"Amount","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/unusual"}}]},
              {"id":"bare_boolean","component":"CheckBox","label":"Agree","value":{"@path":"/allowed"},
               "@checks":[{"condition":{"@path":"/allowed"},"message":"Not allowed"}]},
              {"id":"unknown_function","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"noSuchFunction","args":{"value":{"@path":"/blank"}}},
                          "message":"never shown"}]},
              {"id":"not_a_validity","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/note"},"message":"Check this"}]},
              {"id":"null_message","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/nullMessage"},"message":"Check this"}]},
              {"id":"unknown_severity","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/unknownSeverity"},"message":"Check this"}]},
              {"id":"numeric_code","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/numericCode"},"message":"Check this"}]},
              {"id":"null_message_passes","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/nullMessagePasses"},"message":"Check this"}]},
              {"id":"unknown_severity_passes","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/unknownSeverityPasses"},"message":"Check this"}]},
              {"id":"a_number","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/aNumber"},"message":"Check this"}]},
              {"id":"a_zero","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/aZero"},"message":"Check this"}]},
              {"id":"string_true_any_case","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/stringTrue"},"message":"Check this"}]},
              {"id":"string_false","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/stringFalse"},"message":"Check this"}]},
              {"id":"an_array","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/anArray"},"message":"Check this"}]},
              {"id":"object_without_valid","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/noValid"},"message":"Check this"}]},
              {"id":"string_valid","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/stringValid"},"message":"Check this"}]},
              {"id":"a_float_zero","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/aFloatZero"},"message":"Check this"}]},
              {"id":"a_negative_zero","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/aNegativeZero"},"message":"Check this"}]},
              {"id":"and_of_a_string_true","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"and","args":{"values":[{"@path":"/stringTrue"}]}},"message":"Check this"}]},
              {"id":"and_of_a_true","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"and","args":{"values":[{"@path":"/aTrue"}]}},"message":"Check this"}]},
              {"id":"not_of_a_zero","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"not","args":{"value":{"@path":"/aZero"}}},"message":"Check this"}]},
              {"id":"absent_path","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/nothing/here"},"message":"never shown"}]},
              {"id":"explicit_null","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/explicitNull"},"message":"Check this"}]},
              {"id":"array_hole","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/withHole/1"},"message":"Check this"}]},
              {"id":"past_the_array","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/withHole/5"},"message":"never shown"}]},
              {"id":"function_returning_null","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"formatNumber","args":{"value":{"@path":"/nothing/here"}}},
                          "message":"Check this"}]},
              {"id":"relative_null","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"flag"},"message":"Check this"}]},
              {"id":"relative_absent","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"missing"},"message":"never shown"}]},
              {"id":"subject_too_long","component":"TextField","label":"X","value":{"@path":"/long"},
               "@checks":[{"condition":{"@call":"regex","args":{"pattern":"^[A-Z0-9]+$","value":{"@path":"/long"}}},
                          "message":"Letters and digits only"}]},
              {"id":"subject_short_enough","component":"TextField","label":"X","value":{"@path":"/short"},
               "@checks":[{"condition":{"@call":"regex","args":{"pattern":"^[A-Z0-9]+$","value":{"@path":"/short"}}},
                          "message":"Letters and digits only"}]},
              {"id":"warning_before_error","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/unusual"}},
                         {"condition":{"@call":"required","args":{"value":{"@path":"/blank"}}},
                          "message":"Value is required"}]},
              {"id":"unknown_key_first","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@path":"/allowed"},"message":"never shown","severity":"error"},
                         {"condition":{"@call":"required","args":{"value":{"@path":"/blank"}}},
                          "message":"Value is required"}]},
              {"id":"bad_condition_first","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":true,"message":"never shown"},
                         {"condition":{"@call":"required","args":{"value":{"@path":"/blank"}}},
                          "message":"Value is required"}]},
              {"id":"two_failures","component":"TextField","label":"X","value":{"@path":"/blank"},
               "@checks":[{"condition":{"@call":"required","args":{"value":{"@path":"/blank"}}},"message":"first"},
                         {"condition":{"@call":"email","args":{"value":{"@path":"/blank"}}},"message":"second"}]}
            ]}}
            """.trimIndent(),
        ).map { text ->
            A2uiJson.strict.decodeFromString(
                AgentToRendererMessage.serializer(),
                text.replace("CATALOG_ID", BasicCatalog.id),
            )
        }
    }
}
