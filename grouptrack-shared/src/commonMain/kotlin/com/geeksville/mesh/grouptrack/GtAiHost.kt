package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.sqlite.SQLiteConnection
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.route.GtRoute as Engine
import com.grouptrack.shared.text.GtFmt
import com.grouptrack.shared.text.GtJava
import com.grouptrack.shared.text.GtMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.geeksville.mesh.grouptrack.GtAiFlow as F

/**
 * AIHOST-2026-12-02: THE AI ROUTE'S PROCESS AND MAP EFFECTS, ONE COPY FOR BOTH PLATFORMS.
 *
 * Fred 12-02 08:12: "we are not changing any code, we are sharing screens and code from the existing
 * process across platforms so the same application is running. one code base." Fred 10:19: "the pass
 * should expose only the existing use. this is cleanup in aisle six. not a rewrite."
 *
 * Every body below is Android's (RouteModule.kt at 12-02 11:06, after AIAREA / AIGREEN / AITRAILSOFF),
 * moved here unchanged in its rules. The only substitutions are the platform's own plumbing:
 *   Thread + Handler.post            -> MainScope().launch + withContext(Dispatchers.Default)
 *   SpatialDbManager.getSpatialDb()  -> F.dbConn() (the network builds) / [selDb] (the light queries)
 *   RouteExplorer.X(SQLiteDatabase)  -> GtRoute.X(SQLiteConnection) -- RouteExplorer IS that call
 *   "%.Nf".format(..)                -> GtFmt.f(.., N);   Math.cos/toRadians/round -> GtMath / GtJava
 *   Toast                            -> GtRouteLaunch.toast
 * The search itself (RouteModule.findRides / GtAiFlow.runSearch) is NOT collapsed here (AIHOST-7): both
 * copies now start through [searchMayStart] and finish through [searchDone], which ARE shared.
 * The compare table is not here either (AIHOST-6).
 */
object GtAiHost {
    private val log = gtLogger("GtAiHost")
    private val main = MainScope()

    const val AI_REACH_FACTOR = 3.0   // RouteModule.kt AI_REACH_FACTOR

    // ---- THE HOST SEAMS. Each host installs these; the defaults are the do-nothing answers, named. ----
    /** The light queries (the plan's selection and checks, the planning area's feature count). Android: its
     *  spatial database. iPad: the map's own connection pair, which is NOT guarded for concurrent use -- so
     *  [selOnMain] = true runs them on the main thread, as the iPad has done since TRAILTABLE-2026-11-24. */
    var selDb: () -> SQLiteConnection? = { null }
    var selOnMain: Boolean = false
    /** AITRAILSOFF-2026-12-02: the host's Trails switch (the FILTER's own). */
    var trailsShow: (Boolean) -> Unit = { _ -> }
    /** Android's layersNow()[0] == 0 (DS_OFF): the whole Trails layer switched off. */
    var trailsLayerOff: () -> Boolean = { false }
    /** Android's portrait lock for the guided flow (WELCOME on, NONE off). The iPad has none. */
    var lockPortrait: (Boolean) -> Unit = { _ -> }
    /** Open the FILTER panel (Android and iPad: GtOpenModule.req = "filter"). */
    var openFilter: () -> Unit = { GtOpenModule.req.value = "filter" }

    // ---- STATE, moved from RouteModule (Android keeps its names as delegating getters) ----
    val feas = mutableStateOf<Engine.PinFeasibility?>(null)   // null = not assessed yet (CODE RULE 1, the planner's)
    val askWarn = mutableStateOf("")            // AIPERIMCOUNT-2026-11-11 v6: the poor-area pop-up ("" = none)
    val notice = mutableStateOf("")            // "" = none (CODE RULE 1)
    val noticeFilter = mutableStateOf(false)   // AIFAIL-2026-11-03: OPEN FILTER beside OK
    val noticeAllLand = mutableStateOf(false)  // AIFAIL-2026-11-03 v4: SHOW ALL LAND AND SEARCH AGAIN
    val selection = mutableStateOf("")         // AIFAIL-2026-11-03 v5: the plan's trails selected / left out
    val trailheadOk = mutableStateOf(true)     // AIFAILCHECK-2026-11-03: false = the search may not start
    val aiMapView = mutableStateOf(false)      // AIGREEN-2026-12-02: the full-auto map view is up
    val aiFoundNote = mutableStateOf("")       // AIGREEN-2026-12-02: rides found, waiting for CONTINUE TO COMPARE
    private var searchAfterConnected = false
    private var aiTrailsHidden = false
    // AIPINWAIT-2026-11-11 (Fred 01:29): ONE network build at a time. Read and written on the main thread only.
    private var checking = false
    private var checkAgain = false
    private var feasSeq = 0
    private var assessSeq = 0

