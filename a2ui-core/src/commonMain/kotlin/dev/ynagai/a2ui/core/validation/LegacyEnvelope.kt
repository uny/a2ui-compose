package dev.ynagai.a2ui.core.validation

import dev.ynagai.a2ui.core.protocol.Checkable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads the envelope keys v1.0 used before upstream #4044 as the `@` keys that replaced them.
 *
 * The published schemas know only `@catalogId`, `@accessibility`, `@metadata` and `@checks`, while
 * agents built on an earlier SDK still write the bare names, and the upstream SDKs read both for
 * the transition. The rule is theirs: a bare key is the envelope unless the component's own schema
 * declares a property of that name. A component carrying both forms is left as it is, and the bare
 * one is then refused as a property nothing declares.
 *
 * One instance covers one validation, because it remembers what it renamed: the schema is checked
 * against the new name, and a violation has to be located under the name the agent wrote.
 *
 * Reading a component's schema is bounded by [limits] as evaluating it is, since an agent may have
 * supplied the catalog as well as the message: each type is read once, and all of them together may
 * take [ValidationLimits.maxSteps]. A type that does not fit keeps its bare keys, which the schema
 * then refuses unless it declares them, and [restore] marks the result truncated.
 */
internal class LegacyEnvelope(private val registry: SchemaRegistry, private val limits: ValidationLimits) {
    private val renamed = mutableListOf<Pair<String, String>>()

    /** [KEYS] each component type declares for itself, or null where the budget ran out first. */
    private val declared = mutableMapOf<String, Set<String>?>()
    private var steps = 0
    private var exhausted = false

    /** [message] with every component in it put through [component]. */
    fun message(message: JsonElement): JsonElement {
        val envelope = message as? JsonObject ?: return message
        val rewritten = envelope.mapValues { (key, body) ->
            val components = (body as? JsonObject)?.get(COMPONENTS) as? JsonArray
            if (key !in COMPONENT_MESSAGES || components == null) return@mapValues body
            val converted = components.mapIndexed { index, component ->
                component(component, "/$key/$COMPONENTS/$index")
            }
            JsonObject(body + (COMPONENTS to JsonArray(converted)))
        }
        return JsonObject(rewritten)
    }

    /** [component], which sits at [location], under the current keys. */
    fun component(component: JsonElement, location: String = ""): JsonElement {
        val obj = component as? JsonObject ?: return component
        val candidates = KEYS.filter { it in obj && "@$it" !in obj }
        if (candidates.isEmpty()) return component
        val type = (obj["component"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        val own = when (type) {
            null -> emptySet()
            else -> declared.getOrPut(type) { declaredBy(type) } ?: return component
        }
        val legacy = candidates - own
        if (legacy.isEmpty()) return component
        legacy.mapTo(renamed) { "$location/@$it" to "$location/$it" }
        return JsonObject(obj.entries.associate { (key, value) -> (if (key in legacy) "@$key" else key) to value })
    }

    /** [validation] with each location given back in the keys the payload used. */
    fun restore(validation: SchemaValidation): SchemaValidation {
        if (renamed.isEmpty() && !exhausted) return validation
        return validation.copy(
            truncated = validation.truncated || exhausted,
            violations = validation.violations.map { violation ->
                val match = renamed.firstOrNull { (current, _) ->
                    violation.location == current || violation.location.startsWith("$current/")
                } ?: return@map violation
                violation.copy(location = match.second + violation.location.removePrefix(match.first))
            },
        )
    }

    /**
     * Which of [KEYS] the catalog in play declares as properties of [type], or null when the budget
     * ran out first.
     *
     * A worklist rather than recursion: the catalog may have been inlined by an agent, and a long
     * enough chain of references would otherwise be a stack overflow. Each location is visited once,
     * so a cyclic one ends.
     */
    private fun declaredBy(type: String): Set<String>? {
        val base = SchemaLocation(ProtocolSchemas.AGENT_TO_RENDERER_URI, "")
        val pointer = "/components/${type.replace("~", "~0").replace("/", "~1")}"
        val start = registry.resolve("$CATALOG_PLACEHOLDER#$pointer", base) ?: return emptySet()
        val found = mutableSetOf<String>()
        val visited = mutableSetOf<SchemaLocation>()
        val pending = ArrayDeque(listOf(Pending(start, depth = 0)))
        while (pending.isNotEmpty()) {
            val (resolved, depth) = pending.removeLast()
            if (++steps > limits.maxSteps || depth > limits.maxDepth) {
                exhausted = true
                return null
            }
            val (schema, location) = resolved
            if (schema !is JsonObject || !visited.add(location)) continue
            (schema["properties"] as? JsonObject)?.let { properties ->
                KEYS.filterTo(found) { it in properties }
            }
            fun enqueue(next: SchemaRegistry.Resolved) = pending.addLast(Pending(next, depth + 1))
            (schema["\$ref"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                ?.let { registry.resolve(it, location) }
                ?.let(::enqueue)
            for (keyword in BRANCH_LISTS) {
                (schema[keyword] as? JsonArray)?.forEachIndexed { index, branch ->
                    enqueue(SchemaRegistry.Resolved(branch, location.step("$keyword/$index")))
                }
            }
            for (keyword in BRANCHES) {
                schema[keyword]?.let { enqueue(SchemaRegistry.Resolved(it, location.step(keyword))) }
            }
        }
        return found
    }

    private data class Pending(val resolved: SchemaRegistry.Resolved, val depth: Int)

    private fun SchemaLocation.step(steps: String) = copy(pointer = "$pointer/$steps")

    private companion object {
        const val COMPONENTS = "components"
        val COMPONENT_MESSAGES = setOf("createSurface", "updateComponents")
        val KEYS = listOf("catalogId", "accessibility", "metadata", Checkable.LEGACY_KEY)
        val BRANCH_LISTS = listOf("allOf", "anyOf", "oneOf")
        val BRANCHES = listOf("if", "then", "else")
    }
}
