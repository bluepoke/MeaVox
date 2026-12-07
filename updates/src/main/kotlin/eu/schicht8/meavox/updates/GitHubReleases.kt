// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * The releases of `bluepoke/MeaVox` on GitHub, as `.github/workflows/release.yml` publishes them: the tag
 * `v<versionName>` with `MeaVox-Max-<versionName>.apk` and its `.sha256`. Anything else in the list (the
 * models' releases, drafts, pre-releases) is left out, and so are files that aren't the repository's own.
 *
 * Requests carry nothing about the user or the device: the User-Agent is just the app's name, instead of
 * Android's default, which names the system version and the device's model. Both addresses are HTTPS, and
 * `HttpURLConnection` doesn't follow a redirect from there to plain HTTP.
 */
class GitHubReleases(private val api: String = "https://api.github.com", private val web: String = "https://github.com") {
    /** The newest release, or null if there is none. @throws ReleasesUnavailable */
    suspend fun newest(): AppRelease? {
        val body = get("$api/repos/$REPOSITORY/releases", FailureKind.ServiceUnreachable) { it.readBytes().decodeToString() }
        return try {
            Json.parseToJsonElement(body).jsonArray.mapNotNull { release(it.jsonObject) }.maxByOrNull { it.version }
        } catch (e: IllegalArgumentException) {
            throw unreadable(e)
        } catch (e: NoSuchElementException) {
            throw unreadable(e)
        }
    }

    /** The release as the app sees it, or null if it doesn't count. */
    private fun release(json: JsonObject): AppRelease? {
        val tag = json.text("tag_name")
        if (json.getValue("draft").jsonPrimitive.boolean || json.getValue("prerelease").jsonPrimitive.boolean) return null
        if (!tag.startsWith("v")) return null
        val version = AppVersion.parse(tag.removePrefix("v")) ?: return null
        val files = json.getValue("assets").jsonArray.map { it.jsonObject }.associateBy { it.text("name") }
        val apk = files["MeaVox-Max-$version.apk"] ?: return null
        val checksum = files["MeaVox-Max-$version.apk.sha256"] ?: return null
        val release = AppRelease(
            version = version,
            bytes = apk.getValue("size").jsonPrimitive.long,
            apkUrl = apk.text("browser_download_url"),
            checksumUrl = checksum.text("browser_download_url"),
            pageUrl = json.text("html_url"),
        )
        val own = listOf(release.apkUrl, release.checksumUrl, release.pageUrl).all { it.startsWith("$web/$REPOSITORY/releases/") }
        return release.takeIf { own }
    }

    /** The SHA-256 [release]'s APK must have, in lower-case hex. @throws ReleasesUnavailable */
    suspend fun checksum(release: AppRelease): String {
        // As sha256sum writes it: the hash, then the file's name.
        val text = get(release.checksumUrl, FailureKind.ConnectionBroke) { it.readBytes().decodeToString() }
        return text.trim().substringBefore(' ').lowercase().takeIf { Regex("[0-9a-f]{64}").matches(it) } ?: throw unreadable()
    }

    /**
     * Downloads [release]'s APK into [file]; [onProgress] receives the bytes so far. Stops when cancelled.
     * Whatever arrived before a failure or a cancellation stays in [file]. @throws ReleasesUnavailable
     */
    suspend fun download(release: AppRelease, file: File, onProgress: (Long) -> Unit) {
        val done = get(release.apkUrl, FailureKind.ConnectionBroke) { input ->
            var done = 0L
            storing { file.outputStream() }.use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    if (Thread.interrupted()) throw InterruptedException("download cancelled")
                    val n = input.read(buffer)
                    if (n < 0) break
                    storing { out.write(buffer, 0, n) }
                    done += n
                    onProgress(done)
                }
            }
            done
        }
        if (done < release.bytes) throw ReleasesUnavailable(FailureReason(FailureKind.DownloadIncomplete))
    }

    /** Writing that fails (e.g. the storage is full) is not a broken connection. */
    private fun <T> storing(write: () -> T): T = try {
        write()
    } catch (e: IOException) {
        throw ReleasesUnavailable(FailureReason.unexpected(e), e)
    }

    /** One GET, its body read by [read]; [broken] is the kind of failure when there is no (whole) answer. */
    private suspend fun <T> get(url: String, broken: FailureKind, read: (InputStream) -> T): T = coroutineScope {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        // Closes the connection when cancelled, too: interrupting the thread doesn't end a read that waits for
        // data, but on Android closing the connection does. Started at once, so that it always closes it.
        val open = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                connection.disconnect()
            }
        }
        try {
            runInterruptible(Dispatchers.IO) { answer(connection, broken, read) }
        } catch (e: ReleasesUnavailable) {
            // Closing the connection breaks the read: that is the cancellation, not a failure.
            ensureActive()
            throw e
        } finally {
            open.cancel()
        }
    }

    private fun <T> answer(connection: HttpURLConnection, broken: FailureKind, read: (InputStream) -> T): T = try {
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "MeaVox")
        val status = connection.responseCode
        when {
            status == 200 -> connection.inputStream.use(read)
            // GitHub refuses with 403 or 429 when one address asks too often.
            status == 403 || status == 429 || status >= 500 -> throw ReleasesUnavailable(FailureReason(FailureKind.ServerBusy, "$status", NAME))
            else -> throw ReleasesUnavailable(FailureReason(FailureKind.ServerError, "$status", NAME))
        }
    } catch (e: IOException) {
        throw ReleasesUnavailable(FailureReason(broken, e.message, NAME), e)
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private fun unreadable(cause: Throwable? = null) = ReleasesUnavailable(FailureReason(FailureKind.AnswerUnreadable, service = NAME), cause)

    private companion object {
        const val REPOSITORY = "bluepoke/MeaVox"

        /** The service's name in failure reasons. */
        const val NAME = "GitHub"
    }
}
