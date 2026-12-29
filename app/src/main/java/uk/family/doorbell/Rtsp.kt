package uk.family.doorbell

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/** Where the doorbell is and how to log in. Entered on the setup screen and kept in the app's private storage. */
object Config {
    @Volatile var host = ""
    @Volatile var user = ""
    @Volatile var password = ""
    @Volatile var rtspPort = 554
    @Volatile var onvifPort = 8000
    /** Path of the chosen stream on the doorbell, for example /Preview_01_sub. */
    @Volatile var streamPath = ""
    /** What the chosen stream is, for showing on the setup screen, for example "640x480". */
    @Volatile var streamLabel = ""
    /** Whether a doorbell press should open the door view over whatever is on the TV. */
    @Volatile var popup = true

    val configured: Boolean get() = host.isNotEmpty() && streamPath.isNotEmpty()

    val streamUrl: String
        get() = "rtsp://${Uri.encode(user)}:${Uri.encode(password)}@$host:$rtspPort$streamPath"

    /** The talk track hangs off the same stream address. */
    val talkUri: String get() = "rtsp://$host:$rtspPort$streamPath"

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("doorbell", Context.MODE_PRIVATE)
        host = p.getString("host", "") ?: ""
        user = p.getString("user", "") ?: ""
        password = p.getString("password", "") ?: ""
        rtspPort = p.getInt("rtspPort", 554)
        onvifPort = p.getInt("onvifPort", 8000)
        streamPath = p.getString("streamPath", "") ?: ""
        streamLabel = p.getString("streamLabel", "") ?: ""
        popup = p.getBoolean("popup", true)
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences("doorbell", Context.MODE_PRIVATE).edit()
            .putString("host", host).putString("user", user).putString("password", password)
            .putInt("rtspPort", rtspPort).putInt("onvifPort", onvifPort)
            .putString("streamPath", streamPath).putString("streamLabel", streamLabel)
            .putBoolean("popup", popup)
            .commit()
    }
}
fun md5Hex(s: String): String =
    MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

/** A minimal RTSP client connection with digest login, enough for the talk (backchannel) session. */
class RtspConn(host: String, port: Int, private val user: String, private val pass: String, timeoutMs: Int = 5000) {
    class Resp(val status: Int, val headers: Map<String, String>, val body: String)

    val socket = Socket().apply {
        connect(InetSocketAddress(host, port), 4000)
        soTimeout = timeoutMs
        tcpNoDelay = true
    }
    private val inp = BufferedInputStream(socket.getInputStream())
    val out = socket.getOutputStream()
    private var cseq = 0
    private var realm: String? = null
    private var nonce: String? = null
    var session: String? = null

    private fun auth(method: String, uri: String): String {
        val n = nonce ?: return ""
        val ha1 = md5Hex("$user:$realm:$pass")
        val ha2 = md5Hex("$method:$uri")
        val resp = md5Hex("$ha1:$n:$ha2")
        return "Authorization: Digest username=\"$user\", realm=\"$realm\", nonce=\"$n\", uri=\"$uri\", response=\"$resp\"\r\n"
    }

    /** Builds a request without sending it. */
    fun build(method: String, uri: String, extra: String = ""): ByteArray {
        cseq++
        val sb = StringBuilder()
        sb.append("$method $uri RTSP/1.0\r\nCSeq: $cseq\r\nUser-Agent: FrontDoorTV\r\n")
        sb.append(auth(method, uri)).append(extra)
        session?.let { sb.append("Session: $it\r\n") }
        sb.append("\r\n")
        return sb.toString().toByteArray()
    }

    /** Sends a request and reads the reply, logging in on the first 401. */
    fun request(method: String, uri: String, extra: String = ""): Resp {
        var last: Resp? = null
        for (attempt in 0 until 2) {
            out.write(build(method, uri, extra))
            out.flush()
            val r = read()
            last = r
            val challenge = r.headers["www-authenticate"]
            if (r.status == 401 && challenge != null && attempt == 0) {
                realm = Regex("realm=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1)
                nonce = Regex("nonce=\"([^\"]*)\"").find(challenge)?.groupValues?.get(1)
                continue
            }
            r.headers["session"]?.let { session = it.substringBefore(";") }
            return r
        }
        return last!!
    }

    private fun readByte(): Int {
        val b = inp.read()
        if (b < 0) throw IOException("doorbell closed the connection")
        return b
    }

    private fun read(): Resp {
        while (true) {
            val first = readByte()
            if (first == '$'.code) { readInterleaved(null); continue }
            return readText(first)
        }
    }

    /** Reads the rest of an interleaved packet (after its "$"). Returns the channel; fills [into] when given. */
    private fun readInterleaved(into: Packet?): Int {
        val channel = readByte()
        val len = (readByte() shl 8) or readByte()
        val buf = into?.also { if (it.data.size < len) it.data = ByteArray(len) }?.data ?: ByteArray(len)
        var got = 0
        while (got < len) {
            val r = inp.read(buf, got, len - got)
            if (r < 0) throw IOException("doorbell closed the connection")
            got += r
        }
        into?.channel = channel
        into?.length = len
        return channel
    }

    class Packet { var channel = 0; var length = 0; var data = ByteArray(2048) }

    /** Blocks until the next media packet arrives, quietly consuming any text replies (to keepalives). */
    fun readPacket(into: Packet) {
        while (true) {
            val first = readByte()
            if (first == '$'.code) { readInterleaved(into); return }
            readText(first)
        }
    }

    private fun readText(first: Int): Resp {
        val head = ByteArrayOutputStream()
        head.write(first)
        var last4 = first
        while (last4 != 0x0D0A0D0A) {
            val c = readByte()
            head.write(c)
            last4 = (last4 shl 8) or c
        }
        val lines = head.toString("ISO-8859-1").trim().split("\r\n")
        val status = lines[0].split(" ").getOrNull(1)?.toIntOrNull() ?: 0
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val n = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = inp.read(body, got, n - got)
            if (r < 0) throw IOException("doorbell closed the connection")
            got += r
        }
        return Resp(status, headers, String(body, Charsets.ISO_8859_1))
    }

    /** Throws away whatever the doorbell sends from now on, so its replies never block the socket. */
    fun drainInBackground() {
        Thread {
            try {
                socket.soTimeout = 0
                val buf = ByteArray(2048)
                while (inp.read(buf) >= 0) { /* discard */ }
            } catch (_: IOException) {
            }
        }.apply { isDaemon = true; start() }
    }

    fun close() {
        try { socket.close() } catch (_: IOException) {}
    }
}
