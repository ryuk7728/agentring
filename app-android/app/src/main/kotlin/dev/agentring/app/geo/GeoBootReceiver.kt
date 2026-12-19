package dev.agentring.app.geo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.agentring.app.Graph

/** Resumes watching after a reboot or an app update (the zones are cached, so no network is needed). */
class GeoBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Graph.pairing.current == null) return
        Graph.geo.ensureService()
        Graph.geo.refresh()
    }
}
