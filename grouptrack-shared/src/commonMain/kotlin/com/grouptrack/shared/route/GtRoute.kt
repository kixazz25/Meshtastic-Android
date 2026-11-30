package com.grouptrack.shared.route

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.grouptrack.shared.filter.TrailFilterState
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.spatial.GtRead
import com.grouptrack.shared.text.GtFmt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import com.grouptrack.shared.text.GtMath.asin   // GTMATH2-2026-11-10: Android's math on every platform
import com.grouptrack.shared.text.GtMath.cos
import kotlin.math.floor
import com.grouptrack.shared.text.GtMath.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.grouptrack.shared.text.GtMath.sin
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * STEP13-2026-11-07 (2.8): the route builder in shared code — a line-for-line port of convoy/RouteExplorer.kt (ROUTEEXPLORE-2026-08-23).
 * PORT, NOT REDESIGN. Same algorithm, same constants, same order, same SQL, same text; every comment below is the 2.7e design record.
 * What changed, and only this (PORT_NOTES.md has the why for each):
 *  - android SQLiteDatabase.rawQuery -> androidx SQLiteConnection prepare / bindText / step (every value still bound as TEXT, as
 *    rawQuery bound it), read through [str] / [int] so a column reads as Android's Cursor read it.
 *  - org.json -> kotlinx.serialization.json, same keys in the same order; [num] keeps org.json's refusal of NaN / Infinity.
 *  - String.format -> GtFmt (Java-identical, Locale.US). Math.round -> [jRound] (Java's own algorithm). Math.toRadians -> [toRadians].
 *  - java.util.PriorityQueue -> [JPQ] (java.util.PriorityQueue's own sift-up / sift-down, so equal distances leave in the same order).
 *  - sortedSetOf (java.util.TreeSet) -> a set read back sorted.  android.util.Log -> gtLogger, same tag, same text.
 *  - Instant.now() and RouteDraftStore.writeRawDraft -> [env], set once by the platform. (java.util.UUID was imported, never used.)
 *  - TrailFilterState -> the SHARED TrailFilterState (com.grouptrack.shared.filter), as GtSpatial uses it.
 */

/**
 * ROUTE EXPLORER — ROUTEEXPLORE-2026-08-23
 *
 * The exploratory route suggester. A port of the research generator that was
 * proven on 2026-08-22 across THREE corridors with no retuning between them:
 *
 *     corridor        best route          retrace   unconfirmed junctions
 *     Toroweap        78 mi /  6 feats      50%     176
 *     Bar 10          74 mi / 10 feats      36%      53
 *     Panguitch       79 mi / 13 feats      25%     104
 *     Broken Ridge    79 mi /  9 feats      16%       1
 *
 * The Python is embedded in the living master under AUTOEXPLORE-2026-08-22 so
 * it is not recreated. THIS IS A PORT, NOT A REDESIGN — the four wrong turns
 * below were paid for once and must not be paid for again.
 *
 * ═══ THE FOUR WRONG TURNS, and why the code looks like this ═══
 *
 * ⛔ 1. DISTANCE MUST NOT BE IN THE SCORE. The first search scored
 *    `poiValue - miles * 0.06`, which is a CHEAPEST-PATH search wearing a POI
 *    bonus. It returned 5 features on 69 miles and NO SPRINGS AT ALL though
 *    springs were 22 of the 39 available. Fred: "point value should be the
 *    winner." ⭐ MILES ARE A BUDGET, NEVER A COST. Score the features; spend
 *    miles until the budget runs out. `scoreSet()` takes no distance argument
 *    and it must stay that way.
 *
 * ⛔ 2. PENALISE, DO NOT FILTER. Generating thousands of candidates, ranking
 *    them, then filtering for distinctness returns ONE route — on a corridor
 *    with a shared spine every candidate shares it. Navigation apps do the
 *    opposite: find the best, PENALISE its edges, re-solve. The second route is
 *    then the best route that AVOIDS the first. See `penalty` below.
 *
 * ⛔ 3. RANK, DO NOT PRE-CONSTRAIN. Searching inside a narrow band strangled it
 *    before it found anything. Explore to the ceiling, score, then apply the
 *    rider's band as a CUTOFF on the results.
 *
 * ⛔ 4. THE GREEDY RUNS TO THE CEILING. With one target distance every restart
 *    produced the same length. ⭐ Each restart draws its OWN target from the
 *    range, so the pool spans it.
 *
 * ⭐ AND A POSITIVE-SCORE FLOOR IS REQUIRED. The iterative penalty eventually
 * makes every scoring corridor too expensive and the search returns the best
 * REMAINING route, which visits nothing — two routes came back score 0.0 on
 * 08-22. TWO GOOD ROUTES BEAT FOUR PADDED ONES.
 *
 * ═══ MEASURED FACTS THAT SHAPE THE OUTPUT ═══
 *
 * COVERAGE IS ~12 MILES PER FEATURE, NEAR-LINEAR, NO KNEE. All 39 features in
 * the Arizona Strip were reachable — at 448.7 miles. So a 60-mile ride reaching
 * 4 features is what the corridor COSTS, not a bug. The panel says so.
 *
 * JUNCTION TOLERANCE IS 25 FT, decided by a sweep at 0/10/25/50/100/150:
 * degree-4 nodes climb to 85% by 50 ft, which is parallel tracks being WELDED
 * TOGETHER rather than crossings, and at 150 ft junctions actually FALL as the
 * grid merges distinct ones. ⚠ Anything above 25 ft is invention.
 *
 * CAUTIONS ARE CARRIED, NOT HIDDEN. Every junction wider than 10 ft gets a
 * caution with its real gap. Fred: "add that factor to the trail rating...
 * highlight the 25' intersection so they can use sat to zoom in." The count is
 * a property of the DATA, not the setting — Broken Ridge produced ONE in 79
 * miles against 176 on the Strip, same code.
 */
object GtRoute {

    private const val TAG = "RouteExplorer"
    private val log = gtLogger(TAG)   // STEP13: android.util.Log(TAG, ..) -- the same tag, so the logs read as 2.7e's

    /* STEP13-2026-11-07 / ROUTEJSONPRIM-2026-11-23 (2.8b): what the platform gives the route builder.
     *
     * ⭐ THE FOUR JSON PRIMITIVES (Fred 11:41): "the json has four primitives read write, delete and create." Route json has
     *   those four operations and no others, and EVERY route file operation of EVERY process above reaches the file system
     *   through them. There is deliberately no member per process call and there never will be: a member that bundled a
     *   decision with its file access would put process into the service layer. So --
     *     "does it exist"      is [jsonRead] coming back null
     *     "clear the batch"    is [jsonDelete]
     *     "save a draft"       is [jsonWrite]   (2.7e: RouteDraftStore.writeRawDraft)
     *   and the seam is five members whatever the stack asks of it next.
     *
     *  nowIso -- 2.7e: java.time.Instant.now().toString() (createdAt / updatedAt / generated in each draft). Not a json
     *            operation, so it stays as its own member.
     *  path   -- RELATIVE TO THE ROUTE JSON ROOT (Android: GroupTrackStorage.root()/route_drafts, RouteDraftStore.DIR_NAME :49):
     *            "Bar 10 Loop.json", "batch/open_batch.json", "batch/last_ai_search.json". The PLATFORM resolves the root, makes
     *            any folder on the way, and sanitises the last segment exactly as RouteDraftStore.fileFor does (:625-630 -- the
     *            characters a file name cannot hold become '_', blank becomes "Not Named"): a property of the file system, not
     *            of any process.
     *  ⚠ NULLABLE [jsonRead] (CODE RULE 1): null means "there is no such file" -- the answer Android's own reads give
     *            (`takeIf { it.exists() }` / `if (!f.exists()) return null`), not a failure. A read that throws also answers
     *            null and logs, exactly as RouteDraftStore's runCatching reads do.
     * ⭐ ONE SETUP POINT, NOT A PARAMETER ON EVERY CALL: the Android wrapper (convoy/RouteExplorer.kt) sets it once in its init, so
     *   every call site keeps its 2.7e signature. lateinit, not nullable (CODE RULE 1): a platform that forgot to set it fails on the
     *   first draft with UninitializedPropertyAccessException instead of silently writing nothing. Set before any thread can call in
     *   (the wrapper's object initialiser), so it needs no @Volatile. */
    class Env(
        val nowIso: () -> String,
        val jsonCreate: (path: String) -> Boolean,
        val jsonRead: (path: String) -> String?,
        val jsonWrite: (path: String, text: String) -> Boolean,
        val jsonDelete: (path: String) -> Boolean,
        /** ROUTECLEAR-2026-11-23: LIST -- the route json files directly under the root, by file name
         *  ("Bar 10 Loop.json"). RouteDraftStore.listDrafts' own enumeration
         *  (`dir.listFiles { it.isFile && it.name.endsWith(".json") }`), and like it this does NOT
         *  descend into batch/. Empty list when the folder is absent or unreadable -- "no route files"
         *  is the answer, not a failure. */
        val jsonList: () -> List<String>,
        /** JSONRENAME-2026-11-23: RENAME -- move [from] onto [to], replacing it. false when [from] is not
         *  there or the move fails. This is what makes the draft write ATOMIC: persist writes a
         *  .tmp and renames it on, so a crash mid-write leaves the previous draft intact
         *  (RouteDraftStore.persist:724-734). Both platforms have a real rename -- File.renameTo
         *  on Android, okio atomicMove on the iPad -- so neither falls back to copy-and-delete. */
        val jsonRename: (from: String, to: String) -> Boolean,
    )
    lateinit var env: Env

    // ── STEP13: the JVM / Android pieces, in common Kotlin, each identical to what 2.7e called ──

    /** STEP13: Math.toRadians as the shared code already uses it -- GtRead.toRadians (libcore's angdeg / 180.0 * PI).
     *  ⚠ PORT_NOTES risk 1: if the Droid's Math.toRadians is JDK 9+'s `angdeg * 0.017453292519943295`, change THIS line only. */
    // STEP13C-D-2026-11-07: Droid 1's Math.toRadians IS angdeg * DEGREES_TO_RADIANS (probe: 100,000 of 100,000 values; x/180*PI only
    //  75,498). The constant is Java's own; the same multiplication on the iPad, so both platforms match the 2.7e numbers exactly.
    private fun toRadians(deg: Double) = deg * 0.017453292519943295

    /** STEP13: java.lang.Math.round(double), Java's own algorithm (JDK 8+), so every platform rounds as the Droid does --
     *  ties up, NaN -> 0, out of range -> Long.MIN/MAX (kotlin's roundToLong throws on NaN; Kotlin/Native's uses floor(x + 0.5)). */
    private fun jRound(a: Double): Long {
        val longBits = a.toRawBits()
        val biasedExp = (longBits and 0x7ff0000000000000L) shr 52
        val shift = (53 - 2 + 1023) - biasedExp
        if ((shift and -64L) == 0L) {
            var r = (longBits and 0x000fffffffffffffL) or (0x000fffffffffffffL + 1)
            if (longBits < 0) r = -r
            return ((r shr shift.toInt()) + 1) shr 1
        }
        return a.toLong()
    }

    /** STEP13: org.json refused NaN / Infinity at put() (JSONException "Forbidden numeric value: ..") and the build stopped there;
     *  kotlinx would write them. So every Double the draft holds goes through here and stops the build at the same place. */
    private fun num(d: Double): JsonPrimitive {
        if (d.isNaN() || d.isInfinite()) throw IllegalArgumentException("Forbidden numeric value: $d")
        return JsonPrimitive(d)
    }

    /** STEP13: db.rawQuery(sql, args).use { c -> .. }. Every value bound as TEXT -- Android's rawQuery binds every selectionArg as a
     *  String, so SQLite's comparison affinity (a REAL column against a TEXT value) is 2.7e's. Closed whatever happens, as use{} did.
     *  The 2.7e calls that passed null as the args pass emptyList(). */
    private inline fun <T> rawQuery(db: SQLiteConnection, sql: String, args: List<String>, body: (SQLiteStatement) -> T): T {
        val st = db.prepare(sql)
        try {
            args.forEachIndexed { i, a -> st.bindText(i + 1, a) }
            return body(st)
        } finally { st.close() }
    }

    /** STEP13: Cursor.getString -- NULL -> null, a REAL as CursorWindow writes it ("%g"), else SQLite's text (GtRead.cellText). */
    private fun str(c: SQLiteStatement, i: Int): String? = GtRead.cellText(c, i)

    /** STEP13: Cursor.getInt -- (int) of the column's long. */
    private fun int(c: SQLiteStatement, i: Int): Int = c.getLong(i).toInt()

    /** STEP13: java.util.PriorityQueue (offer / poll), its own binary heap: siftUpUsingComparator / siftDownUsingComparator line for
     *  line. ⚠ Not any heap: with EQUAL distances the order nodes leave the queue decides which predecessor Dijkstra keeps (strict <),
     *  so a different heap gives a different path of the same length -- different trails, different route. */
    private class JPQ<T>(private val cmp: Comparator<in T>) {
        private val es = ArrayList<T>()
        fun isNotEmpty() = es.isNotEmpty()
        fun add(x: T) {
            es.add(x)
            var k = es.size - 1
            while (k > 0) {
                val parent = (k - 1) ushr 1
                val e = es[parent]
                if (cmp.compare(x, e) >= 0) break
                es[k] = e
                k = parent
            }
            es[k] = x
        }
        fun poll(): T {
            val result = es[0]
            val n = es.size - 1
            val x = es.removeAt(n)
            if (n > 0) {
                var k = 0
                val half = n ushr 1
                while (k < half) {
                    var child = (k shl 1) + 1
                    var c = es[child]
                    val right = child + 1
                    if (right < n && cmp.compare(c, es[right]) > 0) { child = right; c = es[child] }
                    if (cmp.compare(x, c) <= 0) break
                    es[k] = c
                    k = child
                }
                es[k] = x
            }
            return result
        }
    }

    // ── measured constants. Do not tune without re-running the sweep. ──
    private const val SNAP_FT = 25.0
    private const val CAUTION_FT = 10.0
    private const val POI_BUF_MI = 0.5

    /* ROUTEASSIST-2026-08-25A4 -- how far a pin may sit from the routable
     * network before it is not a pin on the network at all. Both taken
     * from nav_pass6b_sweep_2026-08-24.py, which is where the measured
     * numbers came from; do not tune them here without re-running it.
     *
     * The anchor gets a wider cap because a trailhead is a physical AREA
     * -- trucks and trailers -- and the rider taps the marker, not the
     * tread. Panguitch's own trailhead measured 3,814 ft out.
     */
    private const val SNAP_ANCHOR_MI = 2.0
    private const val SNAP_POINT_MI = 0.5
    // AIPINNEAR-2026-11-11 (Fred 09:25-09:27): pins may go on ANY trail network within 1/2 mile of the trailhead (as the search's starts do).
    //  false = the pin check uses only the largest nearby network (the check before 11-11).
    private const val PIN_ANY_NEARBY_NETWORK = true
    private const val PENALTY = 2.2
    // AIRETURNFILL-2026-11-11 (Fred 11-11): finish each ride -- come back by another trail (PENALTY on used trails) and fill toward the
    //  ceiling. false = today's rides exactly (the shortest tour through each combination).
    private const val RETURN_AND_FILL = true
    private const val MAX_RETRACE_PCT = 30.0   // AIRETURNFILL-2026-11-11: a fill step that would ride more than this share twice is refused
    private const val FILL_VIAS = 160          // AIRETURNFILL-2026-11-11: junctions of the start's network tried as fill points (an even sample)
    private const val FILL_STEPS = 10          // AIRETURNFILL-2026-11-11: fill attempts per ride
    private const val VARIATIONS = 2           // AIVARIATIONS-2026-11-11: more versions of each ride, on different trails (0 = none)
    private const val TRIES = 2500
    private const val BEAM_TOP = 5

    /** What the caller asks for. */
    data class Request(
        val anchorLat: Double,
        val anchorLon: Double,
        val name: String,
        val milesLow: Double,
        val milesHigh: Double,
        val mphLow: Double,
        val mphHigh: Double,
        // STEP13 CODE RULE 1 (defaults kept from 2.7e): maxRoutes and seed are not read by the search since NEWENGINE-2026-08-26
        //  (enumerate, not random restarts) and no caller passes them; includePoints is omitted by assess() callers, which pass
        //  their points separately.
        val maxRoutes: Int = 4,
        /** Must-visit points. Empty = explore mode. */
        val includePoints: List<Pair<Double, Double>> = emptyList(),
        val seed: Long = 20260823L,
    )

    data class Progress(val step: String, val detail: String = "")

    data class Suggestion(
        val name: String,
        val miles: Double,
        val hoursLow: Double,
        val hoursHigh: Double,
        val featureCount: Int,
        val featureMix: String,
        val draftName: String,
    )

    // ══════════════════════════════════════════════════════════════════
    // THE GRAPH
    // ══════════════════════════════════════════════════════════════════

    private class Edge(
        val u: Long, val v: Long, val miles: Double,
        val name: String?, val trailId: String,
        val pts: List<DoubleArray>,
    )

    /**
     * ⭐ CACHED, keyed on corridor + trail count.
     *
     * Building the graph is the HEAVY step — 27,000 edges was seconds on a
     * laptop and it is the SAME work every time for the same area. Per-request
     * would rebuild it on every tap. Once-at-import is wrong because the
     * corridor depends on where the rider drops the pin, which is not known at
     * import.
     *
     * ⚠ INVALIDATION: a new import changes the trails, so trailCount is part of
     * the key. Nothing else needs tracking.
     */
    private class Graph(
        val key: String,
        val nodes: HashMap<Long, DoubleArray>,
        val edges: ArrayList<Edge>,
        val adj: HashMap<Long, ArrayList<IntArray>>,   // node -> [neighbour, edgeIdx]
        val gapFt: HashMap<Long, Double>,              // junction spread, for cautions
        val jCentre: HashMap<Long, DoubleArray>,       // the junction's true middle
        val mainComponent: HashSet<Long>,
        // GRAPHADJ-2026-10-28: the adjacency the SEARCH walks (node -> [neighbour, edgeIdx]), one per graph. Was the module-level
        // gAdj, shared by every run while each run had its own edge list -- split entries piled up and pointed past the list.
        val lAdj: HashMap<Long, ArrayList<LongArray>>,
    )

    /** AIFAIL-2026-11-03: what the last search worked on -- the failed-build notice, its record and the log. -1 / "" = not reached. */
    class SearchStats {
        @Volatile var trails = -1
        @Volatile var networks = -1
        @Volatile var junctions = -1
        @Volatile var features = -1
        @Volatile var areaMi = ""
        @Volatile var stop = ""
        @Volatile var omitted = ""   // trails in the search area FILTER left out, by reason
        @Volatile var trailMiles = -1.0   // AIFAILNOTICE-2026-11-11: miles of trail in the networks the search starts on; -1 = not reached
        @Volatile var longestMiles = -1.0   // AIFAILLONGEST-2026-11-11: the longest loop solved that is within the ceiling; -1 = none
        @Volatile var longestFeatures = 0   // AIFAILLONGEST-2026-11-11
    }
    @Volatile var lastStats = SearchStats()
        private set
    @Volatile private var lastTrailsRead = -1

    /** PLANTABLE-2026-11-03 (Fred 07:39-07:41): one line of the plan's trail table -- a trail type under a use, its public and private
     *  counts in the search area, and whether FILTER includes the type and the use. */
    data class SelRow(val use: String, val type: String, val pub: Int, val priv: Int, val typeOn: Boolean, val useOn: Boolean)

    /** PLANTABLE-2026-11-03: the plan's trail table. An empty one (no rows, total 0) = not counted yet. */
    data class SelTable(val area: String = "", val rows: List<SelRow> = emptyList(), val restricted: Int = 0,
                        val restrictedOn: Boolean = true, val publicOn: Boolean = true, val privateOn: Boolean = false,
                        val searched: Int = 0, val total: Int = 0,
                        val pieces: Int = 0)   // RESTRICTEDNEVER-2026-11-03: trails with restricted pieces in the area (0 = none)

    /** PLANTABLE-2026-11-03: the trails in [req]'s search area by use and trail type, public / private, against FILTER. */
    fun selectionTable(db: SQLiteConnection, req: Request): SelTable = try {
        val box = corridorBox(req)
        val f = TrailFilterState
        val args = listOf(box[1].toString(), box[0].toString(), box[3].toString(), box[2].toString())
        val m = LinkedHashMap<String, IntArray>()   // "use|type" -> [public, private]
        var rst = 0; var total = 0
        rawQuery(db, "SELECT COALESCE(use_type,''), COALESCE(carto_code,'shape only'), COALESCE(land_status,'PUBLIC'), COUNT(*) " +
            "FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=? GROUP BY 1,2,3", args) { c ->
            while (c.step()) {
                val n = int(c, 3); total += n
                when (str(c, 2)) {
                    "RESTRICTED" -> rst += n
                    else -> { val a = m.getOrPut(str(c, 0) + "|" + str(c, 1)) { IntArray(2) }
                              if (str(c, 2) == "PRIVATE") a[1] += n else a[0] += n }
                }
            }
        }
        var searched = 0
        rawQuery(db, "SELECT COUNT(*) FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=?" + f.whereOrEmpty() + " AND COALESCE(land_status,'') <> 'RESTRICTED'", args) {
            if (it.step()) searched = int(it, 0) }   // RESTRICTEDNEVER-2026-11-03: restricted never searched
        var pieces = 0   // RESTRICTEDNEVER-2026-11-03: trails with restricted pieces (routed on their open parts)
        rawQuery(db, "SELECT COUNT(*) FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=? AND restricted_geom IS NOT NULL AND COALESCE(land_status,'') <> 'RESTRICTED'", args) {
            if (it.step()) pieces = int(it, 0) }
        fun useLabel(u: String) = when (u) { "MOTORIZED" -> "Motorized"; "NON-MOTORIZED" -> "Non-motorized"; else -> "Use not recorded" }
        fun useOrder(u: String) = when (u) { "MOTORIZED" -> 0; "NON-MOTORIZED" -> 1; else -> 2 }
        fun useOn(u: String) = when (u) { "MOTORIZED" -> f.use != "NON-MOTORIZED"; "NON-MOTORIZED" -> f.use != "MOTORIZED"; else -> true }
        val rows = m.entries.map { e -> val (u, t) = e.key.split("|", limit = 2).let { it[0] to it[1] }; Triple(u, t, e.value) }
            .sortedWith(compareBy({ useOrder(it.first) }, { -(it.third[0] + it.third[1]) }))
            .map { (u, t, a) -> SelRow(useLabel(u), t, a[0], a[1], t !in f.off, useOn(u)) }
        SelTable(GtFmt.f((box[1] - box[0]) * 69.0, 0) + " x " + GtFmt.f((box[3] - box[2]) * 69.0 * cos(toRadians((box[0] + box[1]) / 2)), 0) + " mi",
            rows, rst, f.restricted, f.land != "PRIVATE", f.land != "PUBLIC", searched, total, pieces)
    } catch (e: Exception) { log.w { "PLANTABLE: ${e.message}" }; SelTable() }

    /**
     * AIFAIL-2026-11-03 v5 (Fred 06:54): the trails in [req]'s search area by class -- land, use, each trail type -- each selected
     * (its count) or left out (how many), and the totals searched / left out. For the AI plan, shown all the time. "" on a failure.
     */
    fun selectionBreakdown(db: SQLiteConnection, req: Request): String = try {
        val box = corridorBox(req)
        val f = TrailFilterState
        val args = listOf(box[1].toString(), box[0].toString(), box[3].toString(), box[2].toString())
        val cat = HashMap<String, Int>(); val land = HashMap<String, Int>(); val use = HashMap<String, Int>()
        var unoff = 0; var total = 0
        rawQuery(db, "SELECT COALESCE(carto_code,'shape only'), COALESCE(land_status,'PUBLIC'), COALESCE(use_type,''), COALESCE(status,''), COUNT(*) " +
            "FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=? GROUP BY 1,2,3,4", args) { c ->
            while (c.step()) {
                val n = int(c, 4); total += n
                // STEP13: !! -- each is a COALESCE(..), never NULL (2.7e's platform String took the same value)
                cat[str(c, 0)!!] = (cat[str(c, 0)!!] ?: 0) + n
                land[str(c, 1)!!] = (land[str(c, 1)!!] ?: 0) + n
                use[str(c, 2)!!] = (use[str(c, 2)!!] ?: 0) + n
                if (str(c, 3) == "UNOFFICIAL" || str(c, 3) == "UNCERTAIN") unoff += n
            }
        }
        var searched = 0
        rawQuery(db, "SELECT COUNT(*) FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=?" + f.whereOrEmpty() + " AND COALESCE(land_status,'') <> 'RESTRICTED'", args) {
            if (it.step()) searched = int(it, 0) }   // RESTRICTEDNEVER-2026-11-03: restricted never searched
        fun fmt(n: Int) = GtFmt.d(n)
        fun item(name: String, on: Boolean, n: Int) = if (on) "✓ $name ${fmt(n)}" else "✗ $name ${fmt(n)} left out"
        val area = GtFmt.f((box[1] - box[0]) * 69.0, 0) + " x " + GtFmt.f((box[3] - box[2]) * 69.0 * cos(toRadians((box[0] + box[1]) / 2)), 0) + " mi"
        val types = cat.entries.sortedByDescending { it.value }.map { item(it.key, it.key !in f.off, it.value) } +
            (if (unoff > 0) listOf(item("unofficial / uncertain", TrailFilterState.ROW_UNOFFICIAL !in f.off, unoff)) else emptyList())
        "Trails in the search area ($area): ${fmt(total)} — ${fmt(searched)} searched, ${fmt(total - searched)} left out\n" +
            "Land: " + listOf(item("Public", f.land != "PRIVATE", land["PUBLIC"] ?: 0), item("Private", f.land != "PUBLIC", land["PRIVATE"] ?: 0),
                item("Restricted", f.restricted, land["RESTRICTED"] ?: 0)).joinToString(" · ") + "\n" +
            "Use: " + listOf(item("Motorized", f.use != "NON-MOTORIZED", use["MOTORIZED"] ?: 0),
                item("Non-motorized", f.use != "MOTORIZED", use["NON-MOTORIZED"] ?: 0)).joinToString(" · ") + "\n" +
            "Trail types: " + types.joinToString(" · ")
    } catch (e: Exception) { log.w { "AIFAIL breakdown: ${e.message}" }; "" }

    /** AIFAIL-2026-11-03 (Fred 06:51): trails in the search area that FILTER left out of the search, by reason ("" = none). */
    private fun omittedByFilter(db: SQLiteConnection, box: DoubleArray): String = try {
        val f = TrailFilterState
        val args = listOf(box[1].toString(), box[0].toString(), box[3].toString(), box[2].toString())
        // CODE RULE 1 (STEP13, the default is 2.7e's): [more] = the values for the ?s in [extra]; a condition with no ? of its own has none.
        fun n(extra: String, more: List<String> = emptyList()): Int = rawQuery(db,
            "SELECT COUNT(*) FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=? AND " + extra, args + more
        ) { if (it.step()) int(it, 0) else 0 }
        val parts = ArrayList<String>()
        fun add(c: Int, what: String) { if (c > 0) parts.add(GtFmt.d(c) + " " + what) }
        if (f.land == "PUBLIC") add(n("land_status='PRIVATE'"), "on private land")
        if (f.land == "PRIVATE") add(n("land_status='PUBLIC'"), "on public land")
        if (!f.restricted) add(n("land_status='RESTRICTED'"), "restricted")
        if (f.use == "MOTORIZED" || f.use == "NON-MOTORIZED") add(n("use_type IS NOT NULL AND use_type<>?", listOf(f.use)), "not " + f.use.lowercase())
        for (c in f.off.sorted()) {
            if (c == TrailFilterState.ROW_UNOFFICIAL) add(n("status IN ('UNOFFICIAL','UNCERTAIN')"), "unofficial / uncertain")
            else add(n("COALESCE(carto_code,'shape only')=?", listOf(c)), c)
        }
        parts.joinToString(", ")
    } catch (e: Exception) { log.w { "AIFAIL omitted count: ${e.message}" }; "" }

    private var cached: Graph? = null
    /** STEP13C-C-2026-11-07: drop the cached trail network (the certification runs 2.7e's builder and this one side by side and
     *  must not hold both networks at once -- 11-07 19:25 OutOfMemoryError). The next search builds it again. */
    fun clearCache() { cached = null }

    /* GRAPHCOPY-2026-08-29: a cache hit hands back a COPY, never the original.
     *
     * ⛔ THE BUG THIS FIXES. splitEdgeAt(g, ..) writes into the graph it is
     * given, and a cache hit used to return the cached object itself. So the
     * first run's pins carved up the cache, and every later run in that
     * corridor started from a topology no rider ever asked for.
     *
     * Fred, 08-29: "one was the first run of the day and another followed a
     * previous run in that area." A cold cache was right; a warm one was not.
     *
     * ⚠ NOT A CACHE KEY. Adding the pin set to the key would rebuild when the
     * pins differ, but two identical runs would still hit, and the second would
     * inherit the first's splits. This is unconditional.
     *
     * ⭐ EVERY MUTABLE FIELD. adj's lists are appended to by splitEdgeAt, so
     * each list is copied, not just the map. edges is appended to, so the list
     * is copied. The DoubleArray values in nodes/gapFt/jCentre are replaced
     * rather than written through, so sharing them is safe and cheap.
     */
    private fun copyOf(g: Graph): Graph = Graph(
        key = g.key,
        nodes = HashMap(g.nodes),
        edges = ArrayList(g.edges),
        adj = HashMap<Long, ArrayList<IntArray>>(g.adj.size).also { m ->
            for ((k, v) in g.adj) m[k] = ArrayList(v)
        },
        gapFt = HashMap(g.gapFt),
        jCentre = HashMap(g.jCentre),
        mainComponent = HashSet(g.mainComponent),
        lAdj = HashMap<Long, ArrayList<LongArray>>(g.lAdj.size).also { m ->   // GRAPHADJ-2026-10-28: inner lists too -- splitEdgeAt appends
            for ((k, v) in g.lAdj) m[k] = ArrayList(v)
        },
    )

    private val NONAMES = setOf("", "not named", "unnamed", "none", "null", "n/a", "-")
    private val WATER = setOf("spring")
    private val VIEW = setOf("peak", "cliff", "volcano")
    /* USERPOI-2026-08-25E: the rider's own dropped points.
     *
     * ⚠ A CLASS OF ITS OWN, deliberately. scoreSet decays base value per
     * class -- base/(1+0.22*(n-1)) -- so pins sharing a natural class would
     * dilute each other AND the natural POIs of that class.
     *
     * ⛔ The decay still applies WITHIN this class, because scoreSet is
     * shared and changing it would move every natural POI too. So the base
     * is set high enough that the TENTH pin -- 60/(1+0.22*9) = 20.1 -- still
     * far outweighs a peak at 3.0. The pins percolate to the top on gain
     * per mile, which is what Fred specified.
     */
    private const val USERPIN = "userpin"
    private const val USERPIN_BASE = 60.0

    /**
     * ROUTEREACH-2026-08-23W: NOT EVERY fclass IS A FEATURE. These are administrative
     * or trivial and were being scored as though a rider would ride to them --
     * 13 inside the Panguitch box, 24 in the wider one.
     */
    /* JUNKCLASS-2026-08-26: settlements are not features to ride to.
     *
     * ⛔ locality (3,271), hamlet (1,220) and suburb (47) were NOT in this set,
     * so they scored 1.0 each and pulled routes into towns -- Fred, 08-26:
     * "my route created in towns and developments". A locality sits on roads,
     * so a route built to reach one FOLLOWS ROADS to get there.
     *
     * ⚠ locality is also where trailheads live: "Devils Garden Trailhead" is
     * fclass=locality, so the engine was scoring trailheads as destinations.
     *
     * ⭐ An ALLOW-LIST would be safer than this block-list -- an unrecognised
     * class currently scores 1.0 and gets ridden to by default. Left as a
     * separate decision.
     */
    private val JUNK = setOf("county", "city", "town", "tree", "village",
        "locality", "hamlet", "suburb", "farm")

    private fun realName(n: String?): Boolean =
        !n.isNullOrBlank() && n.trim().lowercase() !in NONAMES

    private fun hav(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val r = 3958.8
        val p1 = toRadians(aLat); val p2 = toRadians(bLat)
        val dp = p2 - p1
        val dl = toRadians(bLon - aLon)
        val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * asin(sqrt(min(1.0, h)))
    }

    /** WKT LINESTRING -> points. ⚠ WKT is lon lat; we store lat lon. */
    private fun wktPoints(wkt: String?): List<DoubleArray> {
        if (wkt.isNullOrBlank()) return emptyList()
        val out = ArrayList<DoubleArray>()
        val m = Regex("(-?\\d+\\.?\\d*)\\s+(-?\\d+\\.?\\d*)").findAll(wkt)
        for (g in m) {
            val lon = g.groupValues[1].toDoubleOrNull() ?: continue
            val lat = g.groupValues[2].toDoubleOrNull() ?: continue
            out.add(doubleArrayOf(lat, lon))
        }
        return out
    }

    /** RELEASEF-2026-10-08 TRAILHEADNEAR2: the aim ring's radius -- MUST equal showAimRing() in grouptrack_map.html
     *  (L.circle radius 402, "a quarter mile"; the ring is half a mile across). Change both together.
     *  AIFAILCHECK-2026-11-03 (Fred 07:18): 1/2 mile from the trailhead, the ring 1 mile across, cross hairs at the centre --
     *  vec_ports.js gtAim() (805) is the map's ring now. */
    const val AIM_RING_M = 805.0

    /** AIFAILCHECK-2026-11-03 v2 (Fred 07:21 "allow an extra 200 meters for fat fingers"): every trailhead check accepts a trail
     *  this close -- the ring drawn stays AIM_RING_M. */
    const val TRAILHEAD_CHECK_M = AIM_RING_M + 200.0

    /** RELEASEF-2026-10-08 TRAILHEADNEAR2 (Fred): metres from (lat, lon) to the nearest trail the MAP KEY shows -- the
     *  same filter the search routes on -- or null if none within [maxM]. Point-to-segment, local flat projection.
     *  CODE RULE 1 (STEP13, defaults kept from 2.7e): RouteModule omits [maxM] and [filter] for the ordinary check (the fat-finger
     *  distance, on what FILTER shows) and passes both -- TRAILHEAD_CHECK_M, "" -- to ask whether a trail FILTER HIDES is there.
     *  The null return is the answer "no trail within maxM", not a shortcut. */
    fun nearestShownTrailMeters(db: SQLiteConnection, lat: Double, lon: Double, maxM: Double = TRAILHEAD_CHECK_M,   // AIFAILCHECK-2026-11-03 v2
                                filter: String = TrailFilterState.whereOrEmpty()): Double? {
        val ky = 111_320.0
        val kx = 111_320.0 * max(0.1, cos(toRadians(lat)))
        val dLat = maxM / ky; val dLon = maxM / kx
        var best = Double.MAX_VALUE
        rawQuery(db, "SELECT geometry FROM trails WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=?" + filter,
            listOf((lat + dLat).toString(), (lat - dLat).toString(), (lon + dLon).toString(), (lon - dLon).toString())
        ) { c ->
            while (c.step()) {
                val pts = wktPoints(str(c, 0))
                for (i in pts.indices) {
                    val ax = (pts[i][1] - lon) * kx; val ay = (pts[i][0] - lat) * ky
                    if (i == 0) { best = min(best, kotlin.math.sqrt(ax * ax + ay * ay)); continue }
                    val bx = (pts[i - 1][1] - lon) * kx; val by = (pts[i - 1][0] - lat) * ky
                    val dx = ax - bx; val dy = ay - by; val l2 = dx * dx + dy * dy
                    val t = if (l2 == 0.0) 0.0 else ((-bx) * dx + (-by) * dy) / l2
                    val tt = t.coerceIn(0.0, 1.0)
                    val px = bx + tt * dx; val py = by + tt * dy
                    best = min(best, kotlin.math.sqrt(px * px + py * py))
                }
            }
        }
        log.i { "TRAILHEADNEAR2: nearest shown trail " + (if (best == Double.MAX_VALUE) "none" else GtFmt.f(best, 0) + " m") }
        return if (best <= maxM) best else null
    }

    /**
     * AIFAILCHECK-2026-11-03 (Fred 07:14 "no connecting trails to deliver the mileage range"): miles of trail connected to the trail
     * nearest the start, inside [req]'s search area, on the trails FILTER shows -- the search's own network (cached: the search
     * that follows reuses it). 0 when no network or no trail near the start.
     */
    fun connectedMiles(db: SQLiteConnection, req: Request): Double = try {
        val box = corridorBox(req)
        var trailCount = 0
        rawQuery(db, "SELECT COUNT(*) FROM trails", emptyList()) { if (it.step()) trailCount = int(it, 0) }
        val g = buildGraph(db, box, trailCount, null)
        var bd = Double.MAX_VALUE; var start = -1L
        for (e in g.edges) {
            for (j in 0 until e.pts.size - 1) {
                val pr = projectOnSeg(req.anchorLat, req.anchorLon, e.pts[j], e.pts[j + 1])
                if (pr.second < bd) { bd = pr.second; start = e.u }
            }
        }
        if (start < 0 || bd * 1609.344 > TRAILHEAD_CHECK_M) 0.0 else {
            val seen = HashSet<Long>(); val q = ArrayDeque<Long>(); val used = HashSet<Long>()
            seen.add(start); q.add(start)
            var miles = 0.0
            while (q.isNotEmpty()) {
                val n = q.removeFirst()
                for (a in g.lAdj[n] ?: continue) {
                    val nb = a[0]; val ei = a[1]
                    if (used.add(ei) && ei >= 0 && ei < g.edges.size) miles += g.edges[ei.toInt()].miles
                    if (seen.add(nb)) q.add(nb)
                }
            }
            log.i { "AIFAILCHECK: ${GtFmt.f(miles, 0)} mi connected to the start (${seen.size} junctions)" }
            miles
        }
    } catch (e: Exception) { log.w { "AIFAILCHECK connected miles: ${e.message}" }; -1.0 }

    /** Snapped grid key. Packs the two cell indices into one Long. */
    private fun cellKey(lat: Double, lon: Double): Long {
        val d = (SNAP_FT / 5280.0) / 69.0
        val a = jRound(lat / d)
        val b = jRound(lon / d)
        return (a shl 32) xor (b and 0xffffffffL)
    }

    /**
     * ⭐ THE CORRIDOR IS DERIVED, NOT SUPPLIED. A loop cannot get further from
     * home than half its length, so half the mileage ceiling is the radius —
     * with a margin, because trails wander. Nobody should be asked for a
     * bounding box.
     */
    private fun corridorBox(req: Request): DoubleArray {
        // ROUTEREACH-2026-08-23W: the old formula took half the ceiling, scaled it
        // down and added a margin -- 35 mi for an 80-mile ride, a 70x70 box,
        // 53,711 edges, and an OutOfMemoryError at java.lang.Long.valueOf while
        // building 112 Dijkstra tables.
        //
        // MEASURED at Panguitch, edges inside the box holding usable POIs:
        //     15 mi ->  6,193      25 mi -> 18,753
        //     20 mi ->  9,499      30 mi -> 26,682
        // An 80-mile round trip reaches ~25-30 mi out, so ceiling/3 is the shape.
        //
        // ⭐ VERIFIED, NOT ASSUMED: the research generator re-run with a derived
        // box at ceiling/3 gave 40,558 edges instead of 129,474 and produced
        // IDENTICAL routes -- Panguitch 1 at 78.6 mi, 13 features, 25% retrace,
        // every trail leg and mile marker matching. Nothing of value was lost.
        //
        // ⚠ The margin is thin. If this still OOMs, the next step is unboxing
        // the distance table, not shrinking the box further -- past here the
        // routes start getting worse.
        val radiusMi = req.milesHigh / 3.0
        val dLat = radiusMi / 69.0
        val dLon = radiusMi / (69.0 * max(0.2, cos(toRadians(req.anchorLat))))
        return doubleArrayOf(
            req.anchorLat - dLat, req.anchorLat + dLat,
            req.anchorLon - dLon, req.anchorLon + dLon
        )
    }

    private fun buildGraph(
        db: SQLiteConnection, box: DoubleArray, trailCount: Int,
        // CODE RULE 1 (STEP13): null = nobody is watching -- assess() and connectedMiles() run without a progress line; explore()
        //  passes its own (itself nullable, see there).
        onProgress: ((Progress) -> Unit)?,
        /**
         * STEP13 CODE RULE 1: every caller omits it today (2.7e's default) -- the default IS the rider's FILTER; the parameter is the
         * recipe-rebuild door described below.
         *
         * ROUTEFILTER-2026-09-02: the trail selection this build runs on.
         *
         * ⭐⭐ "WE ROUTE WHAT YOU PUT ON THE MAP" (Fred, 09-01). Until now the
         * map was filtered and the router was not, so a rider hid private roads
         * and the router kept building on them -- and picked a trailhead from a
         * picture that did not match the network underneath it.
         *
         * ⭐ A PARAMETER, NOT A GLOBAL READ (Fred, 09-02, choosing between
         * swapping the rider's settings for a rebuild and passing the value:
         * "option B is my preference"). A recipe rebuild passes the predicate
         * the recipe was BUILT with; nothing touches TrailFilterState, so a
         * crash mid-rebuild cannot strand the rider with someone else's filter.
         *
         * ⚠ whereOrEmpty(), not where(): a route build can run before a map
         * screen has loaded the state, and an unfiltered build is a far better
         * failure than a thrown exception halfway through a search.
         */
        filter: String = TrailFilterState.whereOrEmpty(),
    ): Graph {
        // ⛔⛔ THE FILTER IS PART OF THE CACHE KEY. Without it, two searches over
        // the same box with DIFFERENT filters collide on the same key and the
        // second silently gets the first one's graph -- the same class of bug
        // as the cached-graph copy note below, and harder to see because the
        // routes would look plausible.
        val key = GtFmt.f(box[0], 3) + "_" + GtFmt.f(box[1], 3) + "_" + GtFmt.f(box[2], 3) + "_" + GtFmt.f(box[3], 3) + "_" +
            trailCount + "_" + filter.hashCode()   // STEP13: was "%.3f_%.3f_%.3f_%.3f_%d_%d".format(..)
        // ⛔ COPY. Returning the cached graph itself let one run's pin splits
        // become the next run's starting topology — silently, and only when the
        // rider searched the same area twice.
        cached?.let {
            if (it.key == key) {
                onProgress?.invoke(Progress("Using cached map"))
                return copyOf(it)
            }
        }

        onProgress?.invoke(Progress("Reading trails"))
        val geoms = ArrayList<Triple<String, String?, List<DoubleArray>>>()
        rawQuery(db,
            // ROUTEFILTER-2026-09-02: the rider's selection, appended. Empty
            // when nothing is filtered, so the statement is what it always was.
            // RESTRICTEDNEVER-2026-11-03 (Fred 20:18): restricted land is never ridden -- a trail wholly in it is never read; a trail
            //  with restricted pieces is read as its OPEN parts (open_geom). Whatever FILTER says: restricted is map key only.
            "SELECT trail_id,name,geometry,open_geom,restricted_geom IS NOT NULL FROM trails " +
                "WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=?" +
                filter + " AND COALESCE(land_status,'') <> 'RESTRICTED'",
            listOf(box[1].toString(), box[0].toString(), box[3].toString(), box[2].toString())
        ) { c ->
            var cut = 0
            while (c.step()) {
                if (int(c, 4) == 1) {   // RESTRICTEDNEVER: its restricted pieces are not part of the network -- each open part is
                    cut++
                    for (m in Regex("\\(([^()]+)\\)").findAll(str(c, 3) ?: "")) {
                        val pp = wktPoints(m.groupValues[1])
                        if (pp.size >= 2) geoms.add(Triple(str(c, 0)!!, str(c, 1), pp))   // STEP13: !! -- see the note below
                    }
                    continue
                }
                val pts = wktPoints(str(c, 2))
                // STEP13: trail_id !! -- the trails table's key, never NULL. (2.7e read it as a platform String, so a NULL id would have
                //  gone on unchecked into touch / Edge; here it would stop the build. Unreachable either way -- PORT_NOTES.)
                if (pts.size >= 2) geoms.add(Triple(str(c, 0)!!, str(c, 1), pts))
            }
            log.i { "RESTRICTEDNEVER: $cut trail(s) routed on their open parts only; restricted trails never read" }
        }
        // ⚠ The count now reflects the FILTER, so a rider who has hidden half
        // the categories sees a smaller number here. That is the point -- it is
        // the network being searched, not the network that exists.
        lastTrailsRead = geoms.size   // AIFAIL-2026-11-03 (a cached graph has the same key, so the same count)
        onProgress?.invoke(Progress("Building the trail network", "${geoms.size} trails"))

        // pass A: which snapped vertices are shared by 2+ trails -> junctions
        val touch = HashMap<Long, HashSet<String>>()
        val spread = HashMap<Long, ArrayList<DoubleArray>>()
        for ((tid, _, pts) in geoms) {
            for (p in pts) {
                val k = cellKey(p[0], p[1])
                touch.getOrPut(k) { HashSet() }.add(tid)
                spread.getOrPut(k) { ArrayList() }.add(p)
            }
        }
        val shared = HashSet<Long>()
        val gapFt = HashMap<Long, Double>()
        val jCentre = HashMap<Long, DoubleArray>()
        for ((k, s) in touch) {
            if (s.size < 2) continue
            shared.add(k)
            val ps = spread[k]!!
            var g = 0.0
            for (i in ps.indices) {
                var j = i + 1
                while (j < min(ps.size, i + 6)) {
                    g = max(g, hav(ps[i][0], ps[i][1], ps[j][0], ps[j][1]) * 5280)
                    j++
                }
            }
            gapFt[k] = g
            // ⭐ neither trail's own vertex is the junction; the middle of them is
            jCentre[k] = doubleArrayOf(ps.sumOf { it[0] } / ps.size, ps.sumOf { it[1] } / ps.size)
        }

        // pass B: split every trail at its endpoints AND any shared vertex
        val nodes = HashMap<Long, DoubleArray>()
        val edges = ArrayList<Edge>()
        for ((tid, nm, pts) in geoms) {
            // STEP13: sortedSetOf (java.util.TreeSet) is JVM-only -- the same set, read back sorted: the same ascending distinct list.
            val cuts = LinkedHashSet<Int>(); cuts.add(0); cuts.add(pts.size - 1)
            for (i in 1 until pts.size - 1) if (cellKey(pts[i][0], pts[i][1]) in shared) cuts.add(i)
            val cl = cuts.sorted()
            for (i in 0 until cl.size - 1) {
                val seg = pts.subList(cl[i], cl[i + 1] + 1)
                if (seg.size < 2) continue
                var L = 0.0
                for (j in 0 until seg.size - 1)
                    L += hav(seg[j][0], seg[j][1], seg[j + 1][0], seg[j + 1][1])
                if (L <= 0.0005) continue
                val ka = cellKey(seg[0][0], seg[0][1])
                val kb = cellKey(seg[seg.size - 1][0], seg[seg.size - 1][1])
                if (ka == kb) continue
                nodes.getOrPut(ka) { seg[0] }
                nodes.getOrPut(kb) { seg[seg.size - 1] }
                edges.add(Edge(ka, kb, L, if (realName(nm)) nm else null, tid, ArrayList(seg)))
            }
        }

        val adj = HashMap<Long, ArrayList<IntArray>>()
        edges.forEachIndexed { i, e ->
            adj.getOrPut(e.u) { ArrayList() }.add(intArrayOf(e.v.toInt(), i))
            adj.getOrPut(e.v) { ArrayList() }.add(intArrayOf(e.u.toInt(), i))
        }
        // the int cast above loses the packed key, so rebuild properly
        adj.clear()
        val adj2 = HashMap<Long, ArrayList<LongArray>>()
        edges.forEachIndexed { i, e ->
            adj2.getOrPut(e.u) { ArrayList() }.add(longArrayOf(e.v, i.toLong()))
            adj2.getOrPut(e.v) { ArrayList() }.add(longArrayOf(e.u, i.toLong()))
        }
        val adjFinal = HashMap<Long, ArrayList<IntArray>>()
        for ((n, lst) in adj2) {
            val a = ArrayList<IntArray>()
            for (x in lst) a.add(intArrayOf(0, x[1].toInt()))
            adjFinal[n] = a
        }

        // largest connected component
        val seen = HashSet<Long>()
        var best = HashSet<Long>()
        for (n in adj2.keys) {
            if (n in seen) continue
            val comp = HashSet<Long>()
            val q = ArrayDeque<Long>().apply { add(n) }
            seen.add(n)
            while (q.isNotEmpty()) {
                val x = q.removeFirst(); comp.add(x)
                for (y in adj2[x] ?: emptyList()) {
                    if (seen.add(y[0])) q.add(y[0])
                }
            }
            if (comp.size > best.size) best = comp
        }
        onProgress?.invoke(
            Progress("Network ready", "${edges.size} sections, ${best.size} junctions")
        )

        val g = Graph(key, nodes, edges, adjFinal, gapFt, jCentre, best, adj2)   // GRAPHADJ-2026-10-28: adjacency inside the graph
        cached = g
        return copyOf(g)   // GRAPHADJ-2026-10-28: the cache keeps a clean graph; this run's splits go into its own copy
    }

    // ══════════════════════════════════════════════════════════════════
    // POIs
    // ══════════════════════════════════════════════════════════════════

    private class Poi(
        val name: String, val fclass: String,
        val lat: Double, val lon: Double, val offMi: Double,
    )

    private fun loadPois(
        db: SQLiteConnection, box: DoubleArray, g: Graph,
    ): HashMap<Long, ArrayList<Poi>> {
        val out = HashMap<Long, ArrayList<Poi>>()
        rawQuery(db,
            "SELECT name,fclass,lat,lon FROM reference_points " +
                "WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            listOf(box[0].toString(), box[1].toString(), box[2].toString(), box[3].toString())
        ) { c ->
            while (c.step()) {
                val nm = str(c, 0) ?: continue
                val fc = str(c, 1) ?: "other"
                if (fc in JUNK) continue      // ROUTEREACH-2026-08-23W

                val la = c.getDouble(2); val lo = c.getDouble(3)
                var bestK = 0L; var bestD = Double.MAX_VALUE
                for (k in g.mainComponent) {
                    val p = g.nodes[k] ?: continue
                    val d = hav(la, lo, p[0], p[1])
                    if (d < bestD) { bestD = d; bestK = k }
                }
                if (bestD <= POI_BUF_MI) {
                    out.getOrPut(bestK) { ArrayList() }.add(Poi(nm, fc, la, lo, bestD))
                }
            }
        }
        return out
    }

    /**
     * ⭐ VARIETY-WEIGHTED, AND DISTANCE-FREE. A second class of feature beats
     * another of the same, so four springs do not crowd out a summit. ⚠ THERE
     * IS NO DISTANCE TERM HERE AND THERE MUST NOT BE — see wrong turn 1.
     */
    private fun scoreSet(ks: List<Long>, poiAt: Map<Long, List<Poi>>): Double {
        val seen = HashSet<String>()
        val byClass = HashMap<String, Int>()
        var v = 0.0
        for (k in ks) for (p in poiAt[k] ?: emptyList()) {
            if (!seen.add(p.name)) continue
            val n = (byClass[p.fclass] ?: 0) + 1
            byClass[p.fclass] = n
            // USERPOI-2026-08-25E: the rider's pins outrank every natural class.
            val base = if (p.fclass == USERPIN) USERPIN_BASE
                else if (p.fclass in VIEW) 3.0 else if (p.fclass in WATER) 2.0 else 1.0
            v += base / (1.0 + 0.22 * (n - 1))
        }
        return v
    }

    // ══════════════════════════════════════════════════════════════════
    // SEARCH
    // ══════════════════════════════════════════════════════════════════

    private class Dij(val dist: HashMap<Long, Double>, val prev: HashMap<Long, LongArray>)

    private fun dijkstra(src: Long, g: Graph, pen: Map<Int, Double>): Dij {
        val dist = HashMap<Long, Double>(); dist[src] = 0.0
        val prev = HashMap<Long, LongArray>()
        val pq = JPQ<Pair<Double, Long>>(compareBy { it.first })   // STEP13: java.util.PriorityQueue
        pq.add(0.0 to src)
        while (pq.isNotEmpty()) {
            val (d, x) = pq.poll()
            if (d > (dist[x] ?: Double.MAX_VALUE)) continue
            for (nb in g.lAdj[x] ?: emptyList()) {
                val ei = nb[1].toInt()
                val w = g.edges[ei].miles * (pen[ei] ?: 1.0)
                val nd = d + w
                if (nd < (dist[nb[0]] ?: Double.MAX_VALUE)) {
                    dist[nb[0]] = nd
                    prev[nb[0]] = longArrayOf(x, ei.toLong())
                    pq.add(nd to nb[0])
                }
            }
        }
        return Dij(dist, prev)
    }

    private fun pathEdges(d: Dij, src: Long, dst: Long): List<Int>? {
        val out = ArrayList<Int>()
        var x = dst
        while (x != src) {
            val p = d.prev[x] ?: return null
            out.add(p[1].toInt()); x = p[0]
        }
        out.reverse(); return out
    }

    private fun nearestNode(lat: Double, lon: Double, g: Graph): Long {
        var bk = 0L; var bd = Double.MAX_VALUE
        for (k in g.mainComponent) {
            val p = g.nodes[k] ?: continue
            val d = hav(lat, lon, p[0], p[1])
            if (d < bd) { bd = d; bk = k }
        }
        return bk
    }

    // ══════════════════════════════════════════════════════════════════
    // ENTRY POINT
    // ══════════════════════════════════════════════════════════════════

    // ══════════════════════════════════════════════════════════════════════
    // ROUTEASSIST-2026-08-25A -- RIDER-ASSISTED ROUTING, STAGE 1 (feasibility)
    //
    // Measured 08-24 at Panguitch, points all within 13 miles of the trailhead:
    //   3 points -> 93.5 mi   5 -> 97.3   7 -> 110.6   10 -> 139.0
    // Three points already blow an 80-mile ceiling and seven more cost only 45.
    // THE BASE COST DOMINATES; the points are nearly free once you are in the
    // region. A rider cannot predict this from a map -- two points two miles
    // apart cost 32.9 network miles at that anchor -- which is the whole reason
    // this runs on every drop instead of once at the end.
    //
    // ⭐ EXACT, NOT APPROXIMATE. Held-Karp answers "the best possible is 93.5
    // miles", which a rider can act on. "We could not find one under 80" is not
    // something they can act on. k <= 10 so 2^k * k^2 is microseconds.
    //
    // ⚠ MEMORY. This holds one Dij per terminal for the duration of the call --
    // at most 11, roughly 9 MB over a 20k-node corridor. The 08-23 OOM was 112
    // simultaneous distance tables with boxed keys on a 256 MB heap. Releasing
    // each instead would mean re-running every Dijkstra to recover leg geometry
    // later, so they are held deliberately and released together on return.
    // The pin cap is what bounds this; if the cap goes, re-measure.
    // ══════════════════════════════════════════════════════════════════════

    /**
     * @param order      indices into (anchor + points), anchor first, visiting
     *                   order -- NOT the order they were dropped.
     * @param totalMiles the FLOOR. Shortest possible ride that visits them all.
     * @param legMiles   per hop, same order. This is what makes a 32-mile pin
     *                   read differently from a 2-mile one.
     * @param snapFeet   how far each pin moved to reach the network.
     * @param onFragment indices sitting on a disconnected piece of network.
     *                   A DIFFERENT PROBLEM FROM BEING FAR, and it must not be
     *                   reported as distance -- the rider would move the pin a
     *                   little and try again, forever.
     * @param unreachable indices dropped because no path exists in one or both
     *                   directions. Reported, never silently discarded.
     * @param marginalMiles what EACH PIN COST, aligned to (anchor + points) with
     *                   0.0 at index 0. tour(all) - tour(all minus this one).
     *                   -1.0 means the reduced tour could not be solved, so the
     *                   figure is unknown rather than zero -- do not render -1
     *                   as "free".
     *                   ⭐ THIS IS THE ACTIONABLE NUMBER. "You are 13 miles over"
     *                   tells a rider nothing about what to change; "this pin
     *                   added 32" does. 32 miles reads very differently from 2.
     * @param overMiles  how far the FLOOR exceeds req.milesHigh, or 0.0 when it
     *                   fits. Computed here because assess() already holds the
     *                   band -- a caller re-deriving it is a second place for
     *                   the ceiling to live.
     *                   ⚠ MEASURED 08-24: three pins cost 93.5 mi against an 80
     *                   ceiling at Panguitch, with every point inside 13 miles
     *                   of the trailhead. Over-band is the COMMON case. Whatever
     *                   renders this must not look like an error.
     */
    data class PinFeasibility(
        val order: List<Int>,
        val totalMiles: Double,
        val legMiles: List<Double>,
        val snapFeet: List<Double>,
        val onFragment: List<Int>,
        val unreachable: List<Int>,
        val marginalMiles: List<Double>,
        val overMiles: Double,
        /**
         * ROUTEASSIST-2026-08-25A4: how far the floor sits BELOW
         * req.milesLow, or 0.0 when it does not. Not the same state as a
         * fit -- under the floor there are miles that MUST be spent and
         * the scorer has room to work; over the ceiling no search helps.
         * overMiles alone reported both as 0.0.
         */
        val underMiles: Double
    )

    // ══════════════════════════════════════════════════════════════════════
    // ROUTEASSIST-2026-08-25A3 -- THE TWO RIDE SHAPES
    //
    // Fred, 08-25: "is this a loop route or return to a new route end dest.
    // that determines if a route end point must be dropped."
    //
    // ⭐ SEALED, NOT A NULLABLE END POINT. With `endLat: Double? = null` every
    // call site is ambiguous between "the rider chose a loop" and "the rider
    // has not answered yet" -- and those demand different UI. Same reasoning
    // that made ImportScope sealed (OsmImportStage.kt:28) rather than a
    // nullable Bbox. CODE RULE 1: the unanswered state is unrepresentable
    // instead of being spelled the same way as a real answer.
    // ══════════════════════════════════════════════════════════════════════
    sealed interface RouteShape {
        object Loop : RouteShape
        data class PointToPoint(val endLat: Double, val endLon: Double) : RouteShape
    }

    /**
     * Exact shortest OPEN path: starts at index 0, finishes at [endIdx],
     * visiting every other index once. Returns (order, miles).
     *
     * Same subset table as heldKarp, one terminal condition different -- no
     * leg home. Worst case here is start + end + 10 points, so the middle set
     * is 10 and the table is 2^10 * 10^2.
     */
    private fun heldKarpOpen(m: Array<DoubleArray>, endIdx: Int): Pair<List<Int>, Double> {
        val n = m.size
        if (endIdx <= 0 || endIdx >= n) return emptyList<Int>() to Double.MAX_VALUE
        val mid = (0 until n).filter { it != 0 && it != endIdx }
        val k = mid.size

        if (k == 0) {
            val d = m[0][endIdx]
            return if (d == Double.MAX_VALUE) emptyList<Int>() to Double.MAX_VALUE
            else listOf(0, endIdx) to d
        }

        val full = 1 shl k
        val dp = Array(full) { DoubleArray(k) { Double.MAX_VALUE } }
        val par = Array(full) { IntArray(k) { -1 } }

        for (i in 0 until k) {
            val d = m[0][mid[i]]
            if (d != Double.MAX_VALUE) dp[1 shl i][i] = d
        }

        for (mask in 0 until full) {
            for (last in 0 until k) {
                if (mask and (1 shl last) == 0) continue
                val cur = dp[mask][last]
                if (cur == Double.MAX_VALUE) continue
                for (nxt in 0 until k) {
                    if (mask and (1 shl nxt) != 0) continue
                    val step = m[mid[last]][mid[nxt]]
                    if (step == Double.MAX_VALUE) continue
                    val nm = mask or (1 shl nxt)
                    val cand = cur + step
                    if (cand < dp[nm][nxt]) {
                        dp[nm][nxt] = cand
                        par[nm][nxt] = last
                    }
                }
            }
        }

        var bestLast = -1
        var best = Double.MAX_VALUE
        for (last in 0 until k) {
            val t = dp[full - 1][last]
            if (t == Double.MAX_VALUE) continue
            val tail = m[mid[last]][endIdx]
            if (tail == Double.MAX_VALUE) continue
            val tot = t + tail
            if (tot < best) { best = tot; bestLast = last }
        }
        if (bestLast < 0) return emptyList<Int>() to Double.MAX_VALUE

        val rev = ArrayList<Int>()
        var mask = full - 1
        var last = bestLast
        while (last >= 0) {
            rev.add(mid[last])
            val p = par[mask][last]
            mask = mask xor (1 shl last)
            last = p
        }
        rev.reverse()
        return (listOf(0) + rev + listOf(endIdx)) to best
    }

    /**
     * The corridor box, shaped to the ride.
     *
     * ⛔ WHY THIS EXISTS. corridorBox() is a circle of milesHigh / 3 around the
     * TRAILHEAD, and its justification is loop geometry -- a loop cannot get
     * further from home than half its length. That reasoning does not survive a
     * point-to-point ride: an end point 40 miles out is perfectly realistic at
     * an 80-mile band and sits outside a 26.7-mile circle.
     *
     * ⚠⚠ AND THE FAILURE WOULD BE SILENT. nearestMainNode does not reject a
     * point outside the graph -- it returns the nearest node INSIDE it, which is
     * the box edge. The rider would get a confident, UNDER-stated mileage for a
     * route to somewhere they did not pick. No error, no warning, a plausible
     * number. That is worse than refusing.
     *
     * ⭐ THE SHAPE, from Fred 08-25: "an 80 mile straight shot is the only point
     * that can exist; a 60 mile ride with 10 miles of east west swing reduces
     * the maximum length to 79." The slack between the ceiling and the direct
     * distance IS the lateral budget, so the box is the start-end segment
     * buffered by half of it. Ends 78 apart on an 80 band: a thin corridor.
     * Ends 20 apart on a 60 band: a wide one. Usually SMALLER than today's
     * circle, not larger.
     *
     * ⚠ THE 2-MILE FLOOR IS A JUDGEMENT CALL, recorded as one. A literal
     * half-slack buffer on a near-straight-shot ride is thinner than trails
     * actually wander, so the box could exclude the only connecting trail and
     * report "cannot be routed" for a ride that genuinely fits at 79.5 miles.
     * The floor costs a slightly larger graph in the tightest case and buys
     * away a false negative. Remove it if refusing is preferred to guessing.
     */
    private fun corridorBoxFor(
        req: Request,
        shape: RouteShape,
        points: List<Pair<Double, Double>>
    ): DoubleArray {
        if (shape !is RouteShape.PointToPoint) return corridorBox(req)

        val direct = hav(req.anchorLat, req.anchorLon, shape.endLat, shape.endLon)
        val slack = (req.milesHigh - direct).coerceAtLeast(0.0)
        val bufMi = max(slack / 2.0, 2.0)

        var minLat = min(req.anchorLat, shape.endLat)
        var maxLat = max(req.anchorLat, shape.endLat)
        var minLon = min(req.anchorLon, shape.endLon)
        var maxLon = max(req.anchorLon, shape.endLon)

        // Include the rider's own points: they are inside the ride by
        // definition, and one dropped wide of the segment still has to be in
        // the graph or it snaps to the box edge -- the same silent failure the
        // end point would have had.
        for ((lat, lon) in points) {
            minLat = min(minLat, lat); maxLat = max(maxLat, lat)
            minLon = min(minLon, lon); maxLon = max(maxLon, lon)
        }

        val dLat = bufMi / 69.0
        val dLon = bufMi / (69.0 * max(0.2, cos(toRadians(req.anchorLat))))
        val box = doubleArrayOf(minLat - dLat, maxLat + dLat, minLon - dLon, maxLon + dLon)
        log.i {
            "corridorBoxFor: point-to-point direct=${GtFmt.f(direct, 1)} mi, " +
                "slack=${GtFmt.f(slack, 1)}, buffer=${GtFmt.f(bufMi, 1)} mi"
        }
        return box
    }

    /** Nearest node ON THE MAIN COMPONENT. Returns (nodeKey, miles). */
    private fun nearestMainNode(lat: Double, lon: Double, g: Graph): Pair<Long, Double> {
        var best = 0L
        var bestD = Double.MAX_VALUE
        for (k in g.mainComponent) {
            val p = g.nodes[k] ?: continue
            val d = hav(lat, lon, p[0], p[1])
            if (d < bestD) { bestD = d; best = k }
        }
        return best to bestD
    }

    /**
     * Nearest node over EVERY node, main component or not.
     *
     * Its only job is the comparison in assess(): if a pin is much closer to
     * some node than to anything routable, the rider is standing on a fragment.
     * Half the network is fragments (51% of nodes were in the main component at
     * Panguitch), so this is the common case, not an edge case.
     */
    private fun nearestAnyNode(lat: Double, lon: Double, g: Graph): Pair<Long, Double> {
        var best = 0L
        var bestD = Double.MAX_VALUE
        for ((k, p) in g.nodes) {
            val d = hav(lat, lon, p[0], p[1])
            if (d < bestD) { bestD = d; best = k }
        }
        return best to bestD
    }

    /**
     * Exact shortest closed tour from index 0 through every other index and
     * back. Returns (order, miles), or (emptyList, MAX_VALUE) when the matrix
     * has no complete tour.
     *
     * MAX_VALUE entries mean "no path" and are never added into -- every
     * accumulation is guarded, so an unreachable pair cannot overflow into a
     * plausible-looking small number.
     */
    private fun heldKarp(m: Array<DoubleArray>): Pair<List<Int>, Double> {
        val n = m.size
        if (n <= 1) return listOf(0) to 0.0
        if (n == 2) {
            val out = m[0][1]
            val back = m[1][0]
            if (out == Double.MAX_VALUE || back == Double.MAX_VALUE)
                return emptyList<Int>() to Double.MAX_VALUE
            return listOf(0, 1) to (out + back)
        }

        val k = n - 1
        val full = 1 shl k
        val dp = Array(full) { DoubleArray(k) { Double.MAX_VALUE } }
        val par = Array(full) { IntArray(k) { -1 } }

        for (i in 0 until k) {
            val d = m[0][i + 1]
            if (d != Double.MAX_VALUE) dp[1 shl i][i] = d
        }

        for (mask in 0 until full) {
            for (last in 0 until k) {
                if (mask and (1 shl last) == 0) continue
                val cur = dp[mask][last]
                if (cur == Double.MAX_VALUE) continue
                for (nxt in 0 until k) {
                    if (mask and (1 shl nxt) != 0) continue
                    val step = m[last + 1][nxt + 1]
                    if (step == Double.MAX_VALUE) continue
                    val nm = mask or (1 shl nxt)
                    val cand = cur + step
                    if (cand < dp[nm][nxt]) {
                        dp[nm][nxt] = cand
                        par[nm][nxt] = last
                    }
                }
            }
        }

        var bestEnd = -1
        var best = Double.MAX_VALUE
        for (last in 0 until k) {
            val t = dp[full - 1][last]
            if (t == Double.MAX_VALUE) continue
            val home = m[last + 1][0]
            if (home == Double.MAX_VALUE) continue
            val tot = t + home
            if (tot < best) { best = tot; bestEnd = last }
        }
        if (bestEnd < 0) return emptyList<Int>() to Double.MAX_VALUE

        val rev = ArrayList<Int>()
        var mask = full - 1
        var last = bestEnd
        while (last >= 0) {
            rev.add(last + 1)
            val p = par[mask][last]
            mask = mask xor (1 shl last)
            last = p
        }
        rev.reverse()
        return (listOf(0) + rev) to best
    }

    /** AICONNECTED-2026-11-11 (Fred 12:41): the trails CONNECTED to the trailhead -- every network within 1/2 mile of it (the search's starts,
     *  AIPINNEAR's pins), inside the search box, as polylines ([lat, lon] points) for the pin map. The same cached network as
     *  assess() and explore() (same box, same key). */
    fun connectedLines(
        spatialDb: SQLiteConnection,
        req: Request,
        shape: RouteShape
    ): List<List<DoubleArray>> {
        val points = emptyList<Pair<Double, Double>>()
        var trailCount = 0
        rawQuery(spatialDb, "SELECT COUNT(*) FROM trails", emptyList()) {
            if (it.step()) trailCount = int(it, 0)
        }

        val g = buildGraph(spatialDb, corridorBoxFor(req, shape, points), trailCount, null)
        if (g.mainComponent.isEmpty()) return emptyList()
        val alat = req.anchorLat; val alon = req.anchorLon
        val net = HashSet<Long>()
        for (ei in g.edges.indices) {
            val pts = g.edges[ei].pts
            var bd = Double.MAX_VALUE
            for (j in 0 until pts.size - 1) bd = minOf(bd, projectOnSeg(alat, alon, pts[j], pts[j + 1]).second)
            if (bd > 0.5) continue
            val u = g.edges[ei].u
            if (u in net) continue
            val q = ArrayDeque<Long>().apply { add(u) }; net.add(u)
            while (q.isNotEmpty()) { val x = q.removeFirst(); for (y in g.lAdj[x] ?: emptyList()) if (net.add(y[0])) q.add(y[0]) }
        }
        val out = ArrayList<List<DoubleArray>>()
        for (e in g.edges) if (e.u in net && e.v in net) out.add(e.pts)
        log.i { "AICONNECTED-2026-11-11: " + out.size + " trail section(s) connected to the trailhead (" + net.size + " junctions)" }
        return out
    }

    /**
     * What the rider's pins cost, right now.
     *
     * Called on every drop and every removal. `req` supplies the anchor and the
     * mileage band; only anchorLat/anchorLon/milesHigh are read, because the
     * corridor box is derived from milesHigh (REACH = ceiling / 3, the 08-23
     * OOM fix -- 53.4 x 53.4 miles at an 80-mile band).
     *
     * Returns null only when there is no connected network here at all, which
     * is a different message from "your pins cost too much".
     */
    fun assess(
        spatialDb: SQLiteConnection,
        req: Request,
        points: List<Pair<Double, Double>>,
        shape: RouteShape
    ): PinFeasibility? {
        var trailCount = 0
        rawQuery(spatialDb, "SELECT COUNT(*) FROM trails", emptyList()) {
            if (it.step()) trailCount = int(it, 0)
        }

        val g = buildGraph(spatialDb, corridorBoxFor(req, shape, points), trailCount, null)
        if (g.mainComponent.isEmpty()) {
            log.w { "assess: no connected network in corridor" }
            return null
        }

        // Terminal order is anchor, then the rider's points, then the end
        // point LAST when there is one. Keeping user points at 1..points.size
        // means every index the panel shows means the same thing in both
        // shapes -- marginal[3] is the third pin, loop or not.
        val all = ArrayList<Pair<Double, Double>>(points.size + 2)
        all.add(req.anchorLat to req.anchorLon)
        all.addAll(points)
        val endIdx = if (shape is RouteShape.PointToPoint) {
            all.add(shape.endLat to shape.endLon)
            all.size - 1
        } else -1

        val terms = ArrayList<Long>(all.size)
        val snapFt = ArrayList<Double>(all.size)
        val onFrag = ArrayList<Int>()

        // ROUTEASSIST-2026-08-25A4: past its cap a pin is NOT ON the
        // network. It still gets a terminal so every index keeps meaning
        // the same thing to the panel, but it is excluded from the tour.
        val tooFar = ArrayList<Int>()
        // ASSESSNEAR-2026-10-28 (Fred 16:19): measure to the TRAIL, not to the nearest junction, and route on the TRAILHEAD's
        // network, not the largest one -- the same two rules the build has used since NEWENGINE-2026-08-26. Was: nearestMainNode
        // (junctions of the largest network only), so a pin ON a long remote road, or on the trailhead's smaller network, was "too far".
        fun nearestSeg(lat: Double, lon: Double, inNet: Set<Long>?): Triple<Int, DoubleArray?, Double> {
            var bd = Double.MAX_VALUE; var bei = -1; var bp: DoubleArray? = null
            for (ei in g.edges.indices) {
                val e = g.edges[ei]
                if (inNet != null && e.u !in inNet && e.v !in inNet) continue
                val pts = e.pts
                for (j in 0 until pts.size - 1) {
                    val pr = projectOnSeg(lat, lon, pts[j], pts[j + 1])
                    if (pr.second < bd) { bd = pr.second; bei = ei; bp = pr.first }
                }
            }
            return Triple(bei, bp, bd)
        }
        val net = HashSet<Long>()
        // ASSESSNEAR2-2026-10-28: the trailhead's network = every network with a trail within 1/2 mile of it -- the build's own start
        // rule (explore: "candidate starts: every trail within startYds"). The ONE nearest trail can be an isolated scrap (Broken Ridge,
        // 10-28: "origin trail #17: 1 of 29 features usable"), and then every pin read as "on a fragment".
        var anchorNet: HashSet<Long>? = null
        val nearAll = HashSet<Long>()          // AIPINNEAR-2026-11-11: every node of every network within 1/2 mile of the trailhead
        val pinNearNet = HashSet<Int>()        // AIPINNEAR-2026-11-11: pins that snapped onto one of those networks
        run {
            val (alat, alon) = all[0]
            val startMi = 0.5
            val comps = ArrayList<HashSet<Long>>()
            for (ei in g.edges.indices) {
                val pts = g.edges[ei].pts
                var bd = Double.MAX_VALUE
                for (j in 0 until pts.size - 1) bd = minOf(bd, projectOnSeg(alat, alon, pts[j], pts[j + 1]).second)
                if (bd > startMi) continue
                val u = g.edges[ei].u
                if (comps.any { u in it }) continue
                val c = HashSet<Long>(); c.add(u)
                val q = ArrayDeque<Long>().apply { add(u) }
                while (q.isNotEmpty()) { val x = q.removeFirst(); for (y in g.lAdj[x] ?: emptyList()) if (c.add(y[0])) q.add(y[0]) }
                comps.add(c)
            }
            for (c in comps) net.addAll(c)
            nearAll.addAll(net)   // AIPINNEAR-2026-11-11
            anchorNet = comps.maxByOrNull { it.size }
            // AIPINNEAR-2026-11-11 (1): start on the nearby network that reaches the MOST pins (tie -> the larger); none -> the largest.
            if (PIN_ANY_NEARBY_NETWORK && all.size > 1 && comps.size > 1) {
                var bestC: HashSet<Long>? = null; var bestN = -1
                for (c in comps) {
                    var hits = 0
                    for (pi in 1 until all.size) {
                        val (pla, plo) = all[pi]
                        val (pei, _, pd) = nearestSeg(pla, plo, c)
                        if (pei >= 0 && pd <= SNAP_POINT_MI) hits++
                    }
                    if (hits > bestN || (hits == bestN && c.size > (bestC?.size ?: -1))) { bestN = hits; bestC = c }
                }
                if (bestN > 0) anchorNet = bestC
                log.i { "assess: AIPINNEAR-2026-11-11 trailhead starts on the nearby network reaching " + bestN + " of " + (all.size - 1) + " pin(s) (size " + (bestC?.size ?: 0) + ")" }
            }
            log.i { "assess: ASSESSNEAR2 trailhead networks within 1/2 mile: " + comps.size + " (sizes " + comps.map { it.size } + ")" }
        }
        for (i in all.indices) {
            val (lat, lon) = all[i]
            val cap = if (i == 0) SNAP_ANCHOR_MI else SNAP_POINT_MI
            // AIPINNEAR-2026-11-11 (1): a pin snaps on the start's network when that network is within its cap (a pin can be near two)
            val (ei, bp, d) = run { val onA = if (PIN_ANY_NEARBY_NETWORK && i > 0 && anchorNet != null) nearestSeg(lat, lon, anchorNet) else null
                if (onA != null && onA.first >= 0 && onA.third <= cap) onA else nearestSeg(lat, lon, if (i == 0) anchorNet else net) }   // ASSESSNEAR2: trailhead on its largest nearby network
            val dAny = if (i == 0) d else nearestSeg(lat, lon, null).third
            if (ei < 0 || bp == null || d > cap) {
                terms.add(Long.MIN_VALUE)          // a placeholder terminal: index i keeps its meaning; never routed (tooFar)
                snapFt.add((if (ei < 0) Double.MAX_VALUE else d) * 5280.0)
                tooFar.add(i)
                // near SOME trail but not one joined to the trailhead: a fragment -- moving the pin will not fix it
                if (i > 0 && dAny <= cap) onFrag.add(i)
                continue
            }
            if (i > 0 && (g.edges[ei].u in nearAll || g.edges[ei].v in nearAll)) pinNearNet.add(i)   // AIPINNEAR-2026-11-11
            val node = splitEdgeAt(g, ei, bp)
            terms.add(node)
            snapFt.add(d * 5280.0)
            if (i == 0 && net.isEmpty()) {   // ASSESSNEAR2: no trail within 1/2 mile -- the network of the nearest trail (within 2 mi)
                val q = ArrayDeque<Long>().apply { add(node) }; net.add(node)
                while (q.isNotEmpty()) { val x = q.removeFirst(); for (y in g.lAdj[x] ?: emptyList()) if (net.add(y[0])) q.add(y[0]) }
            } else net.add(node)
        }

        // ⚠ NOTHING TO ROUTE FROM. A different answer from "your pins cost
        // too much", and the caller must be able to say so.
        if (tooFar.contains(0)) {
            log.w {
                "assess: trailhead is " +
                    GtFmt.f(snapFt[0] / 5280.0, 2) +
                    " mi from the routable network (cap " +
                    GtFmt.f(SNAP_ANCHOR_MI, 1) + " mi)"
            }
            return null
        }

        // One Dijkstra per DISTINCT terminal -- single-source is all-targets, so
        // each run fills a whole matrix row. Two pins snapping to the same node
        // cost one run, not two.
        val dij = HashMap<Long, Dij>()
        for (t in terms.distinct()) if (t != Long.MIN_VALUE) dij[t] = dijkstra(t, g, emptyMap())   // ASSESSNEAR: not the placeholder

        val n = terms.size
        val full = Array(n) { i ->
            DoubleArray(n) { j ->
                if (i == j) 0.0
                else dij[terms[i]]?.dist?.get(terms[j]) ?: Double.MAX_VALUE
            }
        }

        // Drop anything unreachable in EITHER direction, not just from the
        // anchor. Same-component membership makes a one-way failure unlikely,
        // but unlikely is not checked, and an infinite entry reaching heldKarp
        // returns MAX_VALUE for a reason nobody can see.
        val unreachable = ArrayList<Int>()
        val offAnchor = ArrayList<Int>()   // AIPINNEAR-2026-11-11 (2): valid -- on another of the trailhead's nearby networks (its own rides)
        val keep = ArrayList<Int>()
        keep.add(0)
        for (i in 1 until n) {
            // ROUTEASSIST-2026-08-25A4: past its cap it never enters the
            // tour. Checked before the matrix test because a terminal that
            // snapped to the far side of the corridor has a perfectly
            // finite distance -- it is simply the wrong place.
            if (tooFar.contains(i)) {
                if (i == endIdx) {
                    log.w { "assess: the finish point is not on the network" }
                    return null
                }
                unreachable.add(i)
                continue
            }
            // ⚠ THE END POINT IS NOT OPTIONAL. Dropping it as "unreachable"
            // would silently turn a point-to-point ride into a loop and
            // report a feasible mileage for a route that never reaches the
            // destination. It stays in; an unreachable end makes the whole
            // assessment fail, which is the honest answer.
            if (i == endIdx) { keep.add(i); continue }
            if (full[0][i] == Double.MAX_VALUE || full[i][0] == Double.MAX_VALUE) {
                if (PIN_ANY_NEARBY_NETWORK && i in pinNearNet) offAnchor.add(i) else unreachable.add(i)   // AIPINNEAR-2026-11-11 (2)
            } else {
                keep.add(i)
            }
        }

        val sub = Array(keep.size) { a ->
            DoubleArray(keep.size) { b -> full[keep[a]][keep[b]] }
        }
        val (subOrder, miles) = if (endIdx >= 0) {
            heldKarpOpen(sub, keep.indexOf(endIdx))
        } else {
            heldKarp(sub)
        }

        if (subOrder.isEmpty() || miles == Double.MAX_VALUE) {
            log.w { "assess: no complete tour over ${keep.size} terminal(s)" }
            return PinFeasibility(
                emptyList(), 0.0, emptyList(), snapFt, onFrag,
                (1 until n).toList(), List(n) { -1.0 }, 0.0, 0.0
            )
        }

        val order = subOrder.map { keep[it] }
        // A loop wraps back to the anchor; an open path stops at the end
        // point. Wrapping an open path would add a phantom leg home and
        // overstate the ride by the whole return distance.
        val legs = ArrayList<Double>(order.size)
        val hops = if (endIdx >= 0) order.size - 1 else order.size
        for (i in 0 until hops) {
            val a = order[i]
            val b = order[(i + 1) % order.size]
            legs.add(full[a][b])
        }

        // WHAT EACH PIN COST. One Held-Karp per pin over the SAME matrix -- no
        // extra Dijkstras, so this is microseconds even at ten pins. The tour
        // without a pin is never longer than the tour with it, so a negative
        // result would mean a solver bug; it is clamped at 0.0 rather than
        // shown, because a negative marginal on screen is worse than a zero.
        val marginal = DoubleArray(n) { -1.0 }
        marginal[0] = 0.0
        if (keep.size > 2) {
            for (drop in 1 until keep.size) {
                val idx = keep.filterIndexed { i, _ -> i != drop }
                val reduced = Array(idx.size) { a ->
                    DoubleArray(idx.size) { b -> full[idx[a]][idx[b]] }
                }
                val (o2, m2) = heldKarp(reduced)
                marginal[keep[drop]] =
                    if (o2.isEmpty() || m2 == Double.MAX_VALUE) -1.0
                    else (miles - m2).coerceAtLeast(0.0)
            }
        } else if (keep.size == 2) {
            // One pin: it costs the whole tour, because without it there is no
            // ride at all. Not -1 -- this figure is known, and it is the number
            // that tells a rider the REGION is expensive, not the pin.
            marginal[keep[1]] = miles
        }

        val over = (miles - req.milesHigh).coerceAtLeast(0.0)
        val under = (req.milesLow - miles).coerceAtLeast(0.0)

        log.i {
            "assess: ${points.size} point(s), floor=${GtFmt.f(miles, 1)} mi, " +
                "band=${GtFmt.f(req.milesLow, 0)}-${GtFmt.f(req.milesHigh, 0)}, " +
                "over=${GtFmt.f(over, 1)}, under=${GtFmt.f(under, 1)}, " +
                "tooFar=$tooFar, order=$order, " +
                "marginal=${marginal.joinToString(",") { GtFmt.f(it, 1) }}, " +
                "unreachable=$unreachable, onFragment=$onFrag, onOtherNearbyNetwork=$offAnchor"
        }
        return PinFeasibility(
            order, miles, legs, snapFt, onFrag, unreachable,
            marginal.toList(), over, under
        )
    }


    /* NEWENGINE-2026-08-26 -- helpers for the new pipeline. */

    /** Closest point on a segment, and the distance to it in MILES. */
    private fun projectOnSeg(
        plat: Double, plon: Double, a: DoubleArray, b: DoubleArray,
    ): Pair<DoubleArray, Double> {
        val fy = 69.0
        val fx = 69.0 * cos(toRadians(plat))
        val px = plon * fx; val py = plat * fy
        val ax = a[1] * fx; val ay = a[0] * fy
        val bx = b[1] * fx; val by = b[0] * fy
        val vx = bx - ax; val vy = by - ay
        val l2 = vx * vx + vy * vy
        if (l2 <= 0.0) return doubleArrayOf(a[0], a[1]) to
            hypot(px - ax, py - ay)
        var t = ((px - ax) * vx + (py - ay) * vy) / l2
        if (t < 0.0) t = 0.0
        if (t > 1.0) t = 1.0
        val qx = ax + t * vx; val qy = ay + t * vy
        return doubleArrayOf(qy / fy, qx / fx) to hypot(px - qx, py - qy)
    }

    private var splitSeq = 0

    /**
     * Insert a node at [proj] on edge [ei], splitting it in two.
     *
     * ⭐ THIS IS THE ORIGIN FIX. nearestNode() returns the closest EXISTING
     * node and nodes only exist at junctions, so a tap mid-trail was dragged
     * hundreds of feet. Measured 613 ft with ONE spoke; splitting gives 24 ft
     * with two.
     *
     * ⚠ The synthetic key must not collide with a real cellKey. Negative keys
     * cannot be produced by cellKey at any latitude we serve.
     */
    private fun splitEdgeAt(g: Graph, ei: Int, proj: DoubleArray): Long {
        val e = g.edges[ei]
        val pu = g.nodes[e.u] ?: return e.u
        val pv = g.nodes[e.v] ?: return e.u
        val du = hav(proj[0], proj[1], pu[0], pu[1])
        val dv = hav(proj[0], proj[1], pv[0], pv[1])
        val tot = du + dv
        if (tot <= 0.0) return e.u
        val k = -1000000L - (splitSeq++).toLong()
        g.nodes[k] = proj

        /* SPLITGEOM-2026-08-26: CUT THE POLYLINE, do not hand both halves the
         * whole thing.
         *
         * Both halves used to carry e.pts. The miles split correctly so every
         * distance was right, but buildDraft() draws from ed.pts -- so a route
         * crossing a split edge emitted the parent polyline TWICE, the
         * orientation check reversed one copy, and the drawn line ran out and
         * back. That is the straight lines seen near the pins on 08-26.
         *
         * ⭐ Pins and origins are the ONLY places edges split, which is why it
         * showed there and nowhere else.
         *
         * The projected point is inserted as a vertex in BOTH halves so they
         * meet exactly -- and so a pin marker sits ON the drawn line.
         */
        var cut = 0
        var bestD = Double.MAX_VALUE
        for (j in 0 until e.pts.size - 1) {
            val d = hav(proj[0], proj[1], e.pts[j][0], e.pts[j][1]) +
                hav(proj[0], proj[1], e.pts[j + 1][0], e.pts[j + 1][1]) -
                hav(e.pts[j][0], e.pts[j][1], e.pts[j + 1][0], e.pts[j + 1][1])
            if (d < bestD) { bestD = d; cut = j }
        }
        val headPts = ArrayList<DoubleArray>(e.pts.subList(0, cut + 1))
        headPts.add(proj)
        val tailPts = ArrayList<DoubleArray>()
        tailPts.add(proj)
        tailPts.addAll(e.pts.subList(cut + 1, e.pts.size))

        /* ⚠ MILES ARE LEFT ALONE. They come from the true network distance to
         * each end and are already correct. Recomputing them from the cut
         * geometry would give the same number a second source of truth.
         */
        val ia = g.edges.size
        g.edges.add(Edge(e.u, k, e.miles * du / tot, e.name, e.trailId, headPts))
        val ib = g.edges.size
        g.edges.add(Edge(k, e.v, e.miles * dv / tot, e.name, e.trailId, tailPts))
        g.lAdj.getOrPut(e.u) { ArrayList() }.add(longArrayOf(k, ia.toLong()))   // GRAPHADJ-2026-10-28: into THIS graph's adjacency
        g.lAdj.getOrPut(k) { ArrayList() }.add(longArrayOf(e.u, ia.toLong()))
        g.lAdj.getOrPut(k) { ArrayList() }.add(longArrayOf(e.v, ib.toLong()))
        g.lAdj.getOrPut(e.v) { ArrayList() }.add(longArrayOf(k, ib.toLong()))
        if (e.u in g.mainComponent || e.v in g.mainComponent) g.mainComponent.add(k)
        return k
    }

    /**
     * POIs attached via a spatial grid instead of scanning every node.
     *
     * ⭐ Measured 5.8s -> 0.1s. The old scan was 274 POIs x 12,231 nodes.
     * ⚠ 3x3 neighbourhood, not one cell: two points either side of a boundary
     * are inches apart and would never be compared. The answer is IDENTICAL,
     * not approximate -- nothing within POI_BUF_MI can fall outside nine cells.
     */
    private fun loadPoisGrid(
        db: SQLiteConnection, box: DoubleArray, g: Graph, usable: Set<Long>,
    ): HashMap<Long, ArrayList<Poi>> {
        val out = HashMap<Long, ArrayList<Poi>>()
        val cell = POI_BUF_MI / 69.0
        val grid = HashMap<Long, ArrayList<Long>>()
        for (k in usable) {
            val p = g.nodes[k] ?: continue
            val gi = floor(p[0] / cell).toLong()
            val gj = floor(p[1] / cell).toLong()
            grid.getOrPut((gi shl 32) xor (gj and 0xffffffffL)) { ArrayList() }.add(k)
        }
        rawQuery(db,
            "SELECT name,fclass,lat,lon FROM reference_points " +
                "WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            listOf(box[0].toString(), box[1].toString(),
                    box[2].toString(), box[3].toString())
        ) { c ->
            while (c.step()) {
                val nm = str(c, 0) ?: continue
                val fc = str(c, 1) ?: "other"
                if (fc in JUNK) continue
                val la = c.getDouble(2); val lo = c.getDouble(3)
                val gi = floor(la / cell).toLong()
                val gj = floor(lo / cell).toLong()
                var bk = 0L; var bd = Double.MAX_VALUE
                for (di in -1..1) for (dj in -1..1) {
                    val key = ((gi + di) shl 32) xor ((gj + dj) and 0xffffffffL)
                    for (k in grid[key] ?: continue) {
                        val p = g.nodes[k] ?: continue
                        val d = hav(la, lo, p[0], p[1])
                        if (d < bd) { bd = d; bk = k }
                    }
                }
                if (bd <= POI_BUF_MI) {
                    out.getOrPut(bk) { ArrayList() }.add(Poi(nm, fc, la, lo, bd))
                }
            }
        }
        return out
    }

    /** Every combination of [size] from [pool], without materialising them. */
    private inline fun forEachCombo(
        pool: List<Long>, size: Int, body: (List<Long>) -> Unit,
    ) {
        if (size <= 0 || size > pool.size) return
        val idx = IntArray(size) { it }
        while (true) {
            body(idx.map { pool[it] })
            var i = size - 1
            while (i >= 0 && idx[i] == i + pool.size - size) i--
            if (i < 0) return
            idx[i]++
            for (j in i + 1 until size) idx[j] = idx[j - 1] + 1
        }
    }

    /**
     * Shortest closed tour through [combo] from [start].
     *
     * ⚠ Exact permutations to 8 features, nearest-neighbour above. Permuting
     * 9+ is not affordable and the answer only has to be good enough to FILTER
     * on -- the mileage band is what decides, not the last tenth of a mile.
     */
    private fun orderTour(
        combo: List<Long>, start: Long, d: (Long, Long) -> Double?,
    ): Pair<List<Long>, Double>? {
        if (combo.isEmpty()) return null
        if (combo.size <= 8) {
            var best: Pair<List<Long>, Double>? = null
            val arr = combo.toMutableList()
            fun perm(k: Int) {
                if (k == arr.size) {
                    var t = 0.0; var cur = start
                    for (p in arr) { val x = d(cur, p) ?: return; t += x; cur = p }
                    val back = d(cur, start) ?: return
                    t += back
                    if (best == null || t < best!!.second) best = arr.toList() to t
                    return
                }
                for (i in k until arr.size) {
                    val tmp = arr[k]; arr[k] = arr[i]; arr[i] = tmp
                    perm(k + 1)
                    val t2 = arr[k]; arr[k] = arr[i]; arr[i] = t2
                }
            }
            perm(0)
            return best
        }
        var cur = start
        val left = combo.toMutableList()
        val order = ArrayList<Long>()
        var t = 0.0
        while (left.isNotEmpty()) {
            var bn: Long? = null; var bd = Double.MAX_VALUE
            for (p in left) { val x = d(cur, p) ?: continue; if (x < bd) { bd = x; bn = p } }
            val n = bn ?: return null
            t += bd; order.add(n); left.remove(n); cur = n
        }
        val back = d(cur, start) ?: return null
        return order to (t + back)
    }

    /**
     * How many candidates survive the overlap rule.
     *
     * ⚠ Best first — more features, then more miles — so the ride that
     * survives a collision is the better one, never the dominated subset.
     */
    private fun survivorsOf(
        cands: List<Triple<Int, Double, List<Int>>>, maxOverlap: Double,
    ): Int {
        val sorted = cands.sortedWith(
            compareByDescending<Triple<Int, Double, List<Int>>> { it.first }
                .thenByDescending { it.second })
        val kept = ArrayList<Set<Int>>()
        for (c in sorted) {
            val es = c.third.toSet()
            var dup = false
            for (k in kept) {
                val u = (es + k).size
                if (u > 0 && (es intersect k).size.toDouble() / u >= maxOverlap) {
                    dup = true; break
                }
            }
            if (!dup) kept.add(es)
        }
        return kept.size
    }


    /** Edge ids along a node sequence, or null if any leg has no path. */
    private fun pathOf(dij: Map<Long, Dij>, seq: List<Long>): List<Int>? {
        val out = ArrayList<Int>()
        for (i in 0 until seq.size - 1) {
            val d = dij[seq[i]] ?: return null
            val pe = pathEdges(d, seq[i], seq[i + 1]) ?: return null
            out.addAll(pe)
        }
        return out
    }

    fun explore(
        spatialDb: SQLiteConnection,
        req: Request,
        // CODE RULE 1 (STEP13, default kept from 2.7e): RouteModule always passes it (the AI search's progress line); null = run
        //  without one (a test or the certification), which only skips the Progress calls -- the result is the same.
        onProgress: ((Progress) -> Unit)? = null,
    ): List<Suggestion> {
        /* NEWENGINE-2026-08-26 -- enumerate, filter, score.
         *
         * Replaces a 2,500-restart randomised greedy. Measured 67.8s -> 3.8s
         * with identical results. Every constant below was measured, not
         * chosen; the reasoning is in GroupTrack_algorithm_annotated_2026-08-26.
         */
        val startYds = 880.0   // ASSESSNEAR2-2026-10-28 (Fred 16:31): any trail within 1/2 mile of the trailhead (was 600 yds)
        val wantRides = 6
        val minApart = 5.0
        // ⚠ 24 measured: at 14 this ground gave rides of 3 features, at
        // 24 rides of 7. Beyond that, a longer tail and the same rides.
        // ⚠ A GUARD AGAINST PATHOLOGICAL GROUND, not a decision about
        // which features count. Features earn their way into the working
        // array below; on good ground this never binds. Measured: 23
        // rides found at 15 features, 41 never needed.
        val workingMax = 40
        // ⚠ TWENTY, MEASURED: two of the presented six came from ranks
        // 15 and 17 before enrichment. Ten would have lost both.
        val enrichN = 20
        val maxPoi = 24
        // GROUPARRAY-2026-11-30: a candidate group must be RIDE-SIZED. 8 is not a new
        // constant -- it is orderTour's own exact-tour limit, where the 08-26 record
        // says "permutations of 9+ are not affordable and the answer only has to be
        // good enough to FILTER on". Above it the feasibility gate is an estimate and
        // the ceiling it induces explodes the enumeration: measured at Panguitch,
        // groupMax 12 left the enumeration unable to complete, 8 completed at both
        // grounds. Sweep: Beryl 66.480(4) 74.858(5) 74.243(6,7) 79.416(8+);
        // Panguitch 112.367(4) 128.922(5) 119.944(6) 140.023(7) 136.103(8).
        val groupMax = 8
        // 75% sits in a clean measured gap: 80/77/72 above, then 65,
        // then nothing over 44%.
        val maxOverlap = 0.75

        val box = corridorBox(req)
        var trailCount = 0
        rawQuery(spatialDb, "SELECT COUNT(*) FROM trails", emptyList()) {
            if (it.step()) trailCount = int(it, 0)
        }
        val st = SearchStats(); lastStats = st   // AIFAIL-2026-11-03
        st.areaMi = GtFmt.f((box[1] - box[0]) * 69.0, 0) + " x " + GtFmt.f((box[3] - box[2]) * 69.0 * cos(toRadians((box[0] + box[1]) / 2)), 0) + " mi"
        val g = buildGraph(spatialDb, box, trailCount, onProgress)
        val baseEdges = g.edges.size   // AIFAILNOTICE-2026-11-11: the trail sections as read -- splits (starts, pins) are added after these
        st.trails = lastTrailsRead
        st.omitted = omittedByFilter(spatialDb, box)   // AIFAIL-2026-11-03 v3
        if (g.mainComponent.isEmpty()) {
            log.w { "no connected network in corridor" }
            st.stop = "no connected trail network in the search area"   // AIFAIL-2026-11-03
            return emptyList()
        }

        /* ── components ──────────────────────────────────────────────────
         * ⛔ NOT just mainComponent. Measured 08-26: the largest component
         * held ONE of the rider's ten pins while another held SEVEN.
         * "Largest" is not "the one the rider is standing near".
         */
        val compOf = HashMap<Long, Int>()
        run {
            var ci = 0
            for (s in g.lAdj.keys) {
                if (s in compOf) continue
                val q = ArrayDeque<Long>().apply { add(s) }
                compOf[s] = ci
                while (q.isNotEmpty()) {
                    val x = q.removeFirst()
                    for (y in g.lAdj[x] ?: emptyList()) {
                        if (y[0] !in compOf) { compOf[y[0]] = ci; q.add(y[0]) }
                    }
                }
                ci++
            }
        }

        /* ── 2. candidate starts: every trail within startYds ────────────
         * ⭐ THE FIX FOR THE ORIGIN DEFECT. Find the closest point on each
         * nearby trail and SPLIT the edge there, so the ride starts where the
         * rider is rather than at a junction hundreds of feet away.
         * Measured: 613 ft / 1 spoke  ->  24 ft / 2 spokes.
         */
        onProgress?.invoke(Progress("Finding where you can start"))
        val startMi = startYds * 3.0 / 5280.0
        val seenTid = HashSet<String>()
        val originsAll = ArrayList<Triple<Long, Double, String>>()
        run {
            val cands = ArrayList<Triple<Double, Int, DoubleArray>>()
            for (i in g.edges.indices) {
                val e = g.edges[i]
                val pts = e.pts
                if (pts.size < 2) continue
                var bd = Double.MAX_VALUE
                var bp: DoubleArray? = null
                for (j in 0 until pts.size - 1) {
                    val pr = projectOnSeg(req.anchorLat, req.anchorLon, pts[j], pts[j + 1])
                    if (pr.second < bd) { bd = pr.second; bp = pr.first }
                }
                if (bd <= startMi && bp != null) cands.add(Triple(bd, i, bp))
            }
            cands.sortBy { it.first }
            for ((d, ei, proj) in cands) {
                val tid = g.edges[ei].trailId
                if (!seenTid.add(tid)) continue
                val k = splitEdgeAt(g, ei, proj)
                compOf[k] = compOf[g.edges[ei].u] ?: -1
                originsAll.add(Triple(k, d * 5280.0,
                    (g.edges[ei].name ?: "trail") + " #" + (compOf[k] ?: -1)))
            }
        }
        if (originsAll.isEmpty()) {
            log.w { "no trail within $startYds yds of the staging point" }
            return emptyList()
        }

        /* ── 3. one origin per component ─────────────────────────────────
         * ⭐ Thirteen starts at 37.7235,-112.613 were thirteen car parks onto
         * ONE network, all with the same usable POIs. Solving every
         * combination thirteen times cost 15,093 tour solves at one size.
         * ⚠ The alternatives are KEPT -- a rider deciding where to park needs
         * every start a ride can be reached from.
         */
        val altStarts = HashMap<Int, ArrayList<String>>()
        val byComp = HashMap<Int, Triple<Long, Double, String>>()
        for (o in originsAll) {
            val ci = compOf[o.first] ?: -1
            altStarts.getOrPut(ci) { ArrayList() }.add(o.third)
            val cur = byComp[ci]
            if (cur == null || o.second < cur.second) byComp[ci] = o
        }
        val origins = byComp.values.sortedBy { it.second }
        log.i { "origins: ${originsAll.size} trail(s) -> ${origins.size} network(s)" }
        st.networks = origins.size   // AIFAIL-2026-11-03

        /* ── 4/5. POIs, and the rider's pins as high-value POIs ──────────
         * ⭐ ONE MODEL. A pin is a POI with a high value -- no separate path,
         * no membership rule. The enumeration is exhaustive, so a combination
         * containing every pin WILL be generated; the greedy could skip them.
         */
        onProgress?.invoke(Progress("Finding features"))
        val originComps = origins.map { compOf[it.first] ?: -1 }.toHashSet()
        val usable = HashSet<Long>()
        for ((n, ci) in compOf) if (ci in originComps) usable.add(n)
        val poiAt = loadPoisGrid(spatialDb, box, g, usable)

        /* ROUTESTAGE-2026-11-26: DIAGNOSTIC ONLY -- a member list per stage, written beside the
         * AIDUMP so a Droid run and a sim run diff BY NAME, not by count. Nothing here is read
         * back, reordered or branched on; [stage] is append-only and is emitted at the end.
         * [stated] Fred 22:40: "is th[e] original list the same. eliminated how[,] w[as] the list
         * eliminated in the same [p]rocesses[,] and what are those process[es]."
         * The raw list is captured HERE, before the cap at :1993 mutates poiAt in place.
         * ⛔ REMOVE WITH AIDUMP-2026-11-24 BEFORE 2.8b CLOSES. */
        val stage = ArrayList<String>()
        fun stNm(k: Long): String =
            (poiAt[k] ?: emptyList()).minByOrNull { it.name }?.name ?: ("node:" + k)
        stage.add("recipe|lat=" + req.anchorLat + "|lon=" + req.anchorLon +
            "|miles=" + req.milesLow + "-" + req.milesHigh +
            "|mph=" + req.mphLow + "-" + req.mphHigh +
            "|pins=" + req.includePoints.size + "|name=" + req.name)
        stage.add("stage5_raw_count|" + poiAt.size)
        for (sk in poiAt.keys.sorted())
            for (sp in (poiAt[sk] ?: emptyList()).sortedBy { it.name })
                stage.add("stage5_raw|" + sp.name + "|" + sp.fclass +
                    "|lat=" + sp.lat + "|lon=" + sp.lon + "|snap_mi=" + sp.offMi + "|node=" + sk)

        /* MAXPOI-2026-08-26: CAP THE FEATURE COUNT BEFORE ANYTHING EXPENSIVE.
         *
         * ⛔ Measured on device without this: 55 of 81 features usable, and the
         * clique bound then started the descent at TWENTY-TWO. C(55,22) is
         * about 2.9e15 -- the run never finished and had to be killed.
         *
         * ⭐ A ride visits five or six features. The 25th-best feature in a
         * corridor never appears in a six-feature ride that also holds the top
         * five: the enumeration reaches it only at sizes that cannot fit the
         * mileage anyway.
         *
         * ⚠ And more features is NOT more variety. Measured at
         * 37.7235,-112.613: capping at 14 gave rides of 3 features, at 24 the
         * same ground gave rides of 7. Beyond that they are lower-scoring and
         * further out -- a longer tail, the same rides.
         */
        /* GROUPARRAY-2026-11-30: THE ARRAY IS AN OUTPUT OF COMBO ANALYSIS, NOT AN INPUT TO IT.
         *
         * ⛔ WHAT WAS WRONG: the old block ranked each feature ALONE and kept the
         * best 24. A lone feature scores its bare class weight -- 3.0 peak, 2.0
         * spring -- so at Panguitch 63 of 93 features tied at exactly 3.0 for the
         * 23 slots left after the single 5.0. C(63,23) is 9.4e16 arrays that all
         * satisfy "the 24 highest-scoring features" equally well. Kotlin's sort is
         * stable, so over equal keys it passed HashMap iteration order straight
         * through -- unspecified in Kotlin, different between the JVM and
         * Kotlin/Native. MEASURED ON DEVICE: both platforms discovered the
         * IDENTICAL 92 features and kept 24 that shared only TEN. Peak 8530 was
         * the only shared feature that reached a ride on both. A specification
         * gap, not a platform bug.
         *
         * ⭐ ENRICH's own commit message, 2026-08-26, the same day the cap was
         * written: "a 3.0 peak that pairs with nothing is worthless while a 2.0
         * spring in five good sets is essential." A feature earns its slot by
         * appearing in a group that works. That is what this does.
         *
         * ⚠ WHY COORDINATES AND NOT THE GRAPH: any rule that ranks FEATURES by a
         * graph property must build the matrix over every discovered feature
         * before it can choose the 24 -- ~90 dijkstra tables at Panguitch. That is
         * the shape that killed Droid 1 on 11-30 at 02:05, OutOfMemoryError at
         * java.lang.Long.valueOf, against corridorBox's recorded limit of "26
         * fine, 112 fatal". Group scoring ranks on coordinates, so the array is
         * chosen BEFORE a single feature table exists and the budget stays at
         * origins + 24 = 26, exactly as before.
         *
         * ⚠ Straight-line distance is a LOWER bound, so it can only over-admit,
         * never wrongly exclude -- verified at both grounds: zero features the
         * true dijkstra screen reaches were dropped by it. G1 is what removes the
         * unroutable; without it 6 of 24 slots were dead at Panguitch.
         */
        if (poiAt.size > maxPoi) {
            val poiBefore = poiAt.size

            /* G1 -- reachability. ONE dijkstra per origin screens every feature,
             * because the graph is undirected (every feature's out and back agree
             * to sixteen digits). Each result is reduced to one distance and the
             * Dij is DISCARDED -- retaining them is the OOM. */
            val outOf = HashMap<Long, Double>()
            for ((ok, _, _) in origins) {
                val od = dijkstra(ok, g, emptyMap())
                for (pk in poiAt.keys) {
                    val x = od.dist[pk] ?: continue
                    val cur = outOf[pk]
                    if (cur == null || x < cur) outOf[pk] = x
                }
            }
            val reach = poiAt.keys.filter { (outOf[it] ?: Double.MAX_VALUE) * 2.0 <= req.milesHigh }
                .sorted()

            /* G2 -- coordinates only from here. No graph, no dijkstra. */
            fun fLat(x: Long): Double = poiAt[x]?.firstOrNull()?.lat ?: req.anchorLat
            fun fLon(x: Long): Double = poiAt[x]?.firstOrNull()?.lon ?: req.anchorLon
            fun d0(x: Long): Double = hav(req.anchorLat, req.anchorLon, fLat(x), fLon(x))
            fun sld(a: Long, b: Long): Double = hav(fLat(a), fLon(a), fLat(b), fLon(b))
            /* nearest-neighbour closed tour. It is a FEASIBILITY BOUND, not a
             * ranking, so exact permutations buy nothing here. */
            fun slTour(cc: List<Long>): Double {
                if (cc.isEmpty()) return 0.0
                val left = ArrayList(cc)
                var cur = left.minWith(compareBy<Long>({ d0(it) }, { it }))!!
                left.remove(cur)
                var t = d0(cur)
                while (left.isNotEmpty()) {
                    val c0 = cur
                    val nx = left.minWith(compareBy<Long>({ sld(c0, it) }, { it }))!!
                    t += sld(cur, nx); left.remove(nx); cur = nx
                }
                return t + d0(cur)
            }

            /* G3 -- ride-sized groups, seeded furthest-from-trailhead first (the
             * furthest point is what uses the budget). Mileage is a GATE: in range
             * the prefix is recorded, out of range the branch stops. Never a sort
             * key -- 08-26, "DISTANCE IS A FILTER, NEVER A SORT KEY during the
             * search". */
            val groups = HashMap<List<Long>, Double>()
            for (seed in reach.sortedWith(compareByDescending<Long> { d0(it) }.thenBy { it })) {
                val grp = arrayListOf(seed)
                if (slTour(grp) <= req.milesHigh) groups[grp.sorted()] = scoreSet(grp, poiAt)
                while (grp.size < groupMax) {
                    val rest = reach.filter { it !in grp }
                    if (rest.isEmpty()) break
                    val near = rest.sortedWith(
                        compareBy<Long>({ n -> grp.minOf { q -> sld(n, q) } }, { it })).take(3)
                    var adv: Long? = null
                    for (n in near) {
                        val trial = grp + n
                        if (slTour(trial) > req.milesHigh) continue
                        groups[trial.sorted()] = scoreSet(trial, poiAt)
                        if (adv == null) adv = n
                    }
                    val pick = adv ?: break
                    grp.add(pick)
                }
            }

            /* G4 -- rank by POINTS. Group points discriminate where solo points
             * cannot: measured at Beryl, solo score has TWO distinct values over 42
             * features while group score has 45 over 204 groups, and the fill read
             * six groups with none of them tied. The id tie-break only makes the
             * order TOTAL; it is never reached on measured ground. */
            val ranked = groups.entries.sortedWith(
                compareByDescending<Map.Entry<List<Long>, Double>> { it.value }
                    .thenBy { e -> e.key.joinToString(",") })

            /* G5 -- fill. A ride-sized group contributes at most groupMax features
             * to maxPoi slots, so the array is necessarily assembled from several
             * validated groups ([stated] Fred 09:35). */
            val arr = ArrayList<Long>()
            var groupsRead = 0
            for (e in ranked) {
                groupsRead++
                for (pk in e.key.sortedWith(
                    compareByDescending<Long> { scoreSet(listOf(it), poiAt) }.thenBy { it })) {
                    if (pk !in arr && arr.size < maxPoi) arr.add(pk)
                }
                if (arr.size >= maxPoi) break
            }
            /* nothing reachable is lost if the groups did not fill it */
            if (arr.size < maxPoi) for (pk in reach) if (pk !in arr && arr.size < maxPoi) arr.add(pk)
            if (arr.isNotEmpty()) poiAt.keys.retainAll(arr.toHashSet())
            val droppedN = poiBefore - poiAt.size
            log.i { "GROUPARRAY-2026-11-30: $poiBefore features -> ${reach.size} reachable -> " +
                "${groups.size} candidate groups -> array ${poiAt.size} from $groupsRead group(s)" }
            log.i { "capped to the $maxPoi highest-scoring features ($droppedN dropped)" }
        }

        if (req.includePoints.isNotEmpty()) {
            req.includePoints.forEachIndexed { i, (plat, plon) ->
                /* ⚠ SPLIT, NOT nearestNode. Yesterday's E patch used
                 * nearestNode and moved pins up to 6,001 ft, collapsing ten
                 * pins onto four nodes. Same operation as the origins above.
                 */
                var bd = Double.MAX_VALUE; var bei = -1; var bp: DoubleArray? = null
                for (ei in g.edges.indices) {
                    val pts = g.edges[ei].pts
                    for (j in 0 until pts.size - 1) {
                        val pr = projectOnSeg(plat, plon, pts[j], pts[j + 1])
                        if (pr.second < bd) { bd = pr.second; bei = ei; bp = pr.first }
                    }
                }
                if (bei >= 0 && bp != null) {
                    val node = splitEdgeAt(g, bei, bp)
                    compOf[node] = compOf[g.edges[bei].u] ?: -1
                    poiAt.getOrPut(node) { ArrayList() }
                        .add(Poi("Your place ${i + 1}", USERPIN, plat, plon, 0.0))
                    log.i { "PIN[${i + 1}] moved ${GtFmt.f(bd * 5280.0, 0)} ft " +
                        "to ${g.edges[bei].name ?: "the nearest trail"}" }
                }
            }
        }
        /* ROUTEPAR-2026-11-30: DETERMINISTIC POOL ORDER -- THE PARITY CURE.
         *
         * keys.toList() is HASH order, and it is the single source of the
         * Droid/iPad divergence. It feeds poiNodes, and therefore perOrigin,
         * the clique seeds, [grp] and [ranked]. HashMap iteration order is
         * unspecified in Kotlin and differs between the JVM and Kotlin/Native.
         *
         * Node ids are identical across platforms -- measured 11-26, 29
         * features, 0 field mismatches including the graph node id -- so
         * (score DESC, node id ASC) is a TOTAL order that both platforms
         * agree on, which hash order never was. sortedWith is stable, so a
         * deterministic poiNodes also makes [ranked] deterministic: this one
         * line pins links 3, 4 and 5 of the 11-26 blueprint chain.
         *
         * This changes Android's output, and that is unavoidable -- two
         * platforms cannot be made to agree on an order while one of them
         * uses an order that is not reproducible. DROID 2 GATES THIS.
         */
        var poiNodes = poiAt.keys.sortedWith(
            compareByDescending<Long> { scoreSet(listOf(it), poiAt) }.thenBy { it })
        log.i { "poiNodes=${poiNodes.size} usableNodes=${usable.size}" }
        st.junctions = usable.size; st.features = poiNodes.size   // AIFAIL-2026-11-03
        run {   // AIFAILNOTICE-2026-11-11: connected trail miles, from the network already built (no extra build; each section once)
            var mi = 0.0
            for (ei in 0 until baseEdges) { val e = g.edges[ei]; if (e.u in usable) mi += e.miles }
            st.trailMiles = mi
        }

        /* ── 6. distance matrix ──────────────────────────────────────────*/
        onProgress?.invoke(Progress("Measuring distances"))
        val terms = (origins.map { it.first } + poiNodes).distinct()
        val pen = HashMap<Int, Double>()
        val dij = HashMap<Long, Dij>()
        for (t in terms) dij[t] = dijkstra(t, g, pen)
        fun dist(a: Long, b: Long): Double? = dij[a]?.dist?.get(b)

        /* ── 7. out-and-back filter ──────────────────────────────────────
         * ⭐ THE CHEAPEST FILTER THERE IS. Removing ONE feature removes every
         * combination containing it -- dropping 4 of 14 leaves 1,024 instead
         * of 16,384, and none are ever generated.
         */
        val perOrigin = HashMap<Long, List<Long>>()
        for ((ok, _, onm) in origins) {
            val keep = poiNodes.filter { p ->
                val a = dist(ok, p); val b = dist(p, ok)
                a != null && b != null && a + b <= req.milesHigh
            }
            perOrigin[ok] = keep
            stage.add("stage9_usable_count|" + onm + "|" + keep.size + " of " + poiNodes.size)
            for (sp in keep.sortedBy { stNm(it) })
                stage.add("stage9_usable|" + onm + "|" + stNm(sp) +
                    "|out=" + dist(ok, sp) + "|back=" + dist(sp, ok))
            for (sp in poiNodes.filter { it !in keep }.sortedBy { stNm(it) })
                stage.add("stage9_dropped|" + onm + "|" + stNm(sp) +
                    "|out=" + dist(ok, sp) + "|back=" + dist(sp, ok) +
                    "|ceiling=" + req.milesHigh)
            log.i { "origin $onm: ${keep.size} of ${poiNodes.size} features usable" }
        }
        val liveOrigins = origins.filter { (perOrigin[it.first] ?: emptyList()).isNotEmpty() }
        if (liveOrigins.isEmpty()) {
            st.stop = "no features within ${req.milesHigh.toInt()} miles of the start and back"   // AIFAIL-2026-11-03
            onProgress?.invoke(Progress("No rides found",
                "Nothing within ${req.milesHigh.toInt()} miles of here and back."))
            return emptyList()
        }

        /* ── 8. pairwise table + clique bound ────────────────────────────
         * ⭐⭐ THE BIG WIN. The minimum ride holding both A and B is
         * origin->A + A->B + B->origin. If that busts the ceiling the pair can
         * never share a ride, so every combination holding both is dead AT
         * EVERY SIZE and is never generated.
         * ⛔ Without it, sizes 13 down to 6 generated and rejected 3,302
         * combinations for ZERO results -- most of the old 67.8s.
         */
        val badPair = HashMap<Long, HashSet<Long>>()
        var ceilingSize = 0
        for ((ok, _, _) in liveOrigins) {
            val pois = perOrigin[ok] ?: emptyList()
            val bad = HashSet<Long>()
            for (i in pois.indices) for (j in i + 1 until pois.size) {
                val a = pois[i]; val b = pois[j]
                val d1 = dist(ok, a); val d2 = dist(a, b); val d3 = dist(b, ok)
                if (d1 == null || d2 == null || d3 == null || d1 + d2 + d3 > req.milesHigh) {
                    bad.add(a xor b)
                    stage.add("stage10_bad_pair|" + stNm(a) + " + " + stNm(b) +
                        "|o_a=" + d1 + "|a_b=" + d2 + "|b_o=" + d3 + "|ceiling=" + req.milesHigh)
                }
            }
            badPair[ok] = bad
            // greedy clique: the largest set with no impossible pair
            var best = 0
            for (seed in pois) {
                val grp = ArrayList<Long>(); grp.add(seed)
                for (p in pois) {
                    if (p == seed) continue
                    if (grp.all { (p xor it) !in bad }) grp.add(p)
                }
                if (grp.size > best) best = grp.size
            }
            if (best > ceilingSize) ceilingSize = best
        }
        log.i { "descent starts at $ceilingSize features (of ${poiNodes.size})" }

        /* ── 9. enumerate descending, longest first, stop at six ─────────
         * ⭐ Descend from the clique bound. Within a size, the longest ride
         * first -- a rider who asked for up to milesHigh wants the fullest.
         * ⚠ Six DISTINCT rides, counted on the feature set.
         */
        onProgress?.invoke(Progress("Building rides"))
        data class Cand(val score: Double, val miles: Double, val combo: List<Long>,
                        val origin: String, val eids: List<Int>)

        /* ── 2b. TEST THE CEILING, DO NOT TRUST IT ───────────────────────
         * ⛔ The clique is the largest set with no impossible PAIR -- pairwise
         * compatibility does not mean they all fit TOGETHER. Measured on
         * device: 55 features gave a clique of 22 and C(55,22) never finished.
         * ⭐ Solve it; if it busts, drop the weakest and solve again.
         * Measured: clique 25 -> tested ceiling 9 in 17 solves.
         */
        val testedCeil = HashMap<Long, Int>()   // AIFEATFLOOR-2026-11-10: each start's OWN tested ceiling (was one number: the smallest)
        run {
            var tested = 0
            for ((ok, _, onm) in liveOrigins) {
                val pool = perOrigin[ok] ?: continue
                val bad = badPair[ok] ?: HashSet()
                var grp = ArrayList<Long>()
                for (seed in pool) {
                    val g2 = ArrayList<Long>(); g2.add(seed)
                    for (p in pool) {
                        if (p == seed) continue
                        if (g2.all { (p xor it) !in bad }) g2.add(p)
                    }
                    if (g2.size > grp.size) grp = g2
                }
                val cliqueWas = grp.size
                stage.add("stage11_clique_built|" + onm + "|size=" + grp.size + "|" +
                    grp.map { stNm(it) }.joinToString(", "))
                while (grp.isNotEmpty()) {
                    tested++
                    val t = orderTour(grp, ok) { a, b -> dist(a, b) }
                    if (t != null && t.second <= req.milesHigh) break
                    /* ROUTEPAR-2026-11-30: TEST EVERY REMOVAL, KEEP THE BEST ONE.
                     *
                     * The sort this replaces was a NO-OP: every member of this
                     * clique scores 3.0, and the capture proves it, with
                     * order_after_sort identical to the order before it on
                     * every removal line. The ceiling was therefore decided by
                     * whichever member happened to be first in a list that
                     * inherited HashMap iteration order -- which is also how
                     * the Droid and the iPad came to disagree, 2 versus 4,
                     * from the same database.
                     *
                     * Measured at Broken Ridge: the clique of 7 busts at 85.27
                     * mi, and of its seven single removals TWO fit -- drop
                     * Blawn (79.57) or drop Iron Mountain (78.51). The engine
                     * dropped Pink Knolls (81.83), then Mountain Spring Peak,
                     * then Broze Knoll: three wrong removals, ceiling 4, when
                     * 6 was one removal away. Across 500 random orders the old
                     * shrink gave {2:19, 3:71, 4:124, 5:156, 6:130} -- correct
                     * 26% of the time. Repaired: {6:500}.
                     *
                     * Ceiling 4 yields ZERO candidates scoring >= 10.945;
                     * ceiling 6 yields FOURTEEN, including both six-feature
                     * rides at 12.37389, found by ENUMERATION rather than
                     * reached by greedy enrichment growth. That is where the
                     * repeatability comes from.
                     *
                     * The guard is repaired, not removed: the 08-26 note
                     * records 55 features giving a clique of 22 where
                     * C(55,22) never finished.
                     *
                     * COST: grp.size solves per step instead of 1. Measured
                     * 4 -> 8 at a clique of 7. orderTour is EXACT (full
                     * permutations) below 9 members and heuristic above, so
                     * TIME THIS at the AI juges anchor, where the clique is 27
                     * and busts at 214.68 mi. Do not carry the +750 ms
                     * Broken Ridge estimate there.
                     */
                    var bestDrop = -1
                    var bestTour = Double.MAX_VALUE
                    for (i in grp.indices) {
                        val sub = ArrayList(grp); sub.removeAt(i)
                        if (sub.isEmpty()) continue
                        tested++
                        val tt = orderTour(sub, ok) { a, b -> dist(a, b) } ?: continue
                        if (tt.second < bestTour) { bestTour = tt.second; bestDrop = i }
                    }
                    if (bestDrop < 0) bestDrop = 0   // size 1, or no sub-tour solvable
                    stage.add("stage12_ceil_remove|" + onm + "|drop=" + stNm(grp[bestDrop]) +
                        "|solo=" + scoreSet(listOf(grp[bestDrop]), poiAt) +
                        "|size_before=" + grp.size +
                        "|best_tour_after=" + bestTour +
                        "|removals_tested=" + grp.size +
                        "|ceiling=" + req.milesHigh)
                    grp.removeAt(bestDrop)
                }
                if (grp.size < ceilingSize) ceilingSize = grp.size
                testedCeil[ok] = grp.size   // AIFEATFLOOR-2026-11-10
                log.i { "$onm: clique $cliqueWas -> tested ceiling ${grp.size}" }
            }
            log.i { "ceiling tested in $tested solve(s) -> $ceilingSize" }
        }

        /* ── 3. WORKING ARRAY: FEATURES EARN THEIR WAY IN ────────────────
         * ⛔ Fred, 08-26: "i am still confused why you think eliminating 40
         * features without knowing what they are is a better solution than
         * knowing which features remain." He was right -- the pre-cap dropped
         * features BY SCORE before anything about them was measured.
         * ⭐ Measured: 23 rides found at 15 features, 41 never needed.
         */
        val ranked = poiNodes.sortedByDescending { scoreSet(listOf(it), poiAt) }
        stage.add("stage13_ranked|" + ranked.size + "|" +
            ranked.map { stNm(it) + "(" + scoreSet(listOf(it), poiAt) + ")" }.joinToString(", "))
        val working = ArrayList<Long>()
        val found = ArrayList<Cand>()
        var gen = 0L
        var killed = 0L
        var solved = 0L
        var wouldStop = false   // ROUTEPAR-2026-11-30
        for (feat in ranked) {
            if (working.size >= workingMax) {
                stage.add("stage13_stop|workingMax|admitted=" + working.size +
                    "|limit=" + workingMax + "|not_evaluated=" + (ranked.size - working.size)); break
            }
            /* ROUTEPAR-2026-11-30: THE ADMISSION BREAK IS NOW LOG-ONLY.
             *
             * It asked "do the candidates so far already hold enrichN distinct
             * rides?" and concluded the SEARCH was finished. Three things were
             * wrong with that:
             *   - it counted RAW pre-enrichment candidates. The 20 it stopped
             *     on became 6 distinct rides after enrichment and 5 after the
             *     dedupe -- four times fewer than the number it trusted.
             *   - quantity is not coverage. Measured: admission stopped at 8
             *     of 16 features, and ALL TEN rides the Droid produced that
             *     the iPad did not required one of features 9-16 (The Tetons,
             *     Burns Knoll, Blue Knoll, Upper Point, Bumblebee).
             *   - enrichN is the enrichment BATCH SIZE. Nothing about "20
             *     candidates to enrich" implies "20 candidates is enough
             *     searching". One constant was wired into two unrelated
             *     decisions -- the OVERLAP3/ENRICH join of 08-26.
             * It fired EARLIER the better the pool got: the Droid admitted 16
             * on hash ordering, the iPad only 8 once the pool was ordered
             * well, because a better order accumulates candidates faster. A
             * constant calibrated against a weak search misfires when the
             * search improves.
             *
             * workingMax (40, Fred 11-27 07:58) remains the real stop. The
             * line below records where the old break WOULD have fired, so the
             * counterfactual stays measurable.
             */
            if (!wouldStop && survivorsOf(found.map { Triple(it.combo.size, it.miles, it.eids) },
                    maxOverlap) >= enrichN) {
                wouldStop = true
                stage.add("stage13_would_have_stopped|admitted=" + working.size +
                    "|limit=" + enrichN + "|found=" + found.size +
                    "|not_evaluated=" + (ranked.size - working.size) +
                    "|next_would_have_been=" + stNm(feat))
                /* ADMITBREAK-2026-11-30: AND ACTUALLY STOP.
                 * ROUTEPAR made this log-only so every reachable feature would be
                 * evaluated, which was affordable while the pair table killed 98% of
                 * combinations. GROUPARRAY's array leaves ~47 impossible pairs of 276,
                 * so ~83% now survive to the tour test and `found` -- whose every Cand
                 * carries its full eids set, 836 to 1,171 edges per ride -- grows into
                 * hundreds of MB. Measured on Droid 1 at 10:24, 10:39 and 10:48: a
                 * 122 MB failed allocation, then unbroken blocking-GC waits.
                 * ⚠ The counterfactual line above is kept, so the stage dump still
                 *   records where this fired and which feature was next.
                 * ⚠ This gives up the complete evaluated universe (11-24): admission
                 *   still stops on candidates FOUND, never on features CONSIDERED.
                 *   R9 -- solve in points order, stop at six, reading the ranked groups
                 *   GROUPARRAY already builds -- is what retires this.
                 */
                break
            }
            working.add(feat)
            stage.add("stage13_admit|" + working.size + "|" + stNm(feat) +
                "|solo=" + scoreSet(listOf(feat), poiAt))
            if (working.isEmpty()) continue   // AIFEATFLOOR-2026-11-10: one feature is enough for a ride (was: 2)
            for ((ok, _, onm) in liveOrigins) {
                val pool = working.filter { it in (perOrigin[ok] ?: emptyList()) }
                if (pool.isEmpty()) continue   // AIFEATFLOOR-2026-11-10
                val bad = badPair[ok] ?: HashSet()
                var size = minOf(pool.size, testedCeil[ok] ?: ceilingSize)   // AIFEATFLOOR-2026-11-10: this start's own ceiling
                while (size >= 1) {   // AIFEATFLOOR-2026-11-10: down to ONE feature (start -> feature -> start)
                    forEachCombo(pool, size) { combo ->
                        gen++
                        var bad2 = false
                        outer@ for (i in combo.indices)
                            for (j in i + 1 until combo.size)
                                if ((combo[i] xor combo[j]) in bad) { bad2 = true; break@outer }
                        if (bad2) { killed++ } else {
                            solved++
                            val ord = orderTour(combo, ok) { a, b -> dist(a, b) }
                            if (ord != null && ord.second <= req.milesHigh && ord.second > st.longestMiles) {   // AIFAILLONGEST-2026-11-11
                                st.longestMiles = ord.second; st.longestFeatures = combo.size
                            }
                            // AIBANDAFTERFILL-2026-11-11: with the fill on, an under-floor tour is kept -- the floor is applied AFTER the ride is finished
                            if (ord != null && (ord.second >= req.milesLow || RETURN_AND_FILL) &&
                                ord.second <= req.milesHigh) {
                                val eids = pathOf(dij, listOf(ok) + ord.first + listOf(ok))
                                if (eids != null && found.none { it.combo.toSet() == combo.toSet() }) {
                                    found.add(Cand(scoreSet(combo, poiAt), ord.second,
                                        combo, onm, eids))
                                }
                            }
                        }
                    }
                    size--
                }
            }
        }
        log.i { "working array ${working.size} feature(s) of ${ranked.size}; " +
            "$gen combos, $killed killed by the pair table, $solved solved" }
        // ROUTESTAGE2-2026-11-26: the PRE-FILL candidate sets, by name. Diagnostic only.
        stage.add("stage13_found_count|" + found.size)
        for ((sfi, sfc) in found.withIndex())
            stage.add("stage13_found|" + sfi + "|" + sfc.combo.size + "f|score=" + sfc.score +
                "|mi=" + sfc.miles + "|legs=" + sfc.eids.size + "|origin=" + sfc.origin +
                "|" + sfc.combo.map { stNm(it) }.sorted().joinToString(", "))

        if (found.isEmpty()) {
            st.stop = "${poiNodes.size} features here, but no ride of ${req.milesLow.toInt()}-${req.milesHigh.toInt()} miles fits them"   // AIFAIL-2026-11-03
            onProgress?.invoke(Progress("No rides found",
                "There are ${poiNodes.size} features here but none fit that distance. " +
                    "Try a wider range."))
            return emptyList()
        }

        /* ── 4. ENRICHMENT ───────────────────────────────────────────────
         * ⭐ Fred, 08-26: "easier to process and modify six than process
         * 36,000 for no reason." RIDES x FEATURES, not combinations.
         * ⭐ Measured: 36 features added, best ride 6 -> 8, every ride between
         * 74.6 and the 80-mile ceiling.
         * ⚠ TWENTY, not ten: two of the presented six came from ranks 15 and
         * 17. Enrichment rewards headroom, so short rides overtake long ones.
         */
        onProgress?.invoke(Progress("Adding what fits"))
        /* ROUTEPAR-2026-11-30: DEDUPE BEFORE THE TOP enrichN ARE SELECTED.
         *
         * [stated] Fred 11-27 07:32: "the dedupe has to be processed befor et
         * tope 20 anre selcted".
         *
         * Measured: the 20 rows this loop used to take held only SIX distinct
         * feature sets, with mileage identical to six decimals inside each
         * group -- 6 copies at 79.574882, 6 at 78.514506, 3 at 79.791159, 2 at
         * 78.667311, 2 at 77.767363, 1 at 78.267053. PASS 3 then killed 13 of
         * 20 at max_overlap EXACTLY 1.000 -- carbon copies, not diverse rides
         * -- and five rides survived where six were asked for. The fill is
         * 1,860 ms of a 2,740 ms run and roughly 70% of it ran on work already
         * done. Taking enrichN DISTINCT sets instead of enrichN rows is what
         * puts a sixth ride back on the screen.
         *
         * THE COMPARATOR STAYS combo.size THEN miles. The design note at PASS
         * 3 below states the rule outright -- "Better is unambiguous: more
         * features, then more miles" -- and sorting by [score] instead floats
         * a bare one-feature pin ride (USERPIN_BASE 60.0, against a maximum
         * six-peak ride of 12.374) above every full ride. If pin ordering is
         * ever wanted it is count first, score as the tie-break, miles last.
         *
         * enrichScanMax bounds the scan, not the result: it caps how far down
         * [pre] we look for enrichN distinct sets. If stage14_scan_bound ever
         * appears, [pre] is far more duplicated than measured and that is the
         * thing to investigate, not the bound to raise.
         */
        val pre = found.sortedWith(compareByDescending<Cand> { it.combo.size }
            .thenByDescending { it.miles })
        val enriched = ArrayList<Cand>()
        var added = 0
        var screened = 0L
        var tried = 0L
        val seenCombo = HashSet<Set<Long>>()
        var dupSkipped = 0
        var scanned = 0
        val enrichScanMax = 400
        for (c in pre) {
            if (seenCombo.size >= enrichN) break
            scanned++
            if (scanned > enrichScanMax) {
                stage.add("stage14_scan_bound|scanned=" + scanned +
                    "|distinct=" + seenCombo.size + "|dup_skipped=" + dupSkipped)
                break
            }
            if (!seenCombo.add(c.combo.toSet())) {
                dupSkipped++
                stage.add("stage14_dup_skipped|" + c.combo.size + "f|mi=" + c.miles)
                continue
            }
            var combo = ArrayList(c.combo)
            var miles = c.miles
            var eids = c.eids
            var origin = c.origin
            val ok = liveOrigins.firstOrNull { it.third == origin }?.first
            if (ok != null) {
                var improving = true
                while (improving && combo.size < 8) {
                    improving = false
                    val headroom = req.milesHigh - miles
                    /* ⭐ THE DETOUR SCREEN, and it is EXACT here. Adding a
                     * feature means leaving the route and coming back, so it
                     * costs at least twice the distance from the ROUTE to it.
                     * ⚠ The POC could only measure from feature nodes, because
                     * Python kept terminal-to-terminal distances only -- and it
                     * under-enriched as a result. Dij holds distances to EVERY
                     * node, so this measures from the real path.
                     */
                    val onRoute = HashSet<Long>()
                    for (ei in eids) { onRoute.add(g.edges[ei].u); onRoute.add(g.edges[ei].v) }
                    var best: Triple<Double, Long, Pair<List<Long>, Double>>? = null
                    for (p in poiNodes) {
                        if (p in combo) continue
                        if (p !in (perOrigin[ok] ?: emptyList())) continue
                        val bad = badPair[ok] ?: HashSet()
                        if (combo.any { (p xor it) in bad }) continue
                        val dp = dij[p]?.dist
                        var near = Double.MAX_VALUE
                        if (dp != null) for (n in onRoute) {
                            val d = dp[n] ?: continue
                            if (d < near) near = d
                        }
                        if (near * 2.0 > headroom) { screened++; continue }
                        tried++
                        val trial = ArrayList(combo); trial.add(p)
                        val ord = orderTour(trial, ok) { a, b -> dist(a, b) } ?: continue
                        if (ord.second > req.milesHigh) continue
                        val gain = scoreSet(trial, poiAt) - scoreSet(combo, poiAt)
                        if (gain <= 0.0) continue
                        if (best == null || gain > best!!.first) best = Triple(gain, p, ord)
                    }
                    val b = best
                    if (b != null) {
                        combo.add(b.second)
                        val seq = listOf(ok) + b.third.first + listOf(ok)
                        val pe = pathOf(dij, seq)
                        if (pe != null) {
                            eids = pe; miles = b.third.second; added++; improving = true
                        }
                    }
                }
            }
            enriched.add(Cand(scoreSet(combo, poiAt), miles, combo, origin, eids))
        }
        log.i { "enriched ${enriched.size} ride(s), $added feature(s) added; " +
            "$screened screened by detour, $tried solved" }
        found.clear(); found.addAll(enriched)

        /* ── AIRETURNFILL-2026-11-11: FINISH EACH RIDE -- come back by another trail, fill toward the ceiling ───────────────
         * ⭐ The 08-24 design: "ceiling - tour is the surplus, and the existing engine spends it backfilling features and
         * avoiding retrace." The 08-26 engine kept the SHORTEST tour per combination as the ride (it was meant as the filter:
         * "the answer only has to be good enough to FILTER on"), so a far pin came back as a straight line in and out and a
         * sparse network never reached the floor. Fred 11-11: "the scenic route not the fastest". Scores are untouched.
         */
        if (RETURN_AND_FILL) {
            onProgress?.invoke(Progress("Filling the distance"))
            fun routeLegs(st: List<Long>, base: Map<Int, Double>): List<Int>? {   // AIVARIATIONS-2026-11-11: base = earlier variations' trails
                val pen = HashMap<Int, Double>(base); val out = ArrayList<Int>()
                for (i in 0 until st.size - 1) {
                    val d = dijkstra(st[i], g, pen)
                    val pe = pathEdges(d, st[i], st[i + 1]) ?: return null
                    out.addAll(pe); for (e in pe) pen[e] = PENALTY
                }
                return out
            }
            fun milesOf(e: List<Int>): Double { var m = 0.0; for (x in e) m += g.edges[x].miles; return m }
            fun retraceOf(e: List<Int>): Double {
                val seenE = HashSet<Int>(); var rep = 0.0; var tot = 0.0
                for (x in e) { val m = g.edges[x].miles; tot += m; if (!seenE.add(x)) rep += m }
                return if (tot > 0.0) 100.0 * rep / tot else 0.0
            }
            val finished = ArrayList<Cand>()
            var filledN = 0
            var varN = 0   // AIVARIATIONS-2026-11-11
            for (c in found) {
                val ok = liveOrigins.firstOrNull { it.third == c.origin }?.first
                val ord = if (ok == null) null else orderTour(c.combo, ok) { a, b -> dist(a, b) }
                if (ok == null || ord == null) { finished.add(c); continue }
                val stops = ArrayList<Long>(); stops.add(ok); stops.addAll(ord.first); stops.add(ok)
                val dFrom = HashMap<Long, Map<Long, Double>>()
                for (s in stops) dij[s]?.let { dFrom[s] = it.dist }
                val comp = dij[ok]?.dist?.keys ?: emptySet<Long>()
                val junc = comp.filter { (g.lAdj[it]?.size ?: 0) != 2 }.sorted()
                val vias = if (junc.size <= FILL_VIAS) junc else { val step = junc.size / FILL_VIAS; junc.filterIndexed { i, _ -> i % step == 0 }.take(FILL_VIAS) }
                // AIVARIATIONS-2026-11-11: one ride, finished (return by another trail + fill toward the ceiling), with [base] trails penalised too
                fun finishRide(base: Map<Int, Double>): List<Int>? {
                    val pe0 = routeLegs(stops, base) ?: return null
                    if (milesOf(pe0) > req.milesHigh) return null
                    var curE: List<Int> = pe0
                    var curM = milesOf(curE)
                    var cur: List<Long> = stops
                    val triedV = HashSet<Long>()
                    var steps = 0
                    while (steps < FILL_STEPS) {
                        steps++
                        var pickAdd = 0.0; var pickI = -1; var pickV = 0L
                        for (v in vias) {
                            if (v in triedV || v in cur) continue
                            for (i in 0 until cur.size - 1) {
                                val a = cur[i]; val b = cur[i + 1]
                                val da = dFrom[a]?.get(v) ?: continue
                                val db = dFrom[b]?.get(v) ?: continue
                                val dab = dFrom[a]?.get(b) ?: continue
                                val add = da + db - dab
                                if (add < 1.0 || curM + add > req.milesHigh) continue
                                if (add > pickAdd) { pickAdd = add; pickI = i; pickV = v }
                            }
                        }
                        if (pickI < 0) break
                        triedV.add(pickV)
                        val trial = ArrayList(cur); trial.add(pickI + 1, pickV)
                        val te = routeLegs(trial, base) ?: continue
                        val tm = milesOf(te)
                        if (tm > req.milesHigh || retraceOf(te) > MAX_RETRACE_PCT) continue
                        if (!dFrom.containsKey(pickV)) dFrom[pickV] = dijkstra(pickV, g, emptyMap()).dist
                        cur = trial; curE = te; curM = tm
                    }
                    return curE
                }
                val first = finishRide(emptyMap()) ?: c.eids
                val fm = milesOf(first)
                if (fm > c.miles + 0.05) filledN++
                finished.add(Cand(c.score, fm, c.combo, c.origin, first))
                if (first !== c.eids) {
                    val used = HashMap<Int, Double>(); for (e in first) used[e] = PENALTY
                    for (vi in 1..VARIATIONS) {
                        val ve = finishRide(used) ?: break
                        finished.add(Cand(c.score, milesOf(ve), c.combo, c.origin, ve)); varN++
                        for (e in ve) used[e] = PENALTY
                    }
                }
            }
            // AIBANDAFTERFILL-2026-11-11: the floor, on the FINISHED rides
            val belowFloor = finished.count { it.miles < req.milesLow }
            found.clear(); found.addAll(finished.filter { it.miles >= req.milesLow })
            if (belowFloor > 0) log.i { "AIBANDAFTERFILL-2026-11-11: " + belowFloor + " finished ride(s) still under " + req.milesLow.toInt() + " mi -- dropped" }
            log.i { "AIRETURNFILL-2026-11-11: finished " + finished.size + " ride(s), " + filledN + " lengthened, " + varN + " variation(s) (return by another trail, fill toward " + req.milesHigh.toInt() + " mi)" }
        }

        val p1 = HashMap<String, ArrayList<Cand>>()
        for (c in found) p1.getOrPut(c.origin + "|" + c.combo.sorted().joinToString(",")) {
            ArrayList() }.add(c)
        val afterP1 = ArrayList<Cand>()
        for ((_, lst) in p1) {
            lst.sortByDescending { it.miles }
            val keep = ArrayList<Cand>()
            for (c in lst) if (keep.all { abs(c.miles - it.miles) >= minApart }) keep.add(c)
            afterP1.addAll(keep)
        }
        val p2 = HashMap<String, ArrayList<Cand>>()
        for (c in afterP1) p2.getOrPut(c.combo.sorted().joinToString(",")) { ArrayList() }.add(c)
        val afterP2 = ArrayList<Cand>()
        for ((_, lst) in p2) {
            lst.sortByDescending { it.miles }
            val keep = ArrayList<Cand>()
            for (c in lst) if (keep.all { abs(c.miles - it.miles) >= minApart }) keep.add(c)
            afterP2.addAll(keep)
        }

        // AIVARIATIONS-2026-11-11: with the fill on, "same features + similar miles" is NOT one ride -- the trails decide (PASS 3)
        if (RETURN_AND_FILL) { afterP2.clear(); afterP2.addAll(found) }
        /* ── PASS 3: 75%+ SHARED TRAILS IS ONE RIDE ──────────────────────
         * ⛔ Measured: ride 6 was ride 4 with one knoll dropped -- the knoll
         * sat close to the line already taken, so 80% of the trails were the
         * same. Same ground, one fewer feature, 9.7 fewer miles. DOMINATED.
         * ⚠ "Better" is unambiguous: more features, then more miles.
         */
        afterP2.sortWith(compareByDescending<Cand> { it.combo.size }
            .thenByDescending { it.miles })
        val finalC = ArrayList<Cand>()
        val kept = ArrayList<Set<Int>>()
        for (c in afterP2) {
            val es = c.eids.toSet()
            var dup = false
            for (k in kept) {
                val u = (es + k).size
                if (u > 0 && (es intersect k).size.toDouble() / u >= maxOverlap) {
                    dup = true; break
                }
            }
            // ROUTESTAGE2-2026-11-26: the dedupe verdict for THIS ride. Reads only; kept/dup unchanged.
            var stMax = 0.0
            var stKill = -1
            for ((sdi, sdk) in kept.withIndex()) {
                val sdu = (es + sdk).size
                val sdv = if (sdu > 0) (es intersect sdk).size.toDouble() / sdu else 0.0
                if (sdv > stMax) stMax = sdv
                if (stKill < 0 && sdv >= maxOverlap) stKill = sdi
            }
            stage.add("stage17_pass3|" + (if (dup) "KILLED" else "KEPT") + "|" +
                c.combo.size + "f|score=" + c.score + "|mi=" + c.miles + "|legs=" + es.size +
                "|max_overlap=" + stMax + "|threshold=" + maxOverlap +
                "|killed_by_kept_index=" + stKill + "|kept_so_far=" + kept.size +
                "|" + c.combo.map { stNm(it) }.sorted().joinToString(", "))
            if (!dup) { finalC.add(c); kept.add(es) }
        }
        log.i { "dedupe: ${found.size} raw -> ${afterP2.size} -> ${finalC.size} distinct" }
        if (finalC.size < wantRides) {
            log.i { "only ${finalC.size} genuinely different ride(s) here — " +
                "padding would mean offering rides sharing most of their trails " +
                "with one already shown" }
        }

        /* AIDUMP-2026-11-24: the WHOLE ranked candidate array plus the POI universe, written
         * beside the drafts as a .txt so a Droid run and an iPad run can be diffed file to
         * file. The iPad cannot emit log.i (Kermit's platformLogWriter is dark there), so this
         * is the only way these numbers leave that device. .txt, not .json, because both
         * listDrafts() implementations would otherwise show it as a draft.
         * Nothing here computes anything new -- every value is already in scope.
         * ⛔ REMOVE WITH ROUTETRACE-2026-11-24 BEFORE 2.8b CLOSES. */
        run {
            fun bits(d: Double) = JsonPrimitive(d.toRawBits().toString())
            val uni = ArrayList<JsonElement>()
            for (k in poiAt.keys.sorted())
                for (p in (poiAt[k] ?: emptyList()).sortedBy { it.name })
                    uni.add(buildJsonObject {
                        put("node", JsonPrimitive(k.toString()))
                        put("name", JsonPrimitive(p.name))
                        put("fclass", JsonPrimitive(p.fclass))
                        put("lat", JsonPrimitive(p.lat)); put("lon", JsonPrimitive(p.lon))
                        put("off_mi", JsonPrimitive(p.offMi))
                        put("off_mi_bits", bits(p.offMi))
                        put("score_alone", JsonPrimitive(scoreSet(listOf(k), poiAt)))
                        put("score_alone_bits", bits(scoreSet(listOf(k), poiAt)))
                    })
            val orig = ArrayList<JsonElement>()
            for ((ok, _, onm) in origins)
                orig.add(buildJsonObject {
                    put("origin", JsonPrimitive(onm))
                    put("usable_features", JsonPrimitive((perOrigin[ok] ?: emptyList()).size))
                    put("tested_ceiling", JsonPrimitive(testedCeil[ok] ?: ceilingSize))
                    put("bad_pairs", JsonPrimitive((badPair[ok] ?: HashSet()).size))
                })
            val cands = ArrayList<JsonElement>()
            finalC.forEachIndexed { i, c ->
                val nms = c.combo.flatMap { n -> (poiAt[n] ?: emptyList()).map { it.name } }
                    .distinct().sorted()
                cands.add(buildJsonObject {
                    put("rank", JsonPrimitive(i + 1))
                    put("shown_to_rider", JsonPrimitive(i < wantRides))
                    put("score", JsonPrimitive(c.score))
                    put("score_bits", bits(c.score))
                    put("miles", JsonPrimitive(c.miles))
                    put("miles_bits", bits(c.miles))
                    put("feature_count", JsonPrimitive(c.combo.size))
                    put("feature_names", JsonArray(nms.map { JsonPrimitive(it) }))
                    put("nodes", JsonArray(c.combo.sorted().map { JsonPrimitive(it.toString()) }))
                    put("origin", JsonPrimitive(c.origin))
                    put("leg_count", JsonPrimitive(c.eids.size))
                    put("leg_ids", JsonArray(c.eids.sorted().map { JsonPrimitive(it) }))
                })
            }
            val dump = buildJsonObject {
                put("aidump", JsonPrimitive("AIDUMP-2026-11-24"))
                put("generated", JsonPrimitive(env.nowIso()))
                put("request", buildJsonObject {
                    put("anchor", JsonPrimitive(req.name))
                    put("lat", JsonPrimitive(req.anchorLat))
                    put("lon", JsonPrimitive(req.anchorLon))
                    put("miles_low", JsonPrimitive(req.milesLow))
                    put("miles_high", JsonPrimitive(req.milesHigh))
                    put("mph_low", JsonPrimitive(req.mphLow))
                    put("mph_high", JsonPrimitive(req.mphHigh))
                })
                put("funnel", buildJsonObject {
                    put("poi_nodes", JsonPrimitive(poiNodes.size))
                    put("usable_nodes", JsonPrimitive(usable.size))
                    put("max_poi", JsonPrimitive(maxPoi))
                    put("ranked", JsonPrimitive(ranked.size))
                    put("ceiling_size", JsonPrimitive(ceilingSize))
                    put("working", JsonPrimitive(working.size))
                    put("working_max", JsonPrimitive(workingMax))
                    put("enrich_n", JsonPrimitive(enrichN))
                    put("combos_generated", JsonPrimitive(gen))
                    put("killed_by_pair_table", JsonPrimitive(killed))
                    put("solved", JsonPrimitive(solved))
                    put("raw_candidates", JsonPrimitive(found.size))
                    put("distinct_candidates", JsonPrimitive(finalC.size))
                    put("want_rides", JsonPrimitive(wantRides))
                })
                put("origins", JsonArray(orig))
                put("poi_universe", JsonArray(uni))
                put("candidates", JsonArray(cands))
            }
            val stOk = env.jsonWrite("aistage_2026-11-26.txt",
                stage.joinToString("\n") + "\n")
            log.i { "ROUTESTAGE-2026-11-26: wrote=" + stOk + " aistage_2026-11-26.txt -- " +
                stage.size + " stage line(s)" }
            val ok = env.jsonWrite("aidump_2026-11-24.txt", dump.toString())
            log.i { "AIDUMP-2026-11-24: wrote=" + ok + " aidump_2026-11-24.txt -- " +
                uni.size + " poi row(s), " + cands.size + " candidate(s)" }
        }

        val picks = ArrayList<Triple<List<Int>, Double, List<Long>>>()
        for (c in finalC.take(wantRides)) {
            val pins = c.combo.count { n -> poiAt[n]?.any { it.fclass == USERPIN } == true }
            log.i { "ride: ${GtFmt.f(c.miles, 1)} mi, ${c.combo.size} features" +
                (if (req.includePoints.isNotEmpty()) ", $pins of your places" else "") +
                ", from ${c.origin}" }
            picks.add(Triple(c.eids, c.miles, c.combo))
        }
        if (picks.isEmpty()) {
            st.stop = "no ride fits ${req.milesLow.toInt()}-${req.milesHigh.toInt()} miles"   // AIFAIL-2026-11-03
            onProgress?.invoke(Progress("No rides found", "Try a wider range."))
            return emptyList()
        }

        // ── emit drafts ────────────────────────────────────────────────
        val label = req.name.ifBlank { "Ride" }
        val out = ArrayList<Suggestion>()
        picks.forEachIndexed { i, (eids, miles, _) ->
            val draftName = "$label Route ${i + 1}"
            val built = buildDraft(g, poiAt, eids, miles, req, draftName)
            out.add(built)
        }
        onProgress?.invoke(Progress("Done", "${out.size} routes"))
        return out
    }

    // ══════════════════════════════════════════════════════════════════
    // DRAFT + NARRATIVE
    // ══════════════════════════════════════════════════════════════════

    private fun buildDraft(
        g: Graph, poiAt: Map<Long, List<Poi>>, eids: List<Int>,
        miles: Double, req: Request, draftName: String,
    ): Suggestion {
        val verts = ArrayList<JsonElement>()   // STEP13: JSONArray -- made a JsonArray when the draft is built
        val legs = ArrayList<Triple<String, Double, Double>>()   // trail, from, to
        val cautions = LinkedHashMap<Long, JsonObject>()
        val seenPoi = LinkedHashSet<String>()
        val poiOrder = ArrayList<Poi>()
        val poiMile = HashMap<String, Double>()

        var cum = 0.0
        var prevName: String? = null
        var legStart = 0.0
        var prevTid: String? = null
        var lastLat = 0.0; var lastLon = 0.0
        var first = true

        for (e in eids) {
            val ed = g.edges[e]
            var seg = ed.pts
            if (!first) {
                val dFirst = hav(lastLat, lastLon, seg[0][0], seg[0][1])
                val dLast = hav(lastLat, lastLon, seg[seg.size - 1][0], seg[seg.size - 1][1])
                if (dFirst > dLast) seg = seg.reversed()
            }

            // ⭐ THE JUNCTION PAIR (Fred, 08-23). Snap CANNOT resolve a junction:
            // at the junction point BOTH trails are equally near, so whichever it
            // picks is arbitrary. And carrying straight through with no vertex
            // there cuts the corner. So at every trail switch emit TWO vertices,
            // literally, always:
            //   1. the junction CENTRE, carrying the INCOMING trail's lineId
            //   2. 10 ft along the OUTGOING trail, carrying the OUTGOING lineId
            // ⚠ No substituting a nearby real vertex -- a junction that is
            // sometimes a pair and sometimes not is harder to reason about.
            if (prevTid != null && ed.trailId != prevTid && !first) {
                val jk = cellKey(seg[0][0], seg[0][1])
                val ctr = g.jCentre[jk] ?: seg[0]
                verts.add(vertex(ctr[0], ctr[1], prevTid!!))
                val out10 = alongPolyline(seg, 10.0 / 5280.0)
                verts.add(vertex(out10[0], out10[1], ed.trailId))
            }

            for ((j, p) in seg.withIndex()) {
                if (!first && j == 0) continue
                verts.add(vertex(p[0], p[1], ed.trailId))
                first = false
            }
            lastLat = seg[seg.size - 1][0]; lastLon = seg[seg.size - 1][1]

            val lbl = ed.name ?: "unnamed track"
            if (lbl != prevName) {
                if (prevName != null) legs.add(Triple(prevName!!, legStart, cum))
                prevName = lbl; legStart = cum
            }
            cum += ed.miles

            for (k in listOf(ed.u, ed.v)) {
                for (p in poiAt[k] ?: emptyList()) {
                    if (seenPoi.add(p.name)) { poiOrder.add(p); poiMile[p.name] = cum }
                }
                val gp = g.gapFt[k] ?: 0.0
                if (gp > CAUTION_FT && k !in cautions) {
                    val n = g.nodes[k] ?: continue
                    cautions[k] = buildJsonObject {
                        put("at_mi", num(round2(cum))); put("gap_ft", num(round1(gp)))
                        put("lat", num(n[0])); put("lon", num(n[1])) }
                }
            }
            prevTid = ed.trailId
        }
        if (prevName != null) legs.add(Triple(prevName!!, legStart, cum))

        val hoursLow = miles / req.mphHigh
        val hoursHigh = miles / req.mphLow
        val mix = poiOrder.groupingBy { it.fclass }.eachCount()
        val mixStr = mix.entries.sortedByDescending { it.value }
            .joinToString(", ") { "${it.value} ${plural(it.key, it.value)}" }

        val notes = narrative(poiOrder, poiMile, legs, cautions.values.toList(),
            miles, hoursLow, hoursHigh, mix, req)

        val draft = buildJsonObject {
            put("schemaVersion", JsonPrimitive(2))
            put("name", JsonPrimitive(draftName))
            put("createdAt", JsonPrimitive(nowIso()))
            put("updatedAt", JsonPrimitive(nowIso()))
            put("method", JsonPrimitive("suggest"))
            put("vertices", JsonArray(verts))
            put("notes", notes)
        }

        // ROUTEJSONPRIM-2026-11-23: the same write, through the primitive. 2.7e: RouteDraftStore.writeRawDraft(draftName,
        // draft) -- which named the file fileFor(draftName) = <draftName>.json in route_drafts/, so that is the path.
        env.jsonWrite(draftName + ".json", draft.toString())

        return Suggestion(
            draftName, miles, hoursLow, hoursHigh, poiOrder.size, mixStr, draftName
        )
    }

    private fun vertex(lat: Double, lon: Double, trailId: String) = buildJsonObject {
        put("lat", num(round6(lat))); put("lon", num(round6(lon)))
        put("lineId", JsonPrimitive(trailId)); put("lineType", JsonPrimitive("trail"))
        put("segmentIndex", JsonPrimitive(-1)); put("t", num(0.0))
        // ⭐ snapped=true because these came OFF trail geometry. Marking them
        // otherwise invites the planner to re-snap points that are already right.
        put("snapped", JsonPrimitive(true))
    }

    /** A point `wantMi` ALONG a polyline -- not on a straight bearing, so a
     *  sharp turn still lands on the trail. */
    private fun alongPolyline(pts: List<DoubleArray>, wantMi: Double): DoubleArray {
        var acc = 0.0
        for (i in 0 until pts.size - 1) {
            val d = hav(pts[i][0], pts[i][1], pts[i + 1][0], pts[i + 1][1])
            if (acc + d >= wantMi) {
                val t = if (d > 0) (wantMi - acc) / d else 0.0
                return doubleArrayOf(
                    pts[i][0] + t * (pts[i + 1][0] - pts[i][0]),
                    pts[i][1] + t * (pts[i + 1][1] - pts[i][1])
                )
            }
            acc += d
        }
        return pts[pts.size - 1]
    }

    /**
     * The narrative a RIDER reads. Fred, 08-22: "nothing human readable here
     * about feature and poi on this route -- needs to point to what's in this
     * ride." Structured data stays underneath for the panel and for route_notes.
     */
    private fun narrative(
        pois: List<Poi>, poiMile: Map<String, Double>,
        legs: List<Triple<String, Double, Double>>,
        cautions: List<JsonObject>,
        miles: Double, hLow: Double, hHigh: Double,
        mix: Map<String, Int>, req: Request,
    ): JsonObject {
        val plainNames = mapOf(
            "peak" to "summit", "cliff" to "cliff", "volcano" to "volcanic cone",
            "spring" to "spring", "hamlet" to "settlement", "locality" to "locality"
        )
        val bits = mix.entries.sortedByDescending { it.value }
            .map { "${it.value} ${plural(plainNames[it.key] ?: it.key, it.value)}" }
        // STEP13: was "%.0f miles, roughly %.0f to %.0f hours. %s.".format(miles, hLow, hHigh, ..)
        val headline = GtFmt.f(miles, 0) + " miles, roughly " + GtFmt.f(hLow, 0) + " to " + GtFmt.f(hHigh, 0) + " hours. " +
                (if (bits.isEmpty()) "No named features on this one"
                else joinList(bits).replaceFirstChar { it.uppercase() } + " along the way") + "."

        val seeArr = ArrayList<JsonElement>()
        val stopArr = ArrayList<JsonElement>()
        var i = 0
        while (i < pois.size) {
            val p = pois[i]
            val m = poiMile[p.name] ?: 0.0
            seeArr.add(JsonPrimitive("${p.name} \u2014 ${plainNames[p.fclass] ?: p.fclass}"))
            // group features that sit at the same spot
            val same = arrayListOf(p)
            while (i + 1 < pois.size && abs((poiMile[pois[i + 1].name] ?: 0.0) - m) < 0.15) {
                i++; same.add(pois[i]); seeArr.add(JsonPrimitive(
                    "${pois[i].name} \u2014 ${plainNames[pois[i].fclass] ?: pois[i].fclass}"))
            }
            stopArr.add(JsonPrimitive(
                if (same.size == 1)
                    "mile " + GtFmt.f(m, 0) + "  " + p.name + " \u2014 " + (plainNames[p.fclass] ?: p.fclass)
                else
                    "mile " + GtFmt.f(m, 0) + "  " + joinList(same.map { it.name }) + " \u2014 together at the same spot"
            ))
            i++
        }

        val named = LinkedHashMap<String, Double>()
        var unnamedMi = 0.0
        for ((t, f, to) in legs) {
            if (t == "unnamed track") unnamedMi += (to - f)
            else named[t] = (named[t] ?: 0.0) + (to - f)
        }
        val namedTxt = joinList(named.entries.sortedByDescending { it.value }.take(5)
            .map { it.key + " (" + GtFmt.f(it.value, 0) + " mi)" })
        val ground = if (named.isEmpty())
            "All " + GtFmt.f(miles, 0) + " miles are on tracks with no name in the data."
        else
            "Named trail: " + namedTxt + ". The rest \u2014 " + GtFmt.f(unnamedMi, 0) + " of " + GtFmt.f(miles, 0) +
                " miles \u2014 is unnamed track."

        val warn = ArrayList<JsonElement>()
        if (cautions.isNotEmpty()) {
            // STEP13: org.json optDouble("gap_ft", 0.0) -- the number put there above, read back from its text (exact)
            val worst = cautions.maxOf { (it["gap_ft"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0 }
            warn.add(JsonPrimitive(
                "" + cautions.size + " junctions on this route are not confirmed in the map data. The two trails " +
                    "are drawn between 10 and " + GtFmt.f(worst, 0) + " feet apart, which usually means they meet " +
                    "\u2014 but check the satellite view before relying on the turn."
            ))
        }
        val pctUnnamed = 100.0 * unnamedMi / max(miles, 1.0)
        if (pctUnnamed > 50) warn.add(JsonPrimitive(
            GtFmt.f(pctUnnamed, 0) + "% of the distance is on tracks with no name in the data. They are real tracks; " +
                "nobody has recorded what they are called."
        ))

        val legsArr = ArrayList<JsonElement>()
        for ((t, f, to) in legs) {
            if (to - f < 0.3) continue
            legsArr.add(buildJsonObject { put("trail", JsonPrimitive(t))
                put("from_mi", num(round2(f))); put("to_mi", num(round2(to)))
                put("miles", num(round2(to - f))) })
        }
        val featArr = ArrayList<JsonElement>()
        for (p in pois) featArr.add(buildJsonObject {
            put("name", JsonPrimitive(p.name)); put("fclass", JsonPrimitive(p.fclass))
            put("lat", num(p.lat)); put("lon", num(p.lon))
            put("at_mi", num(round2(poiMile[p.name] ?: 0.0)))
            put("off_mi", num(round2(p.offMi))) })
        val cautArr = ArrayList<JsonElement>(); cautions.forEach { cautArr.add(it) }

        return buildJsonObject {
            put("generated", JsonPrimitive(nowIso()))
            put("summary", buildJsonObject {
                put("total_miles", num(round2(miles)))
                put("est_hours", JsonArray(listOf(num(round2(hLow)), num(round2(hHigh)))))
                put("speed_mph", JsonArray(listOf(num(req.mphLow), num(req.mphHigh))))
                put("features", JsonPrimitive(pois.size))
                put("unconfirmed_junctions", JsonPrimitive(cautions.size)) })
            put("narrative", buildJsonObject {
                put("headline", JsonPrimitive(headline))
                put("what_you_will_see", JsonArray(seeArr))
                put("stops_in_order", JsonArray(stopArr))
                put("ground_covered", JsonPrimitive(ground))
                put("before_you_go", JsonArray(warn)) })
            put("legs", JsonArray(legsArr))
            put("features", JsonArray(featArr))
            put("cautions", JsonArray(cautArr))
        }
    }

    // ── small helpers ─────────────────────────────────────────────────
    private fun plural(w: String, n: Int) = if (n > 1 && !w.endsWith("s")) "${w}s" else w
    private fun joinList(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> items.dropLast(1).joinToString(", ") + " and " + items.last()
    }
    private fun round1(v: Double) = jRound(v * 10.0) / 10.0
    private fun round2(v: Double) = jRound(v * 100.0) / 100.0
    private fun round6(v: Double) = jRound(v * 1e6) / 1e6
    private fun nowIso(): String =
        env.nowIso()   // STEP13: was java.time.Instant.now().toString()
}
