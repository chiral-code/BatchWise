package io.github.wellnoted.batchwise.core.property

import io.github.wellnoted.batchwise.core.property.ChangeGen.settled
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.StorageArea
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.household.mayHave
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** What sync, undo and proposals take for granted about every kind of change, on generated households. */
class ChangePropertiesTest {
    private val json = Json { encodeDefaults = true; explicitNulls = false; classDiscriminator = "kind" }

    private fun List<Change>.on(s: Snapshot) = fold(s) { acc, c -> c.apply(acc) }

    /** The parts of two households that differ, to keep a failure readable. */
    private fun differs(want: Snapshot, got: Snapshot): String? {
        val a = settled(want); val b = settled(got)
        if (a == b) return null
        fun parts(s: Snapshot) = listOf(
            "recipes" to s.library.recipes, "foods" to s.library.foods, "feedback" to s.library.substitutionFeedback, "people" to s.data.household.people,
            "household" to s.data.household.copy(people = emptyList()), "plan" to s.data.plan, "inventory" to s.data.inventory, "extras" to s.data.extras, "eaten" to s.data.eaten,
            "drinks" to s.data.drinks, "drinkCounts" to s.data.drinkCounts, "water" to s.data.water, "matches" to s.data.ingredientMatches,
            "images" to s.data.recipeImages, "itemImages" to s.data.inventoryImages, "categories" to s.data.itemCategories,
        )
        return parts(a).zip(parts(b)).filter { (x, y) -> x != y }.joinToString("\n") { (x, y) -> "${x.first}\n  want ${x.second}\n  got  ${y.second}" }.ifEmpty { "something else differs" }
    }

    /**
     * Undo is not exact, on purpose, for someone who may no longer have a drink that was planned for them
     * (now marked a child, or it is now alcoholic): putting the drink back leaves them off it. Nor for
     * water logged by someone who has since been removed.
     */
    private fun undoIsExact(s: Snapshot) = s.data.water.all { s.data.household.person(it.personId) != null } && s.data.drinks.all { it == it.forPeople(s.data.household) } &&
        s.data.drinkCounts.all { n -> val d = s.data.drinks.firstOrNull { it.id == n.drinkId }; val p = s.data.household.person(n.personId); d != null && p != null && p.mayHave(d.drink) }

    @Test
    fun undoPutsEverythingBack() = property(60000) { t ->
        val before = ChangeGen.state(t)
        if (!undoIsExact(before)) return@property null
        val c = ChangeGen.change(t)
        differs(before, c.inverse(before).on(c.apply(before)))?.let { "$c\n$it" }
    }

    @Test
    fun undoingAnInventoryChangePutsItBack() = property(20000) { t ->
        val before = ChangeGen.state(t, ChangeGen::inventoryChange)
        val c = ChangeGen.inventoryChange(t)
        differs(before, c.inverse(before).on(c.apply(before)))?.let { "$c\n$it" }
    }

    /** Found by the test above: undo left the bag in the garage. */
    @Test
    fun undoingAMoveOutOfTheDefaultFreezerBringsItBack() {
        val garage = StorageArea("garage", "Garage freezer", StorageLocation.FREEZER)
        val peas = InventoryItem("peas", "Peas", quantity = Quantity(2.0, MeasureUnit.ITEM), location = StorageLocation.FREEZER)
        val before = listOf(Change.UpsertStorageArea(garage), Change.UpsertInventoryItem(peas)).on(Snapshot())
        val move = Change.MoveInventory("peas", StorageLocation.FREEZER, "2026-12-01", area = "garage")
        val moved = move.apply(before)
        assertEquals("garage", moved.data.inventory.single().areaId)
        assertEquals(before, move.inverse(before).on(moved))
        // And the other way, as phones get it.
        val home = Change.MoveInventory("peas", StorageLocation.FREEZER, "2026-12-02")
        assertEquals(home.apply(moved), home.wholeRecords(moved).on(moved))
    }

