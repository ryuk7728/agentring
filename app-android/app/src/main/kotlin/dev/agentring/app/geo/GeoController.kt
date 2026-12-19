package dev.agentring.app.geo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import dev.agentring.app.Graph
import dev.agentring.core.Event
import dev.agentring.core.LocateAnswer
import dev.agentring.core.ProtocolJson
import dev.agentring.core.Zone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import java.util.Collections

/**
 * Location reminders on the phone (docs/protocol.md#location-reminders-geo): keeps the agent's
 * zones (cached, so they survive a reboot without network), runs [GeoService] while there are
 * any, and answers the agent's one-off "where are you" (`geo.locate`).
 */
class GeoController(private val app: Application) {
    private val prefs = app.getSharedPreferences("geo", Context.MODE_PRIVATE)
    private val _zones = MutableStateFlow(load())
    val zones: StateFlow<List<Zone>> = _zones
    private val refreshLock = Mutex()
    private val answered = Collections.synchronizedSet(mutableSetOf<String>())

    private fun load(): List<Zone> = prefs.getString(KEY_ZONES, null)?.let {
        runCatching { ProtocolJson.decodeFromString(ListSerializer(Zone.serializer()), it) }.getOrNull()
    }.orEmpty()

    private fun save(zones: List<Zone>) {
        prefs.edit().putString(KEY_ZONES, ProtocolJson.encodeToString(ListSerializer(Zone.serializer()), zones)).apply()
        _zones.value = zones
    }

    /** Re-fetches the zones (after `geo.zones`, on start, after pairing) and starts / stops the service. */
    fun refresh() {
        Graph.appScope.launch(Dispatchers.IO) {
            refreshLock.withLock {
                val api = Graph.api()
                if (api == null) {
                    clear()
                    return@withLock
                }
                runCatching { api.getZones() }
                    .onSuccess { save(it.zones) }
                    .onFailure { Log.w(TAG, "cannot fetch zones: ${it.javaClass.simpleName}") }
                ensureService()
            }
        }
    }

    /** Forgets the zones (unpaired) and stops watching. */
    fun clear() {
        save(emptyList())
        GeoService.stop(app)
    }

    /** Runs the location service exactly when there is something to watch and permission to do it. */
    fun ensureService() {
        if (_zones.value.isNotEmpty() && hasFine(app)) GeoService.start(app) else GeoService.stop(app)
    }

    fun onLocate(event: Event.GeoLocate) {
        if (System.currentTimeMillis() > event.expiresAt) return // a replayed, stale request
        if (!answered.add(event.requestId)) return // came by WebSocket and by push
        Graph.appScope.launch(Dispatchers.IO) {
            val answer = locateNow()
            runCatching { Graph.api()?.answerLocate(event.requestId, answer) }
                .onFailure { Log.w(TAG, "cannot answer locate: ${it.javaClass.simpleName}") }
        }
    }

    @SuppressLint("MissingPermission") // checked by hasFine
    private suspend fun locateNow(): LocateAnswer {
        if (!hasFine(app)) return LocateAnswer(error = "no_permission")
        val lm = app.getSystemService(LocationManager::class.java)
        if (lm == null || !LocationManagerCompat.isLocationEnabled(lm)) return LocateAnswer(error = "location_off")
        val cts = CancellationTokenSource()
        val loc = withTimeoutOrNull(LOCATE_TIMEOUT_MS) {
            runCatching {
                LocationServices.getFusedLocationProviderClient(app)
                    .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token).await()
            }.getOrNull()
        }
        cts.cancel()
        if (loc == null) return LocateAnswer(error = "timeout")
        val (bssid, ssid) = currentWifi(app)
        return LocateAnswer(
            lat = loc.latitude,
            lng = loc.longitude,
            accuracyM = loc.accuracy.toDouble(),
            at = loc.time,
            wifiBssid = bssid,
            wifiSsid = ssid,
        )
    }

    companion object {
        private const val TAG = "GeoController"
        private const val KEY_ZONES = "zones"
        private const val LOCATE_TIMEOUT_MS = 25_000L
        private val BSSID = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

        fun hasFine(ctx: Context) =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        /** "Allow all the time": needed to watch with the app closed (Android 10+). */
        fun hasBackground(ctx: Context) = Build.VERSION.SDK_INT < 29 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

        /** The Wi-Fi access point the phone is on: (lower-case BSSID, SSID), or nulls. Needs location permission. */
        fun currentWifi(ctx: Context): Pair<String?, String?> {
            val wm = ctx.applicationContext.getSystemService(WifiManager::class.java) ?: return null to null
            @Suppress("DEPRECATION")
            val info = runCatching { wm.connectionInfo }.getOrNull() ?: return null to null
            val bssid = normalizeBssid(info.bssid) ?: return null to null
            val ssid = info.ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }?.take(64)
            return bssid to ssid
        }

        /** Lower-case BSSID, or null for none / the redacted placeholder. */
        fun normalizeBssid(raw: String?): String? =
            raw?.lowercase()?.takeIf { BSSID.matches(it) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" }
    }
}
