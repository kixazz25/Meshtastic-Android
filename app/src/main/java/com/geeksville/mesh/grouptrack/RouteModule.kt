package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.clickable   // GTAI5E-2026-10-23
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding   // GTAI2-2026-10-23
import androidx.compose.foundation.layout.fillMaxSize   // GTAI3-2026-10-23
import androidx.compose.foundation.layout.fillMaxHeight   // GTAI5-2026-10-23
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width   // PLANTABLE-2026-11-03
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.ConvoyRouteToolbar
import com.geeksville.mesh.convoy.GtTrailTable   // TRAILTABLEFIX-2026-11-24
import com.geeksville.mesh.convoy.shared   // TRAILTABLEFIX-2026-11-24: SelTable.shared()
import com.geeksville.mesh.convoy.MapStateStore
import com.geeksville.mesh.convoy.ROUTE_LS_NEW
import com.geeksville.mesh.convoy.ROUTE_LS_RESUMED
import com.geeksville.mesh.convoy.ROUTE_METHOD_DRAW
import com.geeksville.mesh.convoy.ROUTE_METHOD_P2P
import com.geeksville.mesh.convoy.ROUTE_METHOD_SUGGEST
import com.geeksville.mesh.convoy.RouteDraftStore
import com.geeksville.mesh.convoy.RouteManager
import com.geeksville.mesh.convoy.SpatialDbManager
import kotlinx.coroutines.launch
import com.grouptrack.shared.log.gtLogger

/*
 * GTROUTE1-2026-10-23 (2.7c, Fred 13:09-13:35): ROUTE+ STAGE 1 -- "Build it myself" on ONE MAP.
 *
 * Route+ lived ONLY inside the planner screen (ConvoyMapViewerScreen: ~40 locals + every dialog). This is the planner's
 * manual Route+, COPIED (the planner keeps its own until it is retired -- 09-06 method), as ONE module a map calls with
 * its page ([GtRoute.js]) and its view ([GtRoute.vp]). Every engine call is the planner's: RouteManager (points, trail
 * snap, segments), RouteDraftStore (SHARED drafts -- Fred 13:16: no map name), SpatialDbManager (save, notes, anchor,
 * trailheads). The open/draft STATE is per map (MapStateStore.RouteState, written by the host map under its own key).
 *
 * ENTRY ORDER (Fred 13:18, 13:35) -- the checks come BEFORE the manual / AI choice; leftover AI routes are NEVER deleted
 * here (only from the compare table):
 *   1. an open AI compare set           -> says so (the compare table itself comes with stage 2: AI route design)
 *   2. an unnamed draft                 -> the unnamed-draft resolver (Keep with a name / Discard)
 *   3. any in-progress draft or a route left open by a crash -> the in-progress picker (resume / delete / new)
 *   4. nothing pending                  -> the Route panel's choices; Build it myself launches LOCKED (one mode, the other
 *                                          not shown -- ConvoyRouteToolbar methodLocked).
 */
object GtRoute {
    /** The host map's page; set by the host (ConvoyScreen) -- runs one JS call. */
    var js: (String) -> Unit                      // ROUTELAUNCH-2026-11-23: the host's, in shared code
        get() = GtRouteLaunch.js
        set(v) { GtRouteLaunch.js = v }
    /** The host map's last view: S, W, N, E, zoom -- set by the host's onViewportChanged. */
    var vp: DoubleArray                           // ROUTELAUNCH-2026-11-23
        get() = GtRouteLaunch.vp
        set(v) { GtRouteLaunch.vp = v }
    /** The host map's state save (writes RouteState under the map's own key). */
    var persist: () -> Unit                       // ROUTELAUNCH-2026-11-23
        get() = GtRouteLaunch.persist
        set(v) { GtRouteLaunch.persist = v }
    // GTAI2-2026-10-23: set by the map that hosts Route+. wv -- the map's WebView: null until the page exists (CODE RULE 1: the
    // planner's drawBatch takes WebView?, and before the page loads there is nothing to draw on). layersNow -- the map's four layer
    // switches (Trails, Tracks, Waypoints, Routes), so the compare table can put them back exactly as they were.
    var wv: () -> android.webkit.WebView? = { null }
    var layersNow: () -> List<Int> = { emptyList() }
    // AITRAILSOFF-2026-12-02 (Fred 10:58): the host's Trails switch (the FILTER's gtSetDisplay). Default does nothing -- the one
    //  host (GroupTrackScreen, beside layersOnForAi) sets it; unset, the map view simply leaves the trails as they are.
    var trailsShow: (Boolean) -> Unit   // AIHOST-2026-12-02: the shared seam
        get() = GtAiHost.trailsShow
        set(v) { GtAiHost.trailsShow = v }
    // GTAI2-2026-10-23: the compare table -- the planner's batch grid state, in one place.
    val batchOpen = mutableStateOf(false)
    val batchName = mutableStateOf("")
    val batchRows = mutableStateOf<List<com.geeksville.mesh.convoy.BatchRow>>(emptyList())
    val batchHidden = mutableStateOf<Set<String>>(emptySet())
    val batchSave = mutableStateOf<Set<String>>(emptySet())
    val batchPrevLayers = mutableStateOf<List<Int>>(emptyList())   // empty = nothing hidden ("" / empty = none, CODE RULE 1)
    val batchAreaPrompt = mutableStateOf(false)
    val batchAreaName = mutableStateOf("")
    val batchDeleteConfirm = mutableStateOf(false)
    val batchSaving = mutableStateOf(false)
    val batchPrevView = mutableStateOf(DoubleArray(0))   // GTAI2B-2026-10-23: the view before the table (S, W, N, E, zoom); empty = none
    private val LAYERS = listOf("Trails", "Tracks", "Waypoints", "Routes")

    // ROUTELAUNCH-2026-11-23: one copy, in shared GtRouteLaunch. Same names, same types, so every
    // read and write in this file and in GroupTrackScreen is unchanged.
    val routeMode get() = GtRouteLaunch.routeMode
    val addPointMode get() = GtRouteLaunch.addPointMode
    val routeMethod get() = GtRouteLaunch.routeMethod
    val routeName get() = GtRouteLaunch.routeName
    val routeLifecycleState get() = GtRouteLaunch.routeLifecycleState
    val routeEntryNonce get() = GtRouteLaunch.routeEntryNonce
    val showSaveChoice get() = GtRouteSave.saveAsk   // ROUTESAVE-2026-12-02: shared state
    val showDiscardChoice get() = GtRouteDialogs.discardAsk   // ROUTEHOST-2026-12-02: shared state
    val showPicker get() = GtRouteDialogs.pickerOpen          // ROUTEHOST-2026-12-02: shared state
    val showResolver = mutableStateOf(false)
    /** IOSMANUAL-2026-11-24: SHARED state now. Delegated as routeMode is, so every R.resumeReq call
     *  site is unchanged. GTROUTE1F-2026-10-23: a draft to resume ("" = none). */
    val resumeReq get() = GtRouteLaunch.resumeReq
    /** IOSMANUAL-2026-11-24: SHARED state now. Delegated; the picker's wording still reads it. */
    val recoveryDetected get() = GtRouteLaunch.recoveryDetected
    val notice get() = GtAiHost.notice   // AIHOST-2026-12-02: shared ("" = none, CODE RULE 1)
    val noticeFilter get() = GtAiHost.noticeFilter   // AIHOST-2026-12-02 / AIFAIL-2026-11-03: the notice is a failed AI build -- OPEN FILTER beside OK
    val noticeAllLand get() = GtAiHost.noticeAllLand  // AIHOST-2026-12-02 / AIFAIL-2026-11-03 v4: the failed build had a land type hidden -- SHOW ALL LAND AND SEARCH AGAIN
    val selection get() = GtAiHost.selection   // AIHOST-2026-12-02 / AIFAIL-2026-11-03 v5: the plan's trails selected / left out ("" = not counted yet)
    val checks get() = GtAiFlow.checks   // AIBUILD-2026-11-24 (moved to GtAiFlow)   // AIFAILCHECK-2026-11-03: the plan's CHECKS BEFORE THE SEARCH ("" = not run)
    val trailheadOk get() = GtAiHost.trailheadOk   // AIHOST-2026-12-02 / AIFAILCHECK-2026-11-03: a shown trail within 1/2 mile -- false = the search may not start
    val selTable = mutableStateOf(com.geeksville.mesh.convoy.RouteExplorer.SelTable())   // PLANTABLE-2026-11-03: the plan's trail table
    val filterPeek get() = GtAiFlow.filterPeek   // AIBUILD-2026-11-24 (moved to GtAiFlow)   // AIFAIL-2026-11-03 v3: FILTER open over the AI plan -- the plan waits behind BACK TO THE PLAN
    val saveOrigName get() = GtRouteSave.saveOrigName   // ROUTESAVE-2026-12-02: shared state
    val thPrompt get() = GtRouteSave.thPrompt
    val thName get() = GtRouteSave.thName
    val draftTick get() = GtRouteDialogs.draftTick   // ROUTEHOST-2026-12-02: shared state
    /** true = the in-progress picker's "+ new route" asked for the Route panel's choices (GroupTrack opens it). */
    val wantChooser = mutableStateOf(false)

