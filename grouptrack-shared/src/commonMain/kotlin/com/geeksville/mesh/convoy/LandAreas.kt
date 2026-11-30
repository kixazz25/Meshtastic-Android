// LANDSHARE-2026-11-30: moved from app/ to commonMain, same package -- every call site's type names are unchanged; Android keeps
// its own call shapes as extensions in app/.../convoy/LandAreas.kt. Bodies carried from 2.7e; the primitives are inserted.
package com.geeksville.mesh.convoy

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.grouptrack.shared.imports.GtHttp
import com.grouptrack.shared.imports.GtImportEnv
import com.grouptrack.shared.imports.GtTrailImport
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtJava
import com.grouptrack.shared.text.GtMath
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs
import kotlin.math.floor
import com.grouptrack.shared.text.GtJavaParse
import kotlin.math.sqrt
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/**
 * PADUSLAND-2026-11-02 -- public, restricted and non-federal LAND AREAS from the state's saved PAD-US zip (USGS PAD-US 4.1).
 *
 * Fred 11-02: "public areas will display with a light green color and restricted areas a faint red stripe" / "we need the polyline
 * stored anyway ... public land accessible and public land restricted from motorized access. same database drives display actions and
 * route scoring limitations" / "if a trail is motorized and exists in a now restricted area access has now been taken away".
 *
 * ONE TABLE, land_areas (spatial database), drives step 8's public / private / restricted AND (later) the map's green / red areas, the
 * area panel and route scoring. Built on the tablet from the zip the import saved in states/<state>/ -- once per zip: land_sources
 * records which zip (and its date) each state's rows came from; a new zip rebuilds that state.
 *
 * FROM THE ZIP (two KMZ files inside it; each Placemark carries its fields in an HTML table in <description>):
 *   Fee         -- who OWNS the land.  Own_Type FED / STAT / LOC / DIST -> kind PUBLIC; anything else (PVT, NGO, TRIB, JNT, UNK...)
 *                  -> kind NONFED, kept only so a restricted area can exclude the non-federal land inside it.
 *   Designation -- Des_Tp WA (wilderness), WSA (wilderness study area), SW (state wilderness) -> kind RESTRICTED: closed to motor
 *                  vehicles, open on foot / bike / horse. Other designations are not stored (yet).
 * Outlines are simplified to ~30 m (Douglas-Peucker, [TOL] degrees) -- the Python model (11-02): Utah ~4 MB.
 * RINGS: polygons joined by '|', a polygon's rings by ';' (first = outer, then holes), a ring "x y,x y,..." (lon lat, 5 decimals).
 *
 * COVERAGE: land_sources also holds each state's box (the union of its geofabrik_states.json rows). Step 8 reads "no public area
 * under this trail" as PRIVATE ONLY inside a covered state -- a state with no PAD-US data stays all PUBLIC (Fred's default).
 */
object LandAreas {
    private const val TAG = "LandAreas"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's
    private const val TOL = 0.0003            // ~30 m
    private const val CELL = 0.05             // grid cell, degrees (~3.5 mi) -- as step 8's old index
    val PUBLIC_OWN = setOf("FED", "STAT", "LOC", "DIST")
    val RESTRICTED_DES = setOf("WA", "WSA", "SW")

    // bits returned by LandIndex.kindsAt
    const val B_PUBLIC = 1
    const val B_NONFEDERAL = 2   // public non-FED (state, local, district) or NONFED -- excluded from a restricted area
    const val B_RESTRICTED = 4

