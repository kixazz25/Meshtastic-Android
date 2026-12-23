package com.grouptrack.shared.imports

import okio.BufferedSource
import okio.FileSystem
import okio.Path
import okio.buffer

/**
 * STREAMGPX-2026-12-23 (Fred 12-23 09:12, 09:43: "process one gpx item from a multiple item file one at a time and release memory").
 * Reads a GPX file as a STREAM and hands back its <trk>, <wpt> or <rte> elements ONE AT A TIME, in file order. Memory holds one
 * element plus a 64 KB read window -- never the file. GtGpxImport read the whole file into one String (fs.read { readUtf8() }) and ran
 * regexes over it, although its own comment said "STREAMED ... never held in memory": the 12-08 DR tracks file is 32.2 MB of text,
 * and the 2015 iPad froze importing it (12-22).
 * Chunks are cut on a UTF-8 character boundary, so a name with an accent is never split. A start tag is "<tag" followed by a space or
 * ">" -- "<trkseg>", "<trkpt" and "<rtept" never match. A truncated element at the end of the file is not handed back.
 */
object GtGpxStream {
    private const val CHUNK = 65536L

    /** The first few KB of [file] -- what a file-level check needs (GtGpxParse.trailMarked reads the first 600 chars). */
    fun head(fs: FileSystem, file: Path): String {
        val src = fs.source(file).buffer()
        try { return readChunk(src, 4096L) ?: "" } finally { src.close() }
    }

    /** Every <[tag] ...>...</[tag]> element of [file], one at a time. The file is closed when the sequence ends. */
    fun elements(fs: FileSystem, file: Path, tag: String): Sequence<String> = sequence {
        val open = Regex("<" + tag + "[\\s>]")
        val close = "</" + tag + ">"
        val src = fs.source(file).buffer()
        try {
            val buf = StringBuilder()
            var eof = false
            while (true) {
                val m = open.find(buf)
                if (m == null) {
                    // keep a short tail -- a start tag can straddle two chunks
                    val keep = tag.length + 2
                    if (buf.length > keep) buf.deleteRange(0, buf.length - keep)
                    if (eof) break
                    val c = readChunk(src, CHUNK)
                    if (c == null) { eof = true; continue }
                    buf.append(c); continue
                }
                val start = m.range.first
                var from = start
                var end = buf.indexOf(close, from)
                while (end < 0 && !eof) {
                    from = maxOf(start, buf.length - close.length)
                    val c = readChunk(src, CHUNK)
                    if (c == null) eof = true else buf.append(c)
                    end = buf.indexOf(close, from)
                }
                if (end < 0) break   // a truncated element at the end of the file
                val stop = end + close.length
                val el = buf.substring(start, stop)
                buf.deleteRange(0, stop)
                yield(el)
            }
        } finally { src.close() }
    }

    /** The text between an element's opening tag and its closing tag. */
    fun inner(element: String, tag: String): String {
        val a = element.indexOf('>')
        val b = element.lastIndexOf("</" + tag + ">")
        return if (a < 0 || b <= a) "" else element.substring(a + 1, b)
    }

    /** Up to [max] bytes as text, never cutting a UTF-8 character in two. null = the end of the file. */
    private fun readChunk(src: BufferedSource, max: Long): String? {
        if (!src.request(1)) return null
        src.request(max)
        val have = src.buffer.size
        var n = minOf(max, have)
        if (n < have) { while (n > 0 && (src.buffer[n].toInt() and 0xC0) == 0x80) n-- }
        if (n == 0L) n = minOf(max, have)
        return src.readUtf8(n)
    }
}
