package me.twoto3.cabincast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import kotlin.random.Random

class CastForegroundService : Service(), SignalClient.Listener {
    companion object {
        const val ACTION_START = "me.twoto3.cabincast.START"
        const val ACTION_STOP = "me.twoto3.cabincast.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val PREFS = "cabin-cast"
        @Volatile var running = false
        @Volatile var statusText = "Idle"
        @Volatile var sessionCode = "----"
        @Volatile var localUrl = ""
        @Volatile var viewerCount = 0
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var screen: ScreenEncoder? = null
    private var audio: AudioEncoder? = null
    private var server: LocalCastServer? = null
    private var signal: SignalClient? = null
    private var rtc: RtcCaster? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting()
                stopSelf()
            }
            ACTION_START -> startCasting(intent)
        }
        return START_NOT_STICKY
    }

    private fun startCasting(intent: Intent) {
        if (running) return
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(7, notification)
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (data == null) {
            statusText = "Screen capture permission was missing."
            stopSelf()
            return
        }

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = mgr.getMediaProjection(resultCode, data)
        if (mediaProjection == null) {
            statusText = "Could not start screen capture."
            stopSelf()
            return
        }
        projection = mediaProjection
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post {
                    stopCasting()
                    stopSelf()
                }
            }
        }, main)

        sessionCode = makeCode()
        val ip = HotspotAddress.findIpv4()
        localUrl = if (ip != null) "http://$ip:${BuildConfig.LOCAL_PORT}" else "Hotspot address not found yet"
        statusText = "Casting. Open ${BuildConfig.VIEWER_URL} in the car."

        val sink: (ByteArray) -> Unit = { frame ->
            server?.broadcast(frame)
            rtc?.send(frame)
        }

        server = LocalCastServer(assets, BuildConfig.LOCAL_PORT) { count ->
            viewerCount = count
            if (count > 0) statusText = "Car viewer connected on the local address."
        }.also { it.start() }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        screen = ScreenEncoder(mediaProjection, metrics, sink).also { it.start() }
        try {
            audio = AudioEncoder(mediaProjection, sink).also { it.start() }
        } catch (_: Exception) {
            statusText = "Casting picture. Sound capture is unavailable on this phone."
        }

        rtc = RtcCaster(this) { msg -> signal?.send(msg) }
        val signalUrl = BuildConfig.SIGNAL_URL.ifBlank {
            getSharedPreferences(PREFS, MODE_PRIVATE).getString("signalUrl", "") ?: ""
        }
        if (signalUrl.isNotBlank()) {
            signal = SignalClient(signalUrl, this).also { it.connect(sessionCode) }
        }

        running = true
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString("code", sessionCode)
            .putString("localUrl", localUrl)
            .apply()
    }

    override fun onSignal(msg: JSONObject) {
        when (msg.optString("t")) {
            "hello-ok" -> statusText = "Waiting for the car page. Code $sessionCode."
            "paired" -> {
                statusText = "Car page found. Linking…"
                rtc?.startOffer()
            }
            "answer" -> msg.optJSONObject("sdp")?.let { rtc?.onAnswer(it) }
            "ice" -> msg.optJSONObject("candidate")?.let { rtc?.onIce(it) }
            "peer-left" -> statusText = "Car page left. Still casting."
        }
    }

    override fun onSignalClosed() {
        if (running) statusText = "Casting locally. Signaling reconnects when the car page is used."
    }

    private fun stopCasting() {
        running = false
        statusText = "Stopped."
        try { audio?.stop() } catch (_: Exception) {}
        try { screen?.stop() } catch (_: Exception) {}
        try { server?.stop() } catch (_: Exception) {}
        try { signal?.close() } catch (_: Exception) {}
        try { rtc?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        audio = null
        screen = null
        server = null
        signal = null
        rtc = null
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopCasting()
        super.onDestroy()
    }

    private fun createChannel() {
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        mgr.createNotificationChannel(
            NotificationChannel(
                "casting",
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, CastForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, "casting")
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notification_stop), stop)
            .setOngoing(true)
            .build()
    }

    private fun makeCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..4).map { alphabet[Random.nextInt(alphabet.length)] }.joinToString("")
    }
}
