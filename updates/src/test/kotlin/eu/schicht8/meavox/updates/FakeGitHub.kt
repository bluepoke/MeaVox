// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.updates

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest

/** GitHub as [GitHubReleases] sees it, on a local port: the list of releases, and their files behind a redirect. */
class FakeGitHub : AutoCloseable {
    /** What one request sent: its path and its headers. */
    class Request(val path: String, val headers: Map<String, List<String>>)

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    private val releases = mutableListOf<String>()
    private val files = mutableMapOf<String, ByteArray>()
    val requests = mutableListOf<Request>()

    /** Answers every request with this status instead; null for the usual answers. */
    @Volatile var refuseWith: Int? = null

    /** Answers the list of releases with this instead of the list. */
    @Volatile var listing: String? = null

    /** Runs before the list of releases is sent. */
    @Volatile var beforeListing: () -> Unit = {}

    /** Runs before the second half of an APK is sent. */
    @Volatile var halfway: () -> Unit = {}

    /** Closes the connection there instead of sending it. */
    @Volatile var breakOff = false

    init {
        server.createContext("/") { exchange -> exchange.use(::answer) }
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.start()
    }

    fun client() = GitHubReleases(api = url, web = url)

    /** Publishes [apk] as [tag] with the files the release workflow makes; [checksum] is of other bytes to make it wrong. */
    fun publish(
        tag: String,
        apk: ByteArray = "apk of $tag".encodeToByteArray(),
        draft: Boolean = false,
        prerelease: Boolean = false,
        checksum: String? = sha256(apk),
        downloadsFrom: String = url,
    ) {
        val name = "MeaVox-Max-${tag.removePrefix("v")}.apk"
        val folder = "/bluepoke/MeaVox/releases/download/$tag"
        val assets = buildList {
            add(asset(name, apk.size, "$downloadsFrom$folder/$name"))
            files["$folder/$name"] = apk
            if (checksum != null) {
                val file = "$checksum  $name\n".encodeToByteArray()
                add(asset("$name.sha256", file.size, "$downloadsFrom$folder/$name.sha256"))
                files["$folder/$name.sha256"] = file
            }
        }
        // The newest first, as GitHub lists them.
        releases.add(0, release(tag, draft, prerelease, assets))
    }

    /** A release without the app, like `models-1`. */
    fun publishOther(tag: String) = releases.add(0, release(tag, draft = false, prerelease = false, listOf(asset("model.tar.bz2", 10, "$url/model"))))

    fun withdraw(tag: String) = releases.removeAll { "\"tag_name\":\"$tag\"" in it }

    private fun release(tag: String, draft: Boolean, prerelease: Boolean, assets: List<String>) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"html_url":"$url/bluepoke/MeaVox/releases/tag/$tag","body":"Notes","assets":[${assets.joinToString(",")}]}"""

    private fun asset(name: String, size: Int, url: String) = """{"name":"$name","size":$size,"state":"uploaded","browser_download_url":"$url"}"""

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        synchronized(requests) { requests += Request(path, exchange.requestHeaders.toMap()) }
        refuseWith?.let { return exchange.sendResponseHeaders(it, -1) }
        when {
            path == "/repos/bluepoke/MeaVox/releases" -> {
                beforeListing()
                exchange.send((listing ?: releases.joinToString(",", "[", "]")).encodeToByteArray())
            }
            path in files -> {
                exchange.responseHeaders["Location"] = "$url/storage$path"
                exchange.sendResponseHeaders(302, -1)
            }
            path.startsWith("/storage/") -> exchange.send(files.getValue(path.removePrefix("/storage")), pausing = path.endsWith(".apk"))
            else -> exchange.sendResponseHeaders(404, -1)
        }
    }

    private fun HttpExchange.send(body: ByteArray, pausing: Boolean = false) {
        sendResponseHeaders(200, body.size.toLong())
        val half = if (pausing) body.size / 2 else 0
        responseBody.write(body, 0, half)
        if (pausing) {
            responseBody.flush()
            halfway()
            if (breakOff) return
        }
        responseBody.write(body, half, body.size - half)
    }

    private inline fun HttpExchange.use(block: (HttpExchange) -> Unit) = try {
        block(this)
    } finally {
        close()
    }

    override fun close() = server.stop(0)

    companion object {
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
