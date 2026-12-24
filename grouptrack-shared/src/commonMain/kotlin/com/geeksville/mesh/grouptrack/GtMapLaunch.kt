package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.geeksville.mesh.convoy.GtDownloadTracksPanel
import com.geeksville.mesh.convoy.TrackPickInfo
import com.grouptrack.shared.queue.GtTileCalc
import com.grouptrack.shared.queue.GtTileMath
import com.grouptrack.shared.settings.GtConfig
import com.grouptrack.shared.settings.GtSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MAPLAUNCH-2026-12-01: the map rows' PLATFORM values (method B). Each throws until installed -- Android in installStateImportSeams
 * (GtImportAndroid.kt), the iPad in installIosMapHost (GtIosPanels.kt). Rules live in GtMapLaunch, never here.
 */
object GtMapHost {
    private fun unset(n: String): Nothing = throw IllegalStateException("GtMapHost." + n + " was not set by the platform")
    var settings: () -> GtSettings = { unset("settings") }
    var io: () -> CoroutineDispatcher = { unset("io") }
    /** queue the box's map download (vector + elevation) */
    var queueArea: (box: GtAreaBox, replace: Boolean) -> Unit = { _, _ -> unset("queueArea") }
    /** queue the box's tile removal */
    var removeArea: (box: GtAreaBox) -> Unit = { _ -> unset("removeArea") }
    /** the tracks for "download maps along tracks" */
    var trackRows: () -> List<TrackPickInfo> = { unset("trackRows") }
    /** queue the corridors; (jobs, tiles, tracks skipped for no geometry) */
    var queueCorridors: (hashes: List<String>, replace: Boolean) -> Triple<Int, Int, Int> = { _, _ -> unset("queueCorridors") }
    var recipeRows: () -> Pair<List<GtRecipeRow>, List<GtRecipeRow>> = { unset("recipeRows") }
    /** the recipe a rider opened from a message, taken once ("" = opened from the menu) */
    var recipeTakePick: () -> String = { unset("recipeTakePick") }
    var recipeEstimate: (path: String) -> String = { _ -> unset("recipeEstimate") }
    var recipeReplaceLine: () -> String = { unset("recipeReplaceLine") }
    var recipeRestore: (path: String, label: String) -> String = { _, _ -> unset("recipeRestore") }
    var recipeSend: (path: String, label: String) -> String = { _, _ -> unset("recipeSend") }
    /** EXPORTSHARE-2026-12-01: every item of a type as ONE GPX (GtArtifactFiles.combinedGpx on the platform's database); null = none */
    var exportCombined: (type: String) -> Pair<Int, String>? = { _ -> unset("exportCombined") }
    /** STREAMPACK-2026-12-23: every item of [type] STREAMED into the sink (GtArtifactFiles.combinedGpxTo on the platform's database). Items written. */
    var exportTo: (type: String, out: okio.BufferedSink, progress: (Int, Int) -> Unit) -> Int = { _, _, _ -> unset("exportTo") }
    /** STATECOUNTS-2026-12-01: [trails, private, waypoints, points] from GtRead.stateTotals; -1 = could not be read */
    var stateTotals: () -> List<Int> = { unset("stateTotals") }
    /** TRAILCLEAN2-2026-12-01: the shared database pieces for the trail cleanup rows; null = no database open */
    var cleanupDb: () -> GtCleanupDb? = { unset("cleanupDb") }
    /** BACKUPDR-2026-12-01: the DR row. (geom_hash, name) rows per type for the fingerprint */
    var backupRows: (type: String) -> List<Pair<String, String>> = { _ -> unset("backupRows") }
    /** the newest map recipe: (file name, text, boxes); null = none */
    var newestRecipe: () -> Triple<String, String, List<DoubleArray>>? = { unset("newestRecipe") }
    /** write [text] as [name] into the recovery folder's [day] subfolder, replacing a file of that name; false = not written */
    var saveDr: (day: String, name: String, text: String) -> Boolean = { _, _, _ -> unset("saveDr") }
    /** UNPACKDISK-2026-12-23: a file already on disk into GroupTrack/<day>/<name> (copied, never read into memory). */
    var saveDrFile: (day: String, name: String, path: okio.Path) -> Boolean = { _, _, _ -> unset("saveDrFile") }
    /** where [day]'s folder is, as the rider finds it */
    var drPlace: (day: String) -> String = { _ -> unset("drPlace") }
    /** DRZIP-2026-12-04: writes the GTDR [bytes] as [name] into the GroupTrack folder, replacing one of that name. Returns its
     *  handle (Android content uri, iPad path) for EMAIL; null = not written, the reason logged -- the caller reports it. */
    var saveGtdr: (name: String, bytes: ByteArray) -> String? = { _, _ -> unset("saveGtdr") }
    /** DRZIP-2026-12-04: the platform's file-open host, so a restore row runs THE per-file restore (GtFileOpen.receive). */
    var fileOpenHost: () -> com.geeksville.mesh.convoy.GtFileOpenHost = { unset("fileOpenHost") }
    var online: () -> Boolean = { unset("online") }
    /** DBAUDIT-2026-11-03: the read-only database audit (logged) */
    var dbAudit: () -> Unit = { unset("dbAudit") }
    /** open MAP DOWNLOADS */
    var openQueue: () -> Unit = { unset("openQueue") }
    /** DRAUTO-2026-12-24: true = the platform restarts itself ([restart]); the iPad cannot (Apple), the rider closes and reopens it */
    var canRestart: () -> Boolean = { unset("canRestart") }
    /** DRAUTO-2026-12-24: end GroupTrack and start it again (Android); never returns there */
    var restart: () -> Unit = { unset("restart") }
}

