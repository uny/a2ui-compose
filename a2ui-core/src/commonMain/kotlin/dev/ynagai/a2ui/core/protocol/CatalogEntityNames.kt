package dev.ynagai.a2ui.core.protocol

import dev.ynagai.a2ui.core.validation.isUnicodeIdentifier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Checks a catalog against the structural rules the specification states only in prose.
 *
 * `a2ui_protocol.md`'s "Catalog Entity Naming Rules" makes component names, function names, and
 * argument/property names MUST-conform to UAX #31, and gives the canonical regex
 * `^[\p{XID_Start}_][\p{XID_Continue}]*$`. **`catalog_definition.json` does not encode this**:
 * its `components.propertyNames` forbids the reserved `Surface` and nothing else, and `functions`
 * carries no `propertyNames` at all. So the schema evaluator cannot reach the rule, and the
 * specification's own harness does not try -- `test/run_tests.py`'s `validate_catalogs_identifiers`
 * is a separate pass, outside the JSON Schema validation. This is that pass.
 *
 * It also enforces rule 3 of "Catalog Schema Rules and Conventions", which restricts `$ref`, not
 * because that is a naming rule but because it is what makes the name rule *checkable*: without
 * it a name cannot be checked where it stands, only where it is reachable from -- see
 * [checkSchema].
 *
 * It runs from [CatalogDefinition]'s `init` rather than from its serializer, because a catalog
 * reaches a checker three ways and only one of them decodes: `CatalogValidator.of` and
 * `CompositionValidator` both take `List<CatalogDefinition>` directly, so a catalog built in
 * Kotlin -- or a `copy()` of a decoded one -- would otherwise carry names no wire catalog could.
 *
 * Refusing the whole definition, rather than reporting a `SchemaViolation`, is the strength the
 * neighbouring rules already have: an unparseable `protocolVersion` and a catalog that defines
 * `Surface` both throw from here, and the upstream harness likewise fails the catalog file rather
 * than the entity. A name is not a payload the agent can be asked to correct; it is the catalog
 * the renderer would then be checking everything else against.
 */
internal fun checkEntityNames(
    catalogId: String,
    components: Map<String, ComponentDefinition>,
    functions: Map<String, FunctionDefinition>,
    schemaKeywords: Map<String, JsonElement> = emptyMap(),
) {
    // The names this catalog is reachable by, so a reference that spells the document out in full
    // is read as the local reference it is. `SchemaRegistry` registers a catalog under its `$id`
    // and, where it declares none, under its `catalogId` -- so both are self, and a self-reference
    // written either way resolves to exactly what `#/…` would. Computed once and passed down
    // rather than derived at each site: a set that omitted `catalogId` in one place and not
    // another would accept a reference from a component and refuse the same one from `$defs`.
    val selfNames = setOfNotNull(
        catalogId.takeIf { it.isNotEmpty() },
        (schemaKeywords[ID] as? JsonPrimitive)?.takeIf { it.isString }?.content,
    )
    checkCarriedKeywords(schemaKeywords, selfNames)
    components.forEach { (name, definition) ->
        // Rule 4 of the naming section, and enforced here for the same reason as rules 1-3: a
        // catalog may not redefine the surface's implicit root. `catalog_definition.json` does
        // encode this one, as `components.propertyNames`, but the schema is not consulted on the
        // path a definition built in Kotlin takes.
        if (name == Surface.COMPONENT) {
            throw A2uiFormatException(
                "CatalogDefinition: `${Surface.COMPONENT}` is reserved and cannot be defined by " +
                    "a catalog.",
            )
        }
        requireIdentifier(name, "component name")
        checkSchema(
            definition.schema,
            "component `${name.take(ERROR_EXCERPT)}`",
            selfNames,
            admitsEnvelopeKeys = true,
        )
    }
    functions.forEach { (name, definition) ->
        // The `@` namespace is reserved before UAX #31 is consulted, because the reason differs
        // and so does the fix. `a2ui_protocol.md`'s System Namespace Rule gives `@`-prefixed names
        // to "universal system context evaluations available across all catalogs" -- of which
        // v1.0 has exactly one, `@index` -- and says custom catalogs MUST NOT define them. Saying
        // `@ping` is not an identifier is true but unhelpful: dropping the `@` would not make the
        // name available, since the namespace is not the catalog's to define in.
        //
        // Note that `run_tests.py` strips a leading `@` before checking and so accepts `@ping`.
        // That contradicts the prose in three places -- the canonical regex, the v1.0 changes
        // list, and the System Namespace Rule -- and its strip branch is exercised by no bundled
        // catalog, since neither `basic` nor `testing` names a function with an `@`.
        if (name.startsWith(SYSTEM_FUNCTION_PREFIX)) {
            throw A2uiFormatException(
                "CatalogDefinition: `${name.take(ERROR_EXCERPT)}` is in the `" +
                    "$SYSTEM_FUNCTION_PREFIX` namespace, which is reserved for system functions " +
                    "such as `${FunctionCall.INDEX}` and cannot be defined by a catalog.",
            )
        }
        requireIdentifier(name, "function name")
        checkSchema(definition.schema.raw, "function `${name.take(ERROR_EXCERPT)}`", selfNames)
    }
}

