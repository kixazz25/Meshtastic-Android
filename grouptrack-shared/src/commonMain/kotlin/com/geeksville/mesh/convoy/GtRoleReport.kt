package com.geeksville.mesh.convoy

import com.grouptrack.comm.CommMessage
import com.grouptrack.comm.CommMessaging
import com.grouptrack.comm.CommResult
import com.grouptrack.comm.CotPoint
import com.grouptrack.comm.GroupTrackDetail
import com.grouptrack.comm.Role
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.settings.GtGroupMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ROLESEND-2026-12-04 -- THE ROLE REPORTS, shared (radio list step 3; Fred 12-03 21:19 "port the rules, no process changes").
 *
 * MOVED VERBATIM from ConvoyViewModel.startRoleReports (ROLECHANGE / OWNROLE / ROLEPOS / ROLEBTN / ROLEWINDOW2 / GRPMODE / COMMSEND).
 * The only changes a move forces, each a value the platform hands in ([GtRoleReportHost]):
 *   myRadioNum()                         -> h.myRadioNum()
 *   commMessaging                        -> h.messaging
 *   checkIn.value?.callsign / profileCallsign -> h.callsign()   (the same fallback chain, in the host)
 *   checkIn.value?.rideId                -> h.rideId()
 *   rideStartTimeMs                      -> h.rideStartMs()
 *   System.currentTimeMillis()           -> h.nowMs()
 *   viewModelScope                       -> h.scope
 *   GroupMode.on (app)                   -> GtGroupMode.on (the same shared state GroupMode forwards to)
 *   roleReportJob?.cancel() at END / group off -> GtRoleReport.stop()
 */
interface GtRoleReportHost {
    fun myRadioNum(): Int?
    val messaging: CommMessaging
    fun callsign(): String
    fun rideId(): String
    fun rideStartMs(): Long
    fun nowMs(): Long
    val scope: CoroutineScope
}

object GtRoleReport {
    // CODE RULE 1: null = no report run in progress (a new check-in cancels the previous run).
    private var job: Job? = null

    fun stop() { job?.cancel() }

    fun start(h: GtRoleReportHost, rideRole: String) {
        // ROLECHANGE-2026-09-29 (Fred): every cart reports ONLY its own role. A rider who HELD a special role and now checks in (or
        // changes) as Rider RELEASES it: announced as HQ ("now Rider") so every tablet drops it. Riders otherwise never report.
        val myNum = h.myRadioNum()   // COMMIDENT-2026-10-09
        // COMMRECV-2026-10-08: the ride role in the Comm API's terms (LEADER/MIDDLE/TAIL_GUNNER/RIDER); the mesh translator
        // maps it to TAK (TeamLead/RTO/ForwardObserver/HQ) -- the same 2.7a table.
        val role = when (rideRole) {
            "leader" -> Role.LEADER
            "middle" -> Role.MIDDLE
            "tail_gunner" -> Role.TAIL_GUNNER
            else -> {
                val held = myNum?.let { h.messaging.reportedRole(it.toString()) }
                if (held == Role.LEADER || held == Role.MIDDLE || held == Role.TAIL_GUNNER) Role.RIDER
                else {
                    job?.cancel()
                    gtLogger("ROLEREPORT").i { "ROLEREPORT: role '$rideRole' -- riders do not report" }
                    return
                }
            }
        }
        // OWNROLE-2026-09-28 (Fred): MY role lives in the SAME store as everyone else's (against my own radio's number).
        if (!GtGroupMode.on.value) { gtLogger("ROLEREPORT").i { "GRPMODE-2026-10-13: group awareness off -- no role reports" }; return }
        myNum?.let { h.messaging.recordOwnRole(it.toString(), role) }   // COMMRECV-2026-10-08
        job?.cancel()
        val startedAt = h.nowMs()
        job = h.scope.launch {
            var n = 0
            while (true) {
                n++
                runCatching {
                    // ROLEPOS-2026-10-19 (Fred 10-19 13:07 "everybody else sees the radio"): the report carries MY RADIO'S own last position, never the
                    // tablet's (since ONEFEED my cart = the tablet -> it gave every other tablet a second, different position for my cart).
                    if (GtBoard.myRadioFixMs == 0L) { gtLogger("ROLEREPORT").w { "ROLEPOS-2026-10-19 ROLEREPORT #$n: no radio position yet -- skipped" }; return@runCatching }
                    val lat = GtBoard.myRadioLat
                    val lon = GtBoard.myRadioLon
                    val cs = h.callsign()
                    // COMMSEND-2026-10-08 (2.7b cycle 1 step 2a): the report is a CoT message handed to the Comm API; the mesh
                    // translator turns it into the same TAK V1 report on port 72 as before -- same bytes on the air.
                    val nowMs = h.nowMs()
                    val res = h.messaging.deliver(CommMessage(
                        uid = "GroupTrack-" + (myNum ?: 0),   // cycle 2: the rider's GroupTrack id (V1 does not carry a uid)
                        type = "a-f-G-U-C", how = "m-g",
                        timeMs = nowMs, startMs = nowMs, staleAtMs = nowMs + 90_000L,   // stale = 3 report intervals (not on the V1 wire)
                        point = CotPoint(lat, lon, null, null, null),
                        callsign = cs, role = role, team = "Cyan",
                        track = null, batteryPct = null,
                        groupTrack = GroupTrackDetail(h.rideId(), GroupTrackDetail.Kind.REPORT),
                    ))
                    if (res !is CommResult.Ok) {
                        gtLogger("ROLEREPORT").w { "ROLEREPORT #$n not sent: $res" }; return@runCatching
                    }
                    gtLogger("ROLEREPORT").i { "ROLEREPORT sent #$n at ${h.nowMs()}: $cs as $role" }
                }.onFailure { gtLogger("ROLEREPORT").w { "ROLEREPORT #$n not sent: ${it.message}" } }
                delay(if (n < 3) 5_000L else 30_000L)   // ROLEBTN-2026-09-29: the first three 5 s apart, then 30 s
                // THE SCHEDULE (Fred): until 3 minutes after REC; a change made DURING the ride: 3 minutes from the change.
                // No REC yet: keep going (capped at 4 hours). END cancels this job (stop()).
                val recAt = h.rideStartMs()
                // ROLEWINDOW2-2026-10-27 (Fred 14:21): until 2 minutes after REC (was 3), or 2 minutes after a change made during the ride.
                val endAt = if (recAt == 0L) startedAt + 4 * 3_600_000L else maxOf(recAt, startedAt) + 120_000L
                if (h.nowMs() >= endAt) break
            }
            gtLogger("ROLEREPORT").i { "ROLEREPORT: run complete ($n reports, $role)" }
        }
    }
}
