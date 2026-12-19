package dev.agentring.app.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.agentring.app.Graph
import dev.agentring.app.R
import dev.agentring.app.geo.GeoController

/**
 * Location reminders on the home screen: asks for location (then "Allow all the time", which
 * Android grants on a separate screen) and lists the places being watched. The reminders
 * themselves are set and cancelled by talking to the agent.
 */
@Composable
fun LocationRemindersCard(agentName: String) {
    val ctx = LocalContext.current
    val zones by Graph.geo.zones.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        Graph.geo.ensureService() // permission may have been granted in Settings meanwhile
        onPauseOrDispose {}
    }
    val after = { _: Any ->
        tick++
        Graph.geo.ensureService()
    }
    val fine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { after(it) }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { after(it) }
    val hasFine = remember(tick) { GeoController.hasFine(ctx) }
    val hasBackground = remember(tick) { GeoController.hasBackground(ctx) }

    BrandCard(Modifier.testTag("location_reminders")) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.geo_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                !hasFine -> {
                    Text(stringResource(R.string.geo_why, agentName), style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = {
                        fine.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }) { Text(stringResource(R.string.geo_allow)) }
                }
                !hasBackground -> {
                    Text(stringResource(R.string.geo_background_why), style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }) {
                        Text(stringResource(R.string.geo_allow_always))
                    }
                }
                zones.isEmpty() -> Text(stringResource(R.string.geo_none), style = MaterialTheme.typography.bodyMedium)
                else -> {
                    Text(
                        pluralStringResource(R.plurals.geo_watching, zones.size, zones.size),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    for (z in zones) {
                        val whenText = stringResource(
                            when {
                                z.onEnter && z.onExit -> R.string.geo_arrive_leave
                                z.onEnter -> R.string.geo_arrive
                                else -> R.string.geo_leave
                            },
                        )
                        Text("• ${z.name}: $whenText", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