    fun createTables(db: SQLiteConnection) {
        db.execSQL("CREATE TABLE IF NOT EXISTS land_areas (area_id INTEGER PRIMARY KEY, state_code TEXT NOT NULL, kind TEXT NOT NULL, " +
            "own_type TEXT, own_name TEXT, mang_name TEXT, des_type TEXT, des_name TEXT, unit_name TEXT, pub_access TEXT, gap_sts TEXT, " +
            "acres REAL, min_lat REAL, max_lat REAL, min_lon REAL, max_lon REAL, rings TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_land_state_bbox ON land_areas(state_code, min_lat, max_lat, min_lon, max_lon)")
        db.execSQL("CREATE TABLE IF NOT EXISTS land_meta (k TEXT PRIMARY KEY, v TEXT)")   // RSTSEG-2026-11-02: the land-rules version
        db.execSQL("CREATE TABLE IF NOT EXISTS land_sources (state_code TEXT PRIMARY KEY, zip_path TEXT, zip_mtime INTEGER, built_at TEXT, " +
            "public_n INTEGER, restricted_n INTEGER, nonfed_n INTEGER, s REAL, w REAL, n REAL, e REAL)")
    }

    /**
     * Build land_areas for every state of the run whose PAD-US zip is saved and not yet built from (or built from an older zip).
     * Returns true when any state was (re)built -- the caller then classifies EVERY trail, not only the new ones.
     */
    fun ensure(env: GtImportEnv, db: SQLiteConnection, states: List<GeofabrikState>, pagesFor: (String, String) -> Path,
               onStep: (String) -> Unit): Boolean {   // LANDSHARE-2026-11-30: pagesFor = StateData.landPages
        createTables(db)
        var rebuilt = false
        // INHOLDING-2026-11-02: a changed land RULE also rebuilds every state's areas from its saved zip (the rules decide what is stored)
        createTables(db)
        val rulesNow = db.rawQuery("SELECT v FROM land_meta WHERE k='rules'", null).useRows { if (it.moveToFirst()) it.getString(0) else "" }
        val rulesChanged = rulesNow != RULES.toString()
        for ((code, rows) in states.filter { it.landCode.isNotEmpty() }.groupBy { it.landCode }) {
            val gs = rows.first()
            val folder = gs.parentState?.lowercase()?.replace(' ', '-') ?: gs.slug
            val zip = pagesFor(folder, code)   // PADUSSVC-2026-11-02: the service pages, not the zip
            if (!env.files.fs.exists(zip) || env.files.fs.len(zip) < 10_000L) { log.w { "PADUSLAND $code: no PAD-US data at $zip -- this state stays all PUBLIC" }; continue }
            val have = db.rawQuery("SELECT zip_mtime FROM land_sources WHERE state_code=?", arrayOf(code)).useRows { if (it.moveToFirst()) it.getLong(0) else 0L }
            if (have == env.files.lastModified(zip) && !rulesChanged) { log.i { "PADUSLAND $code: land areas already built from this zip" }; continue }   // INHOLDING-2026-11-02
            // the state's box: every geofabrik row of this code (California's two halves)
            val all = GeofabrikCatalog.load { env.platform.readAsset("geofabrik_states.json") }.filter { it.landCode == code }
            val box = doubleArrayOf(all.minOf { it.bboxSouth }, all.minOf { it.bboxWest }, all.maxOf { it.bboxNorth }, all.maxOf { it.bboxEast })
            buildFromPages(env, db, code, zip, box, onStep)   // PADUSSVC-2026-11-02
            rebuilt = true
        }
        // RSTSEG-2026-11-02: a changed land RULE needs every trail classified again, exactly as new land data does
        val have = db.rawQuery("SELECT v FROM land_meta WHERE k='rules'", null).useRows { if (it.moveToFirst()) it.getString(0) else "" }
        if (have != RULES.toString()) {
            db.execSQL("INSERT OR REPLACE INTO land_meta (k, v) VALUES ('rules', ?)", arrayOf<Any?>(RULES.toString()))
            log.i { "RSTSEG: land rules $have -> $RULES -- every trail is classified again" }
            rebuilt = true
        }
        return rebuilt
    }

