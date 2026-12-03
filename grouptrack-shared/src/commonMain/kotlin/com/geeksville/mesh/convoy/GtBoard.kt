package com.geeksville.mesh.convoy

import com.grouptrack.comm.CommMessage
import com.grouptrack.comm.CotPoint
import com.grouptrack.comm.CotTrack
import com.grouptrack.comm.Member
import com.grouptrack.comm.Role
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.settings.GtGroupMode
import com.grouptrack.shared.text.GtTime
import kotlin.concurrent.Volatile

/**
 * BOARDA2-2026-12-03 -- THE CART BOARD, shared (BOARDFIRST, Fred 12-03 17:45/17:59: "attack the board draw first. shared android,
 * then iOS using shared code").
 *
 * MOVED VERBATIM from app/.../convoy/ConvoyViewModel.kt (HEARDBOARD-2026-10-14 ... ADMITWINDOW-2026-11-20 v5):
 *   onBoardMyFix  -> [myFix]        my cart from the tablet's fix (wrapped as my CoT message when a radio is known and group is on)
 *   onBoardMessage-> [message]      one received CoT message -> one cart
 *   boardRecompute-> [recompute]    group-off rule, admission window, lead/tail, GtConvoyEngine.compute, publish on visible change
 *   cartFromMember, cartFromMessage, myTabletCart -> the same names here
 * and the board's fields (boardCarts, boardSpeedStart/Last, boardState, boardShownSig, reportedLeadId, boardMyLastMs, myTabletFixMs,
 * myRadioFixMs/Lat/Lon, myFixLat/Lon) -> the same values here (carts, speedStart, speedLast, state, shownSig, ...).
 *
 * THE ONLY CHANGES are the ones a move forces, each a host value (the seam, [GtBoardHost]) -- no new service, no new rule:
 *   ViewModel member / Android call                    -> here
 *   System.currentTimeMillis()                         -> h.nowMs()
 *   "!%08x".format(num)                                -> nodeId(num)  (the same 8 lower-case hex digits, two's complement)
 *   GroupMode.on.value                                 -> GtGroupMode.on.value (GroupMode.on IS GtGroupMode.on, GroupMode.kt:31)
 *   myRadioNum() / resolveMyCartId() / tickCallsign()  -> h.myRadioNum() / h.myCartId() / h.callsign()
 *   takRideRole(n) / checkIn.value / rideStartTimeMs   -> h.rideRole(n) / h.checkedIn(), h.checkInRole() / h.rideStartMs()
 *   commMessaging.members() / memberName()             -> h.members() / h.memberName()
 *   admissionWindowHours / _removedCarts.value         -> h.admissionWindowHours() / h.removedCarts()
 *   tabletHasGps / commLink.health.value.talking       -> h.tabletHasGps() / h.linkTalking()
 *   reportingNowSecs.value / getPhoneLocation()        -> h.reportingSecs() / h.tabletFix()
 *   lockedLeadNodeId / _leadLockedFlag / setLeadCart() -> h.lockedLeadId() / h.leadLocked() / h.setLead()
 *   _convoyState.value = boardState                    -> h.show(state)       (only when something VISIBLE changed, as before)
 *   ridingGroup + the open cart panel refresh           -> h.refreshed(state)  (every recompute, as before)
 *   android.util.Log.i("ADMITWINDOW", ..)              -> h.logcat(..)  (gtLogger does not reach logcat, proven 11-20)
 *   android.location.Location                          -> [GtBoardFix], the same fields
 *   java.time.Instant.ofEpochMilli(ms).toString()      -> GtTime.instantTextMs(ms)  (its stated twin)
 *   the ride-recording side effects of a message (lead-track queue, recorder, gap polyline) stay on the platform:
 *     h.onPolyline(..), h.onReal(..), h.onTabletCart(..) carry the original lines unchanged.
 * The maps are HANDED IN by the platform ([install]): Android passes ConcurrentHashMap, as before (messages on the main thread,
 * fixes possibly from the recording service); the iPad runs on one thread.
 */

/** The tablet's position fix -- android.location.Location's fields, as the board read them (ONEFEED-2026-10-19). */
class GtBoardFix(
    val lat: Double, val lon: Double,
    /** Location.altitude (0 when none) and Location.hasAltitude(). */
    val altitudeM: Double, val hasAltitude: Boolean,
    /** Location.speed (m/s) and Location.bearing (deg); hasSpeedAndBearing = hasSpeed() && hasBearing(). */
    val speedMps: Float, val bearingDeg: Float, val hasSpeedAndBearing: Boolean,
    /** Location.time (0 = not set). */
    val timeMs: Long,
)