/**
 * The three keywords `CatalogDefinitionSerializer` carries through unread.
 *
 * `$schema` and `$id` are strings in `catalog_definition.json`, and `$defs` is an object whose
 * only permitted keys are `anyComponent` and `anyFunction` -- rule 2 of "Catalog Schema Rules and
 * Conventions" prohibits custom definitions there outright. None of that is checked on the way in:
 * the serializer selects these by key *name* and `rejectUnknownKeys` checks names alone, so each
 * may arrive holding anything at all.
 *
 * Shapes are refused rather than skipped. An `as?` that yields null is a check that does not run,
 * and a region no check ran over is exactly what a `$ref` used to be aimed at.
 *
 * The *keys* of `$defs` are a different matter and are deliberately not held to rule 2 here: unlike
 * the naming rule, that one `catalog_definition.json` does encode, as `additionalProperties: false`
 * on `$defs` -- so the schema evaluator already reaches it and this pass would only be deciding a
 * compatibility question ahead of it. See the comment on the walk below.
 */
private fun checkCarriedKeywords(
    schemaKeywords: Map<String, JsonElement>,
    selfNames: Set<String>,
) {
    schemaKeywords.forEach { (keyword, value) ->
        val quoted = keyword.take(ERROR_EXCERPT)
        if (keyword != DEFS) {
            if (value !is JsonPrimitive || !value.isString) {
                throw A2uiFormatException(
                    "CatalogDefinition: `$quoted` must be a string; `catalog_definition.json` " +
                        "types it so, and an object or an array here is a region a `\$ref` can " +
                        "reach but no rule has been applied to.",
                )
            }
            return@forEach
        }
        val defs = value as? JsonObject ?: throw A2uiFormatException(
            "CatalogDefinition: `$DEFS` must be an object mapping names to subschemas.",
        )
        // Every entry is walked, whatever it is called. The specification's "No Custom `$defs` or
        // Helpers" rule permits only `anyComponent` and `anyFunction` here, and refusing the rest
        // outright was tried and reverted: the security property comes from the reference
        // restriction, not from this rule -- an entry nothing may point at is inert -- while
        // refusing them decides a compatibility question about third-party inline catalogs that
        // is not this check's to decide.
        defs.forEach { (name, subschema) ->
            checkSchema(subschema, "the catalog's `$DEFS/${name.take(ERROR_EXCERPT)}`", selfNames)
        }
    }
}

