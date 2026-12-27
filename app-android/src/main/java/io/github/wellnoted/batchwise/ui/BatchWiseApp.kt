package io.github.wellnoted.batchwise.ui

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Kitchen
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.ShoppingCart
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import io.github.wellnoted.batchwise.core.recipe.MealCategory
import io.github.wellnoted.batchwise.data.UndoRefused
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.data.EntryView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Top-level destinations shown in the bottom bar. */
enum class Destination(val route: String, val label: String, val icon: ImageVector) {
    Day("day", "Day", Icons.Outlined.WbSunny),
    Week("week", "Week", Icons.Outlined.CalendarMonth),
    Recipes("recipes", "Recipes", Icons.Outlined.Restaurant),
    Lists("list", "Shopping", Icons.Outlined.ShoppingCart),
    Kitchen("kitchen", "Kitchen", Icons.Outlined.Kitchen),
}

private object Routes {
    const val SETUP = "setup"
    const val WIZARD = "welcome?rerun={rerun}"
    fun wizard(rerun: Boolean) = "welcome?rerun=${if (rerun) "1" else ""}"
    const val SETTINGS = "settings"
    const val PREFERENCES = "settings/preferences/{person}"
    fun preferences(personId: String) = "settings/preferences/${Uri.encode(personId)}"
    const val PREPPED = "kitchen/prepped"
    const val WHAT_TO_COOK = "kitchen/cook"
    const val NAME_THIS = "kitchen/name"
    const val IN_PROGRESS = "kitchen/batches"
    const val INBOX = "inbox"
    const val BATCH = "kitchen/batch/{id}"
    fun batch(id: String) = "kitchen/batch/${q(id)}"
    const val CREATE_PLAN = "plan/create"
    const val PREP = "prep?recipes={recipes}&from={from}&to={to}"
    fun prep(recipeIds: List<String>, from: String, to: String) = "prep?recipes=${q(recipeIds.joinToString(","))}&from=${q(from)}&to=${q(to)}"
    const val COOK = "cook?recipes={recipes}&from={from}&to={to}"
    fun cook(recipeIds: List<String>, from: String? = null, to: String? = null) = "cook?recipes=${q(recipeIds.joinToString(","))}&from=${q(from)}&to=${q(to)}"
    const val DETAIL = "recipe/{id}?date={date}&occasion={occasion}&entry={entry}&pickDate={pickDate}&pickOccasion={pickOccasion}&replacing={replacing}&pickPerson={pickPerson}&quick={quick}"
    const val ALL = "recipes/all"
    const val SECTION = "recipes/section/{section}/{kind}"
    fun section(t: SectionTarget) = "recipes/section/${t.section.name}/${t.kind.name}"
    const val PICK = "pick?date={date}&occasion={occasion}&replacing={replacing}&person={person}"
    const val IMPORT = "import"
    const val REVIEW = "review"
    const val PERSON = "person/{id}"
    const val HISTORY = "history"
    const val BACKUP = "backup?setup={setup}"
    fun backup(setup: Boolean = false) = "backup?setup=${if (setup) "1" else ""}"
    const val SYNC = "sync"
    const val PROPOSALS = "proposals"
    const val PRODUCTS = "products"
    const val FIX_MATCH = "fix-match"
    const val ASSISTANT = "assistant?starter={starter}&camera={camera}"
    const val ASSISTANT_SETTINGS = "assistant-settings"
    const val APPEARANCE = "appearance"
    const val ADVANCED_COLORS = "appearance/colors"
    const val ACCESSIBILITY = "accessibility"
    const val BALANCING = "balancing?person={person}"
    fun balancing(personId: String) = "balancing?person=${Uri.encode(personId)}"
    const val WATER = "water?person={person}"
    fun water(personId: String) = "water?person=${Uri.encode(personId)}"

    private fun q(s: String?) = Uri.encode(s ?: "")

