// OWNSHARE-2026-11-30: moved from app/ to commonMain, same package. Android keeps ownershipFile() and run(SQLiteDatabase, ...)
// as extensions in app/.../convoy/OwnershipReclass.kt. Bodies carried from 2.7e; the primitives are inserted.
package com.geeksville.mesh.convoy

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtJava
import com.grouptrack.shared.text.GtJavaParse
import com.grouptrack.shared.text.GtMath
import kotlin.concurrent.Volatile
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.time.TimeSource

/**
 * OwnershipReclass — STEP 8 of the state import. OWNERSHIP-2026-08-31.
 *
 * THE PROBLEM IT SOLVES. A town street and a backcountry road are the SAME TAG
 * in OSM: `highway=unclassified`, a minor public road. There is no identifier
 * distinguishing Avenue A from Fisher Wash Road, which is why the Beryl street
 * grid arrives as routable trail data. Eight ways of separating them by tag,
 * name, shape or OSM polygon were tried on 2026-08-30 and every one failed —
 * mostly on COVERAGE, because OSM has roads but almost nothing else in rural
 * western Utah (0 residential landuse polygons at Beryl Junction, 7 buildings
 * in the whole grid box, 11 settlement polygons statewide).
 *
 * ⭐ LAND OWNERSHIP HAS NO COVERAGE HOLE BY CONSTRUCTION. Every acre is owned by
 * someone, so every road sits on a polygon. Measured 08-31 with a
 * point-in-polygon test: the complaint areas came back 97% Private and the
 * backcountry areas 74% Federal. That is the first real separation found.
 *
 * ⭐⭐ ANY PUBLIC SEGMENT WINS (Fred 08-31). A midpoint-only test dropped
 * Tv Tower Road, 24000 North and 12500 West — roads that DO touch public land,
 * just not at their middle; 28 of 75 straddled a boundary. Sampling the whole
 * geometry and keeping anything that touches public rescues that population,
 * while the Beryl grid — 100% private, 1 of 43 straddling — has no public
 * segment near it and stays caught.
 *
 * ⛔ IT IS A CATEGORY, NOT A DELETION. Nothing is removed. The rider turns
 * `R - Residential Roads` off and the town grid goes; turns it on and it is
 * back. A wrong call is visible and recoverable — which is what makes an
 * imperfect rule acceptable.
 *
 * ⚠ KNOWN IMPERFECTION, RECORDED HONESTLY: each OSM way is judged on its own,
 * so a road running private-public-private has its wholly-private segments
 * caught. On the 08-31 laptop run, 9 of 11 `24000 North` segments flipped —
 * a road Fred rides. Fred: *"we are not going to get perfection … we need the
 * map done with the filters and colors applied so we can see the difference and
 * make rational decisions, not check ghosts."* Judging by NAME rather than by
 * segment would fix it and is the obvious next refinement.
 *
 * ⚠ UTAH ONLY, DELIBERATELY (Fred 08-31): *"let's not solve for other states
 * till we have an issue."* Utah has both the worst version of this problem and
 * the best data for it. PAD-US is the national fallback when another state
 * needs one.
 *
 * THE DATA. `Land_Ownership.geojson` from UGRC/SITLA, ~72 MB, 16,034 polygons.
 * Read from shared storage — NOT bundled, and NOT fetched here: both SITLA
 * endpoints returned 503 all morning on 08-31, and an import that depends on
 * someone else's uptime fails exactly when a rider needs it. File present, this
 * runs. File absent, it is skipped and the import completes normally.
 */
object OwnershipReclass {

    private const val TAG = "OwnershipReclass"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's