    /** RSTSEG-2026-11-02: the land-rules version. Bump when step 8's land rules change. 2 = restricted by segment, 15 m margin. */
    const val RULES = 5   // INHOLDING-2026-11-02: 3 = inholdings not restricted; RSTOPEN-2026-11-02: 4 = open_geom stored; PADUSSVC-2026-11-02: 5 = from the USGS service
    /** RSTSEG-2026-11-02: how far inside a restricted area a point must be (metres) -- the boundary / cherry-stem margin. */
    const val DEEP_M = 15.0

    /** Simplify and encode; null when nothing survives. Second = [minX, minY, maxX, maxY]. */
    private fun encode(polys: List<List<DoubleArray>>): Pair<String, DoubleArray>? {
        val sb = StringBuilder()
        var minX = 999.0; var minY = 999.0; var maxX = -999.0; var maxY = -999.0
        var nPoly = 0
        for (poly in polys) {
            if (poly.isEmpty()) continue
            val outer = simplify(poly[0])
            if (outer.size < 8) continue                     // the outer ring must survive; holes that do not are dropped
            val rings = listOf(outer) + poly.drop(1).map { simplify(it) }.filter { it.size >= 8 }
            if (nPoly > 0) sb.append('|')
            rings.forEachIndexed { ri, r ->
                if (ri > 0) sb.append(';')
                var i = 0
                while (i < r.size) {
                    if (i > 0) sb.append(',')
                    val x = GtJava.round(r[i] * 1e5) / 1e5; val y = GtJava.round(r[i + 1] * 1e5) / 1e5   // LANDRULE4-2026-11-30: java.lang.Math.round
                    sb.append(GtJava.jd(x)).append(' ').append(GtJava.jd(y))   // LANDSHARE-2026-11-30: Double.toString
                    if (ri == 0) { if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y }
                    i += 2
                }
            }
            nPoly++
        }
        return if (nPoly == 0) null else Pair(sb.toString(), doubleArrayOf(minX, minY, maxX, maxY))
    }

