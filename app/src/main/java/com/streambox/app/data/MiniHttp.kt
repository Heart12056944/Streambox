package com.streambox.app.data

import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

class HttpAsk(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: String)
class HttpReply(val status: Int, val text: String)

/** Just enough of a web server for a phone and a TV on the same Wi-Fi to talk. */
class MiniHttp(preferredPort: Int = 0, private val answer: (HttpAsk) -> HttpReply) {
    private val server: ServerSocket? =
        runCatching { ServerSocket(preferredPort, 16) }.recoverCatching { ServerSocket(0, 16) }.getOrNull()
    val port: Int? get() = server?.localPort

    fun start() {
        val s = server ?: return
        thread(name = "mini-http", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                // Browsers open spare connections and leave them idle, so none may hold up the next.
                thread(isDaemon = true) { runCatching { c.use { it.soTimeout = 15_000; handle(it) } } }
            }
        }
    }

    fun stop() { runCatching { server?.close() } }

    private fun handle(c: Socket) {
        val input = c.getInputStream().buffered()
        val lines = (readHead(input) ?: return).split("\r\n")
        val (method, target) = lines[0].split(' ').let { if (it.size < 2) return; it[0] to it[1] }
        val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val r = if (length !in 0..8_000_000) HttpReply(413, "Too big") else {
            val body = if (length > 0) String(readExactly(input, length), Charsets.UTF_8) else ""
            answer(HttpAsk(method, target.substringBefore('?'), form(target.substringAfter('?', "")), headers, body))
        }
        val bytes = r.text.toByteArray(Charsets.UTF_8)
        val type = if (r.text.startsWith("<!")) "text/html" else if (r.text.startsWith("{")) "application/json" else "text/plain"
        val head = "HTTP/1.1 ${r.status} Streambox\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        c.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
    }

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (!sb.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0 || sb.length > 16_000) return null
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var at = 0
        while (at < n) {
            val r = input.read(out, at, n - at)
            if (r < 0) throw IOException("The connection dropped")
            at += r
        }
        return out
    }

    companion object {
        fun form(s: String): Map<String, String> = s.split('&').filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
    }
}