    // STEP8PAGED-2026-10-23: rows per page in run() (also the IN-list size -- under SQLite's 999 bound parameters).
    private const val PAGE = 10_000   // QUICKFIX-2026-11-03 (#4): was 500 -- the reads; the IN-list lookups stay at IN_MAX
    /** QUICKFIX-2026-11-03: ids per IN (...) lookup -- under SQLite's 999 bound parameters. */
    private const val IN_MAX = 500
    /** STEP8PAGED-2026-10-23: why the last run() failed ("" = it did not). Read by the import and Settings. */
    @Volatile var lastError: String = ""
    /** STEP8PAGED-2026-10-23: PRIVATE trails written by the last successful run(). */
    @Volatile var lastPrivate: Int = 0
    /** PADUSLAND-2026-11-02: RESTRICTED trails written by the last successful run(). */
    @Volatile var lastRestricted: Int = 0

    const val RESIDENTIAL = "R - Residential Roads"

    /**
     * ⚠ 'R', NOT A DIGIT. trailColor/trailWeight switch on charAt(0), which
     * constrains the code to ONE CHARACTER — not one DIGIT. All of 0-9 were
     * taken; letters were always free.
     */
    private const val FILE_NAME = "Land_Ownership.geojson"

    /** Grid cell in degrees. 0.05 ≈ 3.5 miles. */
    private const val CELL = 0.05

    /**
     * ⭐ SAMPLE EVERY HALF MILE, minimum both ends. A subdivision street is a
     * few hundred feet and needs ONE test; a ten-mile section road needs twenty,
     * placed where the ground actually changes. A fixed count over-samples short
     * roads and under-samples long ones in the same pass — which is how the
     * 08-31 laptop run missed the public stretches on `24000 North`.
     */
    private const val SAMPLE_MILES = 0.5


