package com.streambox.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Setting up a TV from a phone on the same Wi-Fi. While the setup screen is open the TV runs a tiny
 * web server; its QR code opens a page on the phone with a login form, or hands over to Streambox
 * there. Nothing is accepted without the random code from the TV's screen.
 */
class PairServer(ctx: Context, private val onEvent: (Event) -> Unit) {
    sealed interface Event {
        data object Working : Event
        class LoggedIn(val profile: Profile) : Event
        class Received(val backup: BackupFile) : Event
        class Failed(val message: String) : Event
    }

    val code: String = SecureRandom().let { r -> String(CharArray(6) { LETTERS[r.nextInt(LETTERS.length)] }) }
    private val ip: String? = localAddress(ctx)
    private val server: ServerSocket? = if (ip == null) null else runCatching { ServerSocket(0, 8) }.getOrNull()
    /** Address for the QR code, or null when there's no network. */
    val url: String? = server?.let { "http://$ip:${it.localPort}/?k=$code" }
    @Volatile private var wrong = 0
    @Volatile private var done = false

    fun start() {
        val s = server ?: return
        thread(name = "pair-server", isDaemon = true) {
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
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val (method, target) = lines[0].split(' ').let { if (it.size < 2) return; it[0] to it[1] }
        val path = target.substringBefore('?')
        if (path != "/" && path != "/login" && path != "/backup") return reply(c, 404, "Not found")
        if (done || wrong >= 30) return reply(c, 410, page("Setup has finished", "Open the setup screen on your TV again for a new code."))
        if (form(target.substringAfter('?', ""))["k"]?.uppercase() != code) {
            wrong++
            return reply(c, 403, page("That code doesn't match", "Scan the code on your TV again."))
        }
        if (method == "GET") return reply(c, 200, setupPage())
        if (method != "POST") return reply(c, 405, "Not allowed")
        val length = lines.firstOrNull { it.startsWith("content-length:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        if (length !in 1..8_000_000) return reply(c, 413, "Too big")
        accept(c, path, String(readExactly(input, length), Charsets.UTF_8))
    }

    @Synchronized
    private fun accept(c: Socket, path: String, body: String) {
        if (done) return reply(c, 410, "Setup has finished")
        try {
            onEvent(Event.Working)
            if (path == "/backup") {
                val b = Backup.parse(body)
                done = true
                reply(c, 200, "OK")
                onEvent(Event.Received(b))
            } else {
                val f = form(body)
                val p = Profile(
                    name = f["name"].orEmpty().trim().ifEmpty { "My IPTV" }, serverUrl = normalizeServer(f["server"].orEmpty()),
                    username = f["user"].orEmpty().trim(), password = f["pass"].orEmpty(),
                    isDefault = Repo.prefs.profiles.value.isEmpty(),
                )
                if (p.serverUrl.isEmpty() || p.username.isEmpty() || p.password.isEmpty()) throw IOException("The server address, username and password are all needed.")
                runBlocking { XtreamClient(p, Repo.http).account() }
                Repo.prefs.upsert(p)
                done = true
                reply(c, 200, page("You're in", "Streambox is ready on your TV. You can close this page."))
                onEvent(Event.LoggedIn(p))
            }
        } catch (e: Exception) {
            val why = e.message ?: "Something went wrong"
            onEvent(Event.Failed(why))
            reply(c, 400, if (path == "/backup") why else page("That didn't work", "$why Go back and try again."))
        }
    }

    private fun reply(c: Socket, status: Int, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val type = if (text.startsWith("<!")) "text/html" else "text/plain"
        val head = "HTTP/1.1 $status Streambox\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        c.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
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

    private fun form(s: String): Map<String, String> = s.split('&').filter { '=' in it }.associate {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(title: String, text: String) = shell("<h1>${esc(title)}</h1><p>${esc(text)}</p>")

    private fun setupPage() = shell(
        """<h1>Set up your TV</h1><p>Check that your TV shows the code <b>$code</b>.</p>
<a class="b" href="streambox://send?to=$ip:${server?.localPort}&k=$code">Send from Streambox on this phone</a>
<p class="s">Copies your profiles, favourites, presets and alerts.</p>
<h2>Or type your login</h2><form method="post" action="/login?k=$code">
<label>Name<input name="name" placeholder="My IPTV"></label>
<label>Server address<input name="server" type="url" inputmode="url" autocapitalize="off" autocorrect="off" placeholder="http://provider.example:8080" required></label>
<label>Username<input name="user" autocapitalize="off" autocorrect="off" autocomplete="off" required></label>
<label>Password<input name="pass" type="password" autocomplete="off" required></label>
<button class="b">Sign in on the TV</button></form>"""
    )

    private fun shell(body: String) = """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Streambox TV setup</title><style>
body{background:#000;color:#fff;font:17px/1.5 system-ui,sans-serif;margin:0 auto;max-width:440px;padding:28px 20px}h1{font-size:26px;margin:0 0 6px}h2{font-size:18px;margin:32px 0 4px}p{color:#b4b4b4;margin:6px 0 20px}.s{font-size:14px;margin-top:8px}
label{display:block;color:#b4b4b4;font-size:14px;margin:14px 0}input{box-sizing:border-box;width:100%;margin-top:4px;padding:13px;border:1px solid #444;border-radius:10px;background:#1c1c1c;color:#fff;font-size:17px}
.b{display:block;box-sizing:border-box;width:100%;border:0;border-radius:12px;background:#c62f2f;color:#fff;font-size:17px;font-weight:600;padding:15px;text-align:center;text-decoration:none}</style></head><body>$body</body></html>"""

    companion object {
        private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

        fun localAddress(ctx: Context): String? {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            return cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }
    }
}

/** The phone's side: "streambox://send?to=192.168.1.20:40123&k=ABC234", opened from the TV's page. */
class SendTarget(val host: String, val port: Int, val code: String) {
    suspend fun send() = withContext(Dispatchers.IO) {
        val body = Json.encodeToString(Repo.prefs.exportBackup(Backup.APP)).toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("http://$host:$port/backup?k=$code").post(body).build()
        Repo.http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException(if (r.code == 400) r.body?.string() else "Your TV has closed the setup screen. Open it again and rescan.")
        }
    }

    companion object {
        /** Null unless it names a device on a home network, so a web page can't send your login elsewhere. */
        fun from(uri: Uri?): SendTarget? {
            if (uri?.scheme != "streambox" || uri.host != "send") return null
            return parse(uri.getQueryParameter("to").orEmpty(), uri.getQueryParameter("k").orEmpty())
        }

        fun parse(to: String, code: String): SendTarget? {
            val port = to.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val parts = to.substringBefore(':').split('.').map { p -> p.toIntOrNull()?.takeIf { it in 0..255 && p.length <= 3 } ?: return null }
            if (parts.size != 4 || !Regex("[A-Z0-9]{6}").matches(code)) return null
            val (a, b) = parts
            val home = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
            return if (home) SendTarget(parts.joinToString("."), port, code) else null
        }
    }
}
