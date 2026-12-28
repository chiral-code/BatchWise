package io.github.wellnoted.batchwise.core.backup

import io.github.wellnoted.batchwise.core.Fixtures
import io.github.wellnoted.batchwise.core.cooking.Appliance
import io.github.wellnoted.batchwise.core.cooking.ApplianceType
import io.github.wellnoted.batchwise.core.food.DietRule
import io.github.wellnoted.batchwise.core.food.Restriction
import io.github.wellnoted.batchwise.core.food.Severity
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.DrinkCount
import io.github.wellnoted.batchwise.core.household.Household
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.PlannedDrink
import io.github.wellnoted.batchwise.core.household.Schedule
import io.github.wellnoted.batchwise.core.household.StorageArea
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.household.StoreCategoryDef
import io.github.wellnoted.batchwise.core.household.WaterDay
import io.github.wellnoted.batchwise.core.interchange.BatchWiseDocument
import io.github.wellnoted.batchwise.core.interchange.UnsupportedDocumentException
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.DrinkPairing
import io.github.wellnoted.batchwise.core.recipe.SubstitutionFeedback
import io.github.wellnoted.batchwise.core.recipe.SubstitutionRating
import io.github.wellnoted.batchwise.core.shopping.ExtraItem
import io.github.wellnoted.batchwise.core.shopping.Product
import io.github.wellnoted.batchwise.core.shopping.RoutingRules
import io.github.wellnoted.batchwise.core.shopping.Store
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.EatenMark
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RestoreTest {
    private fun sha(n: Int) = n.toString(16).padStart(64, '0')

    /** Some household: each record is there or not, and in one of a few forms, so two of these differ in every way at once. */
    private fun some(r: Random): Snapshot {
        fun <T> List<T>.few(): List<T> = filter { r.nextInt(3) > 0 }
        val people = listOf("sam", "alex", "kit", "jo").few().map {
            Person(
                it, it.replaceFirstChar(Char::uppercase), kcalOverride = 2000.0 + 100 * r.nextInt(3), child = r.nextInt(5) == 0,
                restrictions = if (r.nextInt(4) == 0) listOf(Restriction(DietRule.NO_ALCOHOL, Severity.PREFERENCE)) else emptyList(),
                tripId = if (r.nextInt(3) == 0) "trip-1" else null,
            )
        }
        fun eaters() = listOf("sam", "alex", "kit", "jo").few().ifEmpty { listOf("sam") }
        val plan = (1..6).toList().few().map { PlanEntry("e$it", "2026-10-0$it", "dinner", MealSource.FromRecipe("r${r.nextInt(4)}"), eaters().map(::Attendee), tripId = if (r.nextInt(4) == 0) "trip-0" else null) }
        val drinks = (1..4).toList().few().map { PlannedDrink("d$it", "2026-10-0$it", PlannedDrink.ON_ITS_OWN, DrinkPairing(if (it % 2 == 0) "Red wine" else "Lemonade", alcoholic = it % 2 == 0), eaters()) }
        val areas = if (r.nextBoolean()) emptyList() else listOf(StorageArea("area-pantry", "Pantry", StorageLocation.PANTRY), StorageArea("a1", "Garage ${r.nextInt(2)}", StorageLocation.FREEZER))
        return Snapshot(
            BatchWiseDocument(
                foods = listOf(Fixtures.rice, Fixtures.egg, Fixtures.oil).few().map { it.copy(name = it.name + " " + r.nextInt(2)) },
                recipes = (0..4).toList().few().map { Fixtures.bowl.copy(id = "r$it", title = "Bowl $it ${r.nextInt(2)}") },
            ),
            HouseholdData(
                household = Household(
                    people = people, schedules = people.map { it.id }.few().associateWith { Schedule(if (r.nextBoolean()) "omad" else "standard") },
                    stores = listOf(Store("walmart", "Walmart"), Store("aldi", "Aldi ${r.nextInt(2)}"), Store("hmart", "H Mart")).few(),
                    routing = RoutingRules(if (r.nextBoolean()) "walmart" else "aldi", byFood = listOf("rice", "egg").few().associateWith { listOf("aldi", "hmart").random(r) }),
                    products = listOf("rice", "egg").few().map { Product(it, "aldi", "Some $it", Quantity(1.0, MeasureUnit.LB), priceCents = 100L * r.nextInt(3)) },
                    dislikes = listOf("olives", "tuna").few(), autoApprove = r.nextBoolean(), storageAreas = areas,
                    storeCategories = if (r.nextBoolean()) emptyList() else listOf(StoreCategoryDef("cat-pets", "Pets", "🐾")),
                    timeZone = listOf(null, "America/Phoenix", "Europe/Paris").random(r), homemadeBeans = r.nextBoolean(),
                    appliances = if (r.nextBoolean()) emptyList() else listOf(Appliance(ApplianceType.entries[0], 1 + r.nextInt(2))), instantPotBeans = r.nextBoolean(),
                ),
                plan = plan,
                inventory = (1..5).toList().few().map { InventoryItem("i$it", "Item $it", quantity = Quantity(1.0 + r.nextInt(3), MeasureUnit.LB), location = StorageLocation.entries[r.nextInt(2)], areaId = listOf(null, "a1").random(r)) },
                ingredientMatches = listOf("rice", "eggs", "oil").few().associateWith { listOf("rice", "egg").random(r) },
                extras = (1..3).toList().few().map { ExtraItem("x$it", "Thing $it ${r.nextInt(2)}") },
                eaten = plan.few().map { EatenMark(it.id, it.attendees.first().personId, it.date) },
                recipeImages = (0..4).toList().few().associate { "r$it" to sha(r.nextInt(3)) },
                inventoryImages = listOf("item:i1", "food:rice").few().associateWith { sha(r.nextInt(3)) },
                itemCategories = listOf("item:i2", "food:egg").few().associateWith { "cat-pets" },
                drinks = drinks,
                drinkCounts = drinks.flatMap { d -> d.people.filter { p -> people.any { it.id == p } }.map { DrinkCount(d.id, it, 1.0 + r.nextInt(2)) } }.few(),
                water = listOf("sam", "alex").few().map { WaterDay(it, "2026-10-01", listOf(250.0 + r.nextInt(2) * 100)) },
                listChecks = listOf("2026-10-05..2026-10-11", "away:2026-10-05..2026-10-11").few().associateWith { listOf("rice", "egg", "salt").few().toSet() }.filterValues { it.isNotEmpty() },
            ),
        )
    }

    private fun List<Change>.applyTo(s: Snapshot) = fold(s) { at, c -> c.apply(at) }

    /** Everything about [s] in an order of its own: maps and records keep the order they were added in, which a restore needn't match. */
    private fun content(s: Snapshot): List<Any?> {
        val h = s.data.household
        return listOf(
            s.library.recipes.associateBy { it.id }, s.library.foods.associateBy { it.id }, s.data.plan.associateBy { it.id }, s.data.inventory.associateBy { it.id },
            s.data.ingredientMatches, s.data.extras.toSet(), s.data.eaten.toSet(), s.data.recipeImages, s.data.inventoryImages, s.data.itemCategories,
            s.data.drinks.toSet(), s.data.drinkCounts.toSet(), s.data.water.toSet(), s.data.listChecks,
            h.copy(people = emptyList(), stores = emptyList(), products = emptyList(), schedules = emptyMap(), routing = RoutingRules(h.routing.defaultStoreId)),
            h.people.toSet(), h.stores.toSet(), h.products.toSet(), h.schedules, h.routing.byFood,
        )
    }

    private fun same(expected: Snapshot, actual: Snapshot, message: String) =
        content(expected).zip(content(actual)).forEach { (e, a) -> assertEquals(e, a, message) }

    @Test
    fun theChangesTurnAnyHouseholdIntoTheOneInTheBackupAndUndoTurnsItBack() {
        repeat(600) { seed ->
            val r = Random(seed)
            val now = some(r)
            val backup = some(r)
            val changes = Restore.changes(now, backup)
            var s = now
            val inverses = mutableListOf<List<Change>>()
            for (c in changes) { inverses += c.inverse(s); s = c.apply(s) }
            same(backup, s, "seed $seed")
            assertEquals(emptyList(), Restore.changes(s, backup), "seed $seed: restoring again changes nothing")
            same(now, inverses.asReversed().flatten().applyTo(s), "seed $seed: undo")
        }
    }

    @Test
    fun anEmptyHouseholdGetsEverythingBackInItsOrder() {
        repeat(50) { seed ->
            val backup = some(Random(seed))
            val s = Restore.changes(Snapshot(), backup).applyTo(Snapshot())
            same(backup, s, "seed $seed")
            assertContentEquals(backup.data.household.people, s.data.household.people)
            assertContentEquals(backup.library.recipes, s.library.recipes)
            assertContentEquals(backup.data.plan, s.data.plan)
        }
    }

    @Test
    fun whatWasDeletedComesBackInItsPlace() {
        val recipes = (1..4).map { Fixtures.bowl.copy(id = "r$it") }
        val backup = Snapshot(BatchWiseDocument(recipes = recipes))
        val now = Snapshot(BatchWiseDocument(recipes = listOf(recipes[0], recipes[3])))
        assertEquals(listOf("r1", "r2", "r3", "r4"), Restore.changes(now, backup).applyTo(now).library.recipes.map { it.id })
    }

    @Test
    fun aPhotoNobodyHasIsLeftAsItIs() {
        val backup = Snapshot(data = HouseholdData(recipeImages = mapOf("a" to sha(1), "b" to sha(2), "c" to sha(3))))
        val now = Snapshot(data = HouseholdData(recipeImages = mapOf("a" to sha(9), "c" to sha(3), "d" to sha(4))))
        val s = Restore.changes(now, backup) { it == sha(2) }.applyTo(now)
        assertEquals(mapOf("a" to sha(9), "c" to sha(3), "b" to sha(2)), s.data.recipeImages)
        assertEquals(2, Restore.preview(now, backup) { it == sha(2) }.missingPhotos)
    }

    @Test
    fun ratingsOfSubstitutionsAreAddedAndNeverTakenAway() {
        val mine = SubstitutionFeedback("s1", SubstitutionRating.WORKED, by = "sam")
        val theirs = SubstitutionFeedback("s2", SubstitutionRating.FAILED, by = "alex")
        val now = Snapshot(BatchWiseDocument(substitutionFeedback = listOf(mine)))
        assertEquals(listOf(mine, theirs), Restore.changes(now, Snapshot(BatchWiseDocument(substitutionFeedback = listOf(mine, theirs)))).applyTo(now).library.substitutionFeedback)
        assertEquals(emptyList(), Restore.changes(now, Snapshot()))
    }

    @Test
    fun thePreviewCountsWhatWouldHappen() {
        val bowl = Fixtures.bowl
        val backup = Snapshot(
            BatchWiseDocument(recipes = listOf(bowl.copy(id = "a"), bowl.copy(id = "b"), bowl.copy(id = "c"))),
            HouseholdData(Household(timeZone = "Europe/Paris"), recipeImages = mapOf("a" to sha(1))),
        )
        val now = Snapshot(BatchWiseDocument(recipes = listOf(bowl.copy(id = "a"), bowl.copy(id = "b", title = "Changed"), bowl.copy(id = "z"))))
        val p = Restore.preview(now, backup)
        assertEquals(listOf(RestoreRow("Recipes", 3, added = 1, changed = 1, removed = 1)), p.rows)
        assertEquals("1 comes back, 1 changes, 1 is removed", p.rows.single().describe())
        assertEquals(1, p.settings)
        assertEquals(1, p.photos)
        assertTrue(Restore.preview(backup, backup).nothing)
        assertEquals("no change", Restore.preview(backup, backup).rows.single().describe())
    }

    @Test
    fun aBackupReadsBackAsItWasAndOthersAreRefusedInPlainWords() {
        repeat(20) { seed ->
            val s = some(Random(seed))
            assertEquals(s.library.recipes, Backups.decode(Backups.encodeLibrary(s), Backups.encodeHousehold(s)).library.recipes)
            assertEquals(s.data, Backups.decode(Backups.encodeLibrary(s), Backups.encodeHousehold(s)).data)
        }
        val info = BackupInfo.of(some(Random(1)), "2026-10-01T08:00:00Z", "server")
        assertEquals(info, Backups.decodeInfo(Backups.encode(info)))
        assertTrue("newer version" in assertFailsWith<UnsupportedDocumentException> { Backups.decodeInfo(Backups.encode(info.copy(version = 2))) }.message!!)
        for (other in listOf("{}", "hello", """{"format":"batchwise","version":1}""")) {
            assertEquals(Backups.NOT_A_BACKUP, assertFailsWith<UnsupportedDocumentException> { Backups.decodeInfo(other) }.message)
        }
    }
}
