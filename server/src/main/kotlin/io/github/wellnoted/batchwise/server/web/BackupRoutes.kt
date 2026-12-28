package io.github.wellnoted.batchwise.server.web

import io.github.wellnoted.batchwise.core.backup.BackupEntry
import io.github.wellnoted.batchwise.server.BackupException
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.ForbiddenException
import io.github.wellnoted.batchwise.server.ServerBackups
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.serialization.builtins.ListSerializer
import java.io.InputStream
import java.io.OutputStream

/**
 * Backups for the household's own devices: download one, see the copies the
 * server keeps, and restore either. Agents have no way to any of it.
 */
object BackupRoutes {
    /** Past what any household's photos come to, so a wrong file can't fill the disk. */
    private const val MAX_BYTES = 20L shl 30

    fun install(app: Application, service: BatchWiseService, backups: ServerBackups) {
        app.routing {
            get("/api/backup") {
                requireDevice(call)
                call.sendZip("batchwise-backup-${service.today()}.zip") { backups.writeNow(it) }
            }
            get("/api/backups") {
                requireDevice(call)
                call.respondJson(HttpStatusCode.OK, backups.list(), ListSerializer(BackupEntry.serializer()))
            }
            // A backup file from somewhere else. Answers what's in it and what restoring it would do; nothing changes yet.
            post("/api/backups") {
                requireDevice(call)
                val length = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
                if ((length ?: 0) > MAX_BYTES) throw BackupException(413, TOO_LARGE)
                val body = call.receiveChannel()
                call.respondJson(HttpStatusCode.OK, backups.receive(length) { out -> body.toInputStream().use { it.copyAtMost(out) } })
            }
            get("/api/backups/{id}") {
                requireDevice(call)
                val id = call.parameters["id"]!!
                val offer = backups.offer(id)
                call.sendZip(ServerBackups.downloadName(offer.info, service.zone())) { backups.writeStored(id, it) }
            }
            get("/api/backups/{id}/preview") {
                requireDevice(call)
                call.respondJson(HttpStatusCode.OK, backups.offer(call.parameters["id"]!!))
            }
            post("/api/backups/{id}/restore") {
                requireDevice(call)
                call.respondJson(HttpStatusCode.OK, backups.restore(call.principal, call.parameters["id"]!!))
            }
        }
    }

    private const val TOO_LARGE = "This file is larger than any BatchWise backup."

    private fun InputStream.copyAtMost(out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = read(buf)
            if (n < 0) return
            total += n
            if (total > MAX_BYTES) throw BackupException(413, TOO_LARGE)
            out.write(buf, 0, n)
        }
    }

    private suspend fun ApplicationCall.sendZip(name: String, write: suspend (OutputStream) -> Unit) {
        response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, name).toString())
        response.header(HttpHeaders.CacheControl, "no-store")
        respondOutputStream(ContentType.Application.Zip) { write(this) }
    }

    private fun requireDevice(call: ApplicationCall) {
        if (!call.principal.admin) throw ForbiddenException("backups need a household device token")
    }
}
