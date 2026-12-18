package com.geeksville.mesh.convoy

import com.geeksville.mesh.grouptrack.GtAreaBox
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.ride.GtRideStore
import com.grouptrack.shared.spatial.GtImportDb
import com.grouptrack.shared.spatial.GtRead
import com.grouptrack.shared.spatial.GtWrite
import com.grouptrack.shared.text.GtMath
import com.grouptrack.shared.track.GtTracks
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * ARTIFACTOPS-2026-12-17 (Fred 16:29: "route details should be a shared panel with shared processes. nothing should be missing";
 * 16:32: "no new seams should be required").
 *
 * The details card's PROCESSES, moved from Android's ConvoyArtifactOps (app module) so the iPad runs the same code: RENAME, DELETE
 * (with the trailhead guard), CHANGE TYPE (with the trailhead guard), the track's start point, TRACK -> ROUTE (the heading-aware
 * simplification, the route's narrative, its trailhead), DELETE ALIAS. Every database call was already shared (Android's
 * SpatialDbManager wrappers call GtWrite / GtRead / GtTracks); this moves the logic above them, unchanged.
 *
 * NO NEW SEAMS: the database connections, new id, clock and paths are the primitives both platforms install at start-up
 * (HomeStateImportController.spatialConn / extConn / env). The track GPX delete and the trailhead waypoint use GtTracks' own
 * code through its companion (no single-flight guard -- Fred 16:32: a delete and a sync never run at the same time).
 * Returns: a refusal message for the rider, or null when done -- the caller shows it its own way.
 */
