package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.state.SyncPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.assertNotNull
import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.Schedule
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.recipe.SubstitutionFeedback
import io.github.wellnoted.batchwise.core.recipe.SubstitutionRating
import io.github.wellnoted.batchwise.core.shopping.Product
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.auth.Tokens
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.core.state.SyncBatch
import io.github.wellnoted.batchwise.core.state.SyncPush
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UndoSyncTest {
    private val admin = Principal.admin("phone", "phone")
    private val agent = Principal("agent", "claude", Tokens.DEFAULT_AGENT_SCOPES, admin = false)

    private val soup = Recipe("soup", "Soup", 4.0, listOf(RecipeIngredient("Lentils", quantity = 400.0, unit = MeasureUnit.G)))

    private fun service() = BatchWiseService(FileStore(Files.createTempDirectory("bw-undo")))

    @Test
    fun everyChangeIsExactlyReversible() = runBlocking<Unit> {
        val s = service()
        // Some state for the changes to modify.
        s.submit(
            admin, "seed",
            listOf(
                Change.UpsertRecipe(soup), Change.UpsertFood(Food("lentils", "Lentils", Nutrients(kcal = 116.0))),
                Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)),
                Change.UpsertInventoryItem(InventoryItem("i1", "Rice")),
                Change.UpsertPlanEntry(PlanEntry("p1", "2026-10-19", "dinner", MealSource.FromRecipe("soup"), listOf(Attendee("thomas")))),
                Change.UpsertProduct(Product("lentils", "walmart", "Lentils 2 lb", Quantity(2.0, MeasureUnit.LB), sku = "1")),
                Change.RouteFood("gochujang", "hmart"),
            ),
        )
        val fb = SubstitutionFeedback("s1", SubstitutionRating.WORKED, by = "ande")
        val changes = listOf(
            Change.UpsertRecipe(soup.copy(title = "Better soup")), Change.UpsertRecipe(soup.copy(id = "new")), Change.DeleteRecipe("soup"),
            Change.UpsertFood(Food("lentils", "Red lentils", Nutrients(kcal = 116.0))), Change.DeleteFood("lentils"),
            Change.AddSubstitutionFeedback(fb),
            Change.RememberMatch("Lentils", "lentils", "Lentils", Role.CARB), Change.SetMatchMemory("x", "y"),
            Change.UpsertPlanEntry(PlanEntry("p2", "2026-10-20", "lunch", MealSource.Skip, listOf(Attendee("thomas")))), Change.DeletePlanEntry("p1"),
            Change.UpsertInventoryItem(InventoryItem("i1", "Rice", quantity = Quantity(500.0, MeasureUnit.G))), Change.DeleteInventoryItem("i1"),
            Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0)), Change.DeletePerson("thomas"),
            Change.SetSchedule("thomas", Schedule("16_8")),
            Change.UpsertProduct(Product("lentils", "walmart", "Lentils 4 lb", Quantity(4.0, MeasureUnit.LB), sku = "2")), Change.DeleteProduct("lentils", "walmart"),
            Change.RouteFood("gochujang", null), Change.RouteFood("tofu", "hmart"),
            Change.SetAutoApprove(true),
        )
        val before = s.snapshot
        for (c in changes) {
            val after = c.apply(before)
            val restored = c.inverse(before).fold(after) { acc, inv -> inv.apply(acc) }
            assertEquals(before, restored, "inverse of ${c.describe()} didn't restore the state")
        }
        // And a whole batch, which reverses in the opposite order.
        val e = s.store.commit("t", "t", "batch", changes, "2026-10-20T00:00:00Z")
        assertEquals(before, e.inverse.fold(s.snapshot) { acc, inv -> inv.apply(acc) })
    }

    @Test
    fun undoRestoresRefusesClobberingAndCanBeRedone() = runBlocking<Unit> {
        val s = service()
        val created = s.submit(admin, "Add soup", listOf(Change.UpsertRecipe(soup)))
        val renamed = s.submit(admin, "Rename soup", listOf(Change.UpsertRecipe(soup.copy(title = "Lentil soup"))))

        // Undoing the creation would clobber the later rename.
        val conflict = assertFailsWith<ConflictException> { s.undo(admin, created.auditId!!) }
        assertTrue(conflict.message!!.contains("Rename soup"), conflict.message)

        val undoRename = s.undo(admin, renamed.auditId!!)
        assertEquals("Soup", s.recipe("soup").title)
        assertFailsWith<ConflictException> { s.undo(admin, renamed.auditId!!) } // already undone

        // With the rename undone, the creation can be undone too.
        s.undo(admin, created.auditId!!)
        assertTrue(s.snapshot.library.recipes.none { it.id == "soup" })

        // An undo is itself an event, so it can be undone (redo).
        assertFailsWith<ConflictException> { s.undo(admin, undoRename.auditId!!) } // a later undo touched it
        s.undo(admin, undoRename.auditId!!, force = true)
        assertEquals("Lentil soup", s.recipe("soup").title)

        assertFailsWith<ForbiddenException> { s.undo(agent, created.auditId!!) }
    }

    @Test
    fun approvedProposalsAndMatchesUndo() = runBlocking<Unit> {
        val s = service()
        s.submit(admin, "seed", listOf(Change.UpsertRecipe(soup)))
        val proposed = s.submit(agent, "Rename", listOf(Change.UpsertRecipe(soup.copy(title = "Agent soup"))))
        assertEquals("proposed", proposed.status)
        s.decide(admin, proposed.proposalId!!, approve = true)
        val event = s.store.auditIndex.last()
        assertEquals("claude", event.actorName)
        s.undo(admin, event.id)
        assertEquals("Soup", s.recipe("soup").title)

        val matched = s.submit(admin, "match", listOf(Change.RememberMatch("Lentils", "usda:1", "Lentils, raw", Role.CARB)))
        assertEquals("usda:1", s.recipe("soup").ingredients.single().foodId)
        s.undo(admin, matched.auditId!!)
        assertNull(s.recipe("soup").ingredients.single().foodId)
        assertTrue(s.snapshot.data.ingredientMatches.isEmpty())
    }

    @Test
    fun auditIndexSurvivesRestart() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("bw-restart")
        val first = BatchWiseService(FileStore(dir))
        val e = first.submit(admin, "Add soup", listOf(Change.UpsertRecipe(soup)))
        first.submit(admin, "Add rice", listOf(Change.UpsertInventoryItem(InventoryItem("i1", "Rice"))))
        val second = BatchWiseService(FileStore(dir))
        assertEquals(2, second.store.lastSeq)
        assertEquals(listOf(1L, 2L), second.syncChanges(admin, 0, 10).events.map { it.seq })
        second.undo(admin, e.auditId!!)
        assertEquals(3, second.store.lastSeq)
    }

    @Test
    fun syncPullAndLastWriterWinsPush() = runBlocking<Unit> {
        val s = service()
        s.submit(admin, "Add soup", listOf(Change.UpsertRecipe(soup)))
        val snap = s.syncSnapshot(admin)
        assertEquals(1, snap.seq)
        assertEquals(listOf("soup"), snap.library.recipes.map { it.id })

        // Ande's phone renames the soup while Thomas's phone is offline.
        val ande = s.syncPush(admin, SyncPush("ande-phone", 1, listOf(SyncBatch("Rename", "2026-10-20T10:00:00Z", listOf(Change.UpsertRecipe(soup.copy(title = "Ande's soup")))))))
        assertEquals(listOf(2L), ande.applied)
        assertTrue(ande.conflicts.isEmpty())

        // Thomas's older offline edit to the same recipe loses, and is reported.
        val older = s.syncPush(admin, SyncPush("thomas-phone", 1, listOf(SyncBatch("Rename", "2026-10-20T09:00:00Z", listOf(Change.UpsertRecipe(soup.copy(title = "Thomas's soup")))))))
        assertTrue(older.applied.isEmpty())
        assertEquals("server", older.conflicts.single().winner)
        assertEquals("Ande's soup", s.recipe("soup").title)

        // A newer offline edit wins, and the conflict is still reported.
        val newer = s.syncPush(admin, SyncPush("thomas-phone", 1, listOf(SyncBatch("Rename", "2026-10-20T11:00:00Z", listOf(Change.UpsertRecipe(soup.copy(title = "Thomas's soup")))))))
        assertEquals(1, newer.applied.size)
        assertEquals("device", newer.conflicts.single().winner)
        assertEquals("Thomas's soup", s.recipe("soup").title)

        // Unrelated records never conflict, and the device's own earlier writes don't count against it.
        val unrelated = s.syncPush(admin, SyncPush("ande-phone", 1, listOf(SyncBatch("Rice", "2026-10-20T08:00:00Z", listOf(Change.UpsertInventoryItem(InventoryItem("i1", "Rice")))))))
        assertTrue(unrelated.conflicts.isEmpty())

        val feed = s.syncChanges(admin, 1, 100)
        assertEquals(listOf(2L, 3L, 4L), feed.events.map { it.seq })
        assertEquals(listOf("ande-phone", "thomas-phone", "ande-phone"), feed.events.map { it.deviceId })
        assertFailsWith<ForbiddenException> { s.syncChanges(agent, 0, 10) }
    }

    @Test
    fun oneClashingMealDoesntDropTheRestOfAPlan() = runBlocking<Unit> {
        val s = service()
        s.submit(admin, "Add soup", listOf(Change.UpsertRecipe(soup)))
        fun meal(day: Int, by: String) = PlanEntry("d$day", "2026-11-%02d".format(day), "dinner", MealSource.FromRecipe("soup"), listOf(Attendee(by)))
        // Ande's phone plans the 3rd while Thomas's, offline, has planned two weeks a little earlier.
        s.syncPush(admin, SyncPush("ande-phone", 1, listOf(SyncBatch("Plan dinner", "2026-10-20T10:00:00Z", listOf(Change.UpsertPlanEntry(meal(3, "ande")))))))
        val plan = (1..14).map { Change.UpsertPlanEntry(meal(it, "thomas")) }
        val r = s.syncPush(admin, SyncPush("thomas-phone", 1, listOf(SyncBatch("Create plan", "2026-10-20T09:00:00Z", plan))))
        assertEquals(1, r.applied.size)
        assertEquals("device", r.conflicts.single().winner, "it has a place in applied, which older apps go by")
        assertEquals(listOf("plan:d3"), r.conflicts.single().leftOut)
        assertEquals(14, s.snapshot.data.plan.size)
        assertEquals(listOf("d3"), s.snapshot.data.plan.filter { e -> e.attendees.any { it.personId == "ande" } }.map { it.id })
        // The feed carries only what was applied.
        assertEquals(13, s.syncChanges(admin, 2, 10).events.single().changes.size)
    }

    @Test
    fun aMoveThatClashesIsSkippedWhole() = runBlocking<Unit> {
        val s = service()
        s.submit(admin, "Add soup", listOf(Change.UpsertRecipe(soup)))
        fun meal(id: String, day: String) = PlanEntry(id, day, "dinner", MealSource.FromRecipe("soup"), listOf(Attendee("thomas")))
        s.submit(admin, "Plan", listOf(Change.UpsertPlanEntry(meal("tue", "2026-11-03"))))
        val base = s.store.lastSeq
        s.syncPush(admin, SyncPush("ande-phone", base, listOf(SyncBatch("Change Tuesday", "2026-10-20T10:00:00Z", listOf(Change.UpsertPlanEntry(meal("tue", "2026-11-03").copy(occasionId = "lunch")))))))
        val move = listOf(Change.DeletePlanEntry("tue"), Change.UpsertPlanEntry(meal("wed", "2026-11-04")))
        val r = s.syncPush(admin, SyncPush("thomas-phone", base, listOf(SyncBatch("Move", "2026-10-20T09:00:00Z", move))))
        assertEquals("server", r.conflicts.single().winner)
        assertEquals(listOf("tue"), s.snapshot.data.plan.map { it.id }, "the meal isn't on both days")
    }

    /** A meal is saved whole, with everyone's amounts in it, so an edit made without someone's logged amounts replaces them. */
    @Test
    fun aPushSentAgainIsAppliedOnce() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("bw-resend")
        val s = BatchWiseService(FileStore(dir))
        s.submit(admin, "Set up", listOf(Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        fun water(ml: Double) = Change.AddWater("ande", "2026-10-20", ml)
        fun drunk(of: BatchWiseService) = of.snapshot.data.water.single().addsMl
        val first = SyncPush("phone", 1, listOf(
            SyncBatch("Water", "2026-10-20T10:00:00Z", listOf(water(100.0), water(200.0)), listOf(SyncPart("1@a", 1), SyncPart("2@b", 1))),
            SyncBatch("More", "2026-10-20T10:01:00Z", listOf(water(300.0)), listOf(SyncPart("3@c", 1))),
        ))
        assertEquals(listOf(2L, 3L), s.syncPush(admin, first).applied)
        assertEquals(listOf(2L, 3L), s.syncPush(admin, first).applied, "the same answer")
        assertEquals(listOf(100.0, 200.0, 300.0), drunk(s))

        // After a restart, and with the first ones archived, only the new part of a joined batch counts.
        val again = BatchWiseService(FileStore(dir))
        assertNotNull(again.store.rotateAudit(over = 1, keep = 1))
        val joined = SyncPush("phone", 1, listOf(
            SyncBatch("Water", "2026-10-20T10:02:00Z", listOf(water(100.0), water(200.0), water(400.0)), listOf(SyncPart("1@a", 1), SyncPart("2@b", 1), SyncPart("4@d", 1))),
            first.batches[1],
        ))
        assertEquals(listOf(4L, 3L), again.syncPush(admin, joined).applied)
        assertEquals(listOf(100.0, 200.0, 300.0, 400.0), drunk(again))

        assertFailsWith<IllegalArgumentException> { s.syncPush(admin, SyncPush("phone", 1, listOf(SyncBatch("Bad", "2026-10-20T10:03:00Z", listOf(water(1.0)), listOf(SyncPart("5@e", 2)))))) }
    }

    @Test
    fun aPushSentAgainWhileTheFirstIsStillRunningIsAppliedOnce() = runBlocking<Unit> {
        val s = service()
        s.submit(admin, "Set up", listOf(Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        val push = SyncPush("phone", 1, listOf(SyncBatch("Water", "2026-10-20T10:00:00Z", listOf(Change.AddWater("ande", "2026-10-20", 250.0)), listOf(SyncPart("1@a", 1)))))
        val answers = (1..8).map { async(Dispatchers.Default) { s.syncPush(admin, push).applied } }.awaitAll()
        assertEquals(listOf(listOf(2L)), answers.distinct())
        assertEquals(listOf(250.0), s.snapshot.data.water.single().addsMl)
    }

    @Test
    fun aMealEditThatWouldReplaceLoggedAmountsIsNoticed() = runBlocking<Unit> {
        val s = service()
        val meal = PlanEntry("p1", "2026-10-19", "dinner", MealSource.FromRecipe("soup"), listOf(Attendee("thomas")))
        s.submit(admin, "seed", listOf(Change.UpsertRecipe(soup), Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertPlanEntry(meal)))
        val edited = s.submit(admin, "note", listOf(Change.UpsertPlanEntry(meal.copy(note = "early")))).auditId!!
        val base = s.store.lastSeq
        val ate = Change.SetAttendeeAmounts("p1", "thomas", mapOf("0" to Quantity(90.0, MeasureUnit.G)))
        s.syncPush(Principal.admin("a", "a"), SyncPush("a", base, listOf(SyncBatch("ate", "2099-10-19T19:00:00Z", listOf(ate)))))

        // Another phone, which hasn't seen that, changed the note before it: the amounts stay, and it is told.
        val late = s.syncPush(Principal.admin("b", "b"), SyncPush("b", base, listOf(SyncBatch("note", "2099-10-19T18:00:00Z", listOf(Change.UpsertPlanEntry(meal.copy(note = "late")))))))
        assertEquals("server", late.conflicts.single().winner)
        assertEquals(ate.amounts, s.snapshot.data.plan.single().attendees.single().amounts)
        // Undoing the older edit would lose them too.
        assertFailsWith<ConflictException> { s.undo(admin, edited) }
        assertEquals(ate.amounts, s.snapshot.data.plan.single().attendees.single().amounts)
    }
}