/** BOARDA2-2026-12-03: the board's platform values. Every member is a value the platform already has (see the table above). */
interface GtBoardHost {
    fun nowMs(): Long
    fun myRadioNum(): Int?
    fun myCartId(): String
    fun tabletHasGps(): Boolean
    fun linkTalking(): Boolean
    fun reportingSecs(): Int?
    fun memberName(num: String): String?
    fun members(): List<Member>
    fun rideRole(num: Int): String
    fun checkedIn(): Boolean
    fun checkInRole(): String
    fun callsign(): String
    fun rideStartMs(): Long
    fun admissionWindowHours(): Int
    fun removedCarts(): Map<String, String>
    fun tabletFix(): GtBoardFix?
    fun lockedLeadId(): String?
    fun leadLocked(): Boolean
    fun setLead(id: String?)
    fun show(state: GtConvoyEngine.ConvoyState)
    fun refreshed(state: GtConvoyEngine.ConvoyState)
    fun logcat(tag: String, msg: String)
    fun onPolyline(num: Int, myNum: Int?, msg: CommMessage, nowMs: Long)
    fun onReal(cart: GtConvoyNode?, id: String, num: Int, myNum: Int?, msg: CommMessage, nowMs: Long)
    fun onTabletCart(cart: GtConvoyNode, lat: Double, lon: Double, nowMs: Long)
}

object GtBoard {
    lateinit var h: GtBoardHost
    lateinit var carts: MutableMap<String, GtConvoyNode>
    lateinit var speedStart: MutableMap<String, Triple<Long, Double, Double>>
    lateinit var speedLast: MutableMap<String, Float>
    @Volatile var state = GtConvoyEngine.ConvoyState.empty()
    var shownSig: List<List<Any?>>? = null          // BOARDSHOW2-2026-10-15. CODE RULE 1: null = nothing shown yet
    @Volatile var reportedLeadId: String? = null    // LEADCLEAR-2026-10-15. CODE RULE 1: null = the lead (if any) did not come from a report
    @Volatile var myLastMs = 0L                     // BOARDSHOW2-2026-10-15 (was boardMyLastMs)
    @Volatile var myTabletFixMs = 0L                // MYCARTMSG-2026-10-15
    @Volatile var myRadioFixMs = 0L                 // MYCARTRADIO-2026-10-18
    @Volatile var myRadioLat = 0.0                  // ROLEPOS-2026-10-19
    @Volatile var myRadioLon = 0.0
    @Volatile var myFixLat = 0.0
    @Volatile var myFixLon = 0.0

    /** The platform hands in its values and its maps once, before the first message or fix. Returns true (a property initializer). */
    fun install(host: GtBoardHost, carts: MutableMap<String, GtConvoyNode>,
                speedStart: MutableMap<String, Triple<Long, Double, Double>>, speedLast: MutableMap<String, Float>): Boolean {
        h = host; this.carts = carts; this.speedStart = speedStart; this.speedLast = speedLast
        state = GtConvoyEngine.ConvoyState.empty(); shownSig = null; reportedLeadId = null
        myLastMs = 0L; myTabletFixMs = 0L; myRadioFixMs = 0L; myRadioLat = 0.0; myRadioLon = 0.0; myFixLat = 0.0; myFixLon = 0.0
        return true
    }

