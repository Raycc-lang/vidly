package org.raycc.vidly.native

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min

class NativeIncomingCallListener : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var webSocket: WebSocket? = null
    private var reconnectMs = 1_000L
    private var intentionalStop = false
    private var roomId = ""
    private var username = ""

    private val reconnectRunnable = Runnable { connect() }

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        val prefs = prefs()
        roomId = prefs.getString(KEY_ROOM, "") ?: ""
        username = prefs.getString(KEY_USERNAME, "") ?: ""
        startForeground(LISTENER_NOTIFICATION_ID, buildListenerNotification())
        connect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                intentionalStop = true
                webSocket?.close(1000, "stopped")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONFIGURE -> {
                val newRoom = intent.getStringExtra(EXTRA_ROOM).orEmpty()
                val newUsername = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
                val changed = newRoom != roomId || newUsername != username
                roomId = newRoom
                username = newUsername
                prefs().edit()
                    .putString(KEY_ROOM, roomId)
                    .putString(KEY_USERNAME, username)
                    .apply()
                if (changed) {
                    webSocket?.close(1000, "room changed")
                    connectSoon(0)
                } else {
                    joinRoom()
                }
            }
            else -> {
                if (webSocket == null) connect() else joinRoom()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        intentionalStop = true
        handler.removeCallbacksAndMessages(null)
        webSocket?.close(1000, "service destroyed")
        webSocket = null
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun connect() {
        if (intentionalStop || roomId.isBlank() || username.isBlank()) return
        handler.removeCallbacks(reconnectRunnable)
        val previous = webSocket
        webSocket = null
        previous?.cancel()
        val request = Request.Builder().url(SIGNALING_URL).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handler.post {
                    if (this@NativeIncomingCallListener.webSocket !== webSocket) return@post
                    reconnectMs = 1_000L
                    joinRoom()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handler.post {
                    if (this@NativeIncomingCallListener.webSocket !== webSocket) return@post
                    handleMessage(text)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handler.post {
                    if (this@NativeIncomingCallListener.webSocket !== webSocket) return@post
                    this@NativeIncomingCallListener.webSocket = null
                    if (!intentionalStop) connectSoon(reconnectMs)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handler.post {
                    if (this@NativeIncomingCallListener.webSocket !== webSocket) return@post
                    this@NativeIncomingCallListener.webSocket = null
                    if (!intentionalStop) connectSoon(reconnectMs)
                }
            }
        })
    }

    private fun connectSoon(delayMs: Long) {
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
        if (delayMs > 0L) {
            reconnectMs = min(reconnectMs * 2, 30_000L)
        } else {
            reconnectMs = 1_000L
        }
    }

    private fun joinRoom() {
        if (roomId.isBlank() || username.isBlank()) return
        if (prefs().getBoolean(KEY_FOREGROUND, false)) return
        val payload = JSONObject()
            .put("type", "watch")
            .put("roomId", roomId)
        webSocket?.send(payload.toString())
    }

    private fun handleMessage(text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "peer-joined" -> {
                if (prefs().getBoolean(KEY_FOREGROUND, false)) return
                val caller = msg.optString("username").ifBlank { "Someone" }
                showIncomingCall(caller)
            }
            "peer-left" -> {
                getSystemService(NotificationManager::class.java).cancel(INCOMING_NOTIFICATION_ID)
            }
        }
    }

    private fun showIncomingCall(caller: String) {
        val openIntent = Intent(this, NativeCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(NativeCallActivity.EXTRA_ROOM, roomId)
            .putExtra(NativeCallActivity.EXTRA_USERNAME, username)
            .putExtra(NativeCallActivity.EXTRA_AUTO_JOIN, true)
        val pendingIntent = PendingIntent.getActivity(
            this,
            3002,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, INCOMING_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Incoming Native Call")
            .setContentText("$caller is calling — tap to open")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_ALL)
            .build()

        getSystemService(NotificationManager::class.java).notify(INCOMING_NOTIFICATION_ID, notification)
    }

    private fun buildListenerNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, NativeCallActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, LISTENER_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_online)
            .setContentTitle("Vidly Native call listener")
            .setContentText("Listening for incoming calls")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    companion object {
        const val EXTRA_ROOM = "room"
        const val EXTRA_USERNAME = "username"

        private const val SIGNALING_URL = NativeSignalingClient.SIGNALING_URL
        private const val PREFS = "vidly_native"
        private const val KEY_ROOM = "room"
        private const val KEY_USERNAME = "username"
        private const val KEY_FOREGROUND = "foreground"
        private const val ACTION_CONFIGURE = "org.raycc.vidly.native.action.CONFIGURE_SIGNALING"
        private const val ACTION_STOP = "org.raycc.vidly.native.action.STOP_SIGNALING"
        private const val LISTENER_CHANNEL_ID = "vidly_native_call_listener"
        private const val INCOMING_CHANNEL_ID = "vidly_native_incoming_calls"
        private const val LISTENER_NOTIFICATION_ID = 3002
        private const val INCOMING_NOTIFICATION_ID = 3003

        fun start(context: Context, roomId: String = "", username: String = "") {
            val intent = Intent(context, NativeIncomingCallListener::class.java).apply {
                action = ACTION_CONFIGURE
                putExtra(EXTRA_ROOM, roomId)
                putExtra(EXTRA_USERNAME, username)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun configure(context: Context, roomId: String, username: String) {
            val prefs = context.getSharedPreferences(PREFS, MODE_PRIVATE)
            val oldRoom = prefs.getString(KEY_ROOM, "") ?: ""
            val oldUser = prefs.getString(KEY_USERNAME, "") ?: ""
            if (oldRoom == roomId && oldUser == username) return
            start(context, roomId, username)
        }

        fun setAppForeground(context: Context, foreground: Boolean) {
            context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_FOREGROUND, foreground)
                .apply()
            if (foreground) return
            val intent = Intent(context, NativeIncomingCallListener::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) { }
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val mgr = context.getSystemService(NotificationManager::class.java)
            mgr.createNotificationChannel(
                NotificationChannel(LISTENER_CHANNEL_ID, "Native incoming call listener", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Persistent listener used to keep Vidly Native reachable."
                    setShowBadge(false)
                }
            )
            mgr.createNotificationChannel(
                NotificationChannel(INCOMING_CHANNEL_ID, "Native incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Heads-up notifications for Vidly Native incoming calls."
                    enableVibration(true)
                    enableLights(true)
                }
            )
        }
    }
}
