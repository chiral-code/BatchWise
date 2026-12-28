package io.github.wellnoted.batchwise.screens

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role as SaidAs
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.recipe.MealCategory
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.recipe.Step
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.data.FirstRun
import io.github.wellnoted.batchwise.data.FirstRunStatus
import io.github.wellnoted.batchwise.data.PrepProgress
import io.github.wellnoted.batchwise.data.ThawWorker
import io.github.wellnoted.batchwise.ui.CookTarget
import io.github.wellnoted.batchwise.ui.Dates
import io.github.wellnoted.batchwise.ui.DetailArgs
import io.github.wellnoted.batchwise.ui.FocusBus
import io.github.wellnoted.batchwise.ui.HomeModel
import io.github.wellnoted.batchwise.ui.RecipeSection
import io.github.wellnoted.batchwise.ui.gridRowText
import io.github.wellnoted.batchwise.ui.loadDetail
import org.junit.Test
import org.robolectric.Shadows
import java.time.LocalDate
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
        val on = today.plusDays(days.firstOrNull() ?: 0).toString()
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
    fun remindersThatAreOffSaySo() {
        // Nobody but one person: no notices, which is when it matters most to say so.
        FirstRun.record(c.store, FirstRunStatus.FINISHED)
        c.store.commit("Set up", listOf(Change.UpsertPerson(Person("p1", "Sam", kcalOverride = 2300.0))))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nm = context.getSystemService(NotificationManager::class.java)
        Shadows.shadowOf(nm).setNotificationsEnabled(false)
        start()
        tab("Day")
        tapIcon("Notifications")
        assertTrue(words().any { "Reminders are off" in it } && "All caught up" in words(), "${words()}")
        look("reminders-off")
        Shadows.shadowOf(nm).setNotificationsEnabled(true)
        nm.createNotificationChannel(NotificationChannel("thawing", "Thawing", NotificationManager.IMPORTANCE_NONE))
        assertTrue(!ThawWorker.canRemind(context), "one kind turned off counts")
        nm.deleteNotificationChannel("thawing")
        assertTrue(ThawWorker.canRemind(context))
    }

    @Test
    fun whoAndWhenAreReadOut() {
        household(plan = false)
        chili(0, 1)
        start()
        tab("Day")
        val chips = rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, SaidAs.RadioButton)).fetchSemanticsNodes()
        assertEquals(listOf(true, false), chips.map { it.config[SemanticsProperties.Selected] })
        assertEquals(1, rule.onAllNodes(hasContentDescription("For Sam and Alex", substring = true)).fetchSemanticsNodes().size)
        look("person-chips")
        tab("Week")
        val day = today.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault())
        val row = rule.onAllNodes(hasContentDescription("Cooked and eaten $day", substring = true)).fetchSemanticsNodes().first()
        assertTrue(row.config[SemanticsProperties.Text].any { it.text == "Quillon chili" }, "with the dish it's about")
        look("cook-grid")
        assertEquals("Cooked and eaten Monday, eaten Tuesday, Wednesday and Friday", gridRowText(listOf(LocalDate.of(2026, 10, 26)), listOf(27, 28, 30).map { LocalDate.of(2026, 10, it) }))
    }

    /** A second batch beside [chili], so a prep session has two. */
    private fun soup(id: String = "test-soup", title: String = "Quillon soup", step: String = "Simmer the soup", of: String? = null, vararg days: Long) {
        val soup = Recipe(id, title, 4.0, listOf(RecipeIngredient("Black beans", "test-beans", 400.0, unit = MeasureUnit.G, role = Role.PROTEIN)), steps = listOf(Step(step)), parentId = of)
        c.store.commit(title, listOf(Change.UpsertRecipe(soup)) + days.map { d ->
            Change.UpsertPlanEntry(PlanEntry.ofRecipe(today.plusDays(d).toString(), "lunch", id, listOf(Attendee("p1"), Attendee("p2"))))
        })
    }

    private fun cookedOn(recipe: String) = c.store.planEntries(today.toString(), today.plusDays(30).toString())
        .filter { (it.source as? MealSource.FromRecipe)?.recipeId == recipe }.map { it.cookedOn }

    @Test
    fun finishingAPrepSessionAsksAboutEveryRecipe() {
        household(plan = false)
        // One portion each, so each one's question is whether to eat it now. (The tests can't work the Portion dialog: its text fields never settle there.)
        chili(); soup(days = longArrayOf())
        val on = today.toString()
        c.store.commit("Tonight", listOf("test-chili" to "dinner", "test-soup" to "lunch").map { (r, o) -> Change.UpsertPlanEntry(PlanEntry.ofRecipe(on, o, r, listOf(Attendee("p1")))) })
        start()
        // Back into Cooking Mode from its notification, with nothing of the session open.
        FocusBus.openCook.value = CookTarget(listOf("test-chili", "test-soup"), on, today.plusDays(6).toString())
        settle()
        val steps = rule.onAllNodes(hasContentDescription("Step 1 of", substring = true)).fetchSemanticsNodes()
        assertEquals("Current step", steps.first().config[SemanticsProperties.StateDescription])
        while (words().none { it == "Finish" }) tap("Next")
        tap("Finish")
        rule.mainClock.advanceTimeBy(3_000) // the cheer
        settle()
        assertTrue(words().any { "Quillon chili" in it && "Recipe 1 of 2" in it }, "${words()}")
        look("finish-first")
        tap("Eat now")
        assertTrue(words().any { "Quillon soup" in it && "Recipe 2 of 2" in it }, "${words()}")
        tap("Save for later")
        assertTrue(words().none { it == "Eat it now?" }, "${words()}")
        assertEquals(listOf<String?>(on), (cookedOn("test-chili") + cookedOn("test-soup")).distinct())
    }

    @Test
    fun aVersionThatJoinedAPrepSessionIsCooked() {
        household(plan = false)
        chili(0, 1); soup(days = longArrayOf()); soup("test-soup-pea", "Pea soup", "Simmer the peas", "test-soup", 0, 1)
        val monday = Dates.monday(today)
        val (from, to) = monday.toString() to monday.plusDays(6).toString()
        PrepProgress.save(c.store, from, PrepProgress(listOf("test-soup", "test-chili", "test-soup-pea"), listOf("t/test-chili/0")))
        start()
        FocusBus.openCook.value = CookTarget(listOf("test-chili", "test-soup-pea"), from, to)
        settle()
        tapIcon("Leave cooking mode")
        scroll(); scroll()
        assertEquals(1, rule.onAllNodes(hasContentDescription("Done")).fetchSemanticsNodes().size, "the step ticked before is still ticked: ${words()}")
        repeat(3) { rule.onAllNodes(isRoot()).onFirst().performTouchInput { swipe(Offset(centerX, height * 0.3f), Offset(centerX, height * 0.8f), 600) } }
        settle()
        tap("Start cooking")
        val steps = generateSequence { words().also { if (it.none { w -> w == "Finish" }) tap("Next") else return@generateSequence null } }.toList().flatten() + words()
        assertTrue(steps.any { "Simmer the peas" in it }, "$steps")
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

    @Test
    fun holdingAKitchenItemOffersToMoveOrRemoveIt() {
        household(plan = false)
        start()
        tab("Kitchen")
        hold("Whole milk")
        val menu = words()
        assertTrue("Move to Garage freezer" in menu && "Remove from the kitchen" in menu, "$menu")
        assertTrue("Move to Fridge" !in menu, "it's in the fridge already: $menu")
        look("kitchen-held-item")
        tap("Move to Garage freezer")
        val milk = c.store.inventory().first { it.id == "milk" }
        assertEquals("garage" to StorageLocation.FREEZER, milk.areaId to milk.location)

        hold("Whole milk")
        tap("Remove from the kitchen")
        assertTrue(c.store.inventory().none { it.id == "milk" })
    }

    @Test
    fun movingAHeldItemWithSeveralAsksHowMany() {
        household(plan = false)
        io.github.wellnoted.batchwise.data.Kitchen.setListLayout(c.store, true)
        start()
        tab("Kitchen")
        hold("Eggs")
        tap("Move to Garage freezer")
        assertTrue("How many to move to Garage freezer?" in words(), "${words()}")
        tapIcon("Fewer")
        tap("Move")
        val eggs = c.store.inventory().filter { it.name == "Eggs" }
        assertEquals(setOf(null to 1.0, "garage" to 8.0), eggs.map { it.areaId to it.quantity?.amount }.toSet())
    }

    /** A long press on the first item card called [name] that can be seen. */
    private fun hold(name: String) {
        val all = rule.onAllNodes(hasText(name) and hasClickAction())
        val seen = all.fetchSemanticsNodes().indices.firstOrNull { all[it].isDisplayed() } ?: throw AssertionError("No $name to hold. The screen says: ${words()}")
        all[seen].performTouchInput { longClick() }
        settle()
    }
}
