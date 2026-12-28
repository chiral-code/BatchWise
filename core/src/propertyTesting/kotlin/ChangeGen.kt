package io.github.wellnoted.batchwise.core.property

import io.github.wellnoted.batchwise.core.cooking.ApplianceType
import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.food.FoodTrait
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.PlannedDrink
import io.github.wellnoted.batchwise.core.household.Schedule
import io.github.wellnoted.batchwise.core.household.StockLevel
import io.github.wellnoted.batchwise.core.household.StorageArea
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.household.StoreCategoryDef
import io.github.wellnoted.batchwise.core.inventory.Process
import io.github.wellnoted.batchwise.core.inventory.ProcessLogKind
import io.github.wellnoted.batchwise.core.inventory.ProcessStage
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.DrinkPairing
import io.github.wellnoted.batchwise.core.recipe.PrepStyle
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.recipe.SubstitutionFeedback
import io.github.wellnoted.batchwise.core.recipe.SubstitutionRating
import io.github.wellnoted.batchwise.core.shopping.ExtraItem
import io.github.wellnoted.batchwise.core.shopping.Product
import io.github.wellnoted.batchwise.core.shopping.Store
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity

/** Changes of every kind over a handful of ids, so that they often meet on the same record. */
object ChangeGen {
    private fun Tape.id(prefix: String) = prefix + of("1", "2", "3")
    private fun Tape.date() = of("2026-12-01", "2026-12-02", "2026-12-03")
    private fun Tape.person() = id("p")
    private fun Tape.food() = id("f")
    private fun Tape.recipe() = id("r")
    private fun Tape.item() = id("i")
    private fun Tape.word() = of("Rice", "Beans", "Kale")
    private fun Tape.amount() = of(1.0, 2.0, 0.5, 3.0)
    private fun Tape.quantity() = Quantity(amount(), of(MeasureUnit.ITEM, MeasureUnit.G))
    private fun Tape.sha() = maybe { of("a", "b").repeat(64) }

    private fun Tape.pairing() = DrinkPairing(of("Tea", "Pinot Noir", "Bloody Mary"), alcoholic = flip(), recipeId = maybe { recipe() }, kcal = maybe { 100.0 })
    private fun Tape.newRecipe() = Recipe(
        recipe(), word(), amount(), list(2) { RecipeIngredient(word(), maybe { food() }, amount(), MeasureUnit.G, role = of(Role.FLAVOR, Role.PROTEIN)) },
        tags = if (flip()) setOf("meal:main") else emptySet(), pairings = list(2) { pairing() }.distinctBy { it.name },
    )
    private fun Tape.newPerson() = Person(person(), word(), kcalOverride = of(2000.0, 1500.0), child = flip(), tripId = maybe { of("t1", "t2") })
    private fun Tape.entry() = PlanEntry(
        id("m"), date(), of("lunch", "dinner"),
        when (pick(4)) { 0 -> MealSource.FromRecipe(recipe()); 1 -> MealSource.Leftover(item()); 2 -> MealSource.External(word()); else -> MealSource.Skip },
        list(2) { person() }.distinct().map { Attendee(it, amount()) }, cookedOn = maybe { date() }, tripId = maybe { "t1" },
    )
    private fun Tape.process() = Process("kombucha", date(), listOf(ProcessStage("First", 3, 5), ProcessStage("Second", 2, location = StorageLocation.FRIDGE)), stage = pick(2))
    private fun Tape.stock(process: Process? = maybe { process() }) = InventoryItem(
        item(), word(), maybe { food() }, maybe { quantity() }, of(StorageLocation.entries), maybe { id("a") }, maybe { date() },
        level = of(StockLevel.entries), storedOn = maybe { date() }, opened = maybe { date() }, process = process,
    )

    private val INVENTORY: List<Tape.() -> Change> = listOf(
        { Change.UpsertInventoryItem(stock()) }, { Change.DeleteInventoryItem(item()) }, { Change.AdjustInventory(item(), of(-1.0, 1.0, -5.0, 0.5)) },
        { Change.SetInventoryLevel(item(), of(StockLevel.entries), date()) },
        { Change.MoveInventory(item(), of(StorageLocation.entries), date(), maybe { amount() }, maybe { item() }, area = maybe { id("a") }) },
        { Change.SetInventoryExpiry(item(), maybe { date() }, flip()) }, { Change.MarkInventoryChecked(list(2) { item() }, date()) },
        // Always a new item, as the app starts one.
        { Change.StartProcess(stock(process()).copy(id = "new")) },
        { Change.LogProcess(item(), of(ProcessLogKind.FEED, ProcessLogKind.CHECK, ProcessLogKind.NOTE), date(), notes = maybe { word() }, nextOn = maybe { date() }) },
        { Change.AdvanceProcess(item(), pick(3), date(), maybe { quantity() }) },
        { Change.FinishProcess(item(), date(), maybe { of(StorageLocation.entries) }, maybe { quantity() }, maybe { word() }, expires = maybe { date() }) },
        { Change.DiscardProcess(item(), date()) },
    )

