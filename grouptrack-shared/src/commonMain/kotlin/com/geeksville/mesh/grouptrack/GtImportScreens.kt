package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.geeksville.mesh.convoy.HomeStatePickerScreen

/*
 * IMPORTSCREENS-2026-12-01 (step 4b): the import process's screens, moved as-is from app MapScreens.kt (navxref:
 * map.trails_state -> GtImportStateScreen, map.trails_area -> GtImportAreaScreen, both -> GtImportFrame -> GtScreenFrame).
 * Same package, so callers read unchanged. HELP is the shared manual through the common help framework
 * (LocalGtPanelChrome), as every shared GtPanel. The area screen takes the shared GtAreaBox (Android's DownloadBbox is app-only; AreaDraw built it from GtArea.box).
 */

/** GTIMPORTS-2026-10-23: Import trails by state -- the trail import in STATE mode (no box), as the planner opens it. */
@Composable
fun GtImportStateScreen(onDone: () -> Unit) {
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GtImportFrame(onDone) { HomeStatePickerScreen(onNavigateBack = onDone) }   // GTSTD
    }
}

/** Import trails by area: the trail import in area mode, as the planner opens it (S, W, N, E). */
@Composable
fun GtImportAreaScreen(box: GtAreaBox, onDone: () -> Unit) {
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GtImportFrame(onDone) {   // GTSTD
            HomeStatePickerScreen(onNavigateBack = onDone, areaBbox = doubleArrayOf(box.south, box.west, box.north, box.east))
        }
    }
}

/**
 * GTSTD-2026-10-23: the standard header for a full-screen module -- title, [extra] buttons, HELP,
 * ISSUE, X; [content] below.
 *
 * PANELSTD-2026-11-18 (Fred 06:49): "all new screens have to adhere to dro[id] standards[:] help,
 * open issue and close on every panel[,] and color and presentation are dro[id] fi[d]el[i]ty light or
 * dark for grouptrack."
 *
 * ⛔ THIS FRAME DID NOT MEET THAT STANDARD. It is dated GTSTD-2026-10-23; the ISSUE rule is
 * ISSUE-2026-10-24 ("HELP - ISSUE - close, on every panel", GtPanel.kt) -- one day later -- so the
 * button was added to GtPanel and never here. SEVEN screens use this frame and not one supplied ISSUE
 * through [extra]: the state counts, the one import, import-trails-from-GPX, convert-to-GPX, import
 * trails, delete-trails-by-source and the vector map test. Fixed HERE rather than in each screen, so a
 * new screen meets the standard by construction.
 * ⚠ Colour and light/dark need nothing: Gt.panel / Gt.text / Gt.dim / Gt.accent / Gt.bad are read
 * from the current scheme by ROLE (STD1-2026-10-24), so a frame built from them follows the theme.
 */
@Composable
fun GtScreenFrame(title: String, helpId: String, onClose: () -> Unit, note: String = "",
                  extra: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxSize().background(Gt.panel)) {
        Row(modifier = Modifier.fillMaxWidth().background(Gt.panel).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = Gt.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                if (note.isNotEmpty()) Text(note, color = Gt.dim, fontSize = 12.sp)
            }
            extra()
            // IMPORTSCREENS-2026-12-01: HELP + ISSUE through the common help framework, as GtPanel, in the frame's own look (TextButton, 15sp)
            val chrome = LocalGtPanelChrome.current
            TextButton(onClick = { chrome.openHelp(helpId) }) { Text("HELP", color = Gt.accent, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
            chrome.IssueButton(helpId, Gt.accent)
            GtCloseButton(onClose)
        }
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}

/** GTSTD-2026-10-23: the trail import in the standard frame, with CANCEL IMPORT while one runs (the real cancel). */
@Composable
fun GtImportFrame(onClose: () -> Unit, content: @Composable () -> Unit) {
    com.geeksville.mesh.convoy.HomeStateImportController.progress.collectAsState().value   // recompose as the import moves
    val importing = com.geeksville.mesh.convoy.HomeStateImportController.isImporting
    GtScreenFrame("Import trails", "map.trails_state", onClose,
        note = if (importing) "Importing \u2014 X closes this view, the import keeps running" else "",
        extra = { if (importing) TextButton(onClick = { com.geeksville.mesh.convoy.HomeStateImportController.cancelImport() }) {
            Text("CANCEL IMPORT", color = Gt.bad, fontWeight = FontWeight.Bold) } },
        content = content)
}

/**
 * IMPORTLAUNCH-2026-12-01: THE SHARED LAUNCH for the import rows. The Map menu row sets GtArea.ready (the same line on both platforms:
 * "map.trails_state" to { GtArea.ready.value = "state" }); this turns that into the screen. Android's AreaDraw.kt and the iPad's
 * map both call it, so which screen a row opens, and what closing it does, is one copy. The area row ("import") joins in its pass.
 */
@Composable
fun GtImportLaunch() {
    val done = { GtArea.ready.value = "" }
    when (GtArea.ready.value) {
        "state" -> GtImportStateScreen(done)   // map.trails_state, GTIMPORTS-2026-10-23
        "import" -> GtImportAreaScreen(GtArea.box.value, done)   // map.trails_area, the drawn box -- AREALAUNCH-2026-12-01
        "gpx" -> GtImportFilesScreen(fromDownloads = false, onDone = done)   // map.gpx -- FILESLAUNCH-2026-12-01
        "downloads" -> GtImportFilesScreen(fromDownloads = true, onDone = done)   // map.downloads -- FILESLAUNCH-2026-12-01
    }
}

/** FILESLAUNCH-2026-12-01: Import files / Import from Downloads -- the SHARED import screen (IMPMOVE-2026-12-01) in the standard frame. */
@Composable
fun GtImportFilesScreen(fromDownloads: Boolean, onDone: () -> Unit) {
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        if (fromDownloads) GtScreenFrame("Import from Downloads", "map.downloads", onDone) {
            com.geeksville.mesh.convoy.ConvoyTrackImportScreen(onDismiss = onDone, fromDownloads = true) }
        else GtScreenFrame("Import files \u2014 GPX, KML, KMZ, GeoJSON", "map.gpx", onDone) {
            com.geeksville.mesh.convoy.ConvoyTrackImportScreen(onDismiss = onDone, fromDownloads = false) }
    }
}
