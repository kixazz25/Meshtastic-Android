package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.sqlite.SQLiteConnection
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtFmt
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * TRAILCLEAN-2026-11-04 (Fred 08:42-08:54) -- moved to shared code TRAILCLEAN2-2026-12-01. Two ways to take trails (and tracks) back out:
 *  - Delete trails by source: every import of trails on this tablet, by the source name given at import (trail_properties.agency_id).
 *    A trail another source also has is KEPT and only loses this source. Rider trails are not offered.
 *  - Remove tracks and trails by area: a drawn box; tracks and rider trails ticked, other trails (state sources, imports) not.
 *    Only things lying wholly inside the box. Waypoints, routes and rides are never touched.
 */

/** TRAILCLEAN2-2026-12-01: the shared database pieces the cleanup runs on -- each platform hands its own (GtMapHost.cleanupDb). */
class GtCleanupDb(
    val spatial: SQLiteConnection,
    val data: SQLiteConnection?,                         // the extension database; null = it would not open (the source list is then empty)
    val writer: com.grouptrack.shared.spatial.GtWrite,   // deleteTrailFromDb: the trail from all three stores
    val tracks: com.grouptrack.shared.track.GtTracks,    // deleteTrackFromDb: the row AND its GPX file
    val trailsChanged: () -> Unit,                       // the maps reload
)

object GtTrailCleanup {
    private val log = gtLogger("TrailClean")   // the same tag as 2.7e
    class Counts(val tracks: Int, val rider: Int, val other: Int)
    class Src(val source: String, val batch: String, val trails: Int) {
        val label: String get() = when {
            source == "import" && batch.isNotEmpty() -> "import · $batch"
            source == "import" -> "import (before 11-04 — no source name)"
            else -> source
        }
    }

    private fun inside(b: GtAreaBox) = "min_lat>=${b.south} AND max_lat<=${b.north} AND min_lon>=${b.west} AND max_lon<=${b.east}"
    private const val RIDER = "(carto_code='rider' OR carto_code_source='rider')"
    private fun <T> stmt(c: SQLiteConnection, sql: String, args: List<String>, body: (androidx.sqlite.SQLiteStatement) -> T): T {
        val st = c.prepare(sql)
        try { args.forEachIndexed { i, a -> st.bindText(i + 1, a) }; return body(st) } finally { st.close() }
    }
    private fun count(c: SQLiteConnection, sql: String, args: List<String> = emptyList()): Int = try {
        stmt(c, sql, args) { st -> if (st.step()) st.getLong(0).toInt() else 0 }
    } catch (e: Exception) { log.w { "count: ${e.message}" }; 0 }
    private fun ids(c: SQLiteConnection, sql: String, args: List<String> = emptyList()): List<String> = try {
        stmt(c, sql, args) { st -> val out = ArrayList<String>(); while (st.step()) if (!st.isNull(0)) out.add(st.getText(0)); out }
    } catch (e: Exception) { log.w { "ids: ${e.message}" }; emptyList() }
    private fun exec(c: SQLiteConnection, sql: String, args: List<String> = emptyList()) { stmt(c, sql, args) { st -> st.step() } }

    fun counts(db: GtCleanupDb, b: GtAreaBox): Counts = Counts(
        count(db.spatial, "SELECT COUNT(*) FROM tracks WHERE " + inside(b)),
        count(db.spatial, "SELECT COUNT(*) FROM trails WHERE $RIDER AND " + inside(b)),
        count(db.spatial, "SELECT COUNT(*) FROM trails WHERE NOT $RIDER AND " + inside(b)))

    /** Deletes what is ticked inside the box -- each track with its file, each trail from all three stores. Returns "n tracks, m trails". */
    fun removeArea(db: GtCleanupDb, b: GtAreaBox, tracks: Boolean, rider: Boolean, other: Boolean): String {
        var nt = 0; var nr = 0
        if (tracks) for (id in ids(db.spatial, "SELECT track_id FROM tracks WHERE " + inside(b))) { db.tracks.deleteTrackFromDb(id); nt++ }
        val where = when { rider && other -> "1=1"; rider -> RIDER; other -> "NOT $RIDER"; else -> "" }
        if (where.isNotEmpty()) for (id in ids(db.spatial, "SELECT trail_id FROM trails WHERE $where AND " + inside(b))) { db.writer.deleteTrailFromDb(id); nr++ }
        if (nr > 0 || nt > 0) db.trailsChanged()   // the maps reload
        log.i { "TRAILCLEAN area N${b.north} S${b.south} E${b.east} W${b.west}: $nt tracks, $nr trails removed (tracks=$tracks rider=$rider other=$other)" }
        return GtFmt.d(nt) + " tracks, " + GtFmt.d(nr) + " trails removed"
    }

