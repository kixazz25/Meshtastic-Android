package com.geeksville.mesh.convoy

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.grouptrack.shared.log.gtLogger

// ----------------------------------------------------------------
// ConvoyArtifactOps -- V2.5 Scaffold (Pass 1)
// All artifact actions: FIT, RENAME, DELETE, TO ROUTE, TO TRACK,
// UPLOAD, DOWNLOAD, CHANGE TYPE, EDIT POINTS.
// Reusable from both ArtifactsPanel and ArtifactDetailPanel.
// Source: ScreenReference v5 section 5, Master Build Phase 0
// ----------------------------------------------------------------

object ConvoyArtifactOps {

    private const val TAG = "ArtifactOps"
    private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's

    /** FIT: write a convoy JSON (fitted type SELECTED w/ full bbox list, only the fitted
     *  artifact checked; other types OFF; bbox = artifact extent) then drawPersistedState.
     *  Rides the persistence machinery — no FIT-specific draw. */
    fun fit(context: Context, webView: android.webkit.WebView?, mapKey: String, artifactType: String, artifactId: String) {
        val bb = SpatialDbManager.bboxForArtifact(artifactType, artifactId) ?: run {
            log.w { "FIT: no bbox for $artifactType $artifactId" }; return
        }
        val south = bb[0]; val west = bb[1]; val north = bb[2]; val east = bb[3]
        // Query ALL of this type in the artifact bbox -> the toggle list (same query draw runs).
        val inBbox = when (artifactType) {
            "Trails" -> SpatialDbManager.queryTrailsByViewport(south, west, north, east)
            "Tracks" -> SpatialDbManager.queryTracksByViewport(south, west, north, east)
            "Waypoints" -> SpatialDbManager.queryWaypointsByViewport(south, west, north, east)
            "Routes" -> SpatialDbManager.queryRoutesByViewport(south, west, north, east)
            else -> emptyList()
        }
        val idField = when (artifactType) {
            "Trails" -> "trail_id"; "Tracks" -> "track_id"
            "Waypoints" -> "waypoint_id"; else -> "route_id"
        }
        // Rows = every in-bbox artifact; ONLY the fitted one checked=true (others toggleable).
        val fittedName = SpatialDbManager.getArtifactDetail(artifactType, artifactId)["name"] ?: ""
        val rows = inBbox.mapNotNull { m ->
            val id = m[idField] ?: return@mapNotNull null
            val nm = if (id == artifactId) fittedName else (m["name"] ?: "")
            MapStateStore.Row(id, nm, id == artifactId)
        }
        val finalRows = if (rows.any { it.id == artifactId }) rows
            else rows + MapStateStore.Row(artifactId, fittedName, true)
        val types = listOf("Trails", "Tracks", "Waypoints", "Routes").associateWith { t ->
            if (t == artifactType) MapStateStore.TypeState(2, finalRows)
            else MapStateStore.TypeState(0, emptyList())
        }
        val snap = MapStateStore.MapSnapshot(
            types,
            MapStateStore.PanelBoxes(),
            MapStateStore.BBox(south, west, north, east),
            MapStateStore.FitArtifact(artifactId, fittedName, artifactType)
        )
        MapStateStore.saveMap(mapKey, snap)
        log.d { "FIT $artifactType $artifactId -> bbox=[$south,$west,$north,$east] rows=${finalRows.size}" }
        // SPATIALSHARE-2026-12-05: the shared SpatialDisplayManager takes the map as a function -- this WebView's evaluateJavascript
        SpatialDisplayManager.drawPersistedState(mapKey, webView?.let { wv -> { js: String, done: ((String) -> Unit)? ->
            wv.evaluateJavascript(js, done?.let { d -> android.webkit.ValueCallback<String> { r -> d(r ?: "null") } }) } })
    }

