package com.geeksville.mesh.convoy

import kotlin.concurrent.Volatile   // CONFIGSHARE-2026-12-05
import kotlin.jvm.JvmField   // CONFIGSHARE-2026-12-05

/** CONFIGSHARE-2026-12-05 (Fred 12-05 19:31 "share the process code from a common source"): MOVED AS IS from app/.../convoy/ConvoyConfig.kt.
 *  Every value is unchanged. Three members read Android's own stores (the tile folder in Android storage, the map sources in
 *  MapSourceManager) and stay Android's, under the same names, as extension properties in app/.../convoy/ConvoyConfigAndroid.kt --
 *  every caller reads ConvoyConfig.TILE_DIR / TILE_SOURCES / ACTIVE_TILE_SOURCE exactly as before. */
object ConvoyConfig {
    // Three-state display: 0=OFF, 1=ON, 2=SELECTED
    @Volatile var trailDisplayState: Int = 1  // ON by default
    @Volatile var trackDisplayState: Int = 0
    @Volatile var waypointDisplayState: Int = 0
    @Volatile var routeDisplayState: Int = 0
    @Volatile var trailChecked: Set<String>? = null
    @Volatile var trackChecked: Set<String>? = null
    @Volatile var waypointChecked: Set<String>? = null
    @Volatile var routeChecked: Set<String>? = null

    const val MAP_DEFAULT_ZOOM = com.grouptrack.shared.settings.GtConfig.MAP_DEFAULT_ZOOM   // SWITCH17G2B1-2026-11-12 -- was: 18.0
    // TILE_SOURCES — reads from MapSourceManager (map_sources.json)
    // No hardcoded URLs. Single source of truth.
    // CONFIGSHARE-2026-12-05: TILE_SOURCES stays Android's (it reads Android's own store) -- app/.../convoy/ConvoyConfigAndroid.kt, the same name
    // CONFIGSHARE-2026-12-05: ACTIVE_TILE_SOURCE stays Android's (it reads Android's own store) -- app/.../convoy/ConvoyConfigAndroid.kt, the same name
    // ESRI_LABELS_URL / ESRI_TRANSPORT_URL removed.
    // Overlay URLs now come from MapSourceManager.getOverlayLayers().
    // HTMLVER-2026-08-13B: what the bundled map HTML reported when it last loaded.
    // Written by whichever map screen loaded most recently, displayed in
    // settings. "not reported" means no map has been opened yet this session,
    // or the HTML predates the version marker - which is itself the answer.
    @JvmField var MAP_HTML_VERSION: String = "not reported"
    const val LOCAL_TILE_BASE = com.grouptrack.shared.settings.GtConfig.LOCAL_TILE_BASE   // SWITCH17G2B1-2026-11-12 -- was: "convoy://tiles/"

    // Tile storage. <tileRoot>/maps/tiles/{source}/{z}/{x}/{y}.png
    //
    // TILEROOT-2026-09-11, CORRECTED 2026-11-16: this comment used to say the MBTiles store
    // STAYS IN PUBLIC STORAGE through release 1, and to treat tileRoot() as deliberately
    // different from root(). BOTH STATEMENTS ARE NOW FALSE, and the stale version cost a
    // re-derivation on 11-16 (Fred: "fix it so we do not get mislead again"):
    //
    //   * ALL TILES ARE APP-INTERNAL. Public tile storage required All Files Access, which
    //     Google REJECTED -- appeal rejected 09-11. The move was forced by Play compliance,
    //     not chosen, so there is nothing here left to decide or defer to a "release 2".
    //   * tileRoot() IS root(). GroupTrackStorage.tileRoot()'s body is identical to root()'s:
    //     internalRoot() when useInternal (the default), publicRoot() otherwise. Shared
    //     GtStorage.tileRoot() = base.root() is therefore correct, not a divergence.
    //
    // WHAT WAS LOST WITH IT, so nobody offers it as a feature again: a rider could once back a
    // public map store up to an SD card and restore it to a replacement device. An app-private
    // directory is not reachable that way, so that route is gone and is not coming back. Device
    // recovery is the device's own migration, with the backup email as the emergency seed --
    // there is no application-specific tile recovery.
    //
    // ⚠ internalBase() is getExternalFilesDir(null), which Android DELETES ON UNINSTALL. The old
    // header's "survives app reinstall/rename" was true only of public storage and is false now;
    // uninstalling Droid 2 on 11-11 lost its data and needed a restore from backup files.
    // CONFIGSHARE-2026-12-05: TILE_DIR stays Android's (it reads Android's own store) -- app/.../convoy/ConvoyConfigAndroid.kt, the same name

