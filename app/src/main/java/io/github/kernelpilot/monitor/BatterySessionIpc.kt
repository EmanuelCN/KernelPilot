package io.github.kernelpilot.monitor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.BatterySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
internal data class BatteryMonitorSnapshot(val session: BatterySession, val counter: ChargeCounterStats? = null)

/** The foreground service owns the session. The visible Stats screen requests a copy. */
internal object BatterySessionIpc {
    const val SESSION_FILE = "battery_session.json"
    private const val REQUEST = 1
    private const val RESPONSE = 2
    private const val SNAPSHOT = "snapshot"

    fun responder(read: () -> BatteryMonitorSnapshot): Messenger = Messenger(Handler(Looper.getMainLooper()) { request ->
        if (request.what != REQUEST) return@Handler false
        request.replyTo?.let { client ->
            val response = Message.obtain(null, RESPONSE).apply {
                data.putString(SNAPSHOT, AppJson.encodeToString(BatteryMonitorSnapshot.serializer(), read()))
            }
            try {
                client.send(response)
            } catch (_: RemoteException) {
                // The Stats screen can leave while the response is in flight.
            }
        }
        true
    })

    fun observe(ctx: Context): Flow<BatteryMonitorSnapshot> = callbackFlow {
        val app = ctx.applicationContext
        suspend fun saved() = withContext(Dispatchers.IO) {
            runCatching {
                // An ordinary read follows the service's atomic rename without touching its staging file.
                val json = File(app.filesDir, SESSION_FILE).readText()
                AppJson.decodeFromString(BatterySession.serializer(), json)
            }.getOrDefault(BatterySession())
        }
        var lastSession = saved()
        trySend(BatteryMonitorSnapshot(lastSession))
        val service = MutableStateFlow<Messenger?>(null)
        val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what != RESPONSE) return@Handler false
            val json = message.data.getString(SNAPSHOT) ?: return@Handler true
            if (service.value == null) return@Handler true
            runCatching { AppJson.decodeFromString(BatteryMonitorSnapshot.serializer(), json) }.getOrNull()?.let {
                lastSession = it.session
                trySend(it)
            }
            true
        })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service.value = Messenger(binder)
            }
            override fun onServiceDisconnected(name: ComponentName) {
                service.value = null
                trySend(BatteryMonitorSnapshot(lastSession))
            }
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }
        // Observe a running monitor without starting one or keeping it alive after it is disabled.
        app.bindService(Intent(app, MonitorService::class.java), connection, 0)
        launch {
            service.collectLatest { target ->
                if (target == null) return@collectLatest
                while (true) {
                    val request = Message.obtain(null, REQUEST).apply { replyTo = replies }
                    try {
                        target.send(request)
                    } catch (_: RemoteException) {
                        trySend(BatteryMonitorSnapshot(lastSession))
                        return@collectLatest
                    }
                    delay(BatteryMonitorEvents.intervalMs(interactive = true))
                }
            }
        }
        awaitClose { app.unbindService(connection) }
    }.distinctUntilChanged()
}
