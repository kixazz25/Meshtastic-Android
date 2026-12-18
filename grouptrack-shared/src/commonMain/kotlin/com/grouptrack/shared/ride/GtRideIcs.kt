package com.grouptrack.shared.ride

/**
 * T5ICS-2026-12-18 -- THE RIDE'S CALENDAR ENTRY (.ics, RFC 5545), ONE builder for Android and the iPad (2.8 STEP 22; Fred 12-18:
 * "calendar must be fully launched including the import function"; "should just be an ics import correctly handled by each platform").
 *
 * The SAME file goes out with the invite (the 4th attachment) and is opened on import ("Add to calendar") -- each platform's own .ics
 * handling puts it in the rider's calendar. Built from the ride alone, so the leader's and every rider's entry are identical.
 *
 *  - DTSTART;TZID=<named zone>:YYYYMMDDTHHMMSS -- NOT a bare UTC time, so a calendar knows the ride was scheduled in another zone and
 *    shows it in the reader's own (STEP 22 decision 2).
 *  - VTIMEZONE: the zone's offset AT THE RIDE'S DATE (rule 1) -- a calendar that reads the block gets the right time for this ride;
 *    one that knows the zone by name uses its own rules.
 *  - The end: start + the HIGH end of the ride's duration range (Fred 12-18 10:12), written as DURATION so no end clock time has to be
 *    worked out; the description states the whole range. No duration known -> 4 hours (STEP 22's default).
 *  - LOCATION = the trailhead's name and (lat, lon); GEO = lat;lon.
 *  - No zone or no readable time -> an ALL-DAY entry with the stored time in the description.
 *  - Text escaped (\\ ; , newline) and every line folded at 75 octets; lines end CRLF.
 */
object GtRideIcs {

    const val DEFAULT_HOURS = 4.0

    fun build(
        rideId: String, title: String, date: String, time: String, zoneId: String,
        hours: Pair<Double, Double>?, placeName: String, lat: Double?, lon: Double?, notes: String, nowEpochMs: Long,
    ): String {
        val ymd = date.trim().replace("-", "")
        val hm = GtRideTime.parse(time)
        val off = if (hm != null && zoneId.isNotBlank()) GtRideTime.offsetSeconds(zoneId, date, time) else null
        val timed = hm != null && off != null && ymd.length == 8
        val out = ArrayList<String>()
        out += "BEGIN:VCALENDAR"
        out += "VERSION:2.0"
        out += "PRODID:-//GroupTrack//Ride//EN"
        out += "CALSCALE:GREGORIAN"
        out += "METHOD:PUBLISH"
        if (timed) {
            val o = offsetIcs(off!!)
            out += "BEGIN:VTIMEZONE"
            out += "TZID:$zoneId"
            out += "BEGIN:STANDARD"
            out += "DTSTART:19700101T000000"
            out += "TZOFFSETFROM:$o"
            out += "TZOFFSETTO:$o"
            out += "TZNAME:" + esc(GtRideTime.shortLabel(zoneId))
            out += "END:STANDARD"
            out += "END:VTIMEZONE"
        }
        out += "BEGIN:VEVENT"
        out += "UID:" + esc(rideId.ifBlank { "ride" }) + "@grouptrack.org"
        out += "DTSTAMP:" + utcStamp(nowEpochMs)
        // T5CAL-2026-12-18: a re-sent CHANGED ride is newer than the entry already in the calendar (Apple updates by UID).
        out += "SEQUENCE:" + (nowEpochMs / 1000L).coerceIn(0L, 2_000_000_000L)
        if (timed) {
            out += "DTSTART;TZID=$zoneId:" + ymd + "T" + two(hm!!.first) + two(hm.second) + "00"
            val mins = durationMinutes(hours)   // T5CAL-2026-12-18: one rule, shared with the add-to-calendar screen
            out += "DURATION:PT" + (mins / 60) + "H" + (if (mins % 60 != 0L) "" + (mins % 60) + "M" else "")
        } else {
            out += "DTSTART;VALUE=DATE:$ymd"
        }
        out += "SUMMARY:" + esc(title.ifBlank { "GroupTrack ride" })
        val loc = location(placeName, lat, lon)   // T5CAL-2026-12-18
        if (loc.isNotBlank()) out += "LOCATION:" + esc(loc.trim())
        if (lat != null && lon != null) out += "GEO:" + six(lat) + ";" + six(lon)
        out += "DESCRIPTION:" + esc(description(date, time, zoneId, hours, timed, notes))
        out += "END:VEVENT"
        out += "END:VCALENDAR"
        return out.joinToString("") { fold(it) + "\r\n" }
    }