    private val KINDS: List<Tape.() -> Change> = INVENTORY + listOf(
        { Change.UpsertRecipe(newRecipe()) }, { Change.DeleteRecipe(recipe()) }, { Change.SetRecipeImage(recipe(), sha()) },
        { if (flip()) Change.SetInventoryImage(itemId = item(), sha256 = sha()) else Change.SetInventoryImage(foodId = food(), sha256 = sha()) },
        { if (flip()) Change.SetItemCategory(itemId = item(), category = maybe { "PRODUCE" }) else Change.SetItemCategory(foodId = food(), category = maybe { "cat-x" }) },
        { Change.SetRecipePairings(recipe(), list(2) { pairing() }, add = flip()) }, { Change.SetRecipePrep(recipe(), of(PrepStyle.entries)) },
        { Change.UpsertFood(Food(food(), word(), Nutrients(kcal = 100.0), traits = if (flip()) setOf(FoodTrait.ALCOHOL) else emptySet())) }, { Change.DeleteFood(food()) },
        { Change.AddSubstitutionFeedback(SubstitutionFeedback(id("s"), of(SubstitutionRating.entries), by = "x")) },
        { Change.RemoveSubstitutionFeedback(SubstitutionFeedback(id("s"), of(SubstitutionRating.entries), by = "x")) },
        { Change.RememberMatch(word(), food(), word(), Role.CARB) }, { Change.SetMatchMemory(word(), maybe { food() }) },
        { Change.UpsertPlanEntry(entry()) }, { Change.DeletePlanEntry(id("m")) },
        { Change.UpsertPlannedDrink(PlannedDrink(id("d"), date(), "dinner", pairing(), list(2) { person() }.distinct())) }, { Change.DeletePlannedDrink(id("d")) },
        { Change.SetDrinkCount(id("d"), person(), pick(3).toDouble()) },
        { Change.AddWater(person(), date(), amount() * 100) }, { Change.RemoveWater(person(), date(), amount() * 100) }, { Change.SetWater(person(), date(), list(2) { amount() * 100 }) },
        { Change.SetEaten(id("m"), person(), date(), flip()) },
        { Change.SetAttendeeAmounts(id("m"), person(), if (flip()) mapOf("0" to quantity()) else emptyMap()) },
        { Change.SetCooked(list(2) { id("m") }, maybe { date() }) },
        { Change.UpsertPerson(newPerson()) }, { Change.DeletePerson(person()) },
        { Change.SetSchedule(person(), maybe { Schedule(byDate = if (flip()) mapOf(date() to "x") else emptyMap()) }) },
        { Change.SetDislikes(list(2) { word() }) }, { Change.SetTimeZone(maybe { of("America/Phoenix", "Europe/Paris") }) },
        { Change.UpsertStorageArea(StorageArea(id("a"), word(), of(StorageLocation.entries))) }, { Change.DeleteStorageArea(id("a")) },
        { Change.UpsertStoreCategory(StoreCategoryDef(of("cat-x", "PRODUCE"), word(), "🍜", flip())) }, { Change.DeleteStoreCategory(of("cat-x", "PRODUCE")) },
        { Change.SetAutoApprove(flip()) }, { Change.SetHomemadeBeans(flip()) }, { Change.SetAppliance(of(ApplianceType.entries), pick(3)) }, { Change.SetInstantPotBeans(flip()) },
        { Change.UpsertProduct(Product(food(), of("walmart", "kroger"), word(), quantity(), priceCents = maybe { 100L })) }, { Change.DeleteProduct(food(), of("walmart", "kroger")) },
        { Change.RouteFood(food(), maybe { of("walmart", "kroger", "home") }) },
        { Change.UpsertExtraItem(ExtraItem(id("x"), word(), quantity = maybe { quantity() }, keep = flip())) }, { Change.DeleteExtraItem(id("x")) },
        { Change.UpsertStore(Store(of("walmart", "kroger"), word())) }, { Change.DeleteStore(of("walmart", "kroger")) }, { Change.SetDefaultStore(of("walmart", "kroger")) },
        { Change.SetListCheck(of("week", "trip"), listOf(word(), word()), flip()) },
    )

    fun change(t: Tape): Change = t.of(KINDS)(t)

    fun inventoryChange(t: Tape): Change = t.of(INVENTORY)(t)

    /** A household some changes have already been made to. */
    fun state(t: Tape, change: (Tape) -> Change = ::change): Snapshot = t.list(12) { change(t) }.fold(Snapshot()) { s, c -> c.apply(s) }

    /** [s] with the lists whose order means nothing (marks and counts, each with its own key) in one order. */
    fun settled(s: Snapshot): Snapshot = s.copy(data = s.data.copy(
        eaten = s.data.eaten.sortedBy { it.key }, drinkCounts = s.data.drinkCounts.sortedBy { it.key }, water = s.data.water.sortedBy { it.key },
    ))
}
