package com.geeksville.mesh.convoy

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.track.TrackPoint

/**
 * Lightweight lat/lon point — keeps ConvoyEngine free of map library dependency.
 * RIDESHARE-2026-12-05: moved verbatim from app/.../convoy/ConvoyMarkerRenderer.kt (the riding layer's drawing uses it).
 */
data class LatLngPoint(val latitude: Double, val longitude: Double)

/**
 * A colored polyline segment for track rendering via Leaflet.
 * RIDESHARE-2026-12-05: moved verbatim from app/.../convoy/ConvoyMarkerRenderer.kt.
 */
data class TrackSegment(
    val points: List<LatLngPoint>,
    val color: String = "#000000"
)

/**
 * RIDESHARE-2026-12-05 (2.8b RESTART step 2): the riding layer ON THE MAP -- the lead track, the gap-polyline dots and my track.
 * MOVED VERBATIM from app/.../grouptrack/GroupTrackScreen.kt (Task 5.2, GRPMODE2-2026-10-13, POLYLINE-2026-10-20, MYTRACK*-2026-10-18), so
 * Android and the iPad draw the ride with ONE copy. Only the page differs:
 *   webViewRef.value                         -> [page] (null = no page yet: each block waits, as it returned before)
 *   wv.evaluateJavascript(js, callback)      -> [js] (script, optional result callback -- "true" when the page answered true)
 *   System.identityHashCode(wv) in the LEADVIS diagnostic -> dropped (a JVM call; the line keeps its count)
 */
@Composable
fun GtRideLayer(
    page: Any?,
    js: (String, ((String?) -> Unit)?) -> Unit,
    mapReady: Any?,   // RIDEKEY-2026-12-05: a redraw KEY only -- Android's page counter (Int), the iPad's page-present flag
    showLeadTrack: Boolean,
    trackActive: Boolean,
    rawSegments: List<GtConvoyEngine.LeadTrackSegment>,
    leadDots: List<TrackPoint>,
    gpsTrail: List<GtConvoyEngine.LeadTrackSegment>,
) {
    val trackSegments = remember(rawSegments, gpsTrail, showLeadTrack) {
        // GRPMODE2-2026-10-13 (Fred 10-13): the lead track only -- the all-carts overlay and Multicolor are gone. "Show lead track"
        // (Settings, group awareness) hides it.
        val activeSegments = if (showLeadTrack) rawSegments else emptyList()
        activeSegments.map { seg ->
            TrackSegment(
                points = listOf(LatLngPoint(seg.startLat, seg.startLon), LatLngPoint(seg.endLat, seg.endLon)),
                color = seg.color
            )
        }
    }
    LaunchedEffect(trackSegments, mapReady) {
        if (page == null) return@LaunchedEffect
        val parts = trackSegments.map { seg ->
            val s = seg.points.first()
            val e = seg.points.last()
            buildString {
                append("{startLat:")
                append(s.latitude)
                append(",startLon:")
                append(s.longitude)
                append(",endLat:")
                append(e.latitude)
                append(",endLon:")
                append(e.longitude)
                append(",color:'" + seg.color + "'}")
            }
        }
        val json = "[" + parts.joinToString(",") + "]"
        gtLogger("LEADDRAW").i { "LEADVIS-2026-10-20 lead track sent: " + parts.size + " segs" }   // diagnostic (T6 removes)
        js("drawTrack(" + json + ")", null)
    }
    // POLYLINE-2026-10-20: gap-polyline points that fit no line -- orange dots with a black edge, never joined (hidden with the lead track)
    LaunchedEffect(leadDots, mapReady, showLeadTrack) {
        if (page == null) return@LaunchedEffect
        val s = if (showLeadTrack) leadDots.joinToString(",", "[", "]") { "[" + it.lat + "," + it.lon + "]" } else "[]"
        js("if (typeof setLeadDots === 'function') setLeadDots(" + s + ")", null)
    }
    // MYTRACK-2026-10-18 (LEADTRACKBOARD-2026-10-18): my track drawn live behind my cart while REC is on -- the recorder's own points (gpsTrailSegments:
    // 3 s / 5 m; on a tablet without GPS, my radio's fixes). Sent incrementally to ONE polyline in the page; a page reload starts again.
    // MYTRACKGPS-2026-10-18 (Fred 10-18 12:34): my track = the recorder's points (the saved GPX: Android GPS 2-3 s, radio when no Android GPS).
    val myTrackSegs = gpsTrail
    // MYTRACKDRAW-2026-10-18: no mapReady wait (a reused map page never raises it) -- the page is asked; the count advances only when it drew.
    val myTrackSent = remember(mapReady) { intArrayOf(0) }
    LaunchedEffect(myTrackSegs, trackActive, mapReady) {
        if (page == null) return@LaunchedEffect
        if (!trackActive || myTrackSegs.isEmpty()) {
            js("if (typeof myTrackClear === 'function') myTrackClear()", null); myTrackSent[0] = 0; return@LaunchedEffect
        }
        val total = myTrackSegs.size
        val from = if (myTrackSent[0] > total) 0 else myTrackSent[0]
        if (from == total) return@LaunchedEffect
        val pts = ArrayList<String>()
        if (from == 0) pts.add("[" + myTrackSegs[0].startLat + "," + myTrackSegs[0].startLon + "]")
        for (i in from until total) pts.add("[" + myTrackSegs[i].endLat + "," + myTrackSegs[i].endLon + "]")
        val s = "(function(){ if (typeof myTrackAdd !== 'function') return false; " + (if (from == 0) "myTrackClear(); " else "") +
            "myTrackAdd([" + pts.joinToString(",") + "]); return true; })()"
        js(s) { r -> if (r == "true") myTrackSent[0] = total }
    }
}
