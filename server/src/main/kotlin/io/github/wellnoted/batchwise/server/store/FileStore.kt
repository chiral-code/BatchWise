package io.github.wellnoted.batchwise.server.store

import io.github.wellnoted.batchwise.core.interchange.BatchWiseDocument
import io.github.wellnoted.batchwise.core.interchange.BatchWiseJson
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.server.CalendarFeed
import io.github.wellnoted.batchwise.server.auth.BrowserLogin
import io.github.wellnoted.batchwise.server.auth.OAuthState
import io.github.wellnoted.batchwise.server.auth.PairingCode
import io.github.wellnoted.batchwise.server.auth.TokenRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Plain JSON files in one data directory:
 *
 * - `library.json`: recipes, foods and substitutions, in BatchWise format
 * - `household.json`: people, plan, inventory and matches
 * - `proposals.json`: agent changes awaiting approval
 * - `tokens.json`: hashed access tokens
 * - `pairing.json`: hashed one-time pairing codes
 * - `oauth.json`: OAuth clients, hashed approval and authorization codes, and refresh tokens
 * - `browser-logins.json`: browsers waiting for a phone (or the CLI) to approve their sign-in
 * - `calendar-feeds.json`: subscribed calendar links, with their secrets hashed
 * - `audit.jsonl`: an append-only, numbered change log, which is also the undo record and the sync feed,
 *   with older events moved to `audit-archive/` ([AuditLog])
 *
 * Writes are serialised by a lock on the folder ([FolderLock]), which the command line takes too, and land atomically (temp file, flushed to disk, then a rename),
 * so a crash never leaves a half-written file. That's enough for one household.
 *
 * A change touches several files, and either all of it survives a crash or none does. The new files are
 * first written beside the old ones (`household.json.next.<first event>.<last event>`), then the events
 * go into the log, then the new files take the old ones' names. The log decides: [recover], at the next
 * start, finishes the renames when the last event made it into the log, and otherwise clears up.
 *
 * [step] is called before each write, for tests that stop at one.
 */
