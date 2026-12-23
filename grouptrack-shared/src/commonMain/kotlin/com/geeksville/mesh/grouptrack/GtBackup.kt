package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.clickable   // DRCYCLE-2026-12-23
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
import androidx.compose.runtime.key   // DRMOVE-2026-12-23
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

    // -- DRCYCLE-2026-12-23: the backup cycle (Fred 12-22 EOD / 12-23) -----------------------------------------------------------
    // "Back up every N days", N 7-30, counted from the last EMAILED backup. Same store as the 2.7e keys ("gt_backup").
    const val MIN_DAYS = 7
    const val MAX_DAYS = 30
    const val DEFAULT_DAYS = 7
    private fun st() = GtMapHost.settings().store(STORE)
    /** 0 = never set: the install step asks. */
    fun intervalDays(): Int = st().getInt("intervalDays", 0)
    fun setIntervalDays(n: Int) {
        val v = n.coerceIn(MIN_DAYS, MAX_DAYS)
        val first = !st().contains("intervalSetAtMs")
        val at = clock().epochMs()
        st().edit { putInt("intervalDays", v); if (first) putLong("intervalSetAtMs", at) }
        log.i { "DRCYCLE-2026-12-23: back up every $v days" + if (first) " (count starts today)" else "" }
    }
    /** The last EMAILED backup; 0 = none from this tablet. */
    fun emailedAtMs(): Long = st().getLong("emailedAtMs", 0L)
    /** The count runs from the last emailed backup -- or, never emailed, from the day the interval was set. */
    private fun countFromMs(): Long = emailedAtMs().takeIf { it > 0L } ?: st().getLong("intervalSetAtMs", 0L)
    fun daysSinceEmailed(): Int {
        val a = countFromMs()
        if (a == 0L) return 0
        return ((clock().epochMs() - a) / 86_400_000L).toInt().coerceAtLeast(0)
    }
    /** The startup panel shows: an interval is set and the days have reached it. */
    fun due(): Boolean { val n = intervalDays(); return n > 0 && daysSinceEmailed() >= n }
    /** A backup counts only when emailed: called when the mail app took the .gtdr. */
    fun markEmailed() {
        val at = clock().epochMs()
        st().edit { putLong("emailedAtMs", at) }
        log.i { "DRCYCLE-2026-12-23: backup emailed -- the count restarts" }
    }
    /** TEST CONTROL (Fred 12-23 09:21/09:22): the last emailed backup set to [days] ago, to test every combination in one sitting. */
    fun setEmailedDaysAgo(days: Int) {
        val at = clock().epochMs() - days.coerceAtLeast(0).toLong() * 86_400_000L
        st().edit { putLong("emailedAtMs", at) }
        log.i { "DRCYCLE-2026-12-23: TEST -- last emailed backup set to $days day(s) ago" }
    }
    /** yyyy-MM-dd (UTC day) of [ms]; "never" for 0. */
    fun dateOf(ms: Long): String {
        if (ms <= 0L) return "never"
        val (y, m, d) = GtTime.gregorianCivil(ms / 86_400_000L)
        return y.toString() + "-" + m.toString().padStart(2, '0') + "-" + d.toString().padStart(2, '0')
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
    /** DRPROG-2026-12-23: [progress] (what it is doing, 0..1) -- the meter while EMAIL NOW builds. */
    fun save(print: String, progress: (String, Float) -> Unit): Saved {
        val day = today(); val h = GtMapHost
        // STREAMPACK-2026-12-23: each member STREAMED into the GTDR -- the whole set is never in memory (12-23 09:31 OOM on export).
        val out = ArrayList<String>(); var failed = 0; var members = 0
        val w = GtDrFormat.Writer(okio.FileSystem.SYSTEM, okio.FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "gt_pack_tmp", GtDrFormat.SIGNATURE, GtDrPack.folder(day))
        for ((ti, tl) in TYPES.withIndex()) {
            val (type, label) = tl
            progress("Packing " + label + "\u2026", ti / (TYPES.size + 1f))
            val name = (if (type == "trails") com.grouptrack.shared.rider.GtRiderTrails.DR_FILE_PREFIX /* RIDERDR-2026-12-17 */ else "GroupTrack_" + type.uppercase() + "_") + day + ".gpx"
            val n = try { w.member(name) { s -> h.exportTo(type, s) { i, t -> if (t > 0) progress("Packing " + label + " \u2014 " + i + " of " + t, (ti + i.toFloat() / t) / (TYPES.size + 1f)) } } } catch (e: Throwable) { log.e { "BACKUP $type: ${e.message}" }; failed++; 0 }
            if (n > 0) { members++; out.add(name + "  \u2014  " + GtFmt.d(n) + " " + label) }
        }
        val r = try { h.newestRecipe() } catch (e: Exception) { log.w { "recipe: ${e.message}" }; null }
        if (r != null) {
            val asOf = r.first.removePrefix("grouptrack_maps_").removeSuffix(".gtmaps")
            val name = "GroupTrack maps $asOf.json"   // RECIPEJSON-2026-11-03
            w.member(name) { s -> s.writeUtf8(r.second); 1 }; members++; out.add(name + "  \u2014  your maps as of " + asOf)
        }
        // DRZIP-2026-12-04: the one GTDR file
        progress("Saving the file\u2026", TYPES.size / (TYPES.size + 1f))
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
    fun saveNow(progress: (String, Float) -> Unit): Saved {
        progress("Checking your data\u2026", 0f)
        try { GtMapHost.dbAudit() } catch (e: Exception) { log.e { "DBAUDIT: ${e.message}" } }   // DBAUDIT-2026-11-03: read-only, logged
        return save(fingerprint(), progress)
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
                save(fp) { _, _ -> }   // DRPROG-2026-12-23: no screen to show it
            } catch (e: Exception) { log.e { "BACKUP start-up check failed: ${e.message}" } }
        }
    }
}

