package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.store.ProposalStatus
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Stops the server at every write a change makes, starts it again, and checks that the change is wholly
 * there or wholly not: the data, the log that phones sync from, and the proposal it came from.
 */
class CrashSafetyTest {
    private val admin = Principal.admin("phone", "phone")
    private val agent = Principal("agent", "claude", io.github.wellnoted.batchwise.server.auth.Tokens.DEFAULT_AGENT_SCOPES, admin = false)

    /** Not an [Exception]: a stopped server runs no error handling. */
    private class Stopped : Error()

    /** Touches both data files. */
    private fun both(n: Int) = listOf(Change.UpsertRecipe(Recipe("r$n", "Recipe $n", 2.0, emptyList())), Change.UpsertInventoryItem(InventoryItem("i$n", "Item $n")))

    private fun seeded(): Path = Files.createTempDirectory("bw-crash").also { dir ->
        runBlocking { BatchWiseService(FileStore(dir)).submit(admin, "seed", both(0) + Change.UpsertFood(Food("f", "F", Nutrients()))) }
    }

    private fun leftovers(dir: Path) = Files.list(dir).use { l -> l.map { it.fileName.toString() }.filter { ".next." in it }.toList() }

    /** Stops [act] at its first write, then its second and so on, and hands [check] the restarted server. Returns the writes seen. */
    private fun atEveryWrite(prepare: suspend (BatchWiseService) -> Unit = {}, act: suspend (BatchWiseService) -> Unit, check: (BatchWiseService, String) -> Unit): List<String> {
        val seen = mutableListOf<String>()
        while (true) {
            val dir = seeded()
            runBlocking { prepare(BatchWiseService(FileStore(dir))) }
            var n = 0
            var stoppedAt: String? = null
            val store = FileStore(dir) { step -> if (n++ == seen.size) { stoppedAt = step; throw Stopped() } }
            try { runBlocking { act(BatchWiseService(store)) } } catch (_: Stopped) {}
            val at = stoppedAt ?: return seen
            seen += at
            val again = FileStore(dir).also { it.recover() }
            check(BatchWiseService(again), at)
            assertEquals(emptyList(), leftovers(dir), at)
            assertNull(again.recover(), "nothing is left to recover after stopping at $at")
            // And what's on the disk is what's in memory.
            assertEquals(again.snapshot, FileStore(dir).snapshot, at)
        }
    }

    private fun assertWhole(s: BatchWiseService, n: Int, at: String): Boolean {
        val recipe = s.snapshot.library.recipes.any { it.id == "r$n" }
        val item = s.snapshot.data.inventory.any { it.id == "i$n" }
        val event = s.store.auditIndex.any { it.summary == "change $n" }
        assertEquals(listOf(event, event), listOf(recipe, item), "stopped at $at: event $event, recipe $recipe, item $item")
        return event
    }

    @Test
    fun aChangeIsWhollyThereOrNot() {
        val outcomes = mutableSetOf<Boolean>()
        val steps = atEveryWrite(act = { it.submit(admin, "change 1", both(1)) }) { s, at ->
            outcomes += assertWhole(s, 1, at)
            // It can carry on: the next change gets the next number, and undo works.
            runBlocking {
                val next = s.submit(admin, "change 2", both(2))
                assertEquals(s.store.lastSeq, next.seq)
                s.undo(admin, next.auditId!!)
            }
            assertEquals((1..s.store.lastSeq).toList(), s.store.auditIndex.map { it.seq }, at)
        }
        assertEquals(5, steps.size, "$steps") // two files, the log, two renames
        assertEquals(setOf(true, false), outcomes)
    }

    @Test
    fun anApprovedProposalIsAppliedAndMarkedTogether() {
        val steps = atEveryWrite(
            prepare = { it.submit(agent, "change 1", both(1)) },
            act = { it.decide(admin, it.store.proposals.single().id, approve = true) },
        ) { s, at ->
            val applied = assertWhole(s, 1, at)
            val p = s.store.proposals.single()
            assertEquals(if (applied) ProposalStatus.APPROVED else ProposalStatus.PENDING, p.status, at)
            assertEquals(if (applied) s.store.auditIndex.last().id else null, p.auditId, at)
            // Still waiting, it can be approved; approved, it can be taken back.
            runBlocking { if (applied) s.reopen(admin, p.id) else s.decide(admin, p.id, approve = true) }
        }
        assertEquals(7, steps.size, "$steps")
    }