    /** "!%08x".format(num): 8 lower-case hex digits of the 32-bit value (a negative Int prints its two's complement, as %x does). */
    fun nodeId(num: Int): String = "!" + (num.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')

    /** A tablet GPS fix (T2's hook). CODE RULE 1: loc null = the recording service's fix (position only). Was onBoardMyFix;
     *  the network-position warning stays on the platform (it reads Android's provider name). */
    fun myFix(lat: Double, lon: Double, loc: GtBoardFix?) {
        // MYCARTMSG-2026-10-15: my cart ALWAYS uses the tablet's GPS (was: radio talking -> my cart is the radio's record, which never moved)
        if (lat == 0.0 && lon == 0.0) return
        val now = h.nowMs()
        // BOARDSHOW2-2026-10-15 (Fred 09:49): an Android fix is the tablet's sensor, not a received message -- my cart gets ONE board report
        // per reporting interval, from the latest fix, like every other cart. CODE RULE 1: interval null = not read from the radio yet -> 6 s.
        val everyMs = (h.reportingSecs() ?: 6) * 1000L
        myTabletFixMs = now
        // MYCARTMSG-2026-10-15 (Fred 17:46): a message only when the GPS position CHANGED -- else one keep-alive per reporting interval
        val moved = lat != myFixLat || lon != myFixLon
        if (!moved && now - myLastMs < everyMs) return
        myLastMs = now; myFixLat = lat; myFixLon = lon
        val myNumNow = h.myRadioNum()
        if (myNumNow != null && GtGroupMode.on.value) {
            // my cart as a CoT message, through the SAME path as every other cart (Fred 17:16)
            val myId = nodeId(myNumNow)
            val prevMine = carts[myId]
            val fixMs = loc?.timeMs?.takeIf { it > 0L } ?: now
            val msg = CommMessage(
                uid = "MESHTASTIC-" + myId, type = "a-f-G-U-C", how = "m-g",
                timeMs = fixMs, startMs = fixMs, staleAtMs = now + everyMs,
                point = CotPoint(lat, lon, haeM = loc?.takeIf { it.hasAltitude }?.altitudeM, ceM = null, leM = null),
                // CODE RULE 1 (callsign): the board's name for my cart, else the radio name table, else the id
                callsign = prevMine?.callsign ?: (h.memberName(myNumNow.toString()) ?: myId),
                role = Role.RIDER,   // display role comes from the role store / check-in (cartFromMessage)
                team = "Cyan",
                track = loc?.takeIf { it.hasSpeedAndBearing }?.let { CotTrack(it.speedMps.toDouble(), it.bearingDeg.toDouble()) },
                batteryPct = prevMine?.battery_pct,   // the radio's battery, as last shown
                groupTrack = null,
            )
            message(msg, fromTablet = true)
            return
        }
        // no radio known, or Android only (group awareness off): the existing tablet cart below
        val alt = ((loc?.altitudeM ?: 0.0) * 3.28084).toInt()
        val spd = (loc?.speedMps ?: 0f) * 2.23694f
        val hdg = loc?.bearingDeg ?: 0f
        var cart = myTabletCart(lat, lon, alt, spd, hdg, loc, now)
        if (loc == null) {
            val prevMe = carts[cart.nodeId]
            cart = cart.copy(speed_mph = prevMe?.speed_mph ?: 0f, heading_deg = prevMe?.heading_deg ?: 0f,
                tabletLat = lat, tabletLon = lon, tabletFixMs = now)
        }
        carts[cart.nodeId] = cart
        // MYTRACKMSG-2026-10-18: the tablet-only path (no radio known / group awareness off) feeds the queue too -- a rider without a radio sees his track
        h.onTabletCart(cart, lat, lon, now)
        recompute(now)
    }

    /** COTBOARD-2026-10-15 (T5.4a-2): a CoT message was received -- the board's input. Was onBoardMessage. */
    fun message(msg: CommMessage, fromTablet: Boolean = false) {   // MYCARTMSG-2026-10-15: fromTablet = my cart from the tablet's GPS
        if (!GtGroupMode.on.value) return                                // Android only: no radios
        // the radio number from the uid (MESHTASTIC-!<node id>, the comm side's rule). CODE RULE 1: null = not a radio we know how to read
        val num = msg.uid.removePrefix("MESHTASTIC-!").toLongOrNull(16)?.toInt() ?: return
        val myNum = h.myRadioNum()
        // MYCARTRADIO-2026-10-18 (Fred 10-18 09:34): MY RADIO'S FIX ALWAYS WINS; the tablet is the fallback when there is no radio fix.
        val nowMine = h.nowMs()
        if (!fromTablet && num == myNum) {
            // a stored position replayed at connect is OLD (A3) -> not a fix; the report still counts as heard on the board below
            val rp = msg.point   // ROLEPOS-2026-10-19: keep the position with the time
            if (rp != null && msg.timeMs > nowMine - 60_000L) { myRadioFixMs = nowMine; myRadioLat = rp.latitude; myRadioLon = rp.longitude
                if (GtGroupMode.on.value) RideStats.onMine(nowMine, rp.latitude, rp.longitude) }   // STATSPANEL-2026-10-20
        }
        if (!fromTablet) h.onPolyline(num, myNum, msg, nowMine)   // POLYLINE-2026-10-20: the lead's dead air + its own fixes
        if (fromTablet && myNum != null && !h.tabletHasGps() && h.linkTalking() && nowMine - myRadioFixMs < 45_000L) return   // the radio is driving my cart (ONEFEED-2026-10-19: only on a tablet without GPS)
        val id = nodeId(num)
        val now = h.nowMs()
        // ONEFEED-2026-10-19 (Fred 10-19 12:05/12:21): on a tablet WITH GPS my radio's own CoT does not move my cart (it is still heard; on a tablet
        // without GPS it still feeds the recorder below). My cart is the Android feed's CoT message (fromTablet).
        val skipMine = !fromTablet && num == myNum && h.tabletHasGps()
        val cart = if (skipMine) null else cartFromMessage(msg, num, now, myNum, h.tabletFix(), { carts[it] }, speedStart, speedLast)
        if (!skipMine) { if (cart == null) carts.remove(id) else carts[id] = cart }
        // LEADTRACKBOARD-2026-10-18 / RADIOTRACK-2026-10-15: the lead-track queue and the recorder -- the platform's (h.onReal)
        h.onReal(cart, id, num, myNum, msg, now)
        recompute(now)
    }

    /** EVERY message: status for every cart from the time since it was last heard, order, lead / tail, distances. No timer. Was boardRecompute. */
    fun recompute(now: Long) {
        val mine = h.myCartId()
        if (mine != "!phone") carts.remove("!phone")                // my radio identified: the tablet-only id is gone
        // Group awareness OFF = Android mode = my cart only -- a board rule, applied on EVERY payload (Fred 13:09).
        if (!GtGroupMode.on.value && carts.keys.any { it != mine }) {
            carts.keys.retainAll { it == mine }; speedStart.keys.retainAll { it == mine }; speedLast.keys.retainAll { it == mine }
            gtLogger("TICKSHADOW").i { "board: group awareness off -- my cart only (${carts.size})" }
        }
        // ADMITWINDOW-2026-11-20 v4 (Fred 11-20 12:19): "when we populate the map and the cart array which populates the map
        // the radio has to be heard from within the time period on the slider's setting. that means we need to retrieve the
        // values from the node database and compare."  THE CART ARRAY IS THE NODE DATABASE INTERSECTED WITH THE WINDOW.
        // The clock is node.lastHeard, reached through members() as Member.lastHeardMs. Not the cart's own report clock: a parked
        // cart sends no position packets (smart broadcast, RADIODIST30). CODE RULE 2: compared here, at the point of contact.
        val nodes = run {
            val floorMs = now - h.admissionWindowHours() * 3_600_000L
            // ADMITWINDOW-2026-11-20 v5: group awareness OFF -> MY CART ONLY (ANDROIDMODE1-2026-10-14): the node database is not read.
            if (!GtGroupMode.on.value) return@run listOfNotNull(carts[mine])
            val members = runCatching { h.members() }.getOrNull().orEmpty()
            val admitted = members.mapNotNull { m ->
                val num = m.id.toLongOrNull()?.toInt() ?: return@mapNotNull null
                (nodeId(num)) to m
            }.filter { (_, m) -> m.lastHeardMs >= floorMs }
            val out = ArrayList<GtConvoyNode>()
            carts[mine]?.let { out.add(it) }                            // MY CART IS NEVER DROPPED
            val removed = h.removedCarts()
            for ((nodeId, m) in admitted) {
                if (nodeId == mine) continue
                if (nodeId in removed) continue                         // CARTACTIVE-2026-09-30: removed on this tablet
                val existing = carts[nodeId]
                // an existing cart was built from a CoT message and carries more (speed window, roles) -- keep it, but take the
                // node database's position when the cart has none yet.
                out.add(when {
                    existing == null -> cartFromMember(nodeId, m)
                    existing.latitude == 0.0 && existing.longitude == 0.0 && m.latitude != null && m.longitude != null ->
                        existing.copy(latitude = m.latitude!!, longitude = m.longitude!!)
                    else -> existing
                })
            }
            h.logcat("ADMITWINDOW", "window " + h.admissionWindowHours() + " hr -> " + out.size + " cart(s) from " +
                members.size + " node(s) in the node db: " + members.joinToString("; ") { m ->
                    m.id + " " + m.callsign + " heard " + ((now - m.lastHeardMs) / 60_000L) + " min ago" +
                        (if (m.latitude == null) " NO POSITION" else "") +
                        " -> " + (if (m.lastHeardMs >= floorMs) "IN" else "OUT")
                })
            out
        }
        // LEADBOARD-2026-10-15 (T5.4b, ROLETICK moved): a cart reporting Leader is the lead -- set through setLeadCart only when it differs.
        // No Leader reported -> the lead keeps its value (as before). The tail comes from roles below (tail_gunner), as before.
        val reportedLeader = nodes.firstOrNull { it.rideRole == "leader" }?.nodeId
        if (reportedLeader != null) {
            if (reportedLeader != h.lockedLeadId()) {
                h.setLead(reportedLeader)
                gtLogger("ROLEREPORT").i { "LEADBOARD-2026-10-15 applied at ${h.nowMs()}: lead = " + reportedLeader }
            }
            reportedLeadId = reportedLeader   // LEADCLEAR-2026-10-15
        } else if (reportedLeadId != null && h.lockedLeadId() == reportedLeadId) {
            // LEADCLEAR-2026-10-15 (Fred 13:19): the Leader dropped the role and nobody claims it -> NO lead (a REC pick is never cleared here)
            h.setLead(null)
            gtLogger("ROLEREPORT").i { "LEADCLEAR-2026-10-15: no Leader reported any more -- lead " + reportedLeadId + " cleared" }
            reportedLeadId = null
        }
        // ADMITWINDOW-2026-11-20 v4: the engine sees only positioned carts; one with no position is appended after, convoyPosition 0.
        val positioned = nodes.filter { it.latitude != 0.0 || it.longitude != 0.0 }
        val unpositioned = nodes.filter { it.latitude == 0.0 && it.longitude == 0.0 }
        state = (if (positioned.isEmpty()) GtConvoyEngine.ConvoyState.empty() else GtConvoyEngine.compute(
            nodes = positioned, myCartId = mine, nowMs = now,
            leadLocked = h.leadLocked(), lockedLeadNodeId = h.lockedLeadId(),
            tailNodeId = positioned.firstOrNull { it.rideRole == "tail_gunner" }?.nodeId))
            .let { st -> if (unpositioned.isEmpty()) st else st.copy(nodes = st.nodes + unpositioned.map { it.copy(convoyPosition = 0) }) }
        run {   // BOARDSHOW2-2026-10-15: the screen draws from the board -- updated only when something VISIBLE changed
            val sig = state.nodes.sortedBy { it.nodeId }.map { listOf<Any?>(it.nodeId, it.latitude, it.longitude, it.status, it.isLead, it.callsign, it.rideRole) }
            if (sig != shownSig) { shownSig = sig; h.show(state) }
            h.refreshed(state)   // TICKSMALL ridingGroup + PANELBOARD open cart panel, every payload
        }
    }

    /**
     * ADMITWINDOW-2026-11-20 v4: a cart built from the NODE DATABASE (Member), for a radio heard inside the admission window
     * that has not yet produced a CoT message on this board. CODE RULE 1 on every null below: the transport did not report that value.
     */
    fun cartFromMember(nodeId: String, m: Member): GtConvoyNode = GtConvoyNode(
        nodeId = nodeId,
        callsign = m.callsign,
        latitude = m.latitude ?: 0.0,            // 0,0 = this radio has sent no position: listed, and no map path draws it
        longitude = m.longitude ?: 0.0,
        altitude_m = m.altitudeM ?: 0,
        heading_deg = m.headingDeg ?: 0f,
        battery_pct = m.batteryPct ?: 100,
        snr_db = m.snr ?: 0f,
        lastSeenMs = m.lastHeardMs,              // the radio's clock -- the value the window was compared against
        rideRole = "",                           // no TAK ride role until this radio reports one
    )

    /** COTBOARD-2026-10-15: the board's display rules READING CoT. CODE RULE 1 (return): null = not shown. */
    fun cartFromMessage(
        msg: CommMessage, num: Int, nowMs: Long, myNum: Int?, myTablet: GtBoardFix?,
        prev: (String) -> GtConvoyNode?,
        speedStart: MutableMap<String, Triple<Long, Double, Double>>, speedLast: MutableMap<String, Float>,
    ): GtConvoyNode? {
        val nodeId = nodeId(num)
        if (nodeId in h.removedCarts() && num != myNum) return null   // CARTACTIVE-2026-09-30: removed on this tablet
        val p = msg.point
        val prevPos = prev(nodeId)?.takeIf { it.latitude != 0.0 || it.longitude != 0.0 }?.let { Pair(it.latitude, it.longitude) }
        val rideStart = h.rideStartMs()
        val latLon: Pair<Double, Double> = if (p != null) {
            // stale rebroadcast (fix older than the ride start): keep the previous position, else the reported one (RECSTALE3)
            val isStale = rideStart > 0L && msg.timeMs > 0L && msg.timeMs < rideStart
            if (isStale) prevPos ?: Pair(p.latitude, p.longitude) else Pair(p.latitude, p.longitude)
        } else if (num != myNum) {
            prevPos ?: return null                                       // LINKFIX: others -- the previous position, else not shown
        } else {
            val phone = myTablet ?: return null                          // MY radio without a position: the tablet's GPS
            if (phone.lat == 0.0 && phone.lon == 0.0) return null
            Pair(phone.lat, phone.lon)
        }
        val windowMph = run {   // the 60-second window, as cartFromMember
            val windowStart = speedStart[nodeId]
            if (windowStart == null) {
                speedStart[nodeId] = Triple(nowMs, latLon.first, latLon.second); 0f
            } else {
                val (startMs, startLat, startLon) = windowStart
                if (nowMs - startMs >= 60_000L) {
                    val speed = GtConvoyEngine.haversineMiles(startLat, startLon, latLon.first, latLon.second) * 60f
                    speedLast[nodeId] = speed
                    speedStart[nodeId] = Triple(nowMs, latLon.first, latLon.second)
                    speed
                } else speedLast[nodeId] ?: 0f
            }
        }
        val radioMph = msg.track?.speedMps?.let { (it * 2.23694).toFloat() }   // CODE RULE 1: null = the radio sent no ground_speed
        val mine = num == myNum
        return GtConvoyNode(
            nodeId = nodeId,
            callsign = msg.callsign,
            // ROLESHOW-2026-10-15 (Fred 13:07): roles only while THIS tablet is checked in -- otherwise the cart shows without a role
            rideRole = if (!h.checkedIn()) "" else h.rideRole(num).ifBlank { if (mine) h.checkInRole() else "" },   // OWNROLE (as cartFromMember)
            latitude = latLon.first,
            longitude = latLon.second,
            altitude_m = ((p?.haeM ?: 0.0) * 3.28084).toInt(),          // feet (the field is misnamed); radios send sea level (COTMSG log)
            speed_mph = radioMph ?: windowMph,
            heading_deg = msg.track?.courseDeg?.toFloat() ?: 0f,
            battery_pct = msg.batteryPct ?: 0,
            radioLat = if (mine) p?.latitude else null, radioLon = if (mine) p?.longitude else null,
            radioFixMs = if (mine) msg.timeMs else null,
            tabletLat = if (mine) myTablet?.lat else null, tabletLon = if (mine) myTablet?.lon else null,
            tabletFixMs = if (mine) myTablet?.let { if (it.timeMs > 0L) it.timeMs else nowMs } else null,
            lastSeenMs = nowMs,
            prevSeenMs = prev(nodeId)?.lastSeenMs ?: 0L,   // PANELGAP-2026-10-15: the previous report's time (0 = first report)
            cotType = msg.type,
            timestampUtc = GtTime.instantTextMs(nowMs)
        )
    }

    /** HEARDBOARD-2026-10-14: my cart from the TABLET (Android mode / Android data). CODE RULE 1: loc null = no live fix. */
    fun myTabletCart(lat: Double, lon: Double, alt: Int, spd: Float, hdg: Float, loc: GtBoardFix?, nowMs: Long): GtConvoyNode = GtConvoyNode(
        nodeId = h.myCartId(),   // LINKFIX-2026-10-03: the SAME cart id in both modes (my radio's, else !phone)
        // TICKDATA-2026-09-28 (Fred): the rider's callsign and the check-in's role.
        callsign = h.callsign(),
        rideRole = h.checkInRole(),
        latitude = lat,
        longitude = lon,
        altitude_m = alt,
        speed_mph = spd,
        heading_deg = hdg,
        battery_pct = 100,
        lastSeenMs = nowMs,
        status = GtConvoyStatus.ACTIVE,
        tabletLat = loc?.lat, tabletLon = loc?.lon,   // HEARDSWITCH-2026-10-13: my cart's tablet fix (recorded)
        tabletFixMs = loc?.let { if (it.timeMs > 0L) it.timeMs else nowMs }
    )
}
