package io.github.wellnoted.batchwise.web

import io.github.wellnoted.batchwise.core.backup.BackupOffer
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.fetch.Headers
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestInit
import org.w3c.fetch.SAME_ORIGIN

/**
 * Uploads a photo the person picked as a recipe's photo. The bytes go as they are;
 * the server checks them, hashes them and stores them (POST /api/recipes/{id}/photo).
 */
suspend fun uploadRecipePhoto(recipeId: String, file: org.w3c.files.File) = uploadPhoto("/api/recipes/${BatchWiseApi.enc(recipeId)}/photo", file)

/** The same for an inventory item's own photo. */
suspend fun uploadItemPhoto(itemId: String, file: org.w3c.files.File) = uploadPhoto("/api/inventory/${BatchWiseApi.enc(itemId)}/photo", file)

private suspend fun uploadPhoto(path: String, file: org.w3c.files.File) { upload(path, file, file.type.ifEmpty { "image/jpeg" }, "the photo wasn't saved") }

/** Sends a backup file to the server, which answers what restoring it would do. */
suspend fun uploadBackup(file: org.w3c.files.File): BackupOffer =
    WebJson.decodeFromString(BackupOffer.serializer(), upload("/api/backups", file, "application/zip", "the file couldn't be read"))

private suspend fun upload(path: String, file: org.w3c.files.File, type: String, failed: String): String {
    val h = Headers()
    h.append("Content-Type", type)
    h.append(BatchWiseApi.CSRF_HEADER, "1")
    val response = reach { window.fetch(path, RequestInit(method = "POST", headers = h, body = file, credentials = RequestCredentials.SAME_ORIGIN)).await() }
    val text = reach { response.text().await() }
    if (!response.ok) {
        val message = runCatching { WebJson.parseToJsonElement(text).jsonObject["error"]!!.jsonPrimitive.content }
            .getOrDefault("$failed (${response.status})")
        throw ApiException(response.status.toInt(), message)
    }
    return text
}

/** Runs a request; no connection, or one dropped halfway, is an [ApiException] like any other refusal, which the screens show. */
internal suspend fun <T> reach(request: suspend () -> T): T = try {
    request()
} catch (e: CancellationException) {
    throw e
} catch (e: ApiException) {
    throw e
} catch (_: Throwable) {
    throw ApiException(0, "Can't reach the BatchWise server. Check the connection and try again.")
}

/** Same-origin `fetch`, so the session cookie goes along and nothing goes anywhere else. */
class FetchTransport : Transport {
    override suspend fun send(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
        val h = Headers()
        headers.forEach { (k, v) -> h.append(k, v) }
        val init = RequestInit(method = method, headers = h, body = body, credentials = RequestCredentials.SAME_ORIGIN)
        return reach {
            val response = window.fetch(path, init).await()
            HttpResult(response.status.toInt(), response.text().await())
        }
    }
}
