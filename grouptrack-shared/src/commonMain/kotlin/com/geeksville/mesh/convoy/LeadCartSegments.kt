package com.geeksville.mesh.convoy

import com.grouptrack.shared.track.LeadCartProcess

/** LEADSEGS-2026-12-05: MOVED VERBATIM from app/.../convoy/LeadCartSegments.kt -- GtConvoyEngine.LeadTrackSegment is shared now, and the
 *  shared riding layer (GtRide) draws the lead line on both platforms (SEAMRULE-2026-11-19's Android-only reason no longer holds).
 *  LeadCartProcess.drawnLine() hands over the trimmed lead line (TRIM-2026-10-20) and this builds what the map draws.
 *  Was LeadCartProcess.segments(). BLUETRACKS-2026-10-20: bright blue, solid (was orange -- hard to see on red rock). */
fun LeadCartProcess.segments(): List<GtConvoyEngine.LeadTrackSegment> {
    val l = drawnLine()
    val lead = leadId()
    val out = ArrayList<GtConvoyEngine.LeadTrackSegment>()
    for (i in 1 until l.size) out.add(GtConvoyEngine.LeadTrackSegment(
        startLat = l[i - 1].lat, startLon = l[i - 1].lon, endLat = l[i].lat, endLon = l[i].lon, color = "#1E88FF", nodeId = lead))
    return out
}