    fun sources(db: GtCleanupDb): List<Src> {
        val ex = db.data ?: return emptyList()
        return try {
            stmt(ex, "SELECT source_id, CASE WHEN source_id='import' THEN COALESCE(agency_id,'') ELSE '' END b, COUNT(DISTINCT trail_id) " +
                "FROM trail_properties WHERE source_id='import' GROUP BY 1,2 ORDER BY 3 DESC", emptyList()) { st ->   // TRAILSRCONLY-2026-11-04
                val out = ArrayList<Src>(); while (st.step()) out.add(Src(st.getText(0), if (st.isNull(1)) "" else st.getText(1), st.getLong(2).toInt())); out
            }
        } catch (e: Exception) { log.w { "sources: ${e.message}" }; emptyList() }
    }

    /** Deletes one source's trails. A trail another source also has keeps the trail and loses only this source's row. */
    fun deleteSource(db: GtCleanupDb, s: Src): String {
        val ex = db.data ?: return "No trail database"
        val cond = if (s.source == "import") "source_id='import' AND COALESCE(agency_id,'')=?" else "source_id=?"
        val arg = if (s.source == "import") s.batch else s.source
        val list = ids(ex, "SELECT DISTINCT trail_id FROM trail_properties WHERE $cond", listOf(arg))
        var gone = 0; var kept = 0
        try {
            exec(ex, "BEGIN"); exec(db.spatial, "BEGIN")
            for (id in list) {
                val others = count(ex, "SELECT COUNT(*) FROM trail_properties WHERE trail_id=? AND NOT ($cond)", listOf(id, arg))
                if (others > 0) { exec(ex, "DELETE FROM trail_properties WHERE trail_id=? AND $cond", listOf(id, arg)); kept++ }
                else { db.writer.deleteTrailFromDb(id); gone++ }
            }
            exec(ex, "COMMIT"); exec(db.spatial, "COMMIT")
        } catch (e: Exception) {
            log.e { "deleteSource: ${e.message}" }
            try { exec(ex, "ROLLBACK") } catch (_: Exception) {}; try { exec(db.spatial, "ROLLBACK") } catch (_: Exception) {}
        }
        if (gone > 0) db.trailsChanged()
        log.i { "TRAILCLEAN source '${s.label}': $gone trails deleted, $kept kept (another source has them)" }
        return GtFmt.d(gone) + " trails deleted" + if (kept > 0) ", " + GtFmt.d(kept) + " kept (another source also has them)" else ""
    }
}

/** TRAILCLEAN2-2026-12-01: a dialog's title row on the common framework -- the title, HELP, ISSUE and X (the app's GtDialogTitle, shared). */
@Composable
fun GtDialogHead(title: String, helpId: String, onClose: () -> Unit, closeEnabled: Boolean = true) {
    val chrome = LocalGtPanelChrome.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontFamily = FontFamily.Monospace, color = Gt.text, modifier = Modifier.weight(1f))
        androidx.compose.material3.TextButton(onClick = { chrome.openHelp(helpId) }) { Text("HELP", color = Gt.accent, fontWeight = FontWeight.Bold) }
        chrome.IssueButton(helpId, Gt.accent)
        GtCloseButton(onClose, enabled = closeEnabled)
    }
}

@Composable
private fun CleanTick(label: String, on: Boolean, enabled: Boolean, set: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) { set(!on) }) {
        Checkbox(checked = on, onCheckedChange = set, enabled = enabled,
            colors = CheckboxDefaults.colors(checkedColor = Gt.accent, uncheckedColor = Gt.text, checkmarkColor = Gt.panel))
        Text(label, color = Gt.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
    }
}

