package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.ConvoyRouteToolbar
import com.geeksville.mesh.convoy.GtRouteDraft
import com.geeksville.mesh.convoy.ROUTE_LS_NEW
import com.geeksville.mesh.convoy.ROUTE_METHOD_P2P
import com.geeksville.mesh.convoy.RouteManager
import com.geeksville.mesh.convoy.gtNotesFromNarrative
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.route.GtRoute
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * ROUTEHOST-2026-12-02 (2.8b, route.manual step 2 of 3): THE MANUAL ROUTE HOST, SHARED.
 *
 * Fred 12-02 07:57 / 08:12: share the screens and the code of the existing process -- "once code base" -- no code
 * changes. Everything here is RouteModule.kt's (Android, GtRouteHost), MOVED: the toolbar's callbacks (:1135-1170),
 * the work-in-progress notes button and panel (:1336-1356), the Discard dialog (:1397-1426) and the in-progress
 * picker (:1464-1498). Both platforms now draw these from here; each host keeps only its own primitives
 * (GtRouteLaunch's seams: js, buildLine, autosave, loadDraft, isInOpenBatch, toast) and its own save dialog state.
 *
 * Two platform words were swapped for their shared equivalents, nothing else:
 *   - android.widget.Toast -> GtRouteLaunch.toast (Android installs a Toast, LENGTH_LONG -- the same length).
 *   - GtDialogTitle (app-side) -> GtDialogHead (shared: title + HELP + ISSUE + X, the panel standard).
 * Android's RouteDraftStore calls become the shared twins over the SAME route_drafts tree (GtRoute.env is
 * RouteDraftStore's own json primitives on Android -- RouteExplorer.kt:25-40):
 *   listDrafts -> GtRouteDraft.listDrafts (RouteDraftStore.listDrafts:809, field for field)
 *   draftExists -> GtRouteDraft.draftExists · readNotes -> [draftNotes] · deleteDraft -> [deleteDraft] (:908, with its
 *   BATCHDELETE-2026-10-07 refusal; its pruneFromBatch heal cannot fire after that refusal, so it is not carried).
 *
 * REMOVED, not moved: the "Unfinished route" resolver (:1428-1462) -- R.showResolver is never set true anywhere, so it
 * could not open on Android either (RMDECOMP-2026-12-02, legacy).
 */
object GtRouteDialogs {
    private val log = gtLogger("RouteHost")
    private val scope = MainScope()

    /** RouteModule.kt:108 showPicker, :126 draftTick, :107 showDiscardChoice, :484 showWipNotes -- Android delegates. */
    val pickerOpen = mutableStateOf(false)
    val draftTick = mutableIntStateOf(0)
    val discardAsk = mutableStateOf(false)
    val wipNotesOpen = mutableStateOf(false)

    /** RouteModule.kt:961 GtRouteLaunch.showPicker = { R.draftTick.intValue++; R.showPicker.value = true } */
    fun openPicker() { draftTick.intValue++; pickerOpen.value = true }

    /** RouteDraftStore.deleteDraft:908 -- a route of the open compare batch is never deleted on its own. */
    fun deleteDraft(name: String): Boolean {
        if (GtRouteLaunch.isInOpenBatch(name)) {
            log.w { "BATCHDELETE: refused to delete '$name' -- it belongs to the open compare batch" }
            return false
        }
        val ok = GtRoute.env.jsonDelete(name + ".json")
        log.d { "deleteDraft '$name' -> $ok" }
        return ok
    }

    /** RouteDraftStore.readNotes:772 -- the draft's "notes" block, or null (a hand-drawn route has none). */
    fun draftNotes(name: String): JsonObject? = try {
        val text = GtRoute.env.jsonRead(name + ".json")
        val o = if (text == null) null else GtOrgJson.parse(text) as? JsonObject
        o?.get("notes") as? JsonObject
    } catch (e: Exception) {
        log.w { "readNotes failed for $name: ${e.message}" }
        null
    }

    // ---- the toolbar's callbacks, RouteModule.kt:1145-1170 ---------------------------------------------------------
    fun newRoute() {
        GtRouteLaunch.routeLifecycleState.intValue = ROUTE_LS_NEW
        GtRouteLaunch.routeName.value = GtRouteLaunch.UNNAMED
    }

    fun addModeChanged(armed: Boolean) {
        GtRouteLaunch.addPointMode.value = armed
        GtRouteLaunch.js("window.__routeMode=$armed;setRouteMode($armed)")
    }

    fun undo() {
        RouteManager.undoVertex()
        GtRouteLaunch.autosave()
        scope.launch {
            val pts = GtRouteLaunch.buildLine()
            GtRouteLaunch.js("drawBuildLine('$pts')")
        }
    }

    /** ROUTERECOVER-2026-12-02: RouteModule.kt:131 routeState() -- a hand-built route is open (route mode on, no AI flow). */
    fun routeStateNow(): com.grouptrack.shared.mapstate.GtRouteState? =
        if (GtRouteLaunch.routeMode.value && GtAiFlow.step.intValue == GtAiFlow.STEP_NONE)
            com.grouptrack.shared.mapstate.GtRouteState(open = true, status = "draft", draftName = GtRouteLaunch.routeName.value)
        else null

    fun exit() {
        RouteManager.clearRoute()
        deleteDraft(GtRouteLaunch.routeName.value)
        draftTick.intValue++
        GtRouteLaunch.endBuild()
    }
}

/** The toolbar, with every callback from [GtRouteDialogs]; the host passes only its save dialog's two openers. */
@Composable
fun GtRouteToolbarHost(
    modifier: Modifier = Modifier,
    onSaveRequested: () -> Unit = { GtRouteSave.openSave() },        // ROUTESAVE-2026-12-02
    onSaveCompleted: () -> Unit = { GtRouteSave.saveCompleted() },
) {
    val chrome = LocalGtPanelChrome.current
    val L = GtRouteLaunch
    ConvoyRouteToolbar(
        isConvoyMap = false,
        help = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { chrome.openHelp("route") }) { Text("HELP", color = Gt.accent, fontWeight = FontWeight.Bold) }
                chrome.IssueButton("route", Gt.accent)
            }
        },
        vertexCount = RouteManager.routeVertexCount(),
        routeEntryNonce = L.routeEntryNonce.intValue,
        presetMethod = L.routeMethod.intValue,
        methodLocked = true,
        modifier = modifier,
        selectedMethod = L.routeMethod.intValue,
        onNewRoute = { GtRouteDialogs.newRoute() },
        addArmed = L.addPointMode.value,
        onAddModeChanged = { armed -> GtRouteDialogs.addModeChanged(armed) },
        onUndo = { GtRouteDialogs.undo() },
        onSaveCompleted = onSaveCompleted,
        routeLifecycleState = L.routeLifecycleState.intValue,
        onSaveRequested = onSaveRequested,
        onDiscardRequested = { GtRouteDialogs.discardAsk.value = true },
        onSelectInProgress = { GtRouteDialogs.openPicker() },
        onClose = { L.close() },
        onExit = { GtRouteDialogs.exit() },
    )
}

