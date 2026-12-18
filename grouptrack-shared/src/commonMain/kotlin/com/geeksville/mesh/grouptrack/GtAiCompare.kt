package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.GtRouteBatch
import com.geeksville.mesh.convoy.GtRouteDraft
import com.geeksville.mesh.convoy.RouteManager
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.route.GtRoute
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import com.geeksville.mesh.grouptrack.GtAiFlow as F

/**
 * AIHOST6-2026-12-02: THE AI COMPARE TABLE'S PROCESS, ONE COPY FOR BOTH PLATFORMS -- Android's RouteModule.openCompare /
 * closeCompare / the grid callbacks / runBatchSave and its two dialogs, moved unchanged in their rules. The table itself
 * (GtCompareTable) was already shared. Before this the iPad had its own copy and could not save the ticked rides under an
 * area name ("not on the iPad yet"); it now runs Android's save.
 * Substitutions only: RouteDraftStore -> GtRouteBatch / GtRouteDraft / GtRouteDialogs (the shared json primitives);
 * SpatialDbManager -> the seams below (each host's own existing calls); Toast -> GtRouteLaunch.toast.
 */
object GtAiCompare {
    private val log = gtLogger("BatchGrid")
    private val main = MainScope()

    // ---- the table's state (RouteModule.kt batch*) ----
    val open = mutableStateOf(false)
    val name = mutableStateOf("")
    val rows = mutableStateOf<List<GtRouteBatch.GtBatchRow>>(emptyList())
    val hidden = mutableStateOf<Set<String>>(emptySet())
    val save = mutableStateOf<Set<String>>(emptySet())
    val areaPrompt = mutableStateOf(false)
    /** AIPORT2 v3 (Fred 12:35): the name the rider types for each ticked ride -- ride name -> new route name. */
    val newNames = mutableStateOf<Map<String, String>>(emptyMap())
    val deleteAsk = mutableStateOf(false)
    val saving = mutableStateOf(false)
    private var prevView = DoubleArray(0)   // GTAI2B: the view before the table (S, W, N, E, zoom); empty = none

    // ---- THE HOST SEAMS: each host's own existing calls ----
    /** GTAI4B: the FILTER's HIDE EVERYTHING (+ off-grid areas), remembered; [restoreAll] puts them back exactly. */
    var hideAll: () -> Unit = {}
    var restoreAll: () -> Unit = {}
    /** SURFACES: trail name -> surface label (GtRouteBatch.surfacesFor over the host's two databases). */
    var surfaceOf: (List<String>) -> Map<String, String> = { emptyMap() }
    /** SpatialDbManager.queryGeomByIds -- line id -> WKT, for "trail" or "track". */
    var geomByIds: (List<String>, String) -> Map<String, String> = { _, _ -> emptyMap() }
    var nextRouteNumber: (String) -> Int = { 1 }
    var routeIdByHash: (String) -> String? = { null }
    var routeNameById: (String) -> String? = { null }
    var addAlias: (type: String, id: String, name: String, hash: String) -> Unit = { _, _, _, _ -> }
    /** The iPad's database pair is not guarded for concurrent use: true runs the save on the main thread. */
    var saveOnMain: Boolean = false

    /** The planner's BATCHFORK branch. Route mode stays OFF; the layers are hidden and REMEMBERED. Nothing is deleted here. */
    fun openCompare() {
        rows.value = runCatching { GtRouteBatch.drawBatch() }
            .onFailure { log.e { "batch draw failed: " + it.message } }.getOrElse { emptyList() }
        name.value = (GtRouteBatch.readBatch()?.let { GtOrgJson.optString(it, "batchName") }).orEmpty()
        hidden.value = emptySet()
        save.value = emptySet()
        log.i { "compare table OPENED with " + rows.value.size + " row(s)" }
        if (rows.value.isEmpty()) {
            // VISIBLE: an empty table with no explanation is worse than none. The set is left as it is.
            GtAiHost.notice.value = "The AI compare set could not be drawn -- its routes are missing. It is left as it is."
            return
        }
        GtRouteLaunch.js("setRouteMode(false)")
        hideAll()   // GTAI4B (Fred 15:43): the table closes EVERYTHING in the filter
        prevView = GtRouteLaunch.vp.copyOf()
        GtRouteLaunch.js("fitBatchRoutes()")   // GTAI2B: fit AFTER the draws
        // AICMPCTX / CMPBOX: the rider's pins and (full auto) the planning box, from the compare set's own record
        runCatching { GtRouteBatch.compareContextJs()?.let { GtRouteLaunch.js(it) } }
            .onFailure { log.e { "AICMPCTX-2026-11-11: " + it.message } }
        open.value = true
    }

