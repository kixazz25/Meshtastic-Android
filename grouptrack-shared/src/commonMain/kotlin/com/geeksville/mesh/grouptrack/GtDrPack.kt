package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.GtFileOpen
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import okio.buffer

/**
 * DRFORMAT-2026-12-04 (Fred 13:45-13:47, option B): THE GTDR container -- GroupTrack's own, not a zip. Gmail hands a zip over AS a
 * zip, and GroupTrack does not claim zips; an unknown binary arrives as generic binary, which GroupTrack already claims, and the
 * head-reader recognises the signature (GtDrPack.isGtdr). The files are deflated (okio's Deflater: java.util.zip on Android, zlib on
 * the iPad). Layout: "GTDR1\n" · the folder (u16 length + UTF-8) · per file: name (u16 + UTF-8), text bytes (i32), deflated bytes
 * (i32), the deflated bytes. Big-endian, okio's default.
 */
object GtDrFormat {
    const val SIGNATURE = "GTDR1\n"

    fun write(folder: String, files: List<Pair<String, String>>): ByteArray {
        val out = okio.Buffer().writeUtf8(SIGNATURE)
        fun str(s: String) { val b = s.encodeToByteArray(); out.writeShort(b.size); out.write(b) }
        str(folder)
        for ((name, text) in files) {
            val data = text.encodeToByteArray()
            val comp = okio.Buffer()
            val sink = okio.DeflaterSink(comp, okio.Deflater())   // DRFORMATFIX-2026-12-04: the constructor, as DRZIP
            try { sink.write(okio.Buffer().write(data), data.size.toLong()) } finally { sink.close() }
            str(name); out.writeInt(data.size); out.writeInt(comp.size.toInt()); out.writeAll(comp)
        }
        return out.readByteArray()
    }

    /** The folder and its files (name to text). Throws on a file that is not a GTDR, or a damaged one. */
    fun read(bytes: ByteArray): Pair<String, List<Pair<String, String>>> {
        val src = okio.Buffer().write(bytes)
        if (src.size < SIGNATURE.length || src.readUtf8(SIGNATURE.length.toLong()) != SIGNATURE) throw IllegalArgumentException("not a GTDR file")
        fun str(): String = src.readUtf8(src.readShort().toLong() and 0xffffL)
        val folder = str()
        val files = ArrayList<Pair<String, String>>()
        while (!src.exhausted()) {
            val name = str(); val len = src.readInt(); val clen = src.readInt()
            val comp = okio.Buffer(); comp.write(src, clen.toLong())
            val inflated = okio.InflaterSource(comp, okio.Inflater()).buffer()   // DRFORMATFIX-2026-12-04
            val text = try { inflated.readUtf8() } finally { inflated.close() }
            if (text.encodeToByteArray().size != len) throw IllegalArgumentException("$name is damaged ($len bytes expected)")
            files.add(name to text)
        }
        return folder to files
    }
}

/**
 * DRZIP-2026-12-04: the GTDR -- GroupTrack disaster recovery as ONE file. Save: GtBackup.save packs the day's set here. Restore:
 * the platform's file-open (Android ConvoyFileReceiver, iPad FileOpenInbox) hands a GTDR to [arrived]; the restore screen
 * unpacks it (where GtMapHost is installed -- a cold open arrives before it) into the GroupTrack folder, FILE BY FILE OVER THE
 * TOP (never a folder replace), and lists the files in the DR order. Each row is THE per-file restore, GtFileOpen.receive.
 */
object GtDrPack {
    private val log = gtLogger("DrPack")
    const val EXT = ".gtdr"
    fun folder(day: String): String = "GTDR $day"
    fun fileName(day: String): String = folder(day) + EXT

    /** The DR restore order (Fred): rider trails, tracks, waypoints, routes -- maps LAST. */
    fun rank(name: String): Int {
        val n = name.uppercase()
        return when {
            "RIDER_TRAILS" in n -> 0
            "TRACKS" in n -> 1
            "WAYPOINTS" in n -> 2
            "ROUTES" in n -> 3
            n.endsWith(".JSON") -> 4
            else -> 5
        }
    }
    fun label(name: String): String = when (rank(name)) {
        0 -> "Rider trails"; 1 -> "Tracks"; 2 -> "Waypoints"; 3 -> "Routes"; 4 -> "Maps (restore last)"; else -> "Other file"
    }

    /** [files]: name to text, packed under one folder "GTDR <day>/". */
    fun pack(day: String, files: List<Pair<String, String>>): ByteArray =
        GtDrFormat.write(folder(day), files)   // DRFORMAT-2026-12-04

