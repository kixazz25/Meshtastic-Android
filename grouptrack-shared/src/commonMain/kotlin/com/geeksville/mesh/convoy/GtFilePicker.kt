package com.geeksville.mesh.convoy

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.geeksville.mesh.grouptrack.Gt
import com.geeksville.mesh.grouptrack.GtButton
import com.grouptrack.shared.artifact.GtArtifactSink
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * SHAREDPICKER-2026-12-01 (Fred 10:44-11:02): GroupTrack's own file picker is ONE SHARED SERVICE over the four app-owned
 * folders -- moved from app GtFilePicker.kt (ONEPICKER-2026-11-17, d38a70333) with Fred's 12-01 additions: SORT by name or
 * date, ascending or descending ("position on name date"), and the actions IMPORT, SHARE (the created share function,
 * GtArtifactSink.emailAll, on both platforms), RENAME (10:53) and DELETE (10:47). The artifact type sets the folder.
 * Each platform supplies only what is device-specific (GtFolders: list / rename / delete in its folder; Android MediaStore rows,
 * the iPad its folder under the storage root) and the share sink. The system picker for Downloads is the OS's, never this.
 */

/**
 * FILEFAMILY-2026-11-17 (Fred): "if we want to move an imported item to the proper directory post
 * history as a backup." These are the four app-owned directories, and the NAMES are Fred's.
 * SHAREDPICKER-2026-12-01: moved to shared from app GtFileOpen.Family (the iPad kept a second copy of the name).
 *
 * ⭐ THE DISPATCH IS THE ONLY PLACE THAT CAN SAY. [GtFileOpen.receive] decides the type by reading the
 * CONTENT -- extensions cannot be trusted, since Gmail sends everything as octet-stream. So the
 * family falls out of the branch that already handled the file.
 */
enum class GtFileFamily(val dirName: String) {
    MAP_FEATURES("GroupTrack Map Features"),   // routes, tracks, waypoints, rider trails
    RIDES("GroupTrack Rides"),                 // ride packages, ride stats
    MAPS("GroupTrack Maps"),                   // map recipes, route recipes

    /**
     * FOURTHDIR-2026-11-17: THE FOURTH DR DIRECTORY. Holds what the other three do not: convoy documents
     * (convoy_ride / convoy_map_region / convoy_route / convoy_master) and the DR backup set, part of the
     * recovery position without being a map, a feature or a ride.
     */
    ROOT("GroupTrack"),
}

/** SHAREDPICKER-2026-12-01: one file in one of the four folders. [handle] is the platform's own (a content uri on
 *  Android, an absolute path on the iPad -- as GtArtifactSink's handles); only the platform interprets it. */
class GtFileRow(val handle: String, val name: String, val modifiedMs: Long, val sizeBytes: Long)

/** SHAREDPICKER-2026-12-01: the device-specific half of the picker -- the platform's folders. */
interface GtFolders {
    /** Every file in [family]'s folder (no filtering -- the picker applies the folder's types). */
    fun list(family: GtFileFamily): List<GtFileRow>
    /** Rename within the same folder. false = it did not happen (a name already there, or the platform refused). */
    fun rename(row: GtFileRow, newName: String): Boolean
    /** Permanent. false = it did not happen. */
    fun delete(row: GtFileRow): Boolean
}

/** SHAREDPICKER-2026-12-01: installed at startup by each platform (method B); each THROWS until installed. */
object GtFolderService {
    private fun unset(n: String): Nothing = throw IllegalStateException("GtFolderService." + n + " not set by the platform")
    var folders: () -> GtFolders = { unset("folders") }
    /** The CREATED share function (ARTIFACTSVC-2026-11-19): emailAll hands already-saved files to the mail path. */
    var sink: () -> GtArtifactSink = { unset("sink") }
}

object GtFilePicker {

    /** ONEPICKER-2026-11-17: the title for a launch point that has no frame of its own yet. */
    fun title(family: GtFileFamily): String = when (family) {
        GtFileFamily.MAP_FEATURES -> "Import map features"
        GtFileFamily.RIDES -> "Import a ride"
        GtFileFamily.MAPS -> "Import a map recipe"
        GtFileFamily.ROOT -> "Import from recovery"
    }

    /** ONEPICKER-2026-11-17: the "section", changed by directory (Fred 11-17 12:56). */
    fun section(family: GtFileFamily): String = family.dirName