    /** RENAME: change display name. DB enforces rules. Caller refreshes its map. */
    suspend fun rename(context: Context, artifactType: String, artifactId: String, newName: String) {
        val msg = withContext(Dispatchers.IO) { SpatialDbManager.init(context); GtArtifactOps.rename(artifactType, artifactId, newName) }   // ARTIFACTOPS-2026-12-17: shared
        if (msg != null) withContext(Dispatchers.Main) { android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() }
    }

    /** DELETE: DB enforces guards. Caller refreshes its map. */
    suspend fun delete(context: Context, artifactType: String, artifactId: String) {
        // ARTIFACTOPS-2026-12-17: the shared delete -- the trailhead guard and its words moved with it (WPTTAP-2026-09-30)
        val msg = withContext(Dispatchers.IO) { SpatialDbManager.init(context); GtArtifactOps.delete(artifactType, artifactId) }
        if (msg != null) withContext(Dispatchers.Main) { android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() }
    }

    /** TO ROUTE: flip track type to route, link source_track_id */
    fun toRoute(trackId: String) {
        log.d { "TO ROUTE $trackId — Pass 1 stub" }
    }

    /**
     * TRACKROUTE-2026-09-26 (Fred) -- PASS 1 (review): a TRACK's recorded line, simplified so every turn keeps its
     * shape (a point wherever the heading has turned > 15 degrees, plus the corner before it; otherwise one every 20 m;
     * GPS jitter under 3 m dropped), written as a Route+ DRAFT marked "method": "convertroute" -- NOT a route. Open it
     * from Route+'s in-progress list, over the track, to approve the method. Pass 2 (final) writes the route and fits it.
     * Refuses when Route+ already holds an unsaved route (single working route); leaves Route+ empty afterwards.
     * Returns the number of points written, or a negative code: -1 no geometry, -2 too few points, -3 Route+ busy,
     * -4 write failed.
     */
    suspend fun trackToConvertDraft(context: Context, trackId: String, name: String): Int = withContext(Dispatchers.IO) {
        SpatialDbManager.init(context)
        val wkt = SpatialDbManager.trackGeometry(trackId) ?: run { log.w { "TRACKROUTE: no geometry for track $trackId" }; return@withContext -1 }
        val pts = ConvoyRideStore.parseWktLine(wkt)   // lon/lat pairs
        if (pts.size < 2) { log.w { "TRACKROUTE: track $trackId has ${pts.size} points" }; return@withContext -2 }
        if (RouteManager.routeVertices().isNotEmpty()) { log.w { "TRACKROUTE: Route+ holds an unsaved route -- refused" }; return@withContext -3 }
        val kept = simplifyByHeading(pts)
        RouteManager.clearRoute()
        for (p in kept) RouteManager.addVertex(RouteManager.freeVertex(p.second, p.first))
        val ok = try { RouteDraftStore.writeDraft(name.trim(), "convertroute") } catch (e: Exception) { log.e { "TRACKROUTE: writeDraft failed: ${e.message}" }; false }
        RouteManager.clearRoute()
        if (!ok) return@withContext -4
        log.i { "TRACKROUTE: convertroute draft '${name.trim()}' from track $trackId (${pts.size} points -> ${kept.size})" }
        kept.size
    }

    /** ROUTETH-2026-09-27 (Fred): the route's trailhead, chosen when the route is saved. isNew = add it as a waypoint. */
    // IOSARTIFACT-2026-11-19: RouteTrailhead moved to its own file (same package) for the shared panel.

    /** ROUTETH-2026-09-27: a track's first recorded point (lon, lat). CODE RULE 1: null = no geometry. */
    fun trackStart(trackId: String): Pair<Double, Double>? = GtArtifactOps.trackStart(trackId)   // ARTIFACTOPS-2026-12-17: shared

    /**
     * TRACKROUTE2-2026-09-26 (Fred) -- PASS 2 (final): the track's line, simplified as in trackToConvertDraft (method
     * approved on the review draft), SAVED as a route with the existing insertRoute. The track is never changed.
     * Returns the new route id, or null (logged).
     */
    suspend fun trackToRoute(context: Context, trackId: String, name: String, description: String,
                             trailhead: RouteTrailhead): String? = withContext(Dispatchers.IO) {   // ARTIFACTOPS-2026-12-17: the shared op
        SpatialDbManager.init(context)
        GtArtifactOps.trackToRoute(trackId, name, description, trailhead)
    }

