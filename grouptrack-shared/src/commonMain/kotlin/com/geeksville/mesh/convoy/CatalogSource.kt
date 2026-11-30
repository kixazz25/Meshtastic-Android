// CATSHARE-2026-11-30: moved from app/.../convoy/ConvoyTrailSourceScreen.kt -- same package, so every reference is unchanged.
// The class is verbatim; the loader reads trail_sources.json through GtOrgJson exactly as it read it through org.json.
package com.geeksville.mesh.convoy

import com.grouptrack.shared.json.GtOrgJson
import com.grouptrack.shared.log.gtLogger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

data class CatalogSource(
    val id: String, val name: String, val agency: String,
    val format: String, val scope: String,
    val boundaryN: Double, val boundaryS: Double,
    val boundaryE: Double, val boundaryW: Double,
    val status: String, val trailCount: Int,
    val fullyImported: Boolean = false,
    val lastImportedAt: String? = null,
    val importedTrailCount: Int = 0,
    val trailheadAsset: String? = null
)

/** The agency catalogue (assets/trail_sources.json) in its DISPLAY shape. [readAsset] = the platform's asset read
 *  (Android: GtAssetsAndroid.text(context, "trail_sources.json")). Empty on any failure, logged -- as before. */
fun loadSourceCatalog(readAsset: () -> String): List<CatalogSource> {
    // org.json getString: the value as text, or JSONException when absent
    fun str(o: JsonObject, k: String): String = GtOrgJson.valueText(o[k]) ?: throw IllegalStateException("JSONObject[\"" + k + "\"] not found.")
    return try {
        val root = GtOrgJson.parse(readAsset()) as? JsonObject ?: throw IllegalStateException("Value cannot be converted to JSONObject")
        val arr = root["sources"] as? JsonArray ?: throw IllegalStateException("JSONObject[\"sources\"] not found.")
        (0 until arr.size).map { i ->
            val s = arr[i] as? JsonObject ?: throw IllegalStateException("JSONArray[" + i + "] is not a JSONObject.")
            val b = s["boundary"] as? JsonObject
            val scan = s["scan"] as? JsonObject
            CatalogSource(
                id = str(s, "id"),
                name = str(s, "name"),
                agency = GtOrgJson.optString(s, "agency", ""),
                format = GtOrgJson.optString(s, "format", "arcgis_geojson"),
                scope = GtOrgJson.optString(s, "scope", ""),
                boundaryN = if (b == null) 0.0 else GtOrgJson.optDouble(b, "n", 0.0),
                boundaryS = if (b == null) 0.0 else GtOrgJson.optDouble(b, "s", 0.0),
                boundaryE = if (b == null) 0.0 else GtOrgJson.optDouble(b, "e", 0.0),
                boundaryW = if (b == null) 0.0 else GtOrgJson.optDouble(b, "w", 0.0),
                status = GtOrgJson.optString(s, "status", "active"),
                trailCount = if (scan == null) 0 else GtOrgJson.optInt(scan, "total_count", 0),
                trailheadAsset = GtOrgJson.valueText(s["trailhead_asset"])   // optString(k, null): null when absent
            )
        }
    } catch (e: Exception) {
        gtLogger("TrailSource").e { "Failed to load catalog: ${e.message}" }
        emptyList()
    }
}
