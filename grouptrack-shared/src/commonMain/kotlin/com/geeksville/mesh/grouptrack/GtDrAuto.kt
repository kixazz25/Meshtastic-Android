package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.GtImportLane
import com.geeksville.mesh.convoy.HomeStateImportController
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * DRAUTO-2026-12-24 (S6; Fred 12-24 09:34, 09:36): the DR restore in TWO MODES, shared by Android and the iPad.
 *  ASSISTED   -- the checklist (GtDrRestoreScreen): the rider restores an item or two, each with the import panel's questions.
 *  UNASSISTED -- every item restored by the system in the DR order, NO questions: each GPX file through the ONE import
 *                (GtGpxImport.importFiles) with no map downloads; rider trails come back as rider trails by their own trail mark and
 *                the DR file name (RIDERDR-2026-12-17); the maps row only queues the boxes (GtMapHost.recipeRestore), LAST. Each row
 *                starts only when the one above has finished (it holds the import lane to its last commit). A .gtdr runs at the next
 *                start (the restore-pending record + a restart); a .gtgx runs at once.
 */
object GtDrAuto {
    private val log = gtLogger("DrAuto")
    const val MARK = "DRAUTO-2026-12-24"
    private const val DIR = ".restore_pending"
    private const val RECORD = "restore_pending.txt"
    private fun fs() = HomeStateImportController.env().files.fs
    private fun dir() = HomeStateImportController.env().paths.groupTrackRoot() / DIR

    /** UNASSISTED .gtdr: the unpacked files and the record kept in the GroupTrack folder for the next start. false = not kept. */
    fun writePending(o: GtDrPack.Opened): Boolean = try {
        val f = fs(); val d = dir()
        if (f.exists(d)) f.deleteRecursively(d)
        f.createDirectories(d)
        for (it in o.items) f.copy(it.path, d / it.name)
        f.write(d / RECORD) { writeUtf8((listOf(o.title) + o.items.map { it.name }).joinToString("\n") + "\n") }
        log.i { "$MARK: restore pending -- ${o.title}, ${o.items.size} file(s) kept for the next start" }
        true
    } catch (e: Exception) { log.e { "$MARK: could not keep the restore: ${e.message}" }; false }

    /** The restore waiting for this start; null = none. */
    fun pending(): GtDrPack.Opened? = try {
        val f = fs(); val r = dir() / RECORD
        if (!f.exists(r)) null else {
            val lines = f.read(r) { readUtf8() }.lines().filter { it.isNotBlank() }
            val items = lines.drop(1).map { n -> GtDrPack.Item(n, GtDrPack.label(n), dir() / n) }
                .filter { f.exists(it.path) }.sortedBy { GtDrPack.rank(it.name) }
            GtDrPack.Opened(lines.firstOrNull() ?: "GTDR", "", items, "")
        }
    } catch (e: Exception) { log.e { "$MARK: could not read the restore record: ${e.message}" }; null }

    fun clearPending() {
        try { fs().deleteRecursively(dir()); log.i { "$MARK: restore record cleared" } }
        catch (e: Exception) { log.e { "$MARK: could not clear the restore record: ${e.message}" } }
    }

    /** One row, unassisted -- blocking, call on io while holding the lane. Returns the line shown under the row. */
    fun runRow(item: GtDrPack.Item, title: String, onLine: (String) -> Unit): String {
        val rank = GtDrPack.rank(item.name)
        if (rank == 4) return try {
            GtMapHost.recipeRestore(item.path.toString(), title.removePrefix("GTDR ").removePrefix("GTGX "))
        } catch (e: Exception) { log.e { "$MARK: maps ${item.name}: ${e.message}" }; "Maps could not be queued: ${e.message}" }
        if (rank > 4) return "Not restored automatically \u2014 open this file again and choose ASSISTED to restore it."
        val imp = com.geeksville.mesh.convoy.GtTrackImportHost.gpxImport() ?: return "Not restored \u2014 no database is open."
        val f = fs()
        // the import deletes the file it imports: it is given a working copy, so the kept file survives a stop part-way
        val work = HomeStateImportController.env().paths.cacheDir() / "dr_auto"
        f.createDirectories(work)
        val w = work / item.name
        if (f.exists(w)) f.delete(w)
        f.copy(item.path, w)
        // WO2COUNTS-2026-12-24: waypoints and routes are counted in the database before and after (a duplicate is ignored silently)
        val table = when (rank) { 2 -> "waypoints"; 3 -> "routes"; else -> "" }
        fun count(): Int = if (table.isEmpty()) -1 else try { GtMapHost.backupRows(table).size } catch (e: Exception) { -1 }
        val before = count()
        val t = try {
            imp.importFiles(listOf(w), "NO", "", setOf(item.name), emptyList(), false, onLine) { _, _ -> }
        } finally { try { if (f.exists(w)) f.delete(w) } catch (e: Exception) { } }
        log.i { "$MARK: ${item.name} -- new ${t.new}, already here ${t.dupe}, merged ${t.aliased}, waypoints ${t.waypoints}, routes ${t.routes}, failed ${t.failed.size}" }
        val after = count()
        if (table.isNotEmpty()) log.i { "$MARK: ${item.name} -- $table before $before, after $after" }
        return buildString {
            if (table.isNotEmpty()) {
                append("${if (rank == 2) t.waypoints else t.routes} in the file")
                if (before >= 0 && after >= 0) append(" \u00b7 ${after - before} new \u00b7 $after on this tablet")
            } else {
                append("${t.new} new, ${t.dupe} already here")
                if (t.aliased > 0) append(", ${t.aliased} merged")
            }
            if (t.failed.isNotEmpty()) append(" \u00b7 ${t.failed.size} failed: " + t.failed.first())
        }
    }
}

