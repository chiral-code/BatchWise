package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.agent.Secrets

/**
 * The token this phone signs in to its server with, encrypted with a key that never leaves the phone,
 * as API keys are. Android's backup copies the database, so a token in plain text would go with it.
 */
object SyncToken {
    private const val META_SEALED = "sync_token_sealed"

    /** Encrypted tokens and what they say, one for each household on this phone: the keystore is slow, and every edit asks for the token. */
    private val opened = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Encrypts and decrypts. Tests swap it, because the Android keystore only exists on a phone. */
    internal class Box(val seal: (String) -> String, val open: (String) -> String)

    internal var box = Box(Secrets::encrypt, Secrets::decrypt)
        set(value) { field = value; opened.clear() }

    /** The phone couldn't encrypt the token, so nothing was saved. */
    class NotSaved(cause: Throwable) : IllegalStateException("This phone couldn't store the server token securely, so it wasn't saved. Restart the phone and try again.", cause)

    /** The token, or null when there is none or this phone can't read it ([unreadable]). */
    fun get(store: Store): String? {
        val sealed = store.meta(META_SEALED)?.takeIf { it.isNotBlank() } ?: return legacy(store)
        opened[sealed]?.let { return it }
        // A failure isn't remembered: the keystore can also be briefly unavailable.
        return runCatching { box.open(sealed) }.getOrNull()?.takeIf { it.isNotBlank() }?.also { opened[sealed] = it }
    }

    fun isSet(store: Store): Boolean = get(store) != null

    /** A token is saved but can't be decrypted. That is so after a backup is restored on another phone, whose keystore has a different key. */
    fun unreadable(store: Store): Boolean = !store.meta(META_SEALED).isNullOrBlank() && get(store) == null

    /** Throws [NotSaved], leaving the old token in place, when it can't be encrypted. */
    @Synchronized
    fun set(store: Store, token: String) {
        val sealed = try { box.seal(token) } catch (e: Exception) { throw NotSaved(e) }
        store.setMeta(META_SEALED, sealed)
        store.setMeta(SyncClient.META_TOKEN, "")
    }

    @Synchronized
    fun clear(store: Store) {
        store.setMeta(SyncClient.META_TOKEN, "")
        store.meta(META_SEALED)?.let(opened::remove)
        store.setMeta(META_SEALED, "")
    }

    /** Encrypts a token saved by an earlier version. If that fails, the token stays as it was, so sync goes on, and the next start tries again. */
    @Synchronized
    fun migrate(store: Store) {
        val plain = legacy(store) ?: return
        if (store.meta(META_SEALED).isNullOrBlank()) {
            val sealed = box.seal(plain)
            check(box.open(sealed) == plain) { "the encrypted token didn't read back" }
            store.setMeta(META_SEALED, sealed)
        }
        store.setMeta(SyncClient.META_TOKEN, "")
    }

    private fun legacy(store: Store) = store.meta(SyncClient.META_TOKEN)?.takeIf { it.isNotBlank() }
}