    /** GTAI2: leave the table -- the routes come off the map and the layers and the view go back EXACTLY as they were. */
    fun closeCompare() {
        open.value = false
        rows.value = emptyList()
        save.value = emptySet()
        hidden.value = emptySet()
        GtRouteLaunch.js("clearBatchRoutes(); if (window.clearCompareContext) clearCompareContext();")
        restoreAll()
        val pv = prevView
        if (pv.size == 5 && !(pv[0] == 0.0 && pv[2] == 0.0))   // VIEWBACK-2026-11-03: the page's setView(lat, lon, z)
            GtRouteLaunch.js("setView(" + ((pv[0] + pv[2]) / 2) + ", " + ((pv[1] + pv[3]) / 2) + ", " + pv[4].toInt() + ")")
        prevView = DoubleArray(0)
    }

    fun toggleShown(n: String) {
        val nowHidden = n !in hidden.value
        hidden.value = if (nowHidden) hidden.value + n else hidden.value - n
        val safe = n.replace("\\", "\\\\").replace("'", "\\'")
        GtRouteLaunch.js("showBatchRoute('" + safe + "', " + (!nowHidden) + ", 5)")
    }

    fun saveTick(n: String, on: Boolean) { save.value = if (on) save.value + n else save.value - n }

    /** TICKING NONE IS A LEGITIMATE ANSWER -- but it deletes everything, so it asks first. */
    fun saveSelected() {
        if (save.value.isEmpty()) deleteAsk.value = true
        else { newNames.value = rows.value.filter { it.name in save.value }.associate { it.name to "" }; areaPrompt.value = true }
    }