    /**
     * Reclassify every row with no usable carto_code. Returns the number of
     * rows changed, or -1 if the pass could not run.
     *
     * @param onProgress (done, total) — this walks tens of thousands of rows
     *        and MUST be visible. A job nobody can watch is one a rider doubts
     *        and force-quits.
     */
    fun run(
        sDb: SQLiteConnection,
        eDb: SQLiteConnection,
        // STEP8EMPTY-2026-10-24 (Fred 15:48): true = ONLY trails whose land field is empty (never processed) -- the import's step 8;
        // false = EVERY trail -- Assign Utah private property and the release-cut classify. No default: each caller says which.
        onlyUnassigned: Boolean,
        onProgress: (Int, Int) -> Unit,   // OWNSHARE-2026-11-30 / CODE RULE 2: both callers pass it -- required, no default
    ): Int {
        val only = if (onlyUnassigned) " AND land_status IS NULL" else ""
        if (onlyUnassigned) {
            // nothing empty -> nothing to do; the land data is not even read
            val todo = sDb.rawQuery("SELECT COUNT(*) FROM trails WHERE geometry IS NOT NULL AND geometry <> ''$only", null)
                .useRows { if (it.moveToFirst()) it.getInt(0) else 0 }
            // RSTAREAFIX-2026-11-02: no early return -- the restricted pass after the pages must still run
            if (todo == 0) log.i { "step 8: every trail already has its land -- only the restricted pass runs" }
        }
        // CATEGORYALWAYS-2026-10-10 (Fred): "our categories are meaningless unless they are applied. Land ownership
        // just happened to be in the same process." This step used to RETURN -1 right here when the ownership file
        // was missing, small or unreadable -- and with it skipped the CATEGORY and USE of every trail, not just its
        // land. Every non-Utah import (an empty file is placed on purpose) and any failed Utah download left OSM rows
        // with carto_code NULL (hidden by every Map Keys selection with anything off) and agency rows with raw codes
        // (never hideable), and use_type NULL for the route builder.
        // \u2b50 Now: categories and use ALWAYS. Land from the file when it can be read; otherwise every trail is
        // PUBLIC (Fred's default) -- with no rings, allPrivate() finds no polygon and answers false.
        val started = TimeSource.Monotonic.markNow()   // OWNSHARE-2026-11-30: log timing only
        // PADUSLAND-2026-11-02: land from PAD-US -- land_areas, built per state by the import from its saved PAD-US zip. The Utah UGRC
        //  file is gone (PRUNEUGRC). No PAD-US data loaded -> the index covers nothing and every trail is PUBLIC (Fred's default).
        val landIdx: LandAreas.LandIndex = try { LandAreas.loadIndex(sDb) }
            catch (e: Error) {   /* OWNSHARE-2026-11-30: OutOfMemoryError on Android */ log.e { "PADUSLAND: land areas too large for this heap -- land PUBLIC" }; LandAreas.LandIndex(emptyList(), emptyMap(), IntArray(0), emptyList()) }
            catch (e: Exception) { log.e { "PADUSLAND: land areas unreadable: ${e.message} -- land PUBLIC" }; LandAreas.LandIndex(emptyList(), emptyMap(), IntArray(0), emptyList()) }
        log.i { "PADUSLAND: ${landIdx.size} land areas, ${landIdx.states} state(s) with PAD-US data, ${started.elapsedNow().inWholeSeconds}s" }

        // ── the rows: no usable carto, whatever source wrote them ──────────
        // ⭐ BY VALUE, NOT BY SOURCE (Fred 08-31): an unspecified UGRC road
        // through a subdivision is the same clutter as an unspecified OSM one.
        // CLASSIFY4-2026-09-02: ⛔ EVERY ROW, NOT JUST THE UNCLASSIFIED ONES.
        // This query used to read only rows with no usable carto_code -- about
        // 28,000 of 146,000 -- because step 8's job was to FLIP those to a
        // residential category. The four-field design replaced that: ownership
        // is its own field, so EVERY trail needs an answer.
        // ⚠ The 08-31 measurement of the old behaviour: it missed 17,283
        // private motorized and 20,013 private non-motorized rows.
        // ⚠ AND IT COSTS TIME. ~146,000 point-in-polygon tests instead of
        // ~28,000. It is already inside a progress-reporting step, which is
        // why this is tolerable here and would not be anywhere else.
        // STEP8PAGED-2026-10-23: \u2b50 PAGED. This read held EVERY trail's geometry at once (146k+ WKT strings) on top of the
        // rings -> OutOfMemoryError on a 256 MB heap (Droid 1, 10-23 09:15); step 8 wrote nothing and the launch job then made
        // every trail PUBLIC. Now PAGE rows at a time by rowid, each page classified and written in its own transaction (both
        // stores), so memory is one page whatever the state's size.
        // \u26a0 No longer ONE transaction: a failure part-way leaves earlier pages written. run() rewrites EVERY row, so the
        // next run (an import, or Settings > Classify trails again) repairs it -- and the failure is REPORTED (lastError).
        lastError = ""; lastPrivate = 0
        val total = sDb.rawQuery("SELECT COUNT(*) FROM trails WHERE geometry IS NOT NULL AND geometry <> ''$only", null)   // STEP8EMPTY-2026-10-24
            .useRows { if (it.moveToFirst()) it.getInt(0) else 0 }
        log.i { "step 8: classifying $total rows in pages of $PAGE" }
        // RSTAREAFIX-2026-11-02: no early return here either -- with no rows the page loop ends at once and the restricted pass runs
        // \u2b50 THE FOUR FIELDS (unchanged): carto_code_source keeps what the source said; carto_code is OUR category;
        // land_status and use_type each answer one question. \u26a0 BOTH STORES -- SpatialDbManager arbitrates between them.
        val s1 = sDb.compileStatement(
            "UPDATE trails SET carto_code_source=?, carto_code=?, land_status=?, use_type=?, restricted_geom=?, open_geom=NULL WHERE trail_id=?")   // RSTOPEN-2026-11-02: + open_geom cleared   // RSTSEG-2026-11-02: + restricted_geom
        val s2 = eDb.compileStatement("UPDATE trail_properties SET carto_code=? WHERE trail_id=?")
        var n = 0
        var priv = 0
        var restricted = 0   // PADUSLAND-2026-11-02
        var lastRow = -1L
        // RSTQUICK-2026-11-02: an ordinary import (onlyUnassigned) -- the trails pass 1 classified; only these go to the restricted pass
        val newIds = HashSet<String>()
        while (true) {
            val ids = ArrayList<String>(PAGE)
            val srcs = ArrayList<String>(PAGE)
            val wkts = ArrayList<String>(PAGE)
            sDb.rawQuery(
                "SELECT rowid, trail_id, COALESCE(NULLIF(TRIM(carto_code_source),''), carto_code), geometry FROM trails " +
                    "WHERE rowid > ? AND geometry IS NOT NULL AND geometry <> ''$only ORDER BY rowid LIMIT $PAGE",   // STEP8EMPTY-2026-10-24
                arrayOf(lastRow.toString())
            ).useRows { c ->
                while (c.moveToNext()) {
                    lastRow = c.getLong(0)
                    ids.add(c.getString(1)); srcs.add(c.getString(2) ?: ""); wkts.add(c.getString(3))
                    if (onlyUnassigned) newIds.add(c.getString(1))   // RSTQUICK-2026-11-02
                }
            }
            if (ids.isEmpty()) break
            // designated_uses lives in the OTHER database -- this page's only.
            val useOf = HashMap<String, String>()
            try {
                for (chunk in ids.chunked(IN_MAX)) {   // QUICKFIX-2026-11-03: the page is larger than one IN list may be
                    val qs = chunk.joinToString(",") { "?" }
                    eDb.rawQuery("SELECT trail_id, designated_uses FROM trail_properties WHERE trail_id IN ($qs) " +
                        "AND designated_uses IS NOT NULL AND TRIM(designated_uses) <> ''", chunk.toTypedArray()).useRows { c ->
                        while (c.moveToNext()) useOf[c.getString(0)] = c.getString(1)
                    }
                }
            } catch (e: Exception) {
                log.w { "designated_uses read failed: ${e.message}" }
            }
            sDb.execSQL("BEGIN"); eDb.execSQL("BEGIN")   // OWNSHARE-2026-11-30: beginTransaction x2
            var pageOk = false
            try {
                for (i in ids.indices) {
                    // RIDERLAND-2026-11-03: a trail IMPORTED from outside GroupTrack is a rider trail too -- OHV, as the import wrote it
                    val isImport = srcs[i].equals("import", ignoreCase = true)
                    val cat = if (isImport) "OHV" else TrailClassifier.categoryOf(srcs[i], useOf[ids[i]] ?: "")
                    // \u2b50 ANY PUBLIC SEGMENT WINS (Fred, 08-31): allPrivate() samples every half mile plus both ends.
                    // RIDEROUT-2026-10-24 (Fred 15:19): a trail from tracks is never land-tested -- it is PUBLIC.
                    // PADUSLAND-2026-11-02 (Fred 11-02): rider -> PUBLIC; agency route ("0 - Motorized Access", "4 - Road-concurrent" ...) ->
                    //  PUBLIC; otherwise landOf() -- PAD-US public land under any point wins; a MOTORIZED trail wholly inside a restricted
                    //  (wilderness) area on federal land is RESTRICTED; no public point is PRIVATE; outside a state with PAD-US data PUBLIC.
                    val baseLand = if (cat == "rider" || isImport) "PUBLIC" else if (AGENCY.containsMatchIn(srcs[i])) "PUBLIC"
                               else landOf(wkts[i], landIdx, TrailClassifier.useOf(cat) == TrailClassifier.MOTORIZED)
                    // RSTSEG-2026-11-02 (Fred 14:17-14:19): restricted BY SEGMENT -- any motorized trail, agency-coded or not, never a
                    //  rider trail: the parts more than 15 m inside restricted federal land are stored and drawn red; ~all of it -> RESTRICTED.
                    // RSTAREA-2026-11-02: restricted is no longer worked out here, per trail -- the area pass after the pages does it
                    val land = baseLand
                    s1.clearBindings()
                    s1.bindString(1, srcs[i]); s1.bindString(2, cat); s1.bindString(3, land)
                    s1.bindString(4, TrailClassifier.useOf(cat))
                    s1.bindNull(5)   // RSTAREA-2026-11-02: cleared here; the restricted pass writes the segments
                    s1.bindString(6, ids[i])
                    s1.executeUpdateDelete()
                    s2.clearBindings()
                    s2.bindString(1, cat); s2.bindString(2, ids[i])
                    s2.executeUpdateDelete()
                    if (land == "PRIVATE") priv++
                    if (land == "RESTRICTED") restricted++   // PADUSLAND-2026-11-02
                    n++
                }
                pageOk = true
            } catch (e: Exception) {
                lastError = "write failed after $n of $total trails: ${e.message}"
                log.e { "step 8 FAILED: $lastError" }
                return -1
            } finally {
                eDb.execSQL(if (pageOk) "COMMIT" else "ROLLBACK")
                sDb.execSQL(if (pageOk) "COMMIT" else "ROLLBACK")
            }
            onProgress?.invoke(n, total)
            if (n / 20_000 != (n - ids.size) / 20_000) log.i { "step 8: $n of $total (${started.elapsedNow().inWholeSeconds}s)" }   // RSTAREA-2026-11-02
        }
        // RSTAREA-2026-11-02 (Fred 14:36): THE RESTRICTED PASS -- from the AREAS. For each restricted polygon, only the motorized trails
        //  whose box meets it (indexed box columns); each trail once; segments written, >= 95% -> RESTRICTED. Streamed, per polygon.
        kotlin.run {   // (the stdlib run -- this function is itself named run)
            val t0 = TimeSource.Monotonic.markNow()
            val done = HashSet<String>()
            // RSTOPEN-2026-11-02: both halves -- the red parts and the rest
            val u = sDb.compileStatement("UPDATE trails SET restricted_geom=?, open_geom=? WHERE trail_id=?")
            val ur = sDb.compileStatement("UPDATE trails SET restricted_geom=?, open_geom=?, land_status='RESTRICTED' WHERE trail_id=?")
            var tested = 0; var withSeg = 0; var areas = 0
            // RSTQUICK-2026-11-02: an ordinary import that added no trails has nothing to test
            val boxes = if (onlyUnassigned && newIds.isEmpty()) emptyList() else landIdx.restrictedBoxes()
            for (b in boxes) {
                areas++
                sDb.execSQL("BEGIN")   // OWNSHARE-2026-11-30: beginTransaction
                var areaOk = false
                try {
                    sDb.rawQuery("SELECT trail_id, geometry FROM trails WHERE max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ? " +
                        "AND use_type='MOTORIZED' AND (carto_code IS NULL OR carto_code <> 'rider') AND COALESCE(carto_code_source,'') NOT IN ('rider','import') " +   // RIDERLAND-2026-11-03: rider trails are never segmented
                        "AND geometry IS NOT NULL AND geometry <> ''",
                        arrayOf(b[1].toString(), b[3].toString(), b[0].toString(), b[2].toString())).useRows { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0) ?: continue
                            if (!done.add(id)) continue
                            if (onlyUnassigned && id !in newIds) continue   // RSTQUICK-2026-11-02: only this import's trails
                            tested++
                            val seg = restrictedSegments(c.getString(1) ?: "", landIdx)
                            if (seg.first.isEmpty()) continue
                            withSeg++
                            val st = if (seg.second >= 0.95) { restricted++; ur } else u
                            st.clearBindings(); st.bindString(1, seg.first)
                            st.bindString(2, seg.third)   // RSTOPEN-2026-11-02: "" = wholly red (NULL = not worked out yet)
                            st.bindString(3, id); st.executeUpdateDelete()
                        }
                    }
                    areaOk = true
                } finally {
                    sDb.execSQL(if (areaOk) "COMMIT" else "ROLLBACK")
                }
            }
            log.i { ("RSTAREA: $areas restricted areas, $tested motorized trails tested, $withSeg with restricted segments, " +
                "$restricted wholly restricted, in ${t0.elapsedNow().inWholeSeconds}s") }
            // RSTQUICK-2026-11-02: the totals now on the tablet -- the same after every import unless the land, the rules or the trails change
            val segTotal = sDb.rawQuery("SELECT COUNT(*) FROM trails WHERE restricted_geom IS NOT NULL AND restricted_geom <> ''", null).useRows { if (it.moveToFirst()) it.getInt(0) else -1 }
            val rstTotal = sDb.rawQuery("SELECT COUNT(*) FROM trails WHERE land_status = 'RESTRICTED'", null).useRows { if (it.moveToFirst()) it.getInt(0) else -1 }
            log.i { "RSTAREA totals: $segTotal trails with restricted segments, $rstTotal wholly restricted" }
        }
        lastPrivate = priv
        lastRestricted = restricted
        log.i { ("step 8 complete: $n classified, $priv private, $restricted restricted, " +
            "in ${started.elapsedNow().inWholeSeconds}s") }
        return n
    }

    /** PADUSLAND-2026-11-02: an agency-designated route -- the source's code is numbered ("0 - Motorized Access"). Always PUBLIC. */
    private val AGENCY = Regex("^\\d - ")

    /** PADUSLAND-2026-11-02: PUBLIC | PRIVATE | RESTRICTED for one trail from the PAD-US land areas (the 11-02 rules). */
    private fun landOf(wkt: String, idx: LandAreas.LandIndex, motorized: Boolean): String {
        val pts = samplePoints(wkt)
        if (pts.isEmpty()) return "PUBLIC"
        if (!idx.covered(pts[0].first, pts[0].second)) return "PUBLIC"   // no PAD-US data for this state
        var anyPublic = false
        var allRestricted = true
        for ((x, y) in pts) {
            val k = idx.kindsAt(x, y)
            if ((k and LandAreas.B_PUBLIC) != 0) anyPublic = true
            // restricted only where the area is restricted AND the land is federal (state / private land inside a wilderness is not)
            if ((k and LandAreas.B_RESTRICTED) == 0 || (k and LandAreas.B_NONFEDERAL) != 0) allRestricted = false
        }
        // RSTSEG-2026-11-02: restricted is decided by segment (restrictedSegments), not here -- this answers public / private only
        return if (!anyPublic) "PRIVATE" else "PUBLIC"
    }

    /** RSTSEG-2026-11-02: no restricted segments. */
    private val RST_NONE = Triple("", 0.0, "")   // RSTOPEN-2026-11-02: + the open parts

    /**
     * RSTSEG-2026-11-02: the trail's parts more than LandAreas.DEEP_M inside restricted federal land, as a MULTILINESTRING WKT
     * ("" = none), and the share of its length they make up. Each line part is filled in to ~20 m and every point tested.
     */
    // RSTOPEN-2026-11-02: third = the trail WITHOUT its red parts (MULTILINESTRING), "" when it has no red parts
    private fun restrictedSegments(wkt: String, idx: LandAreas.LandIndex): Triple<String, Double, String> {
        val parts = lineParts(wkt)
        if (parts.isEmpty()) return RST_NONE
        var mnx = 999.0; var mny = 999.0; var mxx = -999.0; var mxy = -999.0
        for (p in parts) { var k = 0; while (k < p.size) { val x = p[k]; val y = p[k + 1]
            if (x < mnx) mnx = x; if (x > mxx) mxx = x; if (y < mny) mny = y; if (y > mxy) mxy = y; k += 2 } }
        if (!idx.anyRestricted(mnx, mny, mxx, mxy)) return RST_NONE
        val runs = ArrayList<ArrayList<Double>>()
        val oruns = ArrayList<ArrayList<Double>>()   // RSTOPEN-2026-11-02: the open stretches
        var total = 0.0; var deep = 0.0
        for (p in parts) {
            // RSTAREA-2026-11-02: a part whose box meets no restricted area is never filled in or tested -- only its length counts
            var pnx = 999.0; var pny = 999.0; var pxx = -999.0; var pxy = -999.0
            var bk = 0
            while (bk < p.size) { val x = p[bk]; val y = p[bk + 1]
                if (x < pnx) pnx = x; if (x > pxx) pxx = x; if (y < pny) pny = y; if (y > pxy) pxy = y; bk += 2 }
            if (!idx.anyRestricted(pnx, pny, pxx, pxy)) {
                var lk = 0; while (lk + 3 < p.size) { total += metres(p[lk], p[lk + 1], p[lk + 2], p[lk + 3]); lk += 2 }
                oruns.add(ArrayList(p.toList()))   // RSTOPEN-2026-11-02: nowhere near -- open as it is
                continue
            }
            // fill in to ~20 m
            val pts = ArrayList<Double>()
            var k = 0
            while (k + 3 < p.size) {
                val x1 = p[k]; val y1 = p[k + 1]; val x2 = p[k + 2]; val y2 = p[k + 3]
                val m = metres(x1, y1, x2, y2)
                val n = maxOf(1, ceil(m / 20.0).toInt())
                for (s in 0 until n) { val f = s.toDouble() / n; pts.add(x1 + (x2 - x1) * f); pts.add(y1 + (y2 - y1) * f) }
                k += 2
            }
            if (p.size >= 2) { pts.add(p[p.size - 2]); pts.add(p[p.size - 1]) }
            var run: ArrayList<Double>? = null   // local: the run being built, null between runs
            var orun: ArrayList<Double>? = null  // RSTOPEN-2026-11-02: the open stretch being built
            var prevDeep = false
            var q = 0
            while (q < pts.size) {
                val x = pts[q]; val y = pts[q + 1]
                val d = idx.deepRestricted(x, y)
                if (q >= 2) {
                    val seg = metres(pts[q - 2], pts[q - 1], x, y)
                    total += seg
                    if (d && prevDeep) deep += seg
                }
                if (d) { if (run == null) { run = ArrayList(); runs.add(run) }; run.add(x); run.add(y) }
                else run = null
                // RSTOPEN-2026-11-02: the open stretches -- each joined to the red at the point where they meet, so the line is unbroken
                if (d) { val o = orun; if (o != null) { o.add(x); o.add(y) }; orun = null }
                else {
                    if (orun == null) { val o = ArrayList<Double>(); if (prevDeep && q >= 2) { o.add(pts[q - 2]); o.add(pts[q - 1]) }; oruns.add(o); orun = o }
                    orun.add(x); orun.add(y)
                }
                prevDeep = d
                q += 2
            }
        }
        val keep = runs.filter { it.size >= 4 }
        if (keep.isEmpty() || total <= 0.0) return RST_NONE
        val sb = StringBuilder("MULTILINESTRING(")
        keep.forEachIndexed { ri, r ->
            if (ri > 0) sb.append(',')
            sb.append('(')
            var k = 0
            while (k < r.size) { if (k > 0) sb.append(','); sb.append(GtJava.jd(r[k])).append(' ').append(GtJava.jd(r[k + 1])); k += 2 }
            sb.append(')')
        }
        sb.append(')')
        // RSTOPEN-2026-11-02: the open stretches as one MULTILINESTRING ("" when the whole trail is red)
        val okeep = oruns.filter { it.size >= 4 }
        val ob = StringBuilder()
        if (okeep.isNotEmpty()) {
            ob.append("MULTILINESTRING(")
            okeep.forEachIndexed { ri, r ->
                if (ri > 0) ob.append(',')
                ob.append('(')
                var k = 0
                while (k < r.size) { if (k > 0) ob.append(','); ob.append(GtJava.jd(r[k])).append(' ').append(GtJava.jd(r[k + 1])); k += 2 }
                ob.append(')')
            }
            ob.append(')')
        }
        return Triple(sb.toString(), deep / total, ob.toString())
    }

    /** RSTSEG-2026-11-02: a LINESTRING / MULTILINESTRING's parts as flat [x,y,...] arrays (parts are NOT joined). */
    private fun lineParts(wkt: String): List<DoubleArray> {
        val open = wkt.indexOf('(')
        if (open < 0) return emptyList()
        val body = wkt.substring(open).trim().trimStart('(').trimEnd(')')
        return body.split(Regex("\\)\\s*,\\s*\\(")).mapNotNull { part ->
            val vals = ArrayList<Double>()
            for (pt in part.trim().trimStart('(').trimEnd(')').split(',')) {
                val xy = pt.trim().split(Regex("\\s+"))
                if (xy.size < 2) continue
                val x = GtJavaParse.toDoubleOrNull(xy[0]) ?: continue
                val y = GtJavaParse.toDoubleOrNull(xy[1]) ?: continue
                vals.add(x); vals.add(y)
            }
            if (vals.size >= 4) vals.toDoubleArray() else null
        }
    }

    private fun metres(x1: Double, y1: Double, x2: Double, y2: Double): Double {
        val dy = (y2 - y1) * 110_540.0
        val dx = (x2 - x1) * 111_320.0 * GtMath.cos(GtJava.toRadians((y1 + y2) / 2.0))
        return sqrt(dx * dx + dy * dy)
    }

    /** Points every SAMPLE_MILES along the line, plus both ends. */
    private fun samplePoints(wkt: String): List<Pair<Double, Double>> {
        val pts = ArrayList<Pair<Double, Double>>(64)
        var i = 0
        val n = wkt.length
        val sb = StringBuilder(24)
        var x: Double? = null
        while (i < n) {
            val ch = wkt[i]
            if (ch == '-' || ch == '.' || (ch in '0'..'9') || ch == 'E' || ch == 'e') {
                sb.append(ch)
            } else if (sb.isNotEmpty()) {
                val v = GtJavaParse.toDoubleOrNull(sb.toString()); sb.setLength(0)
                if (v != null) { if (x == null) x = v else { pts.add(x!! to v); x = null } }
            }
            i++
        }
        if (sb.isNotEmpty() && x != null) {
            GtJavaParse.toDoubleOrNull(sb.toString())?.let { pts.add(x!! to it) }
        }
        if (pts.size <= 2) return pts

        val out = ArrayList<Pair<Double, Double>>(16)
        out.add(pts[0])
        var acc = 0.0
        for (k in 1 until pts.size) {
            val (x1, y1) = pts[k - 1]
            val (x2, y2) = pts[k]
            val dy = (y2 - y1) * 69.0
            val dx = (x2 - x1) * 69.0 * GtMath.cos(GtJava.toRadians((y1 + y2) / 2.0))
            acc += sqrt(dx * dx + dy * dy)
            if (acc >= SAMPLE_MILES) { out.add(pts[k]); acc = 0.0 }
        }
        val last = pts[pts.size - 1]
        if (out[out.size - 1] !== last) out.add(last)
        return out
    }
}