    /** TRACKROUTE: heading-aware simplification -- ONE copy, shared (ARTIFACTOPS-2026-12-17); trackToConvertDraft still calls it here. */
    internal fun simplifyByHeading(pts: List<Pair<Double, Double>>): List<Pair<Double, Double>> = GtArtifactOps.simplifyByHeading(pts)

    /** TO TRACK: flip route type back to track */
    fun toTrack(routeId: String) {
        log.d { "TO TRACK $routeId — Pass 1 stub" }
    }

    /** UPLOAD: share prompt -> upload queue entry (V2.5 collect only) */
    fun upload(artifactType: String, artifactId: String) {
        log.d { "UPLOAD $artifactType $artifactId — Pass 1 stub (V2.5 collect only)" }
    }

    /** DOWNLOAD: create HIGH priority tile jobs for artifact geometry */
    fun download(artifactType: String, artifactId: String) {
        log.d { "DOWNLOAD $artifactType $artifactId — Pass 1 stub" }
    }

    /** CHANGE TYPE: change waypoint type. Caller refreshes its map. */
    suspend fun changeType(context: Context, waypointId: String, newTypeId: String) {
        // ARTIFACTOPS-2026-12-17: the shared op -- the trailhead guard and its words moved with it (WPTTAP-2026-09-30)
        val msg = withContext(Dispatchers.IO) { SpatialDbManager.init(context); GtArtifactOps.changeType(waypointId, newTypeId) }
        if (msg != null) withContext(Dispatchers.Main) { android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show() }
    }

    /** Shared GPX builder for SHARE/EXPORT (type-dispatched). null = no GPX for type. */
    private suspend fun buildGpx(context: Context, artifactType: String, artifactId: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            SpatialDbManager.init(context)
            when (artifactType) {
                "Waypoints" -> SpatialDbManager.buildWaypointGpxById(artifactId)
                "Routes" -> SpatialDbManager.buildRouteGpxById(artifactId)
                "Trails" -> SpatialDbManager.buildTrailGpxById(artifactId)
                "Tracks" -> SpatialDbManager.buildTrackGpxById(artifactId)
                else -> null
            }
        }

