package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.SubstitutionFeedback
import io.github.wellnoted.batchwise.core.recipe.SubstitutionRating
import io.github.wellnoted.batchwise.core.state.Change
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Things that used to stop sync, or leave it waiting for the next half-hourly run. */
class SyncKeepsGoingTest {
    private fun syncedStore() = memoryStore().apply {
        commit("People", listOf(Change.UpsertPerson(Person("a", "A", kcalOverride = 2000.0))))
        markPushed(outbox(10).map { it.localId to 1L })
        setMeta(SyncClient.META_LAST_SEQ, "1")
    }

    @Test
    fun anAgentsSubstitutionRatingDoesNotStopSync() {
        val store = syncedStore()
        val rating = AppJson.encodeToString(Change.serializer(), Change.AddSubstitutionFeedback(SubstitutionFeedback("s1", SubstitutionRating.WORKED, by = "agent:Claude")))
        val page = """
            {"lastSeq": 3, "events": [
              {"seq": 2, "id": "e2", "at": "2026-12-01T20:25:00Z", "actorName": "Claude", "deviceId": null, "summary": "Rate substitution",
               "changes": [$rating]},
              {"seq": 3, "id": "e3", "at": "2026-12-01T20:26:00Z", "actorName": "phone", "deviceId": "other", "summary": "Set dislikes",
               "changes": [{"kind": "set_dislikes", "words": ["olives"]}]}
            ]}
        """.trimIndent()
        val pages = ArrayDeque(listOf(page))
        val transport = object : SyncTransport {
            override fun get(path: String) = if (path.startsWith("/sync/changes")) pages.removeFirstOrNull() ?: """{"lastSeq": 3, "events": []}""" else "{}"
            override fun post(path: String, body: String) = error("nothing to push: $path")
        }
        val report = SyncClient(store, transport, "phone-1").sync()
        assertEquals(listOf("olives"), store.household()!!.dislikes, "the change after the rating still arrives")
        assertEquals("3", store.meta(SyncClient.META_LAST_SEQ))
        assertEquals(emptyList(), report.conflicts, "a rating is nothing to warn about")
    }

    @Test
    fun editsMadeDuringASyncAreSentSoonAfterIt() {
        val ok = SyncReport("2026-12-01T20:00:00Z")
        assertEquals(5, SyncWorker.followUp(ok, waitingBatches = 1, photosBefore = 0, photosLeft = 0, round = 0))
        assertNull(SyncWorker.followUp(ok, waitingBatches = 0, photosBefore = 0, photosLeft = 0, round = 0))
        assertNull(SyncWorker.followUp(ok.copy(heldBatches = 2), waitingBatches = 2, photosBefore = 0, photosLeft = 0, round = 0), "held batches wait for an update")
        assertNull(SyncWorker.followUp(ok.copy(error = "offline"), waitingBatches = 1, photosBefore = 0, photosLeft = 0, round = 0), "a failed sync has its own retry")
    }

    @Test
    fun photosCarryOnWhileEachRunGetsSome() {
        val ok = SyncReport("2026-12-01T20:00:00Z")
        assertEquals(60, SyncWorker.followUp(ok, 0, photosBefore = 0, photosLeft = 4000, round = 0))
        assertEquals(60, SyncWorker.followUp(ok, 0, photosBefore = 4000, photosLeft = 3500, round = 1))
        assertNull(SyncWorker.followUp(ok, 0, photosBefore = 3, photosLeft = 3, round = 2), "photos that keep failing don't keep the phone busy")
        assertTrue((0..100).any { SyncWorker.followUp(ok, 9, 0, 0, it) == null }, "it ends whatever happens")
    }
}
