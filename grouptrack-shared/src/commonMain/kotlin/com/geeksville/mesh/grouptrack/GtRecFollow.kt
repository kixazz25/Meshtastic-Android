package com.geeksville.mesh.grouptrack

// RECFOLLOW-2026-12-06: THE RECORD SCREEN'S CAMERA, MOVED AS IS from GroupTrackScreen.kt so the iPad runs the same -- following while
// recording (ATTACH4 / CENTREME / PLANNOFOLLOW / SEARCHHOLD / LEADVIS / ESTVIEW / GROUPFIT70), the REC-start centre (FT-03) and the fit
// on a view choice (HUDFIT). The rules are unchanged; the caller hands in its values and its page (mapJs). Two substitutions for shared
// code: GtRoute.routeMode -> GtRouteLaunch.routeMode (Android's GtRoute.routeMode IS `get() = GtRouteLaunch.routeMode`), and
// webViewRef.value != null -> pageReady().
// The two pieces of screen state the old code kept as locals (gtLastTouch, gtSearchHold) live here so both platforms' touch, search and
// CENTRE ON ME reach the same ones.

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.geeksville.mesh.convoy.CartPickerLauncher
import com.geeksville.mesh.convoy.ConvoyConfig
import com.geeksville.mesh.convoy.GtConvoyEngine
import com.geeksville.mesh.convoy.GtConvoyNode
import com.geeksville.mesh.convoy.HudMode
import com.geeksville.mesh.convoy.LeadEstimate
import com.geeksville.mesh.convoy.RecordingState
import com.grouptrack.shared.log.gtLogger

object GtFollow {
    /** ATTACH4-2026-10-22: the last touch of the map, epoch ms -- the 15 s re-centre counts from it (was GroupTrackScreen's gtLastTouch). */
    val lastTouchMs = mutableStateOf(0L)
    /** SEARCHHOLD-2026-11-03: a search turned following off AND holds it off until CENTRE ON ME (was GroupTrackScreen's gtSearchHold). */
    val searchHold = mutableStateOf(false)
}