    @Test
    fun undoingABatchPutsEverythingBack() = property(20000) { t ->
        val before = ChangeGen.state(t)
        var s = before
        if (!undoIsExact(before)) return@property null
        val undo = mutableListOf<List<Change>>()
        val batch = t.list(5) { ChangeGen.change(t) }
        for (c in batch) { undo += c.inverse(s); s = c.apply(s); if (!undoIsExact(s)) return@property null }
        differs(before, undo.asReversed().flatten().on(s))?.let { "$batch\n$it" }
    }

    @Test
    fun theSyncFormSaysTheSameAndCanArriveTwice() = property(60000) { t ->
        val before = ChangeGen.state(t)
        val c = ChangeGen.change(t)
        // The app starts a batch as a new item.
        if (c is Change.StartProcess && before.data.inventory.any { it.id == c.item.id }) return@property null
        val after = c.apply(before)
        val records = c.wholeRecords(before)
        val once = records.on(before)
        // Feedback is a list of ratings, where a second one is a second rating.
        (differs(after, once) ?: if (c is Change.AddSubstitutionFeedback || c is Change.RemoveSubstitutionFeedback) null else differs(once, records.on(once))?.let { "twice: $it" })
            ?.let { "$c\nas $records\n$it" }
    }

    @Test
    fun changesAndHouseholdsSurviveJson() = property(20000) { t ->
        val c = ChangeGen.change(t)
        val back = json.decodeFromString(Change.serializer(), json.encodeToString(Change.serializer(), c))
        val s = ChangeGen.state(t)
        val data = json.decodeFromString(HouseholdData.serializer(), json.encodeToString(HouseholdData.serializer(), s.data))
        if (back != c) "$c\nread back as $back" else differs(s, s.copy(data = data))
    }

    /** Whether [b] means something different once [a] is in: these are meant to depend on it. */
    private fun oneNeedsTheOther(a: Change, b: Change): Boolean = when (a) {
        // Water, drinks and trips look at who is in the household, and who is a child or travelling.
        is Change.UpsertPerson, is Change.DeletePerson -> b is Change.AddWater || b is Change.UpsertPlannedDrink || b is Change.SetDrinkCount || b is Change.UpsertPlanEntry
        // A remembered match fills in the recipes there are.
        is Change.RememberMatch -> b is Change.UpsertRecipe
        else -> false
    }

    /** Sync only checks changes that share a key for conflicts, so the rest must not care who went first. */
    @Test
    fun changesWithNoKeyInCommonGiveTheSameResultInEitherOrder() = property(60000) { t ->
        val s = ChangeGen.state(t)
        val a = ChangeGen.change(t)
        val b = ChangeGen.change(t)
        if (a.keys(s).intersect(b.keys(s)).isNotEmpty() || oneNeedsTheOther(a, b) || oneNeedsTheOther(b, a)) return@property null
        fun sorted(x: Snapshot) = settled(x).let { y -> y.copy(
            library = y.library.copy(recipes = y.library.recipes.sortedBy { it.id }, foods = y.library.foods.sortedBy { it.id }, substitutionFeedback = y.library.substitutionFeedback.sortedBy { it.toString() }),
            data = y.data.copy(
                plan = y.data.plan.sortedBy { it.id }, inventory = y.data.inventory.sortedBy { it.id }, extras = y.data.extras.sortedBy { it.id }, drinks = y.data.drinks.sortedBy { it.id },
                household = y.data.household.copy(people = y.data.household.people.sortedBy { it.id }, products = y.data.household.products.sortedBy { it.foodId + it.storeId },
                    stores = y.data.household.stores.sortedBy { it.id }, storageAreas = y.data.household.storageAreas.sortedBy { it.id }, storeCategories = y.data.household.storeCategories.sortedBy { it.id }),
            ),
        ) }
        differs(sorted(b.apply(a.apply(s))), sorted(a.apply(b.apply(s))))?.let { "$a\n$b\n$it" }
    }
}
