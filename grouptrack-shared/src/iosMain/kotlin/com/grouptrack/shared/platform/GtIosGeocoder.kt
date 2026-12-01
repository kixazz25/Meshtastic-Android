package com.grouptrack.shared.platform

import com.grouptrack.shared.log.gtLogger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreLocation.CLCircularRegion
import platform.CoreLocation.CLGeocoder
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationCoordinate2D
import platform.CoreLocation.CLPlacemark
import platform.Foundation.NSError
import kotlin.coroutines.resume

/**
 * PICKERSEAMS-2026-12-01: the iPad's half of the shared GtGeocoder -- CLGeocoder, the device call only. Replaces
 * GtIosPlaces.kt's iosFindPlaces, whose FILTER is now the shared GtGeo.places rule (one copy, both platforms).
 *
 * ⚠ THE HINT DIVERGES (device-specific): CLGeocoder takes a CLRegion and the usable one is CIRCULAR, so the bbox
 * hint is its centre with a radius out to half its longer span (IOSPLACES-2026-11-19). The shared filter is what
 * rejects a place in the wrong state, so the narrowing behaviour matches Android's.
 * A geocoder error resolves to "nothing found" (empty / null), which is what the shared rules make of Android's throw.
 */
@OptIn(ExperimentalForeignApi::class)
object IosGeocoder : GtGeocoder {
    private val log = gtLogger("IosGeocoder")

    private fun a(p: CLPlacemark): GtAddress? {
        val loc = p.location ?: return null
        return GtAddress(p.name, p.locality, p.administrativeArea, p.postalCode,
            loc.coordinate.useContents { latitude }, loc.coordinate.useContents { longitude })
    }

    override suspend fun find(term: String, bbox: DoubleArray?, max: Int): List<GtAddress> =
        suspendCancellableCoroutine { cont ->
            val handler: (List<*>?, NSError?) -> Unit = { marks, err ->
                val out = (marks ?: emptyList<Any?>()).mapNotNull { (it as? CLPlacemark)?.let { p -> a(p) } }.take(max)
                if (err != null) log.i { "PICKERSEAMS-2026-12-01: geocoder said " + err.localizedDescription }
                log.i { "PICKERSEAMS-2026-12-01: '" + term + "' -> " + out.size + " place(s)" }
                if (cont.isActive) cont.resume(out)
            }
            val g = CLGeocoder()
            if (bbox == null) {
                g.geocodeAddressString(term, handler)
            } else {
                val centre = cValue<CLLocationCoordinate2D> {
                    latitude = (bbox[0] + bbox[2]) / 2.0
                    longitude = (bbox[1] + bbox[3]) / 2.0
                }
                // ~111.32 km per degree of latitude; half the longer span reaches the bbox edge.
                val span = maxOf(bbox[2] - bbox[0], bbox[3] - bbox[1])
                // IOSPLACES2-2026-11-19: NAMED arguments -- CLCircularRegion's two constructors share parameter types.
                val region = CLCircularRegion(center = centre, radius = span * 111_320.0 / 2.0, identifier = "gtsearch")
                g.geocodeAddressString(term, region, handler)
            }
            cont.invokeOnCancellation { g.cancelGeocode() }
        }

    override suspend fun at(lat: Double, lon: Double): GtAddress? =
        suspendCancellableCoroutine { cont ->
            val g = CLGeocoder()
            g.reverseGeocodeLocation(CLLocation(latitude = lat, longitude = lon)) { marks, err ->
                val out = (marks ?: emptyList<Any?>()).firstNotNullOfOrNull { (it as? CLPlacemark)?.let { p -> a(p) } }
                if (err != null) log.i { "PICKERSEAMS-2026-12-01: reverse geocoder said " + err.localizedDescription }
                if (cont.isActive) cont.resume(out)
            }
            cont.invokeOnCancellation { g.cancelGeocode() }
        }
}
