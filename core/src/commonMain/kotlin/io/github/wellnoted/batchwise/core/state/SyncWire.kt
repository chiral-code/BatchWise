package io.github.wellnoted.batchwise.core.state

import io.github.wellnoted.batchwise.core.interchange.BatchWiseDocument
import kotlinx.serialization.Serializable

// Wire types for the sync protocol (docs/SYNC.md), shared by the server and the app.
// Serialise them with classDiscriminator = "kind", like everything else.

@Serializable
data class SyncSnapshot(val seq: Long, val library: BatchWiseDocument, val data: HouseholdData)

/** Just the recipe photo pointers of the snapshot (recipe id to SHA-256), for a phone to check its photos without fetching the household. */
@Serializable
data class SyncPhotos(val seq: Long, val recipeImages: Map<String, String>, val inventoryImages: Map<String, String> = emptyMap())

@Serializable
data class SyncEvent(val seq: Long, val id: String, val at: String, val actorName: String, val deviceId: String?, val summary: String, val changes: List<Change>)

@Serializable
data class SyncChanges(val events: List<SyncEvent>, val lastSeq: Long)

@Serializable
data class SyncBatch(
    val summary: String, val at: String, val changes: List<Change>,
    /**
     * The device's own edits this batch is made of, in order, so the server can tell which it already
     * has when a push is sent again because its answer got lost. Empty from app versions before this existed.
     */
    val parts: List<SyncPart> = emptyList(),
)

/** One edit made on a device: an [id] it never uses for another edit, and how many of the batch's changes are its. */
@Serializable
data class SyncPart(val id: String, val changes: Int)

@Serializable
data class SyncPush(val deviceId: String, val baseSeq: Long, val batches: List<SyncBatch>)

@Serializable
data class SyncConflict(
    val batch: Int,
    val summary: String,
    val keys: List<String>,
    /** "server" means the device's batch was skipped. "device" means it applied over the newer-looking server change. */
    val winner: String,
    val serverEvents: List<String>,
    /**
     * For a skipped batch, the server's version of everything it touched, as whole records: the device has
     * already made the change and has to take all of it back, not just the part that conflicted.
     */
    val restore: List<Change> = emptyList(),
)

@Serializable
data class SyncPushResult(val applied: List<Long>, val conflicts: List<SyncConflict>, val lastSeq: Long)

/** A proposal without its full payload, for the app's approval screen. */
@Serializable
data class ProposalView(
    val id: String,
    val actorName: String,
    val summary: String,
    /** "pending", "approved" or "rejected". */
    val status: String,
    val createdAt: String,
    val decidedAt: String?,
    val decidedBy: String?,
    /** Readable descriptions of the changes, capped at 50 lines. */
    val changes: List<String>,
)
