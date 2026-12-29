package uk.family.doorbell

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * A small live RTSP player: H.264 or H.265 video to a Surface through the box's video chip, AAC sound to the TV.
 * Frames are shown the moment they are decoded, so the picture stays close to "now".
 *
 * Written by hand because the doorbell's small stream leaves the "fmtp" line out of its description, and
 * Media3's RTSP player refuses such streams ("missing attribute fmtp"). The details it wants arrive inside
 * the video itself, which is what this player uses.
 */
class LivePlayer(
    private val url: String,
    private val surface: Surface,
    /** The stream's expected size, so the decoder sets aside enough room for its largest frames. */
    private val width: Int,
    private val height: Int,
    private val listener: Listener,
) {
    interface Listener {
        fun onFirstFrame()
        fun onVideoSize(width: Int, height: Int)
        fun onError(message: String)
    }

    @Volatile private var running = true
    @Volatile private var conn: RtspConn? = null
    @Volatile private var track: AudioTrack? = null
    private val thread = Thread({ run() }, "doorbell-live")

    fun start() = thread.start()

    /** Stops and waits briefly for the decoder to let go of the screen surface, so a new player can take it. */
    fun stop() {
        running = false
        conn?.close()
        if (Thread.currentThread() !== thread) try { thread.join(800) } catch (_: InterruptedException) {}
    }

    fun setMuted(muted: Boolean) {
        try { track?.setVolume(if (muted) 0f else 1f) } catch (_: Exception) {}
    }

    // ---- video state ----
    private var video: MediaCodec? = null
    private var hevc = false
    private val au = FrameBuffer(64 * 1024)
    private var auTs = -1L
    private var auHasSps = false
    private var started = false
    private var firstFrame = false
    private val info = MediaCodec.BufferInfo()

    // ---- audio state ----
    private var audio: MediaCodec? = null
    private val audioInfo = MediaCodec.BufferInfo()

    private fun run() {
        try {
            val u = Uri.parse(url)
            val host = u.host ?: throw IllegalArgumentException("bad stream address")
            val port = if (u.port > 0) u.port else 554
            val userInfo = u.encodedUserInfo.orEmpty()
            val user = Uri.decode(userInfo.substringBefore(":"))
            val pass = Uri.decode(userInfo.substringAfter(":", ""))
            val uri = "rtsp://$host:$port${u.encodedPath.orEmpty()}" + (u.encodedQuery?.let { "?$it" } ?: "")

            val c = RtspConn(host, port, user, pass, 8000)
            conn = c
            val d = c.request("DESCRIBE", uri, "Accept: application/sdp\r\n")
            if (d.status != 200) throw IllegalStateException("stream refused (${d.status})")
            val base = (d.headers["content-base"] ?: uri).trimEnd('/')

            var videoControl: String? = null
            var audioControl: String? = null
            var audioRate = 16000
            var audioChannels = 1
            var audioConfig: ByteArray? = null
            for (sec in d.body.split("m=").drop(1)) {
                if (sec.contains("a=sendonly")) continue // that is the talk track
                val control = sec.lines().firstOrNull { it.startsWith("a=control:") }?.substringAfter(":")?.trim() ?: continue
                if (sec.startsWith("video") && sec.contains("H264", ignoreCase = true)) { videoControl = control; hevc = false }
                if (sec.startsWith("video") && (sec.contains("H265", ignoreCase = true) || sec.contains("HEVC", ignoreCase = true))) { videoControl = control; hevc = true }
                if (sec.startsWith("audio") && sec.contains("MPEG4-GENERIC", ignoreCase = true)) {
                    audioControl = control
                    Regex("MPEG4-GENERIC/(\\d+)(?:/(\\d+))?", RegexOption.IGNORE_CASE).find(sec)?.let {
                        audioRate = it.groupValues[1].toInt()
                        audioChannels = it.groupValues[2].toIntOrNull() ?: 1
                    }
                    Regex("config=([0-9A-Fa-f]+)").find(sec)?.let { m ->
                        audioConfig = m.groupValues[1].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    }
                }
            }
            val vc = videoControl ?: throw IllegalStateException("no H.264 or H.265 video in the stream")
            fun full(control: String) = if (control.startsWith("rtsp://")) control else "$base/$control"

            if (c.request("SETUP", full(vc), "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n").status != 200)
                throw IllegalStateException("video setup refused")
            var haveAudio = false
            val ac = audioControl
            val cfg = audioConfig
            if (ac != null && cfg != null) {
                haveAudio = c.request("SETUP", full(ac), "Transport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n").status == 200
            }
            if (c.request("PLAY", uri, "Range: npt=0.000-\r\n").status != 200) throw IllegalStateException("play refused")

            startVideo()
            if (haveAudio) startAudio(audioRate, audioChannels, cfg!!)

            val pkt = RtspConn.Packet()
            var lastKeepalive = SystemClock.elapsedRealtime()
            while (running) {
                c.readPacket(pkt)
                when (pkt.channel) {
                    0 -> if (hevc) onHevcRtp(pkt.data, pkt.length) else onVideoRtp(pkt.data, pkt.length)
                    2 -> if (haveAudio) onAudioRtp(pkt.data, pkt.length)
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastKeepalive > 15_000) {
                    c.out.write(c.build("GET_PARAMETER", uri))
                    c.out.flush()
                    lastKeepalive = now
                }
            }
            try { c.out.write(c.build("TEARDOWN", uri)); c.out.flush() } catch (_: Exception) {}
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "live view error: $e")
                listener.onError(e.message ?: e.toString())
            }
        } finally {
            conn?.close()
            try { video?.stop() } catch (_: Exception) {}
            try { video?.release() } catch (_: Exception) {}
            try { audio?.stop() } catch (_: Exception) {}
            try { audio?.release() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
            track = null
        }
    }

    // ---- video ----

    private fun startVideo() {
        val mime = if (hevc) "video/hevc" else "video/avc"
        val w = if (width > 0) width else 640
        val h = if (height > 0) height else 480
        val f = MediaFormat.createVideoFormat(mime, w, h)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(512 * 1024, w * h / 2))
        // The real size comes from the stream itself; the decoder adapts when the first frame arrives.
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(f, surface, null, 0)
        codec.start()
        video = codec
    }

    /** One RTP packet of H.264: put the pieces back into whole frames and hand each frame to the decoder. */
    private fun onVideoRtp(p: ByteArray, length: Int) {
        var len = length
        if (len < 13) return
        val marker = p[1].toInt() and 0x80 != 0
        val ts = ((p[4].toLong() and 0xFF) shl 24) or ((p[5].toLong() and 0xFF) shl 16) or ((p[6].toLong() and 0xFF) shl 8) or (p[7].toLong() and 0xFF)
        var off = 12 + (p[0].toInt() and 0x0F) * 4
        if (p[0].toInt() and 0x10 != 0) off += 4 + (((p[off + 2].toInt() and 0xFF) shl 8) or (p[off + 3].toInt() and 0xFF)) * 4
        if (p[0].toInt() and 0x20 != 0) len -= p[len - 1].toInt() and 0xFF
        if (off >= len) return

        if (ts != auTs && au.size() > 0) flushFrame()
        auTs = ts
        val type = p[off].toInt() and 0x1F
        when {
            type in 1..23 -> writeNal(type, p, off, len - off)
            type == 24 -> { // several small units in one packet
                var o = off + 1
                while (o + 2 <= len) {
                    val size = ((p[o].toInt() and 0xFF) shl 8) or (p[o + 1].toInt() and 0xFF)
                    if (size <= 0 || o + 2 + size > len) break
                    writeNal(p[o + 2].toInt() and 0x1F, p, o + 2, size)
                    o += 2 + size
                }
            }
            type == 28 -> { // one large unit split across packets
                if (off + 2 > len) return
                val h = p[off + 1].toInt()
                if (h and 0x80 != 0) {
                    val real = h and 0x1F
                    if (real == 7) auHasSps = true
                    au.write(START_CODE)
                    au.write((p[off].toInt() and 0xE0) or real)
                }
                au.write(p, off + 2, len - off - 2)
            }
        }
        if (marker) flushFrame()
    }

    /**
     * One RTP packet of H.265. Same idea as H.264 with a two-byte unit header: type 48 packs several units
     * into one packet, type 49 splits one unit across packets. Type 33 is the stream's settings (SPS).
     */
    private fun onHevcRtp(p: ByteArray, length: Int) {
        var len = length
        if (len < 15) return
        val marker = p[1].toInt() and 0x80 != 0
        val ts = ((p[4].toLong() and 0xFF) shl 24) or ((p[5].toLong() and 0xFF) shl 16) or ((p[6].toLong() and 0xFF) shl 8) or (p[7].toLong() and 0xFF)
        var off = 12 + (p[0].toInt() and 0x0F) * 4
        if (p[0].toInt() and 0x10 != 0) off += 4 + (((p[off + 2].toInt() and 0xFF) shl 8) or (p[off + 3].toInt() and 0xFF)) * 4
        if (p[0].toInt() and 0x20 != 0) len -= p[len - 1].toInt() and 0xFF
        if (off + 2 >= len) return

        if (ts != auTs && au.size() > 0) flushFrame()
        auTs = ts
        val type = (p[off].toInt() shr 1) and 0x3F
        when (type) {
            48 -> {
                var o = off + 2
                while (o + 2 <= len) {
                    val size = ((p[o].toInt() and 0xFF) shl 8) or (p[o + 1].toInt() and 0xFF)
                    if (size <= 0 || o + 2 + size > len) break
                    if ((p[o + 2].toInt() shr 1) and 0x3F == 33) auHasSps = true
                    au.write(START_CODE)
                    au.write(p, o + 2, size)
                    o += 2 + size
                }
            }
            49 -> {
                if (off + 3 > len) return
                val h = p[off + 2].toInt()
                if (h and 0x80 != 0) {
                    val real = h and 0x3F
                    if (real == 33) auHasSps = true
                    au.write(START_CODE)
                    au.write((p[off].toInt() and 0x81) or (real shl 1))
                    au.write(p[off + 1].toInt())
                }
                au.write(p, off + 3, len - off - 3)
            }
            else -> {
                if (type == 33) auHasSps = true
                au.write(START_CODE)
                au.write(p, off, len - off)
            }
        }
        if (marker) flushFrame()
    }

    private fun writeNal(type: Int, p: ByteArray, off: Int, len: Int) {
        if (type == 7) auHasSps = true
        au.write(START_CODE)
        au.write(p, off, len)
    }

    private fun flushFrame() {
        val codec = video ?: return
        val size = au.size()
        // Start at the first frame that carries the stream's settings (it comes with a keyframe).
        if (!started && auHasSps) started = true
        if (started && size > 0) {
            val i = codec.dequeueInputBuffer(20_000)
            if (i >= 0) {
                val buf: ByteBuffer = codec.getInputBuffer(i)!!
                if (size <= buf.capacity()) {
                    buf.clear()
                    buf.put(au.bytes(), 0, size)
                    codec.queueInputBuffer(i, 0, size, auTs * 1000 / 90, 0)
                } else {
                    codec.queueInputBuffer(i, 0, 0, 0, 0)
                }
            }
        }
        au.reset()
        auHasSps = false
        while (true) {
            val o = codec.dequeueOutputBuffer(info, 0)
            if (o >= 0) {
                codec.releaseOutputBuffer(o, true)
                if (!firstFrame) { firstFrame = true; listener.onFirstFrame() }
            } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                var w = f.getInteger(MediaFormat.KEY_WIDTH)
                var h = f.getInteger(MediaFormat.KEY_HEIGHT)
                if (f.containsKey("crop-right") && f.containsKey("crop-left")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                listener.onVideoSize(w, h)
            } else break
        }
    }

    // ---- sound from the door ----

    private fun startAudio(rate: Int, channels: Int, config: ByteArray) {
        val f = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, channels)
        f.setByteBuffer("csd-0", ByteBuffer.wrap(config))
        val codec = MediaCodec.createDecoderByType("audio/mp4a-latm")
        codec.configure(f, null, null, 0)
        codec.start()
        audio = codec
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, rate * 2 * channels / 2)) // about half a second
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t
    }

    /** One RTP packet of AAC ("AAC-hbr" layout): a short table of sizes, then the audio frames. */
    private fun onAudioRtp(p: ByteArray, len: Int) {
        val codec = audio ?: return
        var off = 12 + (p[0].toInt() and 0x0F) * 4
        if (off + 2 > len) return
        val ts = ((p[4].toLong() and 0xFF) shl 24) or ((p[5].toLong() and 0xFF) shl 16) or ((p[6].toLong() and 0xFF) shl 8) or (p[7].toLong() and 0xFF)
        val headerBits = ((p[off].toInt() and 0xFF) shl 8) or (p[off + 1].toInt() and 0xFF)
        val count = headerBits / 16
        var data = off + 2 + (headerBits + 7) / 8
        off += 2
        for (k in 0 until count) {
            val size = (((p[off].toInt() and 0xFF) shl 8) or (p[off + 1].toInt() and 0xFF)) shr 3
            off += 2
            if (size <= 0 || data + size > len) break
            val i = codec.dequeueInputBuffer(0)
            if (i >= 0) {
                val buf = codec.getInputBuffer(i)!!
                buf.clear()
                buf.put(p, data, size)
                codec.queueInputBuffer(i, 0, size, ts * 1000, 0)
            }
            data += size
        }
        while (true) {
            val o = codec.dequeueOutputBuffer(audioInfo, 0)
            if (o < 0) break
            val out = codec.getOutputBuffer(o)
            // Never block the network thread on sound: if the TV is behind, drop the extra.
            if (out != null && audioInfo.size > 0) track?.write(out, audioInfo.size, AudioTrack.WRITE_NON_BLOCKING)
            codec.releaseOutputBuffer(o, false)
        }
    }

    companion object {
        const val TAG = "DOORBELL"
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}

/** A growable byte buffer whose contents can be read without copying (one video frame at a time). */
private class FrameBuffer(size: Int) : ByteArrayOutputStream(size) {
    fun bytes(): ByteArray = buf
}
