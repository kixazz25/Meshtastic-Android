package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.GtTrailCheck
import com.geeksville.mesh.convoy.HomeStateImportController
import com.geeksville.mesh.convoy.RideStats
import com.grouptrack.shared.artifact.GtArtifactSink
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.mapstate.GtMapState
import com.grouptrack.shared.platform.GtBuildInfo
import com.grouptrack.shared.text.GtFmt
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * SETTINGSHARE-2026-12-02 (Fred 13:14 / 13:19 / 13:24 "c"): menu.settings -- ONE launch and ONE set of the
 * three tool dialogs for both platforms. Android's ConvoySettingsScreen (REMOVEALLTRAILS-2026-10-10,
 * TRAILCHECK-2026-10-10, STATSPANEL-2026-10-20) is the base; the iPad's copies (TRAILCLEAR-2026-11-20,
 * TRAILCHECKWIRE-2026-11-21, RIDESTATSPANEL-2026-11-21) are replaced by this.
 *
 * The dialogs call COMMON functions only: GtWrite.clearAllTrailData, GtTrailCheck.run, RideStats.reset.
 * The databases come from the EXISTING GtMapHost.cleanupDb (TRAILCLEAN2-2026-12-01) and the folders and
 * clock from the EXISTING HomeStateImportController.env. No new seam: the host hands over values only.
 */
object SettingsLauncher {
    val showing = mutableStateOf(false)
    fun open() { showing.value = true }
    fun close() { showing.value = false }
}

object GtSettingsTools {
    val clearAsk = mutableStateOf(false)
    val clearBusy = mutableStateOf(false)
    val clearDone = mutableStateOf<String?>(null)
    val statsOpen = mutableStateOf(false)
    val statsText = mutableStateOf("")
    val tcOpen = mutableStateOf(false)
    val tcInput = mutableStateOf("")
    val tcBusy = mutableStateOf(false)
    val tcResult = mutableStateOf<JsonObject?>(null)

    /** Android's row is clickable(enabled = !trailClearBusy): a second tap while it runs does nothing. */
    fun removeTrailData() { if (!clearBusy.value) clearAsk.value = true }
    fun checkTrail() { tcOpen.value = true; tcResult.value = null }
    /** REPORT first, then open -- Android's order, so the dialog never shows a stale body. */
    fun rideStats(report: () -> String) { statsText.value = report(); statsOpen.value = true }
}

/**
 * Draw with the settings panel. [ownershipPath]: the host's GtHkEnv.ownershipFilePath(). [build]: the host's
 * GtBuildInfo (the same one the panel's build line uses). [sink]: the host's GtArtifactSink, for SEND.
 * [report]: the host's call to the common RideStats.report with its own time zone and radio figures.
 */