    /** The planner's runBatchSave: kept routes become saved routes (BY ID, not by viewport), the rest are deleted.
     *  AIPORT2 v3 (Fred 12:35): each kept route is saved under the name the rider typed for it ([names]: ride -> name). */
    fun runBatchSave(names: Map<String, String>) {
        saving.value = true
        val keep = rows.value.filter { it.name in save.value }
        val drop = rows.value.filter { it.name !in save.value }
        val dupes = ArrayList<String>()   // ROUTEDUPE-2026-10-28 (D12): routes already saved under another name
        main.launch {
            val work: suspend () -> Int = {
                var ok = 0
                // BATCHDELETE-2026-10-07 (Fred): the batch header goes FIRST -- after this its routes are ordinary drafts.
                GtRoute.env.jsonDelete(GtRouteBatch.BATCH)
                for (r in keep) {
                    if (GtRouteDraft.loadIntoRouteManager(r.name) == null) { log.e { "load failed: " + r.name }; continue }
                    val verts = RouteManager.routeVertices()
                    val byId = HashMap<String, String>()
                    byId.putAll(geomByIds(verts.filter { it.snapped && it.lineType == "trail" }.mapNotNull { it.lineId }, "trail"))
                    byId.putAll(geomByIds(verts.filter { it.snapped && it.lineType == "track" }.mapNotNull { it.lineId }, "track"))
                    val built = RouteManager.buildWktAndBbox { lineId -> byId[lineId]?.let { RouteManager.parseWktLine(it) } }
                    if (built == null) { log.e { "build failed: " + r.name }; continue }
                    val (wkt, bbox) = built
                    // AIPORT2 v3 (Fred 12:35): the name the rider typed for this route (was area name + sequence number)
                    val nm = (names[r.name] ?: "").trim().ifEmpty { r.name }
                    // ROUTEDUPE-2026-10-28 (D12): the same path already saved -> the new name joins it as another name
                    val gh = com.grouptrack.shared.spatial.GtRead.computeGeomHash(wkt)
                    val existing = routeIdByHash(gh)
                    if (existing != null) {
                        val first = routeNameById(existing) ?: "a saved route"
                        addAlias("route", existing, nm, gh)
                        log.i { "ROUTEDUPE-2026-10-28: '" + nm + "' is the same route as '" + first + "' -- added as another name" }
                        dupes.add("\"" + nm + "\" is the same route as \"" + first + "\"")
                        GtRouteDialogs.deleteDraft(r.name)
                        continue
                    }
                    val id = GtRouteSave.insertRoute(nm, wkt, bbox)
                    if (id == null) { log.e { "insert failed: " + r.name }; continue }
                    // notes BEFORE the delete -- the narrative and the recipe both live in them
                    GtRouteDialogs.draftNotes(r.name)?.let { nts -> GtRouteSave.writeRouteNotes(id, GtOrgJson.compact(nts)) }
                    GtRouteDialogs.deleteDraft(r.name)
                    ok++
                }
                for (r in drop) GtRouteDialogs.deleteDraft(r.name)
                ok
            }
            val saved = if (saveOnMain) work() else withContext(Dispatchers.Default) { work() }
            // NOT copied: the planner's deleteDraft(UNNAMED) here -- the unnamed draft is a crash pick-up (Fred 14:34).
            RouteManager.clearRoute()
            GtRouteDialogs.draftTick.intValue++
            saving.value = false
            closeCompare()
            if (dupes.isNotEmpty()) {   // ROUTEDUPE: said plainly, with OK -- not a toast that reads like success
                GtAiHost.notice.value = (if (saved > 0) "Saved " + saved + " new route(s).\n\n" else "") +
                    "Already saved: " + dupes.joinToString("; ") + ". The new name was added to it as another name."
            } else GtRouteLaunch.toast(if (saved > 0) "Saved " + saved + " route(s)" else "Compare set cleared")
        }
    }

    /** SpatialDbManager.queryGeomByIds over a connection -- for a host with no such call of its own (the iPad). */
    fun geomByIdsOn(db: androidx.sqlite.SQLiteConnection, ids: List<String>, type: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (ids.isEmpty()) return out
        val (table, idCol) = if (type.lowercase() == "trail" || type.lowercase() == "trails") "trails" to "trail_id" else "tracks" to "track_id"
        val distinct = ids.toSet().toList()
        try {
            val st = db.prepare("SELECT " + idCol + ", geometry FROM " + table + " WHERE " + idCol + " IN (" + distinct.joinToString(",") { "?" } + ")")
            try {
                distinct.forEachIndexed { i, a -> st.bindText(i + 1, a) }
                while (st.step()) { if (!st.isNull(0) && !st.isNull(1)) out[st.getText(0)] = st.getText(1) }
            } finally { st.close() }
        } catch (e: Throwable) { log.w { "queryGeomByIds($type) failed: " + e.message } }
        return out
    }
}

