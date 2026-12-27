package io.github.wellnoted.batchwise.screens

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import io.github.wellnoted.batchwise.ui.CreatePlanScreen
import io.github.wellnoted.batchwise.ui.rememberShownDate
import io.github.wellnoted.batchwise.ui.theme.BatchWiseTheme
import org.junit.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a screen keeps when the phone is turned, the app is closed in the background, or the date changes. */
class KeepTest : ScreenTest() {
    @Test
    fun createPlanKeepsItsAnswersAndItsPlan() {
        household(plan = false)
        val restore = StateRestorationTester(rule)
        var closed = false
        var back = {}
        restore.setContent {
            val owner = LocalOnBackPressedDispatcherOwner.current
            back = { owner!!.onBackPressedDispatcher.onBackPressed() }
            BatchWiseTheme { CreatePlanScreen(onClose = { closed = true }, onDone = {}, onEditPerson = {}) }
        }
        fun turn() { restore.emulateSavedInstanceStateRestore(); settle() }
        settle()
        tap("Remove week")
        tap("Add week")
        val days = words().first { "selected" in it }
        tap("selected") // on to meals
        tap("Breakfast")
        val meals = words().first { "selected" in it }
        turn()
        assertTrue(meals in words(), "$meals should still be chosen: ${words()}")

        // The phone's Back goes to the last question instead of closing.
        rule.runOnUiThread { back() }
        settle()
        assertFalse(closed)
        assertTrue(days in words(), "${words()}")

        tap("selected"); tap("selected"); tap("people"); tap("portions"); tap("Work that magic")
        assertTrue("Your plan" in words())
        tap("Remove")
        val plan = words()
        turn()
        assertEquals(plan, words(), "the plan as it was edited, not a new one")
    }

    @Test
    fun aScreenOnTodayFollowsTheDate() {
        var today by mutableStateOf(LocalDate.parse("2026-12-27"))
        var choose: (String) -> Unit = {}
        rule.setContent {
            var shown by rememberShownDate(today)
            choose = { shown = it }
            Text(shown)
        }
        fun shows(date: String) { rule.waitForIdle(); rule.onAllNodes(hasText(date)).onFirst().fetchSemanticsNode() }
        shows("2026-12-27")
        today = today.plusDays(1)
        shows("2026-12-28")
        rule.runOnUiThread { choose("2026-12-20") }
        today = today.plusDays(1)
        shows("2026-12-20")
    }
}
