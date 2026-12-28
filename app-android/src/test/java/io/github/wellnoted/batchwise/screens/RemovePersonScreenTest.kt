package io.github.wellnoted.batchwise.screens

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RemovePersonScreenTest : ScreenTest() {
    @Test
    fun someoneIsRemovedFromTheirPageInSettingsAndUndoBringsThemBack() {
        household()
        start()
        tapIcon("You and Settings")
        tap("Household")
        tap("Alex")
        val button = rule.onAllNodes(hasText("Remove from household") and hasClickAction()).onFirst()
        button.performScrollTo()
        settle()
        button.performClick()
        settle()
        assertTrue(words().any { "Alex comes off the household" in it }, "${words()}")
        assertEquals(2, c.store.household()!!.people.size, "nothing goes before it's confirmed")
        click(hasText("Remove") and hasClickAction())
        assertEquals(listOf("Sam"), c.store.household()!!.people.map { it.name })
        assertTrue(c.store.planEntries(today.toString(), today.plusDays(30).toString()).none { e -> e.attendees.any { it.personId == "p2" } })
        look("household-after")
        tap("Undo")
        assertEquals(setOf("Sam", "Alex"), c.store.household()!!.people.map { it.name }.toSet())
    }
}
