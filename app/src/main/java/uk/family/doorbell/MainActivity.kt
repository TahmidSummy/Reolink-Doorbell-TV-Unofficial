package uk.family.doorbell

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * The whole screen: the front door live, and hold OK to talk.
 * Back closes it; holding Back for three seconds opens the setup screen.
 */
class MainActivity : Activity(), SurfaceHolder.Callback {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var hint: TextView
    private var player: LivePlayer? = null
    private var talk: TalkSession? = null
    private var surfaceReady = false
    private var visible = false
    private var failures = 0
    private var backHeld = false
    private val autoClose = Runnable { finish() }
    private val retry = Runnable { startPlayer() }
    private val hideHint = Runnable { hint.visibility = View.INVISIBLE }
    private val openSetup = Runnable { backHeld = true; openSetup(null) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Config.load(this)
        // If the box is asleep when the doorbell rings, an app started behind a dark screen is not shown.
        if (Build.VERSION.SDK_INT >= 27) { setTurnScreenOn(true); setShowWhenLocked(true) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        hint = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(36, 14, 36, 14)
        }
        root.addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 48 })
        setContentView(root)
        root.post { fitVideo(4, 3) }

        // First run, or asked for by name: go to setup instead.
        if (!Config.configured || intent.getBooleanExtra("setup", false)) {
            openSetup(intent)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        DoorbellService.start(this)
    }

    /** Opens the setup screen, passing on any values an installer supplied to fill the form in. */
    private fun openSetup(from: Intent?) {
        val i = Intent(this, SetupActivity::class.java)
        for (k in arrayOf("host", "user", "password")) from?.getStringExtra(k)?.let { i.putExtra(k, it) }
        startActivity(i)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        restartAutoClose()
    }

    override fun onStart() {
        super.onStart()
        if (!Config.configured) return
        visible = true
        failures = 0
        showIdleHint()
        startPlayer()
        restartAutoClose()
    }

    override fun onStop() {
        super.onStop()
        visible = false
        ui.removeCallbacks(autoClose)
        ui.removeCallbacks(retry)
        ui.removeCallbacks(hideHint)
        ui.removeCallbacks(openSetup)
        stopTalk()
        stopPlayer()
    }

    /** The screen closes by itself after two minutes without a key press, so the TV goes back to what it was doing. */
    private fun restartAutoClose() {
        ui.removeCallbacks(autoClose)
        ui.postDelayed(autoClose, 120_000)
    }

    // ---- picture ----

    override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true; startPlayer() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; stopPlayer() }

    private fun stopPlayer() {
        player?.stop()
        player = null
    }

    private fun startPlayer() {
        ui.removeCallbacks(retry)
        if (!visible || !surfaceReady || player != null) return
        val size = Config.streamLabel.split("x")
        lateinit var p: LivePlayer
        p = LivePlayer(Config.streamUrl, surfaceView.holder.surface, size.getOrNull(0)?.toIntOrNull() ?: 0,
            size.getOrNull(1)?.toIntOrNull() ?: 0, object : LivePlayer.Listener {
            override fun onFirstFrame() {
                Log.i(TAG, "first picture shown")
                ui.post { if (player === p && failures > 0) { failures = 0; showIdleHint() } }
            }
            override fun onVideoSize(width: Int, height: Int) { ui.post { fitVideo(width, height) } }
            override fun onError(message: String) {
                ui.post {
                    if (player !== p) return@post
                    Log.w(TAG, "picture lost: $message")
                    failures++
                    // Stays on screen until the picture is back: this is when someone needs the way into setup.
                    if (failures >= 2) showHint("Cannot reach the doorbell. Hold BACK for 3 seconds to open setup.", false)
                    stopPlayer()
                    ui.postDelayed(retry, 2000)
                }
            }
        })
        player = p
        p.start()
    }

    /** Sizes the picture to fill the screen without stretching it. */
    private fun fitVideo(w: Int, h: Int) {
        val sw = root.width
        val sh = root.height
        if (w <= 0 || h <= 0 || sw <= 0 || sh <= 0) return
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (sw * h > sh * w) { lp.height = sh; lp.width = sh * w / h } else { lp.width = sw; lp.height = sw * h / w }
        surfaceView.layoutParams = lp
    }

    // ---- keys ----

    private fun isTalkKey(code: Int) =
        code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        restartAutoClose()
        if (isTalkKey(e.keyCode)) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) startTalk()
            if (e.action == KeyEvent.ACTION_UP) stopTalk()
            return true
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            // A short press closes the screen; holding for three seconds opens setup.
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                backHeld = false
                ui.postDelayed(openSetup, 3000)
            } else if (e.action == KeyEvent.ACTION_UP) {
                ui.removeCallbacks(openSetup)
                if (!backHeld) finish()
            }
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    // ---- talk ----

    private fun startTalk() {
        if (talk != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showHint("Microphone permission is needed to talk", true)
            return
        }
        // Mute the door's sound while talking so the remote does not pick it up and send it back out.
        player?.setMuted(true)
        lateinit var session: TalkSession
        session = TalkSession { state ->
            ui.post {
                when (state) {
                    TalkSession.State.CONNECTING -> if (talk === session) showHint("Connecting…", false)
                    TalkSession.State.TALKING -> if (talk === session) showHint("Talking: speak into the remote, release OK when done", false)
                    TalkSession.State.MIC_SILENT -> if (talk === session) showHint("No sound from the remote: let go and hold OK again", false)
                    TalkSession.State.FAILED -> showHint("Could not talk to the door", true)
                    TalkSession.State.ENDED -> {}
                }
            }
        }
        talk = session
        session.start()
    }

    private fun stopTalk() {
        val t = talk ?: return
        talk = null
        t.stop()
        player?.setMuted(false)
        showIdleHint()
    }

    private fun showIdleHint() = showHint("Hold OK to talk", true)

    /** Shows a line at the bottom of the screen; [fade] hides it again after three seconds. */
    private fun showHint(text: String, fade: Boolean) {
        ui.removeCallbacks(hideHint)
        hint.text = text
        hint.visibility = View.VISIBLE
        if (fade) ui.postDelayed(hideHint, 3000)
    }

    companion object { const val TAG = "DOORBELL" }
}
