package com.grouptrack.shared.spatial

import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_NULL
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.grouptrack.shared.gpx.GtGpx
import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.log.gtLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.PI
import kotlin.math.abs
import com.grouptrack.shared.text.GtMath   // GTMATH2-2026-11-10: Android's math on every platform
import com.grouptrack.shared.text.GtMath.asin
import com.grouptrack.shared.text.GtMath.cos
import com.grouptrack.shared.text.GtMath.sin
import kotlin.math.sqrt
import com.grouptrack.shared.text.GtJavaParse

/**
 * GtRead -- SpatialDbManager's READING side in SHARED Kotlin (batch 2b, GTBATCH2B-2026-11-06). Ported from 2.7e, same SQL, same results:
 * search by name (with aliases), the artifact detail card, aliases, the artifact list, the corridor track list, trailheads near a point,
 * route names / numbering / hashes / notes, track name and geometry, the waypoint at a point, the track for a GPX text, the GPX point
 * parser, the geometry hash, routeUsingTrailhead.
 * ⭐ TEXT FROM A NUMBER COLUMN is made the way Android's Cursor.getString makes it (CursorWindow: C "%g", 6 significant digits) -- see
 *   [cellText]. 2.7e read map numbers (min_lat ...) that way; reading them as SQLite text instead gives 15-17 digits and the platforms
 *   differ (the acres lesson, 14:09). So the iPad shows exactly what the Droid shows.
 * ⚠ A connection is not thread-safe: the platform serialises calls (Android: the lock in SpatialDbManager's shared holder).
 * @param conn grouptrack_spatial.db.  @param dataConn grouptrack_data.db -- CODE RULE 1: optional as in 2.7e (aliases / properties / notes
 *   are skipped without it, exactly as 2.7e's `extensionDb ?: return`).
 */
class GtRead(private val conn: SQLiteConnection, private val dataConn: SQLiteConnection?) {
    private val log = gtLogger("SpatialRead")

    // ---- reading helpers ------------------------------------------------------------------------------------------------------
    private fun <T> stmt(c: SQLiteConnection, sql: String, args: List<Any>, body: (SQLiteStatement) -> T): T {
        val st = c.prepare(sql)
        try {
            args.forEachIndexed { i, a -> when (a) { is Double -> st.bindDouble(i + 1, a); is Int -> st.bindLong(i + 1, a.toLong()); is Long -> st.bindLong(i + 1, a); else -> st.bindText(i + 1, a.toString()) } }
            return body(st)
        } finally { st.close() }
    }
    private fun rows(c: SQLiteConnection, sql: String, args: List<Any>, n: Int): List<List<String?>> = stmt(c, sql, args) { st ->
        val out = ArrayList<List<String?>>(); while (st.step()) out.add((0 until n).map { cellText(st, it) }); out }
    private fun first(c: SQLiteConnection, sql: String, args: List<Any>): String? = stmt(c, sql, args) { st -> if (st.step()) cellText(st, 0) else null }

    // ---- search (searchByName) ------------------------------------------------------------------------------------------------
    fun searchByName(type: String, term: String, limit: Int = 200): List<Map<String, String?>> {
        val (table, idCol) = when (type) {
            "tracks" -> "tracks" to "track_id"; "trails" -> "trails" to "trail_id"
            "waypoints" -> "waypoints" to "waypoint_id"; "routes" -> "routes" to "route_id"
            else -> return emptyList()
        }
        val results = mutableListOf<Map<String, String?>>()
        val nameHitIds = HashSet<String>()
        try {
            for (r in rows(conn, "SELECT $idCol, name, geom_hash, min_lat, max_lat, min_lon, max_lon FROM $table " +
                "WHERE name LIKE ? AND name IS NOT NULL AND TRIM(name) <> '' AND name <> 'Not Named' " +
                "ORDER BY name COLLATE NOCASE, geom_hash LIMIT ?", listOf("%$term%", limit), 7)) {
                val id = r[0]
                if (id != null) nameHitIds.add(id)
                results.add(mapOf("id" to id, "name" to r[1], "geom_hash" to r[2], "type" to type, "matched_via_alias" to "false", "matched_alias" to null,
                    "min_lat" to r[3], "max_lat" to r[4], "min_lon" to r[5], "max_lon" to r[6]))
            }
            val edb = dataConn
            if (edb != null && results.size < limit) {
                val singular = type.removeSuffix("s")
                val aliasMatches = LinkedHashMap<String, String?>()
                for (a in rows(edb, "SELECT artifact_id, alias FROM artifact_aliases WHERE artifact_type = ? AND alias LIKE ? " +
                    "ORDER BY is_preferred DESC, alias COLLATE NOCASE LIMIT ?", listOf(singular, "%$term%", limit), 2)) {
                    val aid = a[0] ?: continue
                    if (aid in nameHitIds) continue
                    if (!aliasMatches.containsKey(aid)) aliasMatches[aid] = a[1]
                }
                for ((aid, matchedAlias) in aliasMatches) {
                    if (results.size >= limit) break
                    val r = rows(conn, "SELECT name, geom_hash, min_lat, max_lat, min_lon, max_lon FROM $table WHERE $idCol = ? LIMIT 1", listOf(aid), 6).firstOrNull() ?: continue
                    results.add(mapOf("id" to aid, "name" to r[0], "geom_hash" to r[1], "type" to type, "matched_via_alias" to "true", "matched_alias" to matchedAlias,
                        "min_lat" to r[2], "max_lat" to r[3], "min_lon" to r[4], "max_lon" to r[5]))
                }
            }
            log.i { "searchByName($type,'$term') -> ${results.size} (alias-join)" }
        } catch (e: Exception) { log.e { "searchByName failed: ${e.message}" } }
        return results
    }

