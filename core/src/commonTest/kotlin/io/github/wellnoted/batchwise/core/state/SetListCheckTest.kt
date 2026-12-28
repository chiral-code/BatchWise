package io.github.wellnoted.batchwise.core.state

import io.github.wellnoted.batchwise.core.cart.CartPushes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class SetListCheckTest {
    private val week = CartPushes.listKey("2026-10-05", "2026-10-11")
    private val next = CartPushes.listKey("2026-10-12", "2026-10-18")
    private fun Snapshot.after(vararg c: Change) = c.fold(this) { s, x -> x.apply(s) }

    @Test
    fun checksBelongToTheirListAndUndoTakesBackOnlyWhatChanged() {
        val one = Snapshot().after(Change.SetListCheck(week, listOf("milk")))
        assertEquals(mapOf(week to setOf("milk")), one.data.listChecks)

        // Milk was already checked, so undoing this leaves it checked.
        val more = Change.SetListCheck(week, listOf("milk", "eggs"))
        val two = one.after(more)
        assertEquals(setOf("milk", "eggs"), two.data.listChecks[week])
        assertEquals(one, more.inverse(one).fold(two) { s, c -> c.apply(s) })
        assertEquals(emptyList(), more.inverse(two), "nothing changed, so there's nothing to take back")

        val other = two.after(Change.SetListCheck(next, listOf("milk")))
        val off = Change.SetListCheck(week, listOf("milk", "eggs"), checked = false)
        assertEquals(mapOf(next to setOf("milk")), other.after(off).data.listChecks, "a list with nothing checked isn't kept")
        assertEquals(other, off.inverse(other).fold(other.after(off)) { s, c -> c.apply(s) })
    }

    @Test
    fun twoPeopleCheckingThingsOffMerge() {
        val mine = Change.SetListCheck(week, listOf("milk"))
        val theirs = Change.SetListCheck(week, listOf("eggs", "milk"))
        assertTrue(mine.mergeable)
        assertEquals(Snapshot().after(mine, theirs), Snapshot().after(theirs, mine))
        assertEquals(setOf("check:$week:eggs", "check:$week:milk"), theirs.keys(Snapshot()))
        assertTrue(Change.SetListCheck.isOnly(theirs.keys(Snapshot())))
        assertFalse(Change.SetListCheck.isOnly(theirs.keys(Snapshot()) + "extra:x1"))
        assertFalse(Change.SetListCheck.isOnly(emptyList()))
    }

    @Test
    fun olderVersionsSeeNoFieldUntilSomethingIsChecked() {
        val json = Json { classDiscriminator = "kind"; encodeDefaults = true }
        assertFalse("listChecks" in json.encodeToString(HouseholdData.serializer(), HouseholdData()))
        val data = Snapshot().after(Change.SetListCheck(week, listOf("milk"))).data
        assertEquals(data, json.decodeFromString(HouseholdData.serializer(), json.encodeToString(HouseholdData.serializer(), data)))
        assertEquals(emptyMap(), json.decodeFromString(HouseholdData.serializer(), "{}").listChecks)
        val c: Change = Change.SetListCheck(week, listOf("milk"), checked = false)
        assertEquals(c, json.decodeFromString(Change.serializer(), json.encodeToString(Change.serializer(), c)))
        assertFailsWith<IllegalArgumentException> { Change.SetListCheck(week, emptyList()) }
    }
}
