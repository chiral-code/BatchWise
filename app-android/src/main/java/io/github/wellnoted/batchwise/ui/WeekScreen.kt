package io.github.wellnoted.batchwise.ui

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.LocalBar
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Schedule
import io.github.wellnoted.batchwise.ui.theme.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.wellnoted.batchwise.data.EntryView
import io.github.wellnoted.batchwise.data.PlanView
import io.github.wellnoted.batchwise.data.PlannedDrinks
import io.github.wellnoted.batchwise.data.Planning
import io.github.wellnoted.batchwise.data.ThisPhone
import io.github.wellnoted.batchwise.core.household.Household
import io.github.wellnoted.batchwise.data.LoggedBatch
import io.github.wellnoted.batchwise.data.UndoRefused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** A day on the cooking grid: a square for one it's cooked on, a circle for one it's only eaten on, so they differ by more than color. */
@Composable
private fun DayMark(cook: Boolean, size: Int = 14) = Box(
    Modifier.size(size.dp).background(if (cook) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary, if (cook) RoundedCornerShape((size / 5).dp) else CircleShape),
)

/** A row of the cooking grid read out: "Cooked and eaten Sunday, eaten Monday and Tuesday". */
internal fun gridRowText(cook: List<LocalDate>, eat: List<LocalDate>): String {
    fun days(d: List<LocalDate>) = spoken(d.map { it.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()) })
    return listOfNotNull(cook.takeIf { it.isNotEmpty() }?.let { "cooked and eaten " + days(it) }, eat.takeIf { it.isNotEmpty() }?.let { "eaten " + days(it) })
        .joinToString().replaceFirstChar { it.uppercase() }
}

@Composable
fun WeekScreen(
    onOpenEntry: (EntryView) -> Unit, onPick: (PickTarget) -> Unit, onPrepSession: (List<String>, String, String) -> Unit = { _, _, _ -> }, onCreatePlan: () -> Unit = {},
    onOpenDrinks: (String) -> Unit = {},
) {
    var fabOpen by remember { mutableStateOf(false) }
    val c = appContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mondayText by rememberShownDate(Dates.monday(rememberToday()))
    var mainsOnly by rememberSaveable { mutableStateOf(false) }
    // This week's days before today, folded into one row until it's tapped.
    var showGone by rememberSaveable { mutableStateOf(false) }
    val monday = LocalDate.parse(mondayText)
    val sunday = monday.plusDays(6)
    val data by rememberQuery(mondayText) { PlanView.build(store, catalog, monday.toString(), sunday.toString()) to store.latestPlanChange()?.let { it to readableChange(it.summary, store.household()) } }
    // Drinks are each person's own: the count is this phone's person's.
    val drinks by rememberQuery(mondayText) { PlannedDrinks.perDay(store, monday.toString(), sunday.toString(), ThisPhone.personId(store)) }
    val thisWeek = monday == Dates.monday(Dates.today())
    var undoing by remember { mutableStateOf<Pair<LoggedBatch, String>?>(null) }
    undoing?.let { (change, says) ->
        // Says what will be undone first: the change may have been made on another day, week or screen.
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { undoing = null },
            title = { Text("Undo this change?") },
            text = { Text("The last change to the plan was:\n\n$says") },
            confirmButton = {
                TextButton(onClick = {
                    undoing = null
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) {
                            runCatching { c.store.undo(change.localId); "Undone" }.getOrElse { (it as? UndoRefused)?.message ?: "Couldn't undo" }
                        }
                        context.toast(msg)
                    }
                }) { Text("Undo") }
            },
            dismissButton = { TextButton(onClick = { undoing = null }) { Text("Cancel") } },
        )
    }

    ScreenScaffold(
        if (thisWeek) "This week" else Dates.range(monday, sunday),
        actions = {
            val u = data?.second
            IconButton(enabled = u != null, onClick = { undoing = u }) { Icon(Icons.AutoMirrored.Outlined.Undo, "Undo the last change to the plan") }
        },
        inbox = true,
        floating = {
            // As in other meal-prep apps: + opens Create plan and Add meal.
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (fabOpen) {
                    androidx.compose.material3.ExtendedFloatingActionButton(
                        onClick = { fabOpen = false; onCreatePlan() },
                        icon = { Icon(Icons.Outlined.AutoAwesome, null) }, text = { Text("Create plan") },
                    )
                    androidx.compose.material3.ExtendedFloatingActionButton(
                        onClick = {
                            fabOpen = false
                            val day = if (thisWeek) Dates.today() else monday
                            onPick(PickTarget(day.toString(), "dinner"))
                        },
                        icon = { Icon(Icons.Outlined.Restaurant, null) }, text = { Text("Add meal") },
                    )
                }
                androidx.compose.material3.FloatingActionButton(onClick = { fabOpen = !fabOpen }) {
                    Icon(if (fabOpen) Icons.Outlined.Close else Icons.Outlined.Add, if (fabOpen) "Close" else "Plan meals")
                }
            }
        },
    ) { pad ->
        val v = data?.first ?: return@ScreenScaffold Loading(Modifier.padding(pad))
        val mains = setOf("lunch", "dinner")
        val shown = v.entries.filter { !mainsOnly || it.entry.occasionId in mains }
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 88.dp)) {
            // Moving between weeks sits under the bar, as on the Day screen.
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { mondayText = monday.minusWeeks(1).toString() }) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Previous week") }
                    Text(Dates.range(monday, sunday), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (!thisWeek) TextButton(onClick = { mondayText = Dates.monday(Dates.today()).toString() }) { Text("This week") }
                    IconButton(onClick = { mondayText = monday.plusWeeks(1).toString() }) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Next week") }
                }
            }
            item {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 8.dp)) {
                    SegmentedButton(!mainsOnly, { mainsOnly = false }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("All") }
                    SegmentedButton(mainsOnly, { mainsOnly = true }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Lunch & Dinner") }
                }
            }
            if (shown.isNotEmpty()) item { CookGrid(shown, monday) { ids -> onPrepSession(ids, monday.toString(), sunday.toString()) } }
            val gone = goneDays(monday, Dates.today())
            if (gone.isNotEmpty()) item(key = "gone") {
                GoneRow(shown.count { e -> gone.any { it.toString() == e.entry.date } }, showGone) { showGone = !showGone }
            }
            items((0L..6L).map { monday.plusDays(it) }.filter { showGone || it !in gone }, key = { it.toString() }) { day ->
                DaySection(day, v, shown.filter { it.entry.date == day.toString() }, drinks?.get(day.toString()) ?: 0, onOpenEntry, onPick, onOpenDrinks) { e ->
                    scope.launch {
                        val id = withContext(Dispatchers.IO) { Planning.remove(c.store, e.entry, e.title) }
                        UndoBus.offer(Planning.removedText(e.entry, e.title), id)
                    }
                }
            }
        }
    }
}

