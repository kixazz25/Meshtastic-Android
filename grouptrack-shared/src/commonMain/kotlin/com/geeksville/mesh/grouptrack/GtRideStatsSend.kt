package com.geeksville.mesh.grouptrack

import com.geeksville.mesh.convoy.HomeStateImportController
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.text.GtTime
import okio.FileSystem
import okio.Path.Companion.toPath

/** RIDESTATS2-2026-12-01: where GroupTrack's support mail goes (GtIssue.TO reads this). */
object GtSupport { const val TO = "support@grouptrack.org" }

/** RIDESTATS2-2026-12-01: what the ride-statistics email needs from the platform. "" / empty = this platform has none of that piece. */
interface GtRideStatsPlatform {
    fun report(): String
    fun statsJson(): String
    /** the lead track as this tablet drew it: CSV rows (time_ms,lat,lon,alt,real,rule) */
    fun leadRows(): List<String>
    fun lastTrackPath(): String
    /** a scratch folder for the files (emptied on every send) */
    fun workDir(): String
    /** write the map screenshot (JPEG) to [path], then call [done] -- also when it could not */
    fun capture(path: String, done: () -> Unit)
    fun version(): String
    /** open the mail path with [paths] attached; false = nothing took it */
    fun emailTo(to: String, paths: List<String>, subject: String, body: String): Boolean
}

/**
 * RIDESTATSSEND-2026-10-26 (Fred 12:45-13:27) -- shared RIDESTATS2-2026-12-01: Rides > Email ride statistics. Nothing is sent without
 * the rider: the email app opens with everything attached. Attached: the map as it is, the statistics (.txt + .json), the lead track as
 * this tablet drew it (.csv), my cart's last recorded track (.gpx). To support@grouptrack.org.
 */
object GtRideStatsSend {
    private val log = gtLogger("RideStatsSend")

    fun send(p: GtRideStatsPlatform, say: (String) -> Unit) {
        val fs = FileSystem.SYSTEM
        val stamp = GtTime.local(HomeStateImportController.env().clock.localNow(), "yyyy-MM-dd_HHmm")
        val dir = p.workDir().toPath()
        try {
            if (fs.exists(dir)) fs.list(dir).forEach { fs.delete(it) }
            fs.createDirectories(dir)
        } catch (e: Exception) { log.e { "RIDESTATS2-2026-12-01: " + e.message }; say("Could not prepare the ride statistics."); return }
        val report = p.report()
        val files = ArrayList<String>(); val what = ArrayList<String>()
        fun put(name: String, text: String, label: String) {
            try { val f = dir / name; fs.write(f) { writeUtf8(text) }; files.add(f.toString()); what.add(label) }
            catch (e: Exception) { log.e { "RIDESTATS2-2026-12-01: " + name + ": " + e.message } }
        }
        put("ride_stats_$stamp.txt", report, "the statistics")
        val json = p.statsJson()
        if (json.isNotEmpty()) put("ride_stats_$stamp.json", json, "the statistics data")
        val lead = p.leadRows()
        if (lead.isNotEmpty()) put("lead_track_as_drawn_$stamp.csv", "time_ms,lat,lon,alt,real,rule\n" + lead.joinToString("") { it + "\n" },
            "the lead track as this tablet drew it")
        val last = p.lastTrackPath()
        if (last.isNotEmpty()) try {
            val src = last.toPath(); val f = dir / ("my_cart_" + src.name); fs.copy(src, f); files.add(f.toString()); what.add("my cart's last track")
        } catch (e: Exception) { log.e { "RIDESTATS2-2026-12-01: last track: " + e.message } }
        val map = dir / "map_$stamp.jpg"
        p.capture(map.toString()) {
            val all = ArrayList<String>(); val said = ArrayList<String>()
            if (fs.exists(map)) { all.add(map.toString()); said.add("the map") }   // the map first, as 2.7e
            all.addAll(files); said.addAll(what)
            val subject = "GroupTrack ride statistics · $stamp · " + p.version()
            val body = "Ride statistics from GroupTrack OG, to help improve group tracking. Attached: " + said.joinToString(", ") + ".\n\n" + report
            if (!p.emailTo(GtSupport.TO, all, subject, body)) say("No email app on this tablet.")
        }
    }
}
