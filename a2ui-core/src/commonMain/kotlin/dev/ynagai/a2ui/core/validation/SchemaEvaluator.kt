package dev.ynagai.a2ui.core.validation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Checks a JSON value against the subset of JSON Schema 2020-12 that A2UI v1.0 actually uses.
 *
 * **This is not a general JSON Schema validator and must not be described as one.** It implements
 * the keywords the published schemas assert with, listed in [SUPPORTED_KEYWORDS], and reports any
 * other keyword it meets through [SchemaValidation.unsupportedKeywords] rather than pretending to
 * have applied it. The distinction matters because the failure mode of a partial validator is
 * silent acceptance: a catalog that constrains a property with a keyword this does not know would
 * validate against nothing at all, and the payload would render.
 *
 * The scope was chosen by reading the keywords out of the published documents rather than by
 * picking a plausible subset — see the test that asserts the basic catalog stays inside it.
 *
 * Instances are agent-controlled, and so are the schemas once a catalog may be inlined in a
 * capabilities message. Everything here is therefore bounded by [ValidationLimits] rather than by
 * the shape of the input, and no value from the instance is ever copied into a message
 * ([SchemaViolation]).
 */
public class SchemaEvaluator(
    private val registry: SchemaRegistry,
    private val limits: ValidationLimits = ValidationLimits.DEFAULT,
) {
    /**
     * Whether [instance] satisfies the schema at [schema], which is read from [location]'s
     * document so that a relative `$ref` inside it resolves against the right base.
     */
    public fun validate(
        schema: JsonElement,
        location: SchemaLocation,
        instance: JsonElement,
    ): SchemaValidation {
        val run = Run()
        val outcome = try {
            run.evaluate(schema, location, instance, InstancePath.ROOT, depth = 0, collect = true)
        } catch (exhausted: BudgetExhausted) {
            return SchemaValidation(
                violations = listOf(exhausted.violation),
                unsupportedKeywords = run.unsupported,
                truncated = true,
            )
        }
        return SchemaValidation(
            violations = outcome.violations,
            unsupportedKeywords = run.unsupported,
            truncated = run.truncated,
        )
    }

    /**
     * One validation's mutable state.
     *
     * The budget is held here rather than per subschema for the reason the function evaluator's
     * is: a per-node budget is not a budget. A schema that applies `oneOf` over eighteen component
     * definitions, each of which reaches back into the catalog through a dynamic value, costs the
     * product of those fan-outs, and only a total charged across the whole run bounds it.
     */
    private inner class Run {
        var steps: Int = 0
        var truncated: Boolean = false
        val unsupported: MutableSet<String> = mutableSetOf()

        /** (subschema, instance location) pairs on the current path, for the cycle guard. */
        private val active: MutableSet<Pair<SchemaLocation, String>> = mutableSetOf()

        /**
         * The step count this run may not pass, lowered while [explain] re-runs a branch.
         *
         * A ceiling rather than a second counter, so the bound is enforced inside the recursion
         * where the cost actually is. [explain] restores it.
         */
        private var ceiling: Int = limits.maxSteps

        fun charge(at: InstancePath) {
            if (++steps > ceiling) {
                throw BudgetExhausted(
                    SchemaViolation(at.render(), "the schema did not settle within ${limits.maxSteps} steps."),
                )
            }
        }

        /**
         * Why none of [branches] matched, as the violations of the closest one.
         *
         * The branches were tried without collecting, because on the overwhelmingly common path
         * one of them matches and the others' messages are thrown away. That leaves nothing to
         * say when they all fail, and "no alternative matched" is not something an agent can act
         * on: the alternatives here are every function the catalog defines, and the answer the
         * caller needs is which argument of the one it named was wrong.
         *
         * So the branches are re-run collecting, on the failure path only, and the closest one is
         * reported. Closest means: it did not fail a discriminator ([Outcome.discriminated]) and,
         * among those, it complained least. Counting complaints alone is not enough and picks the
         * wrong branch on the very payload this is for — a `Button` missing its `child` draws more
         * complaints than a `Divider` that objects only to the name, so the message would be
         * `expected \`Divider\`` on a component the agent never mentioned.
         *
         * **This pass gets an allowance of its own, and gives up rather than spending the run's.**
         * Collecting is what turns the speculative short-circuit off — a branch being explained is
         * walked to the end so its complaints can be counted — so this costs the `3^depth` the
         * first pass exists to avoid. Left to reach [ValidationLimits.maxSteps] it takes the
         * answer with it: [BudgetExhausted] unwinds past the violation this was about to report
         * and replaces it with one about the budget, so a `checks` expression nesting `and`/`or`
         * one level deep with a bad argument came back as "did not settle within 100000 steps"
         * rather than naming the argument. Giving up leaves the generic message *located at the
         * right place*, which is worse than the best answer and far better than that one.
         *
         * See [EXPLAIN_SHARE] for how much, and why that much. [plausible] is what usually keeps
         * it well inside that: the alternatives whose discriminator the value already failed in
         * the first pass are not re-walked at all. A catalog offers eighteen components and
         * fourteen functions at every level, and each of those reaches back into the catalog
         * through its arguments — re-running all of them without the short-circuit costs the
         * product of those fan-outs down the whole subtree, which is how a `checks` expression
         * two levels deep used to spend a hundred thousand steps deriving one message. The
         * branches dropped are the ones [closerThan] ranks last anyway; the difference is that now
         * they are not walked to find that out.
         */
        fun explain(
            branches: JsonArray,
            plausible: List<Int>,
            keyword: String,
            location: SchemaLocation,
            instance: JsonElement,
            at: InstancePath,
            depth: Int,
            collect: Boolean,
        ): List<Outcome> {
            if (!collect) return listOf(Outcome.invalid(false, at, "does not match."))
            // None kept its discriminator -- the value matches no alternative even by name, so
            // there is no near miss to prefer and every one of them is a candidate.
            val candidates = plausible.ifEmpty { branches.indices.toList() }
            var closest: Outcome? = null
            var gaveUp = false
            val outer = ceiling
            ceiling = minOf(outer, steps + limits.maxSteps / EXPLAIN_SHARE)
            try {
                for (index in candidates) {
                    val outcome = evaluate(
                        branches[index],
                        location,
                        instance,
                        at,
                        depth + 1,
                        collect = true,
                    )
                    if (outcome.violations.isNotEmpty() && outcome.closerThan(closest)) closest = outcome
                }
            } catch (exhausted: BudgetExhausted) {
                // Everything except the run's own budget is given up on here, **including a depth
                // exhaustion**, and that is deliberate rather than an oversight to tidy up later.
                // This pass is a diagnostic: the verdict was settled before it started, and the
                // first pass reached it while short-circuiting, so a wall this pass hits by *not*
                // short-circuiting is an artefact of asking for a better message. Letting it
                // unwind would throw away the located violation and answer with the wall instead,
                // which is the whole failure this method was rewritten to stop. `truncated` is
                // what says something was cut short; the verdict is unaffected either way.
                if (steps > limits.maxSteps) throw exhausted
                truncated = true
                gaveUp = true
            } finally {
                ceiling = outer
            }
            return listOfNotNull(
                // A partial scan ranked a partial field. Saying which alternative came closest on
                // the strength of the ones that happened to be reached first would name a branch
                // the agent never meant -- worse than declining to name one.
                (if (gaveUp) null else closest)
                    ?: Outcome.invalid(true, at, "no alternative the catalog allows here matched."),
            )
        }

        fun evaluate(
            schema: JsonElement,
            location: SchemaLocation,
            instance: JsonElement,
            at: InstancePath,
            depth: Int,
            collect: Boolean,
        ): Outcome {
            charge(at)
            if (depth > limits.maxDepth) {
                throw BudgetExhausted(
                    SchemaViolation(at.render(), "the schema nests deeper than ${limits.maxDepth}."),
                )
            }
            // A boolean schema. `false` appears throughout v1.0 as `additionalProperties: false`.
            (schema as? JsonPrimitive)?.booleanOrNull?.let { allowed ->
                return if (allowed) {
                    Outcome.VALID
                } else {
                    Outcome.invalid(collect, at, "no value is allowed here.")
                }
            }
            val obj = schema as? JsonObject
                ?: return Outcome.invalid(collect, at, "the catalog's schema is not a schema.")
            return applyKeywords(obj, location, instance, at, depth, collect)
        }

        private fun applyKeywords(
            schema: JsonObject,
            location: SchemaLocation,
            instance: JsonElement,
            at: InstancePath,
            depth: Int,
            collect: Boolean,
        ): Outcome {
            val violations = if (collect) mutableListOf<SchemaViolation>() else null
            var properties: MutableSet<String>? = null
            var items = 0
            var discriminated = false

            /** Keeps one violation, up to the cap, and notes it when the cap turns one away. */
            fun record(violation: SchemaViolation) {
                violations?.let { list ->
                    if (list.size < limits.maxViolations) list += violation else truncated = true
                }
            }

            fun merge(outcome: Outcome) {
                outcome.violations.forEach(::record)
                if (outcome.evaluatedProperties.isNotEmpty()) {
                    (properties ?: mutableSetOf<String>().also { properties = it })
                        .addAll(outcome.evaluatedProperties)
                }
                if (outcome.evaluatedItems > items) items = outcome.evaluatedItems
                if (outcome.discriminated) discriminated = true
            }

            fun fail(message: String) = record(SchemaViolation(at.render(), message))

            /** Whether anything has failed so far, whether or not violations are being collected. */
            var failed = false
            fun reject(message: String) {
                failed = true
                fail(message)
            }
            fun absorb(outcome: Outcome) {
                if (!outcome.valid) failed = true
                merge(outcome)
            }

            // Read off the schema before the loop rather than as the loop meets them. A branch
            // that fails early is abandoned below, so a keyword sitting behind the failure would
            // never be seen -- and which keyword fails first depends on the payload, so the same
            // catalog would report a gap for one message and none for the next. What this answers
            // is whether the *schema* was fully applied, which is a property of the catalog.
            for (keyword in schema.keys) {
                if (keyword !in ANNOTATION_KEYWORDS && keyword !in SUPPORTED_KEYWORDS) {
                    unsupported += keyword
                }
            }

            for ((keyword, value) in schema) {
                // Once a speculative branch has failed, nothing left in it can change the answer:
                // the caller reads only `valid`, and annotations from a schema that did not hold
                // are discarded anyway. Stopping here is what makes a deeply nested expression
                // affordable. `and`, `or` and `not` all take arguments that are themselves boolean
                // expressions, so every alternative the catalog offers at one level re-enters the
                // whole subtree at the next -- without this, the eighteen-branch `oneOf` over a
                // catalog's functions costs 3^depth, and the specification's own
                // `checkable_components` #8 is deep enough to exhaust any budget that would still
                // be a budget. With it, a branch whose `call` does not match is abandoned at the
                // `const` instead of descending through arguments it will never accept.
                if (failed && !collect) break
                if (keyword in ANNOTATION_KEYWORDS) continue
                when (keyword) {
                    "\$ref" -> {
                        val reference = (value as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        if (reference == null) {
                            reject("the catalog's `\$ref` is not a string.")
                            continue
                        }
                        val resolved = registry.resolve(reference, location)
                        if (resolved == null) {
                            reject("the catalog refers to `$reference`, which is not a schema this renderer holds.")
                            continue
                        }
                        val key = resolved.location to at.render()
                        if (!active.add(key)) {
                            // The reference graph is cyclic by design; revisiting the same
                            // subschema at the same place in the instance can only repeat work.
                            continue
                        }
                        try {
                            absorb(evaluate(resolved.schema, resolved.location, instance, at, depth + 1, collect))
                        } finally {
                            active.remove(key)
                        }
                    }

                    "type" -> {
                        // A name outside the seven JSON types is a constraint written wrongly, and
                        // treating it as satisfied is the silent acceptance this evaluator exists
                        // to prevent -- `"type": "strng"` would otherwise let every value through
                        // with nothing reported.
                        val unknown = value.unknownTypeNames()
                        if (unknown.isNotEmpty()) {
                            unknown.forEach { unsupported += "type: $it" }
                            reject("the catalog names a type this renderer does not know.")
                        } else if (!instance.matchesType(value)) {
                            reject(
                                "expected ${value.describeType()}, but the value is ${instance.typeName()}.",
                            )
                        }
                    }

                    "const" -> if (instance != value) {
                        // Safe to quote: the expected value comes from the catalog, not the wire.
                        discriminated = true
                        reject("expected ${value.describeLiteral()}.")
                    }

                    "enum" -> {
                        val options = value as? JsonArray
                        if (options == null) {
                            reject("the catalog's `enum` is not an array.")
                        } else if (options.none { it == instance }) {
                            discriminated = true
                            reject("expected one of ${options.joinToString { it.describeLiteral() }}.")
                        }
                    }

                    "required" -> {
                        // A malformed `required` is refused rather than skipped. The schema is as
                        // agent-controlled as the instance once a catalog may be inlined, and
                        // `"required": "child"` read as "nothing is required" is a constraint
                        // deleted by writing it wrongly -- silent acceptance, which is the one
                        // failure this evaluator exists to prevent.
                        val names = value as? JsonArray
                        if (names == null || names.any { !(it as? JsonPrimitive).isJsonString() }) {
                            reject("the catalog's `required` is not a list of property names.")
                        } else {
                            val obj = instance as? JsonObject
                            if (obj != null) {
                                names.orEmptyStrings()
                                    .filterNot(obj::containsKey)
                                    .forEach { reject("`$it` is required.") }
                            }
                        }
                    }

                    "properties" -> {
                        val obj = instance as? JsonObject
                        val subschemas = value as? JsonObject
                        if (obj != null && subschemas != null) {
                            for ((name, subschema) in subschemas) {
                                if (failed && !collect) break
                                val child = obj[name] ?: continue
                                (properties ?: mutableSetOf<String>().also { properties = it }).add(name)
                                absorb(
                                    evaluate(
                                        subschema,
                                        location.child("properties", name),
                                        child,
                                        at.child(name),
                                        depth + 1,
                                        collect,
                                    ),
                                )
                            }
                        }
                    }

                    "patternProperties" -> {
                        val obj = instance as? JsonObject
                        val subschemas = value as? JsonObject
                        if (obj != null && subschemas != null) {
                            for ((pattern, subschema) in subschemas) {
                                val matches = matcher(pattern)
                                if (matches == null) {
                                    unsupported += "patternProperties: $pattern"
                                    continue
                                }
                                for ((name, child) in obj) {
                                    if (!matches(name)) continue
                                    (properties ?: mutableSetOf<String>().also { properties = it })
                                        .add(name)
                                    absorb(
                                        evaluate(
                                            subschema,
                                            location.child("patternProperties", pattern),
                                            child,
                                            at.child(name),
                                            depth + 1,
                                            collect,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    "additionalProperties" -> {
                        val obj = instance as? JsonObject
                        if (obj != null) {
                            val named = schema.declaredPropertyNames()
                            val patterns = schema.declaredPatterns()
                            for ((name, child) in obj) {
                                if (failed && !collect) break
                                if (name in named) continue
                                if (patterns.any { pattern -> matcher(pattern)?.invoke(name) == true }) continue
                                (properties ?: mutableSetOf<String>().also { properties = it }).add(name)
                                absorb(
                                    evaluate(
                                        value,
                                        location.child("additionalProperties"),
                                        child,
                                        at.child(name),
                                        depth + 1,
                                        collect,
                                    ),
                                )
                            }
                        }
                    }

                    "items" -> {
                        val array = instance as? JsonArray
                        if (array != null) {
                            array.forEachIndexed { index, child ->
                                if (!failed || collect) {
                                    absorb(
                                        evaluate(
                                            value,
                                            location.child("items"),
                                            child,
                                            at.index(index),
                                            depth + 1,
                                            collect,
                                        ),
                                    )
                                }
                            }
                            if (array.size > items) items = array.size
                        }
                    }

                    "uniqueItems" -> {
                        val array = instance as? JsonArray
                        if (array != null && (value as? JsonPrimitive)?.booleanOrNull == true) {
                            // Compared as elements, which is JSON Schema's equality: `1` and `1.0`
                            // are the same number, and two objects are equal whatever order their
                            // keys arrived in. `JsonPrimitive` keeps the text, so `1` and `1.0`
                            // compare unequal here -- accepted, because refusing a duplicate the
                            // agent did not write is worse than missing one it spelled twice.
                            // Charged per entry: the scan is proportional to the array, and the
                            // array is the agent's to size. An uncharged pass over it is work the
                            // total budget cannot see.
                            repeat(array.size) { charge(at) }
                            if (array.toSet().size != array.size) {
                                reject("the entries must be distinct, and two are not.")
                            }
                        }
                    }

                    "contains" -> {
                        val array = instance as? JsonArray
                        if (array != null) {
                            val matched = array.withIndex().any { (index, element) ->
                                evaluate(
                                    value,
                                    location.child("contains"),
                                    element,
                                    at.index(index),
                                    depth + 1,
                                    collect = false,
                                ).valid
                            }
                            if (!matched) reject("no entry is one the catalog allows here.")
                        }
                    }

                    "propertyNames" -> {
                        val obj = instance as? JsonObject
                        if (obj != null) {
                            for (name in obj.keys) {
                                val outcome = evaluate(
                                    value,
                                    location.child("propertyNames"),
                                    JsonPrimitive(name),
                                    // The name stays in the path handed *down*: the `$ref` cycle
                                    // guard keys on it, and collapsing every name onto the
                                    // enclosing path makes a `propertyNames` that refers back to
                                    // an active schema read as a cycle and pass vacuously. Nothing
                                    // from here reaches a message -- this subtree is evaluated
                                    // with `collect = false`.
                                    at.child(name),
                                    depth + 1,
                                    collect = false,
                                )
                                // Under every other keyword a property name is a name the *catalog*
                                // chose, and quoting it tells the agent nothing about the user.
                                // Under this one the name IS the value being constrained -- an
                                // object keyed by account number is the shape `propertyNames`
                                // exists for -- so it is neither quoted nor written into the
                                // pointer. Reported once: without the name there is nothing to say
                                // a second time. See [SchemaViolation].
                                if (!outcome.valid) {
                                    reject("a property name here is not one the catalog allows.")
                                    break
                                }
                            }
                        }
                    }

                    "minProperties", "maxProperties" -> {
                        val obj = instance as? JsonObject
                        val bound = (value as? JsonPrimitive)?.longOrNull
                        if (obj != null && bound != null) {
                            val tooFew = keyword == "minProperties" && obj.size < bound
                            val tooMany = keyword == "maxProperties" && obj.size > bound
                            if (tooFew || tooMany) {
                                reject(
                                    if (tooFew) "at least $bound properties are required, but there are ${obj.size}."
                                    else "at most $bound properties are allowed, but there are ${obj.size}.",
                                )
                            }
                        }
                    }

                    "pattern" -> {
                        val text = (instance as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        val source = (value as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        if (text != null && source != null) {
                            if (location.documentUri !in ProtocolSchemas.libraryUris) {
                                // A `pattern` that did not come from a document this library ships
                                // is agent-supplied once a catalog may be inlined, and neither
                                // length bound constrains backtracking: `(x+x+)+y` costs about four
                                // times as much per two characters on Kotlin/Native -- fifty-nine
                                // seconds at twenty-seven, where `maxSubjectLength` allows two
                                // thousand -- while the whole match is charged as one step. The JVM
                                // optimises these away and Native and JS do not, so the target that
                                // hangs is a phone. `matcher()` already refuses to compile an
                                // agent's pattern for property names; this is the same refusal for
                                // values, and it is reported rather than silently skipped.
                                unsupported += "pattern"
                            } else {
                                when (matchesPattern(source, text, limits)) {
                                    FormatVerdict.VALID -> Unit
                                    FormatVerdict.INVALID ->
                                        reject("does not have the form the catalog requires.")
                                    FormatVerdict.UNKNOWN -> unsupported += "pattern"
                                }
                            }
                        }
                    }

                    "minItems" -> {
                        val array = instance as? JsonArray
                        val minimum = (value as? JsonPrimitive)?.longOrNull
                        if (array != null && minimum != null && array.size < minimum) {
                            reject(
                                if (minimum == 1L) "at least one entry is required, but the array is empty."
                                else "at least $minimum entries are required, but the array has ${array.size}.",
                            )
                        }
                    }

                    "minimum" -> {
                        val number = (instance as? JsonPrimitive)?.takeIf { !it.isString }
                        val minimum = value as? JsonPrimitive
                        if (number != null && minimum != null && compareNumbers(number, minimum) < 0) {
                            reject("must be at least ${value.describeLiteral()}.")
                        }
                    }

                    "allOf" -> (value as? JsonArray)?.forEachIndexed { index, branch ->
                        if (!failed || collect) {
                            absorb(
                                evaluate(
                                    branch,
                                    location.child("allOf", index.toString()),
                                    instance,
                                    at,
                                    depth + 1,
                                    collect,
                                ),
                            )
                        }
                    }

                    "anyOf" -> {
                        val branches = value as? JsonArray ?: JsonArray(emptyList())
                        var matched = false
                        val plausible = mutableListOf<Int>()
                        branches.forEachIndexed { index, branch ->
                            val outcome = evaluate(
                                branch,
                                location.child("anyOf", index.toString()),
                                instance,
                                at,
                                depth + 1,
                                collect = false,
                            )
                            if (outcome.valid) {
                                matched = true
                                merge(outcome.withoutViolations())
                            } else if (!outcome.discriminated) {
                                plausible += index
                            }
                        }
                        if (!matched) {
                            failed = true
                            // Violations only. The branch being explained is one that *failed*,
                            // and the properties it happened to reach are not evaluated by any
                            // schema that held -- carrying them up would be an annotation from a
                            // subschema that did not apply.
                            explain(branches, plausible, "anyOf", location, instance, at, depth, collect)
                                .forEach { outcome -> outcome.violations.forEach(::record) }
                        }
                    }

                    "oneOf" -> {
                        val branches = value as? JsonArray ?: JsonArray(emptyList())
                        var match: Outcome? = null
                        var matches = 0
                        val plausible = mutableListOf<Int>()
                        for ((index, branch) in branches.withIndex()) {
                            val outcome = evaluate(
                                branch,
                                location.child("oneOf", index.toString()),
                                instance,
                                at,
                                depth + 1,
                                collect = false,
                            )
                            if (outcome.valid) {
                                matches++
                                if (matches == 1) match = outcome else break
                            } else if (!outcome.discriminated) {
                                plausible += index
                            }
                        }
                        when (matches) {
                            0 -> {
                                failed = true
                                explain(branches, plausible, "oneOf", location, instance, at, depth, collect)
                                    .forEach { outcome -> outcome.violations.forEach(::record) }
                            }
                            1 -> merge(match!!.withoutViolations())
                            else -> reject(
                                "the value matches more than one of the alternatives the catalog allows here.",
                            )
                        }
                    }

                    "not" -> {
                        val outcome = evaluate(
                            value,
                            location.child("not"),
                            instance,
                            at,
                            depth + 1,
                            collect = false,
                        )
                        if (outcome.valid) reject("this value is not allowed here.")
                    }

                    "if" -> {
                        val condition = evaluate(
                            value,
                            location.child("if"),
                            instance,
                            at,
                            depth + 1,
                            collect = false,
                        )
                        val branch = if (condition.valid) "then" else "else"
                        if (condition.valid) merge(condition.withoutViolations())
                        schema[branch]?.let { subschema ->
                            absorb(
                                evaluate(
                                    subschema,
                                    location.child(branch),
                                    instance,
                                    at,
                                    depth + 1,
                                    collect,
                                ),
                            )
                        }
                    }

                    // Applied by `if` above, which needs the condition's outcome to choose
                    // between them. Without an `if` they assert nothing, as the specification says.
                    "then", "else" -> Unit

                    "format" -> {
                        val name = (value as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        val text = (instance as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                        if (name != null && text != null) {
                            when (checkFormat(name, text)) {
                                FormatVerdict.VALID -> Unit
                                FormatVerdict.INVALID -> reject("is not a valid `$name`.")
                                FormatVerdict.UNKNOWN -> unsupported += "format: $name"
                            }
                        }
                    }

                    // Deferred: it consults the annotations every other keyword produced, so it
                    // cannot run inside this loop.
                    "unevaluatedProperties" -> Unit

                    // Already reported, before this loop: an unapplied keyword is a fact about the
                    // schema, and reading it off here would make it a fact about the payload.
                    else -> Unit
                }
            }

            schema["unevaluatedProperties"]?.let { subschema ->
                val obj = instance as? JsonObject
                // Only meaningful once the rest of the schema held: the properties an alternative
                // evaluated are not evaluated at all if that alternative did not match.
                if (obj != null && !failed) {
                    val evaluated = properties ?: emptySet<String>()
                    for ((name, child) in obj) {
                        if (name in evaluated) continue
                        val outcome = evaluate(
                            subschema,
                            location.child("unevaluatedProperties"),
                            child,
                            at.child(name),
                            depth + 1,
                            collect = false,
                        )
                        if (!outcome.valid) {
                            reject("`$name` is not a property the catalog defines here.")
                        } else {
                            (properties ?: mutableSetOf<String>().also { properties = it }).add(name)
                        }
                    }
                }
            }

            // The cap bounds how much is *said*, never whether it failed. With
            // `maxViolations = 0` -- a value the public constructor accepts -- `record` keeps
            // nothing, and reading the verdict off the list alone reported every invalid value as
            // valid: a caller tightening the cap turned the checker off.
            val collected = violations?.toList().orEmpty()
            return Outcome(
                violations = when {
                    collected.isNotEmpty() -> collected
                    failed -> INVALID_MARKER
                    else -> emptyList()
                },
                evaluatedProperties = properties ?: emptySet(),
                evaluatedItems = items,
                discriminated = discriminated,
            )
        }
    }

    private companion object {
        /**
         * A stand-in for "this failed" used when violations are not being collected, so that a
         * speculative branch of `oneOf` costs one shared list rather than one message per failure.
         */
        val INVALID_MARKER: List<SchemaViolation> = listOf(SchemaViolation("", "does not match."))

        /**
         * What fraction of [ValidationLimits.maxSteps] one [Run.explain] may spend.
         *
         * Half, so that whatever the explanation costs, the rest of the message is still checked
         * against the other half. Not less: `ConformanceCostTest` measures the specification's own
         * refusal cases needing something over an eighth, and a bound that cuts those off answers
         * about itself rather than about the payload.
         */
        const val EXPLAIN_SHARE: Int = 2
    }
}

/** Signals that a run hit [ValidationLimits]; carried out as an exception to unwind the recursion. */
private class BudgetExhausted(val violation: SchemaViolation) : RuntimeException(violation.message)

/**
 * What one subschema said about one value.
 *
 * @property discriminated whether a `const` or `enum` failed anywhere under this subschema. v1.0
 *   uses `const` on `call` and on `component` as a discriminator — the catalog says so outright,
 *   with `"discriminator": {"propertyName": "component"}` on `anyComponent` — so a branch that
 *   failed one is a branch the value was never meant for, however few other complaints it had.
 *   That is what tells an alternative the value nearly matched from eighteen it did not.
 */
internal data class Outcome(
    val violations: List<SchemaViolation>,
    val evaluatedProperties: Set<String>,
    val evaluatedItems: Int,
    val discriminated: Boolean = false,
) {
    val valid: Boolean get() = violations.isEmpty()

    fun withoutViolations(): Outcome = if (violations.isEmpty()) this else copy(violations = emptyList())

    companion object {
        val VALID: Outcome = Outcome(emptyList(), emptySet(), 0)

        fun invalid(collect: Boolean, at: InstancePath, message: String): Outcome = Outcome(
            violations = if (collect) listOf(SchemaViolation(at.render(), message)) else NOT_COLLECTED,
            evaluatedProperties = emptySet(),
            evaluatedItems = 0,
        )

        private val NOT_COLLECTED: List<SchemaViolation> = listOf(SchemaViolation("", "does not match."))
    }
}

/**
 * Whether this failed branch explains the value better than [other].
 *
 * A branch that kept its discriminator always beats one that did not, however many other
 * complaints it accumulated; between two branches on the same side of that line, fewer complaints
 * wins.
 */
private fun Outcome.closerThan(other: Outcome?): Boolean = when {
    other == null -> true
    discriminated != other.discriminated -> !discriminated
    else -> violations.size < other.violations.size
}

/** Whether this is a JSON string, for a keyword whose entries must all be property names. */
private fun JsonPrimitive?.isJsonString(): Boolean = this != null && isString

private fun JsonArray?.orEmptyStrings(): List<String> =
    this?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.orEmpty()

/** The property names a schema names directly, which `additionalProperties` applies to the rest of. */
private fun JsonObject.declaredPropertyNames(): Set<String> =
    (this["properties"] as? JsonObject)?.keys.orEmpty()

/** The `patternProperties` keys, which `additionalProperties` also applies to the rest of. */
private fun JsonObject.declaredPatterns(): Set<String> =
    (this["patternProperties"] as? JsonObject)?.keys.orEmpty()

/**
 * A test for property names against [pattern], or null when this evaluator cannot apply it.
 *
 * v1.0 uses `patternProperties` exactly once, for the UAX #31 rule on extension keys, and that
 * pattern cannot be handed to [Regex]: `\p{XID_Start}` does not exist on Kotlin/Native or
 * Kotlin/Wasm and is not reachable from common code on the JVM, so compiling it would throw on two
 * targets and quietly answer differently on the others. It is recognised by text and answered by
 * [isUnicodeIdentifier], which answers it from the derived property tables rather than from a
 * regex engine, and therefore identically on every target.
 *
 * Any other pattern returns null rather than being compiled. Compiling an agent-supplied pattern
 * here would put a backtracking engine on a path that runs once per property of every object in a
 * payload, and the catalog that supplied it is the same party that supplied the payload.
 */
internal fun matcher(pattern: String): ((String) -> Boolean)? = when (pattern) {
    UAX31_IDENTIFIER_PATTERN -> ::isUnicodeIdentifier
    else -> null
}

private fun SchemaLocation.child(vararg steps: String): SchemaLocation =
    copy(pointer = steps.fold(pointer) { acc, step -> "$acc/${step.escapePointer()}" })

private fun String.escapePointer(): String = replace("~", "~0").replace("/", "~1")

/**
 * The keywords [SchemaEvaluator] applies. Anything else is reported rather than silently skipped.
 *
 * `pattern` is the one conditional member: it is applied only when the schema was read from a
 * document this library ships, and reported through [SchemaValidation.unsupportedKeywords] when it
 * came from a catalog. Membership here means "this evaluator knows the keyword", which for
 * `pattern` is not the same as "every occurrence of it is enforced".
 */
internal val SUPPORTED_KEYWORDS: Set<String> = setOf(
    "\$ref", "type", "const", "enum", "required", "properties", "additionalProperties", "items",
    "minItems", "minimum", "maxProperties", "minProperties", "uniqueItems", "contains",
    "propertyNames", "pattern", "allOf", "anyOf", "oneOf", "not", "if", "then", "else", "format",
    "patternProperties", "unevaluatedProperties",
)

/**
 * Keywords that carry no assertion, so meeting one is not a gap in coverage.
 *
 * `$defs` holds subschemas that only `$ref` reaches, and the A2UI-specific keys (`returnType`,
 * `allowedParents`, and the rest) are catalog metadata that the model lifts out separately — they
 * constrain the catalog, not the instance.
 */
private val ANNOTATION_KEYWORDS: Set<String> = setOf(
    "\$schema", "\$id", "\$comment", "\$defs", "title", "description", "default", "examples",
    "deprecated", "readOnly", "writeOnly", "discriminator",
    "returnType", "allowedCallers", "requiresUserActivation", "allowedParents", "allowedChildren",
    "metadata", "catalogId", "protocolVersion", "instructions", "components", "functions",
    // Marks a string as a URL and says what it is loaded for. It is addressed to the renderer's URL
    // policy; it does not constrain the string.
    "x-a2ui-url-context", "x-deprecated-reason",
)