    fun detail(id: String, date: String? = null, occasion: String? = null, entry: String? = null, pick: PickTarget? = null, quick: Boolean = false) =
        "recipe/${q(id)}?date=${q(date)}&occasion=${q(occasion)}&entry=${q(entry)}" +
            "&pickDate=${q(pick?.date)}&pickOccasion=${q(pick?.occasionId)}&replacing=${q(pick?.replacing)}&pickPerson=${q(pick?.personId)}&quick=${if (quick) "1" else ""}"

    fun assistant(starter: String? = null, camera: Boolean = false) = "assistant?starter=${q(starter)}&camera=${if (camera) "1" else ""}"

    fun pick(t: PickTarget) = "pick?date=${q(t.date)}&occasion=${q(t.occasionId)}&replacing=${q(t.replacing)}&person=${q(t.personId)}"
}

/** Opens a planned meal's recipe. A leftover meal's opens as the recipe alone: there's nothing to cook or portion for it. */
private fun NavHostController.openMeal(e: EntryView) {
    val leftover = e.leftoverOf
    if (leftover != null) navigate(Routes.detail(leftover))
    else e.recipeId?.let { navigate(Routes.detail(it, e.entry.date, e.entry.occasionId, e.entry.id)) }
}

private fun NavBackStackEntry.arg(name: String): String? = arguments?.getString(name)?.ifEmpty { null }

