package com.streambox.app.data

import android.util.Base64
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import kotlinx.coroutines.async

/**
 * Android's debugging connection, spoken directly: enough of it to put an app on a Fire TV on the same
 * Wi-Fi. The TV has to have "ADB debugging" turned on, and shows a prompt before it trusts this phone.
 */
class Adb(host: String, port: Int = 5555, onAsk: () -> Unit = {}) : AutoCloseable {
    private val socket = Socket().apply { connect(InetSocketAddress(host, port), 4000); soTimeout = 10_000; tcpNoDelay = true }
    private val input = DataInputStream(socket.getInputStream().buffered(64 * 1024))
    private val out = socket.getOutputStream()
    private var most = 4096
    private var nextId = 1

    private class Msg(val cmd: Int, val a: Int, val b: Int, val data: ByteArray)

    init {
        try {
            send(CNXN, 0x01000000, 256 * 1024, "host::\u0000".toByteArray())
            var signed = false
            while (true) {
                val m = read()
                if (m.cmd == CNXN) { most = m.b.coerceIn(4096, 256 * 1024); break }
                if (m.cmd != AUTH) throw IOException("That device doesn't offer the older kind of ADB debugging")
                if (!signed) { signed = true; send(AUTH, 2, 0, sign(m.data)) }
                else {
                    send(AUTH, 3, 0, publicKey())
                    onAsk()
                    socket.soTimeout = 90_000 // someone has to press OK on the TV
                }
            }
            socket.soTimeout = 120_000
        } catch (e: Exception) { socket.close(); throw e }
    }

    override fun close() = socket.close()

    /** Runs a service such as "shell:ls", sending [body] to it if there is one, and returns what it says. */
    fun run(service: String, body: InputStream? = null, sent: (Long) -> Unit = {}): String {
        val id = nextId++
        val reply = java.io.ByteArrayOutputStream()
        send(OPEN, id, 0, "$service\u0000".toByteArray())
        var first = read()
        while (first.b != id) first = read() // left over from an earlier exchange
        if (first.cmd != OKAY) throw IOException("The device refused (${Integer.toHexString(first.cmd)})")
        val remote = first.a
        var total = 0L
        val buf = ByteArray(most)
        var closed = false
        fun take(m: Msg): Boolean { // true for the go-ahead to send more
            if (m.b != id) return false
            when (m.cmd) {
                WRTE -> { reply.write(m.data); send(OKAY, id, remote, ByteArray(0)) }
                CLSE -> closed = true
                OKAY -> return true
            }
            return false
        }
        while (body != null && !closed) {
            val n = body.read(buf)
            if (n < 0) break
            send(WRTE, id, remote, buf.copyOf(n))
            while (!closed && !take(read())) { }
            total += n
            sent(total)
        }
        while (!closed) take(read())
        return reply.toString("UTF-8").trim()
    }

    /** Installs or updates an app, keeping its data. */
    fun install(apk: File, progress: (Float) -> Unit) {
        val size = apk.length()
        val said = apk.inputStream().use { run("exec:cmd package install -r -S $size", it) { n -> progress(n.toFloat() / size) } }
        if (!said.contains("Success")) throw IOException(
            if ("UPDATE_INCOMPATIBLE" in said) "A different copy of Streambox is already on it. Remove that one first."
            else if ("INSUFFICIENT_STORAGE" in said) "It doesn't have enough free space."
            else "It wouldn't install: ${said.take(200)}")
    }

    private fun send(cmd: Int, a: Int, b: Int, data: ByteArray) {
        val h = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        h.putInt(cmd).putInt(a).putInt(b).putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff }).putInt(cmd.inv()).put(data)
        out.write(h.array())
        out.flush()
    }

    private fun read(): Msg {
        val h = ByteArray(24)
        input.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.getInt(); val a0 = b.getInt(); val a1 = b.getInt(); val n = b.getInt()
        if (n !in 0..1_048_576) throw IOException("Unexpected reply")
        return Msg(cmd, a0, a1, ByteArray(n).also { input.readFully(it) })
    }

    companion object {
        private const val CNXN = 0x4e584e43
        private const val AUTH = 0x48545541
        private const val OPEN = 0x4e45504f
        private const val OKAY = 0x59414b4f
        private const val CLSE = 0x45534c43
        private const val WRTE = 0x45545257
        private val sha1Prefix = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

        private fun key(): RSAPrivateCrtKey {
            Repo.prefs.adbKey?.let { s ->
                return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(s, Base64.NO_WRAP))) as RSAPrivateCrtKey
            }
            val k: PrivateKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
            Repo.prefs.adbKey = Base64.encodeToString(k.encoded, Base64.NO_WRAP)
            return key()
        }

        internal fun sign(token: ByteArray): ByteArray =
            Signature.getInstance("NONEwithRSA").run { initSign(key()); update(sha1Prefix + token); sign() }

        /** The key laid out the way Android keeps it: word count, n0inv, modulus, R squared, exponent. */
        internal fun publicKey(): ByteArray {
            val k = key()
            val n = k.modulus
            val r32 = BigInteger.ONE.shiftLeft(32)
            fun little(v: BigInteger): ByteArray { val b = v.toByteArray().reversedArray(); return ByteArray(256) { if (it < b.size) b[it] else 0 } }
            val b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(64).putInt(r32.subtract(n.mod(r32).modInverse(r32)).toInt())
            b.put(little(n)).put(little(BigInteger.ONE.shiftLeft(4096).mod(n))).putInt(k.publicExponent.toInt())
            return (Base64.encodeToString(b.array(), Base64.NO_WRAP) + " streambox@phone\u0000").toByteArray()
        }

        /** Devices on this Wi-Fi that answer on the debugging port. */
        suspend fun look(ctx: android.content.Context): List<String> = kotlinx.coroutines.coroutineScope {
            val me = PairServer.localAddress(ctx) ?: return@coroutineScope emptyList()
            val net = me.substringBeforeLast('.')
            val gate = kotlinx.coroutines.sync.Semaphore(48)
            (1..254).map { "$net.$it" }.filter { it != me }.map { ip ->
                async(kotlinx.coroutines.Dispatchers.IO) {
                    gate.acquire()
                    try { Socket().use { it.connect(InetSocketAddress(ip, 5555), 700) }; ip } catch (e: IOException) { null } finally { gate.release() }
                }
            }.mapNotNull { it.await() }
        }
    }
}