    /** Douglas-Peucker on a flat [x,y,...] ring, tolerance [TOL] degrees. */
    private fun simplify(r: DoubleArray): DoubleArray {
        val n = r.size / 2
        if (n <= 4) return r
        val keep = BooleanArray(n); keep[0] = true; keep[n - 1] = true
        val stack = ArrayDeque<IntArray>(); stack.addLast(intArrayOf(0, n - 1))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast().let { it[0] to it[1] }
            if (b <= a + 1) continue
            val ax = r[2 * a]; val ay = r[2 * a + 1]; val bx = r[2 * b]; val by = r[2 * b + 1]
            val dx = bx - ax; val dy = by - ay; val len2 = dx * dx + dy * dy
            var best = -1.0; var bi = -1
            for (i in a + 1 until b) {
                val px = r[2 * i]; val py = r[2 * i + 1]
                val d = if (len2 == 0.0) GtMath.hypot(px - ax, py - ay)
                        else abs(dy * px - dx * py + bx * ay - by * ax) / sqrt(len2)
                if (d > best) { best = d; bi = i }
            }
            if (best > TOL) { keep[bi] = true; stack.addLast(intArrayOf(a, bi)); stack.addLast(intArrayOf(bi, b)) }
        }
        val out = ArrayList<Double>(n)
        for (i in 0 until n) if (keep[i]) { out.add(r[2 * i]); out.add(r[2 * i + 1]) }
        return out.toDoubleArray()
    }

    // ── PADUSSVC-2026-11-02: PAD-US 4.1 from the USGS web service ──────────────────────────────────────

    /** USGS "PAD-US Protection Mechanism Category" -- the PAD-US 4.1 COMBINED layer (ownership + designations), public. */
    const val SERVICE = "https://services.arcgis.com/v01gqwM5QqNysAAi/arcgis/rest/services/Protection_Mechanism_Category_PADUS/FeatureServer/0/query"
    private const val FIELDS = "FeatClass,Own_Type,Own_Name,Mang_Name,Des_Tp,Unit_Nm,Pub_Access,GAP_Sts,GIS_Acres"
    private val DES_NAME = mapOf("WA" to "Wilderness Area", "WSA" to "Wilderness Study Area", "SW" to "State Wilderness")

    /** One state: its ownership areas, and its wilderness / WSA / state wilderness designations -- everything the land build uses. */
    private fun whereFor(code: String) = "State_Nm='$code' AND (FeatClass='Fee' OR (FeatClass='Designation' AND Des_Tp IN ('WA','WSA','SW')))"

    // LANDSHARE-2026-11-30: the text GET is GtHttp (Android GtHttpAndroid: connect 15 s, User-Agent GroupTrack/2.5, a non-2xx
    // logged with its body, null on any failure). Read timeout kept at 180 s.
    private fun httpText(http: GtHttp, url: String): String? = http.get(url, 180_000)

    /**
     * Fetch state [code] from the service into [dest] (one JSON page per line, written as .part and renamed only when whole):
     * counted first, 2,000 areas a page (halved on a failed page), simplified by the server to ~30 m. [stop] is checked between
     * pages; [onPage] (pages, areas so far, areas expected). False when it cannot get them all.
     */
    fun fetchState(http: GtHttp, fs: FileSystem, code: String, dest: Path, stop: () -> Boolean, onPage: (Int, Int, Int) -> Unit): Boolean {
        fun enc(s: String) = GtTrailImport.urlEncode(s)
        val base = SERVICE + "?where=" + enc(whereFor(code))
        val expected = httpText(http, "$base&returnCountOnly=true&f=json")?.let { try { GtOrgJson.optInt(GtOrgJson.parse(it) as JsonObject, "count", -1) } catch (e: Exception) { -1 } } ?: -1
        if (expected <= 0) { log.e { "PADUSSVC $code: the service gave no count ($expected)" }; return false }
        log.i { "PADUSSVC $code: $expected areas to fetch" }
        val part = (dest.toString() + ".part").toPath()
        part.parent?.let { fs.createDirectories(it) }; fs.delete(part, mustExist = false)
        var offset = 0; var pages = 0; var got = 0; var size = 2000
        try {
            fs.sink(part).buffer().use { w ->
                while (got < expected) {
                    if (stop()) throw okio.IOException("stopped by the rider")
                    val json = httpText(http, base + "&outFields=" + enc(FIELDS) + "&maxAllowableOffset=0.0003&geometryPrecision=5&outSR=4326" +
                        "&orderByFields=OBJECTID&resultOffset=$offset&resultRecordCount=$size&f=geojson")
                    val root = if (json == null) null else try { GtOrgJson.parse(json) as? JsonObject } catch (e: Exception) { null }
                    val feats = root?.get("features") as? JsonArray
                    if (root == null || feats == null || root.containsKey("error")) {
                        if (size > 100) { size /= 2; log.w { "PADUSSVC $code: page at $offset failed -- retrying at $size" }; continue }
                        log.e { "PADUSSVC $code: page at $offset failed -- giving up ($got of $expected)" }; return false
                    }
                    val n = feats.size
                    if (n == 0) break
                    w.writeUtf8(json!!.replace('\n', ' ').replace('\r', ' ')); w.writeUtf8("\n")
                    pages++; got += n; offset += n
                    onPage(pages, got, expected)
                }
            }
        } catch (e: Exception) {
            log.w { "PADUSSVC $code: ${e::class.simpleName} ${e.message}" }
            fs.delete(part, mustExist = false); return false
        }
        if (got < expected) { log.e { "PADUSSVC $code: only $got of $expected -- not saved" }; fs.delete(part, mustExist = false); return false }
        fs.delete(dest, mustExist = false)
        val ok = try { fs.atomicMove(part, dest); true } catch (e: Exception) { false }
        log.i { "PADUSSVC $code: $pages page(s), $got areas saved -> $dest (${fs.len(dest) / 1_048_576} MB) ok=$ok" }
        return ok
    }

    /** GeoJSON Polygon / MultiPolygon -> polygons, each a list of rings (flat x,y arrays; first ring outer). */
    private fun geoPolys(g: JsonObject?): List<List<DoubleArray>> {
        if (g == null) return emptyList()
        val c = g["coordinates"] as? JsonArray ?: return emptyList()
        fun ring(a: JsonArray): DoubleArray { val o = DoubleArray(a.size * 2); for (i in 0 until a.size) { val p = a[i] as JsonArray; o[2 * i] = GtOrgJson.optDouble(p, 0); o[2 * i + 1] = GtOrgJson.optDouble(p, 1) }; return o }
        fun poly(a: JsonArray): List<DoubleArray> = (0 until a.size).map { ring(a[it] as JsonArray) }.filter { it.size >= 8 }
        return when (GtOrgJson.optString(g, "type")) {
            "Polygon" -> listOf(poly(c)).filter { it.isNotEmpty() }
            "MultiPolygon" -> (0 until c.size).map { poly(c[it] as JsonArray) }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
    }

    /** PADUSSVC-2026-11-02: land_areas for [code] from the service pages -- the same rules as the zip build. */
    fun buildFromPages(env: GtImportEnv, db: SQLiteConnection, code: String, file: Path, box: DoubleArray, onStep: (String) -> Unit) {
        val t0 = env.clock.epochMs()
        var pub = 0; var nonfed = 0; var restr = 0; var skipped = 0; var seen = 0
        onStep("Public lands · building")
        db.execSQL("BEGIN")   // LANDSHARE-2026-11-30: beginTransaction (GtAppDb maps it to the handle's own)
        var landOk = false
        try {
            db.execSQL("DELETE FROM land_areas WHERE state_code=?", arrayOf(code))
            val ins = db.compileStatement("INSERT INTO land_areas (state_code,kind,own_type,own_name,mang_name,des_type,des_name,unit_name," +
                "pub_access,gap_sts,acres,min_lat,max_lat,min_lon,max_lon,rings) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
            env.files.fs.source(file).buffer().use { src ->
                while (true) { val line = src.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    val fa = (GtOrgJson.parse(line) as JsonObject)["features"] as? JsonArray ?: continue
                    for (i in 0 until fa.size) {
                        val f = fa[i] as JsonObject
                        val p = f["properties"] as? JsonObject ?: continue
                        seen++
                        if (seen % 1000 == 0) onStep("Public lands · building · $seen")
                        fun v(k: String) = if (p[k] == null || p[k] is JsonNull) "" else GtOrgJson.valueText(p[k]) ?: ""
                        val fc = v("FeatClass"); val own = v("Own_Type"); val des = v("Des_Tp")
                        val kind = if (fc == "Fee") { if (own in PUBLIC_OWN) "PUBLIC" else "NONFED" }
                                   else if (fc == "Designation" && des in RESTRICTED_DES && !v("Unit_Nm").contains("Inholding", ignoreCase = true)) "RESTRICTED"
                                   else ""
                        if (kind.isEmpty()) { skipped++; continue }
                        val enc = encode(geoPolys(f["geometry"] as? JsonObject))
                        if (enc == null) { skipped++; continue }
                        ins.clearBindings()
                        ins.bindString(1, code); ins.bindString(2, kind)
                        ins.bindString(3, own); ins.bindString(4, v("Own_Name")); ins.bindString(5, v("Mang_Name"))
                        ins.bindString(6, des); ins.bindString(7, DES_NAME[des] ?: "")
                        ins.bindString(8, v("Unit_Nm")); ins.bindString(9, v("Pub_Access")); ins.bindString(10, v("GAP_Sts"))
                        ins.bindDouble(11, v("GIS_Acres").toDoubleOrNull() ?: 0.0)
                        ins.bindDouble(12, enc.second[1]); ins.bindDouble(13, enc.second[3]); ins.bindDouble(14, enc.second[0]); ins.bindDouble(15, enc.second[2])
                        ins.bindString(16, enc.first)
                        ins.executeInsert()
                        when (kind) { "PUBLIC" -> pub++; "NONFED" -> nonfed++; else -> restr++ }
                    }
                }
            }
            db.execSQL("INSERT OR REPLACE INTO land_sources (state_code,zip_path,zip_mtime,built_at,public_n,restricted_n,nonfed_n,s,w,n,e) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(code, file.toString(), env.files.lastModified(file), env.clock.nowInstant(),
                pub, restr, nonfed, box[0], box[1], box[2], box[3]))
            landOk = true
        } finally {
            db.execSQL(if (landOk) "COMMIT" else "ROLLBACK")   // setTransactionSuccessful + endTransaction / endTransaction
        }
        log.i { ("PADUSLAND $code: $pub public, $restr restricted, $nonfed non-federal areas ($skipped skipped) from the USGS service " +
            "in ${(env.clock.epochMs() - t0) / 1000}s") }
    }

    // ── the index step 8 reads ──────────────────────────────────────────

    class Poly(val bits: Int, val minX: Double, val minY: Double, val maxX: Double, val maxY: Double, val rings: List<DoubleArray>)

    class LandIndex(private val polys: List<Poly>, private val grid: Map<Long, IntArray>, private val big: IntArray,
                    private val coverage: List<DoubleArray>) {
        val size: Int get() = polys.size
        val states: Int get() = coverage.size
        // RSTQUICK-2026-11-02: the polygons that can change the 15 m test -- restricted and non-federal. The big federal public ones
        //  (one BLM polygon is ~14,000 points) are left out, which is where the restricted pass spent its time.
        private val rGrid: Map<Long, IntArray>
        private val rBig: IntArray
        init {
            val g = HashMap<Long, ArrayList<Int>>(); val bigL = ArrayList<Int>()
            polys.forEachIndexed { i, p ->
                if ((p.bits and (B_RESTRICTED or B_NONFEDERAL)) == 0) return@forEachIndexed
                val x0 = floor(p.minX / CELL).toInt(); val x1 = floor(p.maxX / CELL).toInt()
                val y0 = floor(p.minY / CELL).toInt(); val y1 = floor(p.maxY / CELL).toInt()
                if ((x1 - x0 + 1).toLong() * (y1 - y0 + 1).toLong() > 20000L) { bigL.add(i); return@forEachIndexed }
                for (gx in x0..x1) for (gy in y0..y1) g.getOrPut(key(gx, gy)) { ArrayList() }.add(i)
            }
            rGrid = g.mapValues { it.value.toIntArray() }; rBig = bigL.toIntArray()
        }
        /** RSTQUICK-2026-11-02: B_RESTRICTED / B_NONFEDERAL at this point, from the small index only. */
        private fun rKindsAt(x: Double, y: Double): Int {
            var bits = 0
            val cand = rGrid[key(floor(x / CELL).toInt(), floor(y / CELL).toInt())]
            if (cand != null) for (i in cand) bits = bits or hit(polys[i], x, y)
            for (i in rBig) bits = bits or hit(polys[i], x, y)
            return bits
        }
        /** True when this point is inside a state whose PAD-US data is loaded ([s,w,n,e] boxes). */
        fun covered(x: Double, y: Double): Boolean = coverage.any { y >= it[0] && y <= it[2] && x >= it[1] && x <= it[3] }
        /** B_PUBLIC | B_NONFEDERAL | B_RESTRICTED for the areas this point is in. */
        /** RSTSEG-2026-11-02: true when any restricted area's box meets this box (a cheap pre-test). */
        // RSTAREA-2026-11-02: the restricted polygons alone (~300 of ~10,000)
        private val rstPolys: List<Poly> = polys.filter { (it.bits and B_RESTRICTED) != 0 }
        /** RSTAREA-2026-11-02: each restricted polygon's box [minX, minY, maxX, maxY] -- step 8's restricted pass starts from these. */
        fun restrictedBoxes(): List<DoubleArray> = rstPolys.map { doubleArrayOf(it.minX, it.minY, it.maxX, it.maxY) }
        fun anyRestricted(minX: Double, minY: Double, maxX: Double, maxY: Double): Boolean =
            rstPolys.any { it.maxX >= minX && it.minX <= maxX && it.maxY >= minY && it.minY <= maxY }
        /**
         * RSTSEG-2026-11-02: this point is MORE THAN [DEEP_M] inside restricted federal land -- it and the 8 points [DEEP_M] around it
         * are all restricted and none non-federal. A road along the edge, or in a cherry-stem gap, fails.
         */
        fun deepRestricted(x: Double, y: Double): Boolean {
            val dy = DEEP_M / 110_540.0
            val dx = DEEP_M / (111_320.0 * GtMath.cos(GtJava.toRadians(y)))
            // RSTAREA-2026-11-02: the centre first -- most points fail here and the other 8 are never tested
            val c0 = rKindsAt(x, y)   // RSTQUICK-2026-11-02: the small index
            if ((c0 and B_RESTRICTED) == 0 || (c0 and B_NONFEDERAL) != 0) return false
            for (k in -1..1) for (j in -1..1) {
                if (k == 0 && j == 0) continue
                val b = rKindsAt(x + k * dx, y + j * dy)   // RSTQUICK-2026-11-02
                if ((b and B_RESTRICTED) == 0 || (b and B_NONFEDERAL) != 0) return false
            }
            return true
        }
        fun kindsAt(x: Double, y: Double): Int {
            var bits = 0
            val cand = grid[key(floor(x / CELL).toInt(), floor(y / CELL).toInt())]
            if (cand != null) for (i in cand) bits = bits or hit(polys[i], x, y)
            for (i in big) bits = bits or hit(polys[i], x, y)
            return bits
        }
        private fun hit(p: Poly, x: Double, y: Double): Int {
            if (x < p.minX || x > p.maxX || y < p.minY || y > p.maxY) return 0
            if (!inside(p.rings[0], x, y)) return 0
            for (k in 1 until p.rings.size) if (inside(p.rings[k], x, y)) return 0
            return p.bits
        }
    }

    private fun key(gx: Int, gy: Int): Long = (gx.toLong() shl 32) xor (gy.toLong() and 0xffffffffL)

    private fun inside(r: DoubleArray, x: Double, y: Double): Boolean {
        var hit = false
        val n = r.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = r[2 * i]; val yi = r[2 * i + 1]; val xj = r[2 * j]; val yj = r[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) hit = !hit
            j = i
        }
        return hit
    }

    /** Load every built state's areas into an index. No land_sources rows -> an empty index that covers nothing (all PUBLIC). */
    fun loadIndex(db: SQLiteConnection): LandIndex {
        createTables(db)
        val cov = ArrayList<DoubleArray>()
        db.rawQuery("SELECT s,w,n,e FROM land_sources", null).useRows { c ->
            while (c.moveToNext()) cov.add(doubleArrayOf(c.getDouble(0), c.getDouble(1), c.getDouble(2), c.getDouble(3)))
        }
        val polys = ArrayList<Poly>()
        db.rawQuery("SELECT kind, own_type, rings FROM land_areas", null).useRows { c ->
            while (c.moveToNext()) {
                val kind = c.getString(0); val own = c.getString(1) ?: ""
                val bits = when (kind) {
                    "PUBLIC" -> if (own == "FED") B_PUBLIC else (B_PUBLIC or B_NONFEDERAL)
                    "NONFED" -> B_NONFEDERAL
                    "RESTRICTED" -> B_RESTRICTED
                    else -> 0
                }
                if (bits == 0) continue
                for (poly in c.getString(2).split('|')) {
                    val rings = poly.split(';').map { ring ->
                        val pts = ring.split(',')
                        val a = DoubleArray(pts.size * 2)
                        pts.forEachIndexed { i, pt -> val sp = pt.indexOf(' '); a[2 * i] = jdbl(pt.substring(0, sp)); a[2 * i + 1] = jdbl(pt.substring(sp + 1)) }   // LANDRULE4-2026-11-30
                        a
                    }
                    val o = rings[0]
                    var mnx = 999.0; var mny = 999.0; var mxx = -999.0; var mxy = -999.0
                    var i = 0
                    while (i < o.size) { val x = o[i]; val y = o[i + 1]; if (x < mnx) mnx = x; if (x > mxx) mxx = x; if (y < mny) mny = y; if (y > mxy) mxy = y; i += 2 }
                    polys.add(Poly(bits, mnx, mny, mxx, mxy, rings))
                }
            }
        }
        val grid = HashMap<Long, ArrayList<Int>>()
        val big = ArrayList<Int>()
        polys.forEachIndexed { i, p ->
            val x0 = floor(p.minX / CELL).toInt(); val x1 = floor(p.maxX / CELL).toInt()
            val y0 = floor(p.minY / CELL).toInt(); val y1 = floor(p.maxY / CELL).toInt()
            if ((x1 - x0 + 1).toLong() * (y1 - y0 + 1).toLong() > 20000L) { big.add(i); return@forEachIndexed }   // tested by box every time
            for (gx in x0..x1) for (gy in y0..y1) grid.getOrPut(key(gx, gy)) { ArrayList() }.add(i)
        }
        log.i { "PADUSLAND index: ${polys.size} polygons, ${cov.size} state(s) covered, ${grid.size} cells, ${big.size} large" }
        return LandIndex(polys, grid.mapValues { it.value.toIntArray() }, big.toIntArray(), cov)
    }
}