/**
 * Every property name declared anywhere under [root], and every `$ref` it takes.
 *
 * The walk descends only where JSON Schema puts a subschema. That is a reversal: it used to be
 * blind, treating every object it reached as a schema, on the reasoning that enumerating the
 * keywords which may hold a subschema would need revising for every keyword the specification
 * later admits. The reasoning was sound and the consequence was not, because a blind walk cannot
 * be right in both directions at once:
 *
 *  - It entered data. `ComponentDefinitionSerializer` sets `schema` to the *whole* component
 *    object, so `metadata.extensions.<vendor>` -- arbitrary vendor JSON -- was read as a schema,
 *    and a vendor payload that happened to contain `{"properties": {"bad-name": 1}}` refused a
 *    catalog that breaks no rule.
 *  - The carve-out that compensated for that -- skipping `const`, `default`, `enum` and
 *    `examples` by *name*, wherever they appeared -- then hid subtrees. Under any keyword the
 *    walk did not know, an entry named `default` swallowed everything below it, so
 *    `{"x-shared":{"default":{"properties":{"bad-name":…}}}}` was accepted.
 *
 * Position awareness settles both: data is never entered, and the carve-out becomes unnecessary
 * rather than merely narrower, because `const`, `default`, `enum` and `examples` are simply not
 * places a subschema lives.
 *
 * What makes that safe is the reference restriction below. A blind walk was, in one respect,
 * doing real work: this renderer's `SchemaRegistry` resolves a `$ref` by JSON Pointer without
 * asking whether the target stood in a schema position, and `SchemaEvaluator` then evaluates
 * whatever it finds. Ceasing to walk vendor data would therefore have traded a false positive
 * for a false negative -- `{"$ref": "#/components/Text/metadata/extensions/vendor"}` -- had the
 * pointer not been restricted in the same change. It is the pair that is correct, not either
 * half.
 *
 * Only names a catalog *declares* are checked, which is the distinction the suite already draws:
 * a `required` entry, a `dependentSchemas` trigger and a `$defs` entry name all *refer* to
 * something, and refusing them would reject catalogs that break no rule.
 *
 * That line is a decision, not an oversight (#49). With `additionalProperties: true`, a name
 * that appears only under `required` does reach the wire, and `a2ui_protocol.md`'s
 * "argument/property names" does not say "declared". It is kept at declaration anyway, for two
 * reasons. General JSON Schema lets a schema require a property that `patternProperties` or
 * `additionalProperties` governs, whose key may legitimately be a hyphenated protocol key. And
 * once references count, there is no principled stop: `dependentRequired` on both sides,
 * `dependencies` array entries, `dependentSchemas` keys and the discriminator constants all
 * become in scope, and checking only `required` would be a one-keyword patch rather than a
 * definition of "property name". The specification draws the same line where it is concrete:
 * `basic_catalog_implementation_guide.md` scopes the rule to entities "defined in" a catalog, and
 * `run_tests.py`'s `check_schema_properties` reads only `properties` keys. Both bundled catalogs
 * are unaffected either way -- every name under `required` in `basic` and `testing` (103 names
 * across 58 arrays) is an identifier -- so nothing shipped turns on it. Revisit when a spec
 * release settles it in prose.
 *
 * Iterative rather than recursive. A definition is as deeply nested as whoever wrote it chose,
 * an inlined catalog is agent-controlled, and Kotlin/Native aborts the process on stack overflow
 * rather than raising something a caller could catch.
 *
 * [admitsEnvelopeKeys] is true only for a component definition, and even there the exemption
 * holds only at the component's own level: the root schema and what applies to the same instance
 * (`allOf`, `anyOf`, `oneOf`, `if`/`then`/`else`, `not`, `dependentSchemas`/`dependencies`). The
 * envelope keys sit on the component object, so `@checks` declared on a nested object, under
 * `items`, in a `$defs` entry, as a function argument or in the catalog's `$defs` is an ordinary
 * property name and is held to the rule like any other `@`-prefixed name.
 */
