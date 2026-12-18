package com.grouptrack.shared.ride

/**
 * T5INVITE-2026-12-18 -- THE RIDE INVITE, ONE copy for Android and the iPad (was built twice: Android ConvoyRideSend.kt, iPad
 * GtIosRideBridges.kt). Fred 12-18 10:24-10:25: "two downloads explained for GroupTrack users, three downloads for non-GroupTrack users"
 * -- the wording he approved ("perfect"). The opening (invited, the date, the forward rule), the download link, the mesh check-in line
 * and "Enjoy the ride!" are unchanged (Android's RIDEMAIL-2026-09-25 / INVITE2-2026-10-03 / RIDEPUBLIC-2026-09-27 text).
 *
 * Attachments, in this order: <label>.convoy, <label> - route.gpx, <label> - trailhead and waypoints.gpx, <label>.ics.
 * The platform writes the files and opens its mail path; every WORD and every NAME comes from here.
 */
object GtRideInvite {

    const val PLAY_URL = "https://play.google.com/store/apps/details?id=com.grouptrack.android&hl=en_US"

    private val DAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October",
        "November", "December")

    private fun ymd(date: String): Triple<Int, Int, Int>? {
        val p = date.trim().split("-")
        if (p.size != 3) return null
        val y = p[0].toIntOrNull() ?: return null; val m = p[1].toIntOrNull() ?: return null; val d = p[2].toIntOrNull() ?: return null
        if (m !in 1..12 || d !in 1..31) return null
        return Triple(y, m, d)
    }

    /** Days since 1970-01-01 (civil, proleptic Gregorian). */
    private fun epochDay(y: Int, m: Int, d: Int): Long {
        val yy = (if (m <= 2) y - 1 else y).toLong()
        val era = yy.floorDiv(400L); val yoe = yy - era * 400
        val mp = (m + 9) % 12
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }
    private fun weekday(y: Int, m: Int, d: Int): Int = ((epochDay(y, m, d) + 4).mod(7L)).toInt()   // 0 = Sunday (1970-01-01 was a Thursday)

    /** "Saturday 10 July" (Android's EEEE d MMMM); the date as written when unreadable. */
    fun dayLong(date: String): String = ymd(date)?.let { (y, m, d) -> DAYS[weekday(y, m, d)] + " " + d + " " + MONTHS[m - 1] } ?: date

    /** "Sat 10 Jul" (Android's EEE d MMM). */
    fun dayShort(date: String): String = ymd(date)?.let { (y, m, d) -> DAYS[weekday(y, m, d)].take(3) + " " + d + " " + MONTHS[m - 1].take(3) } ?: date

    /** The attachments' file-safe base name: "panguitch 1 - Sat 10 Jul" (INVITE2-2026-10-03, Android's rule). */
    fun label(name: String, date: String): String {
        val ds = dayShort(date)
        return (name.trim() + (if (ds.isNotBlank()) " - $ds" else ""))
            .replace(Regex("[^A-Za-z0-9 ._-]"), "_").replace(Regex("\\s+"), " ").trim().take(60)
            .ifBlank { "GroupTrack OG ride" }
    }

    fun subject(name: String, date: String): String = "GroupTrack OG ride: $name \u2014 $date"

    private fun forward(isPublic: Boolean): String = if (isPublic)
        "This is an open ride. Feel free to forward this email to friends who would like to come."
    else
        "This is a private ride for the riders invited. Please don't forward this email."

    /** The invite's sections as plain paragraphs (each a list of lines); [text] and [html] render the same content. */
    private fun sections(name: String, date: String, isPublic: Boolean, label: String, hasRoute: Boolean, hasWaypoints: Boolean,
                         hasIcs: Boolean): List<Pair<String, List<String>>> {
        val out = ArrayList<Pair<String, List<String>>>()
        out += "invited" to listOf("You're invited: $name (" + dayLong(date) + ")")
        out += "forward" to listOf(forward(isPublic))
        out += "download" to listOf("Don't be left behind! Click the link below to download GroupTrack Off Grid on your Android, " +
            "and reap the benefits beginning with this ride!", PLAY_URL)
        val gt = ArrayList<String>()
        // INVITEGT1-2026-12-18 (Fred 12:54): ONE attachment for GroupTrack riders -- importing the ride offers the calendar entry.
        gt += "1. \"$label.convoy\" \u2014 tap it, choose GroupTrack OG, then tap \"Always\". It imports the ride, downloads its maps " +
            "for offline use, and offers to add the ride to your calendar in your own time zone."
        out += "gt" to (listOf("Using GroupTrack OG? One attachment is for you:") + gt)
        val other = ArrayList<String>()
        var k = 0
        if (hasRoute) other += "${++k}. \"$label - route.gpx\" \u2014 the route."
        if (hasWaypoints) other += "${++k}. \"$label - trailhead and waypoints.gpx\" \u2014 the trailhead and the ride's stops."
        if (k == 2) other += "Download both to your Download folder, then open them with your navigation app's import function."
        else if (k == 1) other += "Download it to your Download folder, then open it with your navigation app's import function."
        if (hasIcs) other += "${++k}. \"$label.ics\" \u2014 tap it to add the ride to your calendar."
        if (k > 0) out += "other" to (listOf("Not using GroupTrack? " + (when (k) { 1 -> "One attachment is"; 2 -> "Two attachments are";
            else -> "Three attachments are" }) + " for you:") + other)
        out += "mesh" to listOf("Riding with a mesh radio? Check in at the trailhead and GroupTrack OG sets your radio up for this ride.")
        out += "enjoy" to listOf("Enjoy the ride!")
        return out
    }

    /** The plain-text invite (mail apps that ignore HTML show this). */
    fun text(name: String, date: String, isPublic: Boolean, label: String, hasRoute: Boolean, hasWaypoints: Boolean, hasIcs: Boolean): String =
        sections(name, date, isPublic, label, hasRoute, hasWaypoints, hasIcs).joinToString("\n\n") { it.second.joinToString("\n") }

    /** The HTML invite: the same words; "GroupTrack Off Grid" links to Google Play (INVITE2-2026-10-03). */
    fun html(name: String, date: String, isPublic: Boolean, label: String, hasRoute: Boolean, hasWaypoints: Boolean, hasIcs: Boolean): String =
        sections(name, date, isPublic, label, hasRoute, hasWaypoints, hasIcs).joinToString("") { (id, lines) ->
            when (id) {
                "invited" -> "<p>You're invited: <b>" + esc(name) + "</b> (" + esc(dayLong(date)) + ")</p>"
                "download" -> "<p>Don't be left behind! Click the link below to download <a href=\"$PLAY_URL\">GroupTrack Off Grid</a> on " +
                    "your Android, and reap the benefits beginning with this ride!<br><a href=\"$PLAY_URL\">" + esc(PLAY_URL) + "</a></p>"
                else -> "<p>" + lines.joinToString("<br>") { esc(it) } + "</p>"
            }
        }

    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