/**
 * The work-in-progress notes, the Discard dialog and the in-progress picker. [onAiRoute] is the host's own start of
 * the AI flow (Android R.startAi, the picker's "+ AI route design"); [backHandler] is the platform back key (Android's
 * BackHandler; the iPad has none).
 */
@Composable
fun GtRouteDialogsLayer(onAiRoute: () -> Unit, backHandler: @Composable (Boolean, () -> Unit) -> Unit) {
    val D = GtRouteDialogs
    val L = GtRouteLaunch
    val chrome = LocalGtPanelChrome.current
    val scope = rememberCoroutineScope()
    val name = L.routeName.value

    // ── HOME1-2026-10-23: the work-in-progress narrative -- only when the open draft HAS notes ──
    if (L.routeMode.value && GtAiFlow.step.intValue == GtAiFlow.STEP_NONE && !D.wipNotesOpen.value && name.isNotBlank() &&
        D.draftNotes(name) != null) {
        Box(Modifier.fillMaxSize()) {
            GtButton("ROUTE DETAILS", { D.wipNotesOpen.value = true },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 140.dp))
        }
    }
    if (D.wipNotesOpen.value) {
        backHandler(true) { D.wipNotesOpen.value = false }
        GtNotesPanel(
            title = name,
            subtitle = "Work in progress — not saved yet",
            sections = gtNotesFromNarrative(D.draftNotes(name)),
            onClose = { D.wipNotesOpen.value = false },
            help = { hid -> TextButton(onClick = { chrome.openHelp(hid) }) { Text("HELP", color = Gt.accent, fontWeight = FontWeight.Bold) } },
        )
    }

    // ── discard (the planner's): roll back to the last saved draft, or delete the in-progress route ──
    if (D.discardAsk.value) {
        AlertDialog(
            onDismissRequest = { D.discardAsk.value = false },
            title = { GtDialogHead("Discard in-progress route", "route.discard", { D.discardAsk.value = false }) },
            // NOROLLBACK-2026-12-02 (Fred 09:03): Roll back removed -- the draft is autosaved after every point, so there is no
            // earlier version to go back to; UNDO steps back point by point. CANCEL is the safe default, as on every delete.
            text = { Text("Delete this in-progress route entirely? Use UNDO on the route panel to step back point by point.") },
            dismissButton = { TextButton(onClick = { D.discardAsk.value = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    D.discardAsk.value = false
                    RouteManager.clearRoute()
                    if (L.isInOpenBatch(L.routeName.value))
                        L.toast("This route is part of an open compare set -- keep or discard it from the compare table.")
                    else D.deleteDraft(L.routeName.value)
                    D.draftTick.intValue++
                    L.endBuild()
                    L.routeName.value = ""
                }) { Text("Delete in-progress") }
            }
        )
    }

    // ── in-progress picker (the planner's): resume / delete / + a new route ──
    if (D.pickerOpen.value) {
        val drafts = remember(D.draftTick.intValue) {
            GtRouteDraft.listDrafts().filter { !L.isInOpenBatch(it.name) }.sortedBy { it.createdAt }   // GTROUTE1C-2026-10-23
        }
        AlertDialog(
            onDismissRequest = { D.pickerOpen.value = false },
            title = { GtDialogHead(if (L.recoveryDetected.value) "Route recovery — continue or start new" else "Continue editing or create a new route",
                "route.inprogress", { D.pickerOpen.value = false }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (L.recoveryDetected.value) Text("A route was left open from your last session.", fontSize = 13.sp, color = Gt.warn)
                    if (drafts.isEmpty()) Text("No routes in progress.")
                    drafts.forEach { di ->
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(modifier = Modifier.weight(1f), onClick = {
                                D.pickerOpen.value = false; L.resumeReq.value = di.name   // GTROUTE1F-2026-10-23: the one resume path
                            }) { Column { Text(di.name); Text("${di.pointCount} points", fontSize = 12.sp, color = Gt.dim) } }
                            TextButton(onClick = {
                                if (L.isInOpenBatch(di.name)) {
                                    L.toast("This route is part of an open compare set -- keep or discard it from the compare table.")
                                } else { D.deleteDraft(di.name); D.draftTick.intValue++ }
                            }) { Text("Delete", color = Gt.bad) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (GtRouteDraft.draftExists(L.UNNAMED)) {
                        L.toast("Rename or delete \"" + L.UNNAMED + "\" before starting a new route.")
                    } else { D.pickerOpen.value = false; L.startNew(ROUTE_METHOD_P2P) }   // GTROUTE1C-2026-10-23
                }) { Text("+ Build it myself") }
            },
            dismissButton = { TextButton(onClick = { D.pickerOpen.value = false; onAiRoute() }) { Text("+ AI route design") } }
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════════════════════════════════════════
// ROUTESAVE-2026-12-02 (route.manual, step 3 of 3): SAVE -- in progress (rename) and completed (the spatial insert).
//
// RouteModule.kt's (Android) save host, MOVED: the save-choice render (:1325-1341), saveCompleted (:969-1015), the
// missing-trailhead prompt (:1352-1379), and RouteDraftStore.renameDraft (:893) / isNameTaken. The database work is
// the host's, through seams that are each ONE existing primitive call: Android passes SpatialDbManager's (which
// delegate to the shared GtRead / GtWrite / GtTracks -- STEP7, STEP11, STEP15d), the iPad passes the same GtRead /
// GtWrite / GtTracks over its own connections. Each seam does its own dispatch (Android: Dispatchers.IO, as the
// original's withContext(IO); the iPad: on the caller, as its other route seams do).
//
// The iPad's save had three gaps this closes: SAVE COMPLETED said "not ported"; Save as in progress renamed the FILE only
// (env.jsonRename) -- the draft's own "name" and "updatedAt" stayed old and the name was never checked as taken; and its
// messages went to the "route" channel the iPad never shows.
// ═══════════════════════════════════════════════════════════════════════════════════════════════════════════════════
object GtRouteSave {
    private val log = gtLogger("RouteSave")
    private val scope = MainScope()

    // ---- the host's primitives (CODE RULE 1: each default is the FAILING answer, so an unwired host cannot save) ----
    /** SpatialDbManager.trailheadsNear / GtRead.trailheadsNear -> (name, lat, lon). */
    var trailheadsNear: suspend (Double, Double, Double) -> List<Triple<String, Double, Double>> = { _, _, _ -> emptyList() }
    /** SpatialDbManager.queryTrailsByViewport + queryTracksByViewport / GtSpatial.queryTrails + queryTracks (S, W, N, E). */
    var linesInView: suspend (DoubleArray) -> List<Map<String, String?>> = { emptyList() }
    /** SpatialDbManager.insertRoute / GtWrite.insertRoute -> the new route_id; null = no database. */
    var insertRoute: suspend (String, String, DoubleArray) -> String? = { _, _, _ -> null }
    /** SpatialDbManager.writeRouteNotes / GtWrite.writeRouteNotes, given org.json's own text of the notes block. */
    var writeRouteNotes: suspend (String, String) -> Unit = { _, _ -> }
    /** SpatialDbManager.setRouteAnchor / GtWrite.setRouteAnchor. */
    var setRouteAnchor: suspend (String, Double, Double, String) -> Boolean = { _, _, _, _ -> false }
    /** SpatialDbManager.insertWaypoint(name, lat, lon, "trailhead") / GtTracks.insertWaypoint -> true when written. */
    var insertTrailhead: suspend (String, Double, Double) -> Boolean = { _, _, _ -> false }
    /** SpatialDbManager.routeNameExists / GtRead.routeNameExists -- a COMPLETED route already has the name. */
    var routeNameExists: (String) -> Boolean = { true }

    // ---- RouteModule.kt:106 showSaveChoice, :123 saveOrigName, :124-125 thPrompt / thName -- Android delegates ----
    val saveAsk = mutableStateOf(false)
    val saveOrigName = mutableStateOf("")
    val thPrompt = mutableStateOf(false)
    val thName = mutableStateOf("")

    /** The toolbar's SAVE: RouteModule.kt:1161 { R.saveOrigName.value = R.routeName.value; R.showSaveChoice.value = true } */
    fun openSave() {
        saveOrigName.value = GtRouteLaunch.routeName.value
        saveAsk.value = true
    }

    /** RouteDraftStore.isNameTaken: a draft (any case) or a completed route already has the name. */
    fun isNameTaken(name: String): Boolean {
        val needle = name.trim().lowercase()
        if (needle.isEmpty()) return false
        if (GtRouteDraft.listDrafts().any { it.name.trim().lowercase() == needle }) return true
        return routeNameExists(name)
    }

    /**
     * RouteDraftStore.renameDraft over the json primitives (the same route_drafts tree): the draft's "name" and
     * "updatedAt" are set in place (org.json's put keeps the key where it was) and written as org.json writes it
     * (GtOrgJson.compact), to "<new>.json.tmp", renamed onto "<new>.json", then the old file goes.
     */
    fun renameDraft(oldName: String, newName: String): Boolean {
        if (oldName == newName) return true
        val text = GtRoute.env.jsonRead(oldName + ".json") ?: return false
        if (isNameTaken(newName)) return false
        return try {
            val root = GtOrgJson.parse(text) as JsonObject
            val m = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(root)
            m["name"] = kotlinx.serialization.json.JsonPrimitive(newName)
            m["updatedAt"] = kotlinx.serialization.json.JsonPrimitive(GtRoute.env.nowIso())
            val tmp = newName + ".json.tmp"
            if (!GtRoute.env.jsonWrite(tmp, GtOrgJson.compact(JsonObject(m)))) return false
            val ok = GtRoute.env.jsonRename(tmp, newName + ".json")
            if (ok) { GtRoute.env.jsonDelete(oldName + ".json"); true } else { GtRoute.env.jsonDelete(tmp); false }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * The planner's saveCompleted (RouteModule.kt:969), as is: a trailhead within 0.1 mi of the start (else the
     * prompt), then the route, its notes and its trailhead anchor; both drafts deleted; route mode off.
     */
    fun saveCompleted() {
        val b = GtRouteLaunch.vp
        val name = GtRouteLaunch.routeName.value
        // NAMEFIRST-2026-12-02 (Fred 09:24): never save the autosave as a completed route -- the name comes first.
        if (name.isBlank() || name == GtRouteLaunch.UNNAMED) { openSave(); return }
        scope.launch {
            val thFirst = RouteManager.routeVertices().firstOrNull()
            val thNear = thFirst?.let { f -> trailheadsNear(f.lat, f.lon, 0.1) } ?: emptyList()
            if (thFirst != null && thNear.isEmpty()) {
                log.i { "GTROUTE1 save stopped -- no trailhead near the start" }
                thName.value = name.ifBlank { "Route" } + " trailhead"
                thPrompt.value = true
                return@launch
            }
            val lines = linesInView(b)
            val byId = HashMap<String, String>()
            for (m in lines) { val id = m["trail_id"] ?: m["track_id"]; val g = m["geometry"]; if (id != null && g != null) byId[id] = g }
            val built = RouteManager.buildWktAndBbox { lineId -> byId[lineId]?.let { RouteManager.parseWktLine(it) } }
            var res = false
            if (built != null) {
                val (wkt, bbox) = built
                // Android named a blank route "Route <millis>"; commonMain has no millisecond clock, so the shared
                // primitive's timestamp stands in. Unreachable in practice: the toolbar is gone once the name is blank.
                val newRouteId = insertRoute(name.ifBlank { "Route " + GtRoute.env.nowIso() }, wkt, bbox)
                if (newRouteId == null) {
                    log.e { "GTROUTE1 save failed -- no database to write the route to" }
                } else {
                    GtRouteDialogs.draftNotes(name)?.let { nts -> writeRouteNotes(newRouteId, GtOrgJson.compact(nts)) }
                    RouteManager.routeVertices().firstOrNull()?.let { first ->
                        trailheadsNear(first.lat, first.lon, 0.1).firstOrNull()?.let { th ->
                            val ok = setRouteAnchor(newRouteId, th.second, th.third, th.first)
                            log.i { "GTROUTE1 anchor '${th.first}' -> $newRouteId ok=$ok" }
                        }
                    }
                    res = true
                }
            }
            if (res) {
                RouteManager.clearRoute()
                GtRouteDialogs.deleteDraft(name)
                GtRouteDialogs.deleteDraft(GtRouteLaunch.UNNAMED)
                GtRouteDialogs.draftTick.intValue++
                GtRouteLaunch.endBuild()
                GtRouteLaunch.js("try{var b=map.getBounds();Android.onViewportChanged(b.getNorth(),b.getSouth(),b.getEast(),b.getWest(),map.getZoom())}catch(e){}")
                GtRouteLaunch.toast("Route “$name” saved.")
            } else {
                GtRouteLaunch.toast("Need at least 2 points to save")
            }
        }
    }
}

/** The save-choice dialog and the missing-trailhead prompt -- RouteModule.kt:1325-1379, drawn by both hosts. */
@Composable
fun GtRouteSaveLayer() {
    val S = GtRouteSave
    val L = GtRouteLaunch
    val scope = rememberCoroutineScope()
    if (S.saveAsk.value) {
        com.geeksville.mesh.convoy.GtRouteSaveDialog(
            title = { GtDialogHead("Save route", "route.save", { S.saveAsk.value = false }) },
            name = L.routeName.value,
            origName = S.saveOrigName.value,
            pointCount = RouteManager.routeVertexCount(),
            resumed = L.routeLifecycleState.intValue == com.geeksville.mesh.convoy.ROUTE_LS_RESUMED,
            onName = { L.routeName.value = it },
            onToast = { m -> L.toast(m) },
            onDismiss = { S.saveAsk.value = false },
            // SAVEEXIT-2026-12-02: NO suspension here. The dialog dismisses itself before this runs, which cancels its
            // scope at the first suspension -- a withContext here stopped the first Save as in progress from leaving.
            rename = { o, n -> S.renameDraft(o, n); Unit },
            onSaveCompleted = { S.saveCompleted() },
            onSaveInProgress = { RouteManager.clearRoute(); GtRouteDialogs.draftTick.intValue++; L.endBuild() },
        )
    }
    // ── missing trailhead (the planner's ROUTETHB prompt) ──
    if (S.thPrompt.value) {
        AlertDialog(
            onDismissRequest = { S.thPrompt.value = false },
            title = { GtDialogHead("This route needs a trailhead", "route.trailhead", { S.thPrompt.value = false }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Every route is saved with its trailhead — where riders meet and unload. There is none within a tenth of a " +
                        "mile of the route's first point, so one will be created there.")
                    GtTextField(value = S.thName.value, onValueChange = { S.thName.value = it }, placeholder = "New trailhead's name")
                }
            },
            confirmButton = {
                TextButton(enabled = S.thName.value.isNotBlank(), onClick = {
                    val f = RouteManager.routeVertices().firstOrNull()
                    S.thPrompt.value = false
                    if (f != null) scope.launch {
                        val ok = S.insertTrailhead(S.thName.value.trim(), f.lat, f.lon)
                        L.js("triggerViewportUpdate()")
                        // THSAVE-2026-12-02 (Fred 09:21: "both trailhead and route should be saved"): the completed save runs on.
                        if (ok) S.saveCompleted() else L.toast("The trailhead could not be added.")
                    }
                }) { Text("CREATE TRAILHEAD") }
            },
            dismissButton = { TextButton(onClick = { S.thPrompt.value = false }) { Text("Cancel") } }
        )
    }
}
