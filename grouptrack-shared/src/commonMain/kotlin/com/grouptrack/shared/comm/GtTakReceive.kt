package com.grouptrack.shared.comm

import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * TAKSHARE-2026-12-05 (2.8b RESTART, patch 5a) -- GroupTrack's TAK RECEIVE, shared. MOVED AS IS from Android, where it sat inside
 * Meshtastic's core/data module (Android's code is the code -- Fred 12-05 11:31):
 *   MeshDataHandlerImpl.handleTakPosition's GroupTrack lines (LINKHB, TAKDUP, OWNTAKPOS, RADIONAMES, TAKROLE, ROLEPOSDROP) -> [onTakV1]
 *   MeshDataHandlerImpl.handleTakV2's drawn-shape block (POLYLINE-2026-10-20)                                        -> [onTakV2Shape]
 *   MeshDataHandlerImpl.handleTakPosition's TAKPOS mapping (TAK PLI -> Meshtastic Position fields)                    -> [takPosition]
 *   core/data TakSeenStore, TakRoleStore, TakShapeInbox                                                              -> the objects below
 * The only part that cannot move is the generated protobuf class (Android: Meshtastic-Android core:proto; iPad: the Meshtastic SDK --
 * the same .proto schema): each platform decodes the bytes and hands these functions the packet's fields.
 * Changes a move forces: System.currentTimeMillis() -> the caller's nowMs; ConcurrentHashMap -> a guarded HashMap; android.util.Log -> gtLogger
 * (same tags); RadioNameStore.put -> [onTakV1]'s answer (the name to store) until RadioNameStore itself moves.
 * Replaces the iPad's own TAK code and the iOS-era GtTakRules.take copy of these rules.
 */

/**
 * LINKHB-2026-10-05 (GroupTrack, Fred) -- when each radio last handed us a TAK report over Bluetooth.
 * Our own radio (TAK_TRACKER) hands its report to our tablet every ~15 s; no report from MY radio for 45 s means the
 * Bluetooth hand-off has failed. In memory only -- it is a live signal, nothing to keep.
 */
object TakSeenStore {
    private val lock = GtLock()
    private val last = HashMap<Int, Long>()
    fun saw(num: Int, nowMs: Long) { lock.withLock { last[num] = nowMs } }
    /** When this radio's last TAK report arrived, or null if it has not sent one since GroupTrack started. */
    fun lastFrom(num: Int): Long? = lock.withLock { last[num] }
}

/**
 * TAKROLE-2026-09-28 (GroupTrack, Fred): the latest TAK ROLE reported by each node (its TAKPacket group.role, by name:
 * "TeamMember", "TeamLead", ...), recorded as TAK position reports arrive (handleTakPosition). Read by GroupTrack's tick
 * to show each cart's ride role -- DISPLAY ONLY. Nothing here changes positions or any Meshtastic behaviour.
 */
object TakRoleStore {
    private val lock = GtLock()
    private val roles = HashMap<Int, String>()
    /** Records the role a node reported (the enum's name). */
    fun put(nodeNum: Int, role: String) { lock.withLock { roles[nodeNum] = role } }
    /** The last role a node reported, or null if it never sent one. */
    fun roleOf(nodeNum: Int): String? = lock.withLock { roles[nodeNum] }
    /** LEADCLEAN-2026-09-29 (Fred): END -- the ride's roles end with the ride. */
    fun clear() { lock.withLock { roles.clear() } }
}

/**
 * POLYLINE-2026-10-20 (Fred 10-20 14:27 -- keep GroupTrack's message out of the mesh layer): EVERY TAK V2 DRAWN SHAPE received
 * (a polyline, a polygon...), decoded to plain points. GENERIC -- nothing here knows GroupTrack; the comm layer (GtMeshMessaging -- MeshCommMessaging, shared by MESHSHARE-2026-12-05)
 * decides what a shape is. Replaces POLYTEST's GtPolylineInbox. In memory only.
 */
object TakShapeInbox {
    /** from = the sending radio; cotType = the CoT type enum name (e.g. CotType_u_d_f); lats/lons = the vertices, anchor + deltas applied. */
    class Shape(val from: Int, val uid: String, val callsign: String, val remarks: String, val cotType: String,
                val lats: List<Double>, val lons: List<Double>, val rxMs: Long)
    val shapes = MutableSharedFlow<Shape>(extraBufferCapacity = 16)
}

object GtTakReceive {
    /** What [onTakV1] decided: [name] = the readable callsign to store as this radio's name (RADIONAMES), or null; [usePosition] = the
     *  PLI is this radio's position (the caller assigns it as before). CODE RULE 1: name null = compressed / no callsign. */
    class V1(val name: String?, val usePosition: Boolean)

