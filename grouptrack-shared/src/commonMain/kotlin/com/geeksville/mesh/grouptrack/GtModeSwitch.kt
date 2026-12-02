package com.geeksville.mesh.grouptrack

import com.geeksville.mesh.convoy.RecordingState
import com.grouptrack.shared.settings.GtGroupMode
import com.grouptrack.shared.settings.GtRideSettings
import kotlin.math.roundToInt

/**
 * MODESWITCH-2026-12-01: Group mode on/off -- ONE rule on both platforms. The platform's own steps (store, radio link, and when OFF the
 * HUD, GRP Awareness and the other carts) arrive as [apply]; the platform's way of showing a message as [say].
 */
object GtModeSwitch {
    const val BLOCKED = "End the ride before changing mode."
    /** ATTACH3-2026-10-22: the mode changes only before a ride is recording -- checked in, or idle. */
    fun allowed(s: RecordingState): Boolean = s == RecordingState.CHECK_IN || s == RecordingState.IDLE
    /** GRPDEFAULTS-2026-11-22 (Fred 10:53): turning group awareness ON says which thresholds are in force. */
    fun thresholds(rs: GtRideSettings): String =
        "signal drop " + rs.signalDropMinutes().roundToInt() + " min · signal lost " + rs.signalLostMinutes().roundToInt() + " min"
    fun said(on: Boolean, rs: GtRideSettings): String =
        if (on) "Group mode on · " + thresholds(rs) else "Group mode off · my device only"
    /** The menu row: flips the mode when allowed, and says what happened. */
    fun toggle(recording: RecordingState, rs: GtRideSettings, apply: (Boolean) -> Unit, say: (String) -> Unit) {
        if (!allowed(recording)) { say(BLOCKED); return }
        val next = !GtGroupMode.on.value
        apply(next)
        say(said(next, rs))
    }
}
