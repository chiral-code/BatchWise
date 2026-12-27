package io.github.wellnoted.batchwise.core.backup

import io.github.wellnoted.batchwise.core.cooking.ApplianceType
import io.github.wellnoted.batchwise.core.cooking.Appliances
import io.github.wellnoted.batchwise.core.food.FoodTrait
import io.github.wellnoted.batchwise.core.household.Trips
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import kotlinx.serialization.Serializable

/**
 * Restoring a backup is one more edit: the [Change]s that turn the household
 * as it is into the household in the backup. So it lands in the history, can
 * be undone, and reaches every phone through ordinary sync.
 */
object Restore {
    /**
     * The changes from [now] to [backup]. A photo the backup names but that
     * [hasPhoto] doesn't have is left as it is now, since nothing could show it.
     *
     * Left alone: what was sent to store carts, and the parts of the library
     * and household that no change edits (day templates and the like). Ratings
     * of substitutions are only added, because phones don't keep them and so
     * a phone's backup has none.
     */
    fun changes(now: Snapshot, backup: Snapshot, hasPhoto: (String) -> Boolean = { true }): List<Change> = buildList {
        val h0 = now.data.household
        val h1 = backup.data.household

        if (h0.storageAreas != h1.storageAreas) add(Change.SetStorageAreas(h1.storageAreas))
        if (h0.storeCategories != h1.storeCategories) add(Change.SetStoreCategories(h1.storeCategories))
        records(h0.stores, h1.stores, { it.id }, { Change.DeleteStore(it.id) }) { x, i -> listOf(Change.UpsertStore(x, i)) }
        if (h0.routing.defaultStoreId != h1.routing.defaultStoreId) add(Change.SetDefaultStore(h1.routing.defaultStoreId))

        // Saving a meal stamps it with the trip its people are on, and saving a drink drops people who avoid alcohol. The
        // backup's meals and drinks are to come back as they were, so while they're written nobody is on a trip or avoiding alcohol.
        // People the backup doesn't have go last: what they drank can only be taken off, or put back on undo, while they're here.
        val leaving = h0.people.filter { h1.person(it.id) == null }
        val plain = writesDependOnPeople(now, backup)
        val people = if (plain) h1.people.map(::withoutLimits) else h1.people
        records(h0.people, people + if (plain) leaving.map(::withoutLimits) else leaving, { it.id }, { Change.DeletePerson(it.id) }) { x, i -> listOf(Change.UpsertPerson(x, i)) }

        entries(h0.schedules, h1.schedules) { person, schedule -> Change.SetSchedule(person, schedule) }
        if (h0.dislikes != h1.dislikes) add(Change.SetDislikes(h1.dislikes))
        if (h0.timeZone != h1.timeZone) add(Change.SetTimeZone(h1.timeZone))
        if (h0.autoApprove != h1.autoApprove) add(Change.SetAutoApprove(h1.autoApprove))
        if (h0.homemadeBeans != h1.homemadeBeans) add(Change.SetHomemadeBeans(h1.homemadeBeans))
        for (type in ApplianceType.entries) {
            val count = Appliances.count(h1.appliances, type)
            if (Appliances.count(h0.appliances, type) != count) add(Change.SetAppliance(type, count))
        }
        if (h0.instantPotBeans != h1.instantPotBeans) add(Change.SetInstantPotBeans(h1.instantPotBeans))

        records(now.library.foods, backup.library.foods, { it.id }, { Change.DeleteFood(it.id) }) { x, i -> listOf(Change.UpsertFood(x, i)) }
        records(now.library.recipes, backup.library.recipes, { it.id }, { Change.DeleteRecipe(it.id) }) { x, i -> listOf(Change.UpsertRecipe(x, i)) }
        val rated = now.library.substitutionFeedback.toMutableList()
        backup.library.substitutionFeedback.forEach { if (!rated.remove(it)) add(Change.AddSubstitutionFeedback(it)) }
        entries(now.data.recipeImages, backup.data.recipeImages.filter { (id, sha) -> hasPhoto(sha) || now.data.recipeImages[id] == sha }, backup.data.recipeImages.keys) { id, sha -> Change.SetRecipeImage(id, sha) }
        entries(now.data.ingredientMatches, backup.data.ingredientMatches) { name, food -> Change.SetMatchMemory(name, food) }

        records(h0.products, h1.products, { it.storeId + ":" + it.foodId }, { Change.DeleteProduct(it.foodId, it.storeId) }) { x, i -> listOf(Change.UpsertProduct(x, i)) }
        entries(h0.routing.byFood, h1.routing.byFood) { food, store -> Change.RouteFood(food, store) }

        val items = now.data.inventory.associateBy { it.id }
        records(now.data.inventory, backup.data.inventory, { it.id }, { Change.DeleteInventoryItem(it.id) }) { x, i ->
            // Saving an item without an area keeps the one it has, for older phones. So to clear it, now or on undo, the item is taken out and put back.
            val was = items[x.id]
            if (was != null && (x.areaId == null) != (was.areaId == null) && was.location == x.location) listOf(Change.DeleteInventoryItem(x.id), Change.UpsertInventoryItem(x, i))
            else listOf(Change.UpsertInventoryItem(x, i))
        }
        entries(now.data.inventoryImages, backup.data.inventoryImages.filter { (key, sha) -> hasPhoto(sha) || now.data.inventoryImages[key] == sha }, backup.data.inventoryImages.keys) { key, sha ->
            itemOrFood(key) { item, food -> Change.SetInventoryImage(item, food, sha) }
        }
        entries(now.data.itemCategories, backup.data.itemCategories) { key, category -> itemOrFood(key) { item, food -> Change.SetItemCategory(item, food, category) } }
        records(now.data.extras, backup.data.extras, { it.id }, { Change.DeleteExtraItem(it.id) }) { x, i -> listOf(Change.UpsertExtraItem(x, i)) }
        addAll(Change.SetListCheck.between(now.data.listChecks, backup.data.listChecks))

        records(now.data.plan, backup.data.plan, { it.id }, { Change.DeletePlanEntry(it.id) }) { x, i -> listOf(Change.UpsertPlanEntry(x, i)) }
        val eaten = backup.data.eaten.associateBy { it.key }
        now.data.eaten.forEach { if (it.key !in eaten) add(Change.SetEaten(it.entryId, it.personId, it.date, false)) }
        val ate = now.data.eaten.associateBy { it.key }
        eaten.values.forEach { if (ate[it.key] != it) add(Change.SetEaten(it.entryId, it.personId, it.date)) }
        records(now.data.drinks, backup.data.drinks, { it.id }, { Change.DeletePlannedDrink(it.id) }) { x, i -> listOf(Change.UpsertPlannedDrink(x, i)) }
        val drinks = backup.data.drinks.mapTo(hashSetOf()) { it.id }
        // A count left behind by a drink or a person that's gone can't be set, and shows nowhere.
        val counts = backup.data.drinkCounts.filter { it.drinkId in drinks && h1.person(it.personId) != null }.associateBy { it.key }
        now.data.drinkCounts.forEach { if (it.key !in counts && it.drinkId in drinks) add(Change.SetDrinkCount(it.drinkId, it.personId, 0.0)) }
        val drank = now.data.drinkCounts.associateBy { it.key }
        counts.values.forEach { if (drank[it.key] != it) add(Change.SetDrinkCount(it.drinkId, it.personId, it.count)) }
        val water = backup.data.water.associateBy { it.key }
        now.data.water.forEach { if (it.key !in water) add(Change.SetWater(it.personId, it.date, emptyList())) }
        val had = now.data.water.associateBy { it.key }
        water.values.forEach { if (had[it.key] != it) add(Change.SetWater(it.personId, it.date, it.addsMl)) }

        if (plain) h1.people.forEachIndexed { i, p -> if (people[i] != p) add(Change.UpsertPerson(p)) }
        leaving.forEach { add(Change.DeletePerson(it.id)) }
    }