    /** Both hosts call this once: the shared flow's seams point at the shared bodies. */
    fun install() {
        F.runAssess = { runAssess() }
        F.pinReset = { pinReset() }
        F.aiCancel = { aiCancel() }
        F.pinBusy = { checking }
        F.pinFeas = { feas.value }
        F.selectionNow = { selection.value }
        F.showNotice = { t, f, a -> notice.value = t; noticeFilter.value = f; noticeAllLand.value = a }
        F.refreshSelection = { refreshSelection() }
    }

    private fun req(pins: List<Pair<Double, Double>> = emptyList()) = Engine.Request(
        anchorLat = F.pinTrailLat.value, anchorLon = F.pinTrailLon.value, name = F.pinRideName.value,
        milesLow = F.miLow.intValue.toDouble(), milesHigh = F.miHigh.intValue.toDouble(),
        mphLow = F.mphLow.intValue.toDouble(), mphHigh = F.mphHigh.intValue.toDouble(), includePoints = pins)

    private fun shape(): Engine.RouteShape =
        if (F.pinIsLoop.value == false) Engine.RouteShape.PointToPoint(F.pinEndLat.value, F.pinEndLon.value)
        else Engine.RouteShape.Loop

    // ---------------------------------------------------------------- launch / start / leave
    /** RouteModule.aiLaunch: the ADD ROUTE row raises the launch panel and stops. */
    fun aiLaunch() {
        F.filterPeek.value = false   // AIFAIL-2026-11-03 v3
        if (GtRouteLaunch.routeMode.value) return
        F.step.intValue = F.STEP_LAUNCH
    }

    /** RouteModule.startAi: an open compare set first, always; else the build starts at 1/6. Nothing is deleted. */
    fun startAi() {
        F.filterPeek.value = false
        if (GtRouteLaunch.routeMode.value) return
        if (F.hasOpenBatch()) { F.step.intValue = F.STEP_NONE; F.openCompare(); return }
        F.aiProgress.value = ""
        F.aiBusy.value = false
        clearPins()
        GtRouteLaunch.routeMethod.intValue = com.geeksville.mesh.convoy.ROUTE_METHOD_SUGGEST
        GtRouteLaunch.addPointMode.value = false   // taps are pins, never vertices
        GtRouteLaunch.routeEntryNonce.intValue++
        GtRouteLaunch.routeMode.value = true       // the planner's outer gate
        GtRouteLaunch.js("window.__routeMode=true;setRouteMode(true)")
        GtRouteLaunch.layersOnForAi()              // GTAI4-2026-10-23: trails on for the AI build
        F.step.intValue = F.STEP_WELCOME
    }

    /** RouteModule.clearPins (+ the map view's end). */
    fun clearPins() {
        F.clearPins()
        feas.value = null
        endMapView()
    }

    /** The planner's pinReset (Start over): back to the trailhead step. */
    fun pinReset() {
        F.filterPeek.value = false
        clearPins()
        F.step.intValue = F.STEP_TRAILHEAD
    }

    /** The planner's aiCancelBuild: leave the AI flow completely. Nothing on disk is touched. */
    fun aiCancel() {
        F.filterPeek.value = false
        clearPins()
        F.step.intValue = F.STEP_NONE
        F.aiBusy.value = false
        GtRouteLaunch.routeMode.value = false
        GtRouteLaunch.addPointMode.value = false
        GtRouteLaunch.routeMethod.intValue = com.geeksville.mesh.convoy.ROUTE_METHOD_P2P
        GtRouteLaunch.js("window.__pinSelect=false;showAimRing(false);clearPins();window.__routeMode=false;setRouteMode(false)")
    }

    /** AIAREA-2026-12-02 (Fred 10:03, 10:06): the planning area and the green trails -- FULL AUTO only, after YES to
     *  the loop question: SUMMARY and the search with no pins. */
    fun aiAreaShown(): Boolean {
        val st = F.step.intValue
        if (F.pinTrailLat.value == 0.0 && F.pinTrailLon.value == 0.0) return false
        if (F.pinIsLoop.value != true) return false
        return (st == F.STEP_SUMMARY || st == F.STEP_SEARCH) && F.pinPoints.value.isEmpty()
    }

