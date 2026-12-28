package io.github.wellnoted.batchwise.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.time.Instant
import java.util.UUID

/** Another household whose shopping list this phone shows beside its own, with a copy of that household in a store of its own. */
class OtherHousehold(val id: String, val name: String, val store: Store, val catalog: AppCatalog)

/**
 * The households this phone belongs to besides its main one, for their shopping lists only. Each has its own
 * database, server address and token, so nothing of one household reaches another. The list of them is kept in
 * the main store's meta, which changing the main server or restoring a backup leaves alone.
 */
class OtherHouseholds(
    private val main: Store,
    private val usda: UsdaDatabase?,
    private val open: (id: String) -> Store,
    private val delete: (id: String) -> Unit,
) {
    @Serializable
    private data class Entry(val id: String, val name: String)

    private val _all = MutableStateFlow(entries().map(::opened))
    val all: StateFlow<List<OtherHousehold>> = _all.asStateFlow()

    /** Called after an edit to one of their lists, e.g. to schedule a sync. */
    @Volatile var onCommit: (() -> Unit)? = null

    private fun entries(): List<Entry> = main.meta(META)?.takeIf { it.isNotBlank() }?.let { AppJson.decodeFromString(ENTRIES, it) }.orEmpty()

    private fun opened(e: Entry, store: Store = open(e.id)): OtherHousehold {
        store.onCommit = { onCommit?.invoke() }
        return OtherHousehold(e.id, e.name, store, AppCatalog(store, usda))
    }

    private fun save(list: List<OtherHousehold>) {
        main.setMeta(META, AppJson.encodeToString(ENTRIES, list.map { Entry(it.id, it.name) }))
        _all.value = list
    }

    fun on(serverUrl: String): OtherHousehold? = _all.value.firstOrNull { it.store.meta(SyncClient.META_URL)?.trimEnd('/') == serverUrl.trimEnd('/') }

    /**
     * Joins the household [link] is for, keeping the phone's main one as it is. Joining one it's already in renews the
     * phone's access to it. The first sync, which copies the household here, is still to come.
     */
    @Synchronized
    fun join(link: PairingLink, deviceName: String, name: String? = null): OtherHousehold {
        val known = on(link.serverUrl)
        val id = known?.id ?: UUID.randomUUID().toString().take(8)
        val store = known?.store ?: open(id)
        val paired = try {
            Pairing.redeem(store, link, deviceName)
        } catch (e: Exception) {
            if (known == null) delete(id)
            throw e
        }
        val called = name?.trim()?.ifEmpty { null } ?: known?.name ?: paired.serverName
        val joined = if (known != null) OtherHousehold(id, called, store, known.catalog) else opened(Entry(id, called), store)
        save(_all.value.filterNot { it.id == id } + joined)
        return joined
    }

    /** What this phone calls it. */
    @Synchronized
    fun rename(id: String, name: String) = save(_all.value.map { if (it.id == id) OtherHousehold(id, name.trim(), it.store, it.catalog) else it })

    /** Takes the household off this phone, with everything of it here, and tells its server to forget the phone if it can be reached. */
    @Synchronized
    fun leave(id: String) {
        val gone = _all.value.firstOrNull { it.id == id } ?: return
        save(_all.value - gone)
        runCatching { client(gone, readTimeoutMs = 10_000)?.signOut() }
        delete(id)
    }

    /** Without a photo folder: the one on this phone holds the main household's photos, which are not for this server. */
    private fun client(h: OtherHousehold, readTimeoutMs: Int = 120_000) = SyncClient.configured(h.store, readTimeoutMs, imagesDir = null)

    /** Sends and fetches one household's records, and notes how it went. Null when it's no longer on this phone. */
    fun sync(h: OtherHousehold): SyncReport? {
        val client = client(h) ?: return null
        val report = runCatching { client.syncRecords() }.getOrElse { SyncReport(Instant.now().toString(), error = it.message ?: it::class.simpleName) }
        note(h.store, report)
        return report
    }

    companion object {
        private const val META = "other_households"
        private val ENTRIES = ListSerializer(Entry.serializer())
        const val META_SYNCED_AT = "records_synced_at"
        const val META_SYNC_ERROR = "records_sync_error"

        /** Keeps when the records were last up to date, and what went wrong since. Writes only what changed, since a list on screen reloads on a write. */
        fun note(store: Store, report: SyncReport) {
            val error = report.error.orEmpty()
            if (store.meta(META_SYNC_ERROR).orEmpty() != error) store.setMeta(META_SYNC_ERROR, error)
            if (report.error == null && (store.meta(META_SYNCED_AT)?.let { Instant.parse(it).plusSeconds(60).isBefore(Instant.now()) } != false)) {
                store.setMeta(META_SYNCED_AT, report.at)
            }
        }

        fun lastSynced(store: Store): Instant? = store.meta(META_SYNCED_AT)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        fun lastError(store: Store): String? = store.meta(META_SYNC_ERROR)?.takeIf { it.isNotBlank() }
    }
}
