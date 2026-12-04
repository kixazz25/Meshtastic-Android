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
 * ⇒ SYNC ITEM (inventory 12-03): Android still runs its own copy inside Meshtastic core; moving Android onto these rules is on the list.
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

    /** ROLESEND-2026-12-04: the wire NAME of a ride role -- MeshTakTranslator.memberRole's table (LEADER -> TeamLead ...). */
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

    /** What to take from one received TAK V1 report. */
    class Take(
        /** false = the compressed copy of another radio's report: nothing is taken (TAKDUP). */
        val use: Boolean,
        /** the readable callsign is this radio's name (RADIONAMES); false when compressed. */
        val name: Boolean,
        /** the role to keep, or null = keep the role it had (CODE RULE 1: null = this report carries no GroupTrack role). */
        val role: String?,
        /** the PLI is this radio's position, received now (false: ROLEPOSDROP, or no PLI). */
        val position: Boolean,
    )

    fun take(from: Int, myNum: Int?, compressed: Boolean, roleName: String?, hasStatus: Boolean, hasPli: Boolean): Take {
        if (compressed && from != myNum) return Take(use = false, name = false, role = null, position = false)   // TAKDUP / OWNTAKPOS
        val role = roleName?.takeIf { it in RIDE_ROLE_NAMES }                                                    // TAKROLE
        val roleReport = role != null && !hasStatus                                                              // ROLEPOSDROP
        return Take(use = true, name = !compressed, role = role, position = hasPli && !roleReport)
    }
}
