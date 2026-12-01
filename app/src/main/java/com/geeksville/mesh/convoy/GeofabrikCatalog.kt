// SEAM2ASSETS-2026-11-16: assets.open -> the shared asset socket
package com.geeksville.mesh.convoy

import android.content.Context
import com.grouptrack.shared.log.gtLogger
import com.geeksville.mesh.grouptrack.GtAssetsAndroid

/**
 * GeofabrikCatalog — loads the shipped geofabrik_states.json asset
 * and provides state lookup by GPS coordinates.
 *
 * USAGE:
 *   val states = GeofabrikCatalog.load(context)
 *   val detected = GeofabrikCatalog.findByLocation(states, lat, lon)
 *   // detected?.name == "Utah", detected?.gpkgUrl == "https://..."
 *
 * The asset is a JSON file with a "states" array, each entry:
 *   { "name", "slug", "bbox": [west, south, east, north], "gpkg_url",
 *     "pbf_url", ... }
 *
 * PBFURL-2026-08-30: BOTH urls are required. The GeoPackage carries geometry
 * cleanly; the PBF carries the access tags (ohv, motor_vehicle, access,
 * 4wd_only) that Geofabrik's shapefile-derived GeoPackage drops entirely.
 * The import needs both and joins them on osm_id.
 *
 * California is split into "California North" and "California South".
 * When the user picks "California" from the picker, both entries
 * should be processed.
 */

private const val TAG = "GeofabrikCatalog"
private val log = gtLogger(TAG)   // GTLOGKERMIT-2026-11-16: android.util.Log(TAG, ..) -- same tag, so the logs read as 2.7e's
private const val ASSET_FILE = "geofabrik_states.json"

// BODIES-2026-11-19: the GeofabrikState data class moved to grouptrack-shared commonMain,
// same package, so every reference here and elsewhere is unchanged. Only load() is platform-bound.

// GEOCATSHARE-2026-11-30: the object and its pure members moved to grouptrack-shared commonMain (GeofabrikStates.kt), same
// package. What stays here is what needs Android: the asset read and the location lookup, as extensions on
// the same object, so GeofabrikCatalog.load(context) / .detectHomeState(context) resolve unchanged.

/** Load states from the shipped JSON asset (GtAssetsAndroid). Cached by the shared load. */
fun GeofabrikCatalog.load(context: Context): List<GeofabrikState> = load { GtAssetsAndroid.text(context, ASSET_FILE) }

// PICKERSEAMS-2026-12-01: detectHomeState's RULE moved to shared GeofabrikStates.kt; its primitives are HomeStateImportController.lastFix / .geocoder.
