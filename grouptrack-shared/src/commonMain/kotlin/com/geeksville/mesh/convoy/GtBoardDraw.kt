package com.geeksville.mesh.convoy

/**
 * BOARDA3-2026-12-03 -- THE CARTS ON THE MAP, shared code (BOARDFIRST step A3, Fred 12-03 17:45).
 *
 * MOVED VERBATIM from GroupTrackScreen.kt's "Push node markers" effect (the clearMarkers / addMarker / setLastHeard /
 * gtMyHeading / clearLastHeard calls into the map page). The only changes a move forces, each a value the platform hands in:
 *   wv.evaluateJavascript(c, null)            -> js(c)      (Android: its WebView; iPad: its WKWebView)
 *   gtLogger("LEADEST").i { .. }              -> log(..)
 *   "%02d".format(n)                          -> n.toString().padStart(2, '0')   (String.format is JVM-only; same text)
 *   LeadEstimate.Est (app)                    -> GtLeadMark (the six values the drawing reads)
 * No new service, no new rule: the page functions are the ones both platforms' map page already has.
 */
class GtLeadMark(val leadId: String, val lat: Double, val lon: Double, val lastLat: Double, val lastLon: Double, val silentMs: Long)

object GtBoardDraw {
    /** The cart's label: callsign (or the last 4 of its id) and its ride role -- TICKDATA-2026-09-28 (Fred). */
    fun label(node: GtConvoyNode): String =
        node.callsign.ifEmpty { node.nodeId.takeLast(4) } +
            (if (node.rideRole.isBlank()) "" else " · " + when (node.rideRole) {
                "leader" -> "Leader"; "middle" -> "Middle"; "tail_gunner" -> "Tail gunner"; else -> "Rider" })

    /**
     * Draws every cart with a position on the map page.
     * CODE RULE 1: [est] null = the lead is not silent (no estimate showing) -- LeadEstimate's own documented meaning, carried through.
     */
    fun draw(nodes: List<GtConvoyNode>, offTrackIds: Set<String>, est: GtLeadMark?, js: (String) -> Unit, log: (String) -> Unit) {
        val validNodes = nodes.filter { it.latitude != 0.0 && it.longitude != 0.0 }
        js("clearMarkers()")
        validNodes.forEach { node ->
            val color = node.markerColor
            val label = label(node)
            val isMine = node.isMyCart
            val isOffTrack = offTrackIds.contains(node.nodeId)
            // LEADEST-2026-10-20: the SILENT lead -> drawn at its estimate, blinking, "est. m:ss"; a grey dot where it was last heard
            val e = est?.takeIf { it.leadId == node.nodeId }
            if (e != null) {
                val ss = e.silentMs / 1000
                val estLabel = label + " · est. " + (ss / 60) + ":" + (ss % 60).toString().padStart(2, '0')
                js("addMarker('${node.nodeId}', ${e.lat}, ${e.lon}, '$color', '$estLabel', $isMine, $isOffTrack, true)")
                if (ss % 15 == 0L) log("ESTVIEW-2026-10-20 screen: drew " + node.nodeId + " at " + e.lat + "," + e.lon + " (est. " + ss + " s)")   // diagnostic
                js("setLastHeard(${e.lastLat}, ${e.lastLon})")
            } else js("addMarker('${node.nodeId}', ${node.latitude}, ${node.longitude}, '$color', '$label', $isMine, $isOffTrack)")
            // VECHEADING-2026-10-30: my course + speed to the page every tick (heading-up on the vector map; the satellite page ignores it)
            if (isMine) js("if(window.gtMyHeading)gtMyHeading(${node.heading_deg}, ${node.speed_mph})")
        }
        if (est == null) js("if (typeof clearLastHeard === 'function') clearLastHeard()")
    }
}
