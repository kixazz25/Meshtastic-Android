package com.geeksville.mesh.convoy

import com.grouptrack.shared.json.GtOrgJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * RIDESTATSSEND-2026-10-26 / RIDESTATS-2026-11-21 -- moved to shared code RIDESTATS2-2026-12-01 (C28-26367 settled): the ride-statistics
 * JSON, org.json's object field for field on GtOrgJson. Android's JSONObject keeps insertion order (LinkedHashMap) -- so does this.
 * The Float fields (snr, ch, air) go through GtOrgJson.num(Float) = Android's Float.toString (GtJava.jf, certified 12-01).
 */
object RideStatsJson {
    private class Obj {
        val m = LinkedHashMap<String, JsonElement>()
        /** org.json's p(): put unless null, NaN or infinite. */
        fun p(k: String, v: Any?): Obj {
            when (v) {
                null -> {}
                is Double -> if (!v.isNaN() && !v.isInfinite()) m[k] = GtOrgJson.num(v)
                is Float -> if (!v.isNaN() && !v.isInfinite()) m[k] = GtOrgJson.num(v)
                is Long -> m[k] = GtOrgJson.num(v)
                is Int -> m[k] = GtOrgJson.num(v)
                is Boolean -> m[k] = GtOrgJson.bool(v)
                is String -> m[k] = GtOrgJson.str(v)
                else -> m[k] = GtOrgJson.str(v.toString())
            }
            return this
        }
        fun json(): JsonObject = JsonObject(m)
    }

    /** RIDESTATSSEND-2026-10-26: everything recorded, for the Rides email -- every report heard, my radio's positions, the lead estimates. */
    fun json(nowMs: Long): String {
        val o = Obj().p("format", "grouptrack-ride-stats-1").p("madeMs", nowMs).p("startMs", RideStats.startedMs())
        o.m["heard"] = JsonArray(RideStats.heard().map { x -> Obj().p("t", x.t).p("id", x.id).p("name", x.name)
            .p("lat", x.lat).p("lon", x.lon).p("myLat", x.myLat).p("myLon", x.myLon).p("snr", x.snr).p("rssi", x.rssi).p("hops", x.hops)
            .p("ch", x.ch).p("air", x.air).json() })
        o.m["mine"] = JsonArray(RideStats.minePositions().map { m -> Obj().p("t", m.t).p("lat", m.lat).p("lon", m.lon).json() })
        o.m["leadEstimates"] = JsonArray(RideStats.estimates().map { e -> Obj().p("t", e.tMs).p("silentMs", e.silentMs)
            .p("errorM", e.errorM).p("speedMps", e.speedMps).p("onRoute", e.onRoute).p("moving", e.moving).json() })
        return GtOrgJson.compact(o.json())
    }
}
