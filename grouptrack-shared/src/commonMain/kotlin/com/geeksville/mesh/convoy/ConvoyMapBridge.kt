package com.geeksville.mesh.convoy

// MAPBRIDGE-2026-12-05 (step 4b of the GroupTrackScreen move): the calls the map page (vecmap_main.html) makes into the app as
// window.Android.<name>(...). The SAME methods, names and parameters GroupTrackScreen's two bridge objects (reused page and
// fresh page) always had -- their bodies are unchanged; only "object : Any()" became "object : ConvoyMapBridge".
//   Android: ConvoyMapBridgeJs (app) carries the @JavascriptInterface annotations and hands each call to this object.
//   iPad: GtVecMap's SHIM posts every window.Android.x(...) as "name\u0001[args]" -- step 5 dispatches it to the same object.
// Both bridge objects implement every method now, so a method can no longer be on one object and missing from the other
// (the failure the comments in GroupTrackScreen record: RIDEROUTETAP, TRACKTAPANNO, WPTTAP, STYLEONREADY).
interface ConvoyMapBridge {
    fun onMapTap(lat: Double, lon: Double)
    fun onProximityTap(lat: Double, lon: Double)
    fun onMapLongPress(lat: Double, lon: Double)
    fun onBearing(b: Double)
    fun onViewportChanged(north: Double, south: Double, east: Double, west: Double, zoom: Double)
    fun onMarkerTapped(nodeId: String)
    fun onAreaSelected(north: Double, south: Double, east: Double, west: Double)
    // Only the fresh-page object ever had this one (the reused page had no onMapBoundsReady); the empty default keeps the
    // reused object as it was -- the page's call there now lands on nothing instead of a missing method.
    fun onMapBoundsReady(north: Double, south: Double, east: Double, west: Double) {}
    fun onRouteModeOffRequested()
    fun onRouteTap(id: String)
    fun onMapReady(n: Double, s: Double, e: Double, w: Double)
    fun onWaypointTap(id: String)
    fun onTrailTap(id: String)
    fun onTrackTap(id: String)
}
