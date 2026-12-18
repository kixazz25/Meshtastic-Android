package com.grouptrack.shared.ride

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/**
 * T5RIDETIME-2026-12-18 -- A RIDE'S TIME AND TIME ZONE, one copy for Android and the iPad (2.8 STEP 22, Fred 11-08; brought into 2.8.5
 * by Fred 12-17 16:47; decisions 12-18 10:12-10:16).
 *
 *  - The start time is STORED as "HH:mm" (24-hour) and SHOWN as "8:00 AM" -- one display rule for every screen, and "HH:mm" sorts
 *    correctly as text ("08:00" before "10:00"; the old "10:00 AM" sorted before "8:00 AM").
 *  - The zone is a NAMED zone (America/Denver), never an offset (STEP 22 rule 2), so the offset is always worked out FOR THE RIDE'S
 *    DATE (rule 1: Utah and Arizona agree in winter, differ in summer).
 *  - Older stored times ("8:00 AM", "08:00", "8am", "8:00AM", "13:30") are all read; a time with no AM/PM is read as written
 *    (Fred 12-18 10:12: every existing ride is in the morning, so "8:00" is 8 AM).
 *  - The ride's DURATION is a range (Fred 10:12): a planner route's notes carry summary.est_hours [low, high]; any other route is
 *    estimated from its miles at the planner's default speeds (12-18 mph, GtAiFlow.mphLow / mphHigh).
 */
object GtRideTime {

    data class Zone(val id: String, val label: String)

    /** The ride form's zones. Arizona is its own zone (no daylight saving); the Navajo Nation keeps Mountain time WITH daylight
     *  saving, so it is named under Mountain and called out under Arizona. Any other device zone is added by [choices]. */
    val ZONES = listOf(
        Zone("America/New_York", "Eastern"),
        Zone("America/Chicago", "Central"),
        Zone("America/Denver", "Mountain (Utah, Colorado, Navajo Nation)"),
        Zone("America/Phoenix", "Arizona (no daylight saving; not the Navajo Nation)"),
        Zone("America/Los_Angeles", "Pacific"),
        Zone("America/Anchorage", "Alaska"),
        Zone("Pacific/Honolulu", "Hawaii"),
    )

    /** The phone's own zone right now, e.g. "America/New_York". */
    fun deviceZoneId(): String = runCatching { TimeZone.currentSystemDefault().id }.getOrDefault("America/Denver")

    /** The form's list: the zones above, plus the device's own zone when it is not one of them. */
    fun choices(): List<Zone> {
        val dev = deviceZoneId()
        return if (ZONES.any { it.id == dev }) ZONES else ZONES + Zone(dev, dev)
    }

    /** "Mountain (Utah, Colorado, Navajo Nation)" for "America/Denver"; an unknown id reads as itself. */
    fun label(id: String): String = ZONES.firstOrNull { it.id == id }?.label ?: id
    /** The short name for sentences: "Mountain". */
    fun shortLabel(id: String): String = label(id).substringBefore(" (")

    // ---- the start time -----------------------------------------------------------------------------------------------------

    /** Read a stored time. CODE RULE 1: null = unreadable (the form then asks for the time). */
    fun parse(s0: String): Pair<Int, Int>? {
        val s = s0.trim().uppercase()
        if (s.isEmpty()) return null
        val pm = s.contains("PM"); val am = s.contains("AM")
        val digits = s.replace("AM", "").replace("PM", "").trim()
        val parts = digits.split(":")
        val h0 = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return null
        val m = if (parts.size > 1) (parts[1].trim().toIntOrNull() ?: return null) else 0
        if (m < 0 || m > 59) return null
        var h = h0
        if (am || pm) {
            if (h < 1 || h > 12) return null
            if (h == 12) h = 0
            if (pm) h += 12
        } else if (h < 0 || h > 23) return null
        return h to m
    }

    /** The STORED shape: "08:00", "13:30". */
    fun store(h: Int, m: Int): String = two(h) + ":" + two(m)

    /** A stored time in its stored shape ("8:00 AM" -> "08:00"); "" stays ""; an unreadable one is kept as written. */
    fun normalize(stored: String): String = parse(stored)?.let { store(it.first, it.second) } ?: stored.trim()

    /** What every screen SHOWS: "8:00 AM". An unreadable stored text is shown as written. */
    fun display(stored: String): String {
        val hm = parse(stored) ?: return stored.trim()
        return display(hm.first, hm.second)
    }
    fun display(h: Int, m: Int): String {
        val ap = if (h < 12) "AM" else "PM"
        val h12 = if (h % 12 == 0) 12 else h % 12
        return h12.toString() + ":" + two(m) + " " + ap
    }

    /** Minutes after midnight for sorting; an unreadable time sorts last. */
    fun sortKey(stored: String): Int = parse(stored)?.let { it.first * 60 + it.second } ?: 24 * 60

    // ---- the moment and the offset -----------------------------------------------------------------------------------------

    private fun ymd(date: String): Triple<Int, Int, Int>? {
        val p = date.trim().split("-")
        if (p.size != 3) return null
        val y = p[0].toIntOrNull() ?: return null; val mo = p[1].toIntOrNull() ?: return null; val d = p[2].toIntOrNull() ?: return null
        return Triple(y, mo, d)
    }

