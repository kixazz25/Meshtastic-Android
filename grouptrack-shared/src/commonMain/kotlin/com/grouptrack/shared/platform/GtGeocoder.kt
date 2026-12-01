package com.grouptrack.shared.platform

import com.geeksville.mesh.convoy.GeofabrikState
import com.geeksville.mesh.grouptrack.GtPlace

/**
 * PICKERSEAMS-2026-12-01 (Fred 12-01 07:49 "single geocoder"): THE geocoder PRIMITIVE -- the device call only, no rules.
 * Android: GtGeocoderAndroid (android.location.Geocoder). The iPad: IosGeocoder (CLGeocoder).
 * The rules that use it are shared: GtGeo.places (search), GtGeo.zip (ride create), GeofabrikCatalog.detectHomeState.
 * Both calls may THROW (no service, no network); the rules decide what a failure means.
 */
class GtAddress(val name: String?, val locality: String?, val adminArea: String?, val postalCode: String?, val lat: Double, val lon: Double)

interface GtGeocoder {
    /** Forward: places named [term], at most [max]. [bbox] (S, W, N, E) is a HINT the device may honour its own way. */
    suspend fun find(term: String, bbox: DoubleArray?, max: Int): List<GtAddress>
    /** Reverse: the first address at a point, or null when the geocoder has none. */
    suspend fun at(lat: Double, lon: Double): GtAddress?
}

/** The RULES over the primitive -- one copy, both platforms. */
object GtGeo {
    /** Places search (GroupTrackScreen.kt findPlaces, verbatim in rule). GTSEARCH (Fred 13:06 "Smithtown exists in a lot
     *  of places"): a state outline is a RECTANGLE that overlaps its neighbours, so a place must also NAME that state --
     *  a blank admin area passes (the geocoder did not say). Six results. Any failure = no places. */
    suspend fun places(g: GtGeocoder, term: String, st: GeofabrikState?): List<GtPlace> = runCatching {
        g.find(term, st?.let { doubleArrayOf(it.bboxSouth, it.bboxWest, it.bboxNorth, it.bboxEast) }, 6)
            .filter { p -> st == null || p.adminArea.isNullOrBlank() || st.name.startsWith(p.adminArea, ignoreCase = true) }
            .map { GtPlace(listOfNotNull(it.name, it.locality, it.adminArea).distinct().joinToString(", "), it.lat, it.lon) }
    }.getOrDefault(emptyList())

    /** ZIPFROMTH-2026-09-24: the ride's zip DERIVED from the trailhead. CODE RULE 1: null is a real answer -- no connection,
     *  or no postal code -- and the form then leaves the zip empty. Any failure = null. */
    suspend fun zip(g: GtGeocoder, lat: Double, lon: Double): String? = try { g.at(lat, lon)?.postalCode } catch (e: Exception) { null }
}