/** The camera while riding. [mapReady] increments each time the map page finishes loading (Android's mapReady). */
@Composable
fun GtRecFollow(
    recordingState: RecordingState,
    autoPan: Boolean,
    setAutoPan: (Boolean) -> Unit,
    hudMode: HudMode,
    selectedNode: GtConvoyNode?,           // CODE RULE 1: null = no cart tapped (the view model's selectedNode)
    convoyState: GtConvoyEngine.ConvoyState,
    myCartId: String,
    showLeadTrack: Boolean,
    leadForPan: List<GtConvoyEngine.LeadTrackSegment>,
    leadEstimate: LeadEstimate.Est?,       // CODE RULE 1: null = the lead is not silent (the view model's leadEstimate)
    mapReady: Int,
    pageReady: () -> Boolean,
    mapJs: (String) -> Unit,
) {
    val gtLastTouch by GtFollow.lastTouchMs
    val gtSearchHold by GtFollow.searchHold
    // PLANNOFOLLOW-2026-11-03 (Fred 18:05): planning a route stops following -- every radio position report re-centred the map on my cart
    //  (NH, z18) while the rider was panning an AI route in Utah
    LaunchedEffect(GtRouteLaunch.routeMode.value) { if (GtRouteLaunch.routeMode.value) setAutoPan(false) }
    // CENTREME-2026-11-03 (Fred 18:13): following belongs to a recording -- when it is not recording, following is off
    LaunchedEffect(recordingState) { if (recordingState != RecordingState.RECORDING && recordingState != RecordingState.PAUSED) setAutoPan(false) }
    // SEARCHHOLD-2026-11-03 (Fred 18:10 "if we execute a search, centre on me has to be turned off"): a search turns following off AND
    //  holds it off -- the 15 s re-centre while recording does not bring it back; only CENTRE ON ME does.
    // ATTACH4-2026-10-22 (Fred 12:55): CENTRE ON ME re-centres on its own while recording -- 15 s after the last touch of the map.
    LaunchedEffect(autoPan, gtLastTouch, recordingState, gtSearchHold) {
        if (autoPan || gtSearchHold || recordingState != RecordingState.RECORDING) return@LaunchedEffect
        kotlinx.coroutines.delay(15_000)
        setAutoPan(true)
    }

    // FT-03 BOUNCE FIX: when recording starts, immediately center on user's cart
    // Eliminates the 1-3 second gap between RECORD press and next tick painting the cart
    LaunchedEffect(recordingState) {
        if (recordingState == RecordingState.RECORDING) {
            CartPickerLauncher.close()   // CARTLIST2-2026-09-28 (Fred): the ride has started
            if (!pageReady()) return@LaunchedEffect
            val myCart = convoyState.nodes.firstOrNull { it.nodeId == myCartId }
            myCart?.let {
                if (it.latitude != 0.0 && it.longitude != 0.0) {
                    mapJs("setView(${it.latitude}, ${it.longitude}, ${ConvoyConfig.MAP_CART_ZOOM})")
                }
            }
        }
    }

    // LEADVIS-2026-10-20 (Fred 10-20): the GROUP view frames the lead track too -- refit as it grows (only while auto-pan is on).
    LaunchedEffect(hudMode, selectedNode, mapReady, autoPan, if (autoPan) convoyState else null, if (autoPan && showLeadTrack) leadForPan else null,
            if (autoPan) leadEstimate else null) {   // ESTVIEW-2026-10-20: + the silent lead's estimate
        if (!pageReady()) return@LaunchedEffect
        if (!autoPan) return@LaunchedEffect
        if (GtRouteLaunch.routeMode.value) return@LaunchedEffect   // PLANNOFOLLOW-2026-11-03: planning is not following
        if (recordingState != RecordingState.RECORDING) return@LaunchedEffect   // CENTREME-2026-11-03: only a recording drives the view
        val nodes = convoyState.nodes
        when (hudMode) {
            HudMode.MY_CART -> {
                val myCart = nodes.firstOrNull { it.isMyCart }
                myCart?.let {
                    mapJs("setView(${it.latitude}, ${it.longitude}, ${ConvoyConfig.MAP_CART_ZOOM})")
                }
            }
            HudMode.NODE -> {
                selectedNode?.let {
                    mapJs("setView(${it.latitude}, ${it.longitude}, ${ConvoyConfig.MAP_CART_ZOOM})")
                }
            }
            else -> {
                // GROUP / COLLAPSED — fit all nodes with valid GPS only
                val validNodes = nodes.filter { it.latitude != 0.0 && it.longitude != 0.0 }
                // LEADVIS-2026-10-20: + the lead track's corners (its bounding box), so the whole route stays in view
                val lead = if (showLeadTrack) leadForPan else emptyList()
                val latL = ArrayList<Double>(); val lonL = ArrayList<Double>()
                validNodes.forEach { latL.add(it.latitude); lonL.add(it.longitude) }
                if (lead.isNotEmpty()) {
                    val la = lead.flatMap { listOf(it.startLat, it.endLat) }; val lo = lead.flatMap { listOf(it.startLon, it.endLon) }
                    latL.add(la.min()); lonL.add(lo.min()); latL.add(la.max()); lonL.add(lo.max())
                }
                // ESTVIEW-2026-10-20 (Fred 13:20): the silent lead's ESTIMATE is in the frame too -- it moves along the route off the last known spot
                leadEstimate?.let { latL.add(it.lat); lonL.add(it.lon) }
                if (latL.isNotEmpty()) {
                    val lats = latL.joinToString(",")
                    val lons = lonL.joinToString(",")
                    mapJs("fitBounds([$lats], [$lons], 0, 0.15)")   // GROUPFIT70-2026-11-20 (Fred 10:52): the middle 70% -- 15% clear at each end so the trail ahead shows (was 0.1 / 80%, GROUPFIT-2026-10-26)
                }
            }
        }
    }

    // HUDFIT-2026-11-03 (Fred 18:14 "fit fix for each selection"): choosing a view FITS once, recording or not -- MY CART: my cart;
    //  a tapped cart: that cart; GROUP: every cart with a position. (Following -- refitting as they move -- is the recording's job.)
    //  Not at start: the first value of the view is not a selection.
    var gtHudFitArmed by remember { mutableStateOf(false) }
    LaunchedEffect(hudMode, selectedNode?.nodeId) {
        if (!gtHudFitArmed) { gtHudFitArmed = true; return@LaunchedEffect }
        if (!pageReady()) return@LaunchedEffect
        val nodes = convoyState.nodes.filter { it.latitude != 0.0 && it.longitude != 0.0 }
        when (hudMode) {
            HudMode.MY_CART -> nodes.firstOrNull { it.isMyCart }?.let { mapJs("setView(${it.latitude}, ${it.longitude}, ${ConvoyConfig.MAP_CART_ZOOM})") }
            HudMode.NODE -> selectedNode?.let { if (it.latitude != 0.0) mapJs("setView(${it.latitude}, ${it.longitude}, ${ConvoyConfig.MAP_CART_ZOOM})") }
            HudMode.GROUP -> if (nodes.isNotEmpty()) mapJs("fitBounds([" + nodes.joinToString(",") { "${it.latitude}" } + "], [" + nodes.joinToString(",") { "${it.longitude}" } + "], 0, 0.15)")
            else -> {}
        }
        gtLogger("ConvoyMap").i { "HUDFIT $hudMode -> fitted (${nodes.size} cart(s) with a position)" }
    }
}