/**
 * MAPLAUNCH-2026-12-01: THE SHARED LAUNCH for the Map menu's rows. The row sets GtArea.ready (the same line on both platforms);
 * this draws the screen. Android's AreaDraw.kt and the iPad's map both call it -- one copy of which screen a row opens and what
 * closing it does. The import rows go on through GtImportLaunch.
 */
@Composable
fun GtMapLaunch() {
    val done = { GtArea.ready.value = "" }
    val h = GtMapHost
    val scope = rememberCoroutineScope()
    when (GtArea.ready.value) {
        "download" -> {   // map.dl_area -- AREADL-2026-11-25
            val b = GtArea.box.value
            val est = remember(b) { GtTileMath.quickEstimate(b.north, b.south, b.east, b.west, GtConfig.DOWNLOAD_ZOOM_MIN, 18).tileCount }
            GtDownloadAreaConfirm(
                box = b, estimatedTiles = est, replace = GtDlDefaults.replace(h.settings()),
                onProceed = { rep ->
                    done()
                    scope.launch {
                        withContext(h.io()) { h.queueArea(b, rep) }
                        GtRouteLaunch.toast("Download queued \u2014 " + est + " tiles. See MAP DOWNLOADS.")   // MAPOPEN-2026-10-23
                    }
                },
                onCancel = done,
            )
        }
        "corridor" -> {   // CARDHOST-2026-12-17: the details card's SAVE MAPS -- ONE corridor through the shared confirm and corridor queue
            val b = GtArea.box.value
            val hash = GtArea.corridorHash.value
            val est = remember(b) { GtTileMath.quickEstimate(b.north, b.south, b.east, b.west, GtConfig.DOWNLOAD_ZOOM_MIN, 18).tileCount }
            GtDownloadAreaConfirm(
                box = b, estimatedTiles = est, replace = GtDlDefaults.replace(h.settings()),
                onProceed = { rep ->
                    done(); GtArea.corridorHash.value = ""
                    scope.launch {
                        val r = withContext(h.io()) { h.queueCorridors(listOf(hash), rep) }
                        GtRouteLaunch.toast(if (r.first == 0) "Nothing queued \u2014 no geometry stored for this item"
                            else "Queued " + r.first + " job(s), " + r.second + " tiles. See MAP DOWNLOADS.")
                    }
                },
                onCancel = { done(); GtArea.corridorHash.value = "" },
            )
        }
        "remove" -> {   // map.rm_area -- AREARM-2026-11-25
            val b = GtArea.box.value
            val n = remember(b) { GtTileCalc.calculateTiles(b.north, b.south, b.east, b.west, GtConfig.DOWNLOAD_ZOOM_MIN, 18, "", downloadZoom = 18).size }
            GtRemoveAreaConfirm(
                box = b, tilesPerLayer = n,
                onRemove = {
                    done()
                    scope.launch {
                        withContext(h.io()) { h.removeArea(b) }
                        GtRouteLaunch.toast("Removing tiles in this area \u2014 see MAP DOWNLOADS.")
                    }
                },
                onCancel = done,
            )
        }
        "tracks" -> {   // map.dl_tracks -- DLTRACKS-2026-11-25: no box, straight from the menu
            var rows by remember { mutableStateOf<List<TrackPickInfo>?>(null) }
            LaunchedEffect(Unit) { rows = withContext(h.io()) { h.trackRows() } }
            val all = rows ?: return   // still reading the tracks
            GtDownloadTracksPanel(
                tracks = all, replace = GtDlDefaults.replace(h.settings()),
                onProceed = { hashes, rep ->
                    done()
                    scope.launch {
                        val r = withContext(h.io()) { h.queueCorridors(hashes, rep) }
                        GtRouteLaunch.toast(if (r.third > 0) "Queued " + r.first + " job(s), " + r.second + " tiles - " + r.third +
                            " track(s) skipped (no geometry)" else "Queued " + r.first + " job(s), " + r.second + " tiles")
                    }
                },
                onCancel = done,
            )
        }
        "recipes" -> {   // map.recipes -- GTRECIPES-2026-10-23
            var rows by remember { mutableStateOf<Pair<List<GtRecipeRow>, List<GtRecipeRow>>?>(null) }
            val sentToMe = remember { h.recipeTakePick() }
            LaunchedEffect(Unit) { rows = withContext(h.io()) { h.recipeRows() } }
            GtRecipesPanel(
                rows = rows, sentToMe = sentToMe,
                estimateOf = { p -> withContext(h.io()) { h.recipeEstimate(p) } },
                replaceLine = h.recipeReplaceLine(),
                onRestore = { p, label -> withContext(h.io()) { h.recipeRestore(p, label) } },
                onQueued = { m -> GtRouteLaunch.toast(m); h.openQueue(); done() },
                onSend = { p, label -> h.recipeSend(p, label) },
                onClose = done,
            )
        }
        "backup" -> GtBackupScreen(done)   // map.backup -- BACKUPDR-2026-12-01
        "drrestore" -> GtDrRestoreScreen(done)   // DRZIP-2026-12-04: a tapped GTDR -- unpack + the restore checklist
        "exportall" -> GtExportFeaturesPanel(done)   // map.export_all -- EXPORTSHARE-2026-12-01
        "bystate" -> GtStateCountsScreen(done)   // map.imported -- STATECOUNTS-2026-12-01
        "rmfeat" -> GtRemoveFeaturesScreen(GtArea.box.value, done)   // map.rm_feat, the drawn box -- TRAILCLEAN2-2026-12-01
        "radius" -> GtAreaRadiusScreen(done)   // map.flyover -- ARERADIUS2-2026-12-01
        "trailsrc" -> GtTrailSourcesScreen(done)   // map.trailsrc -- TRAILCLEAN2-2026-12-01
        "features" -> {   // map.features -- SAVEDFEAT2-2026-12-01: the shared picker over GroupTrack Map Features, in the standard frame
            androidx.compose.ui.window.Dialog(onDismissRequest = done,
                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                GtScreenFrame("Work with exported map features", "map.features", done) {
                    com.geeksville.mesh.convoy.GtFilePickerBody(
                        family = com.geeksville.mesh.convoy.GtFileFamily.MAP_FEATURES, showImport = false) { }
                }
            }
        }
        "rider" -> {   // map.ridertrails -- RIDERSYNC-2026-12-01: create trails from tracks, the shared dialog over the shared engine
            var status by remember { mutableStateOf("") }
            var running by remember { mutableStateOf(false) }
            var result by remember { mutableStateOf<com.grouptrack.shared.rider.GtRiderTrails.Result?>(null) }
            com.geeksville.mesh.convoy.RiderTrailsDialog(
                status = status, result = result, running = running,
                onStart = {
                    running = true; status = "starting\u2026"; result = null
                    scope.launch {
                        result = withContext(h.io()) {
                            com.geeksville.mesh.convoy.GtTrackImportHost.rider()?.scanAll { d, t -> status = "scanning track $d of $t" }
                                ?: com.grouptrack.shared.rider.GtRiderTrails.Result(0, 0, 0.0, 0, 0, 0, 0, 0.0)   // no database (2.7e)
                        }
                        running = false; status = ""
                    }
                },
                onClose = done,
            )
        }
        "sync" -> {   // map.synctracks -- RIDERSYNC-2026-12-01: resync tracks with their files, the shared dialog over the shared engine
            var lines by remember { mutableStateOf(listOf<String>()) }
            var running by remember { mutableStateOf(false) }
            var result by remember { mutableStateOf<com.grouptrack.shared.track.GtTracks.TrackSyncResult?>(null) }
            com.geeksville.mesh.convoy.SyncTracksDialog(
                syncLines = lines, syncResult = result, syncRunning = running,
                onStart = {
                    running = true; lines = listOf("\u2014 starting sync \u2014"); result = null
                    scope.launch {
                        result = withContext(h.io()) {
                            com.geeksville.mesh.convoy.GtTrackImportHost.tracks()?.syncTracksFromFiles { l -> lines = lines + l }
                                ?: com.grouptrack.shared.track.GtTracks.TrackSyncResult(0, 0, 0, 0, emptyList())   // no database (2.7e)
                        }
                        running = false
                    }
                },
                onClose = done,
            )
        }
        else -> GtImportLaunch()   // the import rows (state, area, files, Downloads)
    }
}