    // ---- the detail card (getArtifactDetail) -----------------------------------------------------------------------------------
    fun getArtifactDetail(type: String, artifactId: String): LinkedHashMap<String, String?> {
        val out = LinkedHashMap<String, String?>()
        val (table, idCol) = spatialTableFor(type) ?: return out
        stmt(conn, "SELECT * FROM $table WHERE $idCol = ? LIMIT 1", listOf(artifactId)) { st ->
            if (st.step()) for (i in 0 until st.getColumnCount()) {
                val col = st.getColumnName(i)
                if (col == "geometry") continue
                var v: String? = cellText(st, i)
                if (col == "name" && (v == null || v.isBlank() || v == "null")) v = "Not Named"
                out[col] = v
            }
        }
        val (propTable, propIdCol) = propertiesTableFor(type) ?: return out
        val edb = dataConn ?: return out
        try {
            stmt(edb, "SELECT * FROM $propTable WHERE $propIdCol = ? LIMIT 1", listOf(artifactId)) { st ->
                if (st.step()) for (i in 0 until st.getColumnCount()) {
                    val col = st.getColumnName(i)
                    if (col == propIdCol) continue
                    if (out.containsKey(col) && !out[col].isNullOrBlank()) continue
                    val v = cellText(st, i) ?: continue
                    if (v.isBlank()) continue
                    out[col] = v
                }
            }
        } catch (_: Exception) { }
        return out
    }

    fun getAliasesFor(type: String, artifactId: String): List<Map<String, String?>> {
        val edb = dataConn ?: return emptyList()
        val t = type.lowercase().removeSuffix("s")
        return rows(edb, "SELECT alias_id, alias, is_preferred, source, creation_date FROM artifact_aliases " +
            "WHERE artifact_type = ? AND artifact_id = ? ORDER BY is_preferred DESC, alias COLLATE NOCASE", listOf(t, artifactId), 5)
            .map { r -> mapOf("alias_id" to r[0], "alias" to r[1], "is_preferred" to r[2], "source" to r[3], "creation_date" to r[4]) }
    }

    // ---- lists ----------------------------------------------------------------------------------------------------------------
    fun queryArtifactList(table: String, south: Double, west: Double, north: Double, east: Double): List<Map<String, String?>> {
        val idCol = when (table) { "trails" -> "trail_id"; "tracks" -> "track_id"; "waypoints" -> "waypoint_id"; "routes" -> "route_id"; else -> return emptyList() }
        return try {
            val typeCol = if (table == "waypoints") ", type" else ""
            val typeFilter = if (table == "tracks") " AND (type='TRACK' OR type IS NULL)" else ""
            rows(conn, "SELECT $idCol, name$typeCol FROM $table WHERE min_lat IS NOT NULL AND max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ?$typeFilter ORDER BY name LIMIT 200",
                listOf(south, north, west, east), if (table == "waypoints") 3 else 2)
                .map { r -> mapOf("id" to r[0], "name" to r[1], "type" to (if (table == "waypoints") r[2] else "")) }
        } catch (e: Exception) { log.e { "queryArtifactList($table) failed: ${e.message}" }; emptyList() }
    }

    fun queryAllTracksForCorridor(): List<Map<String, String?>> = try {
        rows(conn, "SELECT track_id, name, geom_hash FROM tracks WHERE (type='TRACK' OR type IS NULL) ORDER BY name COLLATE NOCASE, geom_hash", emptyList(), 3)
            .map { r -> mapOf("id" to r[0], "name" to r[1], "geom_hash" to r[2]) }.also { log.i { "CORRIDORQUERY-2026-08-05: ${it.size} track(s) for picker" } }
    } catch (e: Exception) { log.e { "queryAllTracksForCorridor failed: ${e.message}" }; emptyList() }

    // ---- trailheads (TRAILHEAD-2026-09-23) ------------------------------------------------------------------------------------
    data class Trailhead(val waypointId: String, val name: String, val lat: Double, val lon: Double, val miles: Double)

    fun trailheadsNear(lat: Double, lon: Double, radiusMiles: Double = 0.5): List<Trailhead> {
        val dLat = radiusMiles / 69.0
        val dLon = radiusMiles / (69.0 * cos(toRadians(lat))).coerceAtLeast(0.01)
        val out = mutableListOf<Trailhead>()
        try {
            stmt(conn, "SELECT waypoint_id, name, geometry FROM waypoints WHERE type='trailhead' AND " +
                "(min_lat IS NULL OR (max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ?))",
                listOf((lat - dLat).toString(), (lat + dLat).toString(), (lon - dLon).toString(), (lon + dLon).toString())) { c ->
                while (c.step()) {
                    val g = cellText(c, 2) ?: continue
                    val p = g.removePrefix("POINT(").removeSuffix(")").trim().split(" ")
                    if (p.size < 2) continue
                    val wLon = p[0].toDoubleOrNull() ?: continue
                    val wLat = p[1].toDoubleOrNull() ?: continue
                    val mi = haversineMiles(lat, lon, wLat, wLon).toDouble()
                    val id = cellText(c, 0) ?: continue
                    if (mi <= radiusMiles) out += Trailhead(id, cellText(c, 1) ?: "Trailhead", wLat, wLon, mi)
                }
            }
        } catch (e: Exception) { log.e { "trailheadsNear error: " + e.message } }
        return out.sortedBy { it.miles }
    }