private fun checkSchema(
    root: JsonElement,
    owner: String,
    selfNames: Set<String>,
    admitsEnvelopeKeys: Boolean = false,
) {
    // Each entry carries whether a `@call` property found in it admits a name -- true everywhere
    // but under `not`; see [requireNoSystemCall] for why it cannot be decided by position.
    // It also carries whether it describes the component object itself, where the envelope keys
    // are exempt; see [SAME_INSTANCE].
    val pending = ArrayDeque<Triple<JsonElement, Boolean, Boolean>>()
    pending.addLast(Triple(root, true, admitsEnvelopeKeys))
    while (pending.isNotEmpty()) {
        // A schema is an object or a boolean. Anything else in a schema position is malformed,
        // and there is nothing under it to walk -- the evaluator ignores it too.
        val (element, callIsFunction, atEnvelope) = pending.removeLast()
        fun next(child: JsonElement, keyword: String, call: Boolean = callIsFunction) =
            pending.addLast(Triple(child, call, atEnvelope && keyword in SAME_INSTANCE))
        val schema = element as? JsonObject ?: continue
        schema.forEach { (keyword, value) ->
            when {
                keyword == REF -> requirePermittedReference(value, owner, selfNames)
                // Under `not`, spelling a name excludes it; the flag is dropped so the call
                // check reads no admission there. The name rule still applies below it.
                keyword == NOT -> next(value, keyword, call = false)
                keyword in SUBSCHEMA -> next(value, keyword)
                keyword == ITEMS ->
                    // 2020-12 gives `items` a single schema; draft-07 also let it hold the
                    // tuple form, an array of them. Both are still written.
                    if (value is JsonArray) value.forEach { next(it, keyword) }
                    else next(value, keyword)
                keyword in SUBSCHEMA_LIST ->
                    (value as? JsonArray)?.forEach { next(it, keyword) }
                keyword in SCHEMA_MAPS -> {
                    // Refused rather than skipped, for the reason [checkCarriedKeywords] gives
                    // and with a sharper edge here. Every draft makes these keywords objects, so
                    // an array is malformed -- but `JsonObject.pointer` indexes an array by its
                    // integer token, and `$defs` is a step a `$ref` may name. Skipping the map
                    // left `{"$defs":[{"properties":{"bad-name":…}}]}` unwalked while
                    // `#/components/Text/$defs/0` still resolved to it and was still evaluated,
                    // which is the pairing this whole pass exists to hold.
                    val entries = value as? JsonObject ?: throw A2uiFormatException(
                        "CatalogDefinition: `${keyword.take(ERROR_EXCERPT)}` in $owner must be " +
                            "an object mapping names to subschemas; an array here is a region a " +
                            "`\$ref` can index but no rule has been applied to.",
                    )
                    entries.forEach { (name, subschema) ->
                        // A key here is a name its author chose, not a keyword. Only under
                        // `properties` is it a name the rule governs -- a `$defs` entry name, a
                        // `patternProperties` regex and a `dependencies` trigger are none of them.
                        if (keyword == PROPERTIES) {
                            // The two protocol directives are one exception: a function
                            // definition has to spell `@call` to say which name it answers to,
                            // and `@` is not `XID_Start`. `run_tests.py` exempts the same pair.
                            // The four envelope keys are the other, in a component only: see
                            // [RESERVED_ENVELOPE_KEYS].
                            val exempt = name in RESERVED_DIRECTIVES ||
                                (atEnvelope && name in RESERVED_ENVELOPE_KEYS)
                            if (!exempt) {
                                requireIdentifier(name, "property name in $owner")
                            }
                            if (callIsFunction && name == CALL) requireNoSystemCall(subschema, owner)
                        }
                        // A draft-07 `dependencies` entry may hold an array of required property
                        // names rather than a subschema; it is not an object, so the pop discards
                        // it. That is the *entry*, not the map, and stays a skip.
                        next(subschema, keyword)
                    }
                }
                // Annotations, vendor extensions and instance values. Not schemas, so not walked,
                // and -- since a `$ref` may no longer be aimed into them -- not reachable either.
                else -> Unit
            }
        }
    }
}