    /** AIGREEN / AITRAILSOFF-2026-12-02: the map view ends; the Trails it turned off come back on. */
    fun endMapView() {
        aiMapView.value = false; aiFoundNote.value = ""; searchAfterConnected = false
        if (aiTrailsHidden) { aiTrailsHidden = false; trailsShow(true) }
    }

    /** AIGREEN-2026-12-02: the AI flow ends and the compare table takes over. */
    fun continueToCompare() {
        F.step.intValue = F.STEP_NONE
        GtRouteLaunch.routeMode.value = false
        GtRouteLaunch.routeMethod.intValue = com.geeksville.mesh.convoy.ROUTE_METHOD_P2P
        GtRouteLaunch.js("window.__pinSelect=false;showAimRing(false);clearPins()")
        clearPins()
        F.openCompare()
    }

    // ---------------------------------------------------------------- the search's start and finish
    /** The prologue of FIND MY RIDES (RouteModule.findRides / GtAiFlow.runSearch). false = do not start now. */
    fun searchMayStart(): Boolean {
        if (aiAreaShown()) {   // AIGREEN-2026-12-02: full auto -> the map view
            aiMapView.value = true
            if (!aiTrailsHidden) { aiTrailsHidden = true; trailsShow(false) }   // AITRAILSOFF-2026-12-02 (Fred 10:58)
        }
        if (checking) {   // AIPINWAIT-2026-11-11: not while a pin check / the green trails build their network
            if (aiAreaShown()) { searchAfterConnected = true; return false }   // AIGREEN: it starts by itself
            GtRouteLaunch.toast("Checking your last pin -- one moment, then press again.")
            return false
        }
        return true
    }

    /** The search's finish, both copies: the map view's RIDES READY, the compare table, or back to the
     *  summary with the reason (AIFAIL-2026-11-03 / AIFEWFEAT / AIFAILNOTICE / AIFAILSHORT, Android's words). */
    fun searchDone(made: Int, low: Int, err: String, summary: String, mLo: Int, mHi: Int, pins: List<Pair<Double, Double>>) {
        F.aiBusy.value = false
        if (made > 0 && F.hasOpenBatch()) {
            if (low < mLo) GtRouteLaunch.toast("No $mLo-$mHi mile rides from this trailhead — showing rides from $low miles.")   // AIFLOOR10
            if (aiMapView.value) aiFoundNote.value = (if (made == 1) "1 ride found" else "$made rides found") +
                (if (low < mLo) " (from $low miles)" else "")
            else continueToCompare()
            return
        }
        endMapView()   // AIGREEN: a failed search goes back to the summary and its notice, as before
        F.step.intValue = F.STEP_SUMMARY
        val tf = com.grouptrack.shared.filter.TrailFilterState
        val allLand = tf.land != "PUBLIC" && tf.land != "PRIVATE" && tf.restricted
        val fst = Engine.lastStats
        val fewFeatures = err.isEmpty() && pins.isEmpty() &&
            (fst.stop.startsWith("no features") || fst.stop.contains("features here, but no ride"))
        val nf = if (fst.features < 0) 0 else fst.features
        val tmi = fst.trailMiles
        val lmi = fst.longestMiles
        val here = (if (nf == 1) "1 feature" else "$nf features") +
            (if (tmi >= 0.0) " on " + GtJava.round(tmi) + " miles of connected trail" else "") + " from this trailhead." +
            (if (lmi > 0.0 && lmi < mLo) " The longest ride here is about " + GtJava.round(lmi) + " miles." else "")
        notice.value = (if (err.isNotEmpty()) err + "\n\n"
            else if (fewFeatures || fst.features >= 0) "Not a good area for a $mLo-$mHi mile ride: " + here + "\n\n"
            else "No rides could be built from that trailhead and distance.\n\n") +
            (if (!allLand) "Some land types are hidden. Turn on Public, Private and Restricted in FILTER and search again: " +
                "every trail is then searched, and the map shows which parts cross private land and which are closed to " +
                "motor vehicles.\n\n" else "") +
            "With so few features and trail connections, the manual route planner is the better choice here. Or START OVER: " +
            "pick a trailhead with more connected trails inside the orange rectangle, or drop pins along connected trails.\n\n" +
            "What was searched:\n" + summary.ifEmpty { "(not recorded)" } +
            (if (selection.value.isNotEmpty()) "\n\nTrails in this search:\n" + selection.value else "") +
            (if (!allLand) "\n\nSHOW ALL LAND AND SEARCH AGAIN does that in one tap. " else "\n\n") +
            "OPEN FILTER to see or change the trail selection, then BACK TO THE PLAN to search again. " +
            "To report it, tap ISSUE: the report carries this search and its recipe."
        noticeFilter.value = true
        noticeAllLand.value = !allLand
    }

