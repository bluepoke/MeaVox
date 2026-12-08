// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.downloads

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** A service's media server on a local port: files by path, with byte ranges, and the failures a download meets. */
class FakeMediaServer : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val files = mutableMapOf<String, ByteArray>()
    private val refusals = mutableMapOf<String, Int>()
    private val brokenOff = mutableMapOf<String, Int>()

    /** The paths asked for, in order. */
    val requests = mutableListOf<String>()

    init {
        server.createContext("/") { exchange ->
            try {
                answer(exchange)
            } finally {
                exchange.close()
            }
        }
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.start()
    }

    fun urlOf(path: String) = "http://127.0.0.1:${server.address.port}$path"

    fun serve(path: String, content: String) {
        files[path] = content.encodeToByteArray()
    }

    /** Answers [path] with [status] until [recover]. */
    fun refuse(path: String, status: Int) {
        refusals[path] = status
    }

    /** Sends only the first half of what is asked of [path], then closes the connection, [times] times or until [recover]. */
    fun breakOff(path: String, times: Int = Int.MAX_VALUE) {
        brokenOff[path] = times
    }

    fun recover() {
        refusals.clear()
        brokenOff.clear()
        requests.clear()
    }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        synchronized(requests) { requests += path }
        refusals[path]?.let { return exchange.sendResponseHeaders(it, -1) }
        val file = files[path] ?: return exchange.sendResponseHeaders(404, -1)
        val range = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
        if (range != null && range[0].toInt() >= file.size) {
            exchange.responseHeaders["Content-Range"] = "bytes */${file.size}"
            return exchange.sendResponseHeaders(416, -1)
        }
        val from = range?.get(0)?.toInt() ?: 0
        val to = minOf(range?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE, file.size - 1)
        if (range != null) exchange.responseHeaders["Content-Range"] = "bytes $from-$to/${file.size}"
        val size = to - from + 1
        exchange.sendResponseHeaders(if (range != null) 206 else 200, size.toLong())
        val breaks = brokenOff[path] ?: 0
        if (breaks > 0) brokenOff[path] = breaks - 1
        exchange.responseBody.write(file, from, if (breaks > 0) size / 2 else size)
        exchange.responseBody.flush()
    }

    override fun close() = server.stop(0)
}
