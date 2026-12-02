package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.geeksville.mesh.convoy.GeofabrikCatalog
import com.geeksville.mesh.convoy.GeofabrikState
import com.geeksville.mesh.convoy.HomeStateImportController
import com.geeksville.mesh.convoy.LandAreas
import com.geeksville.mesh.convoy.OwnershipReclass
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtFmt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okio.Path

/**
 * LANDSYNC-2026-11-02 (Fred 18:41-18:43): Map > IMPORT MAP FEATURES > Update public / private land. Every state imported on this
 * tablet (whole or by area): its PAD-US public-lands data from the saved state data (fetched from the USGS service when missing, or
 * when the rider asks for the latest), the public / restricted land areas, then EVERY trail classified public, private or restricted
 * (step 8). Nothing is deleted; no trails are downloaded. The work runs in its own scope: closing the panel does not stop it.
 *
 * UTAHSHARE-2026-12-02 (Fred 14:39 "write it and lets cross this one off"): moved from app/.../UtahPrivate.kt to shared code, unchanged
 * in behaviour, for both platforms. Every call is an existing shared function (LandAreas.fetchState / ensure and OwnershipReclass.run
 * in commonMain since LANDSHARE / OWNSHARE 11-30) over existing seams: HomeStateImportController.env (http, files, paths, clock,
 * assets, localAt), GtMapHost.cleanupDb (the two databases), GtMapHost.io, GtMapHost.online. No new seam.
 * The 2.7e startup run is NOT here: it was retired at the release cut (MainActivity.kt:92, commented out); the import's own step 8
 * classifies only new trails. This is the REPAIR-ALL run, so it is long -- Fred 14:39: a progress meter AND a time estimate.
 */
object GtUtahPrivate {
    private val log = gtLogger("LandSync")   // the same tag as 2.7e
    val open = mutableStateOf(false)
    val busy = mutableStateOf(false)
    /** what is happening now ("" when idle). */
    val step = mutableStateOf("")
    /** progress 0..1 while known, -1 when not. */
    val progress = mutableStateOf(-1f)
    /** UTAHSHARE-2026-12-02: "about N min left" while a measured phase runs ("" when not known yet). */
    val eta = mutableStateOf("")
    /** UTAHSHARE-2026-12-02: when the run started (epoch ms; 0 = not running) -- the panel shows the time so far. */
    val startedMs = mutableStateOf(0L)
    /** the result of the last run ("" before one). */
    val result = mutableStateOf("")
    private val scope = CoroutineScope(SupervisorJob())

    private fun env() = HomeStateImportController.env()
    private fun now() = env().clock.epochMs()
    private fun folderOf(gs: GeofabrikState) = gs.parentState?.lowercase()?.replace(' ', '-') ?: gs.slug
    /** GtStateData.landPages -- the same rule: <states>/<folder>/padus_<code>.jsonl */
    private fun landPages(folder: String, code: String): Path = env().paths.dir("states/$folder") / ("padus_$code.jsonl")
    private fun size(p: Path): Long = try { env().files.fs.metadataOrNull(p)?.size ?: -1L } catch (e: Exception) { -1L }

    /** The imported states with PAD-US data, one per land code (California's halves share CA). */
    private fun landStates(): List<GeofabrikState> {
        val slugs = HomeStateImportController.importedSlugs(Unit)
        return GeofabrikCatalog.load { env().platform.readAsset("geofabrik_states.json") }.filter { it.slug in slugs }
    }

    private fun mmddyyyy(ms: Long): String {
        val t = HomeStateImportController.localAt(ms)
        return t.month.toString().padStart(2, '0') + "-" + t.day.toString().padStart(2, '0') + "-" + t.year
    }

    /** One line per state for the panel: its public-lands data on this tablet and its date. */
    fun dataLine(): String {
        val states = try { landStates() } catch (e: Exception) { emptyList() }
        if (states.isEmpty()) return "No states imported on this tablet yet — import trails by state or by area first."
        return states.filter { it.landCode.isNotEmpty() }.groupBy { it.landCode }.values.joinToString("\n") { rows ->
            val gs = rows.first(); val f = landPages(folderOf(gs), gs.landCode)
            (gs.parentState ?: gs.name) + ": " +
                if (size(f) >= 0) "public-lands data saved " + mmddyyyy(env().files.lastModified(f))
                else "no public-lands data yet — downloaded when you run this"
        }
    }

    /** UTAHSHARE-2026-12-02: the estimate from the measured rate of THIS phase -- shown once 2% is done and 5 s have passed. */
    private fun estimate(phaseStart: Long, done: Int, total: Int) {
        val el = now() - phaseStart
        if (total <= 0 || done <= 0 || done * 50 < total || el < 5_000L) { eta.value = ""; return }
        val leftMin = (el.toDouble() * (total - done) / done / 60_000.0)
        eta.value = if (leftMin < 1.0) "less than a minute left" else "about " + (leftMin + 0.5).toInt() + " min left"
    }

    /** The menu: [fresh] = download the latest public-lands data first. Every trail is classified. */
    fun start(fresh: Boolean) {
        if (busy.value) return
        busy.value = true; result.value = ""; progress.value = -1f; eta.value = ""; startedMs.value = now()
        scope.launch(GtMapHost.io()) {
            result.value = try { work(fresh) } catch (t: Throwable) { "FAILED: " + (t.message ?: t.toString()) }
            log.i { "LANDSYNC menu: ${result.value}" }
            step.value = ""; progress.value = -1f; eta.value = ""; startedMs.value = 0L; busy.value = false
        }
    }