    /** AIFAIL-2026-11-03 v4 (Fred 06:52): one tap -- Public, Private and Restricted on, the map redrawn, the same search again. */
    fun showAllLandAndSearch() {
        val f = com.grouptrack.shared.filter.TrailFilterState
        f.setLand("ALL"); f.setRestricted(true)
        F.filterChanged()
        notice.value = ""; noticeFilter.value = false; noticeAllLand.value = false
        log.i { "AIFAIL: all land on, searching again -- ${f.whereOrEmpty()}" }
        F.findRides()
    }

    // ---------------------------------------------------------------- the pin check, the green trails, the plan's checks
    /** The planner's gpRunAssess: is every pin reachable, and what does the ride come to? (RouteModule.runAssess) */
    fun runAssess() {
        if (F.pinTrailLat.value == 0.0 && F.pinTrailLon.value == 0.0) { feas.value = null; return }
        val pts = F.pinPoints.value
        val r = req(); val sh = shape()
        if (checking) { checkAgain = true; return }   // AIPINWAIT-2026-11-11: runs when the check in progress finishes
        checking = true
        assessSeq += 1
        val seq = assessSeq
        main.launch {
            val res = withContext(Dispatchers.Default) {
                try { F.dbConn()?.let { db -> Engine.assess(db, r, pts, sh) } }
                catch (e: Throwable) { log.e { "assess failed: " + e.message }; null }
            }
            checking = false
            if (checkAgain) { checkAgain = false; main.launch { runAssess() } }
            if (res != null && seq >= feasSeq) {
                feasSeq = seq
                feas.value = res
                if (F.pinPoints.value.isNotEmpty()) {
                    // PININDEX-2026-10-28: assess numbers the trailhead 0 and the pins 1..n -- the newest pin is pinPoints.size.
                    val last = F.pinPoints.value.size
                    val noRoute = res.unreachable.contains(last) || res.onFragment.contains(last)
                    if (noRoute) {
                        F.pinPoints.value = F.pinPoints.value.dropLast(1)
                        F.pinNotice.value = "No route to this pin."
                    } else if (res.overMiles > 0.0) {
                        F.pinPoints.value = F.pinPoints.value.dropLast(1)
                        F.pinNotice.value = "That pin puts the ride past your distance."
                    }
                }
            }
        }
    }

    /** AICONNECTED-2026-11-11 / AIAREA / AIGREEN-2026-12-02: the trails connected to the trailhead, in green -- one build at a
     *  time; a FIND MY RIDES pressed meanwhile starts when it is drawn. (RouteModule.showConnected) */
    fun showConnected() {
        if (F.pinTrailLat.value == 0.0 && F.pinTrailLon.value == 0.0) return
        if (checking) return
        checking = true
        val r = req(); val sh = shape()
        main.launch {
            val json = withContext(Dispatchers.Default) {
                val sb = StringBuilder("[")
                try {
                    F.dbConn()?.let { db ->
                        for (ln in Engine.connectedLines(db, r, sh)) {
                            if (ln.size < 2) continue
                            if (sb.length > 1) sb.append(',')
                            sb.append('[')
                            for ((pi, p) in ln.withIndex()) {
                                if (pi > 0) sb.append(',')
                                sb.append('[').append(GtFmt.f(p[0], 5)).append(',').append(GtFmt.f(p[1], 5)).append(']')
                            }
                            sb.append(']')
                        }
                    }
                } catch (e: Throwable) { log.e { "AICONNECTED-2026-11-11: failed: " + e.message } }
                sb.append(']').toString()
            }
            checking = false
            if (checkAgain) { checkAgain = false; main.launch { runAssess() } }
            if (aiAreaShown()) GtRouteLaunch.js("if (window.showConnected) showConnected('" + json + "')")
            if (searchAfterConnected) { searchAfterConnected = false; if (F.step.intValue == F.STEP_SUMMARY) F.findRides() }
        }
    }

    private class Sel(val text: String, val table: Engine.SelTable, val checks: String, val ok: Boolean)

