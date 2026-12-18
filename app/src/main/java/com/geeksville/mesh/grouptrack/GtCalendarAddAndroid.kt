package com.geeksville.mesh.grouptrack

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.ride.GtCalendarAdd
import com.grouptrack.shared.ride.GtCalendarEvent

/**
 * T5CAL-2026-12-18: Android's half of [GtCalendarAdd] -- the calendar app's own "new event" screen, filled in (ACTION_INSERT on
 * CalendarContract.Events). NO PERMISSION: the rider saves it there. Not the .ics: Google Calendar does not reliably open one.
 * Known limit (Fred 11:37): a second add makes a second entry -- the offer says so.
 */
class GtCalendarAddAndroid(private val app: Context) : GtCalendarAdd {
    private val log = gtLogger("RideCalendar")
    override fun add(e: GtCalendarEvent): Boolean = try {
        val i = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, e.startEpochMs)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, e.endEpochMs)
            .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, e.allDay)
            .putExtra(CalendarContract.Events.TITLE, e.title)
            .putExtra(CalendarContract.Events.EVENT_LOCATION, e.location)
            .putExtra(CalendarContract.Events.DESCRIPTION, e.description)
            .putExtra(CalendarContract.Events.EVENT_TIMEZONE, if (e.allDay) "UTC" else e.zoneId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(i)
        true
    } catch (t: Throwable) {
        log.w { "T5CAL: no calendar app took the insert: ${t.message}" }; false
    }
}
