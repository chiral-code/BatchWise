package io.github.wellnoted.batchwise.server.mcp

/** Thrown for bad tool arguments. Becomes an error result, not a protocol failure. */
internal class ToolInputException(message: String) : RuntimeException(message)

/** The constant called [text], ignoring case and with spaces or hyphens for underscores, or an error that lists the choices. */
internal inline fun <reified E : Enum<E>> choice(argument: String, text: String): E {
    val key = text.trim().uppercase().replace(' ', '_').replace('-', '_')
    return enumValues<E>().firstOrNull { it.name == key }
        ?: throw ToolInputException("$argument is one of ${enumValues<E>().joinToString { it.name.lowercase() }}, not '$text'")
}
