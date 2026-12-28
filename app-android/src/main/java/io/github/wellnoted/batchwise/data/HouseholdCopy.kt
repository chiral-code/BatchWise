package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.Snapshot

/**
 * This phone's whole household as changes that rebuild it on a server that has nothing. Recipe photos are left out: they
 * go up with [PhotoSync.shareLocal]. Lists that belong together come before what refers to them.
 */
internal fun copyOf(s: Snapshot): List<Change> = buildList {
    val h = s.data.household
    if (h.storageAreas.isNotEmpty()) add(Change.SetStorageAreas(h.storageAreas))
    if (h.storeCategories.isNotEmpty()) add(Change.SetStoreCategories(h.storeCategories))
    h.stores.forEach { add(Change.UpsertStore(it)) }
    add(Change.SetDefaultStore(h.routing.defaultStoreId))
    h.people.forEach { add(Change.UpsertPerson(it)) }
    h.schedules.forEach { (person, schedule) -> add(Change.SetSchedule(person, schedule)) }
    if (h.dislikes.isNotEmpty()) add(Change.SetDislikes(h.dislikes))
    h.timeZone?.let { add(Change.SetTimeZone(it)) }
    if (h.autoApprove) add(Change.SetAutoApprove(true))
    if (h.homemadeBeans) add(Change.SetHomemadeBeans(true))
    h.appliances.forEach { add(Change.SetAppliance(it.type, it.count)) }
    if (h.instantPotBeans) add(Change.SetInstantPotBeans(true))
    s.library.foods.forEach { add(Change.UpsertFood(it)) }
    s.library.recipes.forEach { add(Change.UpsertRecipe(it)) }
    s.data.ingredientMatches.forEach { (name, food) -> add(Change.SetMatchMemory(name, food)) }
    h.products.forEach { add(Change.UpsertProduct(it)) }
    h.routing.byFood.forEach { (food, store) -> add(Change.RouteFood(food, store)) }
    s.data.inventory.forEach { add(Change.UpsertInventoryItem(it)) }
    s.data.inventoryImages.forEach { (key, sha) -> add(of(key) { item, food -> Change.SetInventoryImage(item, food, sha) }) }
    s.data.itemCategories.forEach { (key, category) -> add(of(key) { item, food -> Change.SetItemCategory(item, food, category) }) }
    s.data.extras.forEach { add(Change.UpsertExtraItem(it)) }
    addAll(Change.SetListCheck.between(emptyMap(), s.data.listChecks))
    s.data.plan.forEach { add(Change.UpsertPlanEntry(it)) }
    s.data.eaten.forEach { add(Change.SetEaten(it.entryId, it.personId, it.date)) }
    s.data.drinks.forEach { add(Change.UpsertPlannedDrink(it)) }
    s.data.drinkCounts.forEach { add(Change.SetDrinkCount(it.drinkId, it.personId, it.count)) }
    s.data.water.forEach { add(Change.SetWater(it.personId, it.date, it.addsMl)) }
}

/** Splits an `item:<id>` or `food:<id>` key into the item id or the food id. */
private fun of(key: String, make: (item: String?, food: String?) -> Change): Change =
    if (key.startsWith("item:")) make(key.removePrefix("item:"), null) else make(null, key.removePrefix("food:"))
