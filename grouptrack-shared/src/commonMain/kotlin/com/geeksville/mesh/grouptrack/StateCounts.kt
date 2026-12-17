package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.HomeStateImportController
import com.grouptrack.shared.text.GtFmt
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray   // CTRLSEAMS-2026-11-30: records are kotlinx JsonObject now
import com.geeksville.mesh.convoy.has
import com.geeksville.mesh.convoy.length
import com.geeksville.mesh.convoy.optInt
import com.geeksville.mesh.convoy.optJSONArray
import com.geeksville.mesh.convoy.optJSONObject
import com.geeksville.mesh.convoy.optString

/**
 * AREASKIP-2026-10-24 (Fred 12:39): Map > IMPORT MAP FEATURES > Display trail, waypoint counts by state.
 * ON THIS TABLET NOW: live counts. BY STATE: every completed import JSON -- whole state or area, its date, the trails each source
 * added and the points added. Trails and points carry no state on the tablet, so the import records are where "by state" lives.
 * A trail on a state line is in the import that brought it first (the hash dedup); later imports count it as a duplicate.
 */
object GtStateCounts {
    /** [points] -1 = not recorded (imports before 10-24). */
    class Source(val name: String, val trails: Int, val points: Int)
    /** COUNTSALL-2026-12-17: [stopped] = "" when the import finished, else where it stopped ("stopped at Classify trails"). */
    class Import(val whole: Boolean, val date: String, val states: List<String>, val sources: List<Source>, val stopped: String)
    /** COUNTSALL-2026-12-17: [trails]/[points] = the state's TOTAL over all its imports (points -1 = none recorded). */
    class StateRow(val name: String, val imports: List<Import>, val trails: Int, val points: Int)
    /** -1 = could not be read. */
    class Totals(val trails: Int, val privateTrails: Int, val waypoints: Int, val points: Int)

    /** STATECOUNTS-2026-12-01: the four counts through the shared reader (GtRead.stateTotals -- the same SQL), from the platform's database. */
    fun totals(): Totals = GtMapHost.stateTotals().let { v -> Totals(v.getOrElse(0) { -1 }, v.getOrElse(1) { -1 }, v.getOrElse(2) { -1 }, v.getOrElse(3) { -1 }) }

    private fun names(a: JsonArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }

    fun byState(): List<StateRow> {
        val map = LinkedHashMap<String, MutableList<Import>>()
        for (m in HomeStateImportController.importRecords(Unit).sortedByDescending { it.optString("started_at", "") }) {
            // COUNTSALL-2026-12-17 (Fred 14:55): every record, finished or not -- a run that added its trails and then stopped
            // at classification still added them. [stopped] says where an unfinished one stopped.
            val ps = m.optString("process_state")
            var stopped = ""
            if (ps != "completed") {
                val all = m.optJSONArray("sources")
                var at = ""
                if (all != null) for (i in 0 until all.length()) {
                    val o = all.optJSONObject(i) ?: continue
                    val st = o.optString("status")
                    if (st == "failed" || st == "in_progress") { at = o.optString("name"); break }
                }
                stopped = (if (ps == "failed") "stopped" else "did not finish") + (if (at.isNotEmpty()) " at " + at else "")
            }
            val area = m.optJSONObject("area") ?: continue
            val whole = area.optString("type") == "state"
            val srcs = m.optJSONArray("sources") ?: continue
            val osm = LinkedHashMap<String, Source>()   // state name -> its Open Source Maps row
            val shared = ArrayList<Source>()             // catalog sources: the whole box
            for (i in 0 until srcs.length()) {
                val o = srcs.optJSONObject(i) ?: continue
                if (o.optString("status") != "completed" || o.optString("id").startsWith("_")) continue   // stages: _classify, _ridertrails
                val adds = o.optInt("adds", -1).let { if (it >= 0) it else o.optInt("imported", 0) }
                val src = Source(o.optString("name"), adds, o.optInt("points", -1))
                if (o.has("slug")) osm[o.optString("name").removeSuffix(" Open Source Maps")] = src else shared.add(src)
            }
            val states = if (whole) listOf(area.optString("state")) else osm.keys.toList().ifEmpty { names(area.optJSONArray("states")) }
            val date = HomeStateImportController.manifestDate(m)
            for (n in states) map.getOrPut(n) { ArrayList() }.add(Import(whole, date, states, listOfNotNull(osm[n]) + shared, stopped))
        }
        // COUNTSALL-2026-12-17: sorted by state; each state's total = the sum of every import's added trails (and points).
        return map.entries.sortedBy { it.key }.map { e ->
            val srcs = e.value.flatMap { it.sources }
            val pts = srcs.filter { it.points >= 0 }
            StateRow(e.key, e.value, srcs.sumOf { maxOf(it.trails, 0) }, if (pts.isEmpty()) -1 else pts.sumOf { it.points })
        }
    }

