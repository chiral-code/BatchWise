package io.github.wellnoted.batchwise.screens

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import io.github.wellnoted.batchwise.core.recipe.MealCategory
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.ui.HomeModel
import io.github.wellnoted.batchwise.ui.RecipeSection
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What tapping things does, through the real screens. */
class UseTest : ScreenTest() {
    @Test
    fun viewAllOpensItsOwnRow() {
        household()
        start()
        tab("Recipes")
        val home = HomeModel.load(c.store)
        val prep = home.dishes(RecipeSection.MEAL_PREP, MealCategory.MAIN)
        assertTrue(prep.size < home.summaries.size, "the row is only some of the recipes")
        scroll()
        tapIcon("View all, Meal prep friendly")
        val words = words()
        assertTrue("Meal prep friendly" in words, "$words")
        assertTrue(words.any { it.startsWith("${prep.size} dishes") }, "$words")
        val shown = words.filter { w -> home.summaries.any { it.title == w } }
        assertTrue(shown.isNotEmpty())
        assertEquals(prep.map { it.title }.take(shown.size), shown, "the row's recipes, in the row's order")
    }

    @Test
    fun undoOnWeekNamesThePlanChangeAndLeavesTheKitchen() {
        household()
        val entry = c.store.planEntries(today.toString(), today.toString()).first()
        c.store.commit("Remove Chili from $today dinner", listOf(Change.DeletePlanEntry(entry.id)))
        c.store.commit("Throw out the peas", listOf(Change.DeleteInventoryItem("peas")))
        start()
        tab("Week")
        tapIcon("Undo the last change")
        assertTrue(words().any { "Remove Chili from" in it && today.toString() !in it }, "${words()}")
        assertTrue(c.store.planEntries(today.toString(), today.toString()).none { it.id == entry.id }, "nothing is undone before it's confirmed")
        rule.onAllNodes(hasText("Undo")).onFirst().performClick()
        settle()
        assertNotNull(c.store.planEntries(today.toString(), today.toString()).firstOrNull { it.id == entry.id })
        assertTrue(c.store.inventory().none { it.id == "peas" }, "the kitchen's change stays")
    }

    @Test
    fun undoOnWeekIsOffWithNoPlan() {
        household(plan = false)
        start()
        tab("Week")
        rule.onAllNodes(hasContentDescription("Undo the last change", substring = true)).onFirst().assertIsNotEnabled()
    }
}