    /** The route whose recipe anchor is this trailhead (within ~10 m), or null. */
    fun routeUsingTrailhead(waypointId: String): String? {
        try {
            val w = rows(conn, "SELECT type, geometry FROM waypoints WHERE waypoint_id=?", listOf(waypointId), 2).firstOrNull() ?: return null
            if ((w[0] ?: "") != "trailhead") return null
            val p = (w[1] ?: return null).removePrefix("POINT(").removeSuffix(")").trim().split(" ")
            if (p.size < 2) return null
            val wLon = p[0].toDoubleOrNull() ?: return null
            val wLat = p[1].toDoubleOrNull() ?: return null
            for (r in rows(conn, "SELECT route_id, name FROM routes", emptyList(), 2)) {
                val rid = r[0] ?: continue
                val recipe = (notesObject(rid)?.get("recipe") as? JsonObject) ?: continue
                val aLat = (recipe["anchorLat"] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() ?: Double.NaN } ?: continue
                val aLon = (recipe["anchorLon"] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() ?: Double.NaN } ?: continue
                if (haversineMiles(wLat, wLon, aLat, aLon).toDouble() <= 0.006) return r[1] ?: "a route"
            }
        } catch (e: Exception) { log.e { "routeUsingTrailhead error: " + e.message } }
        return null
    }

    // ---- routes ---------------------------------------------------------------------------------------------------------------
    /** The route's notes payload (route_notes, kind 'narrative') exactly as stored; the platform makes its own JSON object from it. */
    fun readRouteNotesPayload(routeId: String): String? {
        val edb = dataConn ?: return null
        return try { first(edb, "SELECT payload FROM route_notes WHERE route_id=? AND kind='narrative' LIMIT 1", listOf(routeId)) }
        catch (e: Exception) { log.w { "readRouteNotes: ${e.message}" }; null }
    }
    /**
     * SEARCHFIT5-2026-11-19: WHICH TABLE holds this artifact id -- "Tracks" / "Routes" /
     * "Waypoints" / "Trails", or "" when no table has it.
     *
     * ⛔ DO NOT DERIVE THIS FROM A SEARCH ROW'S `type`. Android says so in as many words at
     * GroupTrackScreen.kt:2975: "the TABLE the id is in (r.type is not always the table -- a
     * waypoint row carries its waypoint type)". A waypoint's row type is hazard / gate / trailhead
     * / viewpoint and so on, not "Waypoints", and the table names in a search row are LOWERCASE.
     * Fred 11-19 16:03 found the consequence on glass: the iPad's fit set its display slot from
     * r.type, slot() matches capitalised names, so every fit fell through to `else -> routes` and
     * turned routes on whatever had been selected.
     *
     * Probe order is Android's, exactly: tracks, routes, waypoints, trails.
     */
    fun typeNameForId(artifactId: String): String {
        // ⛔ SELECT THE ID COLUMN, NOT `SELECT 1`. rows() reads every cell through cellText, and a
        // literal 1 is an INTEGER -- reading it as text can throw, the catch below swallows it,
        // every table reports false and the caller gets "". The id column is TEXT, always.
        fun inTable(table: String, col: String): Boolean = try {
            rows(conn, "SELECT " + col + " FROM " + table + " WHERE " + col + "=? LIMIT 1", listOf(artifactId), 1).isNotEmpty()
        } catch (e: Exception) { log.e { "typeNameForId($table): ${e.message}" }; false }
        return when {
            inTable("tracks", "track_id") -> "Tracks"
            inTable("routes", "route_id") -> "Routes"
            inTable("waypoints", "waypoint_id") -> "Waypoints"
            inTable("trails", "trail_id") -> "Trails"
            else -> ""
        }
    }

    // ---- ARTIFACTSVC-2026-11-19: the four rows share/export builds a GPX from ------------------
    // Android reads these inside SpatialDbManager.buildXxxGpxById (:1675, :1698, :1736, :1804).
    // Same SELECTs, same columns, same order -- the GPX text itself is GtGpx's and already shared.

    /** (name, type, geometry) for a waypoint. Null when the row or its geometry is missing. */
    fun waypointRow(waypointId: String): Triple<String, String, String>? = try {
        rows(conn, "SELECT name, type, geometry FROM waypoints WHERE waypoint_id=?", listOf(waypointId), 3)
            .firstOrNull()?.let { r ->
                val geom = r[2] ?: return@let null
                Triple(r[0] ?: "Unnamed", r[1] ?: "", geom)
            }
    } catch (e: Exception) { log.e { "waypointRow: ${e.message}" }; null }

    /** (name, geometry) for a route. */
    fun routeRow(routeId: String): Pair<String, String>? = try {
        rows(conn, "SELECT name, geometry FROM routes WHERE route_id=?", listOf(routeId), 2)
            .firstOrNull()?.let { r -> val g = r[1] ?: return@let null; (r[0] ?: "Unnamed") to g }
    } catch (e: Exception) { log.e { "routeRow: ${e.message}" }; null }

