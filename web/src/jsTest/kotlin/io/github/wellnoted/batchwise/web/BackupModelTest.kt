package io.github.wellnoted.batchwise.web

import io.github.wellnoted.batchwise.core.backup.BackupInfo
import io.github.wellnoted.batchwise.core.backup.BackupOffer
import io.github.wellnoted.batchwise.core.backup.RestorePreview
import io.github.wellnoted.batchwise.core.backup.RestoreRow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupModelTest {
    private class Server : Transport {
        val calls = mutableListOf<String>()
        var restored = """{"auditId":"ev1","seq":9,"changes":4,"photosAdded":0,"photosMissing":1}"""
        override suspend fun send(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
            calls += "$method $path"
            return when {
                method == "GET" && path == "/api/backups" -> HttpResult(200, """[{"id":"batchwise-a-daily.zip","info":{"createdAt":"2026-10-05T09:00:00Z","source":"server","reason":"daily","recipes":1},"bytes":10}]""")
                path.endsWith("/preview") -> HttpResult(200, WebJson.encodeToString(BackupOffer.serializer(), offer))
                path.endsWith("/restore") -> HttpResult(200, restored)
                path.endsWith("/undo") -> HttpResult(200, "{}")
                else -> HttpResult(404, """{"error":"no $path"}""")
            }
        }
    }

    private companion object {
        val offer = BackupOffer("upload-1", BackupInfo(createdAt = "2026-10-05T09:00:00Z", source = "phone", recipes = 3), RestorePreview(listOf(RestoreRow("Recipes", 3, 2, 1, 1))))
    }

    @Test
    fun aFileIsLookedIntoRestoredAndUndone() = runTest {
        val s = Server()
        val m = BackupModel(BatchWiseApi(s))
        m.open { offer }
        assertEquals("2 come back, 1 changes, 1 is removed", assertNotNull(m.offer).preview.rows.single().describe())
        assertTrue(s.calls.isEmpty(), "nothing changes before a yes")
        m.restore()
        assertEquals(listOf("POST /api/backups/upload-1/restore", "GET /api/backups"), s.calls)
        assertNull(m.offer)
        assertNull(m.working)
        assertTrue("1 photo wasn't in it." in m.done!!, m.done)
        m.undo()
        assertEquals("POST /api/audit/ev1/undo", s.calls.last())
        assertNull(m.undoId)
        assertTrue("undone" in m.done!!)
    }

    @Test
    fun aFileThatCantBeReadIsSaidAndNothingIsOffered() = runTest {
        val m = BackupModel(BatchWiseApi(Server()))
        m.open { throw ApiException(400, "This isn't a BatchWise backup file.") }
        assertEquals("This isn't a BatchWise backup file.", m.error)
        assertNull(m.offer)
        assertNull(m.working)
    }

    @Test
    fun aCopyTheServerKeepsCanBeRestored() = runTest {
        val s = Server().apply { restored = "{}" }
        val m = BackupModel(BatchWiseApi(s))
        m.load()
        m.openCopy(m.copies!!.single().id)
        m.restore()
        assertNull(m.undoId, "nothing changed, so there's nothing to undo")
        assertTrue("already" in m.done!!)
    }
}