    /** The ride's moment (seconds since 1970, UTC). null = no date, no readable time or an unknown zone. */
    fun epochSeconds(zoneId: String, date: String, time: String): Long? {
        val (y, mo, d) = ymd(date) ?: return null
        val (h, m) = parse(time) ?: return null
        return runCatching { LocalDateTime(y, mo, d, h, m, 0, 0).toInstant(TimeZone.of(zoneId)).epochSeconds }.getOrNull()
    }

    /** [zoneId]'s offset from UTC AT THE RIDE'S MOMENT, in seconds (rule 1). */
    fun offsetSeconds(zoneId: String, date: String, time: String): Int? {
        val at = epochSeconds(zoneId, date, time) ?: return null
        return offsetSecondsAt(zoneId, at)
    }

    /** Another zone's offset at the same moment (the receiver's phone). */
    fun offsetSecondsAt(zoneId: String, epochSeconds: Long): Int? = runCatching {
        TimeZone.of(zoneId).offsetAt(kotlin.time.Instant.fromEpochSeconds(epochSeconds)).totalSeconds
    }.getOrNull()

    /** "UTC\u22127", "UTC+5:30", "UTC". */
    fun offsetText(sec: Int): String {
        if (sec == 0) return "UTC"
        val a = kotlin.math.abs(sec); val h = a / 3600; val m = (a % 3600) / 60
        return "UTC" + (if (sec < 0) "\u2212" else "+") + h + (if (m != 0) ":" + two(m) else "")
    }

    /** The ride's zone stated for every reader -- "8:00 AM Mountain time (UTC\u22127 on this date)". */
    fun scheduledText(zoneId: String, date: String, time: String): String {
        val off = offsetSeconds(zoneId, date, time)
        return display(time) + " " + shortLabel(zoneId) + " time" + (if (off != null) " (" + offsetText(off) + " on this date)" else "")
    }

    /**
     * Worked out on THIS phone (the receiver's): how the ride's time reads in the phone's own zone. null when the phone's zone gives
     * the same clock time at the ride's moment, or when it cannot be worked out. STEP 22: "...It has been adjusted to your time zone:
     * 11:00 AM Eastern, 2 hours ahead."
     */
    fun receiverNotice(zoneId: String, date: String, time: String, phoneZoneId: String = deviceZoneId()): String? {
        val at = epochSeconds(zoneId, date, time) ?: return null
        val ride = offsetSecondsAt(zoneId, at) ?: return null
        val mine = offsetSecondsAt(phoneZoneId, at) ?: return null
        if (ride == mine) return null
        val local = ((at + mine) % 86_400 + 86_400) % 86_400
        val diff = (mine - ride) / 60
        val dh = kotlin.math.abs(diff) / 60; val dm = kotlin.math.abs(diff) % 60
        val span = (if (dh > 0) dh.toString() + (if (dh == 1) " hour" else " hours") else "") +
            (if (dm > 0) (if (dh > 0) " " else "") + dm + " minutes" else "")
        return "This ride is scheduled for " + scheduledText(zoneId, date, time) + ". In your time zone (" + shortLabel(phoneZoneId) +
            ", " + offsetText(mine) + ") that is " + display((local / 3600).toInt(), ((local % 3600) / 60).toInt()) + ", " + span +
            (if (diff > 0) " ahead." else " behind.")
    }

    // ---- the duration ------------------------------------------------------------------------------------------------------

    /** The planner's default speed range (GtAiFlow.mphLow / mphHigh): the estimate for a route with miles but no hours. */
    const val MPH_LOW = 12.0
    const val MPH_HIGH = 18.0

    /** The ride's duration RANGE in hours [low, high] from the route's notes; null = nothing to go on. */
    fun hours(routeNotesJson: String?): Pair<Double, Double>? {
        if (routeNotesJson.isNullOrBlank()) return null
        val notes = runCatching { Json.parseToJsonElement(routeNotesJson) }.getOrNull() as? JsonObject ?: return null
        val sum = notes["summary"] as? JsonObject ?: return null
        val est = sum["est_hours"] as? JsonArray
        val lo = (est?.getOrNull(0) as? JsonPrimitive)?.doubleOrNull
        val hi = (est?.getOrNull(1) as? JsonPrimitive)?.doubleOrNull
        if (lo != null && hi != null && hi > 0.0) return minOf(lo, hi) to maxOf(lo, hi)
        val miles = (sum["total_miles"] as? JsonPrimitive)?.doubleOrNull ?: return null
        if (miles <= 0.0) return null
        return (miles / MPH_HIGH) to (miles / MPH_LOW)
    }

    /** "3.5\u20135 hours" -- each end to the nearest half hour. */
    fun hoursText(h: Pair<Double, Double>): String {
        fun r(x: Double): String { val v = kotlin.math.round(x * 2) / 2.0; return if (v % 1.0 == 0.0) v.toLong().toString() else v.toString() }
        val a = r(h.first); val b = r(h.second)
        return (if (a == b) a else a + "\u2013" + b) + " hours"
    }

    private fun two(n: Int) = if (n < 10) "0$n" else n.toString()
}