/**
 * The System Namespace Rule, applied where a call is actually admitted.
 *
 * The rule is enforced on the keys of `functions`, but a call is never validated against that
 * map: `common_types.json` reaches `catalog.json#/$defs/anyFunction`, and the catalog supplies
 * that schema itself. So a catalog with an empty `functions` map could still write
 * `{"@call": {"const": "@evil"}}` under `$defs/anyFunction` and have `@evil` validate (#48).
 * Whatever schema text admits a `@call` name is where the catalog defines a function, by the only
 * definition that matters to the checker -- so a `@call` property whose `const` or `enum` names
 * a `@`-prefixed string is refused, wherever in the catalog it sits.
 *
 * `@index` included: it is composed in by `common_types.json`, and a catalog re-admitting it is
 * still a catalog defining into the namespace.
 *
 * Which `@call` property names a function cannot be told by position: `anyFunction` may `$ref`
 * `#/components/Text`, which rule 3 permits, so a component's `@call` is a function's the moment
 * something points at it. The check therefore keys on the name wherever it stands, and a
 * component data property that happens to be called `@call` and enumerates `@here` is refused
 * with the rest -- the cost of not chasing references. The one position that is read
 * differently is `not`, where spelling a name excludes it: `{"not": {"properties": {"@call":
 * {"const": "@index"}}}}` is a catalog keeping the system function *out* of `anyFunction`.
 *
 * Only the two literal keywords are read, and only where they sit directly on the `@call`
 * subschema. This is a rule about what a catalog *spells*, not a boundary against what it
 * *admits*: a `@call` typed as a bare string, or matched by a `pattern`, admits any name at all,
 * and so does one whose `const` is reached through `anyOf`, a `$ref`, `patternProperties` or
 * `additionalProperties`. Chasing those would only move the line, since the bare string stays
 * open either way; closing it is a different question -- whether `anyFunction` must correspond
 * to `functions` -- that the prose does not settle and this does not decide.
 */
private fun requireNoSystemCall(subschema: JsonElement, owner: String) {
    val schema = subschema as? JsonObject ?: return
    val admitted = buildList {
        (schema[CONST] as? JsonPrimitive)?.takeIf { it.isString }?.let { add(it.content) }
        (schema[ENUM] as? JsonArray)?.forEach { entry ->
            (entry as? JsonPrimitive)?.takeIf { it.isString }?.let { add(it.content) }
        }
    }
    admitted.firstOrNull { it.startsWith(SYSTEM_FUNCTION_PREFIX) }?.let { name ->
        throw A2uiFormatException(
            "CatalogDefinition: $owner admits a call to `${name.take(ERROR_EXCERPT)}`, which is " +
                "in the `$SYSTEM_FUNCTION_PREFIX` namespace reserved for system functions such " +
                "as `${FunctionCall.INDEX}`; a catalog cannot define a function there, and " +
                "admitting the name in a schema is defining it.",
        )
    }
}

