package uk.family.doorbell

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * One hold of the talk key: opens the doorbell's talk track (ONVIF backchannel over RTSP), sends the remote's
 * microphone as G.711 at 8 kHz, and closes it again on release.
 *
 * The connection is kept open only while talking, because the doorbell stays in "talk mode" (and may not chime)
 * for as long as a talk session exists, and drops audio silently after 30 s without a keepalive.
 */
class TalkSession(private val onState: (State) -> Unit) {
    enum class State { CONNECTING, TALKING, MIC_SILENT, FAILED, ENDED }

    @Volatile private var running = true
    private val thread = Thread({ run() }, "doorbell-talk")

    fun start() = thread.start()
    fun stop() { running = false }

    private fun openMic(): AudioRecord {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(minBuf, 16000)) // half a second of room
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("microphone unavailable") }
        rec.startRecording()
        return rec
    }

    private fun run() {
        var conn: RtspConn? = null
        var rec: AudioRecord? = null
        try {
            onState(State.CONNECTING)
            // Open the microphone first: the box only switches the remote's mic on for an app that starts
            // recording straight after a remote key press, and the mic then takes most of a second to wake.
            rec = openMic()

            // One talk connection at a time: a quick second press waits for the first one to finish closing.
            synchronized(LOCK) {
                if (!running) return
                val uri = Config.talkUri
                val require = "Require: www.onvif.org/ver20/backchannel\r\n"
                conn = RtspConn(Config.host, Config.rtspPort, Config.user, Config.password)
                val c = conn!!
                val d = c.request("DESCRIBE", uri, "Accept: application/sdp\r\n$require")
                if (d.status != 200) throw IllegalStateException("DESCRIBE ${d.status}")

                // The talk track is the audio section marked "sendonly".
                var control: String? = null
                var payloadType = 0
                var alaw = false
                for (sec in d.body.split("m=").drop(1)) {
                    if (!sec.startsWith("audio") || !sec.contains("a=sendonly")) continue
                    control = sec.lines().firstOrNull { it.startsWith("a=control:") }?.substringAfter(":")?.trim()
                    payloadType = sec.substringBefore("\n").trim().split(" ").getOrNull(3)?.toIntOrNull() ?: 0
                    alaw = sec.contains("PCMA", ignoreCase = true)
                }
                val ctl = control ?: throw IllegalStateException("doorbell offered no talk track")
                val trackUri = if (ctl.startsWith("rtsp://")) ctl else "$uri/$ctl"

                val s = c.request("SETUP", trackUri, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n$require")
                if (s.status != 200) throw IllegalStateException("SETUP ${s.status}")
                val channel = s.headers["transport"]?.substringAfter("interleaved=", "0")?.substringBefore("-")?.toIntOrNull() ?: 0
                if (!running) return
                val p = c.request("PLAY", uri, "Range: npt=0.000-\r\n$require")
                if (p.status != 200) throw IllegalStateException("PLAY ${p.status}")
                c.drainInBackground()
                onState(State.TALKING)

                val pcm = ShortArray(320)            // 20 ms at 16 kHz
                val packet = ByteArray(4 + 12 + 160) // "$" header + RTP header + 20 ms of G.711 at 8 kHz
                var seq = 0
                var ts = 0
                val ssrc = (System.nanoTime() and 0x7FFFFFFF).toInt()
                var envelope = 2000f
                val began = SystemClock.elapsedRealtime()
                var lastKeepalive = began
                var heard = false
                var reopened = false
                var toldSilent = false
                var emptyReads = 0
                while (running) {
                    var n = 0
                    while (n < pcm.size) {
                        val r = rec!!.read(pcm, n, pcm.size - n)
                        if (r < 0) throw IllegalStateException("microphone read $r")
                        if (r == 0) {
                            // Nothing to read: the previous press may still be letting go of the microphone.
                            // Wait a moment, and after a second of nothing open the microphone afresh, once.
                            if (!running) break
                            emptyReads++
                            if (emptyReads == 50) {
                                try { rec!!.stop() } catch (_: Exception) {}
                                rec!!.release()
                                rec = openMic()
                            } else if (emptyReads > 150) throw IllegalStateException("microphone gives no data")
                            SystemClock.sleep(20)
                            continue
                        }
                        n += r
                    }
                    if (n < pcm.size) break
                    var peak = 0
                    for (v in pcm) peak = max(peak, abs(v.toInt()))
                    val now = SystemClock.elapsedRealtime()
                    if (peak > 0 && !heard) {
                        heard = true
                        Log.i(TAG, "talk: microphone audio started after ${now - began} ms")
                        if (reopened) onState(State.TALKING)
                    }
                    // Pure silence means the remote's mic never switched on. Reopen it once, then tell the user.
                    if (!heard && now - began > 2000 && !reopened) {
                        reopened = true
                        Log.w(TAG, "talk: no microphone audio, reopening")
                        try { rec!!.stop() } catch (_: Exception) {}
                        rec!!.release()
                        rec = openMic()
                    } else if (!heard && reopened && !toldSilent && now - began > 4500) {
                        toldSilent = true
                        onState(State.MIC_SILENT)
                    }
                    // The remote's mic is quiet: bring speech up to a steady level, at most 10x.
                    envelope = max(peak.toFloat(), envelope * 0.97f)
                    val gain = min(10f, max(1f, 12000f / max(envelope, 300f)))

                    packet[0] = '$'.code.toByte(); packet[1] = channel.toByte()
                    packet[2] = 0; packet[3] = (12 + 160).toByte()
                    packet[4] = 0x80.toByte(); packet[5] = (payloadType or (if (seq == 0) 0x80 else 0)).toByte()
                    packet[6] = (seq shr 8).toByte(); packet[7] = seq.toByte()
                    packet[8] = (ts shr 24).toByte(); packet[9] = (ts shr 16).toByte(); packet[10] = (ts shr 8).toByte(); packet[11] = ts.toByte()
                    packet[12] = (ssrc shr 24).toByte(); packet[13] = (ssrc shr 16).toByte(); packet[14] = (ssrc shr 8).toByte(); packet[15] = ssrc.toByte()
                    for (i in 0 until 160) {
                        val avg = (pcm[2 * i] + pcm[2 * i + 1]) / 2          // 16 kHz -> 8 kHz
                        val v = (avg * gain).toInt().coerceIn(-32768, 32767)
                        packet[16 + i] = if (alaw) G711.alaw(v) else G711.ulaw(v)
                    }
                    c.out.write(packet)
                    seq = (seq + 1) and 0xFFFF
                    ts += 160

                    if (now - lastKeepalive > 10_000) {
                        c.out.write(c.build("GET_PARAMETER", uri))
                        lastKeepalive = now
                    }
                }
                // Let go of the microphone straight away; the doorbell is still playing its two-second buffer.
                try { rec!!.stop() } catch (_: Exception) {}
                rec!!.release()
                rec = null
                c.out.flush()
                if (heard) SystemClock.sleep(1200)
                try { c.out.write(c.build("TEARDOWN", uri)); c.out.flush() } catch (_: Exception) {}
                Log.i(TAG, "talk: closed after $seq packets (${seq * 20} ms sent)")
            }
            onState(State.ENDED)
        } catch (e: Exception) {
            Log.w(TAG, "talk failed: $e")
            onState(State.FAILED)
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            conn?.close()
        }
    }

    companion object {
        const val TAG = "DOORBELL"
        private val LOCK = Any()
    }
}
/** G.711 encoders (8-bit telephone audio). */
object G711 {
    fun ulaw(sample: Int): Byte {
        val sign = if (sample < 0) 0x80 else 0
        val s = min(abs(sample), 32635) + 0x84
        var exp = 7
        var mask = 0x4000
        while (exp > 0 && s and mask == 0) { exp--; mask = mask shr 1 }
        val mant = (s shr (exp + 3)) and 0x0F
        return (sign or (exp shl 4) or mant).inv().toByte()
    }

    fun alaw(sample: Int): Byte {
        val sign = if (sample >= 0) 0x80 else 0
        val s = min(abs(sample), 32767) shr 3 // 13-bit magnitude
        val v = if (s < 32) {
            s shr 1
        } else {
            var exp = 1
            var t = s shr 6
            while (t > 0 && exp < 7) { exp++; t = t shr 1 }
            (exp shl 4) or ((s shr exp) and 0x0F)
        }
        return ((sign or v) xor 0x55).toByte()
    }
}