/** EXPORTSHARE-2026-12-01: the export types, in export order (ExportAll.kt TYPES). */
private val EXPORT_TYPES = listOf("routes" to "routes", "tracks" to "tracks", "waypoints" to "waypoints", "trails" to "rider trails")

/** a name a file system takes, ending .gpx (GtArtifactFiles.safeGpxName's rule) */
private fun exportFileName(n: String): String {
    val c = n.trim().map { ch -> if (ch.isLetterOrDigit() || ch == ' ' || ch == '-' || ch == '_' || ch == '.') ch else '_' }.joinToString("")
    val b = c.ifBlank { "GroupTrack_export" }
    return if (b.endsWith(".gpx", ignoreCase = true)) b else "$b.gpx"
}

/** "x.gpx" taken -> "x (2).gpx", "x (3).gpx" ... the first free one */
private fun keepBothName(name: String, taken: Set<String>): String {
    val base = name.removeSuffix(".gpx"); var i = 2
    while ("$base ($i).gpx" in taken) i++
    return "$base ($i).gpx"
}

/**
 * EXPORTSHARE-2026-12-01 + EXPORTCONFIRM5-2026-12-01: Map > Export map features -- the SHARED screen. Each type's row carries its
 * file name beside it (default with date and time, editable when ticked); EXPORT saves, asks about a taken name, and the screen
 * stays up listing what it saved until DONE.
 */