    /**
     * MeshDataHandlerImpl.handleTakPosition's GroupTrack lines, as is. [roleName] = tak.group?.role?.name; [hasStatus] = tak.status != null;
     * [hasPli] = tak.pli != null. Returns null when the report is dropped (TAKDUP: the compressed copy of another radio's report).
     */
    fun onTakV1(from: Int, myNodeNum: Int?, isCompressed: Boolean, callsign: String?, roleName: String?, hasStatus: Boolean, hasPli: Boolean, nowMs: Long): V1? {
        // TAKDUP-2026-09-26: every TAK report reaches the tablet twice -- the over-the-air original (is_compressed=true,
        // callsign unishox-compressed, unreadable) and a copy the RECEIVING radio decompresses for the phone. Use only that one.
        TakSeenStore.saw(from, nowMs)   // LINKHB-2026-10-05: every TAK report -- our own radio's is the hand-off heartbeat
        // OWNTAKPOS-2026-10-16 (Fred 10-16): MY OWN radio's report reaches me ONLY compressed (no readable copy) -- dropping it meant my radio's
        // position was never read. Only the callsign is compressed; the PLI numbers are the same in both copies -> read my own.
        if (isCompressed && from != myNodeNum) return null
        // RADIONAMES-2026-10-03 (Fred): the callsign in a TAK payload is that radio's long name last used (only on change).
        val name = if (!isCompressed) callsign else null   // OWNTAKPOS-2026-10-16: compressed = unreadable
        // TAKROLE-2026-09-28 (GroupTrack, Fred): keep the report's ROLE per sending node, for the ride map -- display only.
        // ROLEREPORT-2026-09-29 (Fred): lift ONLY GroupTrack's three roles -- TeamMember (the radios' own reports) and every
        // other role are ignored, so a radio's own report can never erase a role. Position reports only (no PLI -> returned above).
        // ROLECHANGE-2026-09-29 (Fred): + HQ = "now a Rider" -- a cart RELEASING its special role (only GroupTrack tablets send HQ;
        // the radios' own reports say TeamMember, still ignored). Received time in absolute ms.
        roleName?.takeIf { it == "TeamLead" || it == "RTO" || it == "ForwardObserver" || it == "HQ" }?.let {
            TakRoleStore.put(from, it)
            gtLogger("ROLEREPORT").i { "ROLEREPORT received at $nowMs from $from: $it" }
        }
        // ROLEPOSDROP-2026-10-27 (drive 10-27): a GroupTrack ROLE report -- a special role and no battery status -- carries the sender radio's
        // LAST position (up to 60 s old, no fix time). Read as a new fix it put a 470 m spike in the lead track and stalled the trim 7.5 min.
        // The role is kept above; the position is not used. The radio's own reports (TeamMember, with battery, every 6 s) place the cart.
        if (roleName in setOf("TeamLead", "RTO", "ForwardObserver", "HQ") && !hasStatus) {
            gtLogger("ROLEREPORT").i { "ROLEPOSDROP-2026-10-27 role report from $from: role kept, its position not used" }
            return V1(name, usePosition = false)
        }
        return V1(name, usePosition = hasPli)
    }

    /** TAKPOS-2026-09-24: a TAK report's position in Meshtastic Position's fields -- MeshDataHandlerImpl.handleTakPosition's mapping, as is:
     *  latitude_i / longitude_i / altitude = the PLI's; ground_speed = pli.speed (m/s, to confirm); ground_track = pli.course * 100_000 (whole
     *  degrees -> Position's 1e-5 degrees); time = the packet's time in seconds. Each platform builds its own Position (proto class) from it. */
    class TakPos(val latitudeI: Int, val longitudeI: Int, val altitude: Int, val groundSpeed: Int, val groundTrack: Int, val timeSec: Int)
    fun takPosition(latitudeI: Int, longitudeI: Int, altitude: Int, speed: Int, course: Int, packetTimeMs: Long): TakPos =
        TakPos(latitudeI, longitudeI, altitude, speed, course * 100_000, (packetTimeMs / 1000L).toInt())

    /** MeshDataHandlerImpl.handleTakV2's shape block, as is: ANY drawn shape -> TakShapeInbox (the anchor + each vertex delta, 1e-7 degrees).
     *  Returns the number of vertices. */
    fun onTakV2Shape(from: Int, uid: String, callsign: String, remarks: String, cotTypeName: String,
                     latitudeI: Int, longitudeI: Int, latDeltas: List<Int>, lonDeltas: List<Int>, nowMs: Long): Int {
        // POLYLINE-2026-10-20: ANY drawn shape -> TakShapeInbox (generic; the comm layer decides what it is -- no GroupTrack knowledge here)
        val n = minOf(latDeltas.size, lonDeltas.size)
        TakShapeInbox.shapes.tryEmit(TakShapeInbox.Shape(from, uid, callsign, remarks, cotTypeName,
            (0 until n).map { (latitudeI.toLong() + latDeltas[it]) / 1e7 },
            (0 until n).map { (longitudeI.toLong() + lonDeltas[it]) / 1e7 }, nowMs))
        gtLogger("TAKSHAPE").i { "POLYLINE-2026-10-20 shape " + cotTypeName + " " + n + " points from " + from + " uid " + uid }
        return n
    }
}
