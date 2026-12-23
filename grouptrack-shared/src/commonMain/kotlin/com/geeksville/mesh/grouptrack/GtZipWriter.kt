package com.geeksville.mesh.grouptrack

import okio.buffer

/**
 * EXPORTZIP-2026-12-23 (Fred 12-23 09:55/09:56, S9): a standard .zip for people who do NOT use GroupTrack -- Export map features >
 * "Another app". Written ONE MEMBER AT A TIME like [GtDrFormat.Writer]: each member's text streams through a Deflater into its own
 * temp file while its CRC-32 and raw size are counted, then [finish] lays out local headers, data, central directory and end record.
 * SHARED code -- the same writer on Android and the iPad (Fred 12-23 08:52: no per-platform copies).
 * okio's Deflater writes a zlib stream (verified 12-23: members begin 0x78 0x9C); a ZIP member is RAW deflate, so the 2-byte zlib
 * header and the 4-byte Adler-32 trailer are dropped when the member is copied in.
 */
class GtZipWriter(private val fs: okio.FileSystem, tmpDir: okio.Path, private val stamp: String) {
    private class Part(val name: String, val raw: Long, val crc: Int, val path: okio.Path)
    private val parts = ArrayList<Part>()
    private val dir = tmpDir / ("z_" + kotlin.random.Random.nextLong().toString().replace('-', 'n'))

    /** [produce] writes the member's text and returns how many items it wrote; 0 = nothing, the member is dropped. */
    fun member(name: String, produce: (okio.BufferedSink) -> Int): Int {
        fs.createDirectories(dir)
        val p = dir / ("part_" + parts.size + ".z")
        val crc = CrcSink(okio.DeflaterSink(fs.sink(p), okio.Deflater()))
        val b = crc.buffer()
        val n = try { produce(b) } finally { b.close() }
        if (n > 0) parts.add(Part(name, crc.count, crc.value(), p)) else fs.delete(p)
        return n
    }

    val isEmpty: Boolean get() = parts.isEmpty()

    /** The .zip. Only the compressed members are in memory here; the temp files are removed. */
    fun finish(): ByteArray {
        val out = okio.Buffer()
        val central = okio.Buffer()
        val (time, date) = dosTime(stamp)
        try {
            for (pt in parts) {
                val total = fs.metadata(pt.path).size ?: 0L
                val clen = total - 6   // zlib = 2-byte header + raw deflate + 4-byte Adler-32
                val nameB = pt.name.encodeToByteArray()
                val offset = out.size
                out.writeIntLe(0x04034b50); out.writeShortLe(20); out.writeShortLe(0x0800); out.writeShortLe(8)   // 0x0800: UTF-8 name; 8: deflate
                out.writeShortLe(time); out.writeShortLe(date); out.writeIntLe(pt.crc); out.writeIntLe(clen.toInt()); out.writeIntLe(pt.raw.toInt())
                out.writeShortLe(nameB.size); out.writeShortLe(0); out.write(nameB)
                val src = fs.source(pt.path).buffer()
                try { src.skip(2); out.write(src, clen) } finally { src.close() }
                central.writeIntLe(0x02014b50); central.writeShortLe(20); central.writeShortLe(20); central.writeShortLe(0x0800); central.writeShortLe(8)
                central.writeShortLe(time); central.writeShortLe(date); central.writeIntLe(pt.crc); central.writeIntLe(clen.toInt()); central.writeIntLe(pt.raw.toInt())
                central.writeShortLe(nameB.size); central.writeShortLe(0); central.writeShortLe(0); central.writeShortLe(0); central.writeShortLe(0)
                central.writeIntLe(0); central.writeIntLe(offset.toInt()); central.write(nameB)
            }
            val cdOffset = out.size
            val cdSize = central.size
            out.writeAll(central)
            out.writeIntLe(0x06054b50); out.writeShortLe(0); out.writeShortLe(0); out.writeShortLe(parts.size); out.writeShortLe(parts.size)
            out.writeIntLe(cdSize.toInt()); out.writeIntLe(cdOffset.toInt()); out.writeShortLe(0)
        } finally {
            for (pt in parts) try { fs.delete(pt.path) } catch (e: Exception) { }
            try { fs.delete(dir) } catch (e: Exception) { }
        }
        return out.readByteArray()
    }

    private class CrcSink(private val d: okio.Sink) : okio.Sink {
        var count = 0L
        private var c = -1
        private val tmp = ByteArray(8192)
        fun value(): Int = c.inv()
        override fun write(source: okio.Buffer, byteCount: Long) {
            val peek = source.peek()
            var left = byteCount
            while (left > 0) {
                val k = peek.read(tmp, 0, minOf(tmp.size.toLong(), left).toInt())
                if (k <= 0) break
                for (i in 0 until k) c = CRC_TABLE[(c xor tmp[i].toInt()) and 0xff] xor (c ushr 8)
                left -= k
            }
            count += byteCount
            d.write(source, byteCount)
        }
        override fun flush() = d.flush()
        override fun timeout(): okio.Timeout = d.timeout()
        override fun close() = d.close()
    }

    private companion object {
        val CRC_TABLE = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if ((c and 1) != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1) }
            c
        }
        /** "yyyy-MM-dd_HHmm" -> (DOS time, DOS date); 1980-01-01 00:00 if it does not parse */
        fun dosTime(s: String): Pair<Int, Int> = try {
            val y = s.substring(0, 4).toInt(); val mo = s.substring(5, 7).toInt(); val d = s.substring(8, 10).toInt()
            val h = s.substring(11, 13).toInt(); val mi = s.substring(13, 15).toInt()
            ((h shl 11) or (mi shl 5)) to (((y - 1980) shl 9) or (mo shl 5) or d)
        } catch (e: Exception) { 0 to 0x21 }
    }
}