    /** AIFAIL-2026-11-03 v5 / AIFAILCHECK-2026-11-03: the plan's trails selected / left out, its table, and the CHECKS
     *  BEFORE THE SEARCH (RouteModule.refreshSelection). AICHECKNONET-2026-11-10: no network is built here. */
    fun refreshSelection() {
        val r = req(F.pinPoints.value)
        F.checks.value = "CHECKS BEFORE THE SEARCH\nchecking…"; trailheadOk.value = true
        val work: () -> Sel? = {
            val db = selDb()
            if (db == null) null else {
                val text = try { Engine.selectionBreakdown(db, r) } catch (e: Throwable) { "" }
                val table = try { Engine.selectionTable(db, r) } catch (e: Throwable) { Engine.SelTable() }
                try {
                    val near = Engine.nearestShownTrailMeters(db, r.anchorLat, r.anchorLon)
                    val c1 = if (near != null) "✓ Trailhead is ${GtFmt.f(near, 0)} m from a trail you are showing" else {
                        val hid = Engine.nearestShownTrailMeters(db, r.anchorLat, r.anchorLon, Engine.TRAILHEAD_CHECK_M, "")
                        "✗ No trail you are showing is within 1/2 mile of the trailhead -- " +
                            (if (hid != null) "a trail FILTER is hiding is ${GtFmt.f(hid, 0)} m away (SEE / CHANGE FILTER)" else "START OVER with another trailhead")
                    }
                    Sel(text, table, "CHECKS BEFORE THE SEARCH\n$c1", near != null)
                } catch (e: Throwable) { log.w { "AIFAILCHECK: ${e.message}" }; Sel(text, table, "", true) }
            }
        }
        main.launch {
            val s = if (selOnMain) work() else withContext(Dispatchers.Default) { work() }
            if (s == null) { selection.value = ""; F.selTable.value = Engine.SelTable(); F.checks.value = ""; return@launch }
            selection.value = s.text
            F.selTable.value = s.table
            F.checks.value = s.checks
            trailheadOk.value = s.ok
        }
    }

    /** AIPERIMETER / AIPERIMCOUNT-2026-11-11: the planning area's named features and how far out they reach -- one query,
     *  the search's own feature rule (no network). null = could not count. */
    private fun featureCount(la: Double, nb: Double, sb: Double, eb: Double, wb: Double, lo: Double): Pair<Int, Double>? {
        val db = selDb() ?: return null
        val kx = 69.0 * GtMath.cos(GtJava.toRadians(la))
        return try {
            val st = db.prepare("SELECT lat, lon FROM reference_points WHERE name IS NOT NULL AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ? " +
                "AND COALESCE(fclass, 'other') NOT IN ('county','city','town','tree','village','locality','hamlet','suburb','farm')")
            try {
                listOf(sb.toString(), nb.toString(), wb.toString(), eb.toString()).forEachIndexed { i, a -> st.bindText(i + 1, a) }
                var c = 0; var far = 0.0
                while (st.step()) {
                    c++
                    val dy = (st.getDouble(0) - la) * 69.0; val dx = (st.getDouble(1) - lo) * kx
                    far = maxOf(far, kotlin.math.sqrt(dx * dx + dy * dy))
                }
                c to far
            } finally { st.close() }
        } catch (e: Throwable) { log.e { "AIPERIMCOUNT-2026-11-11: count failed: " + e.message }; null }
    }