    /** RouteState for the host map's save: open while Route+ runs (crash recovery reads it). */
    fun routeState(): MapStateStore.RouteState? =   // ROUTERECOVER-2026-12-02: the rule is shared (GtRouteDialogs.routeStateNow)
        GtRouteDialogs.routeStateNow()?.let { MapStateStore.RouteState(open = it.open, status = it.status, draftName = it.draftName) }

    /**
     * The Route button, BEFORE its choices (Fred 13:18). true = something pending was shown -- do not open the choices.
     */
    // TWOCHECKS-2026-11-24: precheck() is GONE. It held BOTH rechecks on one button, so an open AI
    // batch hid the manual menu and a manual draft hid the AI one. The manual start now calls
    // GtRoute.manualChecks(); the AI flow keeps startAi()'s own check (:251).

    /** GTAI2-2026-10-23: the planner's BATCHFORK branch, copied. Route mode stays OFF (a tap on a drawn route must not become a
     *  vertex); the layers are hidden and REMEMBERED -- the table is a detour, anything changed to show it is undone. Nothing is
     *  deleted here: leftover AI routes are only ever removed from the compare table (Fred 13:35). */
    fun openCompare() {
        runCatching {
            batchRows.value = RouteDraftStore.drawBatch(wv())
            batchName.value = RouteDraftStore.readBatch()?.optString("batchName") ?: ""
        }.onFailure { gtLogger("BatchGrid").e(it) { "batch draw failed: " + it.message } }
        batchHidden.value = emptySet()
        batchSave.value = emptySet()
        RouteDraftStore.traceCompare("Route+", "ONE MAP compare table OPENED with " + batchRows.value.size + " row(s)")
        if (batchRows.value.isEmpty()) {
            // VISIBLE: an empty table with no explanation is worse than none. The set is left as it is.
            notice.value = "The AI compare set could not be drawn -- its routes are missing. It is left as it is."
            return
        }
        js("setRouteMode(false)")
        hideAll()   // GTAI4B-2026-10-23 (Fred 15:43): the compare table closes EVERYTHING in the filter (its own Hide everything) + off-grid areas
        // GTAI2B-2026-10-23 (Fred 15:10): show the routes -- fit AFTER the draws (drawBatch POSTS them, so this is posted too).
        batchPrevView.value = vp.copyOf()
        wv()?.let { v -> v.post { runCatching { v.evaluateJavascript("fitBatchRoutes()", null) } } }
        // AICMPCTX-2026-11-11 (Fred 10:07-10:08): the rider's pins and (a loop) the planning perimeter stay on the map with the rides --
        //  from the compare set's own record, so they match the rides shown
        runCatching {
            val bt = RouteDraftStore.readBatch()
            val b = bt?.optJSONObject("recipe") ?: bt   // AICMPCTXFIX-2026-11-11: the pins, trailhead and ceiling live under "recipe"
            if (b != null) {
                val pa = b.optJSONArray("pins")
                val pj = StringBuilder("[")
                if (pa != null) for (i in 0 until pa.length()) { val o = pa.optJSONObject(i) ?: continue
                    if (pj.length > 1) pj.append(","); pj.append("[%.6f,%.6f]".format(java.util.Locale.US, o.optDouble("lat"), o.optDouble("lon"))) }
                pj.append("]")
                val la = b.optDouble("anchorLat", 0.0); val lo = b.optDouble("anchorLon", 0.0); val hi = b.optDouble("milesHigh", 0.0)
                val loopRide = b.isNull("finish") && !(la == 0.0 && lo == 0.0) && hi > 0.0
                val box = if (!loopRide) "null,null,null,null" else {
                    val dLat = hi / 3.0 / 69.0; val dLon = hi / 3.0 / (69.0 * maxOf(0.2, Math.cos(Math.toRadians(la))))
                    "%.6f,%.6f,%.6f,%.6f".format(java.util.Locale.US, la + dLat, la - dLat, lo + dLon, lo - dLon)
                }
                js("if (window.showCompareContext) showCompareContext('" + pj + "'," + box + ")")
            }
        }.onFailure { gtLogger("BatchGrid").e { "AICMPCTX-2026-11-11: " + it.message } }
        batchOpen.value = true
    }

    /** GTAI2-2026-10-23: leave the table -- the routes come off the map and the layers go back EXACTLY as they were. */
    fun closeCompare() {
        batchOpen.value = false
        batchRows.value = emptyList()
        batchSave.value = emptySet()
        batchHidden.value = emptySet()
        js("clearBatchRoutes(); if (window.clearCompareContext) clearCompareContext();")   // AICMPCTX-2026-11-11
        val prev = batchPrevLayers.value
        restoreAll()   // GTAI4B-2026-10-23: the filter and the off-grid areas back exactly as they were
        batchPrevLayers.value = emptyList()
        // GTAI2B-2026-10-23: the view goes back where it was (zeros = the page never reported a view -- leave it).
        val pv = batchPrevView.value
        if (pv.size == 5 && !(pv[0] == 0.0 && pv[2] == 0.0)) {
            // VIEWBACK-2026-11-03: the page's setView(lat, lon, z) -- map.setView([..]) is Leaflet and threw on the vector map (17:45, 17:46),
            // so leaving the AI compare table never put the view back
            js("setView(" + ((pv[0] + pv[2]) / 2) + ", " + ((pv[1] + pv[3]) / 2) + ", " + pv[4].toInt() + ")")
        }
        batchPrevView.value = DoubleArray(0)
    }

    // ── GTAI3-2026-10-23: AI ROUTE DESIGN -- the planner's guided flow (ConvoyMapViewerScreen pinStep / pin* / gpRunAssess /
    //    onProximityTap / FIND MY RIDES), COPIED into one place. AI either opens the compare table or starts a new build (Fred 14:43).
    val aiStep get() = GtAiFlow.step   // AIFLOW-2026-11-23: one copy, in shared code
    val aiBusy get() = GtAiFlow.aiBusy   // AISTATE-2026-11-24
    val aiProgress get() = GtAiFlow.aiProgress   // AISTATE-2026-11-24
    val aiSkipOverview get() = GtAiFlow.skipOverview   // AIFLOW-2026-11-23
    val pinNotice get() = GtAiFlow.pinNotice   // AISTATE-2026-11-24
    // AIPERIMCOUNT-2026-11-11 v6 (Fred 09:19): a poor area for AI route planning -> a pop-up the rider must answer (drop pins, or design it anyway)
    val askWarn get() = GtAiHost.askWarn   // AIHOST-2026-12-02: shared
    val pinTrailName get() = GtAiFlow.pinTrailName   // AISTATE-2026-11-24
    val pinTrailLat get() = GtAiFlow.pinTrailLat   // AISTATE-2026-11-24
    val pinTrailLon get() = GtAiFlow.pinTrailLon   // AISTATE-2026-11-24
    val pinRideName get() = GtAiFlow.pinRideName   // AISTATE-2026-11-24
    // AIFLOW-2026-11-23: the rider's distance and speed answers, one copy, in shared code. Same
    // defaults, same types -- every call site here reads and writes them exactly as before.
    val pinMiLow get() = GtAiFlow.miLow
    val pinMiHigh get() = GtAiFlow.miHigh
    val pinMphLow get() = GtAiFlow.mphLow
    val pinMphHigh get() = GtAiFlow.mphHigh
    // null = not answered yet -- the planner's three states (loop / point-to-point / unasked), which the steps read (CODE RULE 1).
    val pinIsLoop get() = GtAiFlow.pinIsLoop   // AISTATE-2026-11-24
    val pinEndLat get() = GtAiFlow.pinEndLat   // AISTATE-2026-11-24
    val pinEndLon get() = GtAiFlow.pinEndLon   // AISTATE-2026-11-24
    val pinPoints get() = GtAiFlow.pinPoints   // AISTATE-2026-11-24
    // null = not assessed yet -- the mileage HUD shows "working" until the first answer (the planner's, CODE RULE 1).
    val pinFeas = mutableStateOf<com.geeksville.mesh.convoy.RouteExplorer.PinFeasibility?>(null)
    private var pinFeasSeq = 0
    private var pinAssessSeq = 0
    // AIPINWAIT-2026-11-11 (Fred 01:29): ONE pin check at a time -- each builds the whole search-area network (the 00:25 out-of-memory)
    @Volatile private var pinChecking = false
    // AIGREEN-2026-12-02 (Fred 10:40-10:41): the full-auto MAP VIEW -- the bar over the map after FIND MY RIDES
    val aiMapView get() = GtAiHost.aiMapView   // AIHOST-2026-12-02: shared
    val aiFoundNote get() = GtAiHost.aiFoundNote   // AIHOST-2026-12-02 / non-empty = rides found, waiting for CONTINUE TO COMPARE
    private var searchAfterConnected = false   // FIND MY RIDES pressed while the green trails were still being worked out
    private var aiTrailsHidden = false         // AITRAILSOFF-2026-12-02: the map view turned Trails off -- it turns them back on
    private var pinCheckAgain = false
    var aiMapReady = false
    // set by the host map: turn Trails, Tracks and Waypoints on for the trailhead step (the planner's AISTEPS layer defaults).
    var layersOnForAi: () -> Unit                 // ROUTELAUNCH-2026-11-23
        get() = GtRouteLaunch.layersOnForAi
        set(v) { GtRouteLaunch.layersOnForAi = v }
    // GTAI4B-2026-10-23 (Fred 15:43): set by the host map -- the compare table closes EVERYTHING in the filter and puts it back.
    var hideAll: () -> Unit = {}
    var restoreAll: () -> Unit = {}
    var compareHid = false                 // the table (not the rider) hid everything -- only then does exit restore it
    var compareOffGrid = BooleanArray(0)   // off-grid areas (Available, Downloading) before the table; empty = none