/**
 * DRCYCLE-2026-12-23: how often to back up -- the install step after the rider profile, and the row in Settings.
 * [buttonLabel] SAVE at install; the settings row saves on release instead (no button).
 */
@Composable
fun GtBackupIntervalBody(buttonLabel: String, onSaved: () -> Unit) {
    var n by remember { androidx.compose.runtime.mutableIntStateOf(GtBackup.intervalDays().takeIf { it > 0 } ?: GtBackup.DEFAULT_DAYS) }
    Text("GroupTrack OG can rebuild everything on a new or reset tablet from ONE backup file (.gtdr): every route, track, waypoint and " +
        "rider trail, and your maps. It only protects you once it is EMAILED to yourself \u2014 a copy left on this tablet is lost with it.",
        color = Gt.text, fontSize = 14.sp)
    Text("GroupTrack OG will ask you to email a backup when this many days have passed since your last one:", color = Gt.text, fontSize = 14.sp)
    Text("Back up every $n days", color = Gt.accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    androidx.compose.material3.Slider(value = n.toFloat(), onValueChange = { n = (it + 0.5f).toInt() },
        valueRange = GtBackup.MIN_DAYS.toFloat()..GtBackup.MAX_DAYS.toFloat(), steps = GtBackup.MAX_DAYS - GtBackup.MIN_DAYS - 1,
        modifier = Modifier.fillMaxWidth())
    Text("7 to 30 days. You can change it later in Map \u203a MAP RECOVERY \u203a Save data for disaster recovery.", color = Gt.dim, fontSize = 12.sp)   // DRMOVE-2026-12-23
    GtButton(buttonLabel, { GtBackup.setIntervalDays(n); onSaved() })
}

/**
 * DRCYCLE-2026-12-23 (Fred 09:02): THE backup panel -- the last startup step when a backup is due, and Settings > Back up now.
 * Explains the backup, says how long since the last emailed one; EMAIL NOW builds the .gtdr and opens the email (it counts when the
 * mail app takes it); [skipLabel] (SKIP at startup -- asked again next start -- or CANCEL in Settings) leaves the count running.
 */
@Composable
fun GtBackupDueBody(skipLabel: String, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var step by remember { mutableStateOf("") }   // DRPROG-2026-12-23: the meter
    var frac by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val n = GtBackup.intervalDays()
    val days = GtBackup.daysSinceEmailed()
    val last = GtBackup.emailedAtMs()
    Text("A disaster-recovery backup is ONE compressed file (.gtdr) holding every route, track, waypoint and rider trail, and your newest " +
        "map recipe. Emailed to yourself, it rebuilds GroupTrack OG on a new or reset tablet.", color = Gt.text, fontSize = 14.sp)
    Text(if (last == 0L) "No backup has been emailed from this tablet yet" + (if (days > 0) " ($days day(s) since you set the reminder)." else ".")
        else "Last emailed backup: " + GtBackup.dateOf(last) + " \u2014 " + days + " day(s) ago.",
        color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    if (n > 0) Text("Your setting: back up every $n days.", color = Gt.dim, fontSize = 13.sp)
    Text("EMAIL NOW builds the file and opens your email with it attached \u2014 send it to yourself. " + skipLabel +
        (if (skipLabel == "SKIP") " asks again the next time GroupTrack OG starts." else " closes this without a backup."),
        color = Gt.text, fontSize = 13.sp)
    if (busy) {   // DRPROG-2026-12-23 (Fred 11:26): a progress meter while the backup is built
        Text("Building the backup \u2014 leave this open. " + step, color = Gt.accent, fontSize = 14.sp)
        androidx.compose.material3.LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = Gt.text)
    }
    if (note.isNotEmpty()) Text(note, color = Gt.bad, fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GtButton("EMAIL NOW", {
            busy = true; note = ""; step = ""; frac = 0f
            scope.launch {
                val r = try { withContext(GtMapHost.io()) { GtBackup.saveNow { s, f -> step = s; frac = f.coerceIn(0f, 1f) } } } catch (e: Throwable) { null }
                val ok = if (r == null || r.handle.isEmpty()) false else try {
                    val f = GtDrPack.fileName(GtBackup.today())
                    com.geeksville.mesh.convoy.GtFolderService.sink().emailAll(listOf(r.handle), "GroupTrack disaster recovery \u2014 " + f,
                        "Attached: " + f + ", from GroupTrack OG.\n\nKeep this email. To recover, open the attachment on a tablet running " +
                            "GroupTrack OG: it restores your routes, tracks, waypoints, rider trails and maps.")
                } catch (e: Exception) { gtLogger("Backup").e { "DRCYCLE-2026-12-23: email failed: ${e.message}" }; false }
                busy = false
                if (ok) { GtBackup.markEmailed(); onDone() }
                else note = if (r == null || r.handle.isEmpty()) "The backup file could not be built \u2014 nothing was emailed."
                    else "Nothing took the email \u2014 is a mail app set up?"
            }
        }, enabled = !busy)
        GtButton(skipLabel, onDone, enabled = !busy)
    }
}

/** DRCYCLE-2026-12-23 / DRMOVE-2026-12-23: how often, the last emailed backup and the TEST control -- drawn in Map > Save data for DR. */
@Composable
fun GtBackupSettingsSection(tick: Int, onChanged: () -> Unit) {
    var n by remember { androidx.compose.runtime.mutableIntStateOf(GtBackup.intervalDays().takeIf { it > 0 } ?: GtBackup.DEFAULT_DAYS) }
    var ago by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("HOW OFTEN", color = Gt.text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text("Remind me to email a backup every $n days", color = Gt.text, fontSize = 15.sp)
        androidx.compose.material3.Slider(value = n.toFloat(), onValueChange = { n = (it + 0.5f).toInt() },
            onValueChangeFinished = { GtBackup.setIntervalDays(n); onChanged() },
            valueRange = GtBackup.MIN_DAYS.toFloat()..GtBackup.MAX_DAYS.toFloat(), steps = GtBackup.MAX_DAYS - GtBackup.MIN_DAYS - 1,
            modifier = Modifier.fillMaxWidth())
        // DRTEXT-2026-12-23: the last emailed backup is shown once, in the EMAIL NOW part below
        // TEST CONTROL (Fred 12-23 09:21/09:22): kept in the code; whether it shows in the release is Fred's later decision
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Test: last emailed backup", color = Gt.dim, fontSize = 12.sp)
            GtTextField(ago, { v -> ago = v.filter { it.isDigit() }.take(3) }, Modifier.weight(1f), placeholder = "days", suffix = " days ago")
            GtButton("SET", { ago.toIntOrNull()?.let { GtBackup.setEmailedDaysAgo(it); onChanged() } }, enabled = ago.isNotEmpty())
        }
    }
}

/**
 * Map > MAP RECOVERY > Save data for disaster recovery. DRMOVE-2026-12-23 (Fred 11:11): THE disaster-recovery panel -- how often to be
 * reminded, the last emailed backup, and EMAIL NOW (the same body as the startup reminder). Replaces SAVE-then-EMAIL.
 */
@Composable
fun GtBackupScreen(onDone: () -> Unit) {
    var tick by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDone,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GtScreenFrame("Disaster recovery save frequency", "map.backup", onDone) {   // DRPROG-2026-12-23 (Fred 11:26)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GtBackupSettingsSection(tick) { tick++ }
                androidx.compose.material3.HorizontalDivider(color = Gt.line)
                key(tick) { GtBackupDueBody("CANCEL", onDone) }
            }
        }
    }
}