// LANDSHARE-2026-11-30: Android's SQLiteDatabase / Cursor / SQLiteStatement names over androidx.sqlite (the 11-30 work method,
// section 2a: provide the names once, the bodies read as 2.7e's). rawQuery binds every argument as TEXT, as Android's does;
// execSQL binds by type, as DatabaseUtils.bindObjectToProgram does. getString of a NULL column is "" -- each read here either
// elvises to "" already or compares against a non-empty value, so the result is the same.
private fun bindAll(st: SQLiteStatement, args: Array<out Any?>) {
    args.forEachIndexed { i, v ->
        when (v) {
            null -> st.bindNull(i + 1)
            is Int -> st.bindLong(i + 1, v.toLong())
            is Long -> st.bindLong(i + 1, v)
            is Double -> st.bindDouble(i + 1, v)
            is Float -> st.bindDouble(i + 1, v.toDouble())
            else -> st.bindText(i + 1, v.toString())
        }
    }
}
private fun SQLiteConnection.execSQL(sql: String, args: Array<out Any?> = emptyArray()) {
    val st = prepare(sql)
    try { bindAll(st, args); st.step() } finally { st.close() }
}
private fun SQLiteConnection.rawQuery(sql: String, args: Array<String>?): SQLiteStatement =
    prepare(sql).also { st -> args?.forEachIndexed { i, s -> st.bindText(i + 1, s) } }
private fun SQLiteConnection.compileStatement(sql: String): SQLiteStatement = prepare(sql)
private inline fun <R> SQLiteStatement.useRows(block: (SQLiteStatement) -> R): R = try { block(this) } finally { close() }
private fun SQLiteStatement.moveToNext(): Boolean = step()
private fun SQLiteStatement.moveToFirst(): Boolean = step()
private fun SQLiteStatement.getString(i: Int): String = if (isNull(i)) "" else getText(i)
private fun SQLiteStatement.bindString(i: Int, v: String) = bindText(i, v)
private fun SQLiteStatement.executeInsert() { step(); reset() }
private fun FileSystem.len(p: Path): Long = metadataOrNull(p)?.size ?: 0L
/** LANDRULE4-2026-11-30: Kotlin-on-the-JVM String.toDouble() -- GtJavaParse's grammar, and it throws as toDouble() does. */
private fun jdbl(s: String): Double = GtJavaParse.toDoubleOrNull(s) ?: throw NumberFormatException("For input string: \"" + s + "\"")