    fun aiActive(): Boolean = aiStep.intValue != PIN_STEP_NONE

    /** AIAREA-2026-12-02 (Fred 10:03, 10:06): the planning area and the trails reachable from the trailhead are drawn ONLY in
     *  FULL AUTO, and only after YES to the loop question -- the box is the right shape for a loop; a point-to-point end could
     *  sit outside it. Full auto = SUMMARY and the search with no pins. With pins: neither (a pin drop validates reach and
     *  distance itself). */
    fun aiAreaShown(): Boolean = GtAiHost.aiAreaShown()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** GTAI3: Route panel › AI route design, or the selector's "+ AI route design". NOTHING IS DELETED (Fred 13:35, 14:34) --
     *  the planner cleared leftover AI routes and the unnamed draft here; the AI search does not use them. */
    fun startAi() = GtAiHost.startAi()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** AILAUNCH-2026-11-23: what the ADD ROUTE row calls now. It raises the launch panel and stops --
     *  the eval below ([startAi], unchanged) runs from the step effect and replaces the panel. */
    fun aiLaunch() = GtAiHost.aiLaunch()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    private fun clearPins() = GtAiHost.clearPins()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** the planner's pinReset (Start over): back to the trailhead step. */
    fun pinReset() = GtAiHost.pinReset()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** the planner's aiCancelBuild: leave the AI flow completely. Nothing on disk is touched. */
    fun aiCancel() = GtAiHost.aiCancel()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** the planner's gpRunAssess, copied: is every pin reachable, and what does the ride come to? */
    @Suppress("UNUSED_PARAMETER") fun runAssess(ctx: android.content.Context) = GtAiHost.runAssess()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    // AICONNECTED-2026-11-11 (Fred 12:41): draw the trails connected to the trailhead while pins are dropped -- run like a pin check
    //  (AIPINWAIT), so a tap waits and two network builds never run at once
    @Suppress("UNUSED_PARAMETER") fun showConnected(ctx: android.content.Context) = GtAiHost.showConnected()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** the planner's onProximityTap, copied: a tap while the flow asks for a place (the page sends it only while __pinSelect). */
    /** AIHOST-2026-12-02: the page's onProximityTap -> THE SHARED PIN TAP (GtAiFlow.onPinTap -- RouteModule.kt's own, moved
     *  verbatim on 11-24 for the iPad; Android now runs it too, through the seams GtRouteHost installs). */
    @Suppress("UNUSED_PARAMETER") fun onPinTap(ctx: android.content.Context, lat: Double, lon: Double) {
        aiScope.launch { GtAiFlow.onPinTap(lat, lon) }
    }
    private val aiScope = kotlinx.coroutines.MainScope()

    // HOME1-2026-10-23 (Fred 21:21 -- the planner-only functions get their home before the planner goes):
    //   a saved route's narrative ("" = none open), the work-in-progress narrative, and the host map's detail card opener.
    val savedNotesRouteId = mutableStateOf("")
    val showWipNotes get() = GtRouteDialogs.wipNotesOpen   // ROUTEHOST-2026-12-02: shared state
    var openDetail: (String, String) -> Unit = { _, _ -> }
    var addRide: (String) -> Unit = { _ -> }   // ROUTERIDE-2026-11-05: the host's CREATE A RIDE for a route id

    /** HOME1-2026-10-23: the planner's onBuildFromRecipe, copied -- a saved route's recipe (trailhead, distance, speed, finish,
     *  pins) loads into the AI flow and opens at the SUMMARY, so the rider reads back what is about to be built. An open AI
     *  compare set comes first, as always. Nothing is deleted. */
    fun buildFromRecipe(ctx: android.content.Context, rid: String) {
        val r = SpatialDbManager.routeRecipe(rid) ?: return
        // RECIPEFILTER-2026-11-03 (Fred 19:09): the route's own FILTER comes with it -- same ground, same trails, same routes
        //  (a route saved before the 11-03 AM build recorded none: today's filter, as before)
        buildFromRecipeJson(ctx, r, true)
    }

    /**
     * AIFAIL-2026-11-03: the same from a recipe JSON -- a saved route's (its own FILTER stays: [applyFilter] false), or a recipe file
     * someone sent with an ISSUE report (Route > Build from a recipe file: [applyFilter] true -- the recipe's FILTER values are set
     * first, so the search runs on the same trails).
     */
    fun buildFromRecipeJson(ctx: android.content.Context, r: org.json.JSONObject, applyFilter: Boolean) {
        if (routeMode.value) return
        filterPeek.value = false   // AIFAIL-2026-11-03 v3
        if (applyFilter) applyRecipeFilter(r)
        if (RouteDraftStore.hasOpenBatch()) { openCompare(); return }
        clearPins()
        val aLat = r.optDouble("anchorLat", 0.0)
        val aLon = r.optDouble("anchorLon", 0.0)
        pinTrailLat.value = aLat
        pinTrailLon.value = aLon
        pinTrailName.value = SpatialDbManager.waypointNameAt(aLat, aLon) ?: ""
        pinMiLow.intValue = r.optInt("milesLow", pinMiLow.intValue)
        pinMiHigh.intValue = r.optInt("milesHigh", pinMiHigh.intValue)
        pinMphLow.intValue = r.optInt("mphLow", pinMphLow.intValue)
        pinMphHigh.intValue = r.optInt("mphHigh", pinMphHigh.intValue)
        val fin = r.optJSONObject("finish")
        pinIsLoop.value = fin == null
        if (fin != null) { pinEndLat.value = fin.optDouble("lat", 0.0); pinEndLon.value = fin.optDouble("lon", 0.0) }
        val ps = r.optJSONArray("pins")
        pinPoints.value = if (ps == null) emptyList() else
            (0 until ps.length()).mapNotNull { i -> ps.optJSONObject(i)?.let { p -> Pair(p.optDouble("lat", 0.0), p.optDouble("lon", 0.0)) } }
        aiProgress.value = ""
        aiBusy.value = false
        routeMethod.intValue = ROUTE_METHOD_SUGGEST
        addPointMode.value = false
        routeEntryNonce.intValue++
        routeMode.value = true
        js("window.__routeMode=true;setRouteMode(true)")
        layersOnForAi()   // Trails and Waypoints ON for the AI build (GTAI4B)
        if (applyFilter) applyRecipeFilter(r)   // ROUTEFILTER-2026-11-03: a recipe file's own FILTER wins -- the reported search, exactly
        aiMapReady = true
        // CLOSEPLANNER-2026-08-29: a recipe's pins were never validated on THIS device -- qualify them first
        if (pinPoints.value.isNotEmpty()) runAssess(ctx)
        aiStep.intValue = PIN_STEP_SUMMARY
    }

    /** AIFAIL-2026-11-03: the recipe of the search about to run -- every value the rider chose (the batch recipe's keys, so
     *  Build from recipe reads it), the start's name, and the FILTER panel's values beside the predicate. [finish] null = a loop
     *  (writeBatch's own convention). */
    fun currentRecipe(aLat: Double, aLon: Double, aName: String, mLo: Int, mHi: Int, sLo: Int, sHi: Int,
                      pins: List<Pair<Double, Double>>, finish: Pair<Double, Double>?): org.json.JSONObject {
        val f = com.geeksville.mesh.convoy.TrailFilterState
        return org.json.JSONObject()
            .put("anchorLat", aLat).put("anchorLon", aLon).put("anchorName", aName)
            .put("milesLow", mLo.toDouble()).put("milesHigh", mHi.toDouble())
            .put("mphLow", sLo.toDouble()).put("mphHigh", sHi.toDouble())
            .put("pins", org.json.JSONArray().also { a -> pins.forEach { p -> a.put(org.json.JSONObject().put("lat", p.first).put("lon", p.second)) } })
            .put("finish", if (finish == null) org.json.JSONObject.NULL else org.json.JSONObject().put("lat", finish.first).put("lon", finish.second))
            .put("trailFilter", f.whereOrEmpty())
            .put("filterPanel", org.json.JSONObject().put("land", f.land).put("restricted", f.restricted).put("use", f.use)
                .put("off", org.json.JSONArray(f.off.toList().sorted())))
    }