/** A change's [summary] as a person reads it: "Remove Chili from Sun, Dec 27 dinner", with a name in place of an id. */
internal fun readableChange(summary: String, household: Household?): String {
    val named = household?.people.orEmpty().firstOrNull { summary.endsWith(" for ${it.id}") }
        ?.let { summary.removeSuffix(it.id) + it.name } ?: summary
    return Dates.readable(named)
}

/** The days of the week from [monday] that are over, when it's the week [today] is in. Another week shows whole. */
internal fun goneDays(monday: LocalDate, today: LocalDate): List<LocalDate> =
    if (Dates.monday(today) != monday) emptyList() else (0L..6L).map { monday.plusDays(it) }.filter { it < today }

@Composable
private fun GoneRow(meals: Int, open: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Earlier this week · $meals meal${if (meals == 1) "" else "s"}", Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Hide earlier days" else "Show earlier days", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Recipes down the side, days across: a pink dot where it's cooked, green where leftovers are eaten.
 * "Prep session" makes the rows pickable, highlighted when picked, to cook several recipes together.
 */
@Composable
private fun CookGrid(entries: List<EntryView>, monday: LocalDate, onPrep: (List<String>) -> Unit) {
    val recipes = entries.filter { it.recipeId != null && !it.readyToEat }.groupBy { it.recipeId!! }.values.sortedBy { es -> es.minOf { it.entry.date } }
    var picking by rememberSaveable { mutableStateOf(false) }
    // Everything this week starts ticked; untick what you're not cooking now.
    val ids = recipes.map { it.first().recipeId!! }
    var picked by rememberSaveable(ids.joinToString(",")) { mutableStateOf(ids.toSet()) }
    val prepMinutes = entries.filter { it.cookDay && !it.readyToEat }.distinctBy { it.recipeId to it.entry.date }.sumOf { it.prepMinutes ?: 0 }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // The rows say their days themselves.
            Row(Modifier.clearAndSetSemantics { }, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f))
                listOf("M", "T", "W", "T", "F", "S", "S").forEach { Text(it, Modifier.width(26.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium) }
            }
            if (picking) Text("Tap recipes to leave them out or put them back.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            recipes.forEach { es ->
                val first = es.first()
                val id = first.recipeId!!
                val on = picking && id in picked
                // Picking works as on the Shopping overview: a picked recipe is highlighted, tapping it again lets it go.
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (picking) Modifier.pickable(on) { picked = if (on) picked - id else picked + id } else Modifier.semantics(mergeDescendants = true) { })
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // Large text needs the picture's room for the title's words.
                        if (!largeText()) RecipeThumb(first.imagePath, 40)
                        Text(
                            first.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (on) FontWeight.SemiBold else null,
                            color = if (picking && !on) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    // Each day with something: whether it's cooked then.
                    val days = (0L..6L).map { d -> monday.plusDays(d) }.associateWith { day -> es.filter { it.entry.date == day.toString() }.takeIf { it.isNotEmpty() }?.any { it.cookDay } }
                    Row(Modifier.clearAndSetSemantics { contentDescription = gridRowText(days.filterValues { it == true }.keys.toList(), days.filterValues { it == false }.keys.toList()) }) {
                        days.values.forEach { cook -> Box(Modifier.width(26.dp), contentAlignment = Alignment.Center) { cook?.let { DayMark(it) } } }
                    }
                }
            }
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.Schedule, null, Modifier.size(16.dp))
                Text(if (prepMinutes >= 60) "${prepMinutes / 60}h ${prepMinutes % 60}m" else "${prepMinutes}m", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                DayMark(true, 10); Text("Prep & Eat", style = MaterialTheme.typography.labelMedium)
                DayMark(false, 10); Text("Eat", style = MaterialTheme.typography.labelMedium)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!picking) {
                    androidx.compose.material3.OutlinedButton(onClick = { picking = true }) { Text("Prep session") }
                    Text("Cook several recipes together", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    androidx.compose.material3.Button(enabled = picked.isNotEmpty(), onClick = { picking = false; onPrep(recipes.map { it.first().recipeId!! }.filter { it in picked }) }) {
                        Text("Start with ${picked.size}")
                    }
                    TextButton(onClick = { picking = false }) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
private fun DaySection(
    day: LocalDate, v: PlanView, entries: List<EntryView>, drinks: Int,
    onOpenEntry: (EntryView) -> Unit, onPick: (PickTarget) -> Unit, onOpenDrinks: (String) -> Unit, onRemove: (EntryView) -> Unit,
) {
    val iso = day.toString()
    val occasions = v.household.occasionsOn(iso)
    val sorted = entries.sortedBy { e -> occasions.indexOfFirst { it.first == e.entry.occasionId }.let { if (it < 0) 99 else it } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(dayTitle(day).let { if (it == Dates.day(day)) Dates.long(day) else it },
                Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            // Only days with drinks get the count; it opens the day with its drinks showing.
            if (drinks > 0) Row(
                Modifier.clip(CircleShape).clickable(onClickLabel = "Show drinks") { onOpenDrinks(iso) }.padding(horizontal = 8.dp, vertical = 6.dp)
                    .semantics(mergeDescendants = true) { contentDescription = if (drinks == 1) "1 drink" else "$drinks drinks" },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(Icons.Outlined.LocalBar, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("$drinks", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = {
                val taken = entries.map { it.entry.occasionId }.toSet()
                onPick(PickTarget(iso, occasions.firstOrNull { it.first !in taken }?.first ?: "dinner"))
            }) { Icon(Icons.Outlined.Add, "Add to ${Dates.day(day)}", tint = MaterialTheme.colorScheme.primary) }
        }
        if (sorted.isEmpty()) Text("Nothing planned", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        sorted.forEach { e -> WeekMealRow(e, v, occasions, onOpenEntry, onPick, onRemove) }
    }
}

@Composable
private fun WeekMealRow(e: EntryView, v: PlanView, occasions: List<Pair<String, String>>, onOpenEntry: (EntryView) -> Unit, onPick: (PickTarget) -> Unit, onRemove: (EntryView) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val label = occasions.firstOrNull { it.first == e.entry.occasionId }?.second ?: e.entry.occasionId
    // This phone's person's portion, as the Day screen shows it, or the first one's when they aren't eating it.
    val kcal = ThisPhone.first(e.entry.attendees, v.me) { it.personId }.firstNotNullOfOrNull { e.kcalFor(it.personId) }
    Row(Modifier.fillMaxWidth().clickable { onOpenEntry(e) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(64.dp)) { RecipeThumb(e.imagePath, 64) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "$label · " + (kcal?.let { "$it kcal" } ?: "not portioned") + if (!e.cookDay) " · leftover" else "",
                    // The text gives way, not the avatars.
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                AvatarStack(e.entry.attendees.map { v.avatar(it.personId) }, e.entry.attendees.map { v.household.person(it.personId)?.name ?: it.personId }, 20)
            }
            Text(e.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreHoriz, "More", tint = MaterialTheme.colorScheme.primary) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Open") }, onClick = { menu = false; onOpenEntry(e) })
                DropdownMenuItem(text = { Text("Swap") }, onClick = { menu = false; onPick(PickTarget(e.entry.date, e.entry.occasionId, e.entry.id)) })
                DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; onRemove(e) })
            }
        }
    }
}