    private fun withoutLimits(p: Person): Person = p.copy(
        tripId = null, child = false, restrictions = p.restrictions.filterNot { FoodTrait.ALCOHOL in it.rule.forbidden },
    )

    /** Whether writing (or, on undo, writing back) any meal or drink that differs would come out changed because of who is on a trip or avoids alcohol. */
    private fun writesDependOnPeople(now: Snapshot, backup: Snapshot): Boolean {
        val h1 = backup.data.household
        val households = listOf(now.data.household, h1, h1.copy(people = h1.people + now.data.household.people.filter { h1.person(it.id) == null }))
        val meals0 = now.data.plan.associateBy { it.id }
        val meals1 = backup.data.plan.associateBy { it.id }
        val meals = (meals0.keys + meals1.keys).filter { meals0[it] != meals1[it] }.flatMap { listOfNotNull(meals0[it], meals1[it]) }
        if (meals.any { m -> households.any { h -> Trips.stamp(h, m) != m } }) return true
        // Counts of a drink are only taken from people who may have it, so any drink at all is enough here.
        val drinksDiffer = now.data.drinks.toSet() != backup.data.drinks.toSet() || now.data.drinkCounts.toSet() != backup.data.drinkCounts.toSet()
        return drinksDiffer && households.any { h -> h.people.any { it.avoidsAlcohol } }
    }