/**
 * Rule 3, "Restricted `$ref` Targets".
 *
 * A local target must name a top-level component, function or `$defs` entry of this catalog, or a
 * `$defs` entry of one of those; an external one must name one of the [PERMITTED_COMMON_TYPES]
 * the prose lists. The local document may be left implicit (`#/…`), written as the placeholder
 * `catalog.json#/…`, or spelled out in full with this catalog's own `$id` or `catalogId` -- unless
 * that name is itself a `common_types.json` spelling, which is read as the external form first.
 * This is the rule that lets [checkSchema] decline to walk a region: what is not a schema position
 * cannot be turned into one by a pointer.
 *
 * The prose also says the external form MUST be the relative `common_types.json#/$defs/…`, and
 * that half is not enforced: catalogs written before the specification switched to it (#2466
 * upstream) spell the document's full URL instead. Both reach the library's `common_types.json`
 * -- the bare name through `COMMON_TYPES_NAME`, the full URL by being that document's `$id`.
 *
 * What is restricted is therefore what a pointer names, not how it spells the document. The
 * external form matches on the filename alone, and the name a document is registered under can be
 * its `catalogId` -- a free agent-supplied string -- so a second inlined catalog claiming
 * `catalogId: "https://…/other/common_types.json"` will answer a reference spelled that way. The
 * bare name cannot be taken like this, since the registry answers it before any registration.
 * That is schema substitution between two catalogs the same agent supplied, not an escape from
 * this pass: both went through [checkEntityNames], and `SchemaEvaluator`'s `pattern` trust gate
 * keys on `ProtocolSchemas.libraryUris`, which no such name is in. Anchoring the external form to
 * `ProtocolSchemas.COMMON_TYPES_URI` would close it, at the cost of refusing spellings that
 * resolve correctly today.
 */