    // LASTPATHS-2026-09-12: ⛔ migrateTiles() DELETED. It moved tiles
    // from getExternalFilesDir()/tiles to TILE_DIR -- app-private OUT to
    // shared storage -- which was correct before MBTiles, when tiles were
    // moved out for persistence. ⚠ Storage is now going the other way, so
    // once tileRoot() resolves internal its source and destination would be
    // the SAME directory: it would rename each source onto itself and then
    // delete the parent if the listing came back empty.
    // ⚠ Its guard was a SharedPreferences flag while the data it guarded
    // lived in shared storage -- a guard and its subject with different
    // lifetimes, which is the shape of the 08-16 reinstall wipe.
    // ⭐ Deleted rather than disabled: dead code that looks live survives
    // because nobody is sure about it.
    const val MAP_GROUP_ZOOM_PADDING = com.grouptrack.shared.settings.GtConfig.MAP_GROUP_ZOOM_PADDING   // SWITCH17G2B1-2026-11-12 -- was: 1.4f
    const val MAP_CART_ZOOM = com.grouptrack.shared.settings.GtConfig.MAP_CART_ZOOM   // SWITCH17G2B1-2026-11-12 -- was: 18.0
    const val MAP_MIN_ZOOM = com.grouptrack.shared.settings.GtConfig.MAP_MIN_ZOOM   // SWITCH17G2B1-2026-11-12 -- was: 16.0
    /** Show downloaded tile overlay on map open — OFF bypasses z18 scan */
    var SHOW_DOWNLOADED_ON_OPEN = false
    const val BLINK_LOST_MS = com.grouptrack.shared.settings.GtConfig.BLINK_LOST_MS   // SWITCH17G2B1-2026-11-12 -- was: 3000L
    const val BLINK_DROP_MS = com.grouptrack.shared.settings.GtConfig.BLINK_DROP_MS   // SWITCH17G2B1-2026-11-12 -- was: 150L
    const val MARKER_SIZE_LARGE_DP = com.grouptrack.shared.settings.GtConfig.MARKER_SIZE_LARGE_DP   // SWITCH17G2B1-2026-11-12 -- was: 24
    const val MARKER_SIZE_MEDIUM_DP = com.grouptrack.shared.settings.GtConfig.MARKER_SIZE_MEDIUM_DP   // SWITCH17G2B1-2026-11-12 -- was: 16
    var SIGNAL_DROP_MINUTES = 2f
    var LOST_MINUTES = 5f   // GRPDEFAULTS-2026-11-22: was 10f. Overwritten at start from the store
                            // (ConvoyViewModel:559); corrected so the literal is not a lie.
    var OFF_TRACK_MILES = 0.028f  // 150 feet
    const val API_BASE_URL = com.grouptrack.shared.settings.GtConfig.API_BASE_URL   // SWITCH17G2B1-2026-11-12 -- was: "https://grouptrack.org/convoy_api.php/"  // V3.0 backend
    /* V3-REFRESH (RETIRE26-2026-10-08, Fred): V3 PICK-UP PLANNING -- these legacy items MUST be addressed before
     * this flag is turned on. The V3 screens are a reference to the old code, to be refreshed to the 2.7 functions:
     *  - Create Ride / Ride Detail / Profile / Dashboard "Apply Master / Ride Config to Radio" and Field Radio
     *    "APPLY MASTER CONFIG" + "VERIFY CONFIG": temporarily open GRP Awareness; refresh to the 2.7 configurator /
     *    check-in apply + verify (comm module API at 2.7b).
     *  - Field Radio "APPLY RIDE CONFIG" (disabled) and Dashboard "Download Ride Details to Device": define on 2.7.
     *  - "Restore Config from Archive": opens Saved configs (ConfigReviewScreen); no whole-image restore.
     *  - GroupTrackBottomNav RADIO menu (GroupTrackTheme.kt) and the dev long-press menu: review against 2.7.
     *  - The retired 2.6 chain (checklist field arrays, apply rules, WorkingConfig verify) is reference only:
     *    docs/reference/retired_2.6_radio_apply/. Nothing there compiles or may be re-wired as-is. */
    const val V3_FEATURES_ENABLED = com.grouptrack.shared.settings.GtConfig.V3_FEATURES_ENABLED   // SWITCH17G2B1-2026-11-12 -- was: false
    const val PAYWALL_ENABLED = com.grouptrack.shared.settings.GtConfig.PAYWALL_ENABLED   // SWITCH17G2B1-2026-11-12 -- was: false              // Flip to true when growth warrants paywall                  // Flip to true to expose V3 to testers
    const val IS_STANDALONE_BUILD = com.grouptrack.shared.settings.GtConfig.IS_STANDALONE_BUILD   // SWITCH17G2B1-2026-11-12 -- was: true  // true = beta APK, false = Google Play build
    var TRACK_EXPORT_FORMAT: String get() = ConvoyRecorder.TRACK_EXPORT_FORMAT; set(x) { ConvoyRecorder.TRACK_EXPORT_FORMAT = x }   // RECORDERSHARE-2026-12-05: the one copy is the recorder's, "GPX" as before. GPX = default (Garmin/Strava/AllTrails), KML = Google Earth/route donation
    var DOWNLOAD_ZOOM = 18
    var SEARCH_FLY_ZOOM = 10
    // ZOOMFLOOR-2026-08-11E: floor lowered from the old value so a rider who
    // zooms out offline still has a basemap. Below the floor NOTHING is
    // downloaded, so the map goes blank -- tracks and trails still draw
    // as vectors, but the imagery is absent and that reads as broken.
    //
    // It costs almost nothing. For a 42-mile corridor the low levels are
    // on the order of 5-8 tiles in total, against 11,163 for the range
    // above them -- a z10 tile already covers 31 km, and each level down
    // roughly halves the count until it bottoms out at one.
    //
    // A corridor is not a corridor at these zooms and that is fine: one
    // z4 tile is ~2,500 km across, so it covers most of the western US.
    // A continental view for a single tile.
    const val DOWNLOAD_ZOOM_MIN = com.grouptrack.shared.settings.GtConfig.DOWNLOAD_ZOOM_MIN   // SWITCH17G2B1-2026-11-12 -- was: 4
    var TRACK_MULTICOLOR = true
}