    /** What to delete, then what to add or change, each new record at its place in [after]. */
    private fun <T> MutableList<Change>.records(before: List<T>, after: List<T>, key: (T) -> String, delete: (T) -> Change, put: (T, Int) -> List<Change>) {
        val old = before.associateBy(key)
        val new = after.mapTo(hashSetOf(), key)
        old.forEach { (k, x) -> if (k !in new) add(delete(x)) }
        after.forEachIndexed { i, x -> if (old[key(x)] != x) addAll(put(x, i)) }
    }

    /** The same for a map. Keys in [keep] aren't cleared even when [after] lacks them. */
    private fun <V> MutableList<Change>.entries(before: Map<String, V>, after: Map<String, V>, keep: Set<String> = after.keys, set: (String, V?) -> Change) {
        before.keys.forEach { if (it !in keep) add(set(it, null)) }
        after.forEach { (k, v) -> if (before[k] != v) add(set(k, v)) }
    }

    private fun checks(d: HouseholdData): List<String> = d.listChecks.flatMap { (list, items) -> items.map { "$list:$it" } }

    /** Splits an `item:<id>` or `food:<id>` key into the item id or the food id. */
    private fun itemOrFood(key: String, make: (item: String?, food: String?) -> Change): Change =
        if (key.startsWith("item:")) make(key.removePrefix("item:"), null) else make(null, key.removePrefix("food:"))

    /** What restoring [backup] over [now] would do, in counts a person can check before saying yes. */
    fun preview(now: Snapshot, backup: Snapshot, hasPhoto: (String) -> Boolean = { true }): RestorePreview {
        fun <T> row(name: String, before: List<T>, after: List<T>, key: (T) -> String): RestoreRow {
            val old = before.associateBy(key)
            val new = after.associateBy(key)
            return RestoreRow(
                name, inBackup = new.size, added = new.keys.count { it !in old },
                changed = new.count { (k, v) -> k in old && old[k] != v }, removed = old.keys.count { it !in new },
            )
        }
        val a = now.data
        val b = backup.data
        val rows = listOf(
            row("Recipes", now.library.recipes, backup.library.recipes) { it.id },
            row("Foods", now.library.foods, backup.library.foods) { it.id },
            row("People", a.household.people, b.household.people) { it.id },
            row("Planned meals", a.plan, b.plan) { it.id },
            row("Kitchen items", a.inventory, b.inventory) { it.id },
            row("Extra shopping items", a.extras, b.extras) { it.id },
            row("Items checked off", checks(a), checks(b)) { it },
            row("Linked products", a.household.products, b.household.products) { it.storeId + ":" + it.foodId },
            row("Meals marked eaten", a.eaten, b.eaten) { it.key },
            row("Drinks", a.drinks, b.drinks) { it.id },
            row("Days of water", a.water, b.water) { it.key },
        ).filter { it.inBackup > 0 || it.removed > 0 }
        val changes = changes(now, backup, hasPhoto)
        val photos = changes.count { it is Change.SetRecipeImage || it is Change.SetInventoryImage }
        val settings = changes.count {
            it is Change.SetStorageAreas || it is Change.SetStoreCategories || it is Change.UpsertStore || it is Change.DeleteStore ||
                it is Change.SetDefaultStore || it is Change.RouteFood || it is Change.SetSchedule || it is Change.SetDislikes ||
                it is Change.SetTimeZone || it is Change.SetAutoApprove || it is Change.SetHomemadeBeans || it is Change.SetAppliance ||
                it is Change.SetInstantPotBeans || it is Change.SetMatchMemory || it is Change.SetItemCategory || it is Change.AddSubstitutionFeedback
        }
        return RestorePreview(rows, settings, photos, missingPhotos = Backups.photosOf(backup).count { !hasPhoto(it) }, nothing = changes.isEmpty())
    }
}

/** One kind of record in a [RestorePreview]: how many the backup has, and what happens to the ones here now. */
@Serializable
data class RestoreRow(val name: String, val inBackup: Int, val added: Int, val changed: Int, val removed: Int) {
    val same: Boolean get() = added == 0 && changed == 0 && removed == 0

    /** "12 come back, 3 change, 1 is removed", or "no change". */
    fun describe(): String = if (same) "no change" else listOfNotNull(
        added.takeIf { it > 0 }?.let { if (it == 1) "1 comes back" else "$it come back" },
        changed.takeIf { it > 0 }?.let { if (it == 1) "1 changes" else "$it change" },
        removed.takeIf { it > 0 }?.let { if (it == 1) "1 is removed" else "$it are removed" },
    ).joinToString(", ")
}

@Serializable
data class RestorePreview(
    val rows: List<RestoreRow>,
    /** How many settings change, with stores and ingredient matches among them. */
    val settings: Int = 0,
    /** How many recipes and kitchen items get another photo, or lose theirs. */
    val photos: Int = 0,
    /** Photos the backup names that are neither in it nor here already. */
    val missingPhotos: Int = 0,
    /** Everything is already as it is in the backup. */
    val nothing: Boolean = false,
)