/** AIHOST6-2026-12-02: the compare table and its two dialogs -- RouteModule.GtRouteHost's, drawn by both hosts. */
@Composable
fun GtAiCompareLayer(help: @Composable (String) -> Unit, modifier: Modifier = Modifier) {
    val C = GtAiCompare
    if (C.open.value && C.rows.value.isNotEmpty()) {
        GtCompareTable(
            batchName = C.name.value,
            help = { help("route.compare") },
            rows = C.rows.value,
            surfaceOf = C.surfaceOf,
            hidden = C.hidden.value,
            saveTicks = C.save.value,
            onToggleShown = { n -> C.toggleShown(n) },
            onSaveTick = { n, on -> C.saveTick(n, on) },
            onSaveSelected = { C.saveSelected() },
            onExit = { C.closeCompare() },
            modifier = modifier
        )
    }
    if (C.areaPrompt.value) {
        // AIPORT2 v3 (Fred 12:35): "a list is presented with route number identifier and an empty line to type new route's name --
        //  up to six routes on the screen depending on what is selected to be saved". SAVE waits until every line has a name.
        val picked = C.rows.value.filter { it.name in C.save.value }
        val typed = picked.map { (C.newNames.value[it.name] ?: "").trim() }
        val taken = typed.map { it.isNotEmpty() && GtRouteSave.routeNameExists(it) }
        val twice = typed.map { t -> t.isNotEmpty() && typed.count { it.equals(t, ignoreCase = true) } > 1 }
        val ready = picked.isNotEmpty() && typed.all { it.isNotEmpty() } && taken.none { it } && twice.none { it }
        AlertDialog(
            onDismissRequest = { C.areaPrompt.value = false },
            title = { GtDialogHead("Name the routes", "route.compare", { C.areaPrompt.value = false }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    picked.forEachIndexed { i, r ->
                        Text(r.name, fontSize = 13.sp, color = Gt.text, modifier = Modifier.padding(top = if (i == 0) 0.dp else 10.dp))
                        OutlinedTextField(value = C.newNames.value[r.name] ?: "",
                            onValueChange = { v -> C.newNames.value = C.newNames.value + (r.name to v) },
                            singleLine = true, label = { Text("New route name") })
                        if (taken[i]) Text("A saved route already has this name.", fontSize = 12.sp, color = Gt.bad)
                        else if (twice[i]) Text("Two routes cannot have the same name.", fontSize = 12.sp, color = Gt.bad)
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = ready && !C.saving.value, onClick = {
                    C.areaPrompt.value = false
                    C.runBatchSave(picked.associate { it.name to (C.newNames.value[it.name] ?: "").trim() })
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { C.areaPrompt.value = false }) { Text("Cancel") } }
        )
    }
    if (C.deleteAsk.value) {
        AlertDialog(
            onDismissRequest = { C.deleteAsk.value = false },
            title = { GtDialogHead("Delete all routes?", "route.compare", { C.deleteAsk.value = false }) },
            text = { Text("No routes selected. All " + C.rows.value.size + " will be deleted. If you proceed you must start over.") },
            confirmButton = { TextButton(onClick = { C.deleteAsk.value = false; C.runBatchSave(emptyMap()) }) { Text("Delete", color = Gt.bad) } },
            dismissButton = { TextButton(onClick = { C.deleteAsk.value = false }) { Text("Cancel") } }
        )
    }
}

/**
 * AIRECIPE-2026-12-02: BUILD FROM A RECIPE, ONE COPY -- Android's RouteModule.buildFromRecipeJson / applyRecipeFilter, moved
 * unchanged in their rules. A saved route's recipe (trailhead, distance, speed, finish, pins, FILTER) loads into the AI flow and
 * opens at the SUMMARY. The iPad's own version loaded only distance and speed and stopped at 2/6.
 */
object GtAiRecipe {
    private val log = gtLogger("RouteExplorer")

    /** Android's recipe test (rememberRecipeFile): a recipe has anchorLat AND milesHigh, bare or under "recipe".
     *  false = "That file is not a GroupTrack route recipe." -- the caller says so. */
    fun buildFromRecipeText(text: String, applyFilter: Boolean): Boolean {
        val r = recipeOf(text) ?: return false
        buildFromRecipe(r, applyFilter)
        return true
    }

    /** RECIPETEST-2026-12-18: THE recipe test, one copy -- a recipe has anchorLat AND milesHigh (bare or under "recipe"). A route's
     *  notes can hold a "recipe" block of the trailhead alone (GtWrite.setRouteAnchor -- the ride form records it on any route), which is
     *  NOT a recipe: BUILD FROM RECIPE shows only when this is true. CODE RULE 1: null text = no notes = false. */
    fun isRecipe(text: String?): Boolean = text != null && recipeOf(text) != null
    private fun recipeOf(text: String): JsonObject? {
        val o = (runCatching { GtOrgJson.parse(text) }.getOrNull()) as? JsonObject ?: return null
        val r = (o["recipe"] as? JsonObject) ?: o
        return if (r["anchorLat"] == null || r["milesHigh"] == null) null else r
    }

    /** RouteModule.buildFromRecipeJson. An open AI compare set comes first, as always. Nothing is deleted. */
    fun buildFromRecipe(r: JsonObject, applyFilter: Boolean) {
        if (GtRouteLaunch.routeMode.value) return
        F.filterPeek.value = false
        if (applyFilter) applyRecipeFilter(r)
        if (F.hasOpenBatch()) { F.openCompare(); return }
        GtAiHost.clearPins()
        val aLat = GtOrgJson.optDouble(r, "anchorLat", 0.0)
        val aLon = GtOrgJson.optDouble(r, "anchorLon", 0.0)
        F.pinTrailLat.value = aLat
        F.pinTrailLon.value = aLon
        F.pinTrailName.value = F.waypointNameAt(aLat, aLon) ?: ""
        F.miLow.intValue = GtOrgJson.optInt(r, "milesLow", F.miLow.intValue)
        F.miHigh.intValue = GtOrgJson.optInt(r, "milesHigh", F.miHigh.intValue)
        F.mphLow.intValue = GtOrgJson.optInt(r, "mphLow", F.mphLow.intValue)
        F.mphHigh.intValue = GtOrgJson.optInt(r, "mphHigh", F.mphHigh.intValue)
        val fin = r["finish"] as? JsonObject
        F.pinIsLoop.value = fin == null
        if (fin != null) { F.pinEndLat.value = GtOrgJson.optDouble(fin, "lat", 0.0); F.pinEndLon.value = GtOrgJson.optDouble(fin, "lon", 0.0) }
        val ps = r["pins"] as? JsonArray
        F.pinPoints.value = ps?.mapNotNull { e -> (e as? JsonObject)?.let { p ->
            GtOrgJson.optDouble(p, "lat", 0.0) to GtOrgJson.optDouble(p, "lon", 0.0) } } ?: emptyList()
        F.aiProgress.value = ""
        F.aiBusy.value = false
        GtRouteLaunch.routeMethod.intValue = com.geeksville.mesh.convoy.ROUTE_METHOD_SUGGEST
        GtRouteLaunch.addPointMode.value = false
        GtRouteLaunch.routeEntryNonce.intValue++
        GtRouteLaunch.routeMode.value = true
        GtRouteLaunch.js("window.__routeMode=true;setRouteMode(true)")
        GtRouteLaunch.layersOnForAi()   // Trails and Waypoints ON for the AI build (GTAI4B)
        if (applyFilter) applyRecipeFilter(r)   // ROUTEFILTER-2026-11-03: a recipe's own FILTER wins
        // CLOSEPLANNER-2026-08-29: a recipe's pins were never validated on THIS device -- qualify them first
        if (F.pinPoints.value.isNotEmpty()) GtAiHost.runAssess()
        F.step.intValue = F.STEP_SUMMARY
    }

    /** RouteModule.applyRecipeFilter: a recipe's FILTER panel values set on this device (a recipe with none leaves FILTER as it is). */
    fun applyRecipeFilter(r: JsonObject) {
        val fp = r["filterPanel"] as? JsonObject ?: return
        val f = com.grouptrack.shared.filter.TrailFilterState
        f.setLand(GtOrgJson.optString(fp, "land", "PUBLIC"))
        f.setRestricted(GtOrgJson.optBoolean(fp, "restricted", true))
        f.setUse(GtOrgJson.optString(fp, "use", "ALL"))
        f.setGroup(f.off.toList(), true)
        val off = fp["off"] as? JsonArray
        if (off != null) f.setGroup((0 until off.size).map { GtOrgJson.optString(off, it) }, false)
        log.i { "AIFAIL: recipe FILTER applied -- " + f.whereOrEmpty() }
    }
}
