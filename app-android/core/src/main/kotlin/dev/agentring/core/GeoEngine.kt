package dev.agentring.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One position reading. [timeMs] is wall-clock time; [speedMps] when the provider knows it. */
data class GeoFix(
    val lat: Double,
    val lng: Double,
    val accuracyM: Double,
    val timeMs: Long,
    val speedMps: Double? = null,
)

/** A zone crossing to report (`POST /v1/geo/transitions`). [via] is `gps` or `wifi`. */
data class GeoCrossing(val zoneId: String, val transition: String, val at: Long, val via: String)

/**
 * Decides when the phone crossed a zone of a location reminder, and how often it must look.
 * Pure logic (no Android), so it is unit-tested in :core; the app's location service feeds it
 * fixes and Wi-Fi changes and acts on what it returns.
 *
 * Arriving (`enter`): inside = within `radius_m`. It only fires on a real arrival (outside →
 * inside), never because watching started while already there. Back "outside" needs
 * [ENTER_HYSTERESIS_M] more, so standing near the edge doesn't re-arm and ring again.
 *
 * Leaving (`exit`): the user wants the call as they step out, not 100 m down the road.
 * - With the place's Wi-Fi known: losing it is the signal (it drops 10–30 m from the door).
 *   One fresh fix confirms it: clearly still at the spot (a router blip, Wi-Fi switched off
 *   at home) cancels; anything else, or no fix within [WIFI_CONFIRM_MS], fires.
 * - Without: a fix clearly beyond `exit_radius_m` (distance minus min(accuracy, 20 m)).
 *
 * How often to look ([nextIntervalMs]): the time it would take to reach the nearest zone
 * boundary at a pessimistic speed, between [MIN_INTERVAL_MS] and [MAX_INTERVAL_MS]. Far away
 * that is minutes on cheap network location; near a boundary, seconds on GPS.
 */
class GeoEngine {
    enum class Side { UNKNOWN, INSIDE, OUTSIDE }

    private class Watch(val zone: Zone, val transition: String) {
        var side = Side.UNKNOWN
        /** When the zone's Wi-Fi was lost while inside, until a fix confirms or cancels. */
        var wifiLostAt: Long? = null
        val radius: Double get() = if (transition == Zone.TRANSITION_EXIT) zone.exitRadiusM ?: zone.radiusM else zone.radiusM
        fun key() = zone.zoneId + "/" + transition
    }

    private var watches: List<Watch> = emptyList()
    private var lastFix: GeoFix? = null
    private var wifiBssid: String? = null

    val zoneCount: Int get() = watches.map { it.zone.zoneId }.distinct().size

    /** Replaces the zones; a zone that is unchanged keeps what is known about it. */
    @Synchronized
    fun setZones(zones: List<Zone>) {
        val old = watches.associateBy { it.key() }
        watches = zones.flatMap { z -> z.triggers.distinct().map { Watch(z, it) } }.onEach { w ->
            old[w.key()]?.takeIf { it.zone == w.zone }?.let { prev ->
                w.side = prev.side
                w.wifiLostAt = prev.wifiLostAt
            }
        }
        // A newly watched zone: judge it from the last fix, silently (no crossing on the first look).
        lastFix?.let { f -> watches.filter { it.side == Side.UNKNOWN }.forEach { judge(it, f, report = false) } }
    }

    @Synchronized
    fun side(zoneId: String, transition: String): Side =
        watches.firstOrNull { it.zone.zoneId == zoneId && it.transition == transition }?.side ?: Side.UNKNOWN

    /** True while a Wi-Fi loss waits for a fix to confirm it: get one now. */
    @Synchronized
    fun needsFixNow(): Boolean = watches.any { it.wifiLostAt != null }

    @Synchronized
    fun onFix(fix: GeoFix): List<GeoCrossing> {
        if (fix.accuracyM > MAX_ACCURACY_M) return emptyList()
        lastFix = fix
        return watches.mapNotNull { judge(it, fix, report = true) }
    }

    /**
     * The Wi-Fi the phone is connected to now (lower-case BSSID, or null for none). Connecting to
     * a zone's Wi-Fi means being there; losing it starts a leave check (see the class comment).
     */
    @Synchronized
    fun onWifi(bssid: String?, now: Long): List<GeoCrossing> {
        val prev = wifiBssid
        wifiBssid = bssid?.lowercase()
        val out = mutableListOf<GeoCrossing>()
        for (w in watches) {
            val aps = w.zone.wifiBssids.orEmpty()
            if (aps.isEmpty()) continue
            val onIt = wifiBssid != null && wifiBssid in aps
            val wasOnIt = prev != null && prev in aps
            if (onIt) {
                w.wifiLostAt = null
                if (w.side != Side.INSIDE) {
                    // Arrival by Wi-Fi counts (it is the place's own network); a leave watch just re-arms.
                    if (w.transition == Zone.TRANSITION_ENTER && w.side == Side.OUTSIDE) {
                        out += GeoCrossing(w.zone.zoneId, w.transition, now, VIA_WIFI)
                    }
                    w.side = Side.INSIDE
                }
            } else if (wasOnIt && w.transition == Zone.TRANSITION_EXIT && w.side == Side.INSIDE) {
                w.wifiLostAt = now
            }
        }
        return out
    }