    /** AIFAIL-2026-11-03: a recipe's FILTER panel values set on this tablet (a recipe with none leaves FILTER as it is). */
    fun applyRecipeFilter(r: org.json.JSONObject) {
        val fp = r.optJSONObject("filterPanel") ?: return
        val f = com.geeksville.mesh.convoy.TrailFilterState
        f.setLand(fp.optString("land", "PUBLIC"))
        f.setRestricted(fp.optBoolean("restricted", true))
        f.setUse(fp.optString("use", "ALL"))
        f.setGroup(f.off.toList(), true)
        val off = fp.optJSONArray("off")
        if (off != null) f.setGroup((0 until off.length()).map { off.optString(it) }, false)
        gtLogger("RouteExplorer").i { "AIFAIL: recipe FILTER applied -- ${f.whereOrEmpty()}" }
    }

    /** AIFAIL-2026-11-03 (Fred 06:48): every value of a recipe as text -- start (name + GPS), miles, mph, finish, places, trail selection. */
    fun recipeText(r: org.json.JSONObject): String {
        val la = r.optDouble("anchorLat", 0.0); val lo = r.optDouble("anchorLon", 0.0)
        fun ll(a: Double, b: Double) = "%.5f, %.5f".format(a, b)
        val nm = r.optString("anchorName", "").takeIf { it.isNotEmpty() && it != "null" } ?: (SpatialDbManager.waypointNameAt(la, lo) ?: "unnamed point")
        val fin = r.optJSONObject("finish")
        val ps = r.optJSONArray("pins")
        val pinTxt = if (ps == null || ps.length() == 0) "none" else
            (0 until ps.length()).joinToString("; ") { i -> ps.optJSONObject(i)?.let { ll(it.optDouble("lat", 0.0), it.optDouble("lon", 0.0)) } ?: "?" }
        val fp = r.optJSONObject("filterPanel")
        val sel = if (fp == null) "filter " + r.optString("trailFilter", "not recorded") else selectionText(fp)
        return "Start: $nm (${ll(la, lo)})\n" +
            "Distance: ${r.optInt("milesLow")}-${r.optInt("milesHigh")} miles\n" +
            "Speed: ${r.optInt("mphLow")}-${r.optInt("mphHigh")} mph\n" +
            "Finish: " + (if (fin == null) "back at the start (loop)" else "at " + ll(fin.optDouble("lat", 0.0), fin.optDouble("lon", 0.0))) + "\n" +
            "Places to include: $pinTxt\n" +
            "Trail selection: $sel"
    }

    /** AIFAIL-2026-11-03 v3: the FILTER panel's values as words (a recipe's, or this tablet's now). */
    fun selectionText(fp: org.json.JSONObject): String {
        run {
            val land = fp.optString("land", "PUBLIC")
            val shown = listOfNotNull(if (land != "PRIVATE") "Public" else null, if (land != "PUBLIC") "Private" else null,
                if (fp.optBoolean("restricted", true)) "Restricted" else null)
            val offA = fp.optJSONArray("off")
            val hidden = (if (offA == null) emptyList() else (0 until offA.length()).map { offA.optString(it) })
                .map { if (it == com.geeksville.mesh.convoy.TrailFilterState.ROW_UNOFFICIAL) "unofficial / uncertain" else it }.sorted()
            return "land shown " + shown.joinToString(", ").ifEmpty { "none" } + "; trail types hidden " + hidden.joinToString(", ").ifEmpty { "none" } +
                (if (fp.optString("use", "ALL") != "ALL") "; " + fp.optString("use").lowercase() + " only" else "")
        }
    }

    /** AIFAIL-2026-11-03 v4 (Fred 06:52): one tap -- Public, Private and Restricted on, the map redrawn, the same search again. */
    @Suppress("UNUSED_PARAMETER") fun showAllLandAndSearch(ctx: android.content.Context) = GtAiHost.showAllLandAndSearch()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** AIFAIL-2026-11-03 v5 (Fred 06:54): count the plan's trails selected / left out for the current start, distance and FILTER. */
    fun refreshSelection() = GtAiHost.refreshSelection()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** AIFAILCHECK-2026-11-03: the AI plan ("I am about to design ...") is on screen -- not searching. */
    fun planShowing(): Boolean = routeMode.value && aiStep.intValue == PIN_STEP_SUMMARY && !aiBusy.value

    /** AIFAILCHECK-2026-11-03: the plan on screen as a recipe -- the same keys as a search's. */
    fun planRecipe(): org.json.JSONObject = currentRecipe(pinTrailLat.value, pinTrailLon.value, pinTrailName.value,
        pinMiLow.intValue, pinMiHigh.intValue, pinMphLow.intValue, pinMphHigh.intValue, pinPoints.value,
        if (pinIsLoop.value == false) pinEndLat.value to pinEndLon.value else null)

    private fun planText(): String = recipeText(planRecipe()) + (if (checks.value.isNotEmpty()) "\n" + checks.value else "") +
        (if (selection.value.isNotEmpty()) "\n" + selection.value else "")

    /** AIFAILCHECK-2026-11-03 (Fred 06:59): what an ISSUE from the Route screens carries -- the plan on screen, else the last search. */
    fun issueText(): String = if (planShowing())
        "AI route plan on screen (not searched yet):\n" + planText() + "\n\n" + RouteDraftStore.lastSearchText()
        else RouteDraftStore.lastSearchText()

    /** AIFAILCHECK-2026-11-03: the recipe file an ISSUE email attaches -- the plan on screen, else the last search's record. */
    fun issueRecipeJson(): String = if (planShowing())
        org.json.JSONObject().put("plan", "on screen, not searched yet").put("at", java.time.Instant.now().toString())
            .put("searched", planText()).put("recipe", planRecipe()).toString(2)
        else RouteDraftStore.lastSearchJson()

    /** PLANTABLE-2026-11-03 v2 (Fred 07:43): the plan's table changes FILTER directly -- the map redraws, the table is counted again. */
    private fun filterChanged() { GtOpenModule.trailsTick.intValue++; refreshSelection() }
    fun toggleType(t: String) { com.geeksville.mesh.convoy.TrailFilterState.toggleCategory(t); filterChanged() }
    fun toggleUse(label: String) {
        val f = com.geeksville.mesh.convoy.TrailFilterState
        val motor = label == "Motorized"
        if (!motor && label != "Non-motorized") return
        val mOn = f.use != "NON-MOTORIZED"; val nOn = f.use != "MOTORIZED"
        val m2 = if (motor) !mOn else mOn; val n2 = if (motor) nOn else !nOn
        if (!m2 && !n2) return   // at least one use stays on
        f.setUse(if (m2 && n2) "ALL" else if (m2) "MOTORIZED" else "NON-MOTORIZED"); filterChanged()
    }
    fun toggleLand(pub: Boolean) {
        val f = com.geeksville.mesh.convoy.TrailFilterState
        val p = f.land != "PRIVATE"; val q = f.land != "PUBLIC"
        val p2 = if (pub) !p else p; val q2 = if (pub) q else !q
        if (!p2 && !q2) return   // at least one land type stays on (as FILTER itself)
        f.setLand(if (p2 && q2) "ALL" else if (p2) "PUBLIC" else "PRIVATE"); filterChanged()
    }
    fun toggleRestricted() { com.geeksville.mesh.convoy.TrailFilterState.setRestricted(!com.geeksville.mesh.convoy.TrailFilterState.restricted); filterChanged() }

    /** AIFAIL-2026-11-03 v3: this tablet's FILTER now, as words. */
    fun filterNow(): String {
        val f = com.geeksville.mesh.convoy.TrailFilterState
        return selectionText(org.json.JSONObject().put("land", f.land).put("restricted", f.restricted).put("use", f.use)
            .put("off", org.json.JSONArray(f.off.toList())))
    }

    /** AIFAIL-2026-11-03: what the last search worked on. */
    fun statsText(): String {
        val st = com.geeksville.mesh.convoy.RouteExplorer.lastStats
        fun n(v: Int) = if (v < 0) "not reached" else "%,d".format(v)
        return "Search area: ${st.areaMi.ifEmpty { "not reached" }}\n" +
            "Trails read: ${n(st.trails)}\n" +
            "Trail network from the start: ${n(st.junctions)} junctions in ${n(st.networks)} network(s)\n" +
            "Features in reach: ${n(st.features)}" +
            (if (st.omitted.isNotEmpty()) "\nLeft out by FILTER (trails in the search area; a trail can count twice): ${st.omitted}" else "") +
            (if (st.stop.isNotEmpty()) "\nStopped: ${st.stop}" else "")
    }

