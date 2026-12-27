package io.github.wellnoted.batchwise.data

import java.io.File
import java.io.IOException
import io.github.wellnoted.batchwise.core.state.Change
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

/**
 * Brings the photos the server points recipes at ([io.github.wellnoted.batchwise.core.state.Change.SetRecipeImage],
 * kept by [Store.photoPointers]) onto this phone as each recipe's `image_path`.
 *
 * It runs after a sync and compares the pointers with what was last downloaded
 * ([Store.photoApplied]), so it can be run again at any time: whatever failed,
 * or named a recipe that isn't here yet, is picked up on the next run.
 *
 * Files from the server are named `server-<sha256>.<ext>`. A photo someone chose
 * on this phone has another name, and is only replaced when the server's photo
 * for that recipe changes, never removed.
 */
object PhotoSync {
    /** [reason] is why the first failure failed, in words a person can read. */
    class Result(val downloaded: Int, val removed: Int, val failed: Int, val reason: String? = null, val left: Int = 0) {
        /** One plain line, e.g. "3 photos downloaded, 1 failed: HTTP 404 from /images/ab12". */
        fun describe(): String {
            val parts = buildList {
                if (downloaded > 0) add("${count(downloaded)} downloaded")
                if (removed > 0) add("${count(removed)} removed")
                if (failed > 0) add("$failed failed" + (reason?.let { ": $it" } ?: ""))
                if (left > 0) add("$left to go")
            }
            return if (parts.isEmpty()) "Photos are up to date" else parts.joinToString(", ")
        }

        private fun count(n: Int) = if (n == 1) "1 photo" else "$n photos"
    }

    fun isServerFile(path: String) = File(path).name.startsWith("server-")

    /**
     * [fetch] returns the bytes of a photo by SHA-256. It throws an [IOException] when it can't.
     *
     * Each distinct photo is fetched once, however many recipes share it, a few at a time. A recipe
     * counts as done only while its file is really on this phone, so a lost file is fetched again.
     * After [budgetMs] it stops with what it has and reports the rest as [Result.left]; the next
     * run carries on. [progress] hears (photos done, photos in this run) after every few photos.
     */
    fun run(
        store: Store, imagesDir: File, fetch: (String) -> ByteArray,
        budgetMs: Long = Long.MAX_VALUE, progress: ((Int, Int) -> Unit)? = null, nowMs: () -> Long = System::currentTimeMillis,
    ): Result {
        val start = nowMs()
        val wanted = store.photoPointers()
        val applied = store.photoApplied()
        var removed = 0
        var downloaded = 0
        var failed = 0
        var reason: String? = null
        fun fail(why: String) {
            failed++
            if (reason == null) reason = why
        }

        // The server dropped the photo: drop our copy of it, but not a photo chosen on this phone since.
        for ((id, _) in applied.filterKeys { it !in wanted }) {
            store.imagePath(id)?.takeIf(::isServerFile)?.let { path ->
                store.setImagePath(id, null)
                deleteIfUnused(store, path)
                removed++
            }
            store.setPhotoApplied(id, null)
        }

        // The downloaded files by hash, kept up to date as files are saved.
        val have = hashMapOf<String, File>()
        imagesDir.listFiles { f -> f.isFile && f.name.startsWith("server-") && !f.name.endsWith(".part") }?.forEach { f ->
            have[f.name.removePrefix("server-").substringBefore('.')] = f
        }

        val recipes = store.summaries().mapTo(hashSetOf()) { it.id }
        val todo = wanted.filter { (id, sha) ->
            id in recipes && !(applied[id] == sha && store.imagePath(id)?.let { File(it).isFile } == true)
        }.entries.toList()
        val inventoryShas = store.inventoryPhotoPointers().values.toSet()
        val inventoryTodo = inventoryShas.filter { it !in have }
        val total = todo.size + inventoryTodo.size
        var done = 0

        fun attach(id: String, sha: String) {
            val file = have.getValue(sha)
            val current = store.imagePath(id)
            store.setImagePath(id, file.path)
            store.setPhotoApplied(id, sha)
            if (current != null && current != file.path && isServerFile(current)) deleteIfUnused(store, current)
            downloaded++
            done++
        }

        // Photos already on this phone need no download.
        val waiting = mutableListOf<Map.Entry<String, String>>()
        for (e in todo) if (e.value in have) attach(e.key, e.value) else waiting += e
        val order = (waiting.map { it.value } + inventoryTodo).distinct()
        val recipesOf = waiting.groupBy({ it.value }, { it.key })
        val inventoryWanted = inventoryTodo.toSet()

        val pool = java.util.concurrent.Executors.newFixedThreadPool(PARALLEL_DOWNLOADS)
        var stopped = false
        try {
            for (window in order.chunked(PARALLEL_DOWNLOADS)) {
                if (nowMs() - start > budgetMs) break
                val answers = window.map { sha -> sha to pool.submit<kotlin.Result<ByteArray>> { runCatching { fetch(sha) } } }
                for ((sha, future) in answers) {
                    val answer = future.get()
                    val bytes = answer.getOrElse { e ->
                        when (e) {
                            is SyncHttpException -> fail(e.message ?: "HTTP ${e.code}")
                            // Offline or the server is down: don't wait out a timeout per photo.
                            is IOException -> { fail(e.message ?: "couldn't reach the server"); stopped = true }
                            // Low on memory: stop for now (the heap has to drain) and carry on next run, without failing the sync.
                            is OutOfMemoryError -> { fail("the phone ran low on memory"); stopped = true }
                            else -> throw e
                        }
                        null
                    } ?: continue
                    val ext = extensionOf(bytes)
                    if (ext == null || sha256(bytes) != sha) {
                        fail("the server sent something that isn't the photo ${sha.take(8)}")
                        continue
                    }
                    val file = File(imagesDir, "server-$sha.$ext")
                    imagesDir.mkdirs()
                    val tmp = File(imagesDir, "${file.name}.part")
                    try {
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(file)) throw IOException("couldn't save ${file.name}")
                    } catch (e: IOException) {
                        tmp.delete()
                        fail(e.message ?: "couldn't save the photo")
                        continue
                    }
                    have[sha] = file
                    recipesOf[sha]?.forEach { attach(it, sha) }
                    if (sha in inventoryWanted) { downloaded++; done++ }
                }
                progress?.invoke(done, total)
                if (stopped) break
            }
        } finally {
            pool.shutdownNow()
        }

