package com.grouptrack.shared.comm

import com.grouptrack.comm.Link
import com.grouptrack.comm.LinkHealth

/**
 * LINKRULES-2026-12-04 (Fred 10:48) -- THE RADIO-HEALTH RULES, shared: Android's MeshCommLink.healthStep (COMMHEALTH2-2026-10-11) as
 * RULES -- data in, decision out. Lines and numbers unchanged; each keeps its owner:
 *   HEALTHTRAFFIC-2026-10-16  talking = my own report within 45 s OR any radio traffic within 120 s (no GPS fix is not a dead link)
 *   SILENCE30S-2026-10-18     no activity at all for 30 s on a connected link = silent (RADIO_SILENT); 45 s = act
 *   GPSNOTFATAL-2026-10-18    recover only when the link is down / stuck, or silent 45 s -- never for a quiet radio on a live link
 *   LINKFIX / LINKFIX2 / LINKHB  act after 20 s not talking; 45 s between tries; CONNECTING 45 s = stuck; 3 tries, then every 2 min
 *   COMMBTOFF-2026-10-11      Bluetooth off: no reconnects and no tries counted (3 tries would tell the rider to FORGET a good radio)
 *   COMMRADIOOPS-2026-10-12   a settings apply restarts the radio on purpose: reconnects held ([holdReconnects])
 * The platform feeds traffic ([heard]), runs [step] every 5 s and does the act when [Step.reconnect] says so.
 * SYNC ITEM: Android still runs its own copy (MeshCommLink.healthStep); moving it onto these rules is SYNC-LINK.
 */
class GtLinkRules(private val log: (String) -> Unit) {
    class Step(val reconnect: Boolean, val health: LinkHealth)

    private var trafficMs = 0L
    private var wasConnected = false
    private var connectedAtMs = 0L
    private var connectedThisSession = false
    private var attempts = 0
    private var lastAttemptMs = 0L
    private var notTalkingSinceMs = 0L
    private var connectingSinceMs = 0L
    private var prevState: Link? = null
    private var prevSaved: String? = null
    private var btOffWas = false
    private var holdUntilMs = 0L
    private var applyingWas = false

    /** Radio traffic arrived (Android: a change of the radio's node list). */
    fun heard(nowMs: Long) { trafficMs = nowMs }
    /** COMMRADIOOPS-2026-10-12: a radio-settings apply is running -- hold reconnects. */
    fun holdReconnects(nowMs: Long, ms: Long = 90_000L) { holdUntilMs = maxOf(holdUntilMs, nowMs + ms) }

    /**
     * One 5-second step. CODE RULE 1: [ownTakMs] null = no own report yet (traffic decides); [saved] null / "" / "n" = no radio to
     * reconnect. [bluetoothOn] is asked only when it matters (Android reads the adapter each time).
     */
    fun step(now: Long, state: Link, ownTakMs: Long?, saved: String?, savedIsBluetooth: Boolean, bluetoothOn: () -> Boolean, unpaired: Boolean): Step {
        val connected = state == Link.CONNECTED
        if (connected && !wasConnected) { trafficMs = now; connectedAtMs = now; connectedThisSession = true }
        wasConnected = connected
        val ownFresh = ownTakMs != null && now - maxOf(ownTakMs, connectedAtMs) < 45_000L
        val silentMs = now - maxOf(trafficMs, ownTakMs ?: 0L, connectedAtMs)
        val silent = connected && silentMs >= 30_000L
        val talking = connected && !silent && (ownFresh || now - trafficMs < 120_000L)
        val silentLong = connected && silentMs >= 45_000L
        val needsRecovery = connectedThisSession && (!connected || silentLong)
        val btOff = !talking && saved != null && savedIsBluetooth && !bluetoothOn()
        if (btOff != btOffWas) { log(if (btOff) "Bluetooth off -- reconnects held" else "Bluetooth on -- reconnects resume"); btOffWas = btOff }
        if (btOff) { attempts = 0; notTalkingSinceMs = now; connectingSinceMs = 0L; lastAttemptMs = 0L }
        val applying = now < holdUntilMs
        if (applying != applyingWas) { log(if (applying) "radio settings being applied -- reconnects held" else "settings apply over -- reconnects resume"); applyingWas = applying }
        if (applying) { attempts = 0; notTalkingSinceMs = now; connectingSinceMs = 0L; lastAttemptMs = 0L }
        var stuck = false
        var reconnect = false
        if (talking) {
            if (attempts > 0) log("radio talking again after $attempts reconnect(s)")
            attempts = 0; notTalkingSinceMs = 0L; connectingSinceMs = 0L
        } else {
            if (state != prevState || saved != prevSaved) { notTalkingSinceMs = now; prevState = state; prevSaved = saved }
            if (state == Link.CONNECTING) { if (connectingSinceMs == 0L) connectingSinceMs = now } else connectingSinceMs = 0L
            stuck = connectingSinceMs != 0L && now - connectingSinceMs >= 45_000L
            val waitConnecting = state == Link.CONNECTING && !stuck
            if (!waitConnecting) {
                if (notTalkingSinceMs == 0L) notTalkingSinceMs = now
                val act = !btOff && !applying && needsRecovery && !saved.isNullOrBlank() && saved != "n" &&
                    (stuck || silentLong || now - notTalkingSinceMs >= 20_000L) && now - lastAttemptMs >= 45_000L
                if (act) {
                    if (stuck) { log("connecting for ${(now - connectingSinceMs) / 1000} s -- stuck"); connectingSinceMs = 0L }
                    if (attempts < 3 || now - lastAttemptMs >= 120_000L) {
                        attempts++; lastAttemptMs = now
                        log("radio not talking -> reconnect $attempts ($saved)")
                        reconnect = true
                    }
                }
            }
        }
        val reason = when {
            talking -> null
            btOff -> "BLUETOOTH_OFF"
            unpaired && !connected -> "RADIO_UNPAIRED"
            stuck -> "CONNECT_TIMEOUT"
            state == Link.CONNECTING -> "CONNECTING"
            attempts >= 3 -> "RECOVERY_EXHAUSTED"
            connected -> "RADIO_SILENT"
            else -> "NOT_CONNECTED"
        }
        return Step(reconnect, LinkHealth(talking = talking, recovering = !talking && attempts > 0, attempts = attempts, reason = reason))
    }
}