    /** (name, geometry) for a trail. */
    fun trailRow(trailId: String): Pair<String, String>? = try {
        rows(conn, "SELECT name, geometry FROM trails WHERE trail_id=?", listOf(trailId), 2)
            .firstOrNull()?.let { r -> val g = r[1] ?: return@let null; (r[0] ?: "Unnamed") to g }
    } catch (e: Exception) { log.e { "trailRow: ${e.message}" }; null }

    /**
     * (name, geom_hash) for a track. ⚠ track_id is a UUID; the FILE on disk is named by geom_hash
     * (MYTRACKSDB-2026-09-12), which is why both come back. Android falls back to the id for each
     * when the row is missing, and so does this.
     */
    /** EXPORTSHARE-2026-12-01: every id of an export type -- ExportAll.kt's SQL ("routes" | "tracks" | "waypoints"). Empty = none or unreadable. */
    fun exportIds(type: String): List<String> = try {
        val sql = when (type) {
            "routes" -> "SELECT route_id FROM routes"
            "tracks" -> "SELECT track_id FROM tracks WHERE (type='TRACK' OR type IS NULL)"   // DBAUDIT-2026-11-03: not the old ROUTE rows
            else -> "SELECT waypoint_id FROM waypoints"
        }
        rows(conn, sql, emptyList(), 1).mapNotNull { it[0] }
    } catch (e: Exception) { log.e { "exportIds($type): ${e.message}" }; emptyList() }

    /** EXPORTSHARE-2026-12-01: the trails the rider made -- imported ("import") and from tracks ("rider"): (name, WKT). TRAILEXPORT-2026-11-03. */
    fun riderTrailRows(): List<Pair<String, String>> = try {
        rows(conn, "SELECT name, geometry FROM trails WHERE carto_code_source IN ('import','rider')", emptyList(), 2)
            .mapNotNull { r -> val g = r[1] ?: return@mapNotNull null; (r[0]?.ifBlank { null } ?: "Trail") to g }
    } catch (e: Exception) { log.e { "riderTrailRows: ${e.message}" }; emptyList() }

    /** BACKUPDR-2026-12-01: what the DR fingerprint reads (FASTPRINT-2026-11-30) -- every row's (geom_hash, name) sorted by geom_hash, the
     *  rows each export takes; a null reads as "". */
    fun backupRows(type: String): List<Pair<String, String>> = try {
        val sql = when (type) {
            "routes" -> "SELECT geom_hash, name FROM routes ORDER BY geom_hash"
            "tracks" -> "SELECT geom_hash, name FROM tracks WHERE (type='TRACK' OR type IS NULL) ORDER BY geom_hash"
            "waypoints" -> "SELECT geom_hash, name FROM waypoints ORDER BY geom_hash"
            else -> "SELECT geom_hash, name FROM trails WHERE carto_code_source IN ('import','rider') ORDER BY geom_hash"
        }
        rows(conn, sql, emptyList(), 2).map { r -> (r[0] ?: "") to (r[1] ?: "") }
    } catch (e: Exception) { log.e { "backupRows($type): ${e.message}" }; emptyList() }

    /** STATECOUNTS-2026-12-01: trails, trails on private land, waypoints, map points -- StateCounts' four counts; -1 = could not be read. */
    fun stateTotals(): List<Int> = listOf("SELECT COUNT(*) FROM trails", "SELECT COUNT(*) FROM trails WHERE land_status='PRIVATE'",
        "SELECT COUNT(*) FROM waypoints", "SELECT COUNT(*) FROM reference_points").map { sql ->
        try { rows(conn, sql, emptyList(), 1).firstOrNull()?.get(0)?.toIntOrNull() ?: 0 } catch (e: Exception) { -1 }
    }

    fun trackNameAndHash(trackId: String): Pair<String, String>? = try {
        val r = rows(conn, "SELECT name, geom_hash FROM tracks WHERE track_id=? LIMIT 1", listOf(trackId), 2).firstOrNull()
        if (r == null) trackId to trackId else (r[0] ?: trackId) to (r[1] ?: trackId)
    } catch (e: Exception) { log.e { "trackNameAndHash: ${e.message}" }; trackId to trackId }

    /** NOTESMOVE-2026-11-19: the narrative object for a route, for the notes panel and the route tap. */
    fun routeNarrative(routeId: String): JsonObject? = notesObject(routeId)

    private fun notesObject(routeId: String): JsonObject? = readRouteNotesPayload(routeId)?.let { try { Json.parseToJsonElement(it).jsonObject } catch (e: Exception) { null } }

