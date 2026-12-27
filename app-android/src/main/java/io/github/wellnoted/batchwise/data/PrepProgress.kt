package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.household.MealSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * What a prep session has got to: the recipes in it, with the versions that joined during the cook, and what's ticked
 * off. Kept on this phone (a way of working, not household data) until everything in it is portioned, so leaving the
 * screen, cooking and coming back, or closing the app loses nothing.
 */
@Serializable
data class PrepProgress(val recipes: List<String>, val done: List<String> = emptyList()) {
    companion object {
        private fun key(from: String) = "prep_progress/$from"

        private fun all(store: Store, from: String): List<PrepProgress> = store.meta(key(from))?.takeIf { it.isNotBlank() }
            ?.let { runCatching { json.decodeFromString(ListSerializer(serializer()), it) }.getOrNull() }.orEmpty()

        private fun write(store: Store, from: String, sessions: List<PrepProgress>) =
            store.setMeta(key(from), if (sessions.isEmpty()) "" else json.encodeToString(ListSerializer(serializer()), sessions))

        /**
         * The session started earlier for [recipes], or a new one. It's the same session when the recipes left to cook
         * are the same: one swapped for a version, or portioned already, has nothing left on the plan.
         */
        fun resume(store: Store, recipes: List<String>, from: String, to: String): PrepProgress {
            val sessions = all(store, from).ifEmpty { return PrepProgress(recipes) }
            sessions.firstOrNull { it.recipes.toSet() == recipes.toSet() }?.let { return it }
            val left = store.scopedPlanEntries(from, to).filter { it.cookedOn == null }.mapNotNull { (it.source as? MealSource.FromRecipe)?.recipeId }.toSet()
            val mine = recipes.filter { it in left }.toSet().ifEmpty { return PrepProgress(recipes) }
            return sessions.firstOrNull { s -> s.recipes.filter { it in left }.toSet() == mine } ?: PrepProgress(recipes)
        }

        fun save(store: Store, from: String, p: PrepProgress) =
            write(store, from, all(store, from).filter { it.recipes.toSet() != p.recipes.toSet() } + p)

        /** Everything in it is portioned. */
        fun finish(store: Store, from: String, recipes: List<String>) = all(store, from).let { was ->
            val left = was.filter { it.recipes.toSet() != recipes.toSet() }
            if (left.size != was.size) write(store, from, left)
        }

        /**
         * [p] with [joining], versions saved during the cook ("I'm out of rice"). What was done of the dish a version is
         * of stays done where the step reads the same, and the chosen order and the cooking step come along.
         */
        fun join(store: Store, from: String, p: PrepProgress, joining: List<String>): PrepProgress {
            if (joining.isEmpty()) return p
            val carried = joining.flatMap { id ->
                val steps = store.recipe(id)?.steps.orEmpty()
                val dish = store.recipeIndex().groupOf(id)?.members?.map { it.id }.orEmpty().filter { it in p.recipes }
                dish.flatMap { of ->
                    val old = store.recipe(of)?.steps.orEmpty()
                    steps.indices.filter { it < old.size && steps[it].text == old[it].text }
                        .flatMap { i -> STEP_TICKS.filter { "$it/$of/$i" in p.done }.map { "$it/$id/$i" } }
                }
            }
            val next = PrepProgress(p.recipes + joining, (p.done + carried).distinct())
            store.atomically {
                PrepOrder.load(store, p.recipes, from).takeIf { it.isNotEmpty() }?.let { PrepOrder.save(store, next.recipes, from, it) }
                store.meta(cookingPositionKey(p.recipes, from))?.let { store.setMeta(cookingPositionKey(next.recipes, from), it) }
                write(store, from, all(store, from).filter { it.recipes.toSet() != p.recipes.toSet() } + next)
            }
            return next
        }

        /** How the screen names its ticks of steps: the day before, on the timeline, left overnight. */
        private val STEP_TICKS = listOf("b", "t", "n")
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/** Where Cooking Mode's page is remembered, so leaving mid-cook and coming back resumes. */
fun cookingPositionKey(ids: List<String>, from: String?) = "cook_pos/" + ids.sorted().joinToString(",") + (from?.let { "/$it" } ?: "")
