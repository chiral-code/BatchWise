package io.github.wellnoted.batchwise.server.mcp

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Thrown for bad tool arguments. Becomes an error result, not a protocol failure. */
internal class ToolInputException(message: String) : RuntimeException(message)

/**
 * Checks a tool call's arguments against the tool's schema before anything runs. A misspelled name or a
 * value of the wrong kind used to read as "not given", so `allergens` sent as an object saved a food
 * without its allergens, and the caller was told all went well.
 *
 * Models often send the right value in the wrong wrapping ("3" for 3, a list as JSON text), and that is
 * unwrapped rather than refused. Missing arguments are left to the tools, which say what they need.
 */
internal object ToolArguments {
    /** [args] with values unwrapped, or a [ToolInputException] that names every problem at once. */
    fun check(tool: String, properties: JsonObject, args: JsonObject): JsonObject {
        val problems = mutableListOf<String>()
        val out = fields(properties, args, "", problems)
        if (problems.isEmpty()) return out
        val names = if (problems.any { it.startsWith("unknown argument") }) ". $tool takes: ${properties.keys.joinToString().ifEmpty { "no arguments" }}" else ""
        throw ToolInputException(problems.take(MOST_PROBLEMS).joinToString("; ") + names)
    }

    private fun fields(properties: JsonObject, args: JsonObject, at: String, problems: MutableList<String>): JsonObject = JsonObject(
        args.mapValues { (name, value) ->
            val spec = properties[name] as? JsonObject
            if (spec == null) {
                val close = closest(name, properties.keys)
                problems += "unknown argument '$at$name'" + (close?.let { " (did you mean '$it'?)" } ?: if (at.isEmpty()) "" else " (it takes ${properties.keys.joinToString()})")
                value
            } else value(spec, value, at + name, problems)
        },
    )

    private fun value(spec: JsonObject, v: JsonElement, at: String, problems: MutableList<String>): JsonElement {
        if (v is JsonNull) return v
        fun wrong(what: String): JsonElement { problems += "'$at' must be $what, not ${brief(v)}"; return v }
        // Empty text for a number, switch or list means "not given", as it always has.
        val text = (v as? JsonPrimitive)?.contentOrNull
        return when ((spec["type"] as? JsonPrimitive)?.contentOrNull) {
            "string" -> if (v is JsonPrimitive) v else wrong("text")
            "number" -> when {
                text != null && text.isBlank() -> JsonNull
                else -> (v as? JsonPrimitive)?.let { it.doubleOrNull ?: text?.trim()?.toDoubleOrNull() }?.takeIf { it.isFinite() }
                    ?.let { if (v is JsonPrimitive && v.isString) JsonPrimitive(it) else v } ?: wrong("a number")
            }
            "integer" -> when {
                text != null && text.isBlank() -> JsonNull
                else -> (v as? JsonPrimitive)?.let { p -> p.longOrNull ?: (p.doubleOrNull ?: text?.trim()?.toDoubleOrNull())?.takeIf { it.isFinite() && it % 1.0 == 0.0 }?.toLong() }
                    ?.let { JsonPrimitive(it) } ?: wrong("a whole number")
            }
            "boolean" -> if (text != null && text.isBlank()) JsonNull else (v as? JsonPrimitive)?.booleanOrNull?.let { JsonPrimitive(it) } ?: wrong("true or false")
            "array" -> {
                val items = spec["items"] as? JsonObject
                val list = v as? JsonArray ?: (text?.let(::parsed) as? JsonArray)
                when {
                    list != null -> JsonArray(list.mapIndexed { i, el -> if (items == null) el else value(items, el, "$at[$i]", problems) })
                    text != null && text.isBlank() -> JsonNull
                    // "a, b" for a list of names: Args.strings splits it.
                    text != null && (items?.get("type") as? JsonPrimitive)?.contentOrNull == "string" -> v
                    else -> wrong("a list")
                }
            }
            "object" -> {
                val o = v as? JsonObject ?: (text?.let(::parsed) as? JsonObject) ?: return if (text != null && text.isBlank()) JsonNull else wrong("an object")
                val properties = spec["properties"] as? JsonObject
                val each = spec["additionalProperties"] as? JsonObject
                when {
                    properties != null -> fields(properties, o, "$at.", problems)
                    each != null -> JsonObject(o.mapValues { (k, el) -> value(each, el, "$at.$k", problems) })
                    else -> o
                }
            }
            else -> v
        }
    }

    private fun parsed(text: String): JsonElement? =
        text.trim().takeIf { it.startsWith("[") || it.startsWith("{") }?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }

    private fun brief(v: JsonElement): String = v.toString().let { if (it.length > 60) it.take(60) + "…" else it }

    /** The argument [name] was probably meant to be: the same but for case, underscores or a plural, a near miss, or one that contains it. */
    internal fun closest(name: String, known: Collection<String>): String? {
        fun plain(s: String) = s.lowercase().filter { it.isLetterOrDigit() }.removeSuffix("s")
        val n = plain(name)
        if (n.isEmpty()) return null
        return known.firstOrNull { plain(it) == n }
            ?: known.minByOrNull { distance(n, plain(it)) }?.takeIf { distance(n, plain(it)) <= if (n.length <= 4) 1 else 2 }
            ?: known.singleOrNull { n.length >= 3 && (n in plain(it) || (plain(it).length >= 3 && plain(it) in n)) }
    }

    private fun distance(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val next = IntArray(b.length + 1)
            next[0] = i + 1
            for (j in b.indices) next[j + 1] = minOf(row[j + 1] + 1, next[j] + 1, row[j] + if (a[i] == b[j]) 0 else 1)
            row = next
        }
        return row[b.length]
    }

    /** Fields of [json] that reading it as [type] would drop without a word, such as `ingredients[0].amount`. */
    @OptIn(ExperimentalSerializationApi::class)
    fun unknownFields(json: JsonElement, type: SerialDescriptor, at: String = ""): List<String> = when {
        json is JsonArray && type.kind == StructureKind.LIST -> json.flatMapIndexed { i, el -> unknownFields(el, type.getElementDescriptor(0), "$at[$i]") }
        json is JsonObject && type.kind == StructureKind.MAP -> json.flatMap { (k, el) -> unknownFields(el, type.getElementDescriptor(1), "$at.$k") }
        json is JsonObject && type.kind == StructureKind.CLASS -> json.flatMap { (k, el) ->
            val path = if (at.isEmpty()) k else "$at.$k"
            val i = type.getElementIndex(k)
            if (i < 0) listOf(path) else unknownFields(el, type.getElementDescriptor(i), path)
        }
        type.kind is PolymorphicKind -> emptyList()
        else -> emptyList()
    }

    private const val MOST_PROBLEMS = 8
}

/** The constant called [text], ignoring case and with spaces or hyphens for underscores, or an error that lists the choices. */
internal inline fun <reified E : Enum<E>> choice(argument: String, text: String): E {
    val key = text.trim().uppercase().replace(' ', '_').replace('-', '_')
    return enumValues<E>().firstOrNull { it.name == key }
        ?: throw ToolInputException("$argument is one of ${enumValues<E>().joinToString { it.name.lowercase() }}, not '$text'")
}