class FileStore(private val dir: Path, private val step: (String) -> Unit = {}) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true; explicitNulls = false; classDiscriminator = "kind" }
    private val lock by lazy { FolderLock.of(dir) }

    private val libraryFile = dir.resolve("library.json")
    private val dataFile = dir.resolve("household.json")
    private val tokensFile = dir.resolve("tokens.json")
    private val proposalsFile = dir.resolve("proposals.json")
    private val pairingFile = dir.resolve("pairing.json")
    private val oauthFile = dir.resolve("oauth.json")
    private val browserLoginsFile = dir.resolve("browser-logins.json")
    private val calendarFeedsFile = dir.resolve("calendar-feeds.json")
    private val audit = AuditLog(dir)

    @Volatile
    var snapshot: Snapshot
        private set

    @Volatile
    private var tokensCache: List<TokenRecord> = emptyList()

    @Volatile
    private var tokensStamp: Long = -1

    /**
     * Access tokens. Reloaded when `tokens.json` changes on disk, so tokens
     * created with the CLI work without restarting the server.
     */
    val tokens: List<TokenRecord>
        get() {
            val stamp = stamp(tokensFile)
            if (stamp != tokensStamp) {
                tokensCache = read(tokensFile, ListSerializer(TokenRecord.serializer())) ?: emptyList()
                tokensStamp = stamp
            }
            return tokensCache
        }

    /** Straight from the file, for changing them: [tokens] could miss a write in the same millisecond. */
    private fun tokensNow(): List<TokenRecord> = read(tokensFile, ListSerializer(TokenRecord.serializer())) ?: emptyList()

    /** Pairing codes, read fresh each time because the CLI writes them too. */
    val pairingCodes: List<PairingCode>
        get() = read(pairingFile, ListSerializer(PairingCode.serializer())) ?: emptyList()

    /** OAuth state, read fresh each time because the CLI writes approval codes and revokes clients. */
    val oauth: OAuthState
        get() = read(oauthFile, OAuthState.serializer()) ?: OAuthState()

    /** Browser sign-ins in progress, read fresh each time because the CLI can approve them. */
    val browserLogins: List<BrowserLogin>
        get() = read(browserLoginsFile, ListSerializer(BrowserLogin.serializer())) ?: emptyList()

    /** Calendar feeds, read fresh each time: there are few, and calendar apps poll rarely. */
    val calendarFeeds: List<CalendarFeed>
        get() = read(calendarFeedsFile, ListSerializer(CalendarFeed.serializer())) ?: emptyList()

    private suspend fun <T> locked(block: () -> T): T = lock.withLock(block)

    suspend fun <T> updateCalendarFeeds(block: (List<CalendarFeed>) -> Pair<List<CalendarFeed>, T>): T = locked {
        val (next, result) = block(calendarFeeds)
        writeAtomic(calendarFeedsFile, json.encodeToString(ListSerializer(CalendarFeed.serializer()), next))
        result
    }

    @Volatile
    var proposals: List<Proposal>
        private set

    /** New files of a logged change that couldn't take the old ones' names yet, and those names. Nearly always empty. */
    private var unmoved: List<Pair<Path, Path>> = emptyList()

    init {
        Files.createDirectories(dir)
        // The backup command opens the folder beside a running server, which mustn't be halfway through replacing the files.
        snapshot = runBlocking { locked { readSnapshot() } }
        proposals = read(proposalsFile, ListSerializer(Proposal.serializer())) ?: emptyList()
    }

    /**
     * Finishes or clears up a change that a crash interrupted, and says what it did, or null when there
     * was none. Only the server runs this, at start, before anything else reads or writes.
     */
    fun recover(): String? {
        val left = Files.list(dir).use { files -> files.toList() }.mapNotNull { p -> NEXT.matchEntire(p.fileName.toString())?.let { p to it.groupValues } }
        if (left.isEmpty()) return null
        val log = audit.entries
        val done = left.filter { (_, m) -> log.lastOrNull()?.id == m[3] }
        for ((next, m) in left - done.toSet()) {
            // Part of a group of events: nobody was told of them, and their data was never put in place. Events that others follow stay.
            if (log.none { it.id == m[3] } && audit.entries.any { it.id == m[2] }) audit.dropFrom(m[2])
            Files.delete(next)
        }
        if (done.isEmpty()) return "Cleared up a change that was interrupted before it was saved."
        done.forEach { (next, m) -> move(next, dir.resolve(m[1])) }
        load()
        return "Finished saving a change that was interrupted: ${log.last().summary}"
    }

    private fun load() {
        snapshot = readSnapshot()
        proposals = read(proposalsFile, ListSerializer(Proposal.serializer())) ?: emptyList()
    }

    private fun readSnapshot() = Snapshot(
        library = if (Files.exists(libraryFile)) BatchWiseJson.decode(Files.readString(libraryFile)) else BatchWiseDocument(generator = "batchwise-server"),
        data = read(dataFile, HouseholdData.serializer()) ?: HouseholdData(),
    )

    /** A light index of the audit log. Full events (which can be large, e.g. a whole import) stay on disk. */
    data class AuditIndex(
        val seq: Long, val id: String, val at: String, val summary: String, val actorName: String,
        val keys: Set<String>, val undoOf: String?, val deviceId: String?,
        val batchIds: List<String> = emptyList(),
    )

    val lastSeq: Long get() = audit.lastSeq

    /** A read-only view of the audit index, oldest first. */
    val auditIndex: List<AuditIndex> get() = audit.entries

    /**
     * Moves old audit events to a gzip archive once `audit.jsonl` passes
     * [over] bytes, keeping the newest [keep] bytes live. Archived events can
     * still be read, undone and synced. Only the server runs this, at start,
     * before anything else writes.
     */
    fun rotateAudit(over: Long = 64L shl 20, keep: Long = 16L shl 20) = audit.rotate(over, keep)

    /** One batch of changes to commit, which becomes one audit event. */
    data class Pending(
        val actorId: String, val actorName: String, val summary: String, val changes: List<Change>, val at: String,
        val deviceId: String? = null, val proposalId: String? = null, val undoOf: String? = null, val batchIds: List<String> = emptyList(),
    )

    /**
     * Applies changes atomically: computes each change's inverse, keys and
     * whole-record form against the state just before it, persists the
     * result, and appends a numbered audit event. [proposalsUpdate] is part of the same change, e.g.
     * to mark the proposal these changes came from as approved by the event with the id it's given.
     */
    suspend fun commit(
        actorId: String, actorName: String, summary: String, changes: List<Change>,
        at: String, proposalId: String? = null, undoOf: String? = null, deviceId: String? = null,
        proposalsUpdate: ((List<Proposal>, eventId: String) -> List<Proposal>)? = null,
    ): AuditEvent = locked {
        commitLocked(listOf(Pending(actorId, actorName, summary, changes, at, deviceId, proposalId, undoOf)), proposalsUpdate).single()
    }

    /**
     * Commits several batches under one lock with a single write of the data
     * files and the log. Each batch still becomes its own numbered audit event. This keeps
     * a phone's first sync, hundreds of batches, from rewriting the whole
     * library once per batch. [decide] picks them under the same lock, so nothing can change in between.
     */
    suspend fun commitAll(decide: () -> List<Pending>): List<AuditEvent> = locked { commitLocked(decide(), null) }

    private fun commitLocked(pending: List<Pending>, proposalsUpdate: ((List<Proposal>, String) -> List<Proposal>)?): List<AuditEvent> {
        if (pending.isEmpty()) return emptyList()
        finishMoves()
        var s = snapshot
        val firstSeq = lastSeq + 1
        val events = pending.mapIndexed { i, p ->
            val inverses = mutableListOf<List<Change>>()
            val records = mutableListOf<Change>()
            val keys = linkedSetOf<String>()
            for (c in p.changes) {
                keys += c.keys(s)
                inverses += c.inverse(s)
                records += c.wholeRecords(s)
                s = c.apply(s)
            }
            AuditEvent(
                at = p.at, actorId = p.actorId, actorName = p.actorName, summary = p.summary,
                changes = p.changes.map { it.describe() }, proposalId = p.proposalId, id = UUID.randomUUID().toString(), seq = firstSeq + i,
                applied = records, inverse = inverses.asReversed().flatten(), keys = keys.toList(), undoOf = p.undoOf, deviceId = p.deviceId, batchIds = p.batchIds,
            )
        }
        val decided = proposalsUpdate?.invoke(proposals, events.last().id)
        val files = texts(s) + listOfNotNull(decided?.let { proposalsFile to proposalsText(it) })
        val next = files.map { (file, _) -> file.resolveSibling("${file.fileName}.next.${events.first().id}.${events.last().id}") }
        try {
            files.zip(next) { (_, text), to -> writeThrough(to, text) }
            step("log")
            audit.append(events)
        } catch (e: IOException) {
            // Nothing happened, e.g. because the disk is full.
            next.forEach { runCatching { Files.deleteIfExists(it) } }
            throw e
        }
        // From here on it has happened: the log says so.
        snapshot = s
        decided?.let { proposals = it }
        unmoved = files.zip(next) { (file, _), from -> from to file }
        try {
            finishMoves()
        } catch (e: IOException) {
            System.err.println("The change is saved in the log, but the data files couldn't be replaced yet. Trying again at the next change or start: $e")
        }
        return events
    }

    /** The current state together with the sequence number it reflects, read consistently. */
    suspend fun versioned(): Pair<Long, Snapshot> = locked { lastSeq to snapshot }

    /** Applies [block] to the current snapshot under the write lock without auditing (bookkeeping only). */
    suspend fun <T> update(block: (Snapshot) -> Pair<Snapshot, T>): T = locked {
        val (after, result) = block(snapshot)
        finishMoves()
        texts(after).forEach { (file, text) -> writeAtomic(file, text) }
        snapshot = after
        result
    }

    /** Before anything else is written, or an older file could later replace a newer one. */
    private fun finishMoves() {
        while (unmoved.isNotEmpty()) {
            val (from, to) = unmoved.first()
            move(from, to)
            unmoved = unmoved.drop(1)
        }
    }

    /** The data files that need writing for [after], with their new text. */
    private fun texts(after: Snapshot): List<Pair<Path, String>> = listOfNotNull(
        if (after.library != snapshot.library) libraryFile to BatchWiseJson.encode(after.library) else null,
        if (after.data != snapshot.data) dataFile to json.encodeToString(HouseholdData.serializer(), after.data) else null,
    )

    suspend fun updateProposals(block: (List<Proposal>) -> List<Proposal>) = locked { writeProposals(block(proposals)) }

    private fun writeProposals(next: List<Proposal>) {
        finishMoves()
        writeAtomic(proposalsFile, proposalsText(next))
        proposals = next
    }

    private fun proposalsText(list: List<Proposal>) = json.encodeToString(ListSerializer(Proposal.serializer()), list)

    suspend fun updateTokens(block: (List<TokenRecord>) -> List<TokenRecord>) = locked { writeTokens(block(tokensNow())) }

    /** Updates tokens and pairing codes together, e.g. to redeem a code for a new device token. */
    suspend fun <T> updateAuth(block: (List<TokenRecord>, List<PairingCode>) -> Triple<List<TokenRecord>, List<PairingCode>, T>): T =
        locked {
            val (t, p, result) = block(tokensNow(), pairingCodes)
            writeAtomic(pairingFile, json.encodeToString(ListSerializer(PairingCode.serializer()), p))
            writeTokens(t)
            result
        }

    /** Updates tokens and OAuth state together, e.g. to swap a linked app's token on refresh. */
    suspend fun <T> updateOAuth(block: (List<TokenRecord>, OAuthState) -> Triple<List<TokenRecord>, OAuthState, T>): T =
        locked {
            val before = tokensNow()
            val (t, o, result) = block(before, oauth)
            writeAtomic(oauthFile, json.encodeToString(OAuthState.serializer(), o))
            if (t != before) writeTokens(t)
            result
        }

    /** Updates tokens and browser sign-ins together, e.g. to hand an approved browser its device token. */
    suspend fun <T> updateBrowserLogins(block: (List<TokenRecord>, List<BrowserLogin>) -> Triple<List<TokenRecord>, List<BrowserLogin>, T>): T =
        locked {
            val before = tokensNow()
            val logins = browserLogins
            val (t, l, result) = block(before, logins)
            // A waiting browser asks every couple of seconds, and most of those change nothing.
            if (l != logins) writeAtomic(browserLoginsFile, json.encodeToString(ListSerializer(BrowserLogin.serializer()), l))
            if (t != before) writeTokens(t)
            result
        }

    private fun writeTokens(next: List<TokenRecord>) {
        writeAtomic(tokensFile, json.encodeToString(ListSerializer(TokenRecord.serializer()), next))
        tokensCache = next
        tokensStamp = stamp(tokensFile)
    }

    private fun stamp(file: Path): Long = if (Files.exists(file)) Files.getLastModifiedTime(file).toMillis() xor Files.size(file) else 0

    /** The newest [limit] events. */
    fun readAudit(limit: Int): List<AuditEvent> = audit.read { all -> (maxOf(0, all.size - limit) until all.size).toList() }

    /** The last [limit] events a person would look for in the history, oldest first: all but check-offs on a shopping list. */
    fun history(limit: Int): List<AuditEvent> = audit.read { all ->
        all.indices.reversed().asSequence().filterNot { Change.SetListCheck.isOnly(all[it].keys) }.take(limit).toList().asReversed()
    }

    fun auditAfter(seq: Long, limit: Int): List<AuditEvent> =
        audit.read { all -> all.indices.filter { all[it].seq > seq }.take(limit) }

    fun auditEvent(id: String): AuditEvent? = audit.read { all -> listOfNotNull(all.indexOfFirst { it.id == id }.takeIf { it >= 0 }) }.firstOrNull()

    private fun <T> read(file: Path, serializer: KSerializer<T>): T? =
        if (Files.exists(file)) json.decodeFromString(serializer, Files.readString(file)) else null

    private fun writeAtomic(file: Path, text: String) {
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        writeThrough(tmp, text)
        move(tmp, file)
    }

    /** On the disk before any rename, or a power cut could leave the new name pointing at an empty file. */
    private fun writeThrough(file: Path, text: String) {
        step("write ${file.fileName}")
        FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
            val buf = ByteBuffer.wrap(text.toByteArray())
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
    }

    private fun move(from: Path, to: Path) {
        step("replace ${to.fileName}")
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        /** `household.json.next.<first event id>.<last event id>` */
        val NEXT = Regex("""(.+\.json)\.next\.([^.]+)\.([^.]+)""")
    }
}