    fun n(v: Int): String = if (v < 0) "\u2014" else GtFmt.d(v)   // STATECOUNTS-2026-12-01: the JVM-only thousands format replaced
}

@Composable
fun GtStateCountsScreen(onClose: () -> Unit) {
    var loaded by remember { mutableStateOf(false) }
    var totals by remember { mutableStateOf(GtStateCounts.Totals(-1, -1, -1, -1)) }
    var rows by remember { mutableStateOf(emptyList<GtStateCounts.StateRow>()) }
    LaunchedEffect(Unit) {
        withContext(GtMapHost.io()) { totals = GtStateCounts.totals(); rows = GtStateCounts.byState() }   // STATECOUNTS-2026-12-01
        loaded = true
    }
    // COUNTSLAYER-2026-12-17 (row 37): in its own Dialog, as GtRouteClearScreen -- inline it drew under the iPad map buttons.
    androidx.compose.ui.window.Dialog(onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
    GtScreenFrame("Display trail, waypoint counts by state", "map.imported", onClose) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!loaded) { Text("Reading\u2026", color = Gt.text, fontSize = 14.sp); return@Column }
            Text("ON THIS TABLET NOW", color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("Trails: " + GtStateCounts.n(totals.trails) + "  (" + GtStateCounts.n(totals.privateTrails) + " on private land)", color = Gt.text, fontSize = 14.sp)
            Text("Your waypoints: " + GtStateCounts.n(totals.waypoints), color = Gt.text, fontSize = 14.sp)
            Text("Map points (towns, peaks, places): " + GtStateCounts.n(totals.points), color = Gt.text, fontSize = 14.sp)
            Text("BY STATE \u2014 what each import added", color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 10.dp))
            Text("A trail on a state line is counted once, in the import that brought it first.", color = Gt.text, fontSize = 12.sp)
            if (rows.isEmpty()) Text("No imports on this tablet yet.", color = Gt.text, fontSize = 14.sp)
            rows.forEach { r ->
                Text(r.name, color = Gt.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
                // COUNTSALL-2026-12-17: the state's total over every import
                Text("Total: " + GtStateCounts.n(r.trails) + " trails" + (if (r.points >= 0) "  \u00b7  " + GtStateCounts.n(r.points) + " points" else ""),
                    color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                r.imports.forEach { im ->
                    val trails = im.sources.sumOf { maxOf(it.trails, 0) }
                    val pts = im.sources.filter { it.points >= 0 }
                    Text((if (im.whole) "Whole state" else "Area" + (if (im.states.size > 1) " (" + im.states.joinToString(", ") + ")" else "")) +
                        "  \u00b7  " + im.date + "  \u00b7  " + GtStateCounts.n(trails) + " trails" +
                        (if (pts.isNotEmpty()) "  \u00b7  " + GtStateCounts.n(pts.sumOf { it.points }) + " points" else "") +
                        (if (im.stopped.isNotEmpty()) "  \u00b7  " + im.stopped else ""),   // COUNTSALL-2026-12-17
                        color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    im.sources.forEach { s ->
                        Text("    " + s.name + ": " + GtStateCounts.n(s.trails) + " trails" +
                            (if (s.points >= 0) ", " + GtStateCounts.n(s.points) + " points" else ""), color = Gt.text, fontSize = 13.sp)
                    }
                }
            }
        }
    }
    }   // COUNTSLAYER-2026-12-17: closes the Dialog
}
