package io.github.wellnoted.batchwise.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import io.github.wellnoted.batchwise.ui.theme.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.recipe.MealCategory
import io.github.wellnoted.batchwise.data.RecipeSummary
import io.github.wellnoted.batchwise.data.Store
import java.io.File

/** A row of dishes on the Recipes tab, which "View all" opens as a list of its own. */
enum class RecipeSection {
    NEWEST, FAVORITES, PLANNED, QUICK, MEAL_PREP;

    fun title(kind: MealCategory) = when (this) {
        NEWEST -> "Newest"
        FAVORITES -> "Favorites"
        PLANNED -> "Planned for ${kind.label.lowercase()} before"
        QUICK -> "Quick (20 min or less)"
        MEAL_PREP -> "Meal prep friendly"
    }
}

/** What "View all" opens: [section] of the tab's [kind] of dish. */
data class SectionTarget(val section: RecipeSection, val kind: MealCategory)

/** [summaries] has one entry per dish; [versions] counts each dish's versions by canonical id. */
internal class HomeModel(val summaries: List<RecipeSummary>, val categories: Map<String, MealCategory>, val versions: Map<String, Int>, val favorites: Set<String>, val plannedAt: Map<String, Map<String, Int>>) {
    private val byId by lazy { summaries.associateBy { it.id } }

    fun pool(kind: MealCategory): List<RecipeSummary> = summaries.filter { categories[it.id] == kind }

    /** All the dishes in [section], in the order the tab's row shows them. */
    fun dishes(section: RecipeSection, kind: MealCategory): List<RecipeSummary> {
        val pool = pool(kind)
        return when (section) {
            RecipeSection.NEWEST -> pool.sortedByDescending { it.id.substringAfterLast('-').toLongOrNull() ?: 0 }
            // Those of this kind first, then the rest.
            RecipeSection.FAVORITES -> pool.filter { it.id in favorites } + summaries.filter { it.id in favorites && categories[it.id] != kind }
            RecipeSection.PLANNED -> kind.occasions.flatMap { plannedAt[it].orEmpty().entries }.groupBy({ it.key }, { it.value })
                .mapValues { it.value.sum() }.entries.sortedByDescending { it.value }.mapNotNull { byId[it.key] }
            RecipeSection.QUICK -> pool.filter { (it.prepMinutes ?: 99) <= 20 }.shuffledStable(kind.ordinal)
            RecipeSection.MEAL_PREP -> pool.filter { "meal-prep" in it.tags }.shuffledStable(kind.ordinal + 7)
        }
    }

    companion object {
        fun load(store: Store): HomeModel {
            val plannedAt = store.planEntries("0000-01-01", "9999-12-31")
                .mapNotNull { e -> (e.source as? MealSource.FromRecipe)?.recipeId?.let { it to e.occasionId } }
                .groupBy({ it.second }, { it.first }).mapValues { (_, ids) -> ids.groupingBy { it }.eachCount() }
            // Each dish once: other versions are on its recipe screen.
            val groups = store.recipeIndex().groups
            val canonicalOf = groups.flatMap { g -> g.members.map { it.id to g.canonical.id } }.toMap()
            return HomeModel(
                groups.map { it.canonical }, groups.associate { it.canonical.id to it.category }, groups.associate { it.canonical.id to it.size },
                store.favorites().mapNotNull(canonicalOf::get).toSet(),
                plannedAt.mapValues { (_, counts) -> counts.entries.groupBy({ canonicalOf[it.key] ?: it.key }, { it.value }).mapValues { it.value.sum() } },
            )
        }
    }
}

@Composable
fun RecipesHome(onOpen: (String) -> Unit, onQuickAdd: (String, String) -> Unit, onSearch: () -> Unit, onViewAll: (SectionTarget) -> Unit, onImport: () -> Unit, onCreatePlan: () -> Unit = {}) {
    var kind by rememberSaveable { mutableStateOf(MealCategory.MAIN) }
    val model by rememberQuery { HomeModel.load(store) }
    ScreenScaffold(
        "Recipes",
        actions = { IconButton(onClick = onSearch) { Icon(Icons.Outlined.Search, "Search recipes", tint = MaterialTheme.colorScheme.primary) } },
        inbox = true,
        floating = {
            androidx.compose.material3.ExtendedFloatingActionButton(onClick = onCreatePlan, icon = { Icon(Icons.Outlined.AutoAwesome, null) }, text = { Text("Create plan") })
        },
    ) { pad ->
        val m = model ?: return@ScreenScaffold Loading(Modifier.padding(pad))
        if (m.summaries.isEmpty()) {
            return@ScreenScaffold EmptyState("No recipes yet", "Import recipes from a web page, a BatchWise recipe file or another app's export to get started. The recipes and photos stay on this phone.", Modifier.padding(pad)) {
                Button(onClick = onImport) { Text("Import export folder") }
            }
        }
        val sections = remember(m, kind) { RecipeSection.entries.map { it to m.dishes(it, kind) }.filter { it.second.isNotEmpty() } }

        // Room to scroll the last lines out from under Create plan.
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(bottom = 96.dp)) {
            item {
                // Each as wide as its label, and the row scrolls, so "Lunch/Dinner" stays whole at any text size.
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(MealCategory.entries, key = { it.name }) { k ->
                        FilterChip(kind == k, { kind = k }, label = { Text(k.label, maxLines = 1, softWrap = false) })
                    }
                }
            }
            sections.forEach { (section, list) ->
                val title = section.title(kind)
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = { onViewAll(SectionTarget(section, kind)) }) { Text("View all", Modifier.semantics { contentDescription = "View all, $title" }) }
                    }
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(list.take(20), key = { "$title/${it.id}" }) { r ->
                            RecipeCard(r, m.versions[r.id] ?: 1, onOpen = { onOpen(r.id) }, onAdd = { onQuickAdd(r.id, kind.occasionId) })
                        }
                    }
                }
            }
            item {
                Text(
                    "${m.pool(kind).size} ${kind.label.lowercase()} dishes. Untagged recipes are sorted by their titles; set a recipe's category on its page, or ask the assistant. Any recipe can be planned for any meal.",
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** A stable shuffle so a carousel isn't always alphabetical but doesn't jump between visits. */
private fun <T> List<T>.shuffledStable(seed: Int) = shuffled(java.util.Random(seed.toLong() * 7919))

@Composable
private fun RecipeCard(r: RecipeSummary, versions: Int, onOpen: () -> Unit, onAdd: () -> Unit) {
    Card(onOpen, Modifier.width(260.dp)) {
        Box {
            Surface(Modifier.fillMaxWidth().height(150.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                if (r.imagePath != null) AsyncImage(File(r.imagePath), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Restaurant, null, Modifier.size(40.dp)) }
            }
            Surface(
                Modifier.align(Alignment.TopEnd).padding(8.dp).size(40.dp).clickable(onClick = onAdd),
                shape = CircleShape, color = MaterialTheme.colorScheme.surface,
            ) { Box(contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Add, "Add to plan") } }
        }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.height(40.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                r.prepMinutes?.let { Text("$it min", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (versions > 1) Chip("$versions versions")
                if (r.unmatchedCount > 0) Chip("needs matching", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
            }
        }
    }
}