/** DRAUTO-2026-12-24 (Fred 09:36): the two modes, with the unassisted rules written on the screen the rider chooses from. */
@Composable
fun GtDrModeChoice(o: GtDrPack.Opened, onPick: (String) -> Unit) {
    val gx = o.title.startsWith("GTGX ")
    val hasMaps = o.items.any { GtDrPack.rank(it.name) == 4 }
    Text("How do you want to restore it?", color = Gt.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    Text("ASSISTED", color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Text("You choose what to restore \u2014 an item or two, or all of them \u2014 one at a time. Each one asks its questions as you go.",
        color = Gt.text, fontSize = 14.sp)
    GtButton("ASSISTED", { onPick("assisted") })
    Text("UNASSISTED", color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    val rules = mutableListOf(
        "Every item in this file is restored by GroupTrack OG, in order \u2014 rider trails, tracks, waypoints, routes \u2014 with no questions.",
        "No maps are downloaded with the map features.",
        "A progress screen shows each item as it runs. Each one starts only when the one before it has finished.")
    if (hasMaps) rules.add("Maps are submitted to the download queue as the last step. They download in the background.")
    if (!gx) rules.add(if (GtMapHost.canRestart()) "GroupTrack OG restarts, and the restore runs as it starts \u2014 before the map."
        else "GroupTrack OG runs the restore as soon as you tap OK. If it is closed before it finishes, the restore carries on the next time it starts.")   // DRNOW-2026-12-24
    rules.forEach { Text("\u2022 " + it, color = Gt.text, fontSize = 14.sp) }
    GtButton("UNASSISTED", { onPick("auto") })
}

/** UNASSISTED chosen on the restore screen: a .gtgx runs now; a .gtdr is kept for the next start, then the restart. */
@Composable
fun GtDrAutoOpened(o: GtDrPack.Opened, onDone: () -> Unit) {
    if (o.title.startsWith("GTGX ")) { GtDrAutoRun(o, "DONE", onDone); return }
    val saved = remember(o) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(o) { saved.value = withContext(GtMapHost.io()) { GtDrAuto.writePending(o) } }
    when (saved.value) {
        null -> Text("Preparing the restore\u2026", color = Gt.accent, fontSize = 14.sp)
        false -> {
            Text("The restore could not be prepared. Open the file again and choose ASSISTED.", color = Gt.bad, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            GtButton("CLOSE", onDone)
        }
        true -> if (GtMapHost.canRestart()) {
            Text("To restore your recovery data, GroupTrack OG restarts. The restore runs as it starts \u2014 before the map.",
                color = Gt.text, fontSize = 15.sp)
            GtButton("OK \u2014 RESTART", { GtMapHost.restart() })
        } else {   // DRNOW-2026-12-24: the iPad cannot restart itself -- OK runs the restore here, now; the record is the safety net
            val go = remember(o) { mutableStateOf(false) }
            if (!go.value) {
                Text("To restore your recovery data, tap OK. GroupTrack OG restores everything in this file now, in order, with no questions. " +
                    "If it is closed before it finishes, the restore carries on the next time it starts.", color = Gt.text, fontSize = 15.sp)
                GtButton("OK", { go.value = true })
            } else GtDrAutoRun(o, "DONE") { GtDrAuto.clearPending(); onDone() }
        }
    }
}

/** The unassisted progress screen: rows in the DR order, each greyed until the one above has finished. No questions. */
@Composable
fun GtDrAutoRun(o: GtDrPack.Opened, finishLabel: String, onFinished: () -> Unit) {
    val said = remember(o) { mutableStateListOf<String>().apply { repeat(o.items.size) { add("") } } }
    val current = remember(o) { mutableStateOf(-1) }
    val line = remember(o) { mutableStateOf("") }
    val finished = remember(o) { mutableStateOf(false) }
    LaunchedEffect(o) {
        for ((i, it) in o.items.withIndex()) {
            current.value = i; line.value = ""
            while (!GtImportLane.tryStart("restoring " + it.name)) delay(500)   // one import at a time (IMPORTLANE-2026-12-23)
            said[i] = try { withContext(GtMapHost.io()) { GtDrAuto.runRow(it, o.title) { l -> line.value = l } } }
                catch (e: Exception) { "Not restored: ${e.message}" }
                finally { GtImportLane.end() }
        }
        current.value = -1; finished.value = true
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (finished.value) "Restore finished." else "Restoring \u2014 please wait, do not close GroupTrack OG.",
            color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        o.items.forEachIndexed { i, it ->
            val done = said[i].isNotEmpty()
            val running = current.value == i
            Column(Modifier.fillMaxWidth().alpha(if (done || running) 1f else 0.4f)) {
                Text((if (done) "\u2611 " else if (running) "\u25B6 " else "\u2610 ") + (i + 1) + ". " + it.label,
                    color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(it.name, color = Gt.dim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                if (running) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Gt.text)
                    if (line.value.isNotEmpty()) Text(line.value, color = Gt.dim, fontSize = 12.sp, maxLines = 2)
                }
                if (done) Text(said[i], color = Gt.accent, fontSize = 13.sp)
            }
        }
        if (finished.value) GtButton(finishLabel, onFinished)
    }
}