    // ---- RIDESPATIAL-2026-11-16: the four reads the ride model needs (2.7e SpatialDbManager, same SQL, same bytes) ------------
    /*
     * ⚠ THESE ARE A SECOND COPY, IDENTICAL BY CONSTRUCTION. SpatialDbManager still has its own
     * buildRouteGpxById / buildWaypointGpxById / routeRecipe / readRouteNotes, and Android still calls those.
     * Switching Android onto these is its own change with its own build and three-column certification.
     * ⛔ UNTIL THEN, DO NOT EDIT ONE WITHOUT THE OTHER. (Same standing as GtManifestSweep, 2026-11-16.)
     *
     * ⭐ WHY THE NOTES ARE RE-SERIALISED AND NOT PASSED THROUGH. GtGpx.route takes the notes "exactly as the
     * platform serialises them", and 2.7e's platform is org.json: SpatialDbManager hands over
     * org.json.JSONObject(payload).toString(), NOT the stored payload. That round trip is not identity --
     * JSONObject.numberToString writes a Double equal to its Long as the Long, so a recipe anchor stored as
     * -113.0 comes back "-113". kotlinx keeps the literal and would write "-113.0", and the GPX <extensions>
     * block would differ between the Droid and the iPad for every recipe that has coordinates. GtOrgJson.compact
     * reproduces org.json's writer, so it does not.
     *
     * ⚠ EXPECTED DIVERGENCE (already recorded for GtOrgJson): org.json's JSONTokener is LENIENT and kotlinx is
     * STRICT, so a payload with a comment or an unquoted key parses on the Droid and not here. Every payload in
     * route_notes is written by GroupTrack itself, and the failure direction is the same either way -- a parse
     * failure yields null, exactly as 2.7e's catch does.
     */

    /** SpatialDbManager.buildRouteGpxById(routeId): Pair(route name, GPX text), or null. */
    fun routeGpx(routeId: String): Pair<String, String>? = try {
        stmt(conn, "SELECT name, geometry FROM routes WHERE route_id=?", listOf(routeId)) { st ->
            if (!st.step()) null else {
                val name = cellText(st, 0) ?: "Unnamed"
                val geom = cellText(st, 1)
                if (geom == null) null else {
                    /* CLOSEPLANNER-2026-08-29, as 2.7e left it: the narrative comes from route_notes, NOT from a
                     * description column. 2.7e's own `columnCount > 2` test against this two-column SELECT never
                     * fired; it is not reproduced, because reproducing a branch that cannot run is not fidelity. */
                    val notes = notesObject(routeId)
                    val headline = GtOrgJson.optString(notes?.get("narrative") as? JsonObject, "headline")
                    Pair(name, GtGpx.route(name, geom, headline, notes?.let { GtOrgJson.compact(it) }))
                }
            }
        }
    } catch (e: Exception) { log.e { "routeGpx error: " + e.message }; null }

    /** SpatialDbManager.buildWaypointGpxById(waypointId): Pair(waypoint name, GPX text), or null. */
    fun waypointGpx(waypointId: String): Pair<String, String>? = try {
        stmt(conn, "SELECT name, type, geometry FROM waypoints WHERE waypoint_id=?", listOf(waypointId)) { st ->
            if (!st.step()) null else {
                val name = cellText(st, 0) ?: "Unnamed"
                val type = cellText(st, 1) ?: ""
                val geom = cellText(st, 2)
                /* ⛔ desc IS ALWAYS "". 2.7e reads `if (c.columnCount > 3)` against this THREE-column SELECT, so
                 * the waypoint <desc> has never been written. Kept as the empty string it has always been. */
                if (geom == null) null else GtGpx.waypoint(name, type, geom, "")?.let { Pair(name, it) }
            }
        }
    } catch (e: Exception) { log.e { "waypointGpx error: " + e.message }; null }

    /** SpatialDbManager.routeRecipe(routeId)?.toString() -- the recipe block, or null when the route has none
     *  (hand-drawn and imported routes do not, and the button is shown or not on exactly that). */
    fun routeRecipeText(routeId: String): String? =
        (notesObject(routeId)?.get("recipe") as? JsonObject)?.let { GtOrgJson.compact(it) }

    /** SpatialDbManager.readRouteNotes(routeId)?.toString() -- the whole narrative payload, re-serialised as above. */
    fun routeNotesText(routeId: String): String? = notesObject(routeId)?.let { GtOrgJson.compact(it) }

    fun nextRouteNumber(base: String): Int {
        val b = base.trim().lowercase()
        if (b.isEmpty()) return 1
        var max = 0
        fun take(name: String?) {
            val n = name?.trim()?.lowercase() ?: return
            if (!n.startsWith("$b ")) return
            val rest = n.substring(b.length + 1)
            if (rest.isNotEmpty() && rest.all { it.isDigit() } && rest.length < 7) max = maxOf(max, rest.toInt())
        }
        try { rows(conn, "SELECT name FROM routes WHERE name IS NOT NULL", emptyList(), 1).forEach { take(it[0]) } } catch (e: Exception) { log.w { "nextRouteNumber routes: ${e.message}" } }
        try { dataConn?.let { d -> rows(d, "SELECT alias FROM artifact_aliases WHERE artifact_type='route'", emptyList(), 1).forEach { take(it[0]) } } } catch (e: Exception) { log.w { "nextRouteNumber aliases: ${e.message}" } }
        return max + 1
    }
    // ---- CORRIDORREAD-2026-11-17: the corridor reads (2.7e SpatialDbManager, same SQL, same order) ----
    /*
     * ⚠ A SECOND COPY, same standing as the four ride reads above and GtManifestSweep:
     * SpatialDbManager keeps getCorridorGeometry / getTrackPoints / getRoutePoints / nameForGeomHash and
     * Android still calls those. ⛔ DO NOT EDIT ONE WITHOUT THE OTHER.
     *
     * ⛔ WHY parseWktSegments IS PORTED AND GtGeom.parse IS NOT -- it looks like the obvious reuse and
     * it is not a substitute. Four differences, measured 11-17:
     *   1. GtGeom.parse is STRICT: one malformed point returns null for the WHOLE geometry. 2.7e SKIPS a
     *      bad point and SKIPS a segment left with none.
     *   2. GtGeom.parse requires exactly two fields per point. WKT carrying elevation ("lon lat ele")
     *      makes it return null, so the corridor would silently fail to queue, fall through to routes,
     *      find nothing, and log "no geometry". 2.7e reads fields 0 and 1 and ignores the rest.
     *   3. GtGeom.parse accepts POINT; 2.7e rejects anything that is not LINESTRING/MULTILINESTRING.
     *   4. GtGeom.parse returns WKT order (lon, lat). These return (lat, lon).
     * ⚠ (lat, lon) IS THE CONTRACT, not a preference: GtVectorQueue.squaresFor documents "segments
     * (lat, lon)" and does sqX(lon) / sqY(lat). A positional swap COMPILES and moves the corridor off
     * the planet.
     * ⛔ NOR GtRiderTrails.parseGeometry, the other near-miss: it FLATTENS MULTILINESTRING, and its own
     * header records that the flattening joins the last point of one part to the first of the next with
     * "a segment that is not on the ground". A rider-trail scan tolerates that; a corridor would buffer
     * and DOWNLOAD tiles along a line no trail follows.
     */