        // A server photo no recipe and no inventory item points at any more is just taking space.
        val keep = wanted.values.toSet() + inventoryShas
        val inUse = store.summaries().mapNotNullTo(hashSetOf()) { it.imagePath }
        imagesDir.listFiles { f -> f.isFile && f.name.startsWith("server-") && !f.name.endsWith(".part") }?.forEach { f ->
            val sha = f.name.removePrefix("server-").substringBefore('.')
            if (sha !in keep && f.path !in inUse) f.delete()
        }
        return Result(downloaded, removed, failed, reason, left = (total - done - failed).coerceAtLeast(0))
    }

    private const val PARALLEL_DOWNLOADS = 3

    /** The downloaded file of the server photo [sha256], or null when this phone doesn't have it yet. */
    fun inventoryFile(imagesDir: File, sha256: String): File? =
        imagesDir.listFiles { f -> f.isFile && f.name.startsWith("server-$sha256.") && !f.name.endsWith(".part") }?.firstOrNull()

    /**
     * Makes this phone's photo pointers match [serverImages] (recipe id to SHA-256, what the
     * server has now), then downloads whatever differs. For when the sync feed can't be trusted
     * to have delivered them, e.g. a phone that moved past those events in a build that ignored
     * them. Nothing but photo pointers and server-named photo files changes.
     */
    fun reconcile(
        store: Store, imagesDir: File, serverImages: Map<String, String>, fetch: (String) -> ByteArray,
        inventoryImages: Map<String, String> = emptyMap(), budgetMs: Long = Long.MAX_VALUE, progress: ((Int, Int) -> Unit)? = null,
    ): Result {
        store.setPhotoPointers(serverImages)
        store.setInventoryPhotoPointers(inventoryImages)
        return run(store, imagesDir, fetch, budgetMs, progress)
    }

    /** How the server answers uploads: which of some hashes it lacks, and taking the bytes of one. Both throw an [IOException] when they can't. */
    interface Uploader {
        fun missing(hashes: List<String>): Set<String>
        fun upload(sha256: String, mime: String, bytes: ByteArray)

        companion object {
            fun over(t: SyncTransport) = object : Uploader {
                override fun missing(hashes: List<String>): Set<String> {
                    val body = buildJsonObject { put("have", JsonArray(hashes.map(::JsonPrimitive))) }.toString()
                    val answer = AppJson.parseToJsonElement(t.post("/images/missing", body)).jsonObject
                    return answer["missing"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
                }

                override fun upload(sha256: String, mime: String, bytes: ByteArray) {
                    t.putBytes("/images/$sha256", mime, bytes)
                }
            }
        }
    }

    /** What [shareLocal] did. [left] is how many photos still have to go (not yet tried, or failed). */
    class ShareResult(val shared: Int, val uploaded: Int, val skipped: Int, val failed: Int, val left: Int, val reason: String? = null) {
        /** One plain line, or blank when there was nothing to say. */
        fun describe(): String {
            val parts = buildList {
                if (shared > 0) add(if (shared == 1) "1 photo shared" else "$shared photos shared")
                if (skipped > 0) add("$skipped can't be shared (not a JPEG, PNG or WebP under 8 MB)")
                if (failed > 0) add("sharing stopped" + (reason?.let { ": $it" } ?: ""))
                if (left > 0 && (shared > 0 || failed > 0)) add("$left to go")
            }
            return parts.joinToString(", ")
        }
    }

    /** The server's own limit, unless it was set lower (it then refuses with 413 and that photo is left alone). */
    const val MAX_PHOTO_BYTES = 8 * 1024 * 1024
    private const val MISSING_CHUNK = 1000
    private const val POINTER_CHUNK = 200
    private const val HASH_PREFIX = "photo-hash:"

    /**
     * Sends the recipe photos that exist only on this phone up to the server, then points the
     * recipes at them with [Change.SetRecipeImage] changes (left in the outbox for the sync to push).
     *
     * These are the photos [run] never touches: one picked or taken in the app, one copied in by
     * an import, a chat photo, a photo from a web page or a recipe file. A recipe is left out
     * when the server's photo for it hasn't been downloaded yet (that one wins and replaces the
     * local file) and when the server already has this very photo. The server is asked which
     * hashes it lacks, so the same photo is never sent twice, and a pointer is only committed once
     * the bytes are on the server. The work stops after [budgetMs] and the next sync carries on;
     * what a photo hashed to is remembered per file, so nothing is read twice. Nothing is deleted.
     */
    fun shareLocal(store: Store, uploader: Uploader, budgetMs: Long, nowMs: () -> Long = System::currentTimeMillis): ShareResult {
        val start = nowMs()
        val pointers = store.photoPointers()
        val applied = store.photoApplied()
        var skipped = 0
        fun outOfTime() = nowMs() - start > budgetMs

        class Local(val id: String, val file: File, val sha: String, val mime: String)
        val queue = mutableListOf<Local>()
        var unexamined = 0
        for (r in store.summaries()) {
            val path = r.imagePath ?: continue
            if (isServerFile(path)) continue
            val pointer = pointers[r.id]
            if (pointer != null && applied[r.id] != pointer) continue
            val file = File(path)
            if (!file.isFile) continue
            val cached = remembered(store, r.id, file)
            // Only reading a file takes time worth budgeting; a remembered hash is free.
            if (cached == null && outOfTime()) { unexamined++; continue }
            val verdict = cached ?: judge(file).also { remember(store, r.id, file, it) }
            when {
                verdict.startsWith("bad:") -> skipped++
                verdict.substringBefore(':') == pointer -> Unit
                else -> queue += Local(r.id, file, verdict.substringBefore(':'), verdict.substringAfter(':'))
            }
        }
        if (queue.isEmpty()) return ShareResult(0, 0, skipped, 0, unexamined)

        val absent = hashSetOf<String>()
        try {
            queue.map { it.sha }.distinct().chunked(MISSING_CHUNK).forEach { absent += uploader.missing(it) }
        } catch (e: IOException) {
            return ShareResult(0, 0, skipped, 1, queue.size + unexamined, e.message ?: "couldn't reach the server")
        }

        val ready = mutableListOf<Local>()
        val onServer = hashSetOf<String>()
        var uploaded = 0
        var rejected = 0
        var failed = 0
        var reason: String? = null
        for (l in queue) {
            if (l.sha in absent && l.sha !in onServer) {
                if (outOfTime()) break
                try {
                    uploader.upload(l.sha, l.mime, l.file.readBytes())
                    onServer += l.sha
                    uploaded++
                } catch (e: SyncHttpException) {
                    if (e.code in setOf(400, 413, 415, 422)) {
                        // The server will not take this one as it is: remember that and move on.
                        remember(store, l.id, l.file, "bad:${e.code}")
                        skipped++
                        rejected++
                        continue
                    }
                    failed++
                    reason = e.message ?: "HTTP ${e.code}"
                    break
                } catch (e: IOException) {
                    failed++
                    reason = e.message ?: "couldn't reach the server"
                    break
                }
            }
            ready += l
        }

        var shared = 0
        for (group in ready.chunked(POINTER_CHUNK)) {
            store.commit(if (group.size == 1) "Share a recipe photo" else "Share ${group.size} recipe photos", group.map { Change.SetRecipeImage(it.id, it.sha) })
            // The file here is these very bytes, so there is nothing to download for the pointer.
            group.forEach { store.setPhotoApplied(it.id, it.sha) }
            shared += group.size
        }
        return ShareResult(shared, uploaded, skipped, failed, queue.size - ready.size - rejected + unexamined, reason)
    }

    /**
     * Keeps the downloaded photos of recipes outside [except] as this phone's own, for when the server they came from no
     * longer has them: otherwise they'd be deleted here as photos the server dropped. [shareLocal] then offers them to the
     * server, like any photo only this phone has.
     */
    fun keepAsOwn(store: Store, except: Set<String> = emptySet()) {
        val moved = hashMapOf<String, String>()
        for (r in store.summaries()) {
            val path = r.imagePath ?: continue
            if (r.id in except || !isServerFile(path)) continue
            val own = moved.getOrPut(path) {
                val file = File(path)
                val to = File(file.parentFile, "kept-" + file.name.removePrefix("server-"))
                if (to.isFile || runCatching { file.copyTo(to) }.isSuccess) to.path else path
            }
            store.setImagePath(r.id, own)
            store.setPhotoApplied(r.id, null)
        }
    }

    /** Sends the server the downloaded photos it no longer has, so what still points at them works. Stops after [budgetMs], and then returns false. */
    fun giveBack(imagesDir: File, uploader: Uploader, budgetMs: Long): Boolean {
        val start = System.currentTimeMillis()
        val files = imagesDir.listFiles { f -> f.isFile && isServerFile(f.path) && !f.name.endsWith(".part") }.orEmpty()
            .associateBy { it.name.removePrefix("server-").substringBefore('.') }
        for (shas in files.keys.chunked(MISSING_CHUNK)) for (sha in uploader.missing(shas)) {
            if (System.currentTimeMillis() - start > budgetMs) return false
            val file = files[sha] ?: continue
            val verdict = judge(file)
            if (verdict.substringBefore(':') == sha) uploader.upload(sha, verdict.substringAfter(':'), file.readBytes())
        }
        return true
    }

    /** What [judge] said of this recipe's [file], if it hasn't changed since. */
    private fun remembered(store: Store, recipeId: String, file: File): String? =
        "${file.path}|${file.length()}|${file.lastModified()}|".let { key -> store.meta(HASH_PREFIX + recipeId)?.takeIf { it.startsWith(key) }?.removePrefix(key) }

    private fun remember(store: Store, recipeId: String, file: File, verdict: String) =
        store.setMeta(HASH_PREFIX + recipeId, "${file.path}|${file.length()}|${file.lastModified()}|$verdict")

    /** Every photo on this phone: what each recipe shows, by recipe id, and all the files, by SHA-256. */
    class OnPhone(val recipes: Map<String, String>, val files: Map<String, File>)

    fun onPhone(store: Store, imagesDir: File): OnPhone = store.batched {
        val files = hashMapOf<String, File>()
        imagesDir.listFiles { f -> f.isFile && isServerFile(f.path) && !f.name.endsWith(".part") }?.forEach { files[it.name.removePrefix("server-").substringBefore('.')] = it }
        val recipes = linkedMapOf<String, String>()
        for (r in store.summaries()) {
            val file = r.imagePath?.let(::File)?.takeIf { it.isFile } ?: continue
            val sha = if (isServerFile(file.path)) file.name.removePrefix("server-").substringBefore('.') else {
                val verdict = remembered(store, r.id, file) ?: judge(file).also { remember(store, r.id, file, it) }
                // One the server wouldn't take is still this recipe's photo.
                if (verdict.startsWith("bad:")) runCatching { sha256(file.readBytes()) }.getOrNull() ?: continue else verdict.substringBefore(':')
            }
            recipes[r.id] = sha
            files.putIfAbsent(sha, file)
        }
        OnPhone(recipes, files)
    }

    /** Saves a photo as [prefix]`<sha256>.<ext>`, or returns null when [bytes] aren't that photo or can't be saved. */
    fun save(imagesDir: File, prefix: String, sha256: String, bytes: ByteArray): File? {
        val ext = extensionOf(bytes)?.takeIf { sha256(bytes) == sha256 } ?: return null
        imagesDir.mkdirs()
        val file = File(imagesDir, "$prefix$sha256.$ext")
        val tmp = File(imagesDir, "${file.name}.part")
        return try {
            tmp.writeBytes(bytes)
            file.takeIf { tmp.renameTo(it) }
        } catch (e: IOException) {
            tmp.delete()
            null
        }
    }

    /** "<sha256>:<mime>" for a photo the server would take, or "bad:<why>". */
    private fun judge(file: File): String {
        if (file.length() > MAX_PHOTO_BYTES) return "bad:size"
        val bytes = try { file.readBytes() } catch (e: IOException) { return "bad:unreadable" }
        val mime = when (extensionOf(bytes)) { "jpg" -> "image/jpeg"; "png" -> "image/png"; "webp" -> "image/webp"; else -> return "bad:type" }
        return "${sha256(bytes)}:$mime"
    }

    private fun deleteIfUnused(store: Store, path: String) {
        if (store.summaries().none { it.imagePath == path }) File(path).delete()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The server stores JPEG, PNG and WebP only. */
    private fun extensionOf(b: ByteArray): String? = when {
        b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "jpg"
        b.size > 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "png"
        b.size > 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
        else -> null
    }
}
