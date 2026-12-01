package com.geeksville.mesh.convoy

import com.grouptrack.shared.log.gtLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * GEOSTATES-2026-11-19: the geofabrik_states.json PARSE, in shared code.
 *
 * GeofabrikCatalog.load(context) stays in app/ because it reads an ANDROID asset. The parse itself
 * is pure, so it lives here and both platforms use it -- the same split as every other seam in the
 * A-I port: the engine is shared, acquiring the bytes is the platform's job.
 *
 * ⚠ ALL-OR-NOTHING, ON PURPOSE. getValue()/content THROW on a missing field, and the catch below
 * returns an EMPTY list -- so one malformed row fails the whole catalogue, exactly as Android does
 * (its org.json getString() throws into the same kind of catch). PBFURL-2026-08-30 is why:
 * "a row that cannot say where its PBF is should fail at catalogue load, not at download time on a
 * rider's phone in a state nobody tested." Skipping bad rows would be a REPAIR, and the standing
 * rule for this port is transcribe, do not repair.
 *
 * An empty list is a LEGITIMATE value (CODE RULE 1): the search then runs unbounded, which is what
 * Android does when the map sits outside every state outline.
 */
fun parseGeofabrikStates(json: String): List<GeofabrikState> = try {
    Json.parseToJsonElement(json).jsonObject.getValue("states").jsonArray.map { el ->
        val o = el.jsonObject
        val bb = o.getValue("bbox").jsonArray
        GeofabrikState(
            name = o.getValue("name").jsonPrimitive.content,
            slug = o.getValue("slug").jsonPrimitive.content,
            // the catalogue stores bbox as [west, south, east, north] -- GeofabrikCatalog.kt:61-64
            bboxWest = bb[0].jsonPrimitive.double,
            bboxSouth = bb[1].jsonPrimitive.double,
            bboxEast = bb[2].jsonPrimitive.double,
            bboxNorth = bb[3].jsonPrimitive.double,
            gpkgUrl = o.getValue("gpkg_url").jsonPrimitive.content,
            pbfUrl = o.getValue("pbf_url").jsonPrimitive.content,
            // FETCHFIRST-2026-11-02: "" = this row has no PAD-US file, as optString(..., "") gives.
            landCode = o["land_code"]?.jsonPrimitive?.contentOrNull ?: "",
            landUrl = o["land_url"]?.jsonPrimitive?.contentOrNull ?: "",
            description = o["description"]?.jsonPrimitive?.contentOrNull,
            parentState = o["parent_state"]?.jsonPrimitive?.contentOrNull,
        )
    }
} catch (e: Throwable) {
    gtLogger("GeofabrikStates").e(e) { "GEOSTATES-2026-11-19: catalogue parse failed -- no states" }
    emptyList()
}

// GEOCATSHARE-2026-11-30: GeofabrikCatalog moved here from app/ -- same package, so every call site is unchanged.
// Android keeps load(context) and detectHomeState(context) as extensions on this object (GeofabrikCatalog.kt):
// the asset read and LocationManager/Geocoder are the platform's. The parse is parseGeofabrikStates above.
private const val GEOCAT_ASSET = "geofabrik_states.json"
private val geocatLog = gtLogger("GeofabrikCatalog")

object GeofabrikCatalog {

    private var cached: List<GeofabrikState>? = null

    /** Load states from the shipped JSON asset, read by the platform. Cached after the first good load;
     *  an empty list on a failed read or parse (logged, never crashes) and nothing cached -- as before. */
    fun load(readAsset: () -> String): List<GeofabrikState> {
        cached?.let { return it }
        val text = try { readAsset() } catch (e: Throwable) {
            geocatLog.e(e) { "Failed to load $GEOCAT_ASSET" }; return emptyList()
        }
        val result = parseGeofabrikStates(text)
        if (result.isEmpty()) return result
        geocatLog.i { "Loaded ${result.size} states from $GEOCAT_ASSET" }
        cached = result
        return result
    }