    /** 2.7e getCorridorGeometry: tracks first, then routes. geom_hash is content-addressed and unique in
     *  both tables, so the same hash is the same ground wherever it is stored. */
    fun corridorGeometry(geomHash: String): List<List<Pair<Double, Double>>>? =
        wktSegmentsFrom("tracks", geomHash) ?: wktSegmentsFrom("routes", geomHash)

    /** 2.7e nameForGeomHash: tracks, then routes. ⚠ A row that EXISTS with a blank name falls through to
     *  the other table -- the loop wants a USABLE name, not the first hit. Each table is tried inside its
     *  own catch so one broken table does not end the lookup. Caller decides what to show on null. */
    fun nameForGeomHash(geomHash: String): String? {
        val h = geomHash.substringBeforeLast(".gpx").trim()
        for (table in listOf("tracks", "routes")) {
            try {
                val nm = first(conn, "SELECT name FROM " + table + " WHERE geom_hash=? LIMIT 1", listOf(h))
                if (!nm.isNullOrBlank()) return nm
            } catch (e: Exception) {
                log.w { "CORRIDORREAD-2026-11-17: name lookup failed in " + table + ": " + e.message }
            }
        }
        return null
    }

    private fun wktSegmentsFrom(table: String, geomHash: String): List<List<Pair<Double, Double>>>? {
        val h = geomHash.substringBeforeLast(".gpx").trim()
        val wkt = try {
            first(conn, "SELECT geometry FROM " + table + " WHERE geom_hash=? LIMIT 1", listOf(h))
        } catch (e: Exception) {
            log.e { "CORRIDORREAD-2026-11-17: " + table + " lookup failed for " + h + ": " + e.message }
            return null
        }
        if (wkt.isNullOrBlank()) return null
        return parseWktSegments(wkt, h, table)
    }

    /** 2.7e SpatialDbManager.parseWktSegments, ported shape for shape. See the ⛔ note above. */
    private fun parseWktSegments(wkt: String, hash: String, tag: String): List<List<Pair<Double, Double>>>? {
        val g = wkt.trim()
        if (g.isBlank()) return null
        val segments: List<String> = when {
            g.startsWith("MULTILINESTRING(") ->
                g.removePrefix("MULTILINESTRING(").removeSuffix(")")
                    .split("),(").map { it.trim('(', ')') }
            g.startsWith("LINESTRING(") -> listOf(g.removePrefix("LINESTRING(").removeSuffix(")"))
            else -> {
                log.w { "CORRIDORREAD-2026-11-17: " + tag + ": unsupported WKT for " + hash }
                return null
            }
        }
        val out = segments.mapNotNull { seg ->
            val pts = seg.split(",").mapNotNull { p ->
                val parts = p.trim().split(" ")
                if (parts.size < 2) return@mapNotNull null
                // ⚠ GtJavaParse, not Kotlin's toDoubleOrNull: 2.7e runs on the JVM, where this is
                // Double.parseDouble behind a screen. GtJavaParse reproduces Java's reading on BOTH
                // platforms (established 15b), so a coordinate cannot read differently on the iPad.
                val lon = GtJavaParse.toDoubleOrNull(parts[0]) ?: return@mapNotNull null
                val lat = GtJavaParse.toDoubleOrNull(parts[1]) ?: return@mapNotNull null
                Pair(lat, lon)      // FLIPPED -- WKT is lon lat; squaresFor wants (lat, lon)
            }
            if (pts.isEmpty()) null else pts
        }
        return if (out.isEmpty()) null else out
    }

    fun routeNameById(routeId: String): String? = try { first(conn, "SELECT name FROM routes WHERE route_id=? LIMIT 1", listOf(routeId)) } catch (e: Exception) { null }
    fun findRouteIdByHash(geomHash: String): String? = try { first(conn, "SELECT route_id FROM routes WHERE geom_hash=? LIMIT 1", listOf(geomHash)) } catch (e: Exception) { null }
    fun routeGeomHash(routeId: String): String? = try { first(conn, "SELECT geom_hash FROM routes WHERE route_id=? LIMIT 1", listOf(routeId)) } catch (e: Exception) { null }
    fun routeNameExists(name: String): Boolean {
        val needle = name.trim()
        if (needle.isEmpty()) return false
        return try { stmt(conn, "SELECT 1 FROM routes WHERE name IS NOT NULL AND lower(trim(name)) = lower(trim(?)) LIMIT 1", listOf(needle)) { it.step() } }
        catch (e: Exception) { log.e { "routeNameExists failed: " + e.message }; false }
    }

