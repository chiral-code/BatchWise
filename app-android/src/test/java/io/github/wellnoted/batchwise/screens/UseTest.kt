package io.github.wellnoted.batchwise.screens

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.recipe.MealCategory
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.recipe.Step
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.ui.DetailArgs
import io.github.wellnoted.batchwise.ui.HomeModel
import io.github.wellnoted.batchwise.ui.RecipeSection
import io.github.wellnoted.batchwise.ui.loadDetail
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

    /** Chili planned as one batch for both people on each of [days]. */
    private fun chili(vararg days: Long) {
        val chili = Recipe(
            "test-chili", "Quillon chili", 4.0, listOf(RecipeIngredient("Black beans", "test-beans", 800.0, unit = MeasureUnit.G, role = Role.PROTEIN)),
            steps = listOf(Step("Simmer the black beans")),
        )
        val on = today.plusDays(days.first()).toString()
        val beans = Food("test-beans", "Black beans", Nutrients(kcal = 130.0, proteinG = 8.0, carbsTotalG = 23.0))
        c.store.commit("Chili", listOf(Change.UpsertFood(beans), Change.UpsertRecipe(chili)) + days.map { d ->
            Change.UpsertPlanEntry(PlanEntry.ofRecipe(today.plusDays(d).toString(), "dinner", "test-chili", listOf(Attendee("p1"), Attendee("p2"))).copy(cookOn = on))
        })
    }

    private fun meals() = c.store.planEntries(today.toString(), today.plusDays(30).toString()).filter { (it.source as? MealSource.FromRecipe)?.recipeId == "test-chili" }

    @Test
    fun aBatchIsCookedForAllItsDays() {
        household(plan = false)
        chili(0, 1, 2)
        start()
        tab("Day")
        // The card itself: its middle is the portion, which opens something else.
        rule.onAllNodes(hasText("Quillon chili", substring = true) and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertTrue(words().any { "3 days" in it }, "${words()}")
        tap("Start cooking")
        assertTrue(words().any { "for everyone, 3 days" in it }, "${words()}")
        look("batch-cooking")
    }

    @Test
    fun cookingAheadFromRecipesIsForTheMealsItsPlannedFor() {
        household(plan = false)
        // Next week's whatever day it is today, or running into it.
        chili(6, 7, 8)
        val d = c.loadDetail(DetailArgs("test-chili"), today.toString(), "dinner", asked = false)!!
        assertEquals(meals().map { it.date }, d.cookingFor)
        assertEquals(listOf(3, 3), d.cooking.map { it.containers })
    }
}
