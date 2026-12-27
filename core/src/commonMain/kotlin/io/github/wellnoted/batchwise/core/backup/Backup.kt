package io.github.wellnoted.batchwise.core.backup

import io.github.wellnoted.batchwise.core.interchange.BatchWiseJson
import io.github.wellnoted.batchwise.core.interchange.UnsupportedDocumentException
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * What a backup file says about itself: its `backup.json`. The file is a zip
 * with the whole household in it (docs/FORMAT.md, "Backup files"), and is the
 * same whether a server or a phone made it.
 */
@Serializable
data class BackupInfo(
    val format: String = FORMAT,
    val version: Int = VERSION,
    /** When it was made, as an ISO instant. */
    val createdAt: String,
    /** "server" or "phone". */
    val source: String,
    /** Why it was made: [DOWNLOAD], [DAILY] or [BEFORE_RESTORE]. */
    val reason: String = DOWNLOAD,
    val recipes: Int = 0,
    val foods: Int = 0,
    val people: Int = 0,
    val meals: Int = 0,
    val inventory: Int = 0,
    /** How many photos the household's records name. */
    val photos: Int = 0,
    /** How many of them are in this file. The server's own daily backups have none: the server keeps every photo beside them. */
    val photosInFile: Int = 0,
    /** The server's newest change when it was made, to tell whether anything has happened since. */
    val event: String? = null,
) {
    companion object {
        const val FORMAT = "batchwise-backup"
        const val VERSION = 1

        const val DOWNLOAD = "download"
        const val DAILY = "daily"
        const val BEFORE_RESTORE = "before-restore"

        fun of(s: Snapshot, createdAt: String, source: String, reason: String = DOWNLOAD, photosInFile: Int = 0, event: String? = null) = BackupInfo(
            createdAt = createdAt, source = source, reason = reason,
            recipes = s.library.recipes.size, foods = s.library.foods.size, people = s.data.household.people.size,
            meals = s.data.plan.size, inventory = s.data.inventory.size,
            photos = Backups.photosOf(s).size, photosInFile = photosInFile, event = event,
        )
    }
}

/** What only one phone keeps, in a backup that phone made. */
@Serializable
data class PhoneData(
    val favorites: List<String> = emptyList(),
    /** Recipes that are another size of the same recipe, hidden while browsing: each one's id to the one shown. */
    val variants: Map<String, String> = emptyMap(),
    /** The person's own shopping list, apart from any household's. Null in a backup from before there was one, which leaves the phone's as it is. */
    val myList: List<MyListItem>? = null,
)

/** Something on a person's own shopping list, which stays on their phone. */
@Serializable
data class MyListItem(val id: String, val name: String, val checked: Boolean = false)

/** The names and the JSON of a backup's parts. Reading and writing the zip itself is `BackupZip`, for the JVM. */
object Backups {
    const val INFO = "backup.json"
    const val LIBRARY = "library.json"
    const val HOUSEHOLD = "household.json"
    const val PHONE = "phone.json"
    const val IMAGES = "images/"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
        classDiscriminator = "kind"
    }

    /** Every photo [s] names, once each. */
    fun photosOf(s: Snapshot): Set<String> = (s.data.recipeImages.values + s.data.inventoryImages.values).toSet()

    fun encode(info: BackupInfo): String = json.encodeToString(BackupInfo.serializer(), info)

    fun encodeLibrary(s: Snapshot): String = BatchWiseJson.encode(s.library)

    /** What was already sent to store carts is left out: it's about those carts, not the household. */
    fun encodeHousehold(s: Snapshot): String = json.encodeToString(HouseholdData.serializer(), s.data.copy(cartPushes = emptyList()))

    fun encode(phone: PhoneData): String = json.encodeToString(PhoneData.serializer(), phone)

    fun decodeInfo(text: String): BackupInfo {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { throw UnsupportedDocumentException(NOT_A_BACKUP) }
        if (root["format"]?.jsonPrimitive?.content != BackupInfo.FORMAT) throw UnsupportedDocumentException(NOT_A_BACKUP)
        val version = root["version"]?.jsonPrimitive?.intOrNull ?: throw UnsupportedDocumentException(NOT_A_BACKUP)
        if (version > BackupInfo.VERSION) throw UnsupportedDocumentException("This backup was made by a newer version of BatchWise. Update BatchWise, then restore it.")
        return json.decodeFromJsonElement(BackupInfo.serializer(), root)
    }

    fun decode(library: String, household: String): Snapshot =
        Snapshot(BatchWiseJson.decode(library), json.decodeFromString(HouseholdData.serializer(), household).copy(cartPushes = emptyList()))

    fun decodePhone(text: String): PhoneData = json.decodeFromString(PhoneData.serializer(), text)

    const val NOT_A_BACKUP = "This isn't a BatchWise backup file."
}

// ---- What the server's /api/backups answers, shared with the phone and the browser ----

/** A backup the server keeps. */
@Serializable
data class BackupEntry(val id: String, val info: BackupInfo, val bytes: Long)

/** A backup ready to be restored: what's in it, and what restoring it would do. [id] names it to `POST /api/backups/{id}/restore`. */
@Serializable
data class BackupOffer(val id: String, val info: BackupInfo, val preview: RestorePreview)

/** What a restore did. [auditId] is its entry in the history, to undo it, or null when there was nothing to change. */
@Serializable
data class RestoreDone(val auditId: String? = null, val seq: Long? = null, val changes: Int = 0, val photosAdded: Int = 0, val photosMissing: Int = 0)
