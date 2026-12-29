package uk.family.doorbell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * Stays running in the background and opens the doorbell screen when the button is pressed, if the user has
 * switched that on and the box is awake. It never wakes the box or the TV.
 *
 * It listens for the doorbell's ONVIF "Visitor" event.
 */
class DoorbellService : Service() {
    @Volatile private var alive = true
    private var lastRing = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("listen", "Doorbell listener", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "listen")
            .setContentTitle("Front Door")
            .setContentText("Listening for the doorbell")
            .setSmallIcon(R.drawable.bell)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
        Thread({ listenLoop() }, "doorbell-listen").start()
        Log.i(TAG, "listener started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // For testing only. The service is not exported, so only this app (or root on an emulator) can send it.
        if (intent?.action == ACTION_TEST_RING) ring("test")
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        super.onDestroy()
    }

    private fun listenLoop() {
        var failures = 0
        while (alive) {
            Config.load(this)
            if (!Config.configured || !Config.popup) { SystemClock.sleep(5000); continue }
            try {
                onvifLoop()
                failures = 0
            } catch (e: Exception) {
                failures++
                if (failures <= 3 || failures % 20 == 0) Log.w(TAG, "listener error ($failures): $e")
                // Retry quickly at first, then every 10 s while the doorbell or network stays unreachable.
                SystemClock.sleep(if (failures < 5) 3000 else 10_000)
            }
        }
    }

    private fun soap(url: String, action: String, body: String, timeoutMs: Int) =
        Onvif.call(url, Config.user, Config.password, action, body, timeoutMs)

    /** Listens for the doorbell's "Visitor" event using long-poll requests, which cost almost nothing. */
    private fun onvifLoop() {
        val created = soap(Onvif.serviceUrl(Config.host, Config.onvifPort, "event_service"),
            "http://www.onvif.org/ver10/events/wsdl/EventPortType/CreatePullPointSubscriptionRequest",
            "<CreatePullPointSubscription xmlns=\"http://www.onvif.org/ver10/events/wsdl\">" +
                "<InitialTerminationTime>PT10M</InitialTerminationTime></CreatePullPointSubscription>", 10_000)
        val addr = Regex("<[^>]*Address[^>]*>([^<]+)<").find(created)?.groupValues?.get(1)?.replace("&amp;", "&")
            ?: throw IllegalStateException("no subscription address")
        Log.i(TAG, "ONVIF subscribed")
        val started = SystemClock.elapsedRealtime()
        // The doorbell's "renew" is unreliable, so take a fresh subscription well before this one expires.
        while (alive && SystemClock.elapsedRealtime() - started < 7 * 60_000L) {
            val body = soap(addr, "http://www.onvif.org/ver10/events/wsdl/PullPointSubscription/PullMessagesRequest",
                "<PullMessages xmlns=\"http://www.onvif.org/ver10/events/wsdl\"><Timeout>PT20S</Timeout>" +
                    "<MessageLimit>10</MessageLimit></PullMessages>", 35_000)
            for (m in Regex("<wsnt:NotificationMessage>.*?</wsnt:NotificationMessage>", RegexOption.DOT_MATCHES_ALL).findAll(body)) {
                val msg = m.value
                // "Changed" is a fresh press. "Initialized" with the state already true means the button was
                // pressed in the instant between two subscriptions; the gap in ring() stops double rings.
                if (msg.contains("/Visitor") && Regex("Name=\"State\"\\s+Value=\"true\"").containsMatchIn(msg)) ring("ONVIF")
            }
        }
        try {
            soap(addr, "http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/UnsubscribeRequest",
                "<Unsubscribe xmlns=\"http://docs.oasis-open.org/wsn/b-2\"/>", 5000)
        } catch (_: Exception) {
        }
    }
    // ---- ring ----

    private fun ring(via: String) {
        val now = SystemClock.elapsedRealtime()
        if (via != "test" && lastRing != 0L && now - lastRing < 15_000) return
        lastRing = now
        // Never wake a sleeping box or TV: if nobody is watching, a ring is left alone.
        if (!getSystemService(PowerManager::class.java).isInteractive) {
            Log.i(TAG, "doorbell pressed (seen via $via): the box is asleep, not opening")
            return
        }
        Log.i(TAG, "doorbell pressed (seen via $via): opening the screen")
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra("ring", true))
    }

    companion object {
        const val TAG = "DOORBELL"
        const val ACTION_TEST_RING = "uk.family.doorbell.TEST_RING"
        /** Restarts the listener so it picks up new settings. */
        fun restart(ctx: Context) {
            ctx.stopService(Intent(ctx, DoorbellService::class.java))
            start(ctx)
        }

        /** Starts the listener if it is wanted; with pop-up switched off there is nothing for it to do. */
        fun start(ctx: Context) {
            Config.load(ctx)
            if (!Config.configured || !Config.popup) return
            val i = Intent(ctx, DoorbellService::class.java)
            try { ctx.startForegroundService(i) } catch (e: Exception) { Log.w(TAG, "could not start listener: $e") }
        }
    }
}

/** Starts the listener when the box boots or the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DoorbellService.start(context)
    }
}