    private fun work(fresh: Boolean): String {
        if (HomeStateImportController.isImporting) return "A trail import is running — run this when it has finished."
        val db = GtMapHost.cleanupDb()
        val s = db?.spatial
        val e = db?.data
        if (s == null || e == null) return "FAILED: the trail databases are not open."
        val states = landStates()
        if (states.isEmpty()) return "No states imported on this tablet — nothing to update."
        val missing = ArrayList<String>()
        for ((code, rows) in states.filter { it.landCode.isNotEmpty() }.groupBy { it.landCode }) {
            val gs = rows.first(); val name = gs.parentState ?: gs.name
            val f = landPages(folderOf(gs), code)
            if (!fresh && size(f) > 10_000L) continue
            if (!GtMapHost.online()) { missing.add(name); continue }
            step.value = "$name: downloading public-lands data (USGS)…"
            val t0 = now()
            val ok = LandAreas.fetchState(env().http, env().files.fs, code, f, { false }) { _, got, expected ->
                step.value = "$name: public-lands data — " + GtFmt.d(got) + " of " + GtFmt.d(expected) + " areas"
                if (expected > 0) progress.value = got.toFloat() / expected
                estimate(t0, got, expected)
            }
            progress.value = -1f; eta.value = ""
            if (!ok && size(f) <= 10_000L) missing.add(name)
        }
        step.value = "Building the public and restricted land areas…"
        LandAreas.ensure(env(), s, states, { folder, c -> landPages(folder, c) }) { msg -> step.value = msg }
        step.value = "Classifying every trail… this takes a while."
        val t1 = now()
        val n = OwnershipReclass.run(s, e, onlyUnassigned = false) { done, total ->
            if (total > 0) {
                if (done >= total) { progress.value = -1f; eta.value = ""; step.value = "Finding restricted trail segments… about 2 minutes." }
                else {
                    progress.value = done.toFloat() / total
                    step.value = "Classifying every trail — " + GtFmt.d(done) + " of " + GtFmt.d(total)
                    estimate(t1, done, total)
                }
            }
        }
        if (n < 0) return "FAILED: " + OwnershipReclass.lastError
        val note = if (missing.isEmpty()) "" else " No public-lands data for ${missing.joinToString()} (no internet) — those trails stay public; run this again when online."
        return "$n trails classified: ${OwnershipReclass.lastPrivate} on private land, ${OwnershipReclass.lastRestricted} restricted." + note
    }
}

/** Drawn by each host's chrome.UtahPrivatePanel() (the shared shell calls it). */
@Composable
fun GtUtahPrivatePanel() {
    if (!GtUtahPrivate.open.value) return
    val busy = GtUtahPrivate.busy.value
    val result = GtUtahPrivate.result.value
    var line by remember { mutableStateOf("") }
    LaunchedEffect(busy, result) { line = kotlinx.coroutines.withContext(GtMapHost.io()) { GtUtahPrivate.dataLine() } }
    var latest by remember { mutableStateOf(false) }
    val close = { GtUtahPrivate.open.value = false }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.padding(16.dp).width(380.dp).background(Gt.panel, RoundedCornerShape(14.dp))
                .border(1.dp, Gt.line, RoundedCornerShape(14.dp)).padding(14.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GtDialogHead("Download new public / private data and reclassify every existing trail", "map.utahprivate", close)   // UTAHTITLE-2026-12-02 (Fred 14:45)
            Text("Marks every trail public, private or restricted from the U.S. public-lands data (USGS PAD-US) for the states " +
                "imported on this tablet. Uses the land data saved with each state, and downloads it when it is missing. " +
                "No trails are downloaded and nothing is deleted. This checks EVERY trail, so it runs a long time.", color = Gt.text, fontSize = 14.sp)
            Text(line, color = Gt.text, fontSize = 13.sp)
            if (busy) {
                Text(GtUtahPrivate.step.value, color = Gt.text, fontSize = 14.sp)
                val p = GtUtahPrivate.progress.value
                if (p >= 0f) {
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth(), color = Gt.text)
                    Text((p * 100).toInt().toString() + "%" + GtUtahPrivate.eta.value.let { if (it.isEmpty()) "" else " — $it" },
                        color = Gt.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Gt.text)
                val st = GtUtahPrivate.startedMs.value
                var nowMs by remember { mutableStateOf(HomeStateImportController.env().clock.epochMs()) }
                LaunchedEffect(st) { while (true) { kotlinx.coroutines.delay(1_000); nowMs = HomeStateImportController.env().clock.epochMs() } }
                if (st > 0L) {
                    val sec = ((nowMs - st) / 1000).coerceAtLeast(0)
                    Text("Running " + (sec / 60) + " min " + (sec % 60).toString().padStart(2, '0') + " s", color = Gt.dim, fontSize = 12.sp)
                }
                Text("You can close this panel — the work carries on. Keep the app open.", color = Gt.text, fontSize = 12.sp)
                GtButton("CLOSE", close)
            } else if (result.isNotEmpty()) {
                Text(result, color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GtButton("OK", { GtUtahPrivate.result.value = ""; close() })
                    GtButton("RUN AGAIN", { GtUtahPrivate.result.value = "" })
                }
            } else {
                Row(Modifier.fillMaxWidth().clickable { latest = !latest }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GtCheck(latest)
                    Text("Download the latest public-lands data first", color = Gt.text, fontSize = 14.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GtButton("UPDATE", { GtUtahPrivate.start(latest) })
                    GtButton("CANCEL", close)
                }
            }
        }
    }
}