    @Test
    fun aGroupOfBatchesCutOffAnywhereInTheLogIsWhollyThereOrNot() = runBlocking<Unit> {
        fun batches() = (1..3).map { FileStore.Pending("phone", "phone", "change $it", both(it), "2026-12-27T00:00:00Z", "phone") }
        // Where the log stood before and after the three, from a run that isn't stopped.
        val whole = seeded()
        val from = Files.size(whole.resolve("audit.jsonl"))
        FileStore(whole).commitAll { batches() }
        val to = Files.size(whole.resolve("audit.jsonl"))
        val lines = Files.readAllBytes(whole.resolve("audit.jsonl")).withIndex().filter { it.value == '\n'.code.toByte() }.map { it.index + 1L }
        val cuts = ((from..to step 97).toList() + lines + lines.map { it - 1 } + (to - 1)).filter { it in from..to }.distinct()
        for (cut in cuts) {
            val dir = seeded()
            // Stopped with the log written and no file renamed, then the log cut short, as a torn write leaves it.
            try { FileStore(dir) { if (it.startsWith("replace")) throw Stopped() }.commitAll { batches() } } catch (_: Stopped) {}
            java.nio.channels.FileChannel.open(dir.resolve("audit.jsonl"), java.nio.file.StandardOpenOption.WRITE).use { it.truncate(cut) }
            val store = FileStore(dir).also { it.recover() }
            val there = (1..3).map { assertWhole(BatchWiseService(store), it, "a log of $cut bytes") }
            assertEquals(1, there.distinct().size, "all or none at $cut: $there")
            assertEquals(cut >= to - 1, there.first(), "at $cut of $to")
            store.commitAll { batches() }
            assertEquals(FileStore(dir).auditIndex, store.auditIndex)
        }
    }

    @Test
    fun aFullDiskChangesNothing() = runBlocking<Unit> {
        for (at in listOf("write library", "write household", "log")) {
            val dir = seeded()
            var full = true
            val store = FileStore(dir) { if (full && it.startsWith(at)) throw IOException("No space left on device") }
            val s = BatchWiseService(store)
            val before = store.snapshot
            assertFailsWith<IOException> { s.submit(admin, "change 1", both(1)) }
            assertEquals(before, store.snapshot)
            assertEquals(1, store.lastSeq)
            assertEquals(emptyList(), leftovers(dir))
            full = false
            s.submit(admin, "change 1", both(1))
            assertTrue(assertWhole(BatchWiseService(FileStore(dir)), 1, at))
        }
    }

    @Test
    fun aFileThatCouldNotBeReplacedCatchesUp() = runBlocking<Unit> {
        val later = mapOf<String, suspend (BatchWiseService) -> Unit>(
            "a change" to { it.submit(admin, "later", listOf(Change.UpsertInventoryItem(InventoryItem("i9", "Later")))) },
            "an unlogged write" to { it.store.update { s -> s.copy(data = s.data.copy(ingredientMatches = mapOf("a" to "f"))) to Unit } },
            "a proposal" to { it.store.updateProposals { l -> l.map { p -> p.copy(summary = "later") } } },
            "nothing" to { },
        )
        for (file in listOf("library", "household", "proposals")) for ((name, act) in later) {
            val at = "$file, then $name"
            val dir = seeded()
            BatchWiseService(FileStore(dir)).submit(agent, "change 1", both(1))
            var locked = false
            val store = FileStore(dir) { if (locked && it == "replace $file.json") throw IOException("in use") }
            val s = BatchWiseService(store)
            locked = true
            s.decide(admin, store.proposals.single().id, approve = true)
            // Still in use: a later write is refused rather than put in the wrong order.
            if (name != "nothing") assertFailsWith<IOException>(at) { act(s) }
            locked = false
            act(s)
            val again = FileStore(dir)
            again.recover()
            assertTrue(assertWhole(BatchWiseService(again), 1, at))
            assertEquals(store.snapshot, again.snapshot, at)
            assertEquals(store.proposals, again.proposals, at)
            assertEquals(ProposalStatus.APPROVED, again.proposals.single().status, at)
            assertEquals(emptyList(), leftovers(dir), at)
        }
    }

    @Test
    fun filesLeftFromAnOlderChangeAreNotPutBack() = runBlocking<Unit> {
        val dir = seeded()
        try { BatchWiseService(FileStore(dir) { if (it.startsWith("replace")) throw Stopped() }).submit(admin, "change 1", both(1)) } catch (_: Stopped) {}
        // A server from before this ran in between, and didn't know about them.
        FileStore(dir).commitAll { listOf(FileStore.Pending("phone", "phone", "change 2", both(2), "2026-12-27T00:00:00Z")) }
        val again = FileStore(dir).also { it.recover() }
        assertTrue(again.snapshot.data.inventory.any { it.id == "i2" }, "the newer change stays")
        assertEquals(emptyList(), leftovers(dir))
    }
}
