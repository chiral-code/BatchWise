package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.StockLevel
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shopping list counts what's in the kitchen, and bought things go back in. Recipes invented for the test. */
class ShoppingInventoryTest {
    private val monday = "2026-10-26"
    private val sunday = "2026-11-01"

    private fun setUp(): Pair<Store, AppCatalog> {
        val store = memoryStore()
        val catalog = AppCatalog(store, testFoods())
        store.commit("People", listOf(Change.UpsertPerson(Person("a", "A", kcalOverride = 2200.0))))
        store.commit(
            "Recipe",
            listOf(Change.UpsertRecipe(Recipe("bowl", "Quillon bowl", 2.0, listOf(
                RecipeIngredient("Chicken breast", "usda:1", 400.0, MeasureUnit.G, role = Role.PROTEIN),
                RecipeIngredient("White rice, cooked", "usda:2", 400.0, MeasureUnit.G, role = Role.CARB),
            )))),
        )
        Planning.saveAll(store, listOf(Planning.entry(monday, "dinner", "bowl", listOf(Attendee("a")))), "Bowl")
        return store to catalog
    }

    private fun line(store: Store, catalog: AppCatalog, foodId: String) =
        RangeList.build(store, catalog, monday, sunday).list.items.firstOrNull { it.foodId == foodId }

    @Test
    fun whatsInTheKitchenComesOffTheListAndRegularsGoOn() {
        val (store, catalog) = setUp()
        assertNotNull(line(store, catalog, "usda:1"), "nothing at home yet")

        store.commit(
            "Kitchen",
            listOf(
                Change.UpsertInventoryItem(InventoryItem("chicken", "Chicken breast", foodId = "usda:1", quantity = Quantity(2000.0, MeasureUnit.G), location = StorageLocation.FRIDGE, added = monday)),
                Change.UpsertInventoryItem(InventoryItem("lime", "Limes", level = StockLevel.OUT, quantity = Quantity(0.0, MeasureUnit.ITEM), restock = true, added = monday)),
            ),
        )
        val list = RangeList.build(store, catalog, monday, sunday)
        assertNull(list.list.items.firstOrNull { it.foodId == "usda:1" }, "2 kg of chicken covers it")
        assertNotNull(list.list.items.firstOrNull { it.foodId == "usda:2" }, "the rice still needs buying")
        assertTrue(list.list.items.any { it.name == "Limes" }, "a regular that's out goes on the list")
    }

    @Test
    fun cookedMealsDontAddToTheList() {
        val (store, catalog) = setUp()
        Cook.commit(store, Cook.plan(store, catalog, store.planEntries(monday, monday).map { it.id }, monday), "Cooked")
        assertNull(line(store, catalog, "usda:2"))
    }

    @Test
    fun countsRoundUpForBuying() {
        assertEquals(2.0, RangeList.buyable(Quantity(1.9, MeasureUnit.ITEM)).amount)
        assertEquals(1.0, RangeList.buyable(Quantity(0.3, MeasureUnit.CLOVE)).amount)
        assertEquals(2.0, RangeList.buyable(Quantity(2.0, MeasureUnit.CAN)).amount)
        assertEquals(1.9, RangeList.buyable(Quantity(1.9, MeasureUnit.KG)).amount, "weights stay as they are")
    }

    @Test
    fun puttingAwayTheBoughtRiceTakesItOffTheList() {
        val (store, catalog) = setUp()
        val rice = line(store, catalog, "usda:2")!!
        store.commit("Put away", Kitchen.putAwayChanges(store, catalog, listOf(rice), monday))
        val item = store.inventory().single()
        assertEquals("usda:2", item.foodId)
        assertNull(line(store, catalog, "usda:2"), "what was bought covers the need")
    }

    @Test
    fun theListLeavesOutPastDaysAndBuysASundayBatchWhole() {
        val (store, catalog) = setUp()
        val people = listOf(Attendee("a"))
        Planning.saveAll(store, listOf(sunday, "2026-11-02", "2026-11-03").map { Planning.entry(it, "lunch", "bowl", people) }, "Bowl")
        fun grams(from: String, to: String, today: String, everything: Boolean = false) =
            RangeList.build(store, catalog, from, to, everything = everything, today = today).list.items.firstOrNull { it.foodId == "usda:1" }?.neededGrams ?: 0.0

        val batch = grams(sunday, sunday, today = sunday)
        val dinner = grams(monday, monday, today = monday)
        assertTrue(dinner > 0)
        assertEquals(3 * grams("2026-11-02", "2026-11-02", today = "2026-12-01"), batch, 1.0, "all three days of the batch")

        val list = RangeList.build(store, catalog, monday, sunday, today = "2026-10-30")
        assertEquals(1, list.leftOut)
        assertEquals(2, list.after)
        assertEquals(batch, grams(monday, sunday, today = "2026-10-30"), 1.0, "Monday's dinner is past")
        assertEquals(batch + dinner, grams(monday, sunday, today = "2026-10-30", everything = true), 1.0)
        assertEquals(0.0, grams("2026-11-02", "2026-11-08", today = "2026-10-30"), "next week's list doesn't buy it again")
    }

    @Test
    fun aRecipeWithNothingLeftToBuyIsntOnTheOverview() {
        val (store, catalog) = setUp()
        assertTrue(RangeList.build(store, catalog, monday, sunday, today = sunday).recipes.isEmpty())
        assertEquals(listOf("bowl"), RangeList.build(store, catalog, monday, sunday, today = sunday, everything = true).recipes.map { it.id })
    }

    @Test
    fun staplesUsedFromHomeKeepTheListsName() {
        val (store, catalog) = setUp()
        store.commit("Rice at home", listOf(Change.RouteFood("usda:2", Stores.HOME)))
        val list = RangeList.build(store, catalog, monday, sunday)
        assertEquals(list.list.onHand, list.fromHome.map { it.name })
        assertEquals(listOf("White rice, cooked"), list.fromHome.map { it.name })
        assertEquals("Chicken breast", list.list.items.single { it.foodId == "usda:1" }.name)
    }

    @Test
    fun meatBoughtForABatchCoversAllItsDays() {
        val (store, catalog) = setUp()
        val days = listOf("2026-10-26", "2026-10-27", "2026-10-28", "2026-10-29")
        store.commit("Batch", days.map { Change.UpsertPlanEntry(Planning.entry(it, "dinner", "bowl", listOf(Attendee("a"))).copy(cookOn = monday)) })
        // Bought on Sunday it keeps until Tuesday, and it's all cooked on Monday.
        store.commit("Bought", listOf(Change.UpsertInventoryItem(InventoryItem("chicken", "Chicken breast", foodId = "usda:1", quantity = Quantity(5000.0, MeasureUnit.G), location = StorageLocation.FRIDGE, added = "2026-10-25"))))
        fun chicken(today: String) = RangeList.build(store, catalog, monday, sunday, today = today).list.items.firstOrNull { it.foodId == "usda:1" }
        assertNull(chicken("2026-10-25"))
        // Still not cooked on Wednesday, it has gone off, and the days left need more.
        assertNotNull(chicken("2026-10-28"))
    }
}