    // ---- tracks and waypoints -------------------------------------------------------------------------------------------------
    fun trackGeometry(trackId: String): String? = try { first(conn, "SELECT geometry FROM tracks WHERE track_id=? LIMIT 1", listOf(trackId)) }
        catch (e: Exception) { log.w { "TRACKROUTE: trackGeometry failed: ${e.message}" }; null }
    fun trackName(trackId: String): String? = try { first(conn, "SELECT name FROM tracks WHERE track_id=? LIMIT 1", listOf(trackId)) } catch (e: Exception) { null }
    fun waypointNameAt(lat: Double, lon: Double): String? {
        val d = 0.00002   // ~2 metres
        return try {
            first(conn, "SELECT name FROM waypoints WHERE min_lat IS NOT NULL AND max_lat >= ? AND min_lat <= ? AND max_lon >= ? AND min_lon <= ? LIMIT 1",
                listOf((lat - d).toString(), (lat + d).toString(), (lon - d).toString(), (lon + d).toString()))?.takeIf { it.isNotBlank() }
        } catch (e: Exception) { log.w { "waypointNameAt failed: ${e.message}" }; null }
    }
    fun trackIdForGpxText(text: String): String? = try {
        val coords = parseGpxTrackPoints(text)
        if (coords.isEmpty()) null else first(conn, "SELECT track_id FROM tracks WHERE geom_hash=? LIMIT 1",
            listOf(GtGeom.lineLonLat(coords).hash))   // GEOMONE-2026-11-09: the one module (coords are (lon, lat)); Java's number text on the iPad too
    } catch (e: Exception) { log.w { "ENDRIDE: trackIdForGpxText failed: ${e.message}" }; null }

    /**
     * SEARCHFIT4-2026-11-19: the artifact's own bounding box, from the SPATIAL DATABASE.
     *
     * Android has had this since the fit was built -- SpatialDbManager.bboxForArtifact
     * (SpatialDbManager.kt:2237) -- and gtFitOne calls it rather than trusting whatever bounds a
     * caller happens to be holding. The iPad had no shared equivalent, so its openArtifact fitted
     * from the SEARCH ROW's bounds and did nothing at all when they were null. Fred 11-19 13:52:
     * "on the iOS map the search returns me to the same point I exited fro[m] with the same
     * t[i]les displaying" -- a null-bounds row fits nothing and the map never moves.
     *
     * Returns [south, west, north, east], Android's order exactly, or null when the row has no
     * box. CODE RULE 1: null is the honest answer for an artifact with no geometry extent, and
     * every caller must decide what to do about it rather than being handed a zero box.
     */
    fun bboxForArtifact(type: String, artifactId: String): DoubleArray? {
        val (table, idCol) = spatialTableFor(type) ?: return null
        val r = rows(conn, "SELECT min_lat, min_lon, max_lat, max_lon FROM " + table +
            " WHERE " + idCol + " = ? LIMIT 1", listOf(artifactId), 4).firstOrNull() ?: return null
        val s = r[0]?.toDoubleOrNull(); val w = r[1]?.toDoubleOrNull()
        val n = r[2]?.toDoubleOrNull(); val e = r[3]?.toDoubleOrNull()
        if (s == null || w == null || n == null || e == null) return null
        return doubleArrayOf(s, w, n, e)
    }