/** Remove tracks and trails by area -- the box is drawn first (GtArea purpose "rmfeat"). The result stays on screen until DONE. */
@Composable
fun GtRemoveFeaturesScreen(box: GtAreaBox, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var c by remember { mutableStateOf<GtTrailCleanup.Counts?>(null) }
    var tracks by remember { mutableStateOf(true) }
    var rider by remember { mutableStateOf(true) }
    var other by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }   // "" = not run yet
    LaunchedEffect(box) { c = withContext(GtMapHost.io()) { GtMapHost.cleanupDb()?.let { GtTrailCleanup.counts(it, box) } ?: GtTrailCleanup.Counts(0, 0, 0) } }
    AlertDialog(
        onDismissRequest = { if (!busy) onDone() },
        title = { GtDialogHead("Remove tracks and trails?", "map.rm_feat", onDone, !busy) },
        text = {
            Column {
                val n = c
                if (n == null) { Text("Counting…", color = Gt.text, fontSize = 13.sp); return@Column }
                if (result.isNotEmpty()) { Text(result + ".", color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold); return@Column }
                Text("Everything lying wholly inside the box. Waypoints, routes and rides are never removed. This cannot be undone.",
                    color = Gt.text, fontSize = 12.sp)
                CleanTick("Tracks (and their files): " + GtFmt.d(n.tracks), tracks, !busy) { tracks = it }
                CleanTick("Rider trails (made from tracks): " + GtFmt.d(n.rider), rider, !busy) { rider = it }
                CleanTick("Other trails (state sources, imports): " + GtFmt.d(n.other), other, !busy) { other = it }
                if (busy) Text("Removing…", color = Gt.accent, fontSize = 13.sp)
            }
        },
        // the safe answer is the framed one (PICKERDELETE-2026-12-01); after the run the only answer is DONE
        confirmButton = { if (result.isNotEmpty()) GtButton("DONE", onDone) else GtButton("CANCEL", { onDone() }, enabled = !busy) },
        dismissButton = {
            val n = c
            val total = if (n == null) 0 else (if (tracks) n.tracks else 0) + (if (rider) n.rider else 0) + (if (other) n.other else 0)
            if (result.isEmpty()) androidx.compose.material3.TextButton(enabled = total > 0 && !busy, onClick = {
                busy = true
                scope.launch {
                    result = withContext(GtMapHost.io()) { GtMapHost.cleanupDb()?.let { GtTrailCleanup.removeArea(it, box, tracks, rider, other) } ?: "No trail database" }
                    busy = false
                }
            }) { Text("REMOVE", color = Gt.bad, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold) }
        },
        containerColor = Gt.panel,
    )
}

/** Delete imported trails by source -- pick a source, confirm (NO is the default); the result shows above the list. */
@Composable
fun GtTrailSourcesScreen(onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<GtTrailCleanup.Src>?>(null) }
    var pick by remember { mutableStateOf<GtTrailCleanup.Src?>(null) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { list = withContext(GtMapHost.io()) { GtMapHost.cleanupDb()?.let { GtTrailCleanup.sources(it) } ?: emptyList() } }
    androidx.compose.ui.window.Dialog(onDismissRequest = { if (!busy) onDone() },   // TRAILSRCDIALOG-2026-11-04: above the map's buttons
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GtScreenFrame("Delete imported trails by source", "map.trailsrc", onDone) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Every trail import on this tablet, by the source name given at import. A trail's source shows on its details. " +
                    "Trails from state imports (Forest Service, BLM, OpenStreetMap ...) and rider trails are not listed.", color = Gt.text, fontSize = 13.sp)
                if (result.isNotEmpty()) Text(result + ".", color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                val l = list
                if (l == null) Text("Reading…", color = Gt.text, fontSize = 14.sp)
                else if (l.isEmpty()) Text("No imported trails on this tablet.", color = Gt.text, fontSize = 14.sp)
                else l.forEach { s ->
                    val on = pick === s
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { pick = s }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(s.label, color = Gt.text, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.weight(1f))
                        Text(GtFmt.d(s.trails), color = Gt.text, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                    }
                }
                if (busy) Text("Deleting…", color = Gt.accent, fontSize = 13.sp)
            }
        }
    }
    val p = pick
    if (p != null && !busy) AlertDialog(
        onDismissRequest = { pick = null },
        title = { GtDialogHead("Delete " + GtFmt.d(p.trails) + " trails?", "map.trailsrc", { pick = null }) },
        text = { Text("Source: ${p.label}\n\nA trail another source also has is kept. This cannot be undone.", color = Gt.text, fontSize = 13.sp) },
        confirmButton = { GtButton("NO, KEEP", { pick = null }) },   // the safe answer is the framed one (PICKERDELETE-2026-12-01)
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = {
                busy = true
                scope.launch {
                    result = withContext(GtMapHost.io()) { GtMapHost.cleanupDb()?.let { GtTrailCleanup.deleteSource(it, p) } ?: "No trail database" }
                    list = withContext(GtMapHost.io()) { GtMapHost.cleanupDb()?.let { GtTrailCleanup.sources(it) } ?: emptyList() }
                    pick = null; busy = false
                }
            }) { Text("YES, DELETE", color = Gt.bad, fontFamily = FontFamily.Monospace) }
        },
        containerColor = Gt.panel,
    )
}