@Composable
fun BatchWiseApp() {
    val c = appContainer()
    val context = LocalContext.current
    val hasHousehold by rememberQuery { store.household()?.people?.isNotEmpty() == true }
    // The setup wizard shows once on a new install, never over an upgrade that already has data.
    val wizardWanted by rememberQuery { io.github.wellnoted.batchwise.data.FirstRun.decide(store) }
    val ready = hasHousehold ?: return Loading()
    val showWizard = wizardWanted ?: return Loading()
    // Chosen once: the household appearing partway through setup must not move the app off the wizard.
    val start = remember { if (showWizard) Routes.wizard(false) else if (ready) Destination.Day.route else Routes.SETUP }

    val nav = rememberNavController()
    val back by nav.currentBackStackEntryAsState()
    val current = back?.destination
    val snackbar = remember { SnackbarHostState() }
    if (QueryTiming.on) DisposableEffect(nav) {
        val l = NavController.OnDestinationChangedListener { _, d, _ -> QueryTiming.log("nav ${d.route}") }
        nav.addOnDestinationChangedListener(l)
        onDispose { nav.removeOnDestinationChangedListener(l) }
    }

    LaunchedEffect(Unit) {
        UndoBus.offers.collect { offer ->
            launch {
                val r = snackbar.showSnackbar(offer.message, actionLabel = "Undo", duration = SnackbarDuration.Long, withDismissAction = true)
                if (r == SnackbarResult.ActionPerformed) {
                    val msg = withContext(Dispatchers.IO) {
                        val undo = offer.undo
                        if (undo != null) runCatching { undo() }.getOrElse { "Couldn't undo" }
                        else runCatching { c.store.undo(offer.localId); null }.getOrElse { (it as? UndoRefused)?.message ?: "Couldn't undo" }
                    }
                    msg?.let(context::toast)
                }
            }
        }
    }

    // A tap on a phone notification opens the panel.
    val openInbox by FocusBus.openInbox.collectAsState()
    LaunchedEffect(openInbox, ready) {
        if (openInbox && ready) { FocusBus.openInbox.value = false; nav.navigate(Routes.INBOX) { launchSingleTop = true } }
    }

    // A tap on a cooking notification goes back into Cooking Mode; the step it was left at is remembered there.
    val openCook by FocusBus.openCook.collectAsState()
    LaunchedEffect(openCook, ready) {
        val t = openCook ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        FocusBus.openCook.value = null
        val under = nav.currentBackStackEntry
        // Already in Cooking Mode (the notification was tapped from over the app): nothing to do.
        if (under?.destination?.route == Routes.COOK) return@LaunchedEffect
        // Finishing goes back to the prep session or recipe it was started from, which asks how it was portioned, so that's put beneath it when it isn't there.
        val (from, to) = t.from to t.to
        if (from != null && to != null) {
            val there = under?.destination?.route == Routes.PREP && under.arg("from") == from && under.arg("to") == to && under.arg("recipes").orEmpty().split(',').any { it in t.recipeIds }
            if (!there) nav.navigate(Routes.prep(t.recipeIds, from, to))
        } else t.recipeIds.firstOrNull()?.let { id ->
            if (under?.destination?.route != Routes.DETAIL || under.arg("id") != id) {
                val meal = from?.let { on -> withContext(Dispatchers.IO) { c.store.scopedPlanEntries(on, on).firstOrNull { (it.source as? MealSource.FromRecipe)?.recipeId == id } } }
                nav.navigate(Routes.detail(id, meal?.date, meal?.occasionId, meal?.id))
            }
        }
        nav.navigate(Routes.cook(t.recipeIds, t.from, t.to)) { launchSingleTop = true }
    }

    // A recipe file opened with BatchWise or shared to it.
    val recipeFile by RecipeFileBus.incoming.collectAsState()
    recipeFile?.takeIf { ready }?.let { uri ->
        ImportRecipesDialog(uri, onDone = { RecipeFileBus.incoming.value = null }, onReview = { nav.navigate(Routes.REVIEW) { launchSingleTop = true } })
    }

    val settingsNav = remember(nav) {
        SettingsNav(
            category = { nav.navigate(it.route) },
            preferences = { nav.navigate(Routes.preferences(it)) },
            person = { nav.navigate(if (it == null) "person/new" else "person/${Uri.encode(it)}") },
            import = { nav.navigate(Routes.IMPORT) },
            review = { nav.navigate(Routes.REVIEW) },
            products = { nav.navigate(Routes.PRODUCTS) },
            assistant = { nav.navigate(Routes.ASSISTANT_SETTINGS) },
            proposals = { nav.navigate(Routes.PROPOSALS) },
            sync = { nav.navigate(Routes.SYNC) },
            history = { nav.navigate(Routes.HISTORY) },
            backup = { nav.navigate(Routes.backup()) },
            appearance = { nav.navigate(Routes.APPEARANCE) },
            accessibility = { nav.navigate(Routes.ACCESSIBILITY) },
            balancing = { nav.navigate(Routes.balancing(it)) },
            water = { nav.navigate(Routes.water(it)) },
            setupAgain = { nav.navigate(Routes.wizard(true)) },
        )
    }

    val showBar = Destination.entries.any { d -> current?.hierarchy?.any { it.route == d.route } == true }
    // Agents' changes (prices from receipts, most often) wait on the server for a person.
    val pending by rememberQuery { io.github.wellnoted.batchwise.data.SyncClient.pendingCount(store) }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (showBar) NavigationBar {
                Destination.entries.forEach { dest ->
                    NavigationBarItem(
                        selected = current?.hierarchy?.any { it.route == dest.route } == true,
                        onClick = { nav.goTop(dest.route) },
                        icon = {
                            val n = if (dest == Destination.Lists) pending ?: 0 else 0
                            if (n > 0) BadgedBox(badge = { Badge { Text("$n") } }) { Icon(dest.icon, contentDescription = "$n waiting for approval") }
                            else Icon(dest.icon, contentDescription = null)
                        },
                        // One line at any text size: a long label shrinks instead of breaking mid-word.
                        label = {
                            Text(
                                dest.label, maxLines = 1, softWrap = false,
                                autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = MaterialTheme.typography.labelMedium.fontSize),
                            )
                        },
                    )
                }
            }
        },
    ) { padding ->
      CompositionLocalProvider(
          LocalOpenInbox provides { nav.navigate(Routes.INBOX) { launchSingleTop = true } },
          LocalOpenSettings provides { nav.navigate(Routes.SETTINGS) { launchSingleTop = true } },
      ) {
       // The bars' room is taken here, so the screens' own top bars don't leave it a second time.
       Column(Modifier.padding(padding).consumeWindowInsets(padding)) {
        // Timers running anywhere show here, on every screen.
        RunningTimersStrip()
        NavHost(nav, startDestination = start, modifier = Modifier.weight(1f)) {
            composable(Routes.WIZARD) { e ->
                val rerun = e.arg("rerun") != null
                SetupWizard(rerun, onExit = {
                    if (rerun) nav.popBackStack()
                    else nav.navigate(Destination.Day.route) { popUpTo(Routes.WIZARD) { inclusive = true } }
                }, onRestore = { nav.navigate(Routes.backup(setup = true)) })
            }
            composable(Routes.BACKUP) { e ->
                BackupScreen(onBack = { nav.popBackStack() }, onStart = if (e.arg("setup") == null) null else ({
                    // The household came with the backup, so the rest of setup has nothing left to ask.
                    c.background.launch { io.github.wellnoted.batchwise.data.FirstRun.record(c.store, io.github.wellnoted.batchwise.data.FirstRunStatus.FINISHED) }
                    nav.navigate(Destination.Day.route) { popUpTo(Routes.WIZARD) { inclusive = true } }
                }))
            }
            composable(Routes.SETUP) {
                SetupScreen(onDone = {
                    nav.navigate(Routes.IMPORT) { popUpTo(Routes.SETUP) { inclusive = true } }
                })
            }
            composable(Destination.Day.route) {
                DayScreen(
                    onAssistant = { nav.navigate(Routes.assistant()) },
                    onOpenEntry = { e -> nav.openMeal(e) },
                    onPick = { nav.navigate(Routes.pick(it)) },
                    onBatch = { nav.navigate(Routes.batch(it)) },
                    onBalancing = { nav.navigate(Routes.balancing(it)) },
                    onWater = { nav.navigate(Routes.water(it)) },
                )
            }
            composable(Destination.Week.route) {
                WeekScreen(
                    onOpenEntry = { e -> nav.openMeal(e) },
                    onPick = { nav.navigate(Routes.pick(it)) },
                    onPrepSession = { ids, from, to -> nav.navigate(Routes.prep(ids, from, to)) },
                    onCreatePlan = { nav.navigate(Routes.CREATE_PLAN) },
                    onOpenDrinks = { date -> DayDrinks.show(date); nav.goTop(Destination.Day.route) },
                )
            }
            composable(Routes.PREP) { e ->
                PrepSessionScreen(
                    e.arg("recipes").orEmpty().split(',').filter { it.isNotBlank() }, e.arg("from")!!, e.arg("to")!!,
                    onBack = { nav.popBackStack() }, onOpenRecipe = { nav.navigate(Routes.detail(it)) },
                    onOpenChat = { nav.navigate(Routes.assistant()) },
                    onCook = { ids -> nav.navigate(Routes.cook(ids, e.arg("from"), e.arg("to"))) },
                )
            }
            composable(Routes.COOK) { e ->
                CookingModeScreen(e.arg("recipes").orEmpty().split(',').filter { it.isNotBlank() }, e.arg("from"), e.arg("to"), onExit = { nav.popBackStack() })
            }
            composable(Destination.Recipes.route) {
                RecipesHome(
                    onOpen = { nav.navigate(Routes.detail(it)) },
                    onQuickAdd = { id, occasion ->
                        val today = Dates.today().toString()
                        nav.navigate(Routes.detail(id, today, occasion, pick = PickTarget(today, occasion), quick = true))
                    },
                    onSearch = { nav.navigate(Routes.ALL) },
                    onViewAll = { nav.navigate(Routes.section(it)) },
                    onImport = { nav.navigate(Routes.IMPORT) },
                    onCreatePlan = { nav.navigate(Routes.CREATE_PLAN) },
                )
            }
            composable(Routes.CREATE_PLAN) {
                CreatePlanScreen(
                    onClose = { nav.popBackStack() },
                    // Close the wizard first: going to the Week tab restores its saved stack, which would still hold it.
                    onDone = { nav.popBackStack(); nav.goTop(Destination.Week.route) },
                    onEditPerson = { nav.navigate("person/${Uri.encode(it)}") },
                )
            }
            composable(Routes.ALL) {
                RecipesScreen(pick = null, onOpen = { nav.navigate(Routes.detail(it)) }, onImport = { nav.navigate(Routes.IMPORT) }, onBack = { nav.popBackStack() })
            }
            composable(Routes.SECTION) { e ->
                val t = SectionTarget(RecipeSection.valueOf(e.arg("section")!!), MealCategory.valueOf(e.arg("kind")!!))
                RecipesScreen(pick = null, onOpen = { nav.navigate(Routes.detail(it)) }, onImport = { nav.navigate(Routes.IMPORT) }, onBack = { nav.popBackStack() }, only = t)
            }
            composable(Routes.PICK) { e ->
                val t = PickTarget(e.arg("date")!!, e.arg("occasion")!!, e.arg("replacing"), e.arg("person"))
                RecipesScreen(pick = t, onOpen = { nav.navigate(Routes.detail(it, t.date, t.occasionId, pick = t)) }, onImport = { nav.navigate(Routes.IMPORT) }, onBack = { nav.popBackStack() })
            }
            composable(Routes.DETAIL) { e ->
                val pickDate = e.arg("pickDate")
                val args = DetailArgs(
                    recipeId = e.arg("id")!!, date = e.arg("date"), occasionId = e.arg("occasion"), entryId = e.arg("entry"),
                    pick = pickDate?.let { PickTarget(it, e.arg("pickOccasion")!!, e.arg("replacing"), e.arg("pickPerson")) },
                )
                RecipeDetailScreen(
                    args,
                    onBack = { nav.popBackStack() },
                    onReview = { nav.navigate(Routes.REVIEW) },
                    onSwap = { nav.navigate(Routes.pick(it)) },
                    onPlanned = { if (e.arg("quick") != null) nav.popBackStack() else nav.goTop(Destination.Week.route) },
                    onAsk = { nav.navigate(Routes.assistant(it)) },
                    onBatch = { nav.navigate(Routes.batch(it)) },
                    onCook = { nav.navigate(Routes.cook(listOf(args.recipeId), from = args.date.takeIf { args.entryId != null })) },
                    onVersion = { id ->
                        // Another version of the dish replaces this screen, keeping the day and meal it was opened for.
                        nav.popBackStack()
                        nav.navigate(Routes.detail(id, args.date, args.occasionId, pick = args.pick))
                    },
                )
            }
            composable(Destination.Lists.route) {
                ShoppingScreen(
                    onAddPrices = { storeName -> nav.navigate(Routes.assistant("Here's a receipt from $storeName. Save its prices.", camera = true)) },
                    onProposals = { nav.navigate(Routes.PROPOSALS) },
                    onReview = { nav.navigate(Routes.REVIEW) },
                )
            }
            composable(Destination.Kitchen.route) {
                KitchenScreen(
                    onSettings = { nav.navigate(Routes.SETTINGS) }, onPrepped = { nav.navigate(Routes.PREPPED) },
                    onWhatToCook = { nav.navigate(Routes.WHAT_TO_COOK) },
                    onInProgress = { nav.navigate(Routes.IN_PROGRESS) }, onBatch = { nav.navigate(Routes.batch(it)) },
                )
            }
            composable(Routes.INBOX) {
                InboxScreen(onBack = { nav.popBackStack() }) { target ->
                    // The screen it lands on takes the target, scrolls to the item and flashes it.
                    FocusBus.request(target)
                    nav.popBackStack()
                    when (target) {
                        is io.github.wellnoted.batchwise.data.Inbox.Target.KitchenItem -> nav.goTop(Destination.Kitchen.route)
                        is io.github.wellnoted.batchwise.data.Inbox.Target.Prepped -> nav.navigate(Routes.PREPPED)
                        is io.github.wellnoted.batchwise.data.Inbox.Target.Batch -> nav.navigate(Routes.batch(target.itemId))
                        is io.github.wellnoted.batchwise.data.Inbox.Target.NameThis -> nav.navigate(Routes.NAME_THIS)
                        is io.github.wellnoted.batchwise.data.Inbox.Target.Proposal -> nav.navigate(Routes.PROPOSALS)
                        is io.github.wellnoted.batchwise.data.Inbox.Target.Calories -> nav.navigate("person/${Uri.encode(target.personId)}")
                        is io.github.wellnoted.batchwise.data.Inbox.Target.Updates -> nav.navigate(SettingsCategory.Updates.route)
                        is io.github.wellnoted.batchwise.data.Inbox.Target.Prep -> Unit // the Notifications screen opens its own sheet
                    }
                }
            }
            composable(Routes.WHAT_TO_COOK) { WhatToCookScreen(onBack = { nav.popBackStack() }, onOpenRecipe = { nav.navigate(Routes.detail(it)) }) }
            composable(Routes.NAME_THIS) { NameThisScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.IN_PROGRESS) { InProgressScreen(onBack = { nav.popBackStack() }, onOpen = { nav.navigate(Routes.batch(it)) }) }
            composable(Routes.BATCH) { e -> BatchDetailScreen(e.arg("id")!!, onBack = { nav.popBackStack() }) }
            composable(Routes.PREPPED) {
                PreppedMealsScreen(onBack = { nav.popBackStack() })
            }
            composable(Routes.SETTINGS) { SettingsScreen(onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(Routes.PREFERENCES) { e -> PreferencesScreen(e.arg("person")!!, onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(SettingsCategory.Household.route) { HouseholdSettingsScreen(onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(SettingsCategory.Recipes.route) { RecipesSettingsScreen(onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(SettingsCategory.Assistants.route) { AssistantsSettingsScreen(onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(SettingsCategory.Display.route) { DisplaySettingsScreen(onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(SettingsCategory.Sync.route) { SyncSettingsScreen(onBack = { nav.popBackStack() }, go = settingsNav) }
            composable(SettingsCategory.Updates.route) { UpdatesScreen(onBack = { nav.popBackStack() }) }
            composable(SettingsCategory.Advanced.route) { AdvancedSettingsScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.WATER) { e -> WaterScreen(e.arg("person"), onBack = { nav.popBackStack() }) }
            composable(Routes.BALANCING) { e ->
                BalancingScreen(
                    e.arg("person"), onBack = { nav.popBackStack() },
                    onWorkOut = { pid ->
                        FocusBus.request(io.github.wellnoted.batchwise.data.Inbox.Target.Calories(pid))
                        nav.navigate("person/${Uri.encode(pid)}")
                    },
                )
            }
            composable(Routes.APPEARANCE) { AppearanceScreen(onBack = { nav.popBackStack() }, onAdvanced = { nav.navigate(Routes.ADVANCED_COLORS) }) }
            composable(Routes.ADVANCED_COLORS) { AdvancedColorsScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.ACCESSIBILITY) { AccessibilityScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.IMPORT) {
                ImportScreen(
                    onBack = { if (!nav.popBackStack()) nav.goTop(Destination.Recipes.route) },
                    onReview = { nav.navigate(Routes.REVIEW) },
                    onBrowse = { nav.goTop(Destination.Recipes.route) },
                )
            }
            composable(Routes.REVIEW) { ReviewScreen(onBack = { nav.popBackStack() }, onFix = { nav.navigate(Routes.FIX_MATCH) }) }
            composable(Routes.FIX_MATCH) { FixMatchScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.ASSISTANT) { e ->
                AssistantScreen(
                    onBack = { nav.popBackStack() }, onSettings = { nav.navigate(Routes.ASSISTANT_SETTINGS) },
                    starter = e.arg("starter"), openCamera = e.arg("camera") != null,
                )
            }
            composable(Routes.ASSISTANT_SETTINGS) { AssistantSettingsScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.PERSON) { e -> PersonScreen(e.arg("id")?.takeIf { it != "new" }, onBack = { nav.popBackStack() }) }
            composable(Routes.HISTORY) { HistoryScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.SYNC) { SyncScreen(onBack = { nav.popBackStack() }, onProposals = { nav.navigate(Routes.PROPOSALS) }) }
            composable(Routes.PROPOSALS) { ProposalsScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.PRODUCTS) { ProductsScreen(onBack = { nav.popBackStack() }) }
        }
       }
      }
    }
}

/** Switches to a top-level tab, keeping each tab's state. */
private fun NavHostController.goTop(route: String) = navigate(route) {
    popUpTo(graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}
