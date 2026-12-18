package com.grouptrack.shared.ride

import androidx.compose.runtime.mutableStateOf
import com.grouptrack.shared.log.gtLogger

/**
 * T5CAL-2026-12-18 -- ADD A RIDE TO THE PHONE'S CALENDAR (2.8 STEP 22, T5 step 6). Fred 12-18 11:27-11:41:
 *  - OFFERED, never automatic: after SAVE of a ride (and after its start date/time/zone changes), on My rides (CALENDAR), and after a
 *    ride is imported. The rider always finishes in their own calendar app -- no calendar permission is asked for, nothing is read.
 *  - No conflict check (11:36): the rider sees their own calendar there.
 *  - The ride's date and time live in GroupTrack (the database and the ride package); the calendar entry is a COPY (11:40-11:41).
 *
 * ONE event, built from the ride PACKAGE ([GtRideJson.calendar]) -- the same bytes every rider holds, the same as the invite's .ics.
 *
 * THE ONE PLATFORM SEAM, [GtCalendarAdd] (a primitive: "open this phone's own add-event screen, filled in"). Why a seam: opening
 * another app's screen is platform work with nothing shared to put in it.
 *   Android: the CalendarContract insert screen (Google Calendar does not reliably open .ics files; the fields are the same).
 *   iPad:    the .ics itself, shown by Quick Look with Add to Calendar -- Apple matches the ride's UID, so a changed ride UPDATES.
 */
class GtCalendarEvent(
    val rideId: String,
    val title: String,
    /** The start, ms since 1970 UTC. For an all-day ride: midnight UTC of its date (Android's all-day rule). */
    val startEpochMs: Long,
    val endEpochMs: Long,
    val allDay: Boolean,
    val zoneId: String,
    val location: String,
    val description: String,
    /** "Sat 10 Jul 2027 at 8:00 AM Mountain" -- what the offer shows. */
    val whenText: String,
    /** The RFC 5545 entry (GtRideIcs) and its file name ("<label>.ics"). */
    val ics: String,
    val fileName: String,
)

/** The platform's half. ⛔ MUST NOT THROW. false = nothing on this device took the entry (the caller says so). */
interface GtCalendarAdd {
    fun add(e: GtCalendarEvent): Boolean
}

object GtRideCalendar {
    private val log = gtLogger("RideCalendar")
    private fun unset(): Nothing = throw IllegalStateException("GtRideCalendar.host not set by the platform")

    /** Installed at startup by each platform (as GtFolderService); THROWS until installed. */
    var host: () -> GtCalendarAdd = { unset() }

    class Offer(val event: GtCalendarEvent, val why: String)

    /** The offer drawn over everything by GtRideCalendarOfferPopup (each host draws it once). null = none. */
    val offer = mutableStateOf<Offer?>(null)

    const val NEW = "Ride saved."
    const val CHANGED = "The ride's start date or time changed."
    const val IMPORTED = "Ride imported."
    /** The known limit (Fred 11:37-11:41): Apple matches the ride and updates it; Android adds a second entry. */
    const val UPDATE_NOTE = "Already in your calendar? Apple calendars update the entry. On Android, delete the old entry after saving this one."

    /** Ask, over everything. A ride with no date (null event) is not offered. */
    fun ask(e: GtCalendarEvent?, why: String) {
        if (e == null) { log.i { "T5CAL: no dated ride -- not offered ($why)" }; return }
        log.i { "T5CAL: offer ${e.rideId} ($why)" }
        offer.value = Offer(e, why)
    }

    /** The stored package of a ride on this phone (mine after SAVE, or received). null = no file, or no date. */
    fun forRide(fs: RideFiles, rideId: String): GtCalendarEvent? = try {
        val p = GtRideJson.rideFile(fs, rideId)
        if (!fs.exists(p)) null else GtRideJson.calendar(fs.readText(p), nowMs())
    } catch (e: Exception) { log.w { "T5CAL: read failed for $rideId: ${e.message}" }; null }

    /** Open the platform's add screen. Never throws. */
    fun open(e: GtCalendarEvent): Boolean = try {
        host().add(e).also { log.i { "T5CAL: add ${e.rideId} -> $it" } }
    } catch (t: Throwable) { log.e { "T5CAL: add failed: ${t.message}" }; false }

    /** My rides' CALENDAR button: open it now and say what happened. */
    fun addRide(fs: RideFiles, rideId: String): String {
        val e = forRide(fs, rideId) ?: return "This ride has no date, so it can't go in a calendar."
        return if (open(e)) "Your calendar is open with \u201c${e.title}\u201d. " + UPDATE_NOTE
               else "No calendar app on this device took the entry."
    }

    /** The clock every caller already uses (DTSTAMP and SEQUENCE). 0 only before start-up has installed it. */
    fun nowMs(): Long = runCatching { com.geeksville.mesh.convoy.HomeStateImportController.env().clock.epochMs() }.getOrDefault(0L)
}