    /** the planner's FIND MY RIDES, copied: the search builds the routes and records the compare set; then the COMPARE TABLE
     *  opens on them (ONE MAP goes straight there -- the planner's results panel in between is not copied). */
    fun findRides(ctx: android.content.Context) {
        if (!GtAiHost.searchMayStart()) return   // AIHOST-2026-12-02: the shared start (the map view, the green trails' wait)
        pinNotice.value = ""
        aiStep.intValue = PIN_STEP_SEARCH
        aiBusy.value = true
        aiProgress.value = "Starting"
        val aLat = pinTrailLat.value
        val aLon = pinTrailLon.value
        val rn = pinRideName.value
        val aName = pinTrailName.value   // AIFAIL-2026-11-03
        val mLo = pinMiLow.intValue; val mHi = pinMiHigh.intValue
        val sLo = pinMphLow.intValue; val sHi = pinMphHigh.intValue
        val pins = pinPoints.value
        val loop = pinIsLoop.value
        val eLat = pinEndLat.value; val eLon = pinEndLon.value
        Thread {
            var made = 0
            var err = ""
            var summary = ""   // AIFAIL-2026-11-03
            var lowUsed = mLo   // AIFLOOR10-2026-11-11: the floor the shown rides were found with
            try {
                SpatialDbManager.init(ctx)
                val db = SpatialDbManager.getSpatialDb()
                if (db == null) {
                    err = "No trail data on this device yet"
                } else {
                    fun search(lo: Int) = com.geeksville.mesh.convoy.RouteExplorer.explore(db,
                        com.geeksville.mesh.convoy.RouteExplorer.Request(anchorLat = aLat, anchorLon = aLon, name = rn,
                            milesLow = lo.toDouble(), milesHigh = mHi.toDouble(), mphLow = sLo.toDouble(), mphHigh = sHi.toDouble(),
                            includePoints = pins)
                    ) { p -> aiProgress.value = p.step + (if (p.detail.isNotBlank()) " — " + p.detail else "") }
                    var out = search(mLo)
                    // AIFLOOR10-2026-11-11 (Fred 08:54 "drop the floor to 10 miles and rerun the compare function. our goal is to get trails"):
                    //  nothing in the band -> once more from 10 miles (same ceiling; the network is cached). Not after a cancel.
                    if (out.isEmpty() && mLo > AI_RETRY_FLOOR && aiStep.intValue == PIN_STEP_SEARCH) {
                        gtLogger("RouteExplorer").i { "AIFLOOR10-2026-11-11: no $mLo-$mHi mile ride -- searching again from $AI_RETRY_FLOOR miles" }
                        aiProgress.value = "No $mLo-$mHi mile rides here — looking from $AI_RETRY_FLOOR miles"
                        out = search(AI_RETRY_FLOOR)
                        lowUsed = AI_RETRY_FLOOR
                    }
                    RouteDraftStore.writeBatch(
                        batchName = rn,
                        draftNames = out.map { it.draftName },
                        miles = out.map { it.miles },
                        hoursLow = out.map { it.hoursLow },
                        hoursHigh = out.map { it.hoursHigh },
                        anchorLat = aLat, anchorLon = aLon,
                        anchorName = null,
                        milesLow = lowUsed.toDouble(), milesHigh = mHi.toDouble(),   // AIFLOOR10-2026-11-11: the floor the rides were found with
                        mphLow = sLo.toDouble(), mphHigh = sHi.toDouble(),
                        pins = pins,
                        finish = if (loop == false) eLat to eLon else null,
                    )
                    RouteDraftStore.recordSearchOutcome(out.size, RouteDraftStore.readBatch()?.optString("batchName") == rn, null)
                    RouteDraftStore.traceCompare("AI search end (ONE MAP)", "made " + out.size + " route(s) for '" + rn + "'")
                    made = out.size
                    // AIFAIL-2026-11-03: the recipe and what the search worked on -- kept and logged, success or not
                    val recipe = currentRecipe(aLat, aLon, aName, mLo, mHi, sLo, sHi, pins, if (loop == false) eLat to eLon else null)
                    summary = recipeText(recipe) + "\n" + statsText()
                    RouteDraftStore.recordSearchDetail(summary, recipe)
                    gtLogger("RouteExplorer").i { "AISEARCH: ${out.size} route(s) | " + summary.replace("\n", " | ") }
                }
            } catch (e: Exception) {
                gtLogger("RouteExplorer").e(e) { "explore failed" }
                RouteDraftStore.recordSearchOutcome(-1, false, e.message ?: e.toString())
                runCatching {   // AIFAIL-2026-11-03: a failed search keeps its recipe too
                    val recipe = currentRecipe(aLat, aLon, aName, mLo, mHi, sLo, sHi, pins, if (loop == false) eLat to eLon else null)
                    summary = recipeText(recipe) + "\n" + statsText()
                    RouteDraftStore.recordSearchDetail(summary, recipe)
                    gtLogger("RouteExplorer").i { "AISEARCH: error | " + summary.replace("\n", " | ") }
                }
                err = "Could not build rides: " + (e.message ?: "error")
            }
            val fMade = made
            val fLow = lowUsed
            val fErr = err
            val fSum = summary
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                GtAiHost.searchDone(fMade, fLow, fErr, fSum, mLo, mHi, pins)   // AIHOST-2026-12-02: the shared finish
            }
        }.start()
    }

    /** AIGREEN-2026-12-02 / AITRAILSOFF-2026-12-02: the map view ends -- the bar goes, and the Trails it turned off come back on.
     *  Every way out passes here (clearPins: start, start over, cancel, CONTINUE TO COMPARE; and a failed search). */
    private fun endMapView() = GtAiHost.endMapView()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** AIGREEN-2026-12-02: the AI flow ends and the compare table takes over (it turns route mode off and fits the routes) --
     *  the body that stood at the end of [findRides], unchanged; the map view's CONTINUE TO COMPARE calls it too. */
    fun continueToCompare() = GtAiHost.continueToCompare()   // AIHOST-2026-12-02: the shared body (GtAiHost.kt)

    /** GTROUTE1B-2026-10-23: the manual checks after the AI check. true = something pending was shown. */
    /** GTROUTE1C-2026-10-23 (Fred 14:05): drafts the rider is building -- an open AI compare set's routes are left out. */
    fun manualDrafts() = RouteDraftStore.listDrafts().filter { !RouteDraftStore.isInOpenBatch(it.name) }

    /** IOSMANUAL-2026-11-24: delegates to THE ONE SHARED BODY (GtRouteLaunch.manualChecks). */
    fun manualChecks(): Boolean = GtRouteLaunch.manualChecks()

    /** Launch Route+ in ONE mode, locked (stage 1: Build it myself). A new route starts as the UNNAMED draft. */
    // ROUTELAUNCH-2026-11-23: the body moved to shared GtRouteLaunch.startNew, unchanged.
    fun startNew(method: Int) = GtRouteLaunch.startNew(method)

    /** Leave Route+ (toolbar X): nothing is torn down -- what is on disk stays, and the picker finds it (ROUTECLOSE-2026-09-02). */
    fun close() = GtRouteLaunch.close()   // ROUTELAUNCH-2026-11-23

    /** Route finished or discarded: clear the build line, route mode off. */
    fun endBuild() = GtRouteLaunch.endBuild()   // ROUTELAUNCH-2026-11-23

    private fun methodStr(): String = when (routeMethod.intValue) { ROUTE_METHOD_DRAW -> "draw"; ROUTE_METHOD_SUGGEST -> "suggest"; else -> "point" }

    /** Auto-save the draft (after every point, as the planner does). */
    fun autosave() {
        val nm = routeName.value
        if (nm.isBlank()) return
        runCatching {
            if (RouteDraftStore.draftExists(nm)) RouteDraftStore.overwriteDraft(nm, methodStr()) else RouteDraftStore.writeDraft(nm, methodStr())
        }
    }

    /** The build line from the current points, against the trails and tracks in view (IO). */
    fun buildLine(ctx: android.content.Context): String {
        val v = vp
        SpatialDbManager.init(ctx)
        val tl = SpatialDbManager.queryTrailsByViewport(v[0], v[1], v[2], v[3])
        val tk = SpatialDbManager.queryTracksByViewport(v[0], v[1], v[2], v[3])
        // VERTEXDROP-2026-11-23: the assembly is shared now (GtRouteLaunch.buildLinePts), the reads
        // stay Android's. Signature unchanged, so :1009, :1141 and :1491 are untouched.
        return GtRouteLaunch.buildLinePts(tl, tk)
    }

    /** The build line for a RESUMED draft: the snapped lines by id (it may lie outside the view). (IO) */
    fun buildLineById(ctx: android.content.Context): String {
        SpatialDbManager.init(ctx)
        val verts = RouteManager.routeVertices()
        val byId = HashMap<String, String>()
        byId.putAll(SpatialDbManager.queryGeomByIds(verts.filter { it.snapped && it.lineType == "trail" }.mapNotNull { it.lineId }, "trail"))
        byId.putAll(SpatialDbManager.queryGeomByIds(verts.filter { it.snapped && it.lineType == "track" }.mapNotNull { it.lineId }, "track"))
        return RouteManager.buildSegments { lineId -> byId[lineId]?.let { RouteManager.parseWktLine(it) } }
            .joinToString(",", "[", "]") { "[${it[1]},${it[0]}]" }
    }

    /**
     * A map tap while Route+ runs -- the planner's onMapTap, as is: snap to TRAILS ONLY within 44 px (15-150 m) at this
     * zoom, else a free point; log trailheads near the first point; add it; auto-save; redraw.
     */
    // ROUTELAUNCH-2026-11-23: the body moved to shared GtRouteLaunch.onTap, unchanged. This keeps the
    // same signature so every call site is untouched, supplies the four primitives the shared body
    // reads (ctx is only available here), and keeps Android's own IO dispatch exactly as it was.
    fun onTap(ctx: android.content.Context, lat: Double, lon: Double) {
        GtRouteLaunch.trailsInView = { b ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SpatialDbManager.init(ctx)
                SpatialDbManager.queryTrailsByViewport(b[0], b[1], b[2], b[3])
            }
        }
        GtRouteLaunch.trailheadCountNear = { la, lo ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { SpatialDbManager.trailheadsNear(la, lo).size }
        }
        GtRouteLaunch.autosave = { autosave() }
        GtRouteLaunch.buildLine = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { buildLine(ctx) } }
        kotlinx.coroutines.MainScope().launch { GtRouteLaunch.onTap(lat, lon) }
    }
}