    companion object {
        fun spatialTableFor(type: String): Pair<String, String>? = when (type.lowercase()) {
            "trail", "trails" -> "trails" to "trail_id"; "track", "tracks" -> "tracks" to "track_id"
            "waypoint", "waypoints" -> "waypoints" to "waypoint_id"; "route", "routes" -> "routes" to "route_id"; else -> null
        }
        fun propertiesTableFor(type: String): Pair<String, String>? = when (type.lowercase()) {
            "trail", "trails" -> "trail_properties" to "trail_id"; "track", "tracks" -> "track_properties" to "track_id"
            "waypoint", "waypoints" -> "waypoint_properties" to "waypoint_id"; "route", "routes" -> "route_properties" to "route_id"; else -> null
        }

        /** <trkpt lat lon> -> (lon, lat) pairs, as 2.7e. */
        fun parseGpxTrackPoints(gpxText: String): List<Pair<Double, Double>> {
            val coords = mutableListOf<Pair<Double, Double>>()
            for (m in Regex("""<trkpt\b[^>]*\blat="([^"]+)"[^>]*\blon="([^"]+)"""").findAll(gpxText)) {
                val lat = m.groupValues[1].toDoubleOrNull() ?: continue
                val lon = m.groupValues[2].toDoubleOrNull() ?: continue
                coords.add(Pair(lon, lat))
            }
            return coords
        }

        /** SHA-256 of the WKT, lower-case hex (as 2.7e's MessageDigest). */
        fun computeGeomHash(wkt: String): String = GtGeom.hash(wkt)   // GEOMONE-2026-11-09: the one hash (callers move to GtGeom in part B)

        fun notNamed(name: String?): String = if (name.isNullOrBlank()) "Not Named" else name

        /** STEP7FIX-2026-11-08: Android's Math.toRadians is angdeg * 0.017453292519943295 (proven on Droid 1: probe 100,000/100,000 on
         *  11-07, golden 2026-11-08_1834). The earlier (angdeg / 180.0 * PI) differed in the last bit on 26.6% of inputs. Same as GtRoute
         *  and GtJava.toRadians -- so distances match the Droid to the last bit. */
        fun toRadians(deg: Double) = deg * 0.017453292519943295

        /** ConvoyEngine.haversineMiles (2.7e): miles, as a Float. */
        fun haversineMiles(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
            val r = 3958.8
            val dLat = toRadians(lat2 - lat1)
            val dLon = toRadians(lon2 - lon1)
            val a = GtMath.pow(sin(dLat / 2), 2.0) + cos(toRadians(lat1)) * cos(toRadians(lat2)) * GtMath.pow(sin(dLon / 2), 2.0)   // GTMATH2-2026-11-10: was x.pow(2) = Math.pow(x, 2.0)
            return (2 * r * asin(sqrt(a))).toFloat()
        }

        /** A column as Android's Cursor.getString gives it: NULL -> null, a REAL -> C "%g" (6 significant digits), else SQLite's text. */
        fun cellText(st: SQLiteStatement, i: Int): String? = when (st.getColumnType(i)) {
            SQLITE_DATA_NULL -> null
            SQLITE_DATA_FLOAT -> cG(st.getDouble(i))
            else -> st.getText(i)
        }

        /** C printf "%g" (precision 6), as Android's CursorWindow uses for a REAL read as a String.
         *  GTCG2-2026-11-06: rounds the EXACT stored value, half-even, as C does (36.50225 is held as 36.502249999... -> "36.5022").
         *  The first version rounded the short printed form and differed on exact-halfway digits (113 of 200,000 coordinates; found by
         *  the certification). Proved identical to C/Python "%g" on 1,135,284 values (every trail edge and land acreage on Droid 1 +
         *  200,000 random + the halfway cases). */
        fun cG(v: Double): String {
            if (v.isNaN()) return "nan"
            if (v.isInfinite()) return if (v > 0) "inf" else "-inf"
            if (v == 0.0) return if (1.0 / v < 0) "-0" else "0"
            val neg = v < 0
            val (all, pp0) = exactDigits(abs(v))
            val lead = all.indexOfFirst { it != '0' }
            val digits = all.substring(lead)
            var x = pp0 - lead - 1
            var k = digits.take(6).padEnd(6, '0').toLong()
            val rest = if (digits.length > 6) digits.substring(6) else ""
            if (rest.isNotEmpty()) {
                val tail = rest.substring(1).any { it != '0' }
                if (rest[0] > '5' || (rest[0] == '5' && tail) || (rest[0] == '5' && !tail && k % 2L == 1L)) k += 1
            }
            if (k >= 1_000_000L) { k /= 10; x += 1 }
            val d = k.toString()
            val sb = StringBuilder()
            if (neg) sb.append('-')
            if (x < -4 || x >= 6) {
                val m = (d.substring(0, 1) + "." + d.substring(1)).trimEnd('0').trimEnd('.')
                sb.append(m).append('e').append(if (x < 0) '-' else '+').append(abs(x).toString().padStart(2, '0'))
            } else if (x >= 0) {
                val ip = d.substring(0, x + 1); val fp = d.substring(x + 1).trimEnd('0')
                sb.append(ip); if (fp.isNotEmpty()) sb.append('.').append(fp)
            } else {
                sb.append("0.").append("0".repeat(-x - 1)).append(d.trimEnd('0'))
            }
            return sb.toString()
        }

        /** The exact decimal digits of a positive finite double, and how many of them come before the decimal point (can be <= 0). */
        private fun exactDigits(a: Double): Pair<String, Int> {
            val bits = a.toRawBits()
            val eb = ((bits ushr 52) and 0x7ffL).toInt()
            var m = bits and 0xfffffffffffffL
            val e2: Int
            if (eb == 0) e2 = -1074 else { m = m or (1L shl 52); e2 = eb - 1075 }
            val base = 1_000_000_000L
            val limbs = ArrayList<Long>()
            var t = m
            while (t > 0) { limbs.add(t % base); t /= base }
            fun mul(f: Long) {
                var carry = 0L
                for (i in limbs.indices) { val p = limbs[i] * f + carry; limbs[i] = p % base; carry = p / base }
                while (carry > 0) { limbs.add(carry % base); carry /= base }
            }
            var n = if (e2 >= 0) e2 else -e2
            if (e2 >= 0) { while (n >= 30) { mul(1L shl 30); n -= 30 }; if (n > 0) mul(1L shl n) }
            else { while (n >= 13) { mul(1_220_703_125L); n -= 13 }; var f = 1L; repeat(n) { f *= 5 }; if (n > 0) mul(f) }
            val sb = StringBuilder(limbs.last().toString())
            for (i in limbs.size - 2 downTo 0) sb.append(limbs[i].toString().padStart(9, '0'))
            val s = sb.toString()
            return s to (if (e2 >= 0) s.length else s.length - (-e2))
        }
    }
}
