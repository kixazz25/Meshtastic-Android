package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.HomeStateImportController
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtFmt
import com.grouptrack.shared.text.GtJava
import com.grouptrack.shared.text.GtTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * BACKUP-2026-11-03, DRFILE-2026-11-18, FASTPRINT-2026-11-30 -- shared BACKUPDR-2026-12-01. Everything needed to recreate GroupTrack
 * after a reload, a crash or a new tablet: every route, track, waypoint and rider trail (one GPX per type) and the newest map recipe,
 * saved into a folder named with the day (Fred 12-01 16:54) inside the GroupTrack recovery folder -- Android Download/GroupTrack/<date>,
 * the iPad GroupTrack/<date> in Files. Recovery is MANUAL (Fred 16:56): the rider restores the files in sequence from the platform's
 * own file picker; the sequence is in the manual.
 *  - Map > Save data for disaster recovery: on demand, GtBackupScreen.
 *  - app start with internet: only when the fingerprint moved since the last save, or a week has passed (ARCHIVE-2026-11-17's floor).
 */
object GtBackup {   // BACKUPDRFIX-2026-12-01
    private val log = gtLogger("Backup")   // the same tag as 2.7e
    private const val STORE = "gt_backup"  // ⚠ the same store and keys as 2.7e: "sent" (the print) and "sentAtMs"
    /** EXPORTONE-2026-11-18: the four map-feature types, in export order. */
    val TYPES = listOf("routes" to "routes", "tracks" to "tracks", "waypoints" to "waypoints", "trails" to "rider trails")

    /** DRZIP-2026-12-04: [handle] = the GTDR's handle for EMAIL; "" = nothing written. */
    class Saved(val place: String, val files: List<String>, val failed: Int, val handle: String)
    private var checked = false   // the start-up check runs once per app start

    private fun clock() = HomeStateImportController.env().clock
    /** The day's folder name -- the date alone, so the folders sort by date (Fred 12-01). */
    fun today(): String = GtTime.local(clock().localNow(), "yyyy-MM-dd")

    /**
     * FASTPRINT-2026-11-30: what the backup would hold, read from the database without building it -- per type the row count and a
     * SHA-256 over every row's geom_hash + NUL + name + LF, sorted by geom_hash; then the newest recipe's map boxes. "" = nothing to save.
     * ⚠ The same bytes as 2.7e's MessageDigest version, so a print stored before this change still compares equal.
     */
    fun fingerprint(): String {
        val print = StringBuilder()
        for ((type, _) in TYPES) {
            val rows = GtMapHost.backupRows(type)
            if (rows.isEmpty()) continue   // a type with nothing writes no file
            val b = okio.Buffer()
            for ((g, n) in rows) { b.writeUtf8(g); b.writeByte(0); b.writeUtf8(n); b.writeByte(10) }
            print.append(type).append('=').append(rows.size).append(':').append(b.sha256().hex()).append(';')
        }
        val r = try { GtMapHost.newestRecipe() } catch (e: Exception) { log.w { "recipe: ${e.message}" }; null }
        if (r != null) {   // the recipe is rewritten daily with a new date -- its MAP BOXES are what changes
            val b = okio.Buffer().writeUtf8(r.third.joinToString("|") { box -> box.joinToString(",") { GtJava.jd(it) } })
            print.append("maps=").append(b.sha256().hex()).append(';')
        }
        return print.toString()
    }

    private fun weekOld(): Boolean {
        val at = GtMapHost.settings().store(STORE).getLong("sentAtMs", 0L)
        if (at == 0L) return true
        val days = (clock().epochMs() - at) / 86_400_000L
        if (days > 7) log.i { "BACKUP unchanged but $days days since the last save -- saving the weekly image" }
        return days > 7
    }

    /**
     * Builds each type and the newest recipe, and packs them into ONE file, "GTDR <day>.gtdr", in the GroupTrack folder (DRZIP-2026-12-04,
     * Fred 13:11: one compressed document to email -- it replaces the loose dated folder). Records [print] when anything was written.
     */
    fun save(print: String): Saved {
        val day = today(); val h = GtMapHost
        // STREAMPACK-2026-12-23: each member STREAMED into the GTDR -- the whole set is never in memory (12-23 09:31 OOM on export).
        val out = ArrayList<String>(); var failed = 0; var members = 0
        val w = GtDrFormat.Writer(okio.FileSystem.SYSTEM, okio.FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "gt_pack_tmp", GtDrFormat.SIGNATURE, GtDrPack.folder(day))
        for ((type, label) in TYPES) {
            val name = (if (type == "trails") com.grouptrack.shared.rider.GtRiderTrails.DR_FILE_PREFIX /* RIDERDR-2026-12-17 */ else "GroupTrack_" + type.uppercase() + "_") + day + ".gpx"
            val n = try { w.member(name) { s -> h.exportTo(type, s) { _, _ -> } } } catch (e: Throwable) { log.e { "BACKUP $type: ${e.message}" }; failed++; 0 }
            if (n > 0) { members++; out.add(name + "  \u2014  " + GtFmt.d(n) + " " + label) }
        }
        val r = try { h.newestRecipe() } catch (e: Exception) { log.w { "recipe: ${e.message}" }; null }
        if (r != null) {
            val asOf = r.first.removePrefix("grouptrack_maps_").removeSuffix(".gtmaps")
            val name = "GroupTrack maps $asOf.json"   // RECIPEJSON-2026-11-03
            w.member(name) { s -> s.writeUtf8(r.second); 1 }; members++; out.add(name + "  \u2014  your maps as of " + asOf)
        }
        // DRZIP-2026-12-04: the one GTDR file
        val gtdr = GtDrPack.fileName(day)
        val handle = if (members == 0) "" else (try { h.saveGtdr(gtdr, w.finish()) }
            catch (e: Throwable) { log.e { "DRZIP-2026-12-04: pack failed: ${e.message}" }; null } ?: "")
        if (members > 0 && handle.isEmpty()) { failed += members; out.clear() }
        // DRFILE-2026-11-18: recording the print is what advances the gate -- without it the start-up check saves on every launch
        if (out.isNotEmpty()) h.settings().store(STORE).edit { putString("sent", print); putLong("sentAtMs", clock().epochMs()) }
        log.i { "DRZIP-2026-12-04: ${out.size} file(s) in ${h.drPlace(gtdr)}, $failed failed" + if (out.isEmpty()) " -- nothing written, print left alone" else " -- print recorded" }
        return Saved(h.drPlace(gtdr), out, failed, handle)
    }

    /** On demand (the row): the audit, then the whole set, whether or not anything changed. */
    fun saveNow(): Saved {
        try { GtMapHost.dbAudit() } catch (e: Exception) { log.e { "DBAUDIT: ${e.message}" } }   // DBAUDIT-2026-11-03: read-only, logged
        return save(fingerprint())
    }

    /** Start-up: with internet, after the start-up work; saves only a change, or the weekly image. */
    fun autoCheck() {
        if (checked) return
        checked = true
        CoroutineScope(GtMapHost.io()).launch {
            try {
                if (!GtMapHost.online()) { log.i { "BACKUP start-up check: no internet" }; return@launch }
                delay(20_000)   // after the start-up work
                try { GtMapHost.dbAudit() } catch (e: Exception) { log.e { "DBAUDIT: ${e.message}" } }
                val fp = fingerprint()
                if (fp.isEmpty()) { log.i { "BACKUP start-up check: nothing to back up" }; return@launch }
                if (fp == GtMapHost.settings().store(STORE).getString("sent", "") && !weekOld()) {
                    log.i { "BACKUP unchanged since the last save -- nothing built, nothing saved" }; return@launch
                }
                save(fp)
            } catch (e: Exception) { log.e { "BACKUP start-up check failed: ${e.message}" } }
        }
    }
}

/** Map > Save data for disaster recovery. Says what and where, SAVE; then the files saved, DONE (it was two toasts). */
@Composable
fun GtBackupScreen(onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<GtBackup.Saved?>(null) }
    val place = remember { GtMapHost.drPlace(GtDrPack.fileName(GtBackup.today())) }   // DRZIP-2026-12-04
    var mailNote by remember { mutableStateOf("") }
    androidx.compose.ui.window.Dialog(onDismissRequest = { if (!busy) onDone() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GtScreenFrame("Save data for disaster recovery", "map.backup", { if (!busy) onDone() }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val r = result
                if (r == null) {
                    Text("Saves every route, track, waypoint and rider trail, and your newest map recipe, into one compressed file:",
                        color = Gt.text, fontSize = 14.sp)
                    Text(place, color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    Text("Saved again today, today's file is replaced; earlier days' files are kept. EMAIL sends it. To recover, open it on a tablet " +
                        "running GroupTrack: it unpacks into the GroupTrack folder and lists the files to restore in order (see HELP).", color = Gt.text, fontSize = 13.sp)
                    if (busy) Text("Saving…", color = Gt.accent, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        GtButton("SAVE", {
                            busy = true
                            scope.launch { result = withContext(GtMapHost.io()) { GtBackup.saveNow() }; busy = false }
                        }, enabled = !busy)
                        TextButton(onClick = onDone, enabled = !busy) { Text("CANCEL", color = Gt.accent) }
                    }
                } else {
                    if (r.files.isEmpty()) Text("Nothing to save yet — no routes, tracks, waypoints, rider trails or map recipes on this tablet.",
                        color = Gt.text, fontSize = 14.sp)
                    else {
                        Text("Saved " + r.files.size + " file(s) in", color = Gt.text, fontSize = 14.sp)
                        Text(r.place, color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        r.files.forEach { Text(it, color = Gt.text, fontSize = 13.sp, fontFamily = FontFamily.Monospace) }
                    }
                    if (r.failed > 0) Text(r.failed.toString() + " file(s) could not be written.", color = Gt.bad, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    if (r.handle.isNotEmpty()) GtButton("EMAIL", {
                        // DRZIP-2026-12-04: the one GTDR, by THE share primitive (GtArtifactSink.emailAll, both platforms)
                        val n = GtDrPack.fileName(GtBackup.today())
                        val ok = try {
                            com.geeksville.mesh.convoy.GtFolderService.sink().emailAll(listOf(r.handle), "GroupTrack disaster recovery \u2014 " + n,
                                "Attached: " + n + ", from GroupTrack OG.\n\nOpen it on a tablet running GroupTrack: it unpacks into the GroupTrack " +
                                    "folder and lists the files to restore, in order.")
                        } catch (e: Exception) { gtLogger("Backup").e { "DRZIP-2026-12-04: email failed: ${e.message}" }; false }
                        mailNote = if (ok) "" else "Nothing took the email \u2014 is a mail app set up?"
                    })
                    if (mailNote.isNotEmpty()) Text(mailNote, color = Gt.bad, fontSize = 13.sp)
                    GtButton("DONE", onDone)
                }
            }
        }
    }
}