    /**
     * SHARE -> EMAIL, for every artifact type (Waypoints, Routes, Trails, Tracks).
     *
     * SHAREMAIL-2026-11-17. Fred 11-17 14:04: "artifacts show share and export. export should go to
     * owning directories share should become email." And 11-17: "any explicit share option and they all
     * should be come emails" -- the iPad has no Android share sheet, so email is the one mechanism both
     * platforms have.
     *
     * ⭐ THE ATTACHMENT *IS* THE ARCHIVE. The file is written to GroupTrack Map Features first and
     * that URI is attached, rather than ConvoyTrackOps.shareGpx's temp copy in the cache. One file, and
     * rule 2 ("anything processed from downloads should be archived to the owning sub directory") holds by
     * construction instead of by a second call that could be forgotten.
     * ⭐ The name comes from the SAME ConvoyTrackOps.safeGpxName that EXPORT uses, into the same
     * family -- so sharing an artifact that was already exported REPLACES that row instead of making
     * "name (1)" beside it.
     *
     * ⛔ octet-stream, NOT application/gpx+xml. CONVERTFIX-2026-10-30: the typed GPX mime makes
     * Android rename the arriving file ".bin" on the RECEIVING device. shareGpx had it wrong and every
     * artifact-panel share has been going out that way.
     */
    suspend fun share(context: Context, artifactType: String, artifactId: String) {
        val gpx = buildGpx(context, artifactType, artifactId)
        val uri = if (gpx != null) withContext(Dispatchers.IO) {
            GtFileHome.save(context, GtFileFamily.MAP_FEATURES,
                ConvoyTrackOps.safeGpxName(gpx.first), gpx.second)
        } else null
        withContext(Dispatchers.Main) {
            if (gpx == null || uri == null) {
                android.widget.Toast.makeText(context, "Share failed", android.widget.Toast.LENGTH_SHORT).show()
                return@withContext
            }
            // EMAILHOUSE-2026-11-17: GtIssue / GtRideStatsSend's shape -- the two email paths that
            // ship and work. \u26d4 NOT Backup.send()'s setPackage("com.google.android.gm"): the
            // manifest's <queries> declares the geo: intent only, so on API 30+ resolveActivity against
            // a named package returns null even with Gmail installed and it falls to the chooser anyway.
            // A chooser IS the behaviour for an attachment (Fred 11-17: "everything with an attachment
            // open via share"); EXTRA_EMAIL and a mail-shaped type are what make it read as mail.
            // \u26a0 type "*/*", NOT octet-stream. CONVERTFIX-2026-10-30 governs the MediaStore
            // MIME_TYPE on insert -- where octet-stream is still correct and GtFileHome keeps it -- not
            // Intent.type. octet-stream here listed Drive, Files and Bluetooth and read as a generic
            // share sheet. GtRideStatsSend emails .gpx with "*/*" and has always arrived intact.
            val mail = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT,
                    "GroupTrack " + artifactType.lowercase() + ": " + gpx.first)
                putExtra(android.content.Intent.EXTRA_TEXT,
                    "Attached: " + gpx.first + ", exported from GroupTrack OG.\n\n" +
                    "Open the attachment on a tablet running GroupTrack to bring it in.")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                context.startActivity(android.content.Intent.createChooser(mail, "Email " + gpx.first)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                android.widget.Toast.makeText(context,
                    "Saved to GroupTrack Map Features \u2014 pick your mail app",
                    android.widget.Toast.LENGTH_SHORT).show()
            }.onFailure {
                log.w { "EMAILHOUSE-2026-11-17: no app took the send: ${it.message}" }
                android.widget.Toast.makeText(context,
                    "No email app on this tablet \u2014 the file is in GroupTrack Map Features.",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /** EXPORT: build GPX + write to Downloads. Toasts result (op owns UI feedback). */
    suspend fun export(context: Context, artifactType: String, artifactId: String) {
        val gpx = buildGpx(context, artifactType, artifactId)
        // EXPORTFAM-2026-11-17: into GroupTrack Map Features, through MediaStore (mechanism B).
        val ok = if (gpx != null) withContext(Dispatchers.IO) {
            GtFileHome.save(context, GtFileFamily.MAP_FEATURES,
                ConvoyTrackOps.safeGpxName(gpx.first), gpx.second) != null
        } else false
        withContext(Dispatchers.Main) {
            android.widget.Toast.makeText(context,
                if (ok == true) "Exported to GroupTrack Map Features" else "Export failed",
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** DELETE ALIAS: remove one alias row. Caller refreshes its alias list. */
    suspend fun deleteAlias(context: Context, aliasId: String) {
        withContext(Dispatchers.IO) { SpatialDbManager.init(context); GtArtifactOps.deleteAlias(aliasId) }   // ARTIFACTOPS-2026-12-17: shared
    }

    /** EDIT POINTS: enter route edit mode with draggable handles */
    fun editPoints(routeId: String) {
        log.d { "EDIT POINTS $routeId — Pass 1 stub" }
    }

    /** + ALIAS: add alias to artifact */
    fun addAlias(artifactType: String, artifactId: String, alias: String) {
        log.d { "ADD ALIAS $artifactType $artifactId '$alias' — Pass 1 stub" }
    }

    /** SET TH: assign trailhead waypoint to route */
    fun setTrailhead(routeId: String, waypointId: String) {
        log.d { "SET TH route=$routeId waypoint=$waypointId — Pass 1 stub" }
    }
}
