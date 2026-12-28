package io.github.wellnoted.batchwise.screens

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import io.github.wellnoted.batchwise.AppContainer
import io.github.wellnoted.batchwise.container
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.StockLevel
import io.github.wellnoted.batchwise.core.household.StorageArea
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.interchange.OnConflict
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.planning.PlanRequest
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import io.github.wellnoted.batchwise.data.FirstRun
import io.github.wellnoted.batchwise.data.FirstRunStatus
import io.github.wellnoted.batchwise.data.PlanGenerator
import io.github.wellnoted.batchwise.data.RecipeTransfer
import io.github.wellnoted.batchwise.data.SyncToken
import io.github.wellnoted.batchwise.data.ThisPhone
import io.github.wellnoted.batchwise.ui.BatchWiseApp
import io.github.wellnoted.batchwise.ui.Dates
import io.github.wellnoted.batchwise.ui.theme.BatchWiseTheme
import org.junit.After
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import kotlin.test.fail

/**
 * Runs the whole app on the JVM with its real layout and fonts, over a small household. [look] saves a picture of
 * the screen to build/reports/screens, and the test fails at the end if any screen it looked at had words that
 * were broken, cut off or outside the screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
abstract class ScreenTest {
    @get:Rule
    val rule = createComposeRule()

    /** Robolectric has no Android keystore to encrypt server tokens with. */
    @org.junit.Before
    fun keystore() { SyncToken.box = SyncToken.Box({ "sealed:$it" }, { it.removePrefix("sealed:") }) }

    protected val c: AppContainer get() = ApplicationProvider.getApplicationContext<Context>().container
    protected val today: LocalDate = LocalDate.now()

    /** Two people, the starter recipes, a kitchen with an area of its own, and, with [plan], meals for this week and the next. */
    protected fun household(plan: Boolean = true) {
        val s = c.store
        FirstRun.record(s, FirstRunStatus.FINISHED)
        s.commit("Set up household", listOf(
            Change.UpsertPerson(Person("p1", "Sam", kcalOverride = 2300.0)),
            Change.UpsertPerson(Person("p2", "Alex", kcalOverride = 1800.0)),
        ))
        ThisPhone.set(s, "p1")
        val recipes = RecipeTransfer.preview(s, sample("starter-recipes.batchwise.json").readText())
        RecipeTransfer.import(s, c.catalog, c.matching, recipes, c.imagesDir, OnConflict.entries.first())
        s.commit("Fill the kitchen", listOf(
            Change.UpsertStorageArea(StorageArea("garage", "Garage freezer", StorageLocation.FREEZER)),
            stock("milk", "Whole milk", StorageLocation.FRIDGE, days = 1),
            stock("eggs", "Eggs", StorageLocation.FRIDGE, n = 9.0),
            stock("spinach", "Baby spinach", StorageLocation.FRIDGE, days = 0),
            stock("peas", "Frozen peas", StorageLocation.FREEZER, n = 2.0),
            stock("chicken", "Chicken thighs", StorageLocation.FREEZER, area = "garage", n = 3.0),
            stock("rice", "White rice", StorageLocation.PANTRY),
            stock("oil", "Extra virgin olive oil", StorageLocation.PANTRY, level = StockLevel.LOW),
        ))
        if (!plan) return
        val meals = listOf("breakfast", "lunch", "dinner")
        val monday = Dates.monday(today)
        val days = (0L..13L).map { monday.plusDays(it).toString() }
        PlanGenerator.save(s, PlanGenerator.generate(
            s, c.catalog, PlanRequest(days, meals, mapOf("p1" to meals, "p2" to meals), portionsPerCook = 3, seed = 4, useInventory = false), today.toString(),
        ))
    }

    private fun stock(id: String, name: String, at: StorageLocation, area: String? = null, n: Double = 1.0, days: Long? = null, level: StockLevel = StockLevel.IN_STOCK) =
        Change.UpsertInventoryItem(InventoryItem(
            id, name, quantity = Quantity(n, MeasureUnit.ITEM), location = at, areaId = area, level = level,
            added = today.minusDays(3).toString(), expires = days?.let { today.plusDays(it).toString() },
        ))

    /** A file in the repository's samples folder, wherever the tests are run from. */
    private fun sample(name: String): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "samples/$name") }.first { it.exists() }

    protected fun start() {
        rule.setContent { BatchWiseTheme { BatchWiseApp() } }
        rule.waitUntil(LOAD_MS) { Thread.sleep(20); rule.onAllNodesWithText("Kitchen").fetchSemanticsNodes().isNotEmpty() }
        settle()
    }

    /** Screens load off the main thread, which Compose doesn't wait for: waits until nothing is loading and the words stop changing. */
    protected fun settle() {
        val end = System.currentTimeMillis() + LOAD_MS
        var before: List<String>? = null
        var same = 0
        while (same < 3) {
            check(System.currentTimeMillis() < end) { "the screen kept changing" }
            Thread.sleep(100)
            rule.waitForIdle()
            val now = words()
            val loading = rule.onAllNodes(LOADING).fetchSemanticsNodes().isNotEmpty()
            same = if (!loading && now == before) same + 1 else 0
            before = now
        }
    }

    /** Every piece of text showing, on the screen and in any dialog over it. */
    protected fun words(): List<String> = rule.onAllNodes(HAS_TEXT, useUnmergedTree = true).fetchSemanticsNodes().flatMap(::textOf)

    protected fun tab(label: String) { rule.onAllNodes(hasText(label) and hasClickAction()).onLast().performClick(); settle() }
    protected fun tap(text: String) { click(hasText(text, substring = true) and hasClickAction()) }
    protected fun tapIcon(description: String) { click(hasContentDescription(description, substring = true)) }

    /** Clicks the first match that can be seen: a list keeps rows that have just scrolled out of view. */
    protected fun click(what: SemanticsMatcher) {
        val all = rule.onAllNodes(what)
        val seen = all.fetchSemanticsNodes().indices.firstOrNull { all[it].isDisplayed() }
            ?: throw AssertionError("Nothing on the screen where ${what.description}. The screen says: ${words()}")
        all[seen].performClick()
        settle()
    }

    protected fun scroll() {
        rule.onAllNodes(isRoot()).onFirst().performTouchInput { swipe(Offset(centerX, height * 0.8f), Offset(centerX, height * 0.25f), 600) }
        settle()
    }

    private val misfits = mutableListOf<String>()

    @After
    fun everyLookFits() {
        if (misfits.isNotEmpty()) fail("Words don't fit on ${misfits.size} screens:\n" + misfits.joinToString("\n"))
    }

    /** Saves a picture of the screen as [name] and notes any words that don't fit. */
    protected fun look(name: String) {
        val root = rule.onAllNodes(isRoot()).onFirst()
        val file = File("build/reports/screens/${javaClass.simpleName}/$name.png")
        file.parentFile.mkdirs()
        file.outputStream().use { root.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        val problems = layoutProblems(rule.onAllNodes(HAS_TEXT, useUnmergedTree = true).fetchSemanticsNodes())
        if (problems.isNotEmpty()) misfits += "${file.path}\n" + problems.joinToString("\n") { "  $it" }
    }

    protected companion object {
        const val LOAD_MS = 60_000L
        private val HAS_TEXT = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        private val LOADING = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
    }
}

