package com.geeksville.mesh.grouptrack

import android.content.Context
import com.grouptrack.shared.platform.GtAddress
import com.grouptrack.shared.platform.GtGeocoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * PICKERSEAMS-2026-12-01: Android's half of the shared GtGeocoder -- the device calls lifted from the three places that made
 * them (GroupTrackScreen findPlaces, AndroidRideBridges zipFor, GeofabrikCatalog.detectHomeState), with their IO dispatch.
 * Forward keeps the search's default locale; reverse keeps the ride's Locale.US and its isPresent check -- the home state
 * now reads the same reverse answer (it used the default locale; a US state name is the same in both).
 */
class GtGeocoderAndroid(private val ctx: Context) : GtGeocoder {
    private fun a(x: android.location.Address) = GtAddress(x.featureName, x.locality, x.adminArea, x.postalCode, x.latitude, x.longitude)

    @Suppress("DEPRECATION")
    override suspend fun find(term: String, bbox: DoubleArray?, max: Int): List<GtAddress> = withContext(Dispatchers.IO) {
        val g = android.location.Geocoder(ctx)
        (if (bbox != null) g.getFromLocationName(term, max, bbox[0], bbox[1], bbox[2], bbox[3]) else g.getFromLocationName(term, max))
            .orEmpty().map { a(it) }
    }

    @Suppress("DEPRECATION")
    override suspend fun at(lat: Double, lon: Double): GtAddress? = withContext(Dispatchers.IO) {
        if (!android.location.Geocoder.isPresent()) null
        else android.location.Geocoder(ctx, java.util.Locale.US).getFromLocation(lat, lon, 1)?.firstOrNull()?.let { a(it) }
    }
}
