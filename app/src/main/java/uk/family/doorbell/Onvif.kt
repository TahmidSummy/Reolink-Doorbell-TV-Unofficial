package uk.family.doorbell

import android.media.MediaCodecList
import android.util.Base64
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** One video stream the doorbell offers, as reported over ONVIF. */
class StreamInfo(val name: String, val codec: String, val width: Int, val height: Int, val fps: Int, val path: String) {
    val mime: String get() = if (codec.equals("H265", true) || codec.equals("HEVC", true)) "video/hevc" else "video/avc"

    /** Whether this box has a decoder that accepts the stream's size. */
    fun playableHere(): Boolean {
        if (!codec.equals("H264", true) && mime != "video/hevc") return false
        return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } && try {
                info.getCapabilitiesForType(mime).videoCapabilities.isSizeSupported(width, height)
            } catch (_: Exception) { false }
        }
    }
}

class WrongLoginException : IOException("wrong username or password")

/** The few ONVIF calls the app needs, as plain SOAP over HTTP. */
object Onvif {
    private const val WSS = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss"

    fun serviceUrl(host: String, port: Int, service: String) = "http://$host:$port/onvif/$service"

    /** Sends one SOAP request with a password digest and returns the reply body. */
    fun call(url: String, user: String, password: String, action: String, body: String, timeoutMs: Int): String {
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.000'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val createdAt = fmt.format(Date())
        val sha = MessageDigest.getInstance("SHA-1")
        sha.update(nonce); sha.update(createdAt.toByteArray()); sha.update(password.toByteArray())
        val digest = Base64.encodeToString(sha.digest(), Base64.NO_WRAP)
        val env = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:a=\"http://www.w3.org/2005/08/addressing\"><s:Header>" +
            // Reolink answers PullMessages with HTTP 400 unless these two addressing headers are present.
            "<a:Action s:mustUnderstand=\"1\">$action</a:Action><a:To s:mustUnderstand=\"1\">${url.replace("&", "&amp;")}</a:To>" +
            "<wsse:Security xmlns:wsse=\"$WSS-wssecurity-secext-1.0.xsd\" xmlns:wsu=\"$WSS-wssecurity-utility-1.0.xsd\"><wsse:UsernameToken>" +
            "<wsse:Username>${xml(user)}</wsse:Username>" +
            "<wsse:Password Type=\"$WSS-username-token-profile-1.0#PasswordDigest\">$digest</wsse:Password>" +
            "<wsse:Nonce EncodingType=\"$WSS-soap-message-security-1.0#Base64Binary\">${Base64.encodeToString(nonce, Base64.NO_WRAP)}</wsse:Nonce>" +
            "<wsu:Created>$createdAt</wsu:Created></wsse:UsernameToken></wsse:Security>" +
            "</s:Header><s:Body>$body</s:Body></s:Envelope>"
        val (status, text) = rawPost(url, "application/soap+xml; charset=utf-8", env.toByteArray(), timeoutMs)
        if (status == 401 || text.contains("NotAuthorized", true) || text.contains("not authorized", true) ||
            text.contains("FailedAuthentication", true)) throw WrongLoginException()
        if (status != 200) throw IOException("ONVIF error $status")
        return text
    }

    /** Asks the doorbell which streams it offers. */
    fun streams(host: String, port: Int, user: String, password: String): List<StreamInfo> {
        val media = serviceUrl(host, port, "media_service")
        val body = call(media, user, password, "http://www.onvif.org/ver10/media/wsdl/GetProfiles",
            "<GetProfiles xmlns=\"http://www.onvif.org/ver10/media/wsdl\"/>", 10_000)
        val out = ArrayList<StreamInfo>()
        for (m in Regex("<(\\w+:)?Profiles\\b.*?</(\\w+:)?Profiles>", RegexOption.DOT_MATCHES_ALL).findAll(body)) {
            val p = m.value
            val token = Regex("token=\"([^\"]+)\"").find(p)?.groupValues?.get(1) ?: continue
            val name = Regex("<(?:\\w+:)?Name>([^<]+)<").find(p)?.groupValues?.get(1) ?: token
            val enc = Regex("VideoEncoderConfiguration.*?<(?:\\w+:)?Encoding>([^<]+)<.*?<(?:\\w+:)?Width>(\\d+)<.*?<(?:\\w+:)?Height>(\\d+)<",
                RegexOption.DOT_MATCHES_ALL).find(p) ?: continue
            val fps = Regex("<(?:\\w+:)?FrameRateLimit>(\\d+)<").find(p)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val uriBody = call(media, user, password, "http://www.onvif.org/ver10/media/wsdl/GetStreamUri",
                "<GetStreamUri xmlns=\"http://www.onvif.org/ver10/media/wsdl\"><StreamSetup>" +
                    "<Stream xmlns=\"http://www.onvif.org/ver10/schema\">RTP-Unicast</Stream>" +
                    "<Transport xmlns=\"http://www.onvif.org/ver10/schema\"><Protocol>RTSP</Protocol></Transport>" +
                    "</StreamSetup><ProfileToken>${xml(token)}</ProfileToken></GetStreamUri>", 10_000)
            val uri = Regex("<(?:\\w+:)?Uri>([^<]+)<").find(uriBody)?.groupValues?.get(1)?.replace("&amp;", "&") ?: continue
            // Keep only the path: the address and port to use are the ones the user entered.
            val path = "/" + uri.substringAfter("://").substringAfter("/", "")
            out.add(StreamInfo(name, enc.groupValues[1], enc.groupValues[2].toInt(), enc.groupValues[3].toInt(), fps, path))
        }
        return out
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /**
     * A plain HTTP POST over a raw socket, sent as one piece. The doorbell's small web server drops requests
     * whose headers and body arrive separately, which is how Android's own HTTP client sends them.
     */
    fun rawPost(url: String, contentType: String, body: ByteArray, timeoutMs: Int): Pair<Int, String> {
        val u = URL(url)
        val port = if (u.port > 0) u.port else 80
        Socket().use { s ->
            s.connect(InetSocketAddress(u.host, port), 5000)
            s.soTimeout = timeoutMs
            val head = "POST ${u.file} HTTP/1.1\r\nHost: ${u.host}:$port\r\nContent-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            s.getOutputStream().apply { write(head.toByteArray() + body); flush() }
            val text = String(s.getInputStream().readBytes(), Charsets.UTF_8) // the doorbell closes after its reply
            val split = text.indexOf("\r\n\r\n")
            if (split < 0) throw IOException("empty reply from the doorbell")
            val status = text.substringBefore("\r\n").split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            var payload = text.substring(split + 4)
            if (text.substring(0, split).contains("chunked", ignoreCase = true)) {
                val sb = StringBuilder()
                var i = 0
                while (i < payload.length) {
                    val eol = payload.indexOf("\r\n", i)
                    if (eol < 0) break
                    val n = payload.substring(i, eol).trim().substringBefore(";").toIntOrNull(16) ?: break
                    if (n == 0) break
                    sb.append(payload, eol + 2, minOf(payload.length, eol + 2 + n))
                    i = eol + 2 + n + 2
                }
                payload = sb.toString()
            }
            return Pair(status, payload)
        }
    }
}
