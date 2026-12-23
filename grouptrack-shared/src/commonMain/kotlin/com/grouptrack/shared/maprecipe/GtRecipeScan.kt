package com.grouptrack.shared.maprecipe

import com.grouptrack.shared.log.gtLogger

/**
 * RECIPEPORT-2026-12-23 (S8): the daily recipe's boxes -- Android's ConvoyDownloadQueue.deriveScan (RECIPESCAN-2026-10-30, Fred 10:43:
 * "we have map areas downloaded in boxed segments") MOVED to shared, line for line, so Android and the iPad build the SAME recipe.
 * Each zoom level of the store is read ONCE, grouped by the ~10 km square (z12 tile) its tiles fall in. Occupied squares are joined into
 * rectangles: a run of neighbouring squares along a row; the same run on the next row extends the same rectangle. Levels below z12 do not
 * place boxes. [countByParent] is the shared tile store's (GtMBTiles.countByParent): rows of (parent x, parent y, stored tiles).
 * ⚠ ORDER: the same HashMap/ArrayList sequence as Android's, so on Android the boxes come out in the same order (the recipe file is
 * byte-identical -- RECIPEPORT's check proves it on the device).
 */
object GtRecipeScan {
    private val log = gtLogger("DownloadQueue")   // the Android tag, so the log reads the same

    fun derive(slotName: String, levels: List<Int>, countByParent: (String, Int, Int) -> List<LongArray>): GtRecipeResult? {
        if (levels.isEmpty()) return null
        val cellZ = minOf(12, levels.max())
        val cells = HashMap<Long, Long>()   // (x shl 32) or y  ->  stored tiles in that square
        for (z in levels) {
            if (z < cellZ) continue
            for (r in countByParent(slotName, z, z - cellZ)) {
                val k = (r[0] shl 32) or r[1]
                cells[k] = (cells[k] ?: 0L) + r[2]
            }
        }
        if (cells.isEmpty()) {
            log.i { "RECIPESCAN-2026-10-30 $slotName: nothing stored at z$cellZ or above" }
            return null
        }
        val grouped = cells.keys.groupBy({ it and 0xffffffffL }, { it ushr 32 })
        val boxes = ArrayList<LongArray>()            // x0, x1, y0, y1, stored tiles  (z = cellZ)
        var open = HashMap<Pair<Long, Long>, LongArray>()
        var prevY = Long.MIN_VALUE
        for (y in grouped.keys.sorted()) {            // Android: toSortedMap() -- the same ascending rows
            val xs = grouped.getValue(y)
            val runs = ArrayList<Pair<Long, Long>>()
            var s = -1L; var p = -2L
            for (x in xs.sorted()) {
                if (x != p + 1) { if (s >= 0) runs.add(Pair(s, p)); s = x }
                p = x
            }
            runs.add(Pair(s, p))
            val next = HashMap<Pair<Long, Long>, LongArray>()
            for (r in runs) {
                var n = 0L
                for (x in r.first..r.second) n += cells[(x shl 32) or y] ?: 0L
                val b = if (y == prevY + 1) open.remove(r) else null
                if (b != null) { b[3] = y; b[4] += n; next[r] = b }
                else next[r] = longArrayOf(r.first, r.second, y, y, n)
            }
            boxes.addAll(open.values)      // runs not repeated on this row are finished
            open = next
            prevY = y
        }
        boxes.addAll(open.values)
        val total = boxes.sumOf { it[4] }
        log.i { "RECIPESCAN-2026-10-30 $slotName: ${cells.size} occupied z$cellZ squares -> ${boxes.size} box(es), $total stored tile(s)" }
        return GtRecipeResult(slotName, cellZ, levels, boxes, 0, total)
    }
}