    /**
     * Find the state whose bbox contains the given GPS point.
     * For California sub-regions, returns the specific sub-region
     * (California North or California South), not the parent.
     * Returns null if no state matches (e.g. outside the US).
     */
    fun findByLocation(states: List<GeofabrikState>, lat: Double, lon: Double): GeofabrikState? {
        // Prefer sub-regions (California North/South) over parent entries
        // by checking all and returning the smallest bbox match
        val matches = states.filter { it.containsPoint(lat, lon) }
        return when {
            matches.isEmpty() -> null
            matches.size == 1 -> matches.first()
            else -> {
                // Multiple matches (e.g. overlapping bboxes at state borders)
                // Prefer sub-region (has parentState) over parent
                matches.firstOrNull { it.parentState != null }
                    ?: matches.first()
            }
        }
    }

    /**
     * Find all states whose bbox intersects the given area.
     * Used for the "Import Trails by Area" flow with drawn bbox.
     */
    fun findByBbox(
        states: List<GeofabrikState>,
        south: Double, west: Double, north: Double, east: Double
    ): List<GeofabrikState> =
        states.filter { it.intersectsBbox(south, west, north, east) }

    /**
     * For the state picker UI: group California sub-regions under
     * "California" for display, but return both when selected.
     * All other states return as-is.
     */
    fun displayList(states: List<GeofabrikState>): List<StatePickerItem> {
        val result = mutableListOf<StatePickerItem>()
        val caSubs = states.filter { it.parentState == "California" }
        val others = states.filter { it.parentState == null }

        for (s in others) {
            if (s.slug == "california") continue // skip if somehow present
            result.add(StatePickerItem(s.displayName, listOf(s)))
        }

        if (caSubs.isNotEmpty()) {
            // Insert California in alphabetical position
            val caItem = StatePickerItem("California", caSubs)
            val idx = result.indexOfFirst { it.displayName > "California" }
            if (idx >= 0) result.add(idx, caItem) else result.add(caItem)
        }

        return result.sortedBy { it.displayName }
    }


    /** Clear the cache (e.g. after a live refresh). */
    fun invalidate() { cached = null }
}

/**
 * One row in the state picker. For most states, entries has one item.
 * For California, it has two (North + South) — both get processed.
 */
data class StatePickerItem(
    val displayName: String,
    val entries: List<GeofabrikState>,
) {
    /** Total estimated bbox area across all entries. */
    val description: String?
        get() = entries.firstOrNull()?.description
                ?: if (entries.size > 1) "${entries.size} regions" else null
}


/**
 * PICKERSEAMS-2026-12-01: the home-state RULE, moved unchanged from app GeofabrikCatalog.kt. Fred 07:44: "we depend on primitives
 * so we reduce the volume of services needed and keep rules in code". The primitives: the last known fix
 * (HomeStateImportController.lastFix) and the shared GtGeocoder. The geocoder is asked FIRST because state bboxes overlap
 * at borders; the bbox match is the fallback. null with no usable fix or outside the US.
 */
suspend fun GeofabrikCatalog.detectHomeState(
    states: List<GeofabrikState>,
    fix: DoubleArray?,
    geocoder: com.grouptrack.shared.platform.GtGeocoder
): GeofabrikState? {
    if (states.isEmpty()) return null
    if (fix == null || (fix[0] == 0.0 && fix[1] == 0.0)) {
        geocatLog.w { "detectHomeState: no usable location (loc=${fix != null})" }
        return null
    }
    val lat = fix[0]; val lon = fix[1]
    try {
        val area = geocoder.at(lat, lon)?.adminArea
        if (area != null) {
            val match = states.firstOrNull { it.name.equals(area, ignoreCase = true) }
                ?: states.firstOrNull { it.parentState?.equals(area, ignoreCase = true) == true }
            if (match != null) {
                geocatLog.i { "detectHomeState: geocoder \u2192 $area \u2192 ${match.name}" }
                return match
            }
            geocatLog.w { "detectHomeState: geocoder returned '$area' but no state match" }
        }
    } catch (e: Exception) {
        geocatLog.w(e) { "detectHomeState: geocoder failed, falling back to bbox" }
    }
    val result = findByLocation(states, lat, lon)
    fun f4(d: Double) = (kotlin.math.round(d * 10000.0) / 10000.0).toString()
    geocatLog.i { "detectHomeState: bbox fallback lat=" + f4(lat) + " lon=" + f4(lon) + " \u2192 " + (result?.name ?: "outside US") }
    return result
}