    /** The perimeter effect's body (RouteModule GtRouteHost, AIPERIMETER / AIPERIMCOUNT / AIAREA). */
    internal suspend fun perimeter() {
        val st = F.step.intValue
        val la = F.pinTrailLat.value; val lo = F.pinTrailLon.value
        val show = aiAreaShown()
        val evalAsk = st == F.STEP_ASK && F.pinIsLoop.value == true && !(la == 0.0 && lo == 0.0)
        if (!show && !evalAsk) { GtRouteLaunch.js("if (window.clearPerimeter) clearPerimeter();"); return }
        val rMi = F.miHigh.intValue.toDouble() / 3.0
        val dLat = rMi / 69.0
        val dLon = rMi / (69.0 * maxOf(0.2, GtMath.cos(GtJava.toRadians(la))))
        val nb = la + dLat; val sb = la - dLat; val eb = lo + dLon; val wb = lo - dLon
        val fr = (if (selOnMain) featureCount(la, nb, sb, eb, wb, lo)
            else withContext(Dispatchers.Default) { featureCount(la, nb, sb, eb, wb, lo) }) ?: (-1 to 0.0)
        val nf = fr.first; val farMi = fr.second
        val mLoAsk = F.miLow.intValue
        log.i { "AIPERIMCOUNT-2026-11-11: " + nf + " feature(s) in the planning perimeter, the farthest " +
            GtFmt.f(farMi, 1) + " mi from the trailhead (minimum asked " + mLoAsk + " mi)" }
        if (st == F.STEP_ASK && nf >= 0) {   // AIPERIMCOUNT-2026-11-11 v5 (Fred 09:10): decided on REACH
            val nfs = "approximately " + nf + (if (nf == 1) " feature" else " features") +
                (if (nf > 0) ", the farthest about " + GtJava.round(farMi) + " miles from the trailhead" else "")
            val goodAi = nf > 0 && farMi * AI_REACH_FACTOR >= mLoAsk
            F.pinNotice.value = if (goodAi) "This area contains " + nfs +
                    " and is a good candidate for the AI build. Answer NO and the ride is designed for you, or drop pins to steer it."
                else "This area is not a good candidate for AI route planning because of the lack of connected trails and features " +
                    "(" + nfs + ")." + (if (mLoAsk > F.AI_RETRY_FLOOR) " The minimum ride distance has been lowered from " + mLoAsk + " to " +
                    F.AI_RETRY_FLOOR + " miles so the planner builds what this network can carry." else "") +
                    " We suggest you add pins: each adds a feature and the trails it is on, to extend the ride network. " +
                    "Pins can only be dropped on trails connected to this trailhead's trail network: a pin with no route to connect it is not accepted."
            askWarn.value = if (goodAi) "" else F.pinNotice.value   // AIPERIMCOUNT-2026-11-11 v6: the pop-up
            if (!goodAi && mLoAsk > F.AI_RETRY_FLOOR) {   // v11 (Fred 09:34): a poor area lowers the minimum NOW
                F.miLow.intValue = F.AI_RETRY_FLOOR
                log.i { "AIPERIMCOUNT-2026-11-11: poor area -- minimum lowered from " + mLoAsk + " to " + F.AI_RETRY_FLOOR + " mi" }
            }
        }
        if (show) GtRouteLaunch.js("if (window.showPerimeter) showPerimeter(" + GtFmt.f(nb, 6) + "," + GtFmt.f(sb, 6) + "," +
            GtFmt.f(eb, 6) + "," + GtFmt.f(wb, 6) + "," + nf + ");")
        else GtRouteLaunch.js("if (window.clearPerimeter) clearPerimeter();")   // ASK evaluates, draws nothing
    }
}

/**
 * AIHOST-2026-12-02: THE AI FLOW ON THE MAP -- the effects, the screens, the pop-up and the notice, ONE COPY.
 * RouteModule.GtRouteHost's AI parts, moved unchanged. Each host passes only what is its own:
 * [help] -- its HELP control ([onPanel] = the step screen's colour); [search] -- its map search for the trailhead step;
 * [backHandler] -- Android's BackHandler (the iPad has no back).
 */
