package com.geeksville.mesh.grouptrack

import com.grouptrack.shared.settings.GtConfig

/** VIEWHOUSE-2026-10-30 (Fred 14:02): the two view buttons -- 3D (tilt, terrain once the elevation source exists) and map orientation
 *  (north up / my direction of travel). Session state; the page does the drawing.
 *  MAPACTIONS-2026-12-02: moved from app/.../MapEngine.kt to shared code -- the iPad held its own two copies (GtIosPanels tilt/headingUp). */
object GtMapView {
    val tilt = androidx.compose.runtime.mutableStateOf(false)
    val headingUp = androidx.compose.runtime.mutableStateOf(false)
    val bearing = androidx.compose.runtime.mutableStateOf(0f)   // VECCOMPASS-2026-10-30: the map's bearing (degrees, from the page)
}

/**
 * MAPACTIONS-2026-12-02 (Fred 13:46-13:49): view.3d, view.north, view.heading, centre.me and internet.switch -- ONE copy, Android's
 * (GroupTrackScreen's action list). The iPad's were transcriptions of the same lines.
 *
 * The page is reached through the EXISTING GtRouteLaunch.js (Fred 13:49 "yes"): both hosts install it whenever the map is up
 * (Android GroupTrackScreen's map body; iPad GtIosPanels). Despite the name it is simply "run this on the map page".
 * The host hands over VALUES only: where I am, whether the internet is there, its own offline switch, and how it tells the rider.
 */
object GtMapActions {
    private fun js(s: String) = GtRouteLaunch.js(s)

    fun tilt() {
        GtMapView.tilt.value = !GtMapView.tilt.value
        js("try{if(window.gtSet3D)gtSet3D(" + GtMapView.tilt.value + ")}catch(e){}")
    }

    /** VECCOMPASS-2026-10-30: the compass tap -- north up (My dir off if it was on). */
    fun north() {
        if (GtMapView.headingUp.value) {
            GtMapView.headingUp.value = false
            js("try{if(window.gtSetHeadingUp)gtSetHeadingUp(false)}catch(e){}")
        } else js("try{if(window.gtNorthUp)gtNorthUp()}catch(e){}")
    }

    fun heading() {
        GtMapView.headingUp.value = !GtMapView.headingUp.value
        js("try{if(window.gtSetHeadingUp)gtSetHeadingUp(" + GtMapView.headingUp.value + ")}catch(e){}")
    }

    /** CENTREME-2026-11-03 (Fred 18:13): "centre on me, period". [here]: CODE RULE 1 -- null = no position yet, a real state the
     *  host cannot avoid (no fix). The follow-while-recording step stays with the host (Fred 13:46). */
    fun centreMe(here: Pair<Double, Double>?, say: (String) -> Unit) {
        if (here != null) js("setView(" + here.first + ", " + here.second + ", " + GtConfig.MAP_CART_ZOOM + ")")
        else say("No position yet")
    }

    /** ATTACH3-2026-10-22: the old LOCAL / NET toggle. MAPS only -- stored tiles instead of the internet. The third branch tells
     *  the rider the state and that it cannot change, in Android's words. */
    fun internetSwitch(offline: Boolean, online: Boolean, setOffline: (Boolean) -> Unit, say: (String) -> Unit) {
        if (offline) setOffline(false)
        else if (online) setOffline(true)
        else say("No internet \u2014 the map is using downloaded maps.")
    }

    /** INETSHARE-2026-12-18: the rider's "stored maps only" choice -- held by the SHARED view model (offline mode + local tiles, kept
     *  together: PERSISTVIEW-2026-10-23) and remembered by the ride map. Both hosts' tile servers follow vm.isOfflineMode. */
    fun setOffline(vm: com.geeksville.mesh.convoy.ConvoyViewModelShared, goOffline: Boolean) {
        vm.setOfflineMode(goOffline)
        vm.setLocalTiles(goOffline)
        val k = com.geeksville.mesh.convoy.MapStateStore.rideKey()
        com.geeksville.mesh.convoy.MapStateStore.saveView(k, com.geeksville.mesh.convoy.MapStateStore.readView(k).mapType, goOffline)
    }

    /** INETSHARE-2026-12-18: at map start -- no internet, or the remembered choice -> stored maps only (Android's map-load rule). */
    fun startOffline(vm: com.geeksville.mesh.convoy.ConvoyViewModelShared, online: Boolean) {
        if (!online || com.geeksville.mesh.convoy.MapStateStore.readView(com.geeksville.mesh.convoy.MapStateStore.rideKey()).offline) {
            vm.setLocalTiles(true); vm.setOfflineMode(true)
        }
    }
}
