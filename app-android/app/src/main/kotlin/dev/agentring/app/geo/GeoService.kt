package dev.agentring.app.geo

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import dev.agentring.app.Graph
import dev.agentring.app.R
import dev.agentring.app.ui.MainActivity
import dev.agentring.core.GeoCrossing
import dev.agentring.core.GeoEngine
import dev.agentring.core.GeoFix
import dev.agentring.core.RelayException
import dev.agentring.core.TransitionBody
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Watches the agent's zones while there are any (foreground service, type `location`, with a
 * quiet ongoing notification). Feeds [GeoEngine] with fused-location fixes (cheap and rare far
 * from every zone, GPS every few seconds near one) and with Wi-Fi changes (leaving a place whose
 * Wi-Fi is known), and reports each crossing to the relay.
 */
class GeoService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine = GeoEngine()
    private lateinit var fused: FusedLocationProviderClient
    private var request: Pair<Int, Long>? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var started = false
    private var urgentJob: Job? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach(::onLocation)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        fused = LocationServices.getFusedLocationProviderClient(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val zones = Graph.geo.zones.value
        if (!goForeground(zones.size) || zones.isEmpty() || !GeoController.hasFine(this)) {
            stopNow()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            engine.setZones(zones)
            onWifi(GeoController.currentWifi(this).first)
            watchWifi()
            scope.launch {
                Graph.geo.zones.collect { z ->
                    if (z.isEmpty()) {
                        stopNow()
                    } else {
                        engine.setZones(z)
                        notifyCount(z.size)
                        reschedule()
                    }
                }
            }
            scope.launch { // re-plan as distances change, and fire Wi-Fi losses that got no fix in time
                while (isActive) {
                    delay(TICK_MS)
                    engine.onTick(System.currentTimeMillis()).forEach(::report)
                    reschedule()
                }
            }
            reschedule()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { fused.removeLocationUpdates(locationCallback) }
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        netCallback = null
        scope.cancel()
        super.onDestroy()
    }

    private fun goForeground(count: Int): Boolean {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(this, count), type)
            true
        } catch (e: Exception) {
            // No location permission any more, or started from the background where Android forbids it.
            Log.w(TAG, "cannot watch locations in the foreground: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun notifyCount(count: Int) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(this, count)) }
    }

    private fun stopNow() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** (Re-)requests location updates when the engine wants a different pace or precision. */
    @SuppressLint("MissingPermission")
    private fun reschedule() {
        if (!GeoController.hasFine(this)) {
            stopNow()
            return
        }
        val priority = if (engine.wantsHighAccuracy()) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
        val interval = bucket(engine.nextIntervalMs())
        if (request == priority to interval) return
        request = priority to interval
        val req = LocationRequest.Builder(priority, interval)
            .setMinUpdateIntervalMillis(minOf(interval, GeoEngine.MIN_INTERVAL_MS))
            .setWaitForAccurateLocation(false)
            .build()
        runCatching {
            fused.removeLocationUpdates(locationCallback)
            fused.requestLocationUpdates(req, locationCallback, Looper.getMainLooper())
        }.onFailure { Log.w(TAG, "location updates refused: ${it.javaClass.simpleName}") }
        Log.i(TAG, "watching ${engine.zoneCount} zone(s): every ${interval / 1000} s, high accuracy=${priority == Priority.PRIORITY_HIGH_ACCURACY}")
    }

    private fun onLocation(loc: Location) {
        val fix = GeoFix(
            lat = loc.latitude,
            lng = loc.longitude,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy.toDouble() else GeoEngine.MAX_ACCURACY_M,
            timeMs = loc.time,
            speedMps = if (loc.hasSpeed()) loc.speed.toDouble() else null,
        )
        engine.onFix(fix).forEach(::report)
        reschedule()
    }

    private fun onWifi(bssid: String?) {
        engine.onWifi(bssid, System.currentTimeMillis()).forEach(::report)
        if (engine.needsFixNow()) fixNow()
        reschedule()
    }

    /** One fresh precise fix right away (a Wi-Fi loss waits for it). */
    @SuppressLint("MissingPermission")
    private fun fixNow() {
        if (urgentJob?.isActive == true) return
        urgentJob = scope.launch {
            val cts = CancellationTokenSource()
            val loc = runCatching {
                fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token).await()
            }.getOrNull()
            if (loc != null) onLocation(loc)
        }
    }

    /** Follows the Wi-Fi the phone is on (with its BSSID: needs the location-info flag on Android 12+). */
    private fun watchWifi() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val handler = object : WifiHandler {
            override fun onBssid(bssid: String?) {
                scope.launch { onWifi(bssid) }
            }
        }
        val cb = if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    handler.onBssid(bssidOf(caps) ?: GeoController.currentWifi(this@GeoService).first)
                override fun onLost(network: Network) = handler.onBssid(null)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    handler.onBssid(GeoController.currentWifi(this@GeoService).first)
                override fun onLost(network: Network) = handler.onBssid(null)
            }
        }
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { cm.registerNetworkCallback(req, cb) }
            .onSuccess { netCallback = cb }
            .onFailure { Log.w(TAG, "cannot follow Wi-Fi: ${it.javaClass.simpleName}") }
    }

    private interface WifiHandler {
        fun onBssid(bssid: String?)
    }

    private fun bssidOf(caps: NetworkCapabilities): String? =
        if (Build.VERSION.SDK_INT >= 29) GeoController.normalizeBssid((caps.transportInfo as? WifiInfo)?.bssid) else null

    private fun report(c: GeoCrossing) {
        Log.i(TAG, "${c.transition} ${c.zoneId} via ${c.via}")
        Graph.appScope.launch(Dispatchers.IO) {
            val body = TransitionBody(zoneId = c.zoneId, transition = c.transition, at = c.at, via = c.via)
            for (attempt in 0 until REPORT_ATTEMPTS) {
                val api = Graph.api() ?: return@launch
                try {
                    api.postTransition(body)
                    return@launch
                } catch (e: RelayException) {
                    if (e.status == 404) { // the agent removed this zone meanwhile
                        Graph.geo.refresh()
                        return@launch
                    }
                    if (e.isUnauthorized) return@launch
                    Log.w(TAG, "report failed: ${e.status} ${e.code}")
                } catch (e: Exception) {
                    Log.w(TAG, "report failed: ${e.javaClass.simpleName}")
                }
                delay(minOf(60_000L, 3_000L shl attempt))
            }
        }
    }

    companion object {
        private const val TAG = "GeoService"
        private const val CHANNEL = "location"
        private const val NOTIFICATION_ID = 2001
        private const val TICK_MS = 3_000L
        private const val REPORT_ATTEMPTS = 8
        private val BUCKETS = longArrayOf(5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 180_000)

        /** Rounds down to a few fixed paces, so small changes don't re-request updates. */
        private fun bucket(ms: Long): Long = BUCKETS.lastOrNull { it <= ms } ?: BUCKETS.first()

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, GeoService::class.java))
            } catch (e: Exception) {
                // Android 12+ forbids starting it from the background unless exempt (battery
                // optimisation off, a high-priority push, boot). It starts next time the app opens.
                Log.w(TAG, "cannot start the location service now: ${e.javaClass.simpleName}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GeoService::class.java))
        }

        private fun notification(context: Context, count: Int): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26 && nm?.getNotificationChannel(CHANNEL) == null) {
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL, context.getString(R.string.channel_location), NotificationManager.IMPORTANCE_LOW),
                )
            }
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.geo_notification_title))
                .setContentText(context.resources.getQuantityString(R.plurals.geo_notification_text, count, count))
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(open)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }
    }
}