@Composable
private fun GtExportFeaturesPanel(onDone: () -> Unit) {
    val h = GtMapHost
    val scope = rememberCoroutineScope()
    val stamp = remember {
        com.grouptrack.shared.text.GtTime.local(com.geeksville.mesh.convoy.HomeStateImportController.env().clock.localNow(), "yyyy-MM-dd_HHmm")
    }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var names by remember { mutableStateOf(EXPORT_TYPES.associate { (k, _) -> k to "GroupTrack_" + k.uppercase() + "_" + stamp }) }
    var handles by remember { mutableStateOf(listOf<String>()) }   // the saved files, for SHARE
    var busy by remember { mutableStateOf(false) }
    var clash by remember { mutableStateOf(listOf<String>()) }    // non-empty = the REPLACE / KEEP BOTH question is up
    var saved by remember { mutableStateOf<List<String>?>(null) } // non-null = the confirmation is up
    var packing by remember { mutableStateOf("") }   // STREAMPACK-2026-12-23 (Fred 09:34): the progress line while the .gtgx is built
    var forGt by remember { mutableStateOf(true) }   // EXPORTZIP-2026-12-23 (Fred 09:55): true = a GroupTrack user (.gtgx), false = another app (.zip)

    // GTGX-2026-12-23 (Fred 09:34): ONE .gtgx holding every ticked type, packed by streaming (one item in memory), then the email opens.
    fun doExport(replace: Boolean) {
        busy = true; packing = "Packing\u2026"
        scope.launch {
            val written: List<Pair<String, String>> = withContext(h.io()) {
                try {
                    // EXPORTZIP-2026-12-23: the same streamed members into a .gtgx (GroupTrack user) or a standard .zip (another app)
                    val tmp = okio.FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "gt_pack_tmp"
                    val gx = if (forGt) GtDrFormat.Writer(okio.FileSystem.SYSTEM, tmp, GtDrFormat.SIGNATURE_GX, "GTGX " + stamp) else null
                    val zw = if (forGt) null else GtZipWriter(okio.FileSystem.SYSTEM, tmp, stamp)
                    fun addMember(name: String, produce: (okio.BufferedSink) -> Int): Int = gx?.member(name, produce) ?: zw?.member(name, produce) ?: 0
                    val lines = ArrayList<String>()
                    for ((type, label) in EXPORT_TYPES) {
                        if (type !in picked) continue
                        // rider trails keep the DR prefix in a .gtgx so they restore AS rider trails (RIDERDR-2026-12-17); a .zip uses the name shown
                        val member = if (type == "trails" && forGt) com.grouptrack.shared.rider.GtRiderTrails.DR_FILE_PREFIX + stamp + ".gpx"
                            else exportFileName(names[type] ?: type)
                        val n = addMember(member) { out -> h.exportTo(type, out) { i, t -> packing = "Packing $label \u2014 $i of $t" } }
                        if (n > 0) lines.add(member + "  \u2014  " + n + " " + label)
                    }
                    if (gx?.isEmpty ?: zw?.isEmpty ?: true) emptyList()
                    else {
                        packing = "Saving the file\u2026"
                        val fileName = "GroupTrack_features_" + stamp + (if (forGt) ".gtgx" else ".zip")
                        val bytes = gx?.finish() ?: zw?.finish() ?: ByteArray(0)
                        val handle = h.saveGtdr(fileName, bytes)
                        if (handle == null) emptyList() else listOf(fileName to handle) + lines.map { it to "" }
                    }
                } catch (e: Throwable) {
                    com.grouptrack.shared.log.gtLogger("Export").e { "GTGX-2026-12-23: export failed: ${e.message}" }; emptyList()
                }
            }
            busy = false; packing = ""
            handles = written.map { it.second }.filter { it.isNotEmpty() }
            saved = written.map { it.first }
            if (handles.isNotEmpty()) com.geeksville.mesh.convoy.GtFolderService.sink().emailAll(handles, "GroupTrack OG map features",
                "Attached: " + written.first().first + " \u2014 map features from GroupTrack OG.\n\n" +
                    (if (forGt) "Open it on a tablet running GroupTrack OG to bring them in."
                     else "It is a standard .zip of GPX files \u2014 unzip it and open the .gpx files in your map app (onX, Gaia, Garmin and others)."))   // EXPORTZIP-2026-12-23
        }
    }

    androidx.compose.ui.window.Dialog(onDismissRequest = { if (!busy) onDone() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GtScreenFrame("Export map features", "map.export_all", onDone, note = if (busy) packing.ifEmpty { "Exporting \u2014 leave this open" } else "") {
            androidx.compose.foundation.layout.Column(
                androidx.compose.ui.Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(16.dp),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                val done = saved
                if (done != null) {   // the confirmation -- the screen stays up until DONE
                    androidx.compose.material3.Text(if (done.isEmpty()) "Nothing was exported — none of the ticked types have anything on this tablet yet."
                        else if (forGt) "Packed into one GroupTrack file (.gtgx), saved in your GroupTrack folder, and your email opened:"
                        else "Packed into one .zip of GPX files for other apps, saved in your GroupTrack folder, and your email opened:", color = Gt.text, fontSize = 14.sp)   // EXPORTZIP-2026-12-23
                    done.forEach { n -> androidx.compose.material3.Text("• " + n, color = Gt.accent, fontSize = 14.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace) }
                    if (done.isNotEmpty()) androidx.compose.material3.Text("Rename, share or delete them in Work with exported map features.",
                        color = Gt.dim, fontSize = 13.sp)
                    androidx.compose.foundation.layout.Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                        if (done.isNotEmpty()) GtButton("SHARE", {   // the files just saved -- the picker's SHARE (emailAll)
                            com.geeksville.mesh.convoy.GtFolderService.sink().emailAll(handles, "GroupTrack OG map features",
                                "Attached: " + done.joinToString(", ") + ", exported from GroupTrack OG.\n\n" +
                                    "Open an attachment on a tablet running GroupTrack OG to bring it in.")
                        })
                        GtButton("DONE", onDone)
                    }
                } else {
                    // EXPORTZIP-2026-12-23 (Fred 09:55): who is it for -- decides the file kind
                    androidx.compose.material3.Text("WHO IS IT FOR?", color = Gt.text, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                    listOf(true to "A GroupTrack user \u2014 one .gtgx file; GroupTrack OG opens it on their tablet",
                        false to "Another app (onX, Gaia, Garmin, a computer) \u2014 one .zip of plain GPX files").forEach { (v, text) ->
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            modifier = androidx.compose.ui.Modifier.fillMaxWidth().clickable(enabled = !busy) { forGt = v }) {
                            androidx.compose.material3.RadioButton(selected = forGt == v, onClick = { forGt = v }, enabled = !busy,
                                colors = androidx.compose.material3.RadioButtonDefaults.colors(selectedColor = Gt.accent, unselectedColor = Gt.text))
                            androidx.compose.material3.Text(text, color = Gt.text, fontSize = 14.sp)
                        }
                    }
                    androidx.compose.material3.Text("Tick what to export. Everything ticked is packed into ONE file " +
                        (if (forGt) "(.gtgx)" else "(.zip)") + " and your email opens with it attached. Each type keeps the name beside it inside the file.",
                        color = Gt.text, fontSize = 13.sp)   // GTGX-2026-12-23 / EXPORTZIP-2026-12-23
                    if (busy) androidx.compose.material3.Text(packing, color = Gt.accent, fontSize = 14.sp)   // STREAMPACK-2026-12-23
                    // EXPORTHEADER-2026-12-01: the columns, named -- over the tick (48 dp), the type (120 dp) and the name
                    androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.width(48.dp))
                        androidx.compose.material3.Text("TYPE", color = Gt.text, fontSize = 12.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = androidx.compose.ui.Modifier.width(120.dp))
                        androidx.compose.material3.Text("FILE NAME ASSIGNED", color = Gt.text, fontSize = 12.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                    }
                    EXPORT_TYPES.forEach { (key, label) ->
                        val on = key in picked
                        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            modifier = androidx.compose.ui.Modifier.fillMaxWidth()) {
                            androidx.compose.material3.Checkbox(checked = on, enabled = !busy,
                                onCheckedChange = { v -> picked = if (v) picked + key else picked - key },
                                colors = androidx.compose.material3.CheckboxDefaults.colors(checkedColor = Gt.accent, uncheckedColor = Gt.text, checkmarkColor = Gt.panel))
                            androidx.compose.material3.Text(label, color = Gt.text, fontSize = 14.sp,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                modifier = androidx.compose.ui.Modifier.width(120.dp))
                            GtTextField(names[key] ?: "", { v -> names = names + (key to v) },
                                androidx.compose.ui.Modifier.weight(1f), suffix = ".gpx", enabled = on && !busy)   // TEXTFIELD-2026-12-01
                        }
                    }
                    androidx.compose.foundation.layout.Row(androidx.compose.ui.Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                        GtButton("SELECT ALL", { picked = EXPORT_TYPES.map { it.first }.toSet() }, enabled = !busy && picked.size < EXPORT_TYPES.size)
                        GtButton("EXPORT", { doExport(false) }, enabled = !busy && picked.isNotEmpty())   // GTGX-2026-12-23: one new .gtgx -- no name clash to ask about
                    }
                }
            }
        }
    }
    if (clash.isNotEmpty()) androidx.compose.material3.AlertDialog(
        onDismissRequest = { clash = emptyList() },
        title = { androidx.compose.material3.Text("Already in GroupTrack Map Features") },
        text = { androidx.compose.material3.Text(clash.joinToString("\n") +
            "\n\nREPLACE overwrites the file(s) above. KEEP BOTH saves the new one(s) with (2) added to the name.") },
        confirmButton = { GtButton("KEEP BOTH", { clash = emptyList(); doExport(false) }) },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                androidx.compose.material3.TextButton(onClick = { clash = emptyList(); doExport(true) }) {
                    androidx.compose.material3.Text("REPLACE", color = Gt.bad) }
                androidx.compose.material3.TextButton(onClick = { clash = emptyList() }) { androidx.compose.material3.Text("CANCEL") }
            }
        },
    )
}

@Composable
private fun ExportTickRow(label: String, on: Boolean, enabled: Boolean, set: (Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = androidx.compose.ui.Modifier.fillMaxWidth().clickable(enabled = enabled) { set(!on) }.padding(vertical = 4.dp)) {
        androidx.compose.material3.Checkbox(checked = on, onCheckedChange = set, enabled = enabled,
            colors = androidx.compose.material3.CheckboxDefaults.colors(checkedColor = Gt.accent, uncheckedColor = Gt.text, checkmarkColor = Gt.panel))
        androidx.compose.material3.Text(label, color = Gt.text, fontSize = 14.sp,
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
}
