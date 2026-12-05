package com.geeksville.mesh.convoy

import com.grouptrack.comm.CommMessage
import com.grouptrack.comm.CommResult
import com.grouptrack.comm.GapPolyline
import com.grouptrack.comm.Member
import com.grouptrack.shared.concurrent.GtLock
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.settings.GtGroupMode
import com.grouptrack.shared.track.LeadCartProcess
import com.grouptrack.shared.track.Line
import com.grouptrack.shared.track.TrackGrounds
import com.grouptrack.shared.track.TrackPoint
import com.grouptrack.shared.track.WPoint
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * RIDESHARE-2026-12-05 (2.8b RESTART step 2) -- THE RIDING LAYER, shared: what a received report does to the ride.
 *
 * MOVED VERBATIM from app/.../convoy/ConvoyViewModel.kt (LEADTRACKBOARD-2026-10-18 ... RIDESTATS-2026-11-21):
 *   the receiving queue (TrackEntry, trackQueue) and its ONE consumer  -> [GtTrackEntry], [start]
 *   trackConsume / trackPublish (the LEAD CART routine, off-track, trim)  -> the same names here
 *   the LEADEST 1-second tick (the silent lead's estimate)                 -> [start]
 *   polyOnMessage / polyBuild / polySend / onGapPolylineReceived           -> the same names here
 *   boardHost.onReal / onTabletCart / onPolyline bodies                     -> [onReal] / [onTabletCart] / [onPolyline]
 *   the RideStats.onHeard feed (STATSPANEL-2026-10-20)                       -> [onMemberHeard]
 *   startGroupTrack's lead-track / my-track reset                            -> [newRide]
 *   the recorder's onTrackWritten -> my track (TRACKRULES-2026-10-19)        -> [onTrackWritten] / [endMyTrack]
 *   _offTrackIds, _routeTrailSegments, _leadTrackSegments, _gpsTrailSegments, _leadDots, _leadEstimate -> the flows below
 *
 * THE ONLY CHANGES are the ones a move forces, each a host value ([GtRideHost]) -- no new service, no new rule:
 *   System.currentTimeMillis()                     -> h.nowMs()
 *   _trackActive.value                             -> h.trackActive()
 *   lockedLeadNodeId / resolveMyCartId() / myRadioNum() -> h.lockedLeadId() / h.myCartId() / h.myRadioNum()
 *   checkIn.value?.role                            -> h.checkInRole()
 *   checkIn callsign ?: profileCallsign ?: "GroupTrack" -> h.polyCallsign()
 *   ConvoyConfig.OFF_TRACK_MILES                   -> h.offTrackMiles()
 *   gpsService?.useRadioGps == true && _routeRecording.value -> h.radioFixToRecorder();  gpsService?.onRadioPosition -> h.onRadioPosition
 *   commMessaging.deliverPolyline                  -> h.deliverPolyline        android.widget.Toast -> h.toast
 *   GroupMode.on.value                             -> GtGroupMode.on.value (GroupMode.on IS GtGroupMode.on)
 *   "!%08x".format(n)                              -> GtBoard.nodeId(n) (the same 8 hex digits)      "%02d".format(n) -> padStart(2, '0')
 *   ConcurrentHashMap / synchronizedSet / java.util.ArrayDeque -> guarded HashMap / HashSet ([lock]) / kotlin ArrayDeque (main thread only, as before)
 */
interface GtRideHost {
    fun nowMs(): Long
    fun trackActive(): Boolean
    fun lockedLeadId(): String?
    fun myCartId(): String
    fun myRadioNum(): Int?
    fun checkInRole(): String
    fun polyCallsign(): String
    fun offTrackMiles(): Double
    fun radioFixToRecorder(): Boolean
    fun onRadioPosition(lat: Double, lon: Double, altM: Double)
    suspend fun deliverPolyline(p: GapPolyline): CommResult
    fun toast(msg: String)
}

/** LEADTRACKBOARD-2026-10-18: one entry of the receiving queue (the ViewModel's TrackEntry, verbatim). */
sealed class GtTrackEntry {
    data class Real(val cartId: String, val p: TrackPoint, val rxMs: Long, val msgMs: Long, val isLead: Boolean, val isMine: Boolean) : GtTrackEntry()
    object Reset : GtTrackEntry()
    data class Poly(val cartId: String, val poly: List<Pair<TrackPoint, Long>>, val key: String) : GtTrackEntry()   // POLYLINE-2026-10-20
    data class Mine(val p: TrackPoint, val tMs: Long) : GtTrackEntry()   // MYCARTREC2B-2026-12-05: one of MY RECORDED points -> my cart's trim
}

object GtRide {
    lateinit var h: GtRideHost
    private lateinit var scope: CoroutineScope
    private val lock = GtLock()

    /** Installs the platform's values. Returns true so a platform can hold it in a val, as GtBoard.install. */
    fun install(host: GtRideHost): Boolean { h = host; return true }

    @Volatile private var radioTrackLastFixMs = 0L   // RADIOTRACK-2026-10-15: the last radio fix fed to the recorder (new fixes only)
    // POLYLINE-2026-10-20 THE LEAD'S SIDE: its own radio fixes (last 30 min) and when it last heard ANOTHER cart; the repeat still owed.
    private val polyOwnFixes = ArrayDeque<Triple<Long, Double, Double>>()
    @Volatile private var polyLastHeardMs = 0L
    private var polyRepeat: GapPolyline? = null   // CODE RULE 1: null = no repeat owed
    private var polyRepeatAfterMs = 0L
    private var trimLogMs = 0L   // TRIM-2026-10-20: the trim's log line at most every 30 s
    private val myTrim = com.grouptrack.shared.track.GtMyCartTrim()   // MYCARTREC2B-2026-12-05: my cart removes the lead trail it has passed
    private val polyApplied = HashSet<String>()   // receiver: polylines already applied (the repeat) -- under [lock]
    val leadDots = MutableStateFlow<List<TrackPoint>>(emptyList())   // receiver: gap-polyline points that fit no line
    private val trackQueue = Channel<GtTrackEntry>(Channel.UNLIMITED)
    // LEADEST-2026-10-20: the silent lead's estimated position (LeadEstimate.kt) -- the screen draws it; Ride statistics keep its error
    private val leadEst = LeadEstimate().also { e ->   // ESTGUIDE-2026-10-21: the known tracks and trails near the lead (~1.3 km around it)
        e.linesNear = { p -> val d = 0.012; val src = TrackGrounds.source
            src.tracksNear(p.lat - d, p.lon - d * 1.4, p.lat + d, p.lon + d * 1.4) + src.trailsNear(p.lat - d, p.lon - d * 1.4, p.lat + d, p.lon + d * 1.4) }
    }
    val leadEstimate = MutableStateFlow<LeadEstimate.Est?>(null)   // CODE RULE 1: null = the lead is not silent
    @Volatile private var estRoute: Pair<String, Line?>? = null   // CODE RULE 1: null = not looked up yet
    /** The DISPLAYED route as a Line (cached per id). CODE RULE 1: null = no route displayed, or it is gone from the database. */
    private fun estRouteNow(): Line? {
        val id = TrackGrounds.displayedRouteId ?: return null
        estRoute?.let { if (it.first == id) return it.second }
        val l = TrackGrounds.source.route(id); estRoute = Pair(id, l); return l
    }
    val leadCart = LeadCartProcess(updateFrequency = 1)   // TRACKRULES-2026-10-19: the LEAD CART routine (TrackRules.kt)
    // TRACKORDER-2026-10-18: the newest report time taken into the queue per cart -- an older position never draws a track backwards. Under [lock].
    private val trackLastMsgT = HashMap<String, Long>()
    val offTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val routeTrail = MutableStateFlow<List<GtConvoyEngine.LeadTrackSegment>>(emptyList())
    val leadTrack = MutableStateFlow<List<GtConvoyEngine.LeadTrackSegment>>(emptyList())
    val myTrail = MutableStateFlow<List<GtConvoyEngine.LeadTrackSegment>>(emptyList())
    @Volatile private var lastGpsLat: Double? = null   // TRACKRULES-2026-10-19: the last WRITTEN point of my track (set on the recorder's worker)
    @Volatile private var lastGpsLon: Double? = null

    /** The receiving queue's ONE consumer and the LEADEST tick -- started where ConvoyViewModel's init started them. */
    fun start(s: CoroutineScope) {
        scope = s
        // LEADTRACKBOARD-2026-10-18: the receiving queue's ONE consumer (background). The truth (last heard, status, lead) is already on the board.
        s.launch(Dispatchers.Default) {
            for (e in trackQueue) try { trackConsume(e) } catch (ex: Exception) { gtLogger("LEADTRACK").w { "LEADTRACKBOARD-2026-10-18: entry failed: " + ex.message } }
        }
        // LEADEST-2026-10-20: every second -- the silent lead's estimate (only while group awareness is on)
        s.launch(Dispatchers.Default) {
            while (true) {
                delay(1_000L)
                try {
                    // ESTREC-2026-10-20 (Fred 15:51): only while REC is on -- the lead's reports reach the estimate only through the lead-track queue
                    // (fed while REC is on); REC off = cleared at once and its memory reset (was: blinked forever after REC stopped)
                    val recOn = GtGroupMode.on.value && h.trackActive()
                    if (!recOn && leadEstimate.value != null) { leadEst.reset(); gtLogger("LEADEST").i { "ESTREC-2026-10-20 REC off -- estimate cleared" } }
                    val est = if (recOn) leadEst.tick(h.nowMs(), estRouteNow()) else null
                    if (est != null && leadEstimate.value == null) gtLogger("LEADEST").i { "LEADEST-2026-10-20 lead " + est.leadId + " silent " + est.silentMs / 1000 + " s -- " + (if (est.onRoute && est.moving) "moving along the route" else "blinking in place") }
                    if (est != null && (est.silentMs / 1000) % 15 == 0L) gtLogger("LEADEST").i { ("ESTVIEW-2026-10-20 vm: " + est.leadId + " est " + est.lat + "," + est.lon +
                        " last " + est.lastLat + "," + est.lastLon + " silent " + est.silentMs / 1000 + " s " + (if (est.onRoute) "on route" else "no route") + " " + (est.speedMps * 2.237).toInt() + " mph") }   // diagnostic
                    leadEstimate.value = est
                } catch (ex: Exception) { gtLogger("LEADEST").w { "LEADEST-2026-10-20 tick failed: " + ex.message } }
            }
        }
    }

    /** startGroupTrack: a new ride starts a new lead track and a new my track (LEADTRACKBOARD-2026-10-18, TRACKORDER-2026-10-18). */
    fun newRide() {
        routeTrail.value = emptyList()
        leadTrack.value = emptyList()
        myTrail.value = emptyList()
        lock.withLock { trackLastMsgT.clear() }   // TRACKORDER-2026-10-18
        trackQueue.trySend(GtTrackEntry.Reset)   // LEADTRACKBOARD-2026-10-18: a new ride starts a new lead track
    }
    /** LEADTRACKBOARD-2026-10-18: Android mode -- the board's lead track too. */
    fun reset() { trackQueue.trySend(GtTrackEntry.Reset) }

    /** STATSPANEL-2026-10-20: the ride statistics keep every report -- only while group awareness is on (Fred 10-20). */
    fun onMemberHeard(member: Member) {
        if (GtGroupMode.on.value) {
            val fresh = h.nowMs() - GtBoard.myRadioFixMs < 120_000L
            RideStats.onHeard(member, h.myRadioNum()?.toString(), if (fresh) GtBoard.myRadioLat else null, if (fresh) GtBoard.myRadioLon else null, h.nowMs())   // RIDESTATS-2026-11-21: the clock is the caller's
        }
    }

    /** boardHost.onReal -- the board's ride-recording lines for one real report. */
    fun onReal(cart: GtConvoyNode?, id: String, num: Int, myNum: Int?, msg: CommMessage, nowMs: Long) {
        val now = nowMs
        // LEADTRACKBOARD-2026-10-18: the REAL report into the receiving queue (REC on -- as the tick's lead track). A report without a point is not a move.
        val qp = msg.point
        if (cart != null && qp != null && h.trackActive() && msg.timeMs > lock.withLock { trackLastMsgT[id] ?: 0L }) {   // TRACKORDER-2026-10-18: newer only
            lock.withLock { trackLastMsgT[id] = msg.timeMs }
            trackQueue.trySend(GtTrackEntry.Real(id, TrackPoint(qp.latitude, qp.longitude), now, msg.timeMs, id == h.lockedLeadId(), id == h.myCartId()))
        }
        // RADIOTRACK-2026-10-15 (T5.4c, the tick's feed moved): my radio's NEW fix -> the track recorder (tablet without GPS, REC on), altitude in METRES
        val rp = msg.point
        if (num == myNum && rp != null && msg.timeMs != radioTrackLastFixMs && h.radioFixToRecorder()) {
            radioTrackLastFixMs = msg.timeMs
            h.onRadioPosition(rp.latitude, rp.longitude, rp.haeM ?: 0.0)   // CODE RULE 1: haeM null = no altitude sent -> 0
        }
    }
    /** boardHost.onTabletCart. MYTRACKMSG-2026-10-18: the tablet-only path (no radio known / group awareness off) feeds the queue too. */
    fun onTabletCart(cart: GtConvoyNode, lat: Double, lon: Double, nowMs: Long) {
        val now = nowMs
        if (h.trackActive()) trackQueue.trySend(GtTrackEntry.Real(cart.nodeId, TrackPoint(lat, lon), now, now, cart.nodeId == h.lockedLeadId(), true))
    }

    /** TRACKRULES-2026-10-19: the receiving queue's consumer -- the LEAD CART routine (TrackRules.kt) and off-track. One coroutine: no locking.
     *  My track is the recorder's (MyCartProcess); my cart's reports move my cart icon only. */
    private fun trackConsume(e: GtTrackEntry) {
        when (e) {
            is GtTrackEntry.Reset -> { leadCart.reset(); myTrim.reset(); offTrackIds.value = emptySet(); trackPublish(); leadEst.reset(); leadEstimate.value = null }   // LEADEST-2026-10-20; MYCARTREC2B: + my trim
            is GtTrackEntry.Mine -> {
                // TRIM-2026-10-20 / MYCARTREC2B-2026-12-05: my cart replaces the lead track behind me -- MY RECORDED point (device GPS) against the lead's line
                val cut = myTrim.trimTo(e.p, leadCart.screenLine(), leadCart.trimmedAtMs())
                if (cut != null) {
                    leadCart.showFrom(cut)
                    trackPublish()
                    if (e.tMs - trimLogMs >= 30_000L) { trimLogMs = e.tMs; gtLogger("LEADTRACK").i { "TRIM-2026-10-20 lead track shown from " + leadCart.trimmedAtMs() + " (UTC ms), " + leadCart.segments().size + " segs (MYCARTREC2B: from my recorded point)" } }
                }
            }
            is GtTrackEntry.Poly -> {   // POLYLINE-2026-10-20: the lead's gap polyline -> the lead track is pinned to it
                val ok = leadCart.onGapPolyline(e.cartId, e.poly)
                gtLogger("POLYLINE").i { ("POLYLINE-2026-10-20 lead " + e.cartId + " polyline " + e.key + " (" + e.poly.size + " points): " +
                    (if (ok) "lead track pinned, " + leadCart.dots().size + " dot(s)" else "NOT applied -- not this lead's track, or no track yet")) }
                if (ok) trackPublish()
            }
            is GtTrackEntry.Real -> {
                // 3 RECORDER: the ride detail JSON is written HERE (RIDEDETAIL, after the tick) -- the real report only, never my tablet's own GPS.
                if (e.isLead && !e.isMine) {
                    if (leadCart.onLeadReport(e.cartId, e.p, e.rxMs)) { trackPublish(); gtLogger("LEADTRACK").d { "TRACKRULES-2026-10-19: lead " + e.cartId + " written" } }
                    // LEADEST-2026-10-20: heard -> the estimate (if one was showing) ends; its error to the ride statistics
                    leadEst.onReport(e.cartId, e.p, e.rxMs, estRouteNow())?.let { o ->
                        gtLogger("LEADEST").i { "LEADEST-2026-10-20 heard after " + o.silentMs / 1000 + " s: estimate off by " + o.errorM.toInt() + " m (" + (if (o.onRoute) "on route" else "in place") + ", " + (o.speedMps * 2.237).toInt() + " mph)" }
                        if (GtGroupMode.on.value) RideStats.onEstimate(RideStats.RideLeadOutcome(o.tMs, o.silentMs, o.errorM, o.speedMps, o.onRoute, o.moving))   // RIDESTATS-2026-11-21
                    }
                    leadEstimate.value = null
                } else if (e.isMine) {
                    // MYCARTREC2B-2026-12-05: my cart's own RADIO reports no longer drive the trim -- my recorded points do (GtTrackEntry.Mine)
                } else {
                    // off-track: THAT cart against the lead track, when its own report arrives (Settings -> OFF_TRACK_MILES)
                    val d = leadCart.metresFromTrack(e.p)
                    val off = d != null && d > h.offTrackMiles() * 1609.344
                    val cur = offTrackIds.value
                    if (off != (e.cartId in cur)) offTrackIds.value = if (off) cur + e.cartId else cur - e.cartId
                }
            }
        }
    }
    /** TRACKRULES-2026-10-19: the map gets the WHOLE written lead track (R1: no location test, no trim). The cart icon is the board's. */
    private fun trackPublish() {
        val segs = leadCart.segments()
        routeTrail.value = segs
        leadTrack.value = segs
        leadDots.value = leadCart.dots()   // POLYLINE-2026-10-20
    }

    /** POLYLINE-2026-10-20 (Fred 10-20 13:46-14:45) THE LEAD'S SIDE. Dead air = the time the lead hears NO other cart (one cart heard = the hops
     *  relay to the rest). After at least 60 s of it, the first report heard from another cart sends ONE gap polyline: 20 points at EQUAL
     *  TIME steps across [last heard .. heard again], from the lead's own radio fixes; one repeat at the next report heard >= 10 s later.
     *  Not the lead: nothing sent. A stored report replayed at connect is not "heard". */
    fun onPolyline(num: Int, myNum: Int?, msg: CommMessage, now: Long) {
        if (myNum == null || msg.timeMs < now - 60_000L) return
        if (num == myNum) {
            val p = msg.point ?: return
            polyOwnFixes.addLast(Triple(now, p.latitude, p.longitude))
            while ((polyOwnFixes.firstOrNull()?.first ?: now) < now - 1_800_000L) polyOwnFixes.removeFirst()
            return
        }
        val last = polyLastHeardMs
        polyLastHeardMs = now
        val iLead = h.checkInRole() == "leader" || GtBoard.nodeId(myNum) == h.lockedLeadId()
        if (!iLead) { polyRepeat = null; return }
        if (last > 0L && now - last >= POLY_DEAD_AIR_MS) {
            val p = polyBuild(myNum, last, now) ?: return
            polyRepeat = p; polyRepeatAfterMs = now + 10_000L
            polySend(p, "sent")
        } else {
            val r = polyRepeat
            if (r != null && now >= polyRepeatAfterMs) { polyRepeat = null; polySend(r, "repeat") }
        }
    }
    private const val POLY_DEAD_AIR_MS = 60_000L   // POLYLINE-2026-10-20 (Fred 14:45 "60 seconds is a good even number"): a real loss
    /** POLYLINE-2026-10-20: 20 equal-time points across [t0, t1] from my own radio fixes (linear between fixes). CODE RULE 1: null = fewer than 2
     *  of my own fixes inside the window (my radio was not reporting) -- nothing honest to send. */
    private fun polyBuild(myNum: Int, t0: Long, t1: Long): GapPolyline? {
        val fx = polyOwnFixes.toList()
        val inside = fx.count { it.first in t0..t1 }
        if (inside < 2) {
            gtLogger("POLYLINE").w { "POLYLINE-2026-10-20 lead: dead air " + (t1 - t0) / 1000 + " s but only " + inside + " own fix(es) in it -- nothing sent" }
            return null
        }
        val step = (t1 - t0) / 19
        fun at(t: Long): Pair<Double, Double> {
            if (t <= fx.first().first) return Pair(fx.first().second, fx.first().third)
            if (t >= fx.last().first) return Pair(fx.last().second, fx.last().third)
            val i = fx.indexOfFirst { it.first >= t }
            val a = fx[i - 1]; val b = fx[i]
            val f = if (b.first == a.first) 0.0 else (t - a.first).toDouble() / (b.first - a.first)
            return Pair(a.second + (b.second - a.second) * f, a.third + (b.third - a.third) * f)
        }
        val pts = (0 until 20).map { at(t0 + it * step) }
        val cs = h.polyCallsign()
        return GapPolyline(myNum.toString(), cs, t0, step, pts.map { it.first }, pts.map { it.second })
    }
    private fun polySend(p: GapPolyline, what: String) {
        val secs = p.stepMs * 19 / 1000
        scope.launch {
            val r = h.deliverPolyline(p)
            gtLogger("POLYLINE").i { "POLYLINE-2026-10-20 lead " + what + ": dead air " + secs + " s, " + p.lats.size + " points -> " + r }
            if (what == "sent" && r is CommResult.Ok)
                h.toast("Gap polyline sent: " + (secs / 60) + ":" + (secs % 60).toString().padStart(2, '0') + " of dead air")
        }
    }
    /** POLYLINE-2026-10-20 THE RECEIVER: another cart's gap polyline. Shown as a pop-up (the field test); when it is the LEAD's and REC is on, the
     *  lead track is pinned to it (TrackRules pin). The repeat is recognised (same sender + start) and not applied twice. */
    fun onGapPolylineReceived(p: GapPolyline) {
        val num = p.senderUid.toIntOrNull() ?: return
        if (num == h.myRadioNum()) return
        val id = GtBoard.nodeId(num)
        val key = p.senderUid + "-" + p.t0Ms / 1000
        val first = lock.withLock { polyApplied.add(key) }
        val n = minOf(p.lats.size, p.lons.size)
        val secs = p.stepMs * (n - 1) / 1000
        val isLead = id == h.lockedLeadId()
        gtLogger("POLYLINE").i { ("POLYLINE-2026-10-20 received from " + id + " (" + p.callsign + "): " + n + " points over " + secs + " s" +
            (if (first) "" else " -- the repeat, already have it") + " lead=" + isLead + " rec=" + h.trackActive() + " group=" + GtGroupMode.on.value +
            " | lead's last point " + (h.nowMs() - (p.t0Ms + (n - 1) * p.stepMs)) + " ms before my clock (UTC ms: delivery + clock difference) " + "TRIM-2026-10-20") }
        if (!first) return
        h.toast("Gap polyline from " + p.callsign.ifBlank { id } + ": " + n + " points, " + (secs / 60) + ":" + (secs % 60).toString().padStart(2, '0'))
        if (!GtGroupMode.on.value || !h.trackActive() || !isLead || n < 2) return
        trackQueue.trySend(GtTrackEntry.Poly(id, (0 until n).map { Pair(TrackPoint(p.lats[it], p.lons[it]), p.t0Ms + it * p.stepMs) }, key))
    }

    /** TRACKRULES-2026-10-19 (Fred 10-19): my track = the points the recorder WROTE (MyCartProcess) -- the GPX and the screen are the same points. */
    fun onTrackWritten(written: List<WPoint>) {
        val add = ArrayList<GtConvoyEngine.LeadTrackSegment>()
        for (w in written) {
            val pLat = lastGpsLat; val pLon = lastGpsLon
            if (pLat != null && pLon != null) add.add(GtConvoyEngine.LeadTrackSegment(startLat = pLat, startLon = pLon, endLat = w.lat, endLon = w.lon, color = "#2E75B6"))
            lastGpsLat = w.lat; lastGpsLon = w.lon
        }
        if (add.isNotEmpty()) myTrail.value = myTrail.value + add
        // MYCARTREC2B-2026-12-05: each REAL recorded point (a fix, not a trail-shape or fill point) -> my cart's trim, while REC is on
        if (h.trackActive()) for (w in written) if (w.real) trackQueue.trySend(GtTrackEntry.Mine(TrackPoint(w.lat, w.lon), w.tMs))
    }
    /** The recorder stopped: the next track starts fresh (ConvoyViewModel stop: lastGpsLat = null; lastGpsLon = null). */
    fun endMyTrack() { lastGpsLat = null; lastGpsLon = null }
}
