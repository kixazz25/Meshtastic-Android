package com.grouptrack.shared.ride

import androidx.sqlite.SQLiteConnection
import com.grouptrack.shared.db.GtSchema
import com.grouptrack.shared.log.gtLogger

/**
 * T5CONVERT-2026-12-18 -- THE START-UP RIDE CONVERSION (2.8 STEP 22; Fred 12-18 08:34 / 10:12 / 10:13 / 10:14).
 *
 *  - Rides saved before 2.8.5 have no time zone. If any exist, the start-up asks ONCE for the zone their start times are in -- preset to
 *    this phone's zone, changeable -- and applies it to ALL of them (Fred 08:34). It runs after housekeeping (which adds the column) and
 *    before the map (Fred 10:12). An empty rides table, or a clean install, never sees it (Fred 10:13).
 *  - The same pass stores each readable start time in its "HH:mm" shape (a time with no AM/PM is read as written -- every existing ride
 *    is in the morning, Fred 10:12). An unreadable time is left as it was.
 *  - No "done" marker (CODE RULE 3): it shows while rides without a zone exist, and an imported ride without one takes the phone's zone
 *    at import (Fred 10:14), so after it has run once it does not come back.
 *  - Through the data database the platforms already install for the start-up (HomeStateImportController.extConn) -- no new seam.
 */
object GtRideZoneConversion {
    private val log = gtLogger("RideZones")
    private const val MISSING = "(time_zone IS NULL OR TRIM(time_zone) = '')"

    /** How many rides have no zone; 0 when there is no rides table. */
    fun pending(db: SQLiteConnection): Int {
        if (!GtSchema.hasTable(db, "rides")) return 0
        val st = db.prepare("SELECT COUNT(*) FROM rides WHERE $MISSING")
        try { return if (st.step()) st.getLong(0).toInt() else 0 } finally { st.close() }
    }

    /** Applies [zoneId] to every ride without one and stores their readable times as "HH:mm". Returns how many rides took the zone. */
    fun apply(db: SQLiteConnection, zoneId: String): Int {
        val ids = ArrayList<Pair<String, String>>()
        val q = db.prepare("SELECT ride_id, COALESCE(start_time,'') FROM rides WHERE $MISSING")
        try { while (q.step()) ids += q.getText(0) to q.getText(1) } finally { q.close() }
        var times = 0
        for ((id, time) in ids) {
            val norm = GtRideTime.normalize(time)
            if (norm != time) {
                val u = db.prepare("UPDATE rides SET start_time = ? WHERE ride_id = ?")
                try { u.bindText(1, norm); u.bindText(2, id); u.step() } finally { u.close() }
                times++
            }
        }
        val z = db.prepare("UPDATE rides SET time_zone = ? WHERE $MISSING")
        try { z.bindText(1, zoneId); z.step() } finally { z.close() }
        log.i { "T5CONVERT: ${ids.size} rides took $zoneId; $times start times stored as HH:mm" }
        return ids.size
    }
}
