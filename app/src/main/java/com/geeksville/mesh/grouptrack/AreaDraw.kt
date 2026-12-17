package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState   // GTOFFGRID-2026-10-23
import com.geeksville.mesh.convoy.DownloadQueueManager   // GTOFFGRID-2026-10-23
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.DownloadBbox

// AREADL-2026-11-25: GtArea (purpose, ready, box, label, take) MOVED to commonMain -- GtAreaDraw.kt, same package.

/**
 * The draw bar while a box is awaited, then the module the box was drawn for. [js] runs a call on the map page.
 * Every module is its own screen (MapScreens.kt) -- this only chooses which one.
 */
@Composable
fun GtAreaHost(js: (String) -> Unit, barModifier: Modifier) {
    GtOffGrid.js = js   // GTOFFGRID-2026-10-23: the off-grid overlays draw on this page
    GtOffGrid.host = GtOffGridAndroid   // OFFGRIDSHARE-2026-12-05: the shared object's Android primitives
    // GTOFFGRID: "Downloading" follows the queue while it is ticked.
    val qNow = DownloadQueueManager.queue.collectAsState().value
    LaunchedEffect(qNow) { if (GtOffGrid.downloading.value) GtOffGrid.setDownloading(true) }
    GtAreaDrawBar(js, barModifier)   // AREADL-2026-11-25: the SHARED draw bar (and its clear-the-box rule)
    val done = { GtArea.ready.value = "" }
    val bb = GtArea.box.value.let { DownloadBbox(north = it.north, south = it.south, east = it.east, west = it.west) }   // AREADL-2026-11-25
    when (GtArea.ready.value) {
        "download" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01: the shared map launch
        "corridor" -> GtMapLaunch()   // CARDHOST-2026-12-17: the details card's SAVE MAPS (one corridor)
        "remove" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01: the shared map launch
        "rmfeat" -> GtMapLaunch()   // TRAILCLEAN2-2026-12-01 (was GtRemoveFeaturesScreen, TRAILCLEAN-2026-11-04)
        "trailsrc" -> GtMapLaunch()   // TRAILCLEAN2-2026-12-01 (was GtTrailSourcesScreen, TRAILCLEAN-2026-11-04)
        "import" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01 (was GtImportLaunch)
        "recipes" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01: the shared map launch
        "emergency" -> GtEmergencyScreen(done)   // VECEMERGENCY-2026-10-31
        "state" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01 (was GtImportLaunch)
        "gpx" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01 (was GtImportLaunch)
        "downloads" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01 (was GtImportLaunch)
        "rider" -> GtMapLaunch()   // RIDERSYNC-2026-12-01 (was GtRiderTrailsScreen, GTIMPORTS-2026-10-23)
        "gpxtrails" -> GtImportGpxTrailsScreen(done)   // MAPIMPORTS-2026-10-30
        "convert" -> GtConvertGpxScreen(done)   // MAPIMPORTS-2026-10-30
        "sync" -> GtMapLaunch()   // RIDERSYNC-2026-12-01 (was GtSyncTracksScreen, GTSYNC-2026-10-23)
        "radius" -> GtMapLaunch()   // ARERADIUS2-2026-12-01 (was GtAreaRadiusScreen, GTRADIUS-2026-10-23)
        "rmtrack" -> GtRemoveTrackScreen(done)   // GTHEAVY-2026-10-23
        "refresh" -> GtRefreshSourceScreen(done)   // GTHEAVY-2026-10-23
        "backup" -> GtMapLaunch()   // BACKUPDR-2026-12-01 (was a toast from GtBackup.start)
        "drrestore" -> GtMapLaunch()   // DRZIP-2026-12-04: a tapped GTDR -- the shared restore checklist
        "exportall" -> GtMapLaunch()   // EXPORTSHARE-2026-12-01 (was GtExportFeaturesScreen, EXPORTONE-2026-11-18)
        "features" -> GtMapLaunch()   // SAVEDFEAT2-2026-12-01 (was GtSavedFeaturesScreen, SAVEDFEAT-2026-11-18)
        "bystate" -> GtMapLaunch()   // STATECOUNTS-2026-12-01 (was GtStateCountsScreen, AREASKIP-2026-10-24)
        "tracks" -> GtMapLaunch()   // MAPLAUNCH-2026-12-01: the shared map launch
    }
    // AREADL-2026-11-25: the drawn box's clear rule moved into GtAreaDrawBar with the bar.
}
