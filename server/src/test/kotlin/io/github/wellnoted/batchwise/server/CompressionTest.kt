package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.acceptsGzip
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** API answers are gzipped for clients that ask, and are the same JSON either way. */
class CompressionTest {
    @Test
    fun aSnapshotIsGzippedOnlyWhenAsked() {
        val dir = Files.createTempDirectory("bw-gzip")
        val service = BatchWiseService(FileStore(dir))
        val recipes = (1..30).map { n ->
            Recipe("r$n", "Lentil soup $n", 4.0, (1..12).map { RecipeIngredient("Ingredient $it of $n", quantity = it * n / 3.0, unit = MeasureUnit.G) })
        }
        runBlocking { service.submit(Principal.admin("setup", "setup"), "seed", recipes.map { Change.UpsertRecipe(it) }) }
        testApplication {
            application { batchWiseModule(service, Config.fromEnv(mapOf("BATCHWISE_DATA_DIR" to dir.toString(), "BATCHWISE_ADMIN_TOKEN" to "bw_test_token_long_enough")), PageFetcher()) }
            suspend fun snapshot(encoding: String?) = client.get("/api/sync/snapshot") {
                header(HttpHeaders.Authorization, "Bearer bw_test_token_long_enough")
                encoding?.let { header(HttpHeaders.AcceptEncoding, it) }
            }.also { assertEquals(HttpStatusCode.OK, it.status) }

            val plain = snapshot(null)
            assertNull(plain.headers[HttpHeaders.ContentEncoding])
            val zipped = snapshot("gzip")
            assertEquals("gzip", zipped.headers[HttpHeaders.ContentEncoding])
            assertEquals(HttpHeaders.AcceptEncoding, zipped.headers[HttpHeaders.Vary])
            assertContentEquals(plain.bodyAsBytes(), GZIPInputStream(zipped.bodyAsBytes().inputStream()).readBytes())
            assertTrue(zipped.bodyAsBytes().size * 4 < plain.bodyAsBytes().size, "${zipped.bodyAsBytes().size} of ${plain.bodyAsBytes().size} bytes")

            // A tiny answer isn't worth it.
            assertNull(client.get("/api/health") { header(HttpHeaders.AcceptEncoding, "gzip") }.headers[HttpHeaders.ContentEncoding])
        }
    }

    @Test
    fun acceptEncodingIsRead() {
        assertTrue(acceptsGzip("gzip"))
        assertTrue(acceptsGzip("deflate, gzip;q=1.0, br"))
        assertFalse(acceptsGzip("gzip;q=0"))
        assertFalse(acceptsGzip("br"))
        assertFalse(acceptsGzip(null))
    }
}
