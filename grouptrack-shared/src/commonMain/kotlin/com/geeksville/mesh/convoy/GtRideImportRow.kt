package com.geeksville.mesh.convoy

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.font.FontWeight
import com.geeksville.mesh.grouptrack.Gt
import com.geeksville.mesh.grouptrack.GtButton
import com.grouptrack.shared.log.gtLogger
import okio.Path.Companion.toPath

/**
 * RIDEIMPORT4-2026-12-01: Rides > Import a ride, ONE function on both platforms (Fred 12-01 20:05-20:06). The rider picks the ride file
 * with the platform's own file picker, opened in the GroupTrack Rides folder; the shared import (GtRideImport.importRide) stores the
 * ride and stages its GPX; the shared import panel then opens with that GPX ticked (RIDEIMPORT2-2026-09-24: "reuse is everything").
 */
object GtRideImportHost {
    private fun unset(n: String): Nothing = throw IllegalStateException("GtRideImportHost." + n + " was not set by the platform")
    /** the platform's file picker, opened in the GroupTrack Rides folder; hands back ONE file's handle (a uri / a path) */
    var pickOne: @Composable (onPicked: (String) -> Unit) -> (() -> Unit) = { _ -> unset("pickOne") }
    /** RIDECONVOY-2026-12-01: the picked file's NAME (a uri's display name / a path's last part) */
    var nameOf: (handle: String) -> String = { _ -> unset("nameOf") }
    /** the picked file's text */
    var readText: (handle: String) -> String = { _ -> unset("readText") }
    /** GtRideImport.importRide with the platform's ride files and import platform; returns the rider's message */
    var importRide: (text: String) -> String = { _ -> unset("importRide") }
}

/** RIDEIMPORT4-2026-12-01: the hand-off (was app RideImportLauncher + iOS IosRideImportLauncher). "" = nothing waiting (CODE RULE 1). */
object RideImportLauncher {
    /** the staged GPX of an imported ride -- the shared import panel opens with it ticked */
    val pending = mutableStateOf("")
    /** the import's message to the rider -- stays on screen until DONE */
    val message = mutableStateOf("")
    fun offer(gpxPath: String) { pending.value = gpxPath }
    fun clear() { pending.value = "" }
}

private val rideLog = gtLogger("RideImport")
/** RIDECONVOY-2026-12-01: the ride file's extension -- the one file of a shared ride that GroupTrack imports */
const val RIDE_EXT = ".convoy"
/** PICKNOTICE2-2026-12-01: the notice's red line (Fred 20:21) */
const val RIDE_WARNING = "Choose ONLY the ride's .convoy file. The .gpx and waypoint files sent with it are for riders without GroupTrack."
const val NOT_A_CONVOY = "Choose the ride's .convoy file. The GPX and waypoint files sent with a ride are for riders without " +
    "GroupTrack -- import those with Map \u203a Import files."

/** The row's launch: returns the opener. Remember it in the host's composition, call it from the menu action. */
@Composable
fun rememberRideImport(): () -> Unit {
    // PICKNOTICE2-2026-12-01 (Fred 20:21): the notice first, with the red line -- then the platform's picker
    val notice = rememberPickerNotice("to choose the ride file you want to import. It opens in your GroupTrack Rides folder", "file", RIDE_WARNING)
    val open = GtRideImportHost.pickOne { handle ->
    RideImportLauncher.message.value = try {
        // RIDECONVOY-2026-12-01 (Fred 20:18): only the .convoy -- the .gpx and waypoint files sent with it have their own import
        if (!GtRideImportHost.nameOf(handle).endsWith(RIDE_EXT, ignoreCase = true)) NOT_A_CONVOY
        else GtRideImportHost.importRide(GtRideImportHost.readText(handle))
    } catch (e: Exception) {
        rideLog.e { "RIDEIMPORT4-2026-12-01: could not read " + handle + ": " + e.message }
        "Could not read the file: " + (e.message ?: "unknown error")
    }
    }
    return { notice.ask(open) }
}

/** Both hosts draw this: the import panel for a staged ride GPX, and the import's message (on top) until DONE. */
@Composable
fun GtRideImportLayer() {
    val p = RideImportLauncher.pending.value
    // RIDELAYERFRAME-2026-12-03: the standard frame (HELP map.gpx, ISSUE, close), as Map > Import files (GtImportFilesScreen).
    if (p.isNotEmpty()) androidx.compose.ui.window.Dialog(onDismissRequest = { RideImportLauncher.clear() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        com.geeksville.mesh.grouptrack.GtScreenFrame("Import files — GPX, KML, KMZ, GeoJSON", "map.gpx", { RideImportLauncher.clear() }) {
            ConvoyTrackImportScreen(onDismiss = { RideImportLauncher.clear() }, preloaded = listOf(p.toPath()), fromDownloads = false)
        }
    }
    val m = RideImportLauncher.message.value
    if (m.isNotEmpty()) AlertDialog(
        onDismissRequest = { RideImportLauncher.message.value = "" },
        title = { Text("Import a ride", color = Gt.text, fontWeight = FontWeight.Bold) },
        text = { Text(m, color = Gt.text) },
        confirmButton = { GtButton("DONE", { RideImportLauncher.message.value = "" }) },
        containerColor = Gt.panel,
    )
}
