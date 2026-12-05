package com.geeksville.mesh.convoy

import com.grouptrack.shared.settings.GtGroupMode
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * RECSHARE-2026-12-05 (2.8b RESTART, patch 4b-1) -- THE REC PROCESS, shared: what REC and END do to the ride.
 *
 * MOVED VERBATIM from app/.../convoy/ConvoyViewModel.kt:
 *   startGroupTrack()  (TRACK START: identity once, LEADCLEAN-2026-09-29's lead rule, REC active, following on)
 *   stopGroupTrack()   (END: REC off, following off, lead cleared, the ride's roles and role reports end, no ride)
 *   setLeadCart()      (the lead identity: lockedLeadNodeId + _leadLockedFlag + _leadLocked + the log line)
 *   their state: _trackActive, lockedLeadNodeId, _leadLockedFlag, _leadLocked, rideStartTimeMs -> the members below
 * The iPad ran none of startGroupTrack (no LEADCLEAN) and a partial END after the name form; both platforms now run this.
 *
 * THE ONLY CHANGES are the ones a move forces, each a host value ([GtRecHost]) -- no new rule:
 *   System.currentTimeMillis() -> h.nowMs()           myRadioNum() -> h.myRadioNum()          "!%08x".format(n) -> GtBoard.nodeId(n)
 *   _myCartId.value = id / _myCartId.value  -> h.lockMyCartId(id) / h.myCartId()
 *   _autoPan.value = on        -> h.setAutoPan(on)    _convoyState.value.nodes -> h.shownNodes()
 *   commMessaging.clearRoles() -> h.clearRoles()      convoyLog(..) -> h.log(..)       the FOLLOWLOG line (it names its caller) -> h.followLog(..)
 *   GroupMode.on.value         -> GtGroupMode.on.value (GroupMode.on IS GtGroupMode.on)
 */
interface GtRecHost {
    fun nowMs(): Long
    fun myRadioNum(): Int?
    fun lockMyCartId(id: String)
    fun myCartId(): String
    fun setAutoPan(on: Boolean)
    fun shownNodes(): List<GtConvoyNode>
    fun clearRoles()
    fun log(msg: String)
    fun followLog(msg: String)
}

object GtRec {
    lateinit var h: GtRecHost

    /** Installs the platform's values. Returns true so a platform can hold it in a val, as GtBoard.install. */
    fun install(host: GtRecHost): Boolean { h = host; return true }

    /** _trackActive: REC on (from TRACK START to END, through pause and sleep). */
    val trackActive = MutableStateFlow(false)
    // ── Lead lock state ──
    @Volatile var leadLockedFlag: Boolean = false
    // The locked lead node ID — set by user via lead selection dialog before ride start
    @Volatile var lockedLeadId: String? = null
    val leadLocked = MutableStateFlow(false)
    @Volatile var rideStartMs: Long = 0L  // Unix ms when startGroupTrack() was called

    fun startGroupTrack() {
        // COMMNAMES-2026-10-11: the name table is kept (and written on every real change) by the comm side -- no save at RECORD.
        GtRide.newRide()   // RIDESHARE-2026-12-05: lead track, my track, report order, Reset -- the shared GtRide
        rideStartMs = h.nowMs()

        // IDENTITY: Set _myCartId ONCE — my radio node from Meshtastic, or !phone if no radio
        val myNum = h.myRadioNum()   // COMMIDENT-2026-10-09
        h.lockMyCartId(if (myNum != null) GtBoard.nodeId(myNum) else "!phone")
        val nodes = GtBoard.carts.values.toList()   // TICKREMOVE-2026-10-20: the board's carts (the carts the screen shows) -- was the tick's readLiveNodes()

        // LEADCLEAN-2026-09-29 (Fred): the lead comes from a Leader report (the tick) or the rider's pick at REC -- nothing
        // else. Only a solo ride leads itself: one cart -> it, none -> my cart. Several carts and no lead -> it stays
        // EMPTY (REC asks -- RECLEAD). The old automatic "several carts -> my cart" pick is removed.
        if (lockedLeadId == null) {
            when {
                nodes.size == 1 -> setLeadCart(nodes[0].nodeId)
                nodes.isEmpty() -> setLeadCart(h.myCartId())
                else -> h.log("TRACK START: several carts and no lead -- left empty (REC asks)")
            }
        }

        // TRACK: Activate AFTER identity and lead are locked
        trackActive.value = true
        h.setAutoPan(true)   // autoPan ON during recording
        h.followLog("FOLLOWLOG following ON by TRACK START (REC) -- REC started by")   // FOLLOWLOG-2026-11-03
        h.log("TRACK START: myCart=${h.myCartId()} lead=$lockedLeadId nodes=${nodes.size}")
    }

    fun stopGroupTrack() {
        trackActive.value = false
        h.setAutoPan(false)   // autoPan OFF when recording stops
        leadLockedFlag = false
        lockedLeadId = null
        if (GtGroupMode.on.value) h.clearRoles()   // GRPMODE-2026-10-13 · COMMRECV-2026-10-08 (via the Comm API) · LEADCLEAN-2026-09-29 (Fred): END -- the ride's roles end with the ride (the lead is cleared above)
        leadLocked.value = false
        rideStartMs = 0L
        GtRoleReport.stop()   // ROLECHANGE-2026-09-29 (Fred): END -- the role reports stop with the ride (ROLESEND-2026-12-04: shared)
    }

    fun setLeadCart(nodeId: String?) {
        if (nodeId != null) {
            lockedLeadId = nodeId
            leadLockedFlag = true
            leadLocked.value = true
            val name = h.shownNodes().firstOrNull { it.nodeId == nodeId }?.callsign ?: nodeId
            h.log("LEAD SET: $name manually assigned as lead cart")
        } else {
            lockedLeadId = null
            leadLockedFlag = false
            leadLocked.value = false
            h.log("LEAD CLEARED: no lead assigned")
        }
    }
}
