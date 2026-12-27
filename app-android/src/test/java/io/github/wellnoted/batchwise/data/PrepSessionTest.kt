package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.cooking.PrepSession
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.Household
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.recipe.Step
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The phone builds a session from its own store with core's builder. Recipes invented for the test. */
class PrepSessionTest {
    @Test
    fun aSessionKeepsItsTicksAndTheVersionThatJoinedIt() {
        val store = memoryStore()
        val (from, to) = "2026-10-26" to "2026-11-01"
        fun recipe(id: String, vararg steps: String, of: String? = null) = Recipe(id, id, 2.0, listOf(RecipeIngredient("Onion", null, 1.0, MeasureUnit.ITEM)), steps = steps.map { Step(it) }, parentId = of)
        store.commit("People", listOf(Change.UpsertPerson(Person("a", "A", kcalOverride = 2200.0))))
        store.commit("Recipes", listOf(recipe("rice", "Dice.", "Cook the rice.", "Serve."), recipe("chili", "Simmer."), recipe("stew", "Stew.")).map { Change.UpsertRecipe(it) })
        val meals = listOf("rice", "chili", "stew").mapIndexed { i, r -> Planning.entry("2026-10-2${6 + i}", "dinner", r, listOf(Attendee("a"))) }
        Planning.saveAll(store, meals, "Plan")

        val start = PrepProgress.resume(store, listOf("rice", "chili"), from, to)
        assertEquals(PrepProgress(listOf("rice", "chili")), start)
        PrepOrder.save(store, start.recipes, from, listOf("x", "y"))
        store.setMeta(cookingPositionKey(start.recipes, from), "4")
        val ticked = start.copy(done = listOf("g/onion", "t/rice/0", "t/rice/1", "t/chili/0"))
        PrepProgress.save(store, from, ticked)

        // Out of rice: the quinoa version joins, and its meals move to it.
        store.commit("Quinoa", listOf(Change.UpsertRecipe(recipe("rice-quinoa", "Dice.", "Cook the quinoa.", "Serve.", of = "rice"))))
        val joined = PrepProgress.join(store, from, ticked, listOf("rice-quinoa"))
        store.commit("Move", listOf(Change.UpsertPlanEntry(meals[0].copy(source = MealSource.FromRecipe("rice-quinoa")))))
        assertEquals(listOf("rice", "chili", "rice-quinoa"), joined.recipes)
        assertEquals(ticked.done + "t/rice-quinoa/0", joined.done, "the dicing is done for it too; cooking the quinoa isn't")
        assertEquals(listOf("x", "y"), PrepOrder.load(store, joined.recipes, from))
        assertEquals("4", store.meta(cookingPositionKey(joined.recipes, from)))

        // Opened again from the week, which only knows what's planned now, it's the same session.
        assertEquals(joined, PrepProgress.resume(store, listOf("chili", "rice-quinoa"), from, to))
        // One recipe of it, or others, is another session.
        assertEquals(PrepProgress(listOf("chili")), PrepProgress.resume(store, listOf("chili"), from, to))
        assertEquals(PrepProgress(listOf("stew")), PrepProgress.resume(store, listOf("stew"), from, to))
        // One of them portioned: still it.
        store.commit("Cooked", listOf(Change.UpsertPlanEntry(meals[1].copy(cookedOn = "2026-10-26"))))
        assertEquals(joined, PrepProgress.resume(store, listOf("rice-quinoa"), from, to))

        PrepProgress.finish(store, from, joined.recipes)
        assertEquals(PrepProgress(listOf("chili", "rice-quinoa")), PrepProgress.resume(store, listOf("chili", "rice-quinoa"), from, to))
    }

    @Test
    fun aSessionMergesPrepAndStartsTheOvenFirst() {
        val store = memoryStore()
        val catalog = AppCatalog(store, testFoods())
        store.commit("People", listOf(Change.UpsertPerson(Person("a", "A", kcalOverride = 2200.0)), Change.UpsertPerson(Person("b", "B", kcalOverride = 1200.0))))
        val bake = Recipe(
            "bake", "Chicken traybake", 2.0,
            listOf(
                RecipeIngredient("Chicken breast", "usda:1", 400.0, MeasureUnit.G, prep = "cubed", role = Role.PROTEIN),
                RecipeIngredient("Onion", null, 1.0, MeasureUnit.ITEM, prep = "sliced"),
            ),
            steps = listOf(Step("Slice the onion and cube the chicken."), Step("Bake at 400°F for 40 minutes.")),
        )
        val rice = Recipe(
            "rice", "Rice pilaf", 2.0,
            listOf(
                RecipeIngredient("White rice, cooked", "usda:2", 400.0, MeasureUnit.G, role = Role.CARB),
                RecipeIngredient("Onion", null, 1.0, MeasureUnit.ITEM, prep = "diced"),
            ),
            steps = listOf(Step("Dice the onion."), Step("Fry the onion in a pan for 5 minutes, then stir in the rice.")),
        )
        store.commit("Recipes", listOf(Change.UpsertRecipe(bake), Change.UpsertRecipe(rice)))
        Planning.saveAll(store, listOf("2026-10-26", "2026-10-27").map { Planning.entry(it, "dinner", "bake", listOf(Attendee("a"), Attendee("b"))) }, "Traybake")
        Planning.saveAll(store, listOf(Planning.entry("2026-10-26", "lunch", "rice", listOf(Attendee("a")))), "Pilaf")

        val s = PrepSession.build(listOf("bake", "rice"), "2026-10-26", "2026-11-01", store.planEntries("2026-10-26", "2026-11-01"), store::recipe, store.household() ?: Household(), catalog)
        assertEquals(listOf("bake", "rice"), s.recipes.map { it.recipe.id })

        // The onion is prepped once, for both recipes.
        val onion = s.prep.first()
        assertEquals("Onion", onion.name)
        assertEquals(setOf("sliced", "diced"), onion.uses.map { it.prep }.toSet())

        // One timeline; the long oven step starts before the pilaf's frying.
        val bakeStart = s.schedule.tasks.first { it.task.text.startsWith("Bake") }.start
        val fryStart = s.schedule.tasks.first { it.task.text.startsWith("Fry") }.start
        assertTrue(bakeStart <= fryStart, s.schedule.tasks.joinToString { "${it.start} ${it.task.text}" })
        assertTrue(s.schedule.totalMinutes < s.schedule.sequentialMinutes, "interleaving saves time")

        // Portions: A eats the traybake twice, B twice; shares weigh by calories.
        val shares = s.recipes.first().shares.associateBy { it.personId }
        assertEquals(2, shares.getValue("a").containers)
        assertTrue(shares.getValue("a").weight > shares.getValue("b").weight)
        assertTrue(s.gather.any { it.foodId == "usda:1" })
    }
}