@Composable
fun GtAiLayer(
    help: @Composable (id: String, onPanel: Boolean) -> Unit,
    search: GtSearchBridge,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit,
) {
    val H = GtAiHost
    val step = F.step.intValue

    // ── the AI flow's map effects (the planner's LaunchedEffect(pinStep) / LaunchedEffect(pinPoints)) ──
    LaunchedEffect(step) {
        if (step == F.STEP_LAUNCH) { H.startAi(); return@LaunchedEffect }   // AILAUNCH: the existing eval, after the launch panel
        val on = step == F.STEP_TRAILHEAD || step == F.STEP_ENDPOINT || step == F.STEP_INCLUDE
        GtRouteLaunch.js("window.__pinSelect=" + on + ";")
        if (step == F.STEP_WELCOME) H.lockPortrait(true)
        GtRouteLaunch.js("showAimRing(" + (step == F.STEP_TRAILHEAD) + ")")
        if (step == F.STEP_TRAILHEAD) GtRouteLaunch.layersOnForAi()   // GTAI4B: Trails and Waypoints stay on through the build
        if (step == F.STEP_NONE) H.lockPortrait(false)
    }
    LaunchedEffect(F.pinPoints.value) {
        val json = F.pinPoints.value.joinToString(",", "[", "]") { "[" + GtFmt.f(it.first, 6) + "," + GtFmt.f(it.second, 6) + "]" }
        GtRouteLaunch.js("renderPins('" + json + "')")
    }
    // AICONNECTED / AIAREA / AIGREEN: keyed on WHETHER the area is shown, not the step
    LaunchedEffect(H.aiAreaShown(), F.pinTrailLat.value, F.pinTrailLon.value, F.miHigh.intValue, F.pinIsLoop.value) {
        if (H.aiAreaShown()) H.showConnected() else GtRouteLaunch.js("if (window.clearConnected) clearConnected();")
    }
    LaunchedEffect(step, F.pinTrailLat.value, F.pinTrailLon.value, F.miHigh.intValue, F.pinIsLoop.value, F.pinPoints.value) {
        H.perimeter()
    }

    // ── the AI flow's screens: overview + distance, the guided steps with the mileage HUD, the summary, the map view ──
    if (step != F.STEP_NONE) {
        backHandler(true) { GtRouteLaunch.toast("Use Cancel build to leave AI route design.") }
        Box(Modifier.fillMaxSize()) {
            if (step == F.STEP_LAUNCH) {
                GtAiLaunchPanel(
                    onCancel = { H.aiCancel() },
                    help = { help("route.ai", false) },
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth(0.94f).fillMaxHeight(0.55f)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                )
            } else if (step == F.STEP_WELCOME || step == F.STEP_DISTANCE) {
                GtAiStepPanel(
                    isOverview = step == F.STEP_WELCOME,
                    stepLabel = if (step == F.STEP_WELCOME) "1 / 6" else "2 / 6",
                    dontShowAgain = F.skipOverview.value,
                    onDontShowAgain = { F.skipOverview.value = it },
                    miLow = F.miLow.intValue, miHigh = F.miHigh.intValue,
                    mphLow = F.mphLow.intValue, mphHigh = F.mphHigh.intValue,
                    onMiles = { lo, hi -> F.miLow.intValue = lo; F.miHigh.intValue = hi },
                    onSpeed = { lo, hi -> F.mphLow.intValue = lo; F.mphHigh.intValue = hi },
                    hoursText = F.hoursText(),
                    help = { help("route.ai", false) },
                    onCancel = { H.aiCancel() },
                    onContinue = {
                        if (step == F.STEP_WELCOME) F.step.intValue = F.STEP_DISTANCE
                        else { F.pinRideName.value = ""; F.aiProgress.value = ""; H.pinReset() }
                    },
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth(0.94f).fillMaxHeight(0.55f)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                )
            } else {
                val miLo = F.miLow.intValue; val miHi = F.miHigh.intValue
                val pts = F.pinPoints.value
                // AIFAIL-2026-11-03 v5: counted again when the start, distance or FILTER changes
                val selKey = "" + F.pinTrailLat.value + "," + F.pinTrailLon.value + "," + miLo + "," + miHi + "," +
                    com.grouptrack.shared.filter.TrailFilterState.whereOrEmpty() + F.filterPeek.value
                LaunchedEffect(selKey, step) { if (step >= F.STEP_SUMMARY) H.refreshSelection() }
                val summary = F.summaryText()
                val steps = F.guidedSteps()
                val actions = F.guidedActions()
                if (step == F.STEP_ENDPOINT || step == F.STEP_INCLUDE) {
                    val f = H.feas.value
                    val problem = when {
                        f == null -> ""
                        f.onFragment.any { it in 1..pts.size } -> "One place sits on a trail that does not join the rest of the network."
                        f.unreachable.any { it in 1..pts.size } -> "One place is too far from any trail to reach."
                        else -> ""
                    }
                    com.geeksville.mesh.convoy.ConvoyPinMileageHud(
                        floorMiles = f?.totalMiles ?: 0.0,
                        overMiles = f?.overMiles ?: 0.0,
                        underMiles = f?.underMiles ?: 0.0,
                        floorBand = miLo,
                        ceiling = miHi,
                        problem = problem,
                        busy = f == null,
                        onCeilingChange = { d ->
                            F.miHigh.intValue = (F.miHigh.intValue + d).coerceIn(F.miLow.intValue + 5, 200)
                            H.runAssess()
                        },
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 110.dp)
                    )
                }
                if (step < F.STEP_SUMMARY) {
                    GtAiStepScreen(
                        help = { help("route.ai", true) },
                        steps = steps,
                        onStartOver = { H.pinReset() },
                        onCancelBuild = { H.aiCancel() },
                        actions = actions,
                        notice = F.pinNotice.value,
                        // GTAI5B / 5D / 5E: the trailhead SEARCH, a twistie inside "Select your trailhead"
                        header = {
                            if (step == F.STEP_TRAILHEAD) {
                                val searchOpen = remember { mutableStateOf(false) }
                                val sc = GtScheme.current.value
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().clickable { searchOpen.value = !searchOpen.value }
                                        .padding(vertical = 8.dp)
                                ) {
                                    Text(if (searchOpen.value) "▾" else "▸", color = sc.panelText, fontSize = 16.sp,
                                        modifier = Modifier.padding(end = 8.dp))
                                    Text("SEARCH — find your area", color = sc.panelText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                                if (searchOpen.value) GtSearchBody(search, close = { searchOpen.value = false }, autoFocus = false)
                            }
                        },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                } else if (H.aiMapView.value) {
                    // AIGREEN-2026-12-02 (Fred 10:40-10:41): THE MAP, with the shared bar
                    val found = H.aiFoundNote.value
                    GtAiMapBar(
                        working = found.isEmpty(),
                        status = if (found.isNotEmpty()) found
                            else if (step == F.STEP_SUMMARY) "Working out the trails reachable from the trailhead…"
                            else F.aiProgress.value,
                        onContinue = { H.continueToCompare() },
                        onCancelBuild = { if (!F.aiBusy.value) H.aiCancel() },
                        cancelEnabled = found.isEmpty() && !F.aiBusy.value,
                        help = { help("route.ai", false) },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                } else if (F.filterPeek.value) {
                    // AIFAIL-2026-11-03 v3: FILTER is open over the map -- the plan waits
                    GtButton("BACK TO THE PLAN", { F.filterPeek.value = false },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp))
                } else {
                    GtGuidedSummaryPanel(
                        help = { help("route.ai", false) },
                        title = F.pinRideName.value,
                        body = summary,
                        onFilter = { F.filterPeek.value = true; H.openFilter() },
                        details = { com.geeksville.mesh.convoy.GtTrailTable(F.selTable.value) },
                        working = step == F.STEP_SEARCH,
                        progress = F.aiProgress.value,
                        // AIFAILCHECK-2026-11-03 (Fred 07:16): no search from a trailhead with no shown trail within 1/2 mile
                        onProceed = { if (!F.aiBusy.value) {
                            if (H.trailheadOk.value) actions.firstOrNull()?.second?.invoke()
                            else { H.noticeFilter.value = true; H.noticeAllLand.value = false
                                H.notice.value = F.checks.value + "\n\nThe search cannot start: the trailhead must be within 1/2 mile of a trail you " +
                                    "are showing. OPEN FILTER to show more trails, or START OVER with another trailhead." }
                        } },
                        onStartOver = { if (!F.aiBusy.value) H.pinReset() },
                        onCancelBuild = { if (!F.aiBusy.value) H.aiCancel() }
                    )
                }
            }
        }
    }

    // AIPERIMCOUNT-2026-11-11 v6 (Fred 09:19): the poor-area pop-up -- no tap-outside dismiss
    if (H.askWarn.value.isNotEmpty() && step == F.STEP_ASK) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Not a good candidate for AI route planning") },
            text = { Text(H.askWarn.value) },
            confirmButton = {
                TextButton(onClick = { H.askWarn.value = ""; F.pinNotice.value = ""; F.step.intValue = F.STEP_INCLUDE }) {
                    Text("YES — I'LL DROP PINS (RECOMMENDED)")
                }
            },
            dismissButton = {
                TextButton(onClick = { H.askWarn.value = ""; F.pinNotice.value = ""; F.pinPoints.value = emptyList(); F.step.intValue = F.STEP_SUMMARY }) {
                    Text("NO — DESIGN IT FOR ME")
                }
            }
        )
    }

    // ── the notice (a failed AI build: OPEN FILTER beside OK; SHOW ALL LAND AND SEARCH AGAIN) ──
    if (H.notice.value.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { H.notice.value = ""; H.noticeFilter.value = false },
            title = { GtDialogHead("Route", "route", { H.notice.value = ""; H.noticeFilter.value = false }) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(H.notice.value) } },
            confirmButton = {
                Row {
                    if (H.noticeAllLand.value) TextButton(onClick = { H.showAllLandAndSearch() }) { Text("SHOW ALL LAND AND SEARCH AGAIN") }
                    TextButton(onClick = { H.notice.value = ""; H.noticeFilter.value = false; H.noticeAllLand.value = false }) { Text("OK") }
                }
            },
            dismissButton = { if (H.noticeFilter.value) TextButton(onClick = {
                H.notice.value = ""; H.noticeFilter.value = false; H.noticeAllLand.value = false
                F.filterPeek.value = true; H.openFilter() }) { Text("OPEN FILTER") } },
        )
    }
}
