package com.geeksville.mesh.grouptrack

/**
 * MENUSHARE-2026-12-18 -- THE ONE MENU ACTION TABLE (T1, ONECODE Fred 12-17: "all software should be executing the same code").
 *
 * process id -> what the row does. Android (GroupTrackScreen.kt) and the iPad (GtIosPanels.kt) both build their menu from
 * GtMenuActions.common(js) + the rows still being brought in. Every body below was ALREADY a shared call on both platforms,
 * typed twice; it is now written once. A change to a row is made HERE, once.
 *
 * The one input is the map page: js(String) runs JavaScript on the map (Android's WebView, the iPad's WKWebView) -- a primitive.
 * No other platform value is read here.
 */
object GtMenuActions {
    // MENUSHAREB-2026-12-18: + vm (ConvoyViewModelShared -- shared code on both) and rideImport (the shared launcher)
    fun common(js: (String) -> Unit, vm: com.geeksville.mesh.convoy.ConvoyViewModelShared,
               rideImport: () -> Unit): Map<String, () -> Unit> = mapOf(
        // MENU
        "menu.settings" to { SettingsLauncher.open() },   // SETTINGSHARE-2026-12-02
        "menu.help" to { DocsLauncher.open() },   // LAUNCHSHARE-2026-12-01
        "menu.account" to { com.geeksville.mesh.convoy.ProfileLauncher.open() },   // LAUNCHSHARE-2026-12-01
        // RADIO SETUP
        "group.configure" to { com.geeksville.mesh.convoy.RadioConfigLauncher.open() },   // RADIOSETUP-2026-10-22
        "group.archive" to { com.geeksville.mesh.convoy.ConfigReviewLauncher.open() },   // RADIOSETUP-2026-10-22: saved configs
        // RIDES
        "rides.carts" to { com.geeksville.mesh.convoy.CartPickerLauncher.open() },   // GTRIDES-2026-10-22 / CARTVIEW-2026-12-04
        "rides.ride" to { GtRideStart.begin() },   // RIDESEARCH-2026-10-24: Create a ride, step 1 (Search positions the map)
        "rides.mine" to { com.geeksville.mesh.convoy.RidesLauncher.open() },   // LAUNCHSHARE-2026-12-01
        // ROUTES
        "route.ai" to { GtAiHost.aiLaunch() },   // AIHOST-2026-12-02 (Android's GtRoute.aiLaunch() delegates here)
        // MAP
        "map.queues" to { com.geeksville.mesh.convoy.QueuesLauncher.open() },   // DROIDQLAUNCH-2026-11-25
        "map.dl_settings" to { DlSettingsLauncher.open() },   // DLSETTINGS-2026-11-25
        "map.dl_area" to { GtArea.purpose.value = "download"; js("activateDrawMode()") },   // GTAREA2-2026-10-23
        "map.rm_area" to { GtArea.purpose.value = "remove"; js("activateDrawMode()") },   // GTAREA2-2026-10-23
        "map.rm_feat" to { GtArea.purpose.value = "rmfeat"; js("activateDrawMode()") },   // TRAILCLEAN-2026-11-04
        "map.trails_area" to { GtArea.purpose.value = "import"; js("activateDrawMode()") },   // AREALAUNCH-2026-12-01
        "map.trailsrc" to { GtArea.ready.value = "trailsrc" },   // TRAILCLEAN-2026-11-04
        "map.utahprivate" to { GtUtahPrivate.open.value = true },   // UTAHPRIV-2026-10-24
        "map.imported" to { GtArea.ready.value = "bystate" },   // STATECOUNTS-2026-12-01
        "map.dl_tracks" to { GtArea.ready.value = "tracks" },   // DLTRACKS-2026-11-25
        "map.recipes" to { GtArea.ready.value = "recipes" },   // GTRECIPES-2026-10-23
        "map.trails_state" to { GtArea.ready.value = "state" },   // GTIMPORTS-2026-10-23
        "map.backup" to { GtArea.ready.value = "backup" },   // BACKUPDR-2026-12-01
        "map.export_all" to { GtArea.ready.value = "exportall" },   // EXPORTONE-2026-11-18
        "map.features" to { GtArea.ready.value = "features" },   // SAVEDFEAT-2026-11-18
        "map.gpx" to { GtArea.ready.value = "gpx" },   // GTIMPORTS-2026-10-23
        "map.downloads" to { GtArea.ready.value = "downloads" },   // IMPDL-2026-12-01
        "map.ridertrails" to { GtArea.ready.value = "rider" },   // GTIMPORTS-2026-10-23
        "map.synctracks" to { GtArea.ready.value = "sync" },   // GTSYNC-2026-10-23
        "map.flyover" to { GtArea.ready.value = "radius" },   // GTRADIUS-2026-10-23
        "map.sources" to { GtMapCredits.open.value = true },   // MAPCREDITS-2026-12-02: the credits OpenMapTiles' licence requires
        // MENUSHAREB-2026-12-18 -- brought in from both hosts
        "rides.import" to { rideImport() },   // RIDEIMPORT4-2026-12-01: the shared launch
        "route.manual" to { GtRouteLaunch.manualStart() },   // MANUALSTART-2026-12-02: the one shared launch
        "route.clear" to { RouteClearLauncher.open() },   // ROUTECLEAR2-2026-12-01 (GtRoute.env is installed at start on both)
        // RECIPEOFF-2026-12-18: "route.recipefile" retired -- off the menu (LaunchModules.kt:136); BUILD FROM RECIPE is on the route's own card.
        // INETSHARE-2026-12-18 (T1 step 2): Map > internet switch -- the shared decision, the state in the shared view model, remembered.
        "internet.switch" to {
            GtMapActions.internetSwitch(vm.isOfflineMode.value, GtMapHost.online(), { v -> GtMapActions.setOffline(vm, v) }) { m -> GtRouteLaunch.toast(m) }
        },
        "centre.me" to {   // CENTREME-2026-11-03 (Fred 18:13): "centre on me, period" -- Android's body
            GtFollow.searchHold.value = false   // SEARCHHOLD-2026-11-03: CENTRE ON ME ends the hold
            val me = vm.convoyState.value.nodes.firstOrNull { it.isMyCart && it.latitude != 0.0 && it.longitude != 0.0 }
            val here = if (me != null) Pair(me.latitude, me.longitude)
                else com.geeksville.mesh.convoy.HomeStateImportController.lastFix()?.let { Pair(it[0], it[1]) }   // the device's last fix
            GtMapActions.centreMe(here) { m -> GtRouteLaunch.toast(m) }   // MAPACTIONS-2026-12-02
            // CENTREME-2026-11-22 (Fred 11:59): pressed while RECORDING it also switches to MY CART, so centring and panning then
            // run under my-cart's rules (setHudMode only intercepts GROUP, so MY_CART passes through).
            if (vm.recordingState.value == com.geeksville.mesh.convoy.RecordingState.RECORDING) {
                vm.setAutoPan(true)
                vm.setHudMode(com.geeksville.mesh.convoy.HudMode.MY_CART)
            }
        },
        // MENUSHAREC-2026-12-18 -- brought in from both hosts
        "mode.switch" to {   // MODESWITCH-2026-12-01: the shared rule; ATTACH3-2026-10-22: blocked while recording
            val clock = com.geeksville.mesh.convoy.HomeStateImportController.env().clock
            val rs = com.grouptrack.shared.settings.GtRideSettings(GtMapHost.settings(), com.grouptrack.shared.settings.GtRideSettings.STORE) {
                val d = clock.localNow(); com.grouptrack.shared.text.GtTime.gregorianEpochDay(d.year.toLong(), d.month, d.day) }
            GtModeSwitch.toggle(vm.recordingState.value, rs, apply = { on -> vm.setGroupMode(on) }, say = { m -> GtRouteLaunch.toast(m) })
        },
        "grp.open" to { com.geeksville.mesh.convoy.GrpAwarenessLauncher.open() },   // GRPONEMAP-2026-10-22: off -> the popup, on -> the panel
        // MENUSHARED-2026-12-18 -- brought in from both hosts
        "rides.ride.form" to {   // RIDEFORM2-2026-12-01: the form opens on the map's area
            val v = GtRouteLaunch.vp   // south, west, north, east, zoom -- written by both hosts on every map move
            if (v[0] != 0.0 || v[1] != 0.0 || v[2] != 0.0 || v[3] != 0.0) GtRideStart.openForm(v[0], v[2], v[1], v[3])
            else { GtRideStart.cancel(); RideFormLauncher.open() }   // no frame yet: the form with every route
        },
        // VIEW
        "view.3d" to { GtMapActions.tilt() },   // MAPACTIONS-2026-12-02
        "view.north" to { GtMapActions.north() },   // MAPACTIONS-2026-12-02
        "view.heading" to { GtMapActions.heading() },   // MAPACTIONS-2026-12-02
    )
}
