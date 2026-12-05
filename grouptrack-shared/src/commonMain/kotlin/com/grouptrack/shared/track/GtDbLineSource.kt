package com.grouptrack.shared.track

import androidx.sqlite.SQLiteConnection
import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.log.gtLogger

/**
 * MYCARTREC1-2026-12-05 (Fred 12-05 17:43 "lets put the my cart routine to bed", patch 1 of 4): THE KNOWN LINES (routes, tracks, trails)
 * the track rules read -- Android's DbLineSource (PANELMOVE3-2026-11-19, TRACKRULES-2026-10-19), MOVED AS IS to shared code: its SQL,
 * its WKT parse and its cache are rules; only "open the spatial database" is the platform's ([conn]).
 *   Android: DbLineSource = this, over SpatialDbManager's handle (GtAppDb.wrap -- the app's own handle, as before).
 *   iPad:    IosHkEnv sets TrackGrounds.source = this at startup, over a read-only connection to the same grouptrack_spatial.db --
 *            the iPad had NO source until now (RECAUDIT row 32 item 5): every route / trail rule ran blind.
 * The changes a move forces: ConcurrentHashMap -> a HashMap under [lock]; Cursor -> the SQLiteStatement the shared code uses
 * (arguments bound as TEXT, exactly as Android's rawQuery bound them; a NULL id or geometry is skipped, as getString(..) ?: continue).
 * The cache is keyed id + NUL + wkt.length and memoizes only the WKT -> Line PARSE: every query still goes to the database, so a
 * trail written during this session (RiderTrailWriter) is found by the next lookup with no restart (measured 11-19).
 * CODE RULE 1 ([conn] returning null): the database is not open (not imported yet, or failed to open) -- every lookup answers nothing.
 */
class GtDbLineSource(private val conn: () -> SQLiteConnection?) : LineSource {
    private val lock = GtLock()
    private val cache = HashMap<String, List<Line>>()
    private fun parse(id: String, wkt: String): List<Line> = lock.withLock {
        cache.getOrPut(id + "\u0000" + wkt.length) {
            if (cache.size > 2000) cache.clear()
            val body = when {
                wkt.startsWith("MULTILINESTRING(") -> wkt.removePrefix("MULTILINESTRING(").removeSuffix(")")
                wkt.startsWith("LINESTRING(") -> "(" + wkt.removePrefix("LINESTRING(").removeSuffix(")") + ")"
                else -> return@getOrPut emptyList()
            }
            body.split("),(").mapIndexedNotNull { k, part ->
                val pts = part.trim('(', ')').split(",").mapNotNull { c ->
                    val xy = c.trim().split(" ")
                    val lon = xy.getOrNull(0)?.toDoubleOrNull(); val lat = xy.getOrNull(1)?.toDoubleOrNull()
                    if (lon == null || lat == null) null else TrackPoint(lat, lon)
                }
                if (pts.size < 2) null else Line(if (k == 0) id else "$id#$k", pts)
            }
        }
    }
    private fun query(sql: String, args: Array<String>): List<Line> {
        return try {
            val db = conn() ?: return emptyList()
            val rows = ArrayList<Pair<String, String>>()
            lock.withLock {
                val st = db.prepare(sql)
                try {
                    args.forEachIndexed { i, a -> st.bindText(i + 1, a) }
                    while (st.step()) {
                        if (st.isNull(0) || st.isNull(1)) continue
                        rows.add(Pair(st.getText(0), st.getText(1)))
                    }
                } finally { st.close() }
            }
            val out = ArrayList<Line>()
            for ((id, g) in rows) out += parse(id, g)
            out
        } catch (e: Exception) { gtLogger("TRACKRULES").w { "TRACKRULES-2026-10-19 lookup failed: " + e.message }; emptyList() }
    }
    private fun box(s: Double, w: Double, n: Double, e: Double) = arrayOf(s.toString(), n.toString(), w.toString(), e.toString())
    override fun route(id: String): Line? = query("SELECT route_id, geometry FROM routes WHERE route_id = ?", arrayOf(id)).firstOrNull()
    override fun routesNear(s: Double, w: Double, n: Double, e: Double) =
        query("SELECT route_id, geometry FROM routes WHERE min_lat IS NOT NULL AND max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ? LIMIT 50", box(s, w, n, e))
    override fun tracksNear(s: Double, w: Double, n: Double, e: Double) =   // GAPFILL-2026-10-20
        query("SELECT track_id, geometry FROM tracks WHERE (type='TRACK' OR type IS NULL) AND min_lat IS NOT NULL AND max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ? LIMIT 50", box(s, w, n, e))
    override fun trailsNear(s: Double, w: Double, n: Double, e: Double) =
        query("SELECT trail_id, geometry FROM trails WHERE max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ? LIMIT 200", box(s, w, n, e))
}
