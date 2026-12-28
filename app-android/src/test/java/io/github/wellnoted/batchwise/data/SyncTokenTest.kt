package io.github.wellnoted.batchwise.data

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncTokenTest {
    private val real = SyncToken.box
    private var opens = 0

    /** Stands in for one phone's keystore: text sealed by another phone doesn't open. */
    private fun phone(name: String) = SyncToken.Box(
        seal = { "$name:" + it.reversed() },
        open = { opens++; require(it.startsWith("$name:")) { "wrong key" }; it.removePrefix("$name:").reversed() },
    )

    private val broken = SyncToken.Box(seal = { error("keystore unavailable") }, open = { error("keystore unavailable") })

    @BeforeTest fun setUp() { SyncToken.box = phone("a") }
    @AfterTest fun tearDown() { SyncToken.box = real }

    private fun Store.savedAnywhere(text: String) =
        listOf("sync_token", "sync_token_sealed").any { meta(it)?.contains(text) == true }

    private fun connected(token: String = "secret-token") = memoryStore().also {
        it.setMeta(SyncClient.META_URL, "http://server")
        SyncToken.set(it, token)
    }

    @Test
    fun theTokenIsNeverStoredAsPlainText() {
        val store = connected()
        assertFalse(store.savedAnywhere("secret-token"))
        assertEquals("secret-token", SyncToken.get(store))
        assertNotNull(SyncClient.configured(store))
    }

    @Test
    fun aTokenFromAnEarlierVersionIsEncryptedAndKeepsWorking() {
        val store = memoryStore()
        store.setMeta(SyncClient.META_TOKEN, "old-token")
        assertEquals("old-token", SyncToken.get(store))
        SyncToken.migrate(store)
        assertFalse(store.savedAnywhere("old-token"))
        assertEquals("old-token", SyncToken.get(store))
        SyncToken.migrate(store)
        assertEquals("old-token", SyncToken.get(store))
    }

    @Test
    fun aFailedMigrationLeavesSyncWorking() {
        val store = memoryStore()
        store.setMeta(SyncClient.META_TOKEN, "old-token")
        SyncToken.box = broken
        assertFailsWith<IllegalStateException> { SyncToken.migrate(store) }
        assertEquals("old-token", SyncToken.get(store))
    }

    @Test
    fun aBackupRestoredOnAnotherPhoneAsksToConnectAgain() {
        val store = connected()
        SyncToken.box = phone("b")
        assertNull(SyncToken.get(store))
        assertTrue(SyncToken.unreadable(store))
        assertNull(SyncClient.configured(store))
        SyncToken.set(store, "new-token")
        assertFalse(SyncToken.unreadable(store))
        assertEquals("new-token", SyncToken.get(store))
    }

    @Test
    fun aKeystoreThatComesBackIsReadAgain() {
        val store = connected()
        SyncToken.box = broken
        assertNull(SyncToken.get(store))
        SyncToken.box = phone("a")
        assertEquals("secret-token", SyncToken.get(store))
    }

    @Test
    fun aTokenThatCantBeEncryptedLeavesTheOldOne() {
        val store = connected()
        SyncToken.box = SyncToken.Box(broken.seal, phone("a").open)
        assertFailsWith<SyncToken.NotSaved> { SyncToken.set(store, "new-token") }
        assertEquals("secret-token", SyncToken.get(store))
        assertFalse(store.savedAnywhere("new-token"))
    }

    @Test
    fun disconnectingForgetsTheToken() {
        val store = connected()
        SyncToken.clear(store)
        assertFalse(SyncToken.isSet(store))
        assertFalse(SyncToken.unreadable(store))
    }

    @Test
    fun theKeystoreIsAskedOnceForATokenThatHasntChanged() {
        val store = connected()
        opens = 0
        repeat(5) { SyncToken.get(store) }
        assertEquals(1, opens)
    }

    @Test
    fun eachHouseholdOnThePhoneHasItsOwn() {
        val (home, moms) = memoryStore() to memoryStore()
        SyncToken.set(home, "home-token"); SyncToken.set(moms, "moms-token")
        repeat(3) { assertEquals("home-token", SyncToken.get(home)); assertEquals("moms-token", SyncToken.get(moms)) }
        assertEquals(2, opens, "each is decrypted once, not every time the other was asked for")
        SyncToken.clear(moms)
        assertNull(SyncToken.get(moms))
        assertEquals("home-token", SyncToken.get(home))
    }
}