private fun textOf(n: SemanticsNode): List<String> = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

private fun SemanticsNode.ancestors() = generateSequence(parent) { it.parent }

/** What a person would see wrong with how [texts] are laid out, one line each. */
internal fun layoutProblems(texts: List<SemanticsNode>): List<String> = texts.filter { it.layoutInfo.isPlaced }.flatMap { n ->
    val text = textOf(n).joinToString(" ")
    if (text.isBlank()) return@flatMap emptyList()
    val layout = mutableListOf<TextLayoutResult>().also { n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(it) }.firstOrNull()
    buildList {
        if (n.size.width == 0) add("no room for \"$text\"")
        if (layout != null) {
            val s = layout.layoutInput.text.text
            val broken = (0 until layout.lineCount - 1).map { layout.getLineEnd(it) }.any { it in 1 until s.length && s[it - 1].isLetterOrDigit() && s[it].isLetterOrDigit() }
            if (broken) add("a word is broken across lines in \"$text\"")
            if (layout.isCut() && n.isLabel()) add("the label \"$text\" is cut off")
        }
        // A row that scrolls sideways may run past the edge.
        val scrolls = n.ancestors().any { it.config.contains(SemanticsProperties.HorizontalScrollAxisRange) }
        val x = n.positionInRoot.x
        val width = n.ancestors().last().size.width
        if (!scrolls && (x < -1 || x + n.size.width > width + 1)) add("\"$text\" runs past the side of the screen")
    }
}

/** Whether some of the text is missing: a line shortened with "…", or half a letter or more outside its space. */
private fun TextLayoutResult.isCut(): Boolean {
    val last = lineCount - 1
    val half = (getLineBottom(last) - getLineTop(last)) / 2
    return (0..last).any { isLineEllipsized(it) || getLineRight(it) - getLineLeft(it) - size.width > half } || getLineBottom(last) - size.height > half
}

/** The only words on a button, tab or chip. A title that ends in "…" on a card with other lines is meant to. */
private fun SemanticsNode.isLabel(): Boolean {
    val control = ancestors().firstOrNull { it.config.getOrNull(SemanticsProperties.Role) in CONTROLS } ?: return false
    fun count(n: SemanticsNode): Int = (if (textOf(n).isEmpty()) 0 else 1) + n.children.sumOf(::count)
    return count(control) == 1
}

private val CONTROLS = setOf(Role.Button, Role.Tab, Role.Checkbox, Role.RadioButton, Role.Switch)