    /**
     * ONEPICKER-2026-11-17: the extensions each directory offers. Fred 11-17: "gpx, kms, and geo-json files are allowed."
     * ⚠ ROOT holds every artifact the recovery job writes, so it filters nothing: an empty list means "offer everything".
     */
    fun exts(family: GtFileFamily): List<String> = when (family) {
        GtFileFamily.MAP_FEATURES -> listOf(".gpx", ".kml", ".kmz", ".geojson", ".json")
        GtFileFamily.RIDES -> listOf(".convoy", ".json")
        GtFileFamily.MAPS -> listOf(".gtmaps", ".json")
        GtFileFamily.ROOT -> emptyList()
    }

    /** SHAREDPICKER-2026-12-01: the folder's rows the picker offers (EMPTYEXTS-2026-11-18: empty = every file). */
    fun offered(family: GtFileFamily, rows: List<GtFileRow>): List<GtFileRow> =
        rows.filter { r -> exts(family).isEmpty() || exts(family).any { r.name.endsWith(it, ignoreCase = true) } }

    /** SHAREDPICKER-2026-12-01 (Fred 10:46): the sort -- by name or by date, either direction. */
    fun sorted(rows: List<GtFileRow>, byDate: Boolean, ascending: Boolean): List<GtFileRow> {
        val s = if (byDate) rows.sortedWith(compareBy<GtFileRow> { it.modifiedMs }.thenBy { it.name.lowercase() })
                else rows.sortedWith(compareBy<GtFileRow> { it.name.lowercase() }.thenBy { it.modifiedMs })
        return if (ascending) s else s.reversed()
    }

    /** SHAREDPICKER-2026-12-01 (Fred 10:53): a rename's name -- characters a file name cannot hold become "_", and the old
     *  extension is kept when the rider typed none. "" = nothing usable typed. */
    fun renamed(oldName: String, typed: String): String {
        val t = typed.trim().map { if (it in "/\\:*?\"<>|") '_' else it }.joinToString("")
        if (t.isEmpty() || t == "." || t == "..") return ""
        val ext = oldName.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        return if (ext.isNotEmpty() && !t.contains('.')) t + ext else t
    }

    /** The date beside each file, in the device's own zone (the shared localAt primitive, PICKERSEAMS-2026-12-01). */
    fun dateText(ms: Long): String =
        if (ms <= 0L) "" else com.grouptrack.shared.text.GtTime.local(HomeStateImportController.localAt(ms), "MM-dd-yyyy HH:mm")
}

private val pickLog = gtLogger("GtFilePicker")

/**
 * ONEPICKER-2026-11-17 / SHAREDPICKER-2026-12-01: the one picker body. Drop it inside the caller's GtScreenFrame
 * (the frame carries HELP, ISSUE and close).
 *
 * @param showImport SAVEDFEAT-2026-11-18 -- CODE RULE 1, why a caller omits it: the manage row's job is SHARE / RENAME /
 *   DELETE; IMPORT already has its own row (Fred 11-18 07:14).
 * @param onImport given the rows chosen. ⛔ THE CALLER MUST NOT DELETE THESE SOURCES -- they are the recovery copies.
 */