    /** DRFORMAT-2026-12-04: a GTDR's first four bytes, "GTDR" -- the platforms test this BEFORE reading a file as text. */
    fun isGtdr(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 0x47.toByte() && head[1] == 0x54.toByte() && head[2] == 0x44.toByte() && head[3] == 0x52.toByte()

    class Item(val name: String, val label: String, val text: String)
    class Opened(val title: String, val place: String, val items: List<Item>, val note: String)

    private var arrivedPath = ""
    private var arrivedName = ""
    /** Bumped by every arrival, so a second GTDR re-unpacks while the screen is already open. */
    val arrivals = mutableStateOf(0)
    val opened = mutableStateOf<Opened?>(null)
    /** A row's last restore message, by file name. */
    val results = mutableStateMapOf<String, String>()

    /** A GTDR opened with GroupTrack: [path] is the platform's local copy, [name] the name it arrived with. */
    fun arrived(path: String, name: String) {
        arrivedPath = path; arrivedName = name
        opened.value = null
        arrivals.value = arrivals.value + 1
        GtArea.ready.value = "drrestore"
        log.i { "$MARKER: $name arrived -> the restore checklist" }
    }
    private const val MARKER = "DRZIP-2026-12-04"

    /** Unpacks the arrived GTDR: a copy of the GTDR into the GroupTrack folder, then each file into GroupTrack/<its folder>. */
    fun unpack(): Opened {
        val h = GtMapHost
        return try {
            val bytes = okio.FileSystem.SYSTEM.read(arrivedPath.toPath()) { readByteArray() }
            // DRFORMAT-2026-12-04: GroupTrack's own container; a file that is not one reads as no folder (answered below)
            val (folder, files) = try { GtDrFormat.read(bytes) } catch (e: Exception) { log.w { "$MARKER: ${e.message}" }; "" to emptyList() }
            if (!folder.startsWith("GTDR ")) {
                log.w { "$MARKER: $arrivedName holds no GTDR folder -- not unpacked" }
                return Opened("", "", emptyList(), "This file is not a GroupTrack disaster recovery file (no GTDR folder inside).")
            }
            val keep = if (arrivedName.endsWith(EXT, ignoreCase = true)) arrivedName else folder + EXT
            val kept = h.saveGtdr(keep, bytes) != null
            var failed = 0
            val items = files.map { (p, t) ->
                val n = p.substringAfterLast('/')
                if (!h.saveDr(folder, n, t)) failed++
                Item(n, label(n), t)
            }.sortedBy { rank(it.name) }
            results.clear()
            log.i { "$MARKER: $keep -> ${items.size} file(s) into ${h.drPlace(folder)}, $failed failed, GTDR kept=$kept" }
            Opened(folder, h.drPlace(folder), items,
                (if (failed > 0) "$failed file(s) could not be written to the folder -- they can still be restored here. " else "") +
                    (if (!kept) "The GTDR itself could not be kept in the GroupTrack folder." else ""))
        } catch (e: Exception) {
            log.e { "$MARKER: unpack of $arrivedName failed: ${e.message}" }
            Opened("", "", emptyList(), "Could not open $arrivedName: ${e.message}")
        }
    }

    /** THE per-file restore -- the same dispatch a tap on the file runs. */
    fun restore(item: Item): String = try {
        GtFileOpen.receive(GtMapHost.fileOpenHost(), item.name, item.text, bringForward = false).message.ifEmpty { "Done." }
    } catch (e: Exception) {
        log.e { "$MARKER: restore ${item.name} failed: ${e.message}" }
        "Could not restore: ${e.message}"
    }
}

/** DRZIP-2026-12-04: the GTDR restore checklist -- the files in the DR order, one RESTORE each. Opened by tapping a GTDR. */
@Composable
fun GtDrRestoreScreen(onDone: () -> Unit) {
    val o = GtDrPack.opened.value
    val n = GtDrPack.arrivals.value
    LaunchedEffect(n) {
        if (GtDrPack.opened.value == null) GtDrPack.opened.value = withContext(GtMapHost.io()) { GtDrPack.unpack() }
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDone,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GtScreenFrame("Restore " + (o?.title?.ifEmpty { null } ?: "disaster recovery"), "map.backup", onDone) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (o == null) Text("Unpacking…", color = Gt.accent, fontSize = 14.sp)
                else {
                    if (o.place.isNotEmpty()) {
                        Text("Unpacked into:", color = Gt.text, fontSize = 14.sp)
                        Text(o.place, color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                    if (o.note.isNotEmpty()) Text(o.note, color = Gt.bad, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    if (o.items.isNotEmpty()) Text("Restore one at a time, top to bottom — maps last. Each file is also in that folder, " +
                        "so it opens from your tablet's Files app too.", color = Gt.text, fontSize = 13.sp)
                    o.items.forEachIndexed { i, it ->
                        val said = GtDrPack.results[it.name]
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text((if (said != null) "☑ " else "☐ ") + (i + 1) + ". " + it.label, color = Gt.text, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            GtButton(if (said != null) "AGAIN" else "RESTORE", { GtDrPack.results[it.name] = GtDrPack.restore(it) })
                        }
                        Text(it.name, color = Gt.dim, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        if (said != null) Text(said, color = Gt.accent, fontSize = 13.sp)
                    }
                    GtButton("DONE", onDone)
                }
            }
        }
    }
}
