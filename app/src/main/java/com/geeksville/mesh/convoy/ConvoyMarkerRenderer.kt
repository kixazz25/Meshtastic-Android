package com.geeksville.mesh.convoy

import android.content.Context

/**
 * ConvoyMarkerRenderer
 *
 * Marker rendering is handled via WebView + Leaflet.js (convoy_map.html).
 * This class is retained only as the bridge for node tap callbacks from
 * JavaScript back into the ViewModel.
 */
class ConvoyMarkerRenderer(
    private val context: Context,
    val onNodeTapped: (GtConvoyNode) -> Unit = {}
)

// RIDESHARE-2026-12-05: LatLngPoint and TrackSegment moved verbatim to shared code (GtRideLayer.kt, same package) -- the riding layer draws with them.
