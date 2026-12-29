package com.streambox.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Inet4Address
import java.security.SecureRandom

private val random = SecureRandom()
/** Letters and digits that can't be mistaken for each other. */
fun randomText(n: Int, from: String = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789") = String(CharArray(n) { from[random.nextInt(from.length)] })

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

    val code: String = randomText(6)
    private val ip: String? = localAddress(ctx)
    private val http = MiniHttp { ask -> answer(ask) }
    /** Address for the QR code, or null when there's no network. */
    val url: String? = if (ip == null || http.port == null) null else "http://$ip:${http.port}/?k=$code"
    @Volatile private var wrong = 0
    @Volatile private var done = false

    fun start() { if (url != null) http.start() }
    fun stop() = http.stop()

    private fun answer(ask: HttpAsk): HttpReply {
        if (ask.path != "/" && ask.path != "/login" && ask.path != "/backup") return HttpReply(404, "Not found")
        if (done || wrong >= 30) return HttpReply(410, page("Setup has finished", "Open the setup screen on your TV again for a new code."))
        if (ask.query["k"]?.uppercase() != code) {
            wrong++
            return HttpReply(403, page("That code doesn't match", "Scan the code on your TV again."))
        }
        return when (ask.method) {
            "GET" -> HttpReply(200, setupPage())
            "POST" -> accept(ask)
            else -> HttpReply(405, "Not allowed")
        }
    }

    @Synchronized
    private fun accept(ask: HttpAsk): HttpReply {
        if (done) return HttpReply(410, "Setup has finished")
        val fromApp = ask.path == "/backup"
        return try {
            onEvent(Event.Working)
            if (fromApp) {
                val b = Backup.parse(ask.body)
                done = true
                onEvent(Event.Received(b))
                // The phone can play things here from now on, without pairing again.
                HttpReply(200, TvLink.inviteJson(ask.headers["x-phone"] ?: "Phone", ask.headers["x-phone-id"].orEmpty(), ip.orEmpty()))
            } else {
                val f = MiniHttp.form(ask.body)
                val p = Profile(
                    name = f["name"].orEmpty().trim().ifEmpty { "My IPTV" }, serverUrl = normalizeServer(f["server"].orEmpty()),
                    username = f["user"].orEmpty().trim(), password = f["pass"].orEmpty(),
                    isDefault = Repo.prefs.profiles.value.isEmpty(),
                )
                if (p.serverUrl.isEmpty() || p.username.isEmpty() || p.password.isEmpty()) throw IOException("The server address, username and password are all needed.")
                runBlocking { XtreamClient(p, Repo.http).account() }
                Repo.prefs.upsert(p)
                done = true
                onEvent(Event.LoggedIn(p))
                HttpReply(200, page("You're in", "Streambox is ready on your TV. You can close this page."))
            }
        } catch (e: Exception) {
            val why = e.message ?: "Something went wrong"
            onEvent(Event.Failed(why))
            HttpReply(400, if (fromApp) why else page("That didn't work", "$why Go back and try again."))
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(title: String, text: String) = shell("<h1>${esc(title)}</h1><p>${esc(text)}</p>")

    private fun setupPage() = shell(
        """<h1>Set up your TV</h1><p>Check that your TV shows the code <b>$code</b>.</p>
<a class="b" href="streambox://send?to=$ip:${http.port}&k=$code">Send from Streambox on this phone</a>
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
        val req = Request.Builder().url("http://$host:$port/backup?k=$code").header("X-Phone", deviceName(Repo.app)).header("X-Phone-Id", Repo.prefs.tvId).post(body).build()
        Repo.http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException(if (r.code == 400) r.body?.string() else "Your TV has closed the setup screen. Open it again and rescan.")
            runCatching { Json.decodeFromString<LinkedTv>(r.body!!.string()) }.onSuccess { Repo.prefs.saveTv(it) }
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
