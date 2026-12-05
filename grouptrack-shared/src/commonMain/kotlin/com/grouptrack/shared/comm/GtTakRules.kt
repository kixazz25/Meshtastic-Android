package com.grouptrack.shared.comm

import com.grouptrack.comm.Role

/**
 * TAKRECV-2026-12-03 (Fred 20:34 "so we know we are exchanging positions") -- THE TAK V1 RECEIVE RULES, shared.
 *
 * Moved as RULES (plain data in, decision out) from Android's MeshDataHandlerImpl.handleTakPosition (TAKPOS-2026-09-24) and
 * MeshTakTranslator.roleFromName (COMMRECV-2026-10-08); the decoding of the wire packet stays with each platform's protos.
 * Each rule keeps its name and owner:
 *   TAKDUP-2026-09-26     every report arrives twice (compressed over the air + the receiving radio's readable copy): use the readable one
 *   OWNTAKPOS-2026-10-16  EXCEPT my own radio's: it reaches me only compressed; the PLI numbers are readable, so my own is used
 *   RADIONAMES-2026-10-03 the readable callsign is that radio's name last used
 *   TAKROLE-2026-09-28 / ROLEREPORT-2026-09-29 / ROLECHANGE-2026-09-29  keep ONLY GroupTrack's roles (TeamLead, RTO, ForwardObserver,
 *                         HQ = "now a Rider"); TeamMember (the radios' own reports) and others never erase a role
 *   ROLEPOSDROP-2026-10-27 a GroupTrack ROLE report (special role, no battery status) carries an old position -- role kept, position not used
 * TAKSHARE-2026-12-05: the receive rules themselves are GtTakReceive.onTakV1 (Android's MeshDataHandlerImpl lines, moved as is); this file
 * keeps the role-name tables only.
 */
object GtTakRules {
    /** GroupTrack's four role names on the wire (MeshTakTranslator.memberRole, read the other way). */
    val RIDE_ROLE_NAMES = setOf("TeamLead", "RTO", "ForwardObserver", "HQ")

    /** COMMRECV-2026-10-08: a TAK role NAME -> the ride role; anything else (TeamMember, none) = null = a bare radio. */
    fun roleFromName(name: String?): Role? = when (name) {
        "TeamLead" -> Role.LEADER
        "RTO" -> Role.MIDDLE
        "ForwardObserver" -> Role.TAIL_GUNNER
        "HQ" -> Role.RIDER
        else -> null
    }

    /** ROLESEND-2026-12-04: the wire NAME of a ride role -- MeshTakTranslator.memberRole's table (LEADER -> TeamLead ...).
     *  MESHSHARE-2026-12-05: MeshTakTranslator is deleted -- this is the one table; the shared GtMeshMessaging sends with it. */
    /** ROLEREAD-2026-12-04: the board's ride-role name for a reported role -- moved verbatim from ConvoyViewModel.takRideRole
     *  (COMMRECV-2026-10-08). CODE RULE 1: null = this radio has reported no GroupTrack role -> "" (a bare radio, TAKROLE's default). */
    fun rideRoleName(role: Role?): String = when (role) {
        Role.LEADER -> "leader"
        Role.MIDDLE -> "middle"
        Role.TAIL_GUNNER -> "tail_gunner"
        Role.RIDER -> "rider"
        null -> ""
    }

    fun memberRoleName(role: Role): String = when (role) {
        Role.LEADER -> "TeamLead"
        Role.MIDDLE -> "RTO"
        Role.TAIL_GUNNER -> "ForwardObserver"
        Role.RIDER -> "HQ"
    }
    // TAKSHARE-2026-12-05: take() / Take -- this file's copy of the receive rules -- removed: Android's own lines are the shared GtTakReceive.
}
