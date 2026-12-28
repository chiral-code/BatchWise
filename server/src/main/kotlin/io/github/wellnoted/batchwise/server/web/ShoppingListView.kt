package io.github.wellnoted.batchwise.server.web

import io.github.wellnoted.batchwise.core.inventory.Purchase
import io.github.wellnoted.batchwise.core.scaling.AmountFormat
import io.github.wellnoted.batchwise.core.shopping.ListItem
import io.github.wellnoted.batchwise.core.shopping.ShoppingListBuilder
import io.github.wellnoted.batchwise.core.units.UnitSystem
import io.github.wellnoted.batchwise.server.PlanShoppingList
import kotlinx.serialization.Serializable

/** A shopping list flattened for API clients and agents: store → section → readable lines. */
@Serializable
data class ShoppingListView(
    val stores: Map<String, Map<String, List<Line>>>,
    val coveredByInventory: List<String>,
    val problems: List<String>,
    /** Staples kept at home, never bought. */
    val onHand: List<String> = emptyList(),
    /** About the list as a whole, e.g. meals left out because they're already cooked. */
    val notes: List<String> = emptyList(),
    /** Canned bean lines a home-cooked batch covers, which aren't bought (only when the household prefers homemade beans). */
    val homeCooked: List<HomeCookedLine> = emptyList(),
    /** The keys of the lines someone in the household has checked off as bought. */
    val checked: List<String> = emptyList(),
    /** The ones that went into the kitchen since. */
    val putAway: List<String> = emptyList(),
) {
    @Serializable
    data class HomeCookedLine(
        val name: String,
        val text: String,
        val neededCookedGrams: Double,
        val atHomeGrams: Double,
        val toCookGrams: Double,
        val dryGramsToCook: Double? = null,
    )

    @Serializable
    data class Line(
        val key: String,
        val name: String,
        val need: String?,
        val neededGrams: Double?,
        val buy: String?,
        val sku: String?,
        val pantryCheck: Boolean,
        /** Notes on items added by hand. */
        val notes: List<String> = emptyList(),
        /** Ids of the hand-added items in this line, for removing them. */
        val extraIds: List<String> = emptyList(),
        /** What's at home that didn't cover it: "1 opened at home", "running low at home". */
        val atHome: List<String> = emptyList(),
        /** The food it is, for routing it to another store or home. Null when the name isn't matched to a food. */
        val foodId: String? = null,
        /** What putting this line away records: how much was bought. Send it back to /inventory/purchases. Null when it isn't something to put away. */
        val purchase: Purchase? = null,
    )

    companion object {
        /** With [purchase], each line to buy also says what to record when it's put away. */
        fun of(result: PlanShoppingList, purchase: ((ListItem) -> Purchase)? = null) = ShoppingListView(
            stores = result.list.grouped().mapValues { (_, sections) ->
                sections.mapValues { (_, items) ->
                    items.map { i ->
                        Line(
                            key = i.key, name = i.name, foodId = i.foodId,
                            need = i.needed?.let(AmountFormat::format),
                            neededGrams = i.neededGrams,
                            buy = i.product?.let { p -> "${i.packages ?: 1} × ${p.name}" },
                            sku = i.product?.sku,
                            pantryCheck = i.pantryCheck,
                            notes = i.notes,
                            extraIds = i.sources.filter { it.startsWith("extra:") }.map { it.removePrefix("extra:") },
                            atHome = i.atHome,
                            purchase = purchase?.takeIf { !i.pantryCheck && i.storeId != ShoppingListBuilder.HOME_STORE }?.invoke(i),
                        )
                    }
                }
            },
            coveredByInventory = result.list.coveredByInventory,
            problems = result.problems.map { it.describe() },
            onHand = result.list.onHand,
            notes = result.notes,
            checked = result.checked.sorted(),
            putAway = result.putAway.sorted(),
            homeCooked = result.list.homeCooked.map {
                HomeCookedLine(it.name, it.text(UnitSystem.US), it.neededCookedGrams, it.atHomeGrams, it.toCookGrams, it.dryGrams)
            },
        )
    }
}
