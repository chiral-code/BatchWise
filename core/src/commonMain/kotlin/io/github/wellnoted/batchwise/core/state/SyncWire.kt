package io.github.wellnoted.batchwise.core.state

import io.github.wellnoted.batchwise.core.interchange.BatchWiseDocument
import kotlinx.serialization.Serializable

// Wire types for the sync protocol (docs/SYNC.md), shared by the server and the app.
// Serialise them with classDiscriminator = "kind", like everything else.

@Serializable
data class SyncSnapshot(
    val seq: Long, val library: BatchWiseDocument, val data: HouseholdData,
    /** As in [SyncPosition], for the position [seq]. */
    val firstId: String? = null, val afterId: String? = null,
)

/** Just the recipe photo pointers of the snapshot (recipe id to SHA-256), for a phone to check its photos without fetching the household. */
@Serializable
data class SyncPhotos(val seq: Long, val recipeImages: Map<String, String>, val inventoryImages: Map<String, String> = emptyMap())

@Serializable
data class SyncEvent(val seq: Long, val id: String, val at: String, val actorName: String, val deviceId: String?, val summary: String, val changes: List<Change>)

@Serializable
data class SyncChanges(val events: List<SyncEvent>, val lastSeq: Long)

/**
 * One batch of a device's edits. [parts] says which of the device's own edits it's made of, in order, so a batch sent
 * again (the answer to the first push got lost) isn't applied twice. Older apps leave it out.
 */
@Serializable
data class SyncBatch(val summary: String, val at: String, val changes: List<Change>, val parts: List<SyncPart> = emptyList())

/** One edit inside a [SyncBatch]: its id, made up once by the device, and how many of the batch's changes are its. */
@Serializable
data class SyncPart(val id: String, val changes: Int)

/** Which of these edits ([SyncPart.id]) the server already has. */
@Serializable
data class SyncKnownRequest(val ids: List<String>)

/** The edits the server has, each with the event it's in. */
@Serializable
data class SyncKnown(val known: Map<String, Long>)

/**
 * Where the server's history stands. [firstId] and [afterId] are the ids of its first event and of the event at the
 * position asked about, so a device can tell its position still means the same thing: a server restored from a backup has
 * lost its later events, and another server never had them. Null when there's no such event, or from an older server.
 */
@Serializable
data class SyncPosition(val lastSeq: Long? = null, val firstId: String? = null, val afterId: String? = null)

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
     * Records whose change was left out because the server's is newer, while the rest of the batch applied. The batch has
     * its own entry in [SyncPushResult.applied], so [winner] is "device": older apps count on that to line the two up.
     */
    val leftOut: List<String> = emptyList(),
    /**
     * The server's version of everything the changes it didn't apply had touched, as whole records: the device has
     * already made them and has to take all of each back, not just the records that conflicted.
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
