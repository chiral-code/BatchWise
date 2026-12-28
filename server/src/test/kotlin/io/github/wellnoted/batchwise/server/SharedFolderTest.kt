package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.server.auth.Access
import io.github.wellnoted.batchwise.core.state.Domain
import io.github.wellnoted.batchwise.server.auth.TokenRecord
import io.github.wellnoted.batchwise.server.store.FileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The command line changes tokens and codes in the folder of a running server, from a process of its own. */
class SharedFolderTest {
    private fun token(id: String) = TokenRecord(id, id, "hash-$id", emptyMap<Domain, Access>(), false, "2026-12-27T00:00:00Z")

    @Test
    fun twoStoresOnOneFolderLoseNothing() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("bw-shared")
        (1..4).map { s ->
            val store = FileStore(dir)
            async(Dispatchers.IO) { repeat(40) { i -> store.updateAuth { t, p -> Triple(t + token("$s-$i"), p, Unit) } } }
        }.awaitAll()
        assertEquals(160, FileStore(dir).tokens.map { it.id }.toSet().size)
    }

    @Test
    fun twoProcessesOnOneFolderLoseNothing() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("bw-shared")
        val java = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val others = (1..2).map { n ->
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "io.github.wellnoted.batchwise.server.SharedFolderTestKt", dir.toString(), "p$n")
                .redirectErrorStream(true).start()
        }
        val store = FileStore(dir)
        var i = 0
        while (others.any { it.isAlive }) store.updateTokens { it + token("server-${i++}") }
        others.forEach { p ->
            assertTrue(p.waitFor(60, TimeUnit.SECONDS))
            assertEquals(0, p.exitValue(), p.inputStream.bufferedReader().readText())
        }
        val ids = store.tokens.map { it.id }.toSet()
        assertEquals(i, ids.count { it.startsWith("server-") })
        assertEquals(60, ids.count { it.startsWith("p") })
    }
}

/** Another process, as the command line is: adds 30 tokens named after its second argument. */
fun main(args: Array<String>) = runBlocking {
    val store = FileStore(java.nio.file.Paths.get(args[0]))
    repeat(30) { i ->
        store.updateTokens { it + TokenRecord("${args[1]}-$i", "x", "h", emptyMap(), false, "2026-12-27T00:00:00Z") }
    }
}