    /** The words every reader gets (STEP 22: fixed and true for every receiver). */
    fun description(date: String, time: String, zoneId: String, hours: Pair<Double, Double>?, timed: Boolean, notes: String): String {
        val head = if (timed)
            "This ride is scheduled for " + GtRideTime.scheduledText(zoneId, date, time) +
                ". If your calendar is in a different time zone, the time shown has been adjusted to your time zone."
        else
            "Start time: " + (if (time.isBlank()) "not set" else GtRideTime.display(time)) + "."
        val dur = hours?.let { "\nExpected ride time " + GtRideTime.hoursText(it) + "." } ?: ""
        // T5CALFIX-2026-12-18 (Fred 12:00): the ride's DESCRIPTION is the calendar description -- first; the time notes follow.
        return (if (notes.isNotBlank()) notes.trim() + "\n\n" else "") + head + dur
    }

    /** A file-safe name: "<label>.ics". */
    fun fileName(label: String): String = label + ".ics"

    /** T5CAL-2026-12-18: the ride's length in minutes -- the HIGH end of the range, else DEFAULT_HOURS; never under 30. */
    fun durationMinutes(hours: Pair<Double, Double>?): Long {
        val hi = hours?.second?.takeIf { it > 0.0 } ?: DEFAULT_HOURS
        return kotlin.math.round(hi * 60).toLong().coerceAtLeast(30)
    }

    /** T5CAL-2026-12-18: "Trailhead name (lat, lon)" -- the .ics LOCATION and the add screen's location. */
    fun location(placeName: String, lat: Double?, lon: Double?): String =
        (placeName.trim() + (if (lat != null && lon != null) " (" + six(lat) + ", " + six(lon) + ")" else "")).trim()

    // ---- RFC 5545 helpers ----------------------------------------------------------------------------------------------------

    fun esc(s: String): String = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
        .replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n")

    /** Fold at 75 octets (UTF-8), never inside a character: continuation lines start with one space. */
    fun fold(line: String): String {
        val sb = StringBuilder(); var used = 0; var limit = 75
        var i = 0
        while (i < line.length) {
            val cp = line[i]
            val isHigh = cp.isHighSurrogate() && i + 1 < line.length
            val ch = if (isHigh) line.substring(i, i + 2) else cp.toString()
            val n = ch.encodeToByteArray().size
            if (used + n > limit) { sb.append("\r\n "); used = 0; limit = 74 }
            sb.append(ch); used += n
            i += if (isHigh) 2 else 1
        }
        return sb.toString()
    }

    private fun offsetIcs(sec: Int): String {
        val a = kotlin.math.abs(sec)
        return (if (sec < 0) "-" else "+") + two(a / 3600) + two((a % 3600) / 60)
    }

    /** yyyyMMdd'T'HHmmss'Z' for an epoch time, worked out without a calendar library (civil-from-days). */
    fun utcStamp(epochMs: Long): String {
        val secs = epochMs.floorDiv(1000L)
        val days = secs.floorDiv(86_400L); val sod = secs.mod(86_400L)
        val z = days + 719_468; val era = z.floorDiv(146_097L); val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100); val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1; val m = if (mp < 10) mp + 3 else mp - 9
        val y = yoe + era * 400 + (if (m <= 2) 1 else 0)
        return y.toString().padStart(4, '0') + two(m.toInt()) + two(d.toInt()) + "T" +
            two((sod / 3600).toInt()) + two(((sod % 3600) / 60).toInt()) + two((sod % 60).toInt()) + "Z"
    }

    private fun six(x: Double): String = (kotlin.math.round(x * 1_000_000) / 1_000_000).toString()
    private fun two(n: Int) = if (n < 10) "0$n" else n.toString()
}
