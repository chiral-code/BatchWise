package io.github.wellnoted.batchwise.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A published version of the app that can be downloaded and installed. */
@Serializable
data class AppRelease(val version: String, val apkUrl: String, val sha256: String, val size: Long = 0)

/**
 * Finding and downloading newer versions of the app from its GitHub releases.
 * Installing what was downloaded is [io.github.wellnoted.batchwise.update.Updater]'s.
 */
object Updates {
    const val LATEST = "https://api.github.com/repos/well-noted/BatchWise/releases/latest"

    private const val META_AUTO = "updates_auto"
    private const val META_RELEASE = "update_release"

    /** Far above any real APK: a download that passes it is stopped. */
    private const val MAX_BYTES = 500L * 1024 * 1024

    private val downloading = Any()

    /** Whether this phone looks for updates and installs them by itself. On unless turned off. */
    fun automatic(store: Store): Boolean = store.meta(META_AUTO) != "off"

    fun setAutomatic(store: Store, on: Boolean) = store.setMeta(META_AUTO, if (on) "on" else "off")

    /** The newer version the last check found, or null when the app was up to date. */
    fun available(store: Store): AppRelease? = store.meta(META_RELEASE)?.takeIf { it.isNotBlank() }
        ?.let { runCatching { AppJson.decodeFromString(AppRelease.serializer(), it) }.getOrNull() }

    /** Forgets the found release once [installed] is that version or later. */
    fun forgetInstalled(store: Store, installed: String) {
        val found = available(store) ?: return
        if (!newer(found.version, installed)) store.setMeta(META_RELEASE, "")
    }

    /** Whether version [candidate] ("0.4.0", "v0.4") comes after [current]. A version that isn't numbers never does. */
    fun newer(candidate: String, current: String): Boolean {
        fun parts(v: String): List<Int>? = v.trim().removePrefix("v").split('.').map { it.toIntOrNull() ?: return null }
        val a = parts(candidate) ?: return false
        val b = parts(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }

    /**
     * GitHub's description of a release, when it has an APK with a SHA-256 to
     * check it against: the file's own digest, or else the one in the notes.
     */
    fun parse(json: String): AppRelease? {
        val release = AppJson.parseToJsonElement(json).jsonObject
        fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.takeIf { it.isString }?.content
        val version = release.text("tag_name")?.removePrefix("v") ?: return null
        val apk = release["assets"]?.jsonArray?.map { it.jsonObject }
            ?.firstOrNull { it.text("name").orEmpty().endsWith(".apk") } ?: return null
        val url = apk.text("browser_download_url")?.takeIf { it.startsWith("https://") } ?: return null
        val sha = apk.text("digest")?.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
            ?: Regex("SHA-?256\\W+([0-9a-fA-F]{64})").find(release.text("body").orEmpty())?.groupValues?.get(1)
            ?: return null
        return AppRelease(version, url, sha.lowercase(), apk["size"]?.jsonPrimitive?.longOrNull ?: 0)
    }

    /** Asks for the latest release and remembers it when it's newer than [installed]. Throws when it can't ask. */
    fun check(store: Store, installed: String, open: (String) -> InputStream = ::open): AppRelease? {
        val json = open(LATEST).use { it.readBytes().decodeToString() }
        val found = parse(json)?.takeIf { newer(it.version, installed) }
        store.setMeta(META_RELEASE, found?.let { AppJson.encodeToString(AppRelease.serializer(), it) }.orEmpty())
        return found
    }

    /**
     * The release's APK in [dir], downloaded unless it's already there. Only a
     * file whose SHA-256 is the release's is returned; older downloads go.
     */
    fun download(release: AppRelease, dir: File, open: (String) -> InputStream = ::open): File = synchronized(downloading) {
        dir.mkdirs()
        val apk = File(dir, "BatchWise-${release.sha256.take(16)}.apk")
        dir.listFiles().orEmpty().filter { it != apk }.forEach { it.delete() }
        if (apk.isFile && sha256(apk) == release.sha256) return apk
        val part = File(dir, apk.name + ".part")
        try {
            open(release.apkUrl).use { input ->
                part.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= MAX_BYTES) { "The download is far too big." }
                        out.write(buffer, 0, n)
                    }
                }
            }
            check(sha256(part) == release.sha256) { "The download didn't match its checksum, so it was thrown away." }
            check(part.renameTo(apk)) { "The download couldn't be saved." }
        } finally {
            part.delete()
        }
        apk
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** A GET over HTTPS, following GitHub's redirect to where the file is kept. */
    private fun open(url: String): InputStream {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        c.setRequestProperty("User-Agent", "BatchWise")
        if (url == LATEST) c.setRequestProperty("Accept", "application/vnd.github+json")
        val code = c.responseCode
        if (code != 200) {
            c.disconnect()
            throw java.io.IOException("GitHub answered $code.")
        }
        return c.inputStream
    }
}