private fun requirePermittedReference(target: JsonElement, owner: String, selfNames: Set<String>) {
    val reference = (target as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw A2uiFormatException(
            "CatalogDefinition: a `$REF` in $owner must be a string.",
        )
    // Judged before the self names are stripped: a catalog whose `catalogId` or `$id` is
    // `common_types.json` would otherwise have `common_types.json#/$defs/Surface` read as its
    // own `#/$defs/Surface`, while the registry sends that reference to the library's document.
    val common = COMMON_TYPES_REFERENCE.matchEntire(reference)?.groupValues?.get(1)
    if (common != null && common !in PERMITTED_COMMON_TYPES) {
        throw A2uiFormatException(
            "CatalogDefinition: `${reference.take(ERROR_EXCERPT)}` in $owner names " +
                "`common_types.json`'s `${common.take(ERROR_EXCERPT)}`, which is not one of the " +
                "schemas the specification permits a catalog to reference: " +
                "${PERMITTED_COMMON_TYPES.joinToString { "`$it`" }}.",
        )
    }
    if (common != null) return
    // A reference that names this catalog's own document is a local one wearing a full address,
    // so the prefix is dropped before the shape is judged rather than a second pattern being
    // written for it. `catalog.json` is handled inside [LOCAL_REFERENCE] because it is a name
    // every catalog may write, not one this catalog happens to have.
    val local = selfNames.firstOrNull { reference.startsWith("$it#") }
        ?.let { reference.removePrefix(it) }
        ?: reference
    if (!LOCAL_REFERENCE.matches(local)) {
        throw A2uiFormatException(
            "CatalogDefinition: `${reference.take(ERROR_EXCERPT)}` in $owner is not a permitted " +
                "`$REF` target; the specification restricts a local one to a top-level " +
                "component, function or `$DEFS` entry of this catalog (`#/components/Text`, " +
                "`#/functions/required`, `#/$DEFS/anyComponent`) or a `$DEFS` entry of one of " +
                "those (`#/components/Text/$DEFS/Pad`), and an external one to " +
                "`common_types.json#/$DEFS/…`. The document may be left implicit, written as " +
                "`catalog.json#/…`, or spelled out with this catalog's own `$ID` or `catalogId`.",
        )
    }
}

private fun requireIdentifier(name: String, what: String) {
    if (!isUnicodeIdentifier(name)) {
        throw A2uiFormatException(
            "CatalogDefinition: `${name.take(ERROR_EXCERPT)}` is not a valid $what; a catalog " +
                "entity name must be a UAX #31 identifier, which the specification writes as " +
                "`^[\\p{XID_Start}_][\\p{XID_Continue}]*\$`.",
        )
    }
}

/** The keyword whose keys are the names the rule is about. */
internal const val PROPERTIES: String = "properties"

/**
 * The keywords whose value is a map from *names* to subschemas rather than a schema.
 *
 * Unlike the set of keywords that may hold a subschema, this one is closed. JSON Schema 2020-12
 * has four -- [PROPERTIES], `patternProperties`, [DEFS] and `dependentSchemas` -- and the earlier
 * drafts a catalog may still be written against spell the last two `definitions` and
 * `dependencies`. Only [PROPERTIES] holds names the naming rule governs; the rest are here so
 * that their entries are walked as the schemas they are, without their author-chosen keys being
 * read as keywords or as entity names.
 *
 * `internal` rather than private so `CatalogEntityNamesTest` can iterate this set rather than
 * retype it -- a retyped copy stays green on a member added here, and so would cover a seventh
 * keyword with nothing. Iterating alone is only half of it: a derived list also shrinks when a
 * member is *dropped*, which is how the bug this set was widened for would reopen unnoticed. The
 * other half is `the_closed_set_of_name_maps_is_pinned_and_not_merely_iterated`, which pins the
 * membership. Change either and that test must be changed too, on purpose.
 */
internal val SCHEMA_MAPS: Set<String> = setOf(
    PROPERTIES,
    "patternProperties",
    DEFS,
    "definitions",
    "dependentSchemas",
    "dependencies",
)

/**
 * The keywords whose value is a single subschema.
 *
 * `additionalItems` is draft-07's tail-of-tuple schema, kept for the same reason `definitions`
 * and `dependencies` are in [SCHEMA_MAPS]: catalogs written against the earlier drafts still use
 * it, and a position the walk does not know is a position it does not check. `contentSchema` is
 * an annotation the evaluator does not apply, but its value is still a schema and may still
 * declare property names.
 */
internal val SUBSCHEMA: Set<String> = setOf(
    "additionalItems",
    "additionalProperties",
    "contains",
    "contentSchema",
    "else",
    "if",
    "not",
    "propertyNames",
    "then",
    "unevaluatedItems",
    "unevaluatedProperties",
)

/** The keywords whose value is an array of subschemas. */
internal val SUBSCHEMA_LIST: Set<String> = setOf("allOf", "anyOf", "oneOf", "prefixItems")

/** A schema in 2020-12, an array of them in draft-07's tuple form. */
internal const val ITEMS: String = "items"

/** Where a catalog keeps the subschemas its definitions reference rather than inline. */
private const val DEFS: String = "\$defs"

private const val REF: String = "\$ref"

private const val ID: String = "\$id"

/**
 * A top-level definition of this catalog, and -- one step further -- a definition's own
 * `$defs` entry. Nothing else inside one.
 *
 * `catalog.json` is how a document names the *active* catalog -- `common_types.json` itself
 * refers to `catalog.json#/$defs/anyFunction` -- so a catalog may write either spelling for its
 * own definitions.
 *
 * The depth is the whole point, and is what the prose's rule 3 is protecting even though it
 * enumerates only `components` and `functions`: `#/components/Text` names a schema this walk
 * checked, while `#/components/Text/metadata/extensions/vendor` names a region it deliberately
 * did not. `$defs` is admitted alongside them because every entry under it is walked as a schema
 * whatever it is called, so naming one is no different from naming a component.
 *
 * A definition's own `$defs` is admitted for that same reason and no other: `$defs` is one of
 * [SCHEMA_MAPS], so `#/components/Card/$defs/Pad` names a subschema this walk entered and checked,
 * exactly as `#/components/Card` does. Rule 2 bars a catalog from factoring shared subschemas into
 * the catalog-level `$defs`, which leaves a definition-local one the only place to put them, so
 * refusing this spelling would refuse the shape the rule pushes an author towards. It is the only
 * second step permitted -- `#/components/Card/properties/pad` is still a region-naming pointer and
 * is still refused.
 */
private val LOCAL_REFERENCE: Regex =
    Regex(
        "^(?:catalog\\.json)?#/(?:components|functions|\\\$defs)/[^/]+" +
            "(?:/\\\$defs/[^/]+)?$",
    )

/** `common_types.json#/$defs/<name>`, however the catalog spells the document's location. */
private val COMMON_TYPES_REFERENCE: Regex =
    Regex("^(?:[^#]*/)?common_types\\.json#/\\\$defs/([^/]+)$")

/**
 * The `common_types.json` schemas rule 3 lets a catalog reference, in the prose's order.
 *
 * The list the specification shipped with left out `Child`, `DataBinding` and `FunctionCall`,
 * which its own basic catalog references, so enforcing it would have refused that catalog; the
 * three were added upstream in #2708. The rest of `common_types.json` -- `FunctionCommon`,
 * `ComponentCommon`, `Surface` and the like -- is protocol plumbing a catalog does not build on.
 */
private val PERMITTED_COMMON_TYPES: Set<String> = linkedSetOf(
    "ComponentId",
    "Child",
    "ChildList",
    "DynamicString",
    "DynamicNumber",
    "DynamicBoolean",
    "DynamicStringList",
    "DynamicValue",
    "AccessibilityAttributes",
    "CheckRule",
    "Checkable",
    "Action",
    "DataBinding",
    "FunctionCall",
)

/** The prefix `a2ui_protocol.md`'s System Namespace Rule reserves. */
private const val SYSTEM_FUNCTION_PREFIX: String = "@"

/** The keys `a2ui_protocol.md` reserves as protocol directives, exempt from the name rule. */
private val RESERVED_DIRECTIVES: Set<String> = setOf(DataBinding.KEY, FunctionCall.KEY)

/**
 * The component envelope keys, exempt from the name rule where a component definition declares
 * them -- and only there; see [checkSchema].
 *
 * Upstream renamed them into the reserved namespace after `c69ed0dc` (google/A2UI#4044, see #130):
 * "Component-level envelope mixins (`@catalogId`, `@accessibility`, `@metadata`, and `@checks`)
 * use the `@` sigil so they never collide with UAX #31 catalog property names" (`a2ui_protocol.md`,
 * component envelope). They are therefore not catalog property names, and the rule that governs
 * those does not reach them -- but a catalog may still have to declare one, as a custom input
 * component that spells `"@checks"` inline in its `properties` rather than composing
 * `common_types.json#/$defs/Checkable` does. Refusing that refused the whole catalog.
 *
 * Exactly these four, and nothing else under `@`: the namespace stays the protocol's, so an
 * `@`-prefixed name the specification does not reserve is refused as before. Admitting the
 * declaration is all this does; reading the prefixed keys on a component is the rest of #130.
 */
private val RESERVED_ENVELOPE_KEYS: Set<String> =
    setOf("@catalogId", "@accessibility", "@metadata", "@checks")

/**
 * The keywords whose subschemas describe the same instance as the schema holding them, so a
 * component's envelope keys may be declared there as well as at its root -- upstream's basic
 * catalog reaches `@checks` through `allOf` + `$ref`. Every other keyword descends into a value,
 * an item or a definition, where the envelope keys are ordinary names.
 */
private val SAME_INSTANCE: Set<String> = setOf(
    "allOf", "anyOf", "oneOf", "if", "then", "else", NOT, "dependentSchemas", "dependencies",
)

/** The property a function call's name travels in; see [requireNoSystemCall]. */
private const val CALL: String = FunctionCall.KEY

/** In [SUBSCHEMA], but handled first: what it holds is what the schema refuses. */
private const val NOT: String = "not"

private const val CONST: String = "const"

private const val ENUM: String = "enum"

/** How much of a name an error message quotes; a catalog chooses its own key lengths. */
private const val ERROR_EXCERPT: Int = 64
