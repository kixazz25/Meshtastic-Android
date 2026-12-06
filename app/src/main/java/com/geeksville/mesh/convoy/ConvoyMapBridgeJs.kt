package com.geeksville.mesh.convoy

import android.webkit.JavascriptInterface

// MAPBRIDGE-2026-12-05 (step 4b): Android's half of the map page bridge -- the WebView's "Android" object. Each method is the
// @JavascriptInterface the page calls; it hands the call, unchanged, to the shared ConvoyMapBridge (GroupTrackScreen's bridge
// objects). A device primitive only: no rules here.
class ConvoyMapBridgeJs(private val b: ConvoyMapBridge) {
    @JavascriptInterface fun onMapTap(lat: Double, lon: Double) = b.onMapTap(lat, lon)
    @JavascriptInterface fun onProximityTap(lat: Double, lon: Double) = b.onProximityTap(lat, lon)
    @JavascriptInterface fun onMapLongPress(lat: Double, lon: Double) = b.onMapLongPress(lat, lon)
    @JavascriptInterface fun onBearing(v: Double) = b.onBearing(v)
    @JavascriptInterface fun onViewportChanged(north: Double, south: Double, east: Double, west: Double, zoom: Double) = b.onViewportChanged(north, south, east, west, zoom)
    @JavascriptInterface fun onMarkerTapped(nodeId: String) = b.onMarkerTapped(nodeId)
    @JavascriptInterface fun onAreaSelected(north: Double, south: Double, east: Double, west: Double) = b.onAreaSelected(north, south, east, west)
    @JavascriptInterface fun onMapBoundsReady(north: Double, south: Double, east: Double, west: Double) = b.onMapBoundsReady(north, south, east, west)
    @JavascriptInterface fun onRouteModeOffRequested() = b.onRouteModeOffRequested()
    @JavascriptInterface fun onRouteTap(id: String) = b.onRouteTap(id)
    @JavascriptInterface fun onMapReady(n: Double, s: Double, e: Double, w: Double) = b.onMapReady(n, s, e, w)
    @JavascriptInterface fun onWaypointTap(id: String) = b.onWaypointTap(id)
    @JavascriptInterface fun onTrailTap(id: String) = b.onTrailTap(id)
    @JavascriptInterface fun onTrackTap(id: String) = b.onTrackTap(id)
}