/**
 * GTROUTE1-2026-10-23: everything Route+ shows on the host map -- the locked toolbar, save / discard, the in-progress picker,
 * the unnamed-draft resolver, the missing-trailhead prompt, the notice. HELP and X on each (10-22 standard).
 */
@Composable
fun GtRouteHost(toolbarModifier: Modifier, search: GtSearchBridge) {   // GTAI5-2026-10-23: + the map's search (the AI trailhead step)   // GTROUTE1D-2026-10-23: where the toolbar opens -- the caller's map decides
    val ctx = LocalContext.current
    val R = GtRoute
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // IOSMANUAL-2026-11-24: the HOST's half of the recheck and the resume. Android keeps its own
    // certified store, its own map state and its own picker -- only the wiring is new, and the rules
    // it feeds are the same rules, now in commonMain where the iPad reaches them too.
    // AIBUILD-2026-11-24: the AI builder's host calls. ctx and R are this composable's
    // (RouteModule.kt:930-931); R is ANDROID's GtRoute (RouteModule.kt:64). The feasibility
    // crosses as the already-shared GtRoute.PinFeasibility -- field for field Android's own
    // RouteExplorer.PinFeasibility (RouteExplorer.kt:91), so nothing is converted by hand twice.
    // TRAILTABLE-2026-11-24: the redraw half of a FILTER change, as Android has always done it.
    GtAiFlow.filterChanged = { GtOpenModule.trailsTick.intValue++; R.refreshSelection() }
    // AIHOST-2026-12-02: the AI flow is ONE COPY (GtAiHost.kt). This host supplies only what is its own: the search body
    //  (AIHOST-7), the compare table (AIHOST-6), its database, its Trails switch, its portrait lock and the pin tap's lookups.
    GtAiFlow.findRides = { R.findRides(ctx) }
    GtAiFlow.openCompare = { R.openCompare() }
    GtAiFlow.dbConn = { SpatialDbManager.init(ctx); SpatialDbManager.getSpatialDb()?.let { GtAppDb.wrap(it) } }
    GtAiFlow.waypointNameAt = { la, lo -> SpatialDbManager.waypointNameAt(la, lo) }
    GtAiHost.selDb = { SpatialDbManager.init(ctx); SpatialDbManager.getSpatialDb()?.let { GtAppDb.wrap(it) } }
    GtAiHost.selOnMain = false
    GtAiHost.trailsLayerOff = { R.layersNow().getOrElse(0) { 0 } == 0 }   // 0 = DS_OFF (the planner's trailState == DS_OFF)
    GtAiHost.lockPortrait = { on -> (ctx as? android.app.Activity)?.requestedOrientation =
        if (on) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    // OWNER1202-2026-12-02: the pin tap's five seams -- Android's own lookups (gpNearestTrailhead, nearestShownTrailMeters)
    GtAiFlow.nearestTrailheadAt = { la, lo -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.init(ctx)
        gpNearestTrailhead(la, lo, TRAILHEAD_SELECT_MI)?.let { h -> (h["name"] ?: "Trailhead") to (gpParsePointWkt(h["geometry"]) ?: doubleArrayOf(0.0, 0.0)) } } }
    GtAiFlow.trailsShown = { !GtAiHost.trailsLayerOff() }
    GtAiFlow.shownTrailMetersAt = { la, lo -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.getSpatialDb()?.let { com.geeksville.mesh.convoy.RouteExplorer.nearestShownTrailMeters(it, la, lo) } } }
    GtAiFlow.hiddenTrailMetersAt = { la, lo -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.getSpatialDb()?.let { com.geeksville.mesh.convoy.RouteExplorer.nearestShownTrailMeters(it, la, lo,
            com.geeksville.mesh.convoy.RouteExplorer.TRAILHEAD_CHECK_M, "") } } }
    GtAiHost.install()

    GtRouteLaunch.listDrafts = { RouteDraftStore.listDrafts().map { it.name to it.pointCount } }
    GtRouteLaunch.isInOpenBatch = { n -> RouteDraftStore.isInOpenBatch(n) }
    GtRouteLaunch.recoveryOpen = { MapStateStore.readMap(MapStateStore.rideKey()).routeState?.open == true }
    // ROUTEHOST-2026-12-02: GtRouteLaunch.showPicker's default is the shared picker -- nothing to install.
    com.geeksville.mesh.convoy.RouteExplorer.hashCode()   // touching RouteExplorer installs GtRoute.env (its init) for the shared draft reads
    GtRouteLaunch.loadDraft = { n -> RouteDraftStore.loadIntoRouteManager(n)?.method }
    GtRouteLaunch.buildLineById = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { R.buildLineById(ctx) } }
    GtRouteLaunch.toast = { msg -> android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show() }
    // ROUTESAVE-2026-12-02: the save's database calls -- each the SpatialDbManager call the old body made, on IO as it did.
    GtRouteSave.trailheadsNear = { la, lo, mi -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.init(ctx); SpatialDbManager.trailheadsNear(la, lo, mi).map { Triple(it.name, it.lat, it.lon) } } }
    GtRouteSave.linesInView = { b -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.init(ctx)
        SpatialDbManager.queryTrailsByViewport(b[0], b[1], b[2], b[3]) + SpatialDbManager.queryTracksByViewport(b[0], b[1], b[2], b[3]) } }
    GtRouteSave.insertRoute = { n, wkt, bb -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.insertRoute(n, wkt, bb[0], bb[1], bb[2], bb[3]) } }
    GtRouteSave.writeRouteNotes = { id, text -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.writeRouteNotes(id, org.json.JSONObject(text)); Unit } }
    GtRouteSave.setRouteAnchor = { id, la, lo, n -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        SpatialDbManager.setRouteAnchor(id, la, lo, n) } }
    GtRouteSave.insertTrailhead = { n, la, lo -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { SpatialDbManager.insertWaypoint(n, la, lo, "trailhead") }.isSuccess } }
    GtRouteSave.routeNameExists = { n -> SpatialDbManager.routeNameExists(n) }

    // The planner's saveCompleted, as is: trailhead within 0.1 mi of the start (else the prompt), then the route, its
    // notes and its trailhead anchor; drafts deleted; route mode off.
    val saveCompleted: () -> Unit = { GtRouteSave.saveCompleted() }   // ROUTESAVE-2026-12-02: the body is shared (GtRouteHost.kt)

    // GTROUTE1F-2026-10-23: THE resume path (selector row, the unnamed route) -- the picker's body, moved unchanged.
    // IOSMANUAL-2026-11-24: the resume is ONE SHARED BODY now (GtRouteLaunch.resumeDraft) -- load,
    // state, draw by id, centre at z10, say it, redraw. This host supplies only the scope.
    // GTROUTE1G-2026-10-23: clearing resumeReq restarts this effect, so the draw runs in scope.
    GtRouteLaunch.ResumeEffect()   // MANUALSTART-2026-12-02: this effect's body, moved to shared code unchanged

    // AIHOST-2026-12-02: the AI flow's map effects are in GtAiLayer (GtAiHost.kt), shared.

    // ── the toolbar: LOCKED to the launched method (one mode; the other is not shown) ──
    if (R.routeMode.value && !R.aiActive()) {   // GTAI3-2026-10-23: the AI flow has its own screens
        // The back button does not drop a route being built; the toolbar X always leaves (the 10-22 stranding fix).
        androidx.activity.compose.BackHandler(enabled = true) {
            android.widget.Toast.makeText(ctx, "Use X on the route panel to leave route building.", android.widget.Toast.LENGTH_SHORT).show()
        }
        // ROUTEHOST-2026-12-02: the toolbar and every callback are shared (GtRouteHost.kt); this host passes its save dialog.
        GtRouteToolbarHost(   // ROUTESAVE-2026-12-02: SAVE and SAVE COMPLETED are GtRouteSave's
            modifier = toolbarModifier,   // GTROUTE1D-2026-10-23
        )
    }

    // AIHOST-2026-12-02: the AI flow's effects, screens, the poor-area pop-up and the notice -- ONE COPY (GtAiHost.kt).
    GtAiLayer(
        help = { id, onPanel -> if (onPanel) GtHelpButton(id, color = GtScheme.current.value.panelText) else GtHelpButton(id) },
        search = search,
        backHandler = { enabled, onBack -> androidx.activity.compose.BackHandler(enabled = enabled) { onBack() } },
    )

    // HOME1-2026-10-23: a saved route's narrative (the planner's savedNotesRouteId panel) -- Build from recipe and the detail card from it.
    if (R.savedNotesRouteId.value.isNotEmpty()) {
        val rid = R.savedNotesRouteId.value
        androidx.activity.compose.BackHandler(enabled = true) { R.savedNotesRouteId.value = "" }
        val hasRecipe = androidx.compose.runtime.remember(rid) { SpatialDbManager.routeRecipe(rid) != null }
        GtNotesPanel(
            // ROUTENAME-2026-10-28 (D11, Fred 14:16 + 14:20): the panel names the route and shows its other names (aliases).
            title = androidx.compose.runtime.remember(rid) {
                val nm = SpatialDbManager.routeNameById(rid)
                val also = SpatialDbManager.getAliasesFor("route", rid).mapNotNull { it["alias"] }.filter { it != nm }
                if (nm == null) "Route details" else nm + (if (also.isEmpty()) "" else " (also: " + also.joinToString(", ") + ")") + " \u2014 route details"
            },
            sections = com.geeksville.mesh.convoy.notesFromRouteId(rid),
            onClose = { R.savedNotesRouteId.value = "" },
            onBuildFromRecipe = if (hasRecipe) ({ R.savedNotesRouteId.value = ""; R.buildFromRecipe(ctx, rid) }) else null,
            onRouteDetails = { R.savedNotesRouteId.value = ""; R.openDetail("Routes", rid) },
            // NOTESMOVE-2026-11-19: GtNotesPanel moved to commonMain and HELP became a seam, because
            // GtHelpButton needs GtHelp's link table and that is app-side. Passed EXPLICITLY here so
            // Android keeps the button it has always had -- the seam defaults to {}, and relying on
            // that default would have deleted Android's help button without a word.
            help = { hid -> GtHelpButton(hid) },
            onCreateRide = { R.savedNotesRouteId.value = ""; R.addRide(rid) }   // ROUTERIDE-2026-11-05
        )
    }
    // ROUTEHOST-2026-12-02: the work-in-progress notes are in GtRouteDialogsLayer (below), shared.

    // AIHOST-2026-12-02: the poor-area pop-up is in GtAiLayer, shared.

    GtRouteSaveLayer()   // ROUTESAVE-2026-12-02: the save choice and the missing-trailhead prompt, shared

    // ── discard choice (the planner's) ──
    // ROUTEHOST-2026-12-02: the work-in-progress notes, the Discard dialog and the in-progress picker -- shared
    // (GtRouteHost.kt). The "Unfinished route" resolver that stood here is removed: showResolver was never set true.
    GtRouteDialogsLayer(
        onAiRoute = { R.startAi() },
        backHandler = { enabled, onBack -> androidx.activity.compose.BackHandler(enabled = enabled) { onBack() } },
    )

    // ROUTESAVE-2026-12-02: the missing-trailhead prompt is in GtRouteSaveLayer (above), shared.

    // AIHOST-2026-12-02: the notice is in GtAiLayer, shared (R.notice IS GtAiHost.notice).

    // ── GTAI2-2026-10-23: the compare table -- the planner's BATCHFORK grid, copied. EXIT leaves everything: the set stays open. ──
    if (R.batchOpen.value && R.batchRows.value.isNotEmpty()) {
        GtCompareTable(   /* GTAI4 */
            batchName = R.batchName.value,
            // COMPAREFIX-2026-11-24: the help control is the host's now (SEAMRULE-2026-11-19).
            help = { GtHelpButton("route.compare") },
            // COMPARETABLE-2026-11-24: the table is shared now and takes GtBatchRow.
            rows = R.batchRows.value.map { r ->
                com.geeksville.mesh.convoy.GtRouteBatch.GtBatchRow(
                    r.name, r.colour, r.miles, r.hoursLow, r.hoursHigh, r.features, r.trails)
            },
            // COMPARETABLE-2026-11-24: the surface lookup, moved OUT of the composable
            // verbatim -- the host owns database access. Was AiCompareTable.kt:128-168.
            surfaceOf = { wanted ->
                // OUTDUP-2026-11-24: one `out`, not two.
                val out = HashMap<String, String>()
                try {
                val names = wanted
                val sdb = SpatialDbManager.getSpatialDb()
                val edb = SpatialDbManager.getExtensionDb()
                if (names.isNotEmpty() && sdb != null && edb != null) {
                // 1. names -> ids, from the spatial database
                val idToName = HashMap<String, String>()
                val marks = names.joinToString(",") { "?" }
                sdb.rawQuery(
                "SELECT trail_id, name FROM trails WHERE name IN ($marks)",
                names.toTypedArray()
                ).use { c ->
                while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                idToName[id] = c.getString(1) ?: continue
                }
                }
                // 2. ids -> surface, from the extension database
                if (idToName.isNotEmpty()) {
                val ids = idToName.keys.toList()
                val m2 = ids.joinToString(",") { "?" }
                edb.rawQuery(
                "SELECT trail_id, surface_type FROM trail_properties " +
                "WHERE trail_id IN ($m2) AND surface_type IS NOT NULL " +
                "AND TRIM(surface_type) <> ''",
                ids.toTypedArray()
                ).use { c ->
                while (c.moveToNext()) {
                val n = idToName[c.getString(0)] ?: continue
                if (!out.containsKey(n)) out[n] = c.getString(1)
                }
                }
                }
                }
                } catch (e: Exception) {
                gtLogger("BatchGrid").w { "surface lookup: ${e.message}" }
                }
                out
            },
            hidden = R.batchHidden.value,
            saveTicks = R.batchSave.value,
            onToggleShown = { n ->
                val nowHidden = n !in R.batchHidden.value
                R.batchHidden.value = if (nowHidden) R.batchHidden.value + n else R.batchHidden.value - n
                val safe = n.replace("\\", "\\\\").replace("'", "\\'")
                R.js("showBatchRoute('" + safe + "', " + (!nowHidden) + ", 5)")
            },
            onSaveTick = { n, on -> R.batchSave.value = if (on) R.batchSave.value + n else R.batchSave.value - n },
            onSaveSelected = {
                // TICKING NONE IS A LEGITIMATE ANSWER -- but it deletes everything, so it asks first.
                if (R.batchSave.value.isEmpty()) R.batchDeleteConfirm.value = true
                else { R.batchAreaName.value = ""; R.batchAreaPrompt.value = true }
            },
            onExit = { R.closeCompare() },
            modifier = toolbarModifier
        )
    }
    // the planner's runBatchSave, copied: kept routes become saved routes (BY ID, not by viewport), the rest are deleted.
    val runBatchSave: (String) -> Unit = { area ->
        R.batchSaving.value = true
        val keep = R.batchRows.value.filter { it.name in R.batchSave.value }
        val drop = R.batchRows.value.filter { it.name !in R.batchSave.value }
        val dupes = java.util.ArrayList<String>()   // ROUTEDUPE-2026-10-28 (D12): routes already saved under another name
        kotlinx.coroutines.MainScope().launch {
            val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                SpatialDbManager.init(ctx)
                var ok = 0
                // BATCHDELETE-2026-10-07 (Fred): the batch header goes FIRST -- after this its routes are ordinary drafts.
                RouteDraftStore.clearBatch()
                for (r in keep) {
                    if (RouteDraftStore.loadIntoRouteManager(r.name) == null) {
                        gtLogger("BatchGrid").e { "load failed: " + r.name }
                        continue
                    }
                    val verts = RouteManager.routeVertices()
                    val byId = HashMap<String, String>()
                    byId.putAll(SpatialDbManager.queryGeomByIds(
                        verts.filter { it.snapped && it.lineType == "trail" }.mapNotNull { it.lineId }, "trail"))
                    byId.putAll(SpatialDbManager.queryGeomByIds(
                        verts.filter { it.snapped && it.lineType == "track" }.mapNotNull { it.lineId }, "track"))
                    val built = RouteManager.buildWktAndBbox { lineId -> byId[lineId]?.let { RouteManager.parseWktLine(it) } }
                    if (built == null) {
                        gtLogger("BatchGrid").e { "build failed: " + r.name }
                        continue
                    }
                    val (wkt, bbox) = built
                    // ROUTESEQ-2026-09-04: name plus a sequence number (count of EXISTING saved routes with that name).
                    val base = area.trim()
                    val nm = base + " " + SpatialDbManager.nextRouteNumber(base)   // ROUTENUM-2026-10-28 (D20)
                    // ROUTEDUPE-2026-10-28 (D12): the same path is already saved -> the new name joins it as another name (as tracks do).
                    // insertRoute is INSERT OR IGNORE on UNIQUE(geom_hash): it would drop this route silently and report success.
                    val gh = SpatialDbManager.computeGeomHash(wkt)
                    val existing = SpatialDbManager.findRouteIdByHash(gh)
                    if (existing != null) {
                        val first = SpatialDbManager.routeNameById(existing) ?: "a saved route"
                        SpatialDbManager.addAlias("route", existing, nm, gh, null)
                        gtLogger("BatchGrid").i { "ROUTEDUPE-2026-10-28: '" + nm + "' is the same route as '" + first + "' -- added as another name" }
                        dupes.add("\"" + nm + "\" is the same route as \"" + first + "\"")
                        RouteDraftStore.deleteDraft(r.name)
                        continue
                    }
                    val id = SpatialDbManager.insertRoute(nm, wkt, bbox[0], bbox[1], bbox[2], bbox[3])
                    // notes BEFORE the delete -- the narrative and the recipe both live in them
                    RouteDraftStore.readNotes(r.name)?.let { nts -> SpatialDbManager.writeRouteNotes(id, nts) }
                    RouteDraftStore.deleteDraft(r.name)
                    ok++
                }
                for (r in drop) RouteDraftStore.deleteDraft(r.name)
                ok
            }
            // NOT copied: the planner's deleteDraft(UNNAMED) here -- on ONE MAP the unnamed draft is a crash pick-up (Fred 14:34).
            RouteManager.clearRoute()
            R.draftTick.intValue++
            R.batchSaving.value = false
            R.closeCompare()
            if (dupes.isNotEmpty()) {   // ROUTEDUPE-2026-10-28 (D12): said plainly, with OK -- not a toast that reads like success
                R.notice.value = (if (saved > 0) "Saved " + saved + " new route(s).\n\n" else "") +
                    "Already saved: " + dupes.joinToString("; ") + ". The new name was added to it as another name."
            } else
            android.widget.Toast.makeText(ctx, if (saved > 0) "Saved " + saved + " route(s)" else "Compare set cleared",
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    if (R.batchAreaPrompt.value) {
        AlertDialog(
            onDismissRequest = { R.batchAreaPrompt.value = false },
            title = { GtDialogTitle("Name the area", "route.compare", { R.batchAreaPrompt.value = false }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(value = R.batchAreaName.value, onValueChange = { R.batchAreaName.value = it },
                        singleLine = true, label = { Text("Area") })
                    Text("Saved as \"" + R.batchAreaName.value.trim().ifBlank { "Area" } + " 1\", \"… 2\" for each route kept",
                        fontSize = 12.sp, color = Gt.dim, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {
                TextButton(enabled = R.batchAreaName.value.isNotBlank() && !R.batchSaving.value, onClick = {
                    R.batchAreaPrompt.value = false
                    runBatchSave(R.batchAreaName.value)
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { R.batchAreaPrompt.value = false }) { Text("Cancel") } }
        )
    }
    if (R.batchDeleteConfirm.value) {
        AlertDialog(
            onDismissRequest = { R.batchDeleteConfirm.value = false },
            title = { GtDialogTitle("Delete all routes?", "route.compare", { R.batchDeleteConfirm.value = false }) },
            text = { Text("No routes selected. All " + R.batchRows.value.size + " will be deleted. If you proceed you must start over.") },
            confirmButton = { TextButton(onClick = { R.batchDeleteConfirm.value = false; runBatchSave("") }) { Text("Delete", color = Gt.bad) } },
            dismissButton = { TextButton(onClick = { R.batchDeleteConfirm.value = false }) { Text("Cancel") } }
        )
    }
}

// ── GTAI3-2026-10-23: the planner's guided-flow constants and trailhead helpers (ConvoyMapViewerScreen, private there), copied ──
// AILAUNCH-2026-11-23: the launch panel's step. aiActive() is `aiStep != PIN_STEP_NONE`, so it counts
// as the flow being up without a word changed there.
// AIFLOW-2026-11-23: the four steps the shared flow also names. One copy; the other six are the
// map's own and stay here.
private const val PIN_STEP_LAUNCH    = GtAiFlow.STEP_LAUNCH
private const val PIN_STEP_WELCOME   = GtAiFlow.STEP_WELCOME
private const val PIN_STEP_DISTANCE  = GtAiFlow.STEP_DISTANCE
private const val PIN_STEP_NONE      = GtAiFlow.STEP_NONE
private const val PIN_STEP_TRAILHEAD = GtAiFlow.STEP_TRAILHEAD   // AISTATE-2026-11-24
private const val PIN_STEP_RETURN    = GtAiFlow.STEP_RETURN      // AISTATE-2026-11-24
private const val PIN_STEP_ENDPOINT  = GtAiFlow.STEP_ENDPOINT    // AISTATE-2026-11-24
private const val PIN_STEP_ASK       = GtAiFlow.STEP_ASK         // AISTATE-2026-11-24
private const val PIN_STEP_INCLUDE   = GtAiFlow.STEP_INCLUDE     // AISTATE-2026-11-24
private const val PIN_STEP_SUMMARY   = GtAiFlow.STEP_SUMMARY     // AISTATE-2026-11-24
private const val PIN_STEP_SEARCH    = GtAiFlow.STEP_SEARCH      // AISTATE-2026-11-24
// AIPERIMCOUNT-2026-11-11 v5 (Fred 09:09-09:10): a ride is a loop through features, so they must REACH out -- the area is a good candidate when
//  the farthest feature (straight line from the trailhead) x this factor reaches the minimum asked (a loop through features spread
//  around that far is up to ~3x its radius; trail miles are longer than straight-line miles)
private const val AI_REACH_FACTOR = 3.0
// AIFLOOR10-2026-11-11 (Fred 08:54): the floor a search with no ride in the rider's band is run again from
private const val AI_RETRY_FLOOR = 10
private const val PIN_MAX = GtAiFlow.PIN_MAX   // AIBUILD-2026-11-24
private const val PIN_REMOVE_MI = 0.15
private const val TRAILHEAD_SELECT_MI = 0.062

private fun gpMilesBetween(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dLat = (lat2 - lat1) * 69.0
    val dLon = (lon2 - lon1) * 69.0 * kotlin.math.cos(Math.toRadians((lat1 + lat2) / 2.0))
    return kotlin.math.sqrt(dLat * dLat + dLon * dLon)
}

private fun gpParsePointWkt(wkt: String?): DoubleArray? {
    if (wkt.isNullOrBlank()) return null
    val m = Regex("-?\\d+\\.?\\d*").findAll(wkt).map { it.value }.toList()
    if (m.size < 2) return null
    val lon = m[0].toDoubleOrNull() ?: return null
    val lat = m[1].toDoubleOrNull() ?: return null
    return doubleArrayOf(lat, lon)
}

/** null = no trailhead within [withinMi] (the planner's; its default radius is dropped -- the one caller passes it). */
private fun gpNearestTrailhead(lat: Double, lon: Double, withinMi: Double): Map<String, String?>? {
    val dLat = withinMi / 69.0
    val dLon = withinMi / (69.0 * kotlin.math.max(0.2, kotlin.math.cos(Math.toRadians(lat))))
    val found = SpatialDbManager.queryWaypointsByViewport(lat - dLat, lon - dLon, lat + dLat, lon + dLon, 200)
    var best: Map<String, String?>? = null
    var bestMi = withinMi
    for (w in found) {
        if ((w["type"] ?: "") != "trailhead") continue
        val p = gpParsePointWkt(w["geometry"]) ?: continue
        val mi = gpMilesBetween(lat, lon, p[0], p[1])
        if (mi <= bestMi) { bestMi = mi; best = w }
    }
    return best
}

/**
 * AIFAIL-2026-11-03 (Fred 06:48): Route > Build from a recipe file -- the recipe an ISSUE report attached (issue_..._ai_recipe.json,
 * or any JSON holding a route recipe). Its FILTER values are set, the AI build opens at its summary; FIND MY RIDES repeats the search.
 */
@androidx.compose.runtime.Composable
fun rememberRecipeFile(): () -> Unit {
    val context = androidx.compose.ui.platform.LocalContext.current
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val msg = try {
                val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                    ?: throw IllegalStateException("could not read the file")
                val o = org.json.JSONObject(text)
                val r = o.optJSONObject("recipe") ?: o
                if (!r.has("anchorLat") || !r.has("milesHigh")) "That file is not a GroupTrack OG route recipe."
                else { GtRoute.buildFromRecipeJson(context, r, true); "" }
            } catch (e: Exception) {
                "Could not read the recipe: ${e.message}"
            }
            if (msg.isNotEmpty()) android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val notice = com.geeksville.mesh.convoy.rememberPickerNotice("to choose the route recipe file (.json) you were sent", "file")
    return { notice.ask { picker.launch(arrayOf("*/*")) } }
}