object GtArtifactOps {
    private val log = gtLogger("ArtifactOps")
    /** CARDSCOPE-2026-12-17: the card's jobs live HERE, not in the card -- the card closes itself right after RENAME / DELETE /
     *  CHANGE TYPE, and a job in its own scope was cancelled before the result was shown (Fred 17:01). Main thread: the message
     *  and the map redraw are UI; the database work hops to the io dispatcher inside each job. */
    val ui = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e ->   // CARDSAFE-2026-12-18: a card job that fails SAYS so -- it never ends the app
            log.e { "CARDSAFE card job failed: " + e.message }
            com.geeksville.mesh.grouptrack.GtRouteLaunch.toast(failText("finish that", e))
        })

    /** CODE RULE 1: null = no spatial database open -- each op then does nothing and says so where the rider asked. */
    private fun read(): GtRead? = spatial()?.let { GtRead(it, ext()) }   // CARDSAFE-2026-12-18: through spatial() / ext()
    private fun write(): GtWrite? = spatial()?.let { s ->
        val env = HomeStateImportController.env()
        GtWrite(s, ext(), { env.ids.newId() }, { env.clock.nowInstant() })
    }
    private const val NO_DB = "The database will not open for writing \u2014 nothing was changed."

    /** CARDSAFE-2026-12-18 (Fred 09:13, first run after install: DELETE met the start-up jobs' write lock -- SQLITE_BUSY -- and the
     *  app exited). The card's connections WAIT up to [BUSY_WAIT_MS] for another writer (SQLite's own busy_timeout, set once per
     *  connection) instead of failing at once; and every card operation turns a failure into a message for the rider. */
    const val BUSY_WAIT_MS = 5000
    private var timedSpatial: androidx.sqlite.SQLiteConnection? = null
    private var timedExt: androidx.sqlite.SQLiteConnection? = null
    private fun waitWhenBusy(c: androidx.sqlite.SQLiteConnection) {
        runCatching { val st = c.prepare("PRAGMA busy_timeout = " + BUSY_WAIT_MS); try { st.step() } finally { st.close() } }
            .onFailure { log.w { "CARDSAFE busy_timeout not set: " + it.message } }
    }
    private fun spatial(): androidx.sqlite.SQLiteConnection? =
        HomeStateImportController.spatialConn()?.also { if (it !== timedSpatial) { waitWhenBusy(it); timedSpatial = it } }
    private fun ext(): androidx.sqlite.SQLiteConnection? =
        HomeStateImportController.extConn()?.also { if (it !== timedExt) { waitWhenBusy(it); timedExt = it } }
    /** The rider's words for a failed card action. */
    fun failText(what: String, e: Throwable): String {
        val m = e.message ?: ""
        return if (m.contains("locked", true) || m.contains("busy", true))
            "Could not " + what + " \u2014 the database is busy. Try again in a moment."
        else "Could not " + what + " \u2014 " + m.ifEmpty { e::class.simpleName ?: "an error" }
    }
    private inline fun guarded(what: String, block: () -> String?): String? =
        try { block() } catch (e: Exception) { log.e { "CARDSAFE " + what + " failed: " + e.message }; failText(what, e) }

    /** RENAME: change the display name. DB enforces rules. Caller refreshes its map. */
    fun rename(artifactType: String, artifactId: String, newName: String): String? =
        guarded("rename") { renameNow(artifactType, artifactId, newName) }   // CARDSAFE-2026-12-18
    private fun renameNow(artifactType: String, artifactId: String, newName: String): String? {
        val w = write() ?: return NO_DB
        when (artifactType) {
            "Waypoints" -> w.renameWaypoint(artifactId, newName)
            "Routes" -> w.renameRoute(artifactId, newName)
            "Tracks" -> w.renameTrackInDb(artifactId, newName)
        }
        log.d { "RENAME $artifactType $artifactId -> $newName" }
        return null
    }

    /** DELETE. WPTTAP-2026-09-30 (Fred): a route's trailhead cannot be deleted while the route exists. */
    fun delete(artifactType: String, artifactId: String): String? =
        guarded("delete") { deleteNow(artifactType, artifactId) }   // CARDSAFE-2026-12-18
    private fun deleteNow(artifactType: String, artifactId: String): String? {
        if (artifactType == "Waypoints") {
            val usedBy = read()?.routeUsingTrailhead(artifactId)
            if (usedBy != null) {
                log.d { "DELETE REFUSED $artifactId -- trailhead of $usedBy" }
                return "This is the trailhead of route \"$usedBy\". Remove the route first."
            }
        }
        val w = write() ?: return NO_DB
        when (artifactType) {
            "Waypoints" -> w.deleteWaypoint(artifactId)
            "Routes" -> w.deleteRoute(artifactId)   // ROUTEDEL-2026-10-28 (D21): the shared delete takes the notes and the names with it
            "Tracks" -> GtTracks.deleteTrackAndFile(w, HomeStateImportController.env(), artifactId)   // the rows AND the <hash>.gpx file
            "Trails" -> w.deleteTrailFromDb(artifactId)   // RIDERTRAILDELETE-2026-09-08: the panel offers it for rider trails only
        }
        log.d { "DELETE $artifactType $artifactId" }
        return null
    }

    /** CHANGE TYPE. WPTTAP-2026-09-30 (Fred): a route's trailhead stays a Trailhead while the route exists. */
    fun changeType(waypointId: String, newTypeId: String): String? =
        guarded("change the type") { changeTypeNow(waypointId, newTypeId) }   // CARDSAFE-2026-12-18
    private fun changeTypeNow(waypointId: String, newTypeId: String): String? {
        if (newTypeId != "trailhead") {
            val usedBy = read()?.routeUsingTrailhead(waypointId)
            if (usedBy != null) {
                log.d { "CHANGE TYPE REFUSED $waypointId -- trailhead of $usedBy" }
                return "This is the trailhead of route \"$usedBy\" -- it stays a Trailhead. Remove the route first."
            }
        }
        val w = write() ?: return NO_DB
        w.changeWaypointType(waypointId, newTypeId)
        log.d { "CHANGE TYPE $waypointId -> $newTypeId" }
        return null
    }

    /** DELETE ALIAS: remove one alias row. Caller refreshes its alias list. */
    fun deleteAlias(aliasId: String): String? = guarded("delete the name") { deleteAliasNow(aliasId) }   // CARDSAFE-2026-12-18
    private fun deleteAliasNow(aliasId: String): String? { val w = write() ?: return NO_DB; w.deleteAlias(aliasId); return null }

    /** CARDHOST-2026-12-17: a trailhead waypoint at a track's first point (the card's ride-from-track dialog). Was Android's
     *  SpatialDbManager.insertWaypoint -> the shared GtTracks insert; now that insert directly. */
    fun insertTrailhead(name: String, lat: Double, lon: Double) {
        val s = spatial() ?: return   // CARDSAFE-2026-12-18
        GtTracks.insertWaypointWith(GtImportDb(s, ext()), HomeStateImportController.env(), name, lat, lon, "trailhead")
    }

    /** CARDHOST-2026-12-17: the box for a corridor download by geom_hash -- tracks first, then routes (ROUTECORR-2026-08-10C), padded
     *  half a mile and adjusted for longitude convergence. Moved from Android's SpatialDbManager.getTrackBbox / getRouteBbox, unchanged
     *  (Math.cos -> GtMath.cos, Android's math on every platform). CODE RULE 1: null = no row for the hash. */
    fun corridorBox(hashFileName: String): GtAreaBox? = boxFrom("tracks", hashFileName) ?: boxFrom("routes", hashFileName)
    private fun boxFrom(table: String, hashFileName: String): GtAreaBox? {
        val hash = hashFileName.substringBeforeLast(".gpx").trim()
        val c = HomeStateImportController.spatialConn() ?: return null
        var b: DoubleArray? = null
        try {
            val st = c.prepare("SELECT min_lat, max_lat, min_lon, max_lon FROM " + table + " WHERE geom_hash=? LIMIT 1")
            try {
                st.bindText(1, hash)
                if (st.step() && !st.isNull(0)) b = doubleArrayOf(st.getDouble(0), st.getDouble(1), st.getDouble(2), st.getDouble(3))
            } finally { st.close() }
        } catch (e: Exception) { log.e { "corridorBox $table lookup failed for $hash: ${e.message}" }; return null }
        val v = b ?: return null
        val minLat = v[0]; val maxLat = v[1]; val minLon = v[2]; val maxLon = v[3]
        val padLat = 0.00724
        val midLat = (minLat + maxLat) / 2.0
        val padLon = 0.00724 / kotlin.math.max(0.01, GtMath.cos(rad(midLat)))
        return GtAreaBox(north = maxLat + padLat, south = minLat - padLat, east = maxLon + padLon, west = minLon - padLon)
    }

    /** ROUTETH-2026-09-27: a track's first recorded point (lon, lat). CODE RULE 1: null = no geometry. */
    fun trackStart(trackId: String): Pair<Double, Double>? =
        read()?.trackGeometry(trackId)?.let { GtRideStore.parseWktLine(it).firstOrNull() }

    /**
     * TRACKROUTE2-2026-09-26 (Fred) -- the track's line, simplified so every turn keeps its shape, SAVED as a route; the track is
     * never changed. TRACKDESC-2026-09-26: born with its narrative. ROUTETH-2026-09-27: its trailhead is part of it.
     * Returns the new route id, or null (logged).
     */
    fun trackToRoute(trackId: String, name: String, description: String, trailhead: RouteTrailhead): String? =
        try { trackToRouteNow(trackId, name, description, trailhead) }   // CARDSAFE-2026-12-18: null = the card says it could not
        catch (e: Exception) { log.e { "CARDSAFE trackToRoute failed: " + e.message }; null }
    private fun trackToRouteNow(trackId: String, name: String, description: String, trailhead: RouteTrailhead): String? {
        val r = read() ?: return null
        val w = write() ?: return null
        val wkt = r.trackGeometry(trackId) ?: run { log.w { "TRACKROUTE: no geometry for track $trackId" }; return null }
        val pts = GtRideStore.parseWktLine(wkt)   // lon/lat pairs
        if (pts.size < 2) { log.w { "TRACKROUTE: track $trackId has ${pts.size} points" }; return null }
        val kept = simplifyByHeading(pts)
        // TRACKROUTESEP-2026-11-17: "," NOT ", " -- geom_hash is sha256 of THIS TEXT; every writer stays canonical.
        val line = "LINESTRING(" + kept.joinToString(",") { "${it.first} ${it.second}" } + ")"
        val id = try {
            w.insertRoute(name.trim(), line, kept.minOf { it.second }, kept.maxOf { it.second }, kept.minOf { it.first }, kept.maxOf { it.first })
        } catch (e: Exception) { log.e { "TRACKROUTE: insertRoute failed: ${e.message}" }; "" }
        if (id.isBlank()) return null
        val miles = kotlin.math.round(pts.zipWithNext().sumOf { (a, b) -> trDistM(a, b) } / 1609.344 * 10) / 10.0
        val trackName = r.trackName(trackId) ?: name.trim()
        val notes = buildJsonObject {
            put("source", "convertroute")
            put("narrative", buildJsonObject {
                put("headline", "Created from track $trackName \u2014 $miles miles")
                put("description", description.trim())
            })
            put("summary", buildJsonObject { put("total_miles", miles) })
        }
        val rows = w.writeRouteNotes(id, notes.toString())
        // ORDERFIX-2026-09-27: the trailhead AFTER the notes (writeRouteNotes replaces every row).
        if (trailhead.isNew) runCatching {
            GtTracks.insertWaypointWith(GtImportDb(spatial()!!, ext()),
                HomeStateImportController.env(), trailhead.name, trailhead.lat, trailhead.lon, "trailhead")
        }.onFailure { log.e { "ROUTETH: new trailhead waypoint not saved: ${it.message}" } }
        val anchored = w.setRouteAnchor(id, trailhead.lat, trailhead.lon, trailhead.name)
        log.i { "ROUTETH: route $id trailhead '${trailhead.name}' (new=${trailhead.isNew}) anchored=$anchored" }
        log.i { "TRACKROUTE: track $trackId -> ROUTE $id '${name.trim()}' (${pts.size} points -> ${kept.size}; $miles mi; notes rows $rows)" }
        return id
    }

    // Math.toRadians / toDegrees as the JVM computes them; cos through GtMath (GTMATH-2026-11-10: Android's math on every platform).
    private fun rad(d: Double) = d * 0.017453292519943295
    private fun deg(r: Double) = r * 57.29577951308232
    private fun trDistM(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
        val k = 111_320.0
        val dx = (b.first - a.first) * k * GtMath.cos(rad((a.second + b.second) / 2))
        val dy = (b.second - a.second) * k
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }
    private fun trBearing(a: Pair<Double, Double>, b: Pair<Double, Double>): Double {
        val dx = (b.first - a.first) * GtMath.cos(rad((a.second + b.second) / 2))
        val dy = b.second - a.second
        return (deg(kotlin.math.atan2(dx, dy)) + 360) % 360
    }
    private fun trTurn(a: Double, b: Double): Double { val d = kotlin.math.abs(a - b) % 360; return if (d > 180) 360 - d else d }

    /** TRACKROUTE: heading-aware simplification -- a point wherever the heading turned > 15 degrees (plus the corner before it),
     *  otherwise one every 20 m; GPS jitter under 3 m dropped. Moved unchanged from ConvoyArtifactOps. */
    fun simplifyByHeading(
        pts: List<Pair<Double, Double>>, turnDeg: Double = 15.0, maxGapM: Double = 20.0, minGapM: Double = 3.0,
    ): List<Pair<Double, Double>> {
        if (pts.size <= 2) return pts
        val out = mutableListOf(pts.first())
        var lastB: Double? = null
        for (i in 1 until pts.size - 1) {
            val p = pts[i]; val last = out.last(); val d = trDistM(last, p)
            if (d < minGapM) continue
            val b = trBearing(last, p)
            val lb = lastB
            val turned = lb != null && trTurn(b, lb) > turnDeg
            if (turned) {
                val prev = pts[i - 1]   // keep the CORNER, not just the point after it
                if (prev != last && trDistM(last, prev) >= minGapM) out += prev
                out += p; lastB = trBearing(out[out.size - 2], p)
            } else if (d >= maxGapM) { out += p; lastB = b } else if (lastB == null && d >= minGapM * 3) { lastB = b }
        }
        out += pts.last()
        return out
    }
}