// OWNSHARE-2026-11-30: Android's SQLiteDatabase / Cursor / SQLiteStatement names over androidx.sqlite (the 11-30 method, 2a) --
// the same set LandAreas.kt carries (LANDSHARE-2026-11-30); private to this file. rawQuery binds every argument as TEXT, as
// Android's does. getString of a NULL column is "": each read here elvises to "" or skips the row already.
private fun SQLiteConnection.execSQL(sql: String) { val st = prepare(sql); try { st.step() } finally { st.close() } }
private fun SQLiteConnection.rawQuery(sql: String, args: Array<String>?): SQLiteStatement =
    prepare(sql).also { st -> args?.forEachIndexed { i, s -> st.bindText(i + 1, s) } }
private fun SQLiteConnection.compileStatement(sql: String): SQLiteStatement = prepare(sql)
private inline fun <R> SQLiteStatement.useRows(block: (SQLiteStatement) -> R): R = try { block(this) } finally { close() }
private fun SQLiteStatement.moveToNext(): Boolean = step()
private fun SQLiteStatement.moveToFirst(): Boolean = step()
private fun SQLiteStatement.getString(i: Int): String = if (isNull(i)) "" else getText(i)
private fun SQLiteStatement.getInt(i: Int): Int = getLong(i).toInt()
private fun SQLiteStatement.bindString(i: Int, v: String) = bindText(i, v)
private fun SQLiteStatement.executeUpdateDelete() { step(); reset() }
