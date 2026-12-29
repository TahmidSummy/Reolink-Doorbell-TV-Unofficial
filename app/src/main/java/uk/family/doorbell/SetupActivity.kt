package uk.family.doorbell

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * First-run and settings screen: where the doorbell is, the login, the two ports, and which stream to show.
 * "Connect" asks the doorbell what streams it has and checks each against what this box can decode.
 */
class SetupActivity : Activity() {
    private lateinit var host: EditText
    private lateinit var user: EditText
    private lateinit var password: EditText
    private lateinit var rtspPort: EditText
    private lateinit var onvifPort: EditText
    private lateinit var status: TextView
    private lateinit var qualityTitle: TextView
    private lateinit var quality: RadioGroup
    private lateinit var connect: Button
    private lateinit var save: Button
    private lateinit var popupStatus: TextView
    private lateinit var popupButton: Button
    private lateinit var popupToggle: CheckBox
    private var streams: List<StreamInfo> = emptyList()

    /** Makes the focused button obvious from across a room. */
    private fun tv(b: Button) = b.apply {
        setOnFocusChangeListener { v, focused ->
            v.animate().scaleX(if (focused) 1.08f else 1f).scaleY(if (focused) 1.08f else 1f).setDuration(100).start()
            (v as Button).setTextColor(if (focused) 0xFF80CBC4.toInt() else 0xFFFFFFFF.toInt())
        }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.load(this)
        // Two columns so the whole form fits on one TV screen: details on the left, actions on the right.
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(40), 0, 0, 0) }
        fun label(into: LinearLayout, text: String, size: Float = 12f, top: Int = 6) = TextView(this).apply {
            this.text = text
            textSize = size
            setPadding(0, dp(top), 0, 0)
        }.also { into.addView(it) }
        fun field(into: LinearLayout, hint: String, value: String, type: Int, width: Int = 300) = EditText(this).apply {
            setSingleLine()
            this.hint = hint
            setText(value)
            inputType = type
            textSize = 14f
        }.also { into.addView(it, LinearLayout.LayoutParams(dp(width), ViewGroup.LayoutParams.WRAP_CONTENT)) }

        label(left, "Front Door setup", 22f, 0)
        label(left, "Enter your Reolink doorbell's details. RTSP and ONVIF must be switched on in the Reolink app: " +
            "doorbell settings, Network, Advanced, Port settings.", 12f, 4)

        val text = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        label(left, "Doorbell address, for example 192.168.0.4", 12f, 10)
        host = field(left, "192.168.0.4", intent.getStringExtra("host") ?: Config.host, text or InputType.TYPE_TEXT_VARIATION_URI)
        label(left, "Username")
        user = field(left, "admin", intent.getStringExtra("user") ?: Config.user.ifEmpty { "admin" }, text)
        label(left, "Password")
        password = field(left, "", intent.getStringExtra("password") ?: Config.password, text or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        left.addView(CheckBox(this).apply {
            this.text = "Show password"
            textSize = 12f
            setOnCheckedChangeListener { _, on ->
                password.inputType = text or (if (on) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
            }
        })
        label(left, "RTSP port (picture and talk), normally 554")
        rtspPort = field(left, "554", Config.rtspPort.toString(), InputType.TYPE_CLASS_NUMBER, 120)
        label(left, "ONVIF port (doorbell press), normally 8000")
        onvifPort = field(left, "8000", Config.onvifPort.toString(), InputType.TYPE_CLASS_NUMBER, 120)

        connect = tv(Button(this).apply { this.text = "Connect"; setOnClickListener { connect() } })
        right.addView(connect, LinearLayout.LayoutParams(dp(200), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(30) })
        status = label(right, if (Config.configured) "Currently showing ${Config.streamLabel} from ${Config.host}. Press Connect to change it." else
            "Fill in the details, then press Connect.", 13f, 6)

        qualityTitle = label(right, "Quality", 16f, 14).apply { visibility = View.GONE }
        quality = RadioGroup(this).apply { visibility = View.GONE }
        right.addView(quality)
        save = tv(Button(this).apply { this.text = "Save and open the door view"; visibility = View.GONE; setOnClickListener { save() } })
        right.addView(save, LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        label(right, "When the doorbell rings", 16f, 20)
        popupToggle = CheckBox(this).apply {
            this.text = "Show the door over what I am watching"
            textSize = 13f
            isChecked = Config.popup
            setOnCheckedChangeListener { _, on ->
                // Takes effect straight away, without pressing Save.
                Config.popup = on
                Config.save(this@SetupActivity)
                DoorbellService.restart(this@SetupActivity)
                Log.i(TAG, "show over other apps on a ring: " + (if (on) "on" else "off"))
                showPopupState()
            }
        }
        right.addView(popupToggle)
        popupStatus = label(right, "", 12f, 2)
        popupButton = tv(Button(this).apply { this.text = "Open the permission screen"; setOnClickListener { openPopupSettings() } })
        right.addView(popupButton, LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        label(right, "To come back to this screen later, hold BACK for 3 seconds while the door is showing.", 12f, 20)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(48), dp(24), dp(48), dp(24))
            addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        setContentView(ScrollView(this).apply { addView(row) })
        // With the details already filled in, start on Connect; otherwise on the first field.
        row.post { (if (host.text.isEmpty()) host else connect).requestFocus() }
    }
    override fun onResume() {
        super.onResume()
        showPopupState()
    }

    private fun showPopupState() {
        val allowed = Settings.canDrawOverlays(this)
        popupStatus.text = when {
            !popupToggle.isChecked -> "Off. The door only shows when you open the app yourself, and nothing runs in the background."
            allowed -> "On. The door view opens over whatever is on the TV. It never wakes a TV that is asleep."
            else -> "On, but not allowed yet. Press the button, find Front Door in the list and switch it on."
        }
        popupButton.visibility = if (popupToggle.isChecked && !allowed) View.VISIBLE else View.GONE
    }

    private fun openPopupSettings() {
        val pkg = Uri.parse("package:$packageName")
        for (i in arrayOf(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg), Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))) {
            try { startActivity(i); return } catch (_: Exception) {}
        }
        // Boxes with no such settings screen: the permission can still be given from a computer.
        popupStatus.text = "This box has no settings screen for it. From a computer run:\n" +
            "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
    }

    private fun connect() {
        val h = host.text.toString().trim()
        val u = user.text.toString().trim()
        val pw = password.text.toString()
        val rp = rtspPort.text.toString().toIntOrNull()
        val op = onvifPort.text.toString().toIntOrNull()
        if (h.isEmpty() || u.isEmpty() || rp == null || op == null || rp !in 1..65535 || op !in 1..65535) {
            status.text = "Fill in the address, username and both ports first."
            return
        }
        status.text = "Connecting to the doorbell…"
        connect.isEnabled = false
        quality.visibility = View.GONE; qualityTitle.visibility = View.GONE; save.visibility = View.GONE
        Thread {
            var message: String
            var found: List<StreamInfo> = emptyList()
            try {
                found = try {
                    Onvif.streams(h, op, u, pw)
                } catch (e: WrongLoginException) { throw e
                } catch (e: ConnectException) { throw IOException("Could not reach ONVIF on port $op. Check the address, and that ONVIF is switched on in the Reolink app.")
                } catch (e: SocketTimeoutException) { throw IOException("No answer from $h. Check the address and that this box is on the same network.") }
                if (found.isEmpty()) throw IOException("The doorbell answered but listed no video streams.")

                // Check the picture port and login too, and whether the doorbell offers a talk track.
                var talk = false
                try {
                    val c = RtspConn(h, rp, u, pw)
                    try {
                        val d = c.request("DESCRIBE", "rtsp://$h:$rp${found.last().path}",
                            "Accept: application/sdp\r\nRequire: www.onvif.org/ver20/backchannel\r\n")
                        if (d.status == 401) throw WrongLoginException()
                        talk = d.status == 200 && d.body.contains("a=sendonly")
                    } finally { c.close() }
                } catch (e: ConnectException) { throw IOException("Could not reach RTSP on port $rp. Check that RTSP is switched on in the Reolink app.") }
                message = "Connected. " + (if (talk) "Talk is available." else "This doorbell did not offer a talk track, so hold-OK talk will not work.")
            } catch (e: WrongLoginException) {
                message = "The doorbell refused the username or password."
            } catch (e: Exception) {
                Log.w(TAG, "setup connect failed: $e")
                message = e.message ?: "Could not connect."
            }
            runOnUiThread {
                connect.isEnabled = true
                status.text = message
                if (found.isNotEmpty()) showStreams(found) else connect.requestFocus()
            }
        }.start()
    }

    /** Lists the doorbell's streams, best first, with the ones this box cannot play shown but not selectable. */
    private fun showStreams(found: List<StreamInfo>) {
        streams = found.sortedByDescending { it.width * it.height }
        quality.removeAllViews()
        var chosen = -1
        streams.forEachIndexed { i, s ->
            val ok = s.playableHere()
            val fps = if (s.fps > 0) ", ${s.fps} frames a second" else ""
            val rb = RadioButton(this).apply {
                id = 1000 + i
                textSize = 16f
                text = "${s.width}x${s.height} ${s.codec.uppercase()}$fps" + (if (ok) "" else "  (this box cannot play this size)")
                isEnabled = ok
                isFocusable = ok
            }
            quality.addView(rb)
            if (ok && (chosen < 0 || s.path == Config.streamPath)) chosen = i
        }
        qualityTitle.visibility = View.VISIBLE
        quality.visibility = View.VISIBLE
        if (chosen >= 0) {
            quality.check(1000 + chosen)
            save.visibility = View.VISIBLE
            save.requestFocus()
        } else {
            status.text = "Connected, but this box cannot play any of the doorbell's streams."
        }
    }

    private fun save() {
        val s = streams.getOrNull(quality.checkedRadioButtonId - 1000) ?: return
        Config.host = host.text.toString().trim()
        Config.user = user.text.toString().trim()
        Config.password = password.text.toString()
        Config.rtspPort = rtspPort.text.toString().toInt()
        Config.onvifPort = onvifPort.text.toString().toInt()
        Config.streamPath = s.path
        Config.streamLabel = "${s.width}x${s.height}"
        Config.save(this)
        DoorbellService.restart(this)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    companion object { const val TAG = "DOORBELL" }
}