@Composable
fun GtFilePickerBody(
    family: GtFileFamily,
    showImport: Boolean = true,
    onImport: (List<GtFileRow>) -> Unit = {},
) {
    var all by remember { mutableStateOf<List<GtFileRow>>(emptyList()) }
    var chosen by remember { mutableStateOf<Set<String>>(emptySet()) }
    var byDate by remember { mutableStateOf(true) }        // newest first on open: the file just written is on top
    var ascending by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<GtFileRow?>(null) }
    var newName by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var reload by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }   // PICKERSEARCH-2026-12-01

    LaunchedEffect(family, reload) {
        all = withContext(Dispatchers.Default) {
            try { GtFilePicker.offered(family, GtFolderService.folders().list(family)) }
            catch (e: Exception) { pickLog.e { "SHAREDPICKER: ${family.dirName} list failed: ${e.message}" }; emptyList() }
        }
        chosen = emptySet()
        if (all.isEmpty()) status = "Nothing in this folder yet."
    }

    val rows = GtFilePicker.sorted(all, byDate, ascending)
        .filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }   // PICKERSEARCH-2026-12-01
    val picked = all.filter { chosen.contains(it.handle) }   // PICKERSEARCH-2026-12-01: a tick hidden by the search still counts

    Column(modifier = Modifier.fillMaxWidth().background(Gt.panel).verticalScroll(rememberScrollState())) {

        Text(GtFilePicker.section(family), color = Gt.text, fontSize = 15.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 16.dp, top = 10.dp))
        Text(
            if (GtFilePicker.exts(family).isEmpty()) "Everything GroupTrack saved here"
            else GtFilePicker.exts(family).joinToString(" ") { it.removePrefix(".").uppercase() },
            color = Gt.dim, fontSize = 12.sp, modifier = Modifier.padding(start = 16.dp, bottom = 6.dp),
        )

        if (status.isNotEmpty()) Text(status, color = Gt.dim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))

        if (all.isNotEmpty()) {
            // PICKERSEARCH-2026-12-01: search on the name.
            OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("Search names", color = Gt.dim) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
            if (rows.isEmpty()) Text("No names contain \"" + query.trim() + "\".", color = Gt.dim, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        }
        if (rows.isNotEmpty()) {
            // SHAREDPICKER-2026-12-01: the sort -- tap NAME or DATE; a second tap reverses it.
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val arrow = if (ascending) " ▲" else " ▼"
                Text("NAME" + (if (!byDate) arrow else ""), color = Gt.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f).clickable { if (!byDate) ascending = !ascending else { byDate = false; ascending = true } }
                        .padding(vertical = 6.dp))
                Text("DATE" + (if (byDate) arrow else ""), color = Gt.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable { if (byDate) ascending = !ascending else { byDate = true; ascending = false } }
                        .padding(vertical = 6.dp))
            }
        }

        // PICKERDELETE-2026-12-01: the actions sit ABOVE the list so DELETE is always on screen (Fred 11:19).
        if (all.isNotEmpty()) {   // PICKERSEARCH-2026-12-01: the actions stay while a search hides every row -- ticks may be held
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceEvenly) {
                if (showImport) GtButton("IMPORT", { if (picked.isNotEmpty()) onImport(picked) }, enabled = picked.isNotEmpty())
                GtButton("SHARE", {
                    // SHAREDPICKER-2026-12-01: the CREATED share function -- the files are already saved, so emailAll.
                    val ok = try {
                        GtFolderService.sink().emailAll(picked.map { it.handle },
                            "GroupTrack — " + GtFilePicker.section(family),
                            "Attached: " + picked.joinToString(", ") { it.name } + ", from GroupTrack OG.\n\n" +
                                "Open the attachment on a tablet running GroupTrack to bring it in.")
                    } catch (e: Exception) { pickLog.e { "SHAREDPICKER: share failed: ${e.message}" }; false }
                    status = if (ok) "" else "Nothing took the share — is a mail app set up?"
                }, enabled = picked.isNotEmpty())
                GtButton("RENAME", { picked.singleOrNull()?.let { renaming = it; newName = it.name } },
                    enabled = picked.size == 1)
                GtButton("DELETE", { if (picked.isNotEmpty()) confirmDelete = true }, emphasis = Gt.bad, enabled = picked.isNotEmpty())
            }
        }

        for (r in rows) {
            val on = chosen.contains(r.handle)
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clickable { chosen = if (on) chosen - r.handle else chosen + r.handle }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (on) "☑" else "☐", color = Gt.text, fontSize = 17.sp, modifier = Modifier.padding(end = 10.dp))
                Text(r.name, color = Gt.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(GtFilePicker.dateText(r.modifiedMs), color = Gt.dim, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp))
            }
        }

    }

    renaming?.let { r ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename") },
            text = { OutlinedTextField(value = newName, onValueChange = { newName = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val n = GtFilePicker.renamed(r.name, newName)
                    status = when {
                        n.isEmpty() -> "Type a name."
                        n == r.name -> ""
                        all.any { it.name.equals(n, ignoreCase = true) } -> "A file named $n is already in this folder."
                        (try { GtFolderService.folders().rename(r, n) } catch (e: Exception) { false }) -> { reload++; "Renamed to $n." }
                        else -> "The rename did not happen."
                    }
                    renaming = null
                }) { Text("RENAME", fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("CANCEL") } },
        )
    }

    if (confirmDelete) {
        // ⛔ A delete here is PERMANENT and it removes a RECOVERY copy: the rider names the files and confirms, every time.
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete " + picked.size + " file(s)?") },
            text = {
                Text("These are GroupTrack's recovery copies in " + GtFilePicker.section(family) +
                    ". Deleting cannot be undone.\n\n" + picked.joinToString("\n") { it.name })
            },
            // PICKERDELETE-2026-12-01: the safe answer is the prominent one -- NO, KEEP. Outside tap / BACK = no.
            confirmButton = { GtButton("NO, KEEP", { confirmDelete = false }) },
            dismissButton = {
                TextButton(onClick = {
                    var gone = 0
                    for (r in picked) {
                        try { if (GtFolderService.folders().delete(r)) gone++ }
                        catch (e: Exception) { pickLog.w { "ONEPICKER delete failed " + r.name + ": " + e.message } }
                    }
                    confirmDelete = false
                    status = "Deleted " + gone + " file(s)."
                    reload++
                }) { Text("YES, DELETE", color = Gt.bad, fontSize = 13.sp) }
            },
        )
    }
}
