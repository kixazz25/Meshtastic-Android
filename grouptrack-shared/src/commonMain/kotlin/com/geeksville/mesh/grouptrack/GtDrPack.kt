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
    /** GTGX-2026-12-23 (Fred 09:16): the .gtgx share file -- GPX features for another GroupTrack user. Same layout, its own signature. */
    const val SIGNATURE_GX = "GTGX1\n"

    /**
     * STREAMPACK-2026-12-23 (Fred 12-23 09:12/09:34): members written ONE AT A TIME. Each member's text streams through a Deflater into
     * its own temp file (its raw size counted as it passes), then [finish] lays the members out exactly as [write] does -- the format is
     * unchanged, so every existing reader opens it. Nothing holds a whole member: [write] built every member in memory, and the export's
     * combined GPX hit OutOfMemoryError on Droid 1 (12-23 09:31, a 122 MB allocation, 2 tracks lost).
     */
    class Writer(private val fs: okio.FileSystem, private val tmpDir: okio.Path, private val signature: String, private val folder: String) {
        private class Part(val name: String, val raw: Long, val path: okio.Path)
        private val parts = ArrayList<Part>()
        // its OWN temp folder: an export and a DR save running together never share part files
        private val dir = tmpDir / ("w_" + kotlin.random.Random.nextLong().toString().replace('-', 'n'))
        /** [produce] writes the member's text into the sink and returns how many items it wrote; 0 = nothing, the member is dropped. */
        fun member(name: String, produce: (okio.BufferedSink) -> Int): Int {
            fs.createDirectories(dir)
            val p = dir / ("part_" + parts.size + ".z")
            val counter = CountingSink(okio.DeflaterSink(fs.sink(p), okio.Deflater()))
            val b = counter.buffer()
            val n = try { produce(b) } finally { b.close() }
            if (n > 0) parts.add(Part(name, counter.count, p)) else fs.delete(p)
            return n
        }
        val isEmpty: Boolean get() = parts.isEmpty()
        /** The packed file. Only the compressed members are in memory here; the temp files are removed. */
        fun finish(): ByteArray {
            val out = okio.Buffer().writeUtf8(signature)
            fun str(s: String) { val bb = s.encodeToByteArray(); out.writeShort(bb.size); out.write(bb) }
            str(folder)
            try {
                for (pt in parts) {
                    val clen = fs.metadata(pt.path).size ?: 0L
                    str(pt.name); out.writeInt(pt.raw.toInt()); out.writeInt(clen.toInt())
                    val src = fs.source(pt.path)
                    try { out.writeAll(src) } finally { src.close() }
                }
            } finally { for (pt in parts) try { fs.delete(pt.path) } catch (e: Exception) { }; try { fs.delete(dir) } catch (e: Exception) { } }
            return out.readByteArray()
        }
    }
    private class CountingSink(private val d: okio.Sink) : okio.Sink {
        var count = 0L
        override fun write(source: okio.Buffer, byteCount: Long) { count += byteCount; d.write(source, byteCount) }
        override fun flush() = d.flush()
        override fun timeout(): okio.Timeout = d.timeout()
        override fun close() = d.close()
    }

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

    /**
     * UNPACKDISK-2026-12-23 (S4): [src] unpacked ONE MEMBER AT A TIME into [destDir] -- each member's deflated bytes copied to a temp file in
     * 64 KB pieces, then inflated straight into its own file; its size is checked against the header. Nothing holds a whole member.
     * Returns the folder and each member (its name in the pack, its file). Throws on a file that is not a GTDR/GTGX, or a damaged one.
     */
    fun unpackTo(fs: okio.FileSystem, src: okio.Path, destDir: okio.Path): Pair<String, List<Pair<String, okio.Path>>> {
        fs.createDirectories(destDir)
        val out = ArrayList<Pair<String, okio.Path>>()
        val s = fs.source(src).buffer()
        var folder = ""   // UNPACKFIX-2026-12-23: declared outside the try -- it is returned after it
        try {
            val sig = s.readUtf8(SIGNATURE.length.toLong())
            if (sig != SIGNATURE && sig != SIGNATURE_GX) throw IllegalArgumentException("not a GTDR or GTGX file")
            fun str(): String = s.readUtf8(s.readShort().toLong() and 0xffffL)
            folder = str()
            while (!s.exhausted()) {
                val name = str(); val len = s.readInt().toLong() and 0xffffffffL; val clen = s.readInt().toLong() and 0xffffffffL
                val safe = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9 ._()-]"), "_").ifBlank { "member_" + out.size }
                val z = destDir / ("$safe.z")
                val zs = fs.sink(z).buffer()
                try {
                    var left = clen
                    while (left > 0) {
                        val n = s.read(zs.buffer, minOf(left, 65536L))
                        if (n < 0) throw IllegalArgumentException("$name is cut short")
                        left -= n; zs.emitCompleteSegments()
                    }
                } finally { zs.close() }
                val dest = destDir / safe
                val inf = okio.InflaterSource(fs.source(z), okio.Inflater()).buffer()
                val ds = fs.sink(dest).buffer()
                val got = try { ds.writeAll(inf) } finally { inf.close(); ds.close() }
                fs.delete(z)
                if (got != len) throw IllegalArgumentException("$name is damaged ($len bytes expected, $got found)")
                out.add(name to dest)
            }
        } finally { s.close() }
        return folder to out
    }

    /** The folder and its files (name to text). Throws on a file that is not a GTDR, or a damaged one. */
    fun read(bytes: ByteArray): Pair<String, List<Pair<String, String>>> {
        val src = okio.Buffer().write(bytes)
        val sig = if (src.size >= SIGNATURE.length) src.readUtf8(SIGNATURE.length.toLong()) else ""
        if (sig != SIGNATURE && sig != SIGNATURE_GX) throw IllegalArgumentException("not a GTDR or GTGX file")   // GTGX-2026-12-23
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
    fun isGtdr(head: ByteArray): Boolean =   // GTGX-2026-12-23: "GTDR" (a DR backup) or "GTGX" (a .gtgx share) -- both GroupTrack packs
        head.size >= 4 && head[0] == 0x47.toByte() && head[1] == 0x54.toByte() &&
            ((head[2] == 0x44.toByte() && head[3] == 0x52.toByte()) || (head[2] == 0x47.toByte() && head[3] == 0x58.toByte()))

    class Item(val name: String, val label: String, val path: okio.Path)   // UNPACKDISK-2026-12-23: the member's FILE, not its text
    class Opened(val title: String, val place: String, val items: List<Item>, val note: String)

    private var arrivedPath = ""
    var arrivedName = ""
    /** Bumped by every arrival, so a second GTDR re-unpacks while the screen is already open. */
    val arrivals = mutableStateOf(0)
    val opened = mutableStateOf<Opened?>(null)
    /** A row's last restore message, by file name. */
    val results = mutableStateMapOf<String, String>()

    /** A GTDR opened with GroupTrack: [path] is the platform's local copy, [name] the name it arrived with.
     *  DRLANE-2026-12-23 (Fred 10:56: refuse, do not queue): false = an import or an unpack holds the lane -- nothing replaced, nothing
     *  started; the caller shows GtImportLane.busyMessage(). Before this a second .gtdr/.gtgx waited and then ran (iPad 16:16). */
    fun arrived(path: String, name: String): Boolean {
        if (com.geeksville.mesh.convoy.GtImportLane.blocked) { log.w { "DRLANE-2026-12-23: $name refused -- an import or a restore is open" }; return false }
        com.geeksville.mesh.convoy.GtImportLane.restore.value = name   // DRSESSION-2026-12-23: the flag goes up BEFORE the unpack
        arrivedPath = path; arrivedName = name
        opened.value = null
        arrivals.value = arrivals.value + 1
        GtArea.ready.value = "drrestore"
        log.i { "$MARKER: $name arrived -> the restore checklist" }
        return true
    }
    private const val MARKER = "DRZIP-2026-12-04"

    /** Unpacks the arrived GTDR: a copy of the GTDR into the GroupTrack folder, then each file into GroupTrack/<its folder>. */
    fun unpack(): Opened {
        val h = GtMapHost
        return try {
            // UNPACKDISK-2026-12-23: streamed to files under the app's temp folder (the last unpack is cleared first)
            val fs = okio.FileSystem.SYSTEM
            val base = okio.FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "gt_unpack"
            try { fs.deleteRecursively(base) } catch (e: Exception) { }
            val (folder, files) = try { GtDrFormat.unpackTo(fs, arrivedPath.toPath(), base / ("u_" + kotlin.random.Random.nextLong().toString().replace('-', 'n'))) }
                catch (e: Exception) { log.w { "$MARKER: ${e.message}" }; "" to emptyList() }
            if (!folder.startsWith("GTDR ") && !folder.startsWith("GTGX ")) {   // GTGX-2026-12-23: a .gtgx unpacks the same way
                log.w { "$MARKER: $arrivedName holds no GTDR folder -- not unpacked" }
                return Opened("", "", emptyList(), "This file is not a GroupTrack disaster recovery file (no GTDR folder inside).")
            }
            val ext = if (folder.startsWith("GTGX ")) ".gtgx" else EXT   // GTGX-2026-12-23
            val keep = if (arrivedName.endsWith(ext, ignoreCase = true)) arrivedName else folder + ext
            val kept = h.saveGtdr(keep, fs.read(arrivedPath.toPath()) { readByteArray() }) != null   // the pack itself (compressed) is kept
            var failed = 0
            val items = files.map { (p, f) ->
                val n = p.substringAfterLast('/')
                if (!h.saveDrFile(folder, n, f)) failed++   // UNPACKDISK-2026-12-23: copied from the file
                Item(n, label(n), f)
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
        GtFileOpen.receiveFile(GtMapHost.fileOpenHost(), item.name, item.path, bringForward = false).message.ifEmpty { "Done." }   // UNPACKDISK-2026-12-23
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
    val mode = androidx.compose.runtime.remember(n) { mutableStateOf("") }   // DRAUTO-2026-12-24: "" = ask, "assisted", "auto"
    // DRSESSION-2026-12-23: the flag comes down when the checklist closes -- DONE, the X or back all leave the composition
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { com.geeksville.mesh.convoy.GtImportLane.restore.value = "" } }
    LaunchedEffect(n) {
        // DRLANE-2026-12-23: the unpack holds the lane too, so a file opened while it runs is refused, not queued
        if (GtDrPack.opened.value == null && com.geeksville.mesh.convoy.GtImportLane.tryStart("unpacking " + GtDrPack.arrivedName)) {
            try { GtDrPack.opened.value = withContext(GtMapHost.io()) { GtDrPack.unpack() } }
            finally { com.geeksville.mesh.convoy.GtImportLane.end() }
        }
    }
    // DRNOW-2026-12-24: closed only by DONE, the X, OK/CLOSE -- never by a tap outside; a close by the window itself is logged
    androidx.compose.ui.window.Dialog(onDismissRequest = { gtLogger("DrPack").w { "DRNOW-2026-12-24: restore window dismissed by the window (back)" }; onDone() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        GtScreenFrame("Restore " + (o?.title?.ifEmpty { null } ?: "disaster recovery"), "map.backup", onDone) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (o == null) Text("Unpacking…", color = Gt.accent, fontSize = 14.sp)
                else if (o.items.isNotEmpty() && mode.value == "") GtDrModeChoice(o) { mode.value = it }   // DRAUTO-2026-12-24
                else if (mode.value == "auto") GtDrAutoOpened(o, onDone)   // DRAUTO-2026-12-24
                else {
                    if (o.place.isNotEmpty()) {
                        Text("Unpacked into:", color = Gt.text, fontSize = 14.sp)
                        Text(o.place, color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                    if (o.note.isNotEmpty()) Text(o.note, color = Gt.bad, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    if (com.geeksville.mesh.convoy.GtImportLane.busy) Text(com.geeksville.mesh.convoy.GtImportLane.busyMessage()   // IMPORTLANE-2026-12-23
                        .replace("Open this file again when it finishes.", "RESTORE is available when it finishes."), color = Gt.bad, fontSize = 13.sp)
                    if (o.items.isNotEmpty()) Text("Restore one at a time, top to bottom — maps last. Each file is also in that folder, " +
                        "so it opens from your tablet's Files app too.", color = Gt.text, fontSize = 13.sp)
                    o.items.forEachIndexed { i, it ->
                        val said = GtDrPack.results[it.name]
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text((if (said != null) "☑ " else "☐ ") + (i + 1) + ". " + it.label, color = Gt.text, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            GtButton(if (said != null) "AGAIN" else "RESTORE", { GtDrPack.results[it.name] = GtDrPack.restore(it) },
                                enabled = !com.geeksville.mesh.convoy.GtImportLane.busy)   // IMPORTLANE-2026-12-23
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