@Composable
fun GtSettingsDialogs(ownershipPath: String, build: GtBuildInfo, sink: GtArtifactSink, report: () -> String) {
    val t = GtSettingsTools
    val scope = rememberCoroutineScope()

    // ── Remove all trail data (REMOVEALLTRAILS-2026-10-10) ──
    if (t.clearAsk.value) AlertDialog(
        onDismissRequest = { t.clearAsk.value = false },
        title = { Text("Remove all trail data?") },
        text = {
            Text("This deletes every trail on this tablet — state trails and rider trails — and their details.\n\n" +
                "Your tracks, routes, waypoints and downloaded maps are not touched.\n\n" +
                "Trails stay gone until you import them again: Import Trails by State, then ADD TRAILS FROM TRACKS.\n\n" +
                "This cannot be undone.")
        },
        confirmButton = {
            TextButton(onClick = {
                t.clearAsk.value = false
                t.clearBusy.value = true
                scope.launch {
                    val db = withContext(GtMapHost.io()) { GtMapHost.cleanupDb() }
                    val r = withContext(GtMapHost.io()) { db?.writer?.clearAllTrailData() }
                    if (db != null && r != null && r.trails > 0) db.trailsChanged()   // the maps reload
                    t.clearBusy.value = false
                    val err = if (r == null) "the trail database is not open" else r.error
                    val trails = r?.trails ?: 0
                    val props = r?.properties ?: 0
                    t.clearDone.value = if (err == null)
                        "Removed " + GtFmt.d(trails) + " trails and " + GtFmt.d(props) +
                            " trail details.\n\nNext: Import Trails by State for your states, then ADD TRAILS FROM TRACKS."
                    else
                        "Removed " + GtFmt.d(trails) + " trails and " + GtFmt.d(props) +
                            " trail details, but not everything worked:\n" + err + "\n\nRun Remove all trail data again before importing."
                }
            }) { Text("REMOVE") }
        },
        dismissButton = { TextButton(onClick = { t.clearAsk.value = false }) { Text("CANCEL") } },
        containerColor = Gt.panel, titleContentColor = Gt.text, textContentColor = Gt.text,
    )
    if (t.clearBusy.value) AlertDialog(
        onDismissRequest = { },
        confirmButton = { },
        title = { Text("Removing trail data…") },
        text = { Text("This can take a minute on a tablet with many trails.") },
        containerColor = Gt.panel, titleContentColor = Gt.text, textContentColor = Gt.text,
    )
    t.clearDone.value?.let { msg ->
        AlertDialog(
            onDismissRequest = { t.clearDone.value = null },
            confirmButton = { TextButton(onClick = { t.clearDone.value = null }) { Text("OK") } },
            title = { Text("Trail data") },
            text = { Text(msg) },
            containerColor = Gt.panel, titleContentColor = Gt.text, textContentColor = Gt.text,
        )
    }

    // ── Check a trail (TRAILCHECK-2026-10-10) ──
    if (t.tcOpen.value) AlertDialog(
        onDismissRequest = { if (!t.tcBusy.value) { t.tcOpen.value = false; t.tcResult.value = null } },
        title = { Text("Check a trail") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("First open the map on the spot where the trail should be — the check uses each map's last view.\n\n" +
                    "Then enter the trail's Agency Id (from its detail panel on a tablet that shows it), its Id, or part of its name.",
                    fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = t.tcInput.value, onValueChange = { t.tcInput.value = it; t.tcResult.value = null }, singleLine = true,
                    label = { Text("Agency Id, Id or name") }, modifier = Modifier.fillMaxWidth())
                if (t.tcBusy.value) Text("Checking…", fontSize = 13.sp)
                t.tcResult.value?.let { r ->
                    Spacer(Modifier.height(8.dp))
                    Text(GtOrgJson.optString(r, "verdict"), fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            val r = t.tcResult.value
            if (r == null) {
                TextButton(enabled = !t.tcBusy.value && t.tcInput.value.isNotBlank(), onClick = {
                    t.tcBusy.value = true
                    val q = t.tcInput.value
                    scope.launch {
                        t.tcResult.value = withContext(GtMapHost.io()) {
                            try {
                                val db = GtMapHost.cleanupDb()
                                if (db == null) GtSettingsToolsVerdict.of("The trail database is not open.")
                                else {
                                    val env = HomeStateImportController.env()
                                    GtTrailCheck.run(
                                        spatial = db.spatial,
                                        ext = db.data,
                                        mapState = GtMapState(env.files, env.paths),
                                        ownershipPath = ownershipPath,
                                        importsDir = env.paths.dir("imports"),
                                        fs = env.files.fs,
                                        build = build,
                                        nowMs = env.clock.epochMs(),
                                        input = q,
                                    )
                                }
                            } catch (e: Exception) { GtSettingsToolsVerdict.of("The check failed: " + e.message) }
                        }
                        t.tcBusy.value = false
                    }
                }) { Text("CHECK") }
            } else {
                TextButton(onClick = {
                    sink.emailText("GroupTrack OG trail check: " + t.tcInput.value.trim(), GtTrailCheck.pretty(r))
                }) { Text("SEND") }
            }
        },
        dismissButton = {
            TextButton(enabled = !t.tcBusy.value, onClick = { t.tcOpen.value = false; t.tcResult.value = null }) { Text("CLOSE") }
        },
        containerColor = Gt.panel, titleContentColor = Gt.text, textContentColor = Gt.text,
    )

    // ── Ride statistics (STATSPANEL-2026-10-20) ──
    if (t.statsOpen.value) AlertDialog(
        onDismissRequest = { t.statsOpen.value = false },
        title = { Text("Ride statistics") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(t.statsText.value, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        },
        confirmButton = { TextButton(onClick = { t.statsText.value = report() }) { Text("REFRESH") } },
        dismissButton = {
            Row {
                TextButton(onClick = { RideStats.reset(); t.statsText.value = report() }) { Text("RESET") }
                TextButton(onClick = { t.statsOpen.value = false }) { Text("CLOSE") }
            }
        },
        containerColor = Gt.panel, titleContentColor = Gt.text, textContentColor = Gt.text,
    )
}

/** The one-field result Android's TrailCheck returns when it cannot run ("verdict" only). */
private object GtSettingsToolsVerdict {
    fun of(s: String) = JsonObject(mapOf("verdict" to JsonPrimitive(s)))
}
