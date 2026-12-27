package io.github.wellnoted.batchwise.screens

import org.junit.Test
import org.robolectric.annotation.Config

/** The main screens, looked at on an ordinary phone, a narrow one, and a narrow one with large text. */
class LayoutTest : ScreenTest() {
    @Test
    fun ordinaryPhone() = everyScreen("ordinary")

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi")
    fun narrowPhone() = everyScreen("narrow")

    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi", fontScale = 1.5f)
    fun largeText() = everyScreen("large-text")

    private fun everyScreen(phone: String) {
        household()
        start()
        tab("Recipes")
        tapIcon("View all, Newest")
        look("$phone-view-all")
        tap("min")
        lookDown("$phone-recipe", pages = 4)
        tapIcon("Back")
        tapIcon("Back")
        tab("Shopping")
        tap("View all ingredients")
        lookDown("$phone-ingredients")
        tapIcon("Back")
        for (tab in listOf("Day", "Week", "Recipes", "Shopping", "Kitchen")) {
            tab(tab)
            lookDown("$phone-$tab")
        }
        tapIcon("You and Settings")
        look("$phone-settings")
        // The row is below the fold on the smaller phones.
        repeat(2) { scroll() }
        tap("Updates")
        look("$phone-updates")
    }

    private fun lookDown(name: String, pages: Int = 2) = (1..pages).forEach { page ->
        if (page > 1) scroll()
        look("$name-$page")
    }
}