    /** Fires Wi-Fi losses that got no confirming fix in time. Call every few seconds while [needsFixNow]. */
    @Synchronized
    fun onTick(now: Long): List<GeoCrossing> = watches.mapNotNull { w ->
        val lost = w.wifiLostAt ?: return@mapNotNull null
        if (now - lost < WIFI_CONFIRM_MS) return@mapNotNull null
        w.wifiLostAt = null
        w.side = Side.OUTSIDE
        GeoCrossing(w.zone.zoneId, w.transition, now, VIA_WIFI)
    }

    /** Milliseconds until the next fix is needed. */
    @Synchronized
    fun nextIntervalMs(): Long {
        if (watches.isEmpty()) return MAX_INTERVAL_MS
        if (needsFixNow()) return MIN_INTERVAL_MS
        val f = lastFix ?: return MIN_INTERVAL_MS
        var best = MAX_INTERVAL_MS
        for (w in watches) {
            // Inside a leave zone on its Wi-Fi: the Wi-Fi tells us when we go; no need to poll for it.
            if (w.transition == Zone.TRANSITION_EXIT && w.side == Side.INSIDE && onZoneWifi(w)) continue
            val d = distanceM(f.lat, f.lng, w.zone.lat, w.zone.lng)
            val toEdge = when {
                w.transition == Zone.TRANSITION_ENTER && w.side == Side.INSIDE -> w.radius + ENTER_HYSTERESIS_M - d
                else -> kotlin.math.abs(d - w.radius)
            }.coerceAtLeast(0.0)
            val floor = if (w.transition == Zone.TRANSITION_EXIT && w.side == Side.INSIDE) WALK_MPS else TRAVEL_MPS
            val speed = max((f.speedMps ?: 0.0) * 1.5, floor)
            best = min(best, (toEdge / speed * 1000).toLong())
        }
        return best.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    }

    /** GPS precision is worth its battery only near a boundary (or while confirming a Wi-Fi loss). */
    @Synchronized
    fun wantsHighAccuracy(): Boolean {
        if (needsFixNow()) return true
        val f = lastFix ?: return true
        return watches.any { w ->
            !(w.transition == Zone.TRANSITION_EXIT && w.side == Side.INSIDE && onZoneWifi(w)) &&
                kotlin.math.abs(distanceM(f.lat, f.lng, w.zone.lat, w.zone.lng) - w.radius) < HIGH_ACCURACY_WITHIN_M
        }
    }

    private fun onZoneWifi(w: Watch) = wifiBssid != null && wifiBssid in w.zone.wifiBssids.orEmpty()

    private fun judge(w: Watch, f: GeoFix, report: Boolean): GeoCrossing? {
        val d = distanceM(f.lat, f.lng, w.zone.lat, w.zone.lng)
        if (w.transition == Zone.TRANSITION_ENTER) {
            when {
                d <= w.radius -> {
                    val arrived = w.side == Side.OUTSIDE
                    w.side = Side.INSIDE
                    if (arrived && report) return GeoCrossing(w.zone.zoneId, w.transition, f.timeMs, VIA_GPS)
                }
                w.side == Side.UNKNOWN -> w.side = Side.OUTSIDE
                d > w.radius + ENTER_HYSTERESIS_M -> w.side = Side.OUTSIDE
            }
            return null
        }
        // Leaving.
        if (w.wifiLostAt != null) {
            if (d <= STILL_HERE_M && f.accuracyM <= STILL_HERE_M) {
                w.wifiLostAt = null // Wi-Fi blip at the spot itself: still here
                return null
            }
            w.wifiLostAt = null
            w.side = Side.OUTSIDE
            return if (report) GeoCrossing(w.zone.zoneId, w.transition, f.timeMs, VIA_WIFI) else null
        }
        if (onZoneWifi(w)) {
            w.side = Side.INSIDE
            return null
        }
        val clearlyOut = d - min(f.accuracyM, EXIT_ACCURACY_CAP_M) > w.radius
        when {
            clearlyOut -> {
                val left = w.side == Side.INSIDE
                w.side = Side.OUTSIDE
                if (left && report) return GeoCrossing(w.zone.zoneId, w.transition, f.timeMs, VIA_GPS)
            }
            d <= w.radius && f.accuracyM <= max(w.radius, 50.0) -> w.side = Side.INSIDE
        }
        return null
    }

    companion object {
        const val VIA_GPS = "gps"
        const val VIA_WIFI = "wifi"
        const val MIN_INTERVAL_MS = 5_000L
        const val MAX_INTERVAL_MS = 180_000L
        const val ENTER_HYSTERESIS_M = 300.0
        const val WIFI_CONFIRM_MS = 20_000L
        const val STILL_HERE_M = 30.0
        const val EXIT_ACCURACY_CAP_M = 20.0
        const val MAX_ACCURACY_M = 150.0
        const val HIGH_ACCURACY_WITHIN_M = 2_000.0
        /** Pessimistic speeds: arriving can be by car; walking out of a building can't. */
        const val TRAVEL_MPS = 8.0
        const val WALK_MPS = 2.0

        fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val r = 6_371_000.0
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lng2 - lng1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * r * asin(sqrt(min(1.0, a)))
        }
    }
}
