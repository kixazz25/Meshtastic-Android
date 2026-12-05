// SEAM2PATHS-2026-11-16: Context.cacheDir/filesDir -> the shared storage socket
package com.geeksville.mesh.convoy

import androidx.lifecycle.ViewModel
import android.content.Context
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted   // REPORTNOW-2026-10-13
import kotlinx.coroutines.flow.stateIn   // REPORTNOW-2026-10-13
import kotlinx.coroutines.launch
// CLEANDEAD-2026-10-14: the Meshtastic imports removed (profile use cases, node / config repositories, DeviceProfile)
// COMMREPORT-2026-10-12: RadioOps no longer used here -- the GPS interval goes through CommMessaging.setReporting (P4.4)
import javax.inject.Inject
import com.grouptrack.shared.log.gtLogger
import com.geeksville.mesh.grouptrack.GtPathsAndroid

/**
 * HUD display modes — IMP-001 Task 4.1
 */
enum class HudMode {
    GROUP,      // UNITS · ACTIVE · LOST · SPAN · LEAD · TAIL
    MY_CART,    // Speed · Heading · Battery · Altitude · Proximity
    NODE,       // All 22 properties for tapped marker
    COLLAPSED,  // Pill: node count + LOST count. Map maximized.
    HIDDEN      // HUDHIDE-2026-11-01 (Fred 18:10): View: No HUD -- no HUD, no GPS line; the CONTACT LOST banner still shows
}

/**
 * RideState — three operating modes controlling map display, survey, and track donation.
 */
enum class RideState {
    SOLO,
    CONVOY,
    ORGANIZED
}

@HiltViewModel
// T6A-2026-10-20: T6a clean-up (diagnostic logs, lead-only plumbing, TICK_MS) done. TICKREMOVE-2026-10-20 (T5.5): the 5-second tick is gone -- every display duty runs on the message that brings it (the board).
class ConvoyViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val settingsRepository: ConvoySettingsRepository,
    private val commConfig: com.grouptrack.comm.CommConfig, // COMMCONFIG-2026-10-12: the radio configurator, through the Comm API
    private val commMessaging: com.grouptrack.comm.CommMessaging, // COMMSEND-2026-10-08: TAK out through the Comm API
    private val commMenus: com.grouptrack.comm.CommMenus, // COMMMENUS-2026-10-08: Meshtastic menus opened by request
    private val commIdentity: com.grouptrack.comm.CommIdentity, // COMMIDENT-2026-10-09: this radio through the Comm API
    private val commLink: com.grouptrack.comm.CommLink, // COMMLINK-2026-10-11: the radio link through the Comm API
) : ViewModel() {

    private val _convoyState = MutableStateFlow(GtConvoyEngine.ConvoyState.empty())
    val convoyState: StateFlow<GtConvoyEngine.ConvoyState> = _convoyState.asStateFlow()
    private val _rideState = MutableStateFlow(RideState.SOLO)
    val rideState: StateFlow<RideState> = _rideState.asStateFlow()
    private val _activeRide = MutableStateFlow<ConvoyEventConfig?>(null)
    val activeRide: StateFlow<ConvoyEventConfig?> = _activeRide.asStateFlow()
    // COMMIDENT-2026-10-09 (2.7b cycle 1 P1): THIS RADIO through the Comm API (CommIdentity) -- was Meshtastic's MyNodeInfo / Node.
    // CODE RULE 1: null = no radio has reported yet (no radio, or waiting for the link) -- the phone-only state.
    private val _myDevice = MutableStateFlow<com.grouptrack.comm.DeviceInfo?>(null)
    val myDevice: StateFlow<com.grouptrack.comm.DeviceInfo?> = _myDevice.asStateFlow()
    /** COMMLINK-2026-10-11 (2.7b P2.1): the radio link -- CONNECTED / CONNECTING / DISCONNECTED -- through the Comm API (CommLink). */
    val link: StateFlow<com.grouptrack.comm.Link> = commLink.link
    /** COMMHEALTH2-2026-10-11: the link's health from the comm side (talking, recovering, attempts, reason). */
    val health: StateFlow<com.grouptrack.comm.LinkHealth> = commLink.health
    /** COMMNAMES-2026-10-11: the name a radio in GRP Awareness's list last used (the comm side's table); null = not known. */
    fun rememberedRadioName(radioId: String, memberNum: Int?, bluetoothName: String): String? =
        commLink.radioName(radioId, memberNum?.toString(), bluetoothName)
    /** COMMLINKREQ-2026-10-11 (2.7b P2.2): the rider's radio requests, through the Comm API. A request never waits for its outcome --
     *  the link state shows it. forgetRadio reports back: true = forgotten; false = Android refused or not a pairing. */
    /** COMMRADIOS-2026-10-11: CONNECT or PAIR by id; [onFail] gets the reason when it did not work (the panel says so). */
    fun connectRadio(radioId: String, onFail: (String) -> Unit) {
        viewModelScope.launch {
            val r = commLink.connect(radioId); linkResult("connect", r)
            if (r is com.grouptrack.comm.CommResult.Failed) onFail(r.reason)
        }
    }
    /** COMMRADIOS-2026-10-11: the radio list (paired first) and the radio in use, from the comm side. */
    val radios: StateFlow<List<com.grouptrack.comm.RadioEntry>> = commLink.radios
    val selectedRadioId: StateFlow<String?> = commLink.selectedRadioId
    /** COMMRADIOS-2026-10-11: GRP Awareness opened -- look for radios nearby. CODE RULE 1: null = scanning; else why not. */
    /** NODESHARE-2026-12-04: the NODES screens' data (the comm service, NODESVC) -- the nodes heard since [sinceMs]. */
    fun activeNodes(sinceMs: Long): List<com.grouptrack.comm.CommNode> = commMessaging.activeNodes(sinceMs)
    fun startRadioScan(): String? = (commLink.startScan() as? com.grouptrack.comm.CommResult.Failed)?.reason
    fun stopRadioScan() { commLink.stopScan() }
    /** COMMBTOFF-2026-10-11: why the radio list cannot look for radios, LIVE. CODE RULE 1: null = nothing wrong. */
    val scanProblem: StateFlow<String?> = commLink.scanProblem
    fun disconnectRadio() { viewModelScope.launch { linkResult("disconnect", commLink.disconnect()) } }
    fun forgetRadio(radioId: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch { val r = commLink.forget(radioId); linkResult("forget", r); onResult(r is com.grouptrack.comm.CommResult.Ok) }
    }
    private fun linkResult(what: String, r: com.grouptrack.comm.CommResult) {
        gtLogger("CommLink").i { "COMMLINKREQ-2026-10-11: $what -> $r" }
    }
    /** This radio's node number, while the tick still reads the radio's node list (cycle 3 retires it). On the mesh the
     *  device id is the node number as text -- the same id the Comm API uses for members. */
    private fun myRadioNum(): Int? = _myDevice.value?.id?.toIntOrNull()
    /** The ride record's radio fields (V3 screens): hardwareId = "!xxxxxxxx" (the cart id form); deviceId = the hardware's
     *  own id. "unknown" / "" with no radio -- as before. */
    fun rideHardwareId(): String = myRadioNum()?.let { "!%08x".format(it) } ?: "unknown"
    fun rideDeviceId(): String = _myDevice.value?.deviceId ?: ""

    private val _hudMode = MutableStateFlow(HudMode.GROUP)
    val hudMode: StateFlow<HudMode> = _hudMode.asStateFlow()
    private val _pendingImportBanner = MutableStateFlow<String?>(null)
    val pendingImportBanner: StateFlow<String?> = _pendingImportBanner.asStateFlow()
    fun clearImportBanner() { _pendingImportBanner.value = null }
    private val _selectedNode = MutableStateFlow<GtConvoyNode?>(null)
    val selectedNode: StateFlow<GtConvoyNode?> = _selectedNode.asStateFlow()
    val offTrackIds: StateFlow<Set<String>> get() = GtRide.offTrackIds   // RIDESHARE-2026-12-05: the shared riding layer
    private val _trackActive = MutableStateFlow(false)
    val trackActive: StateFlow<Boolean> = _trackActive.asStateFlow()
    /** REPORTNOW-2026-10-13 (P5.2): the radio's reporting interval now, from the comm side. CODE RULE 1: null = not read yet. */
    val reportingNowSecs: StateFlow<Int?> by lazy { commMessaging.currentReportingSecs.stateIn(viewModelScope, SharingStarted.Eagerly, null) }
    /** PRESETPANEL-2026-10-20: the radio's preset now, by name. CODE RULE 1: null = not read yet (or custom settings). */
    val reportingPreset: StateFlow<String?> by lazy { commMessaging.currentPreset.stateIn(viewModelScope, SharingStarted.Eagerly, null) }

    // ── Lead lock state ──────────────────────────────────────────────────
    private var _leadLockedFlag: Boolean = false
    // TICKREMOVE-2026-10-20 (T5.5): the tick's per-node maps (distance, 60-s speed window) went with the tick -- the board keeps boardSpeedStart/Last.
    // HEARDBOARD-2026-10-14: THE CART BOARD's fields -- HERE, before init, because init starts the board's listener and on the main thread
    // it runs at once (10-14: a board used before its fields existed crashed the app at start-up).
    // Thread-safe maps: messages arrive on the main thread, tablet fixes possibly from the recording service.
    // LEADCLEAR-2026-10-15: the lead the board took FROM A LEADER REPORT. CODE RULE 1: null = the lead (if any) did not come from a report.
    // TICKSMALL-2026-10-15: channel use per radio (node number as text), from each received heard record. CODE RULE 1: null = not reported.
    private val boardUtil = java.util.concurrent.ConcurrentHashMap<String, Float>()   // HOTUTIL-2026-10-28: reported values only (a ConcurrentHashMap refuses null)
    // MYCARTMSG-2026-10-15: the tablet's GPS drives my cart. myTabletFixMs 0 = no tablet fix yet; myFixLat/Lon = the last position sent.
    // MYCARTRADIO-2026-10-18: when my radio last gave a FRESH position (its own time within 60 s). 0 = none yet -> the tablet is the fallback.
    // ROLEPOS-2026-10-19: my radio's own last fresh position (valid when myRadioFixMs != 0). The role report sends THIS -- everybody else sees the radio.
    // RIDESHARE-2026-12-05: the receiving queue, the LEAD CART routine (TrackRules.kt), off-track, the lead estimate (LeadEstimate.kt) and the
    // gap polyline are the SHARED GtRide (commonMain), moved there verbatim with their comments. These names read its state.
    val leadDots: StateFlow<List<TrackPoint>> get() = GtRide.leadDots
    val leadEstimate: StateFlow<LeadEstimate.Est?> get() = GtRide.leadEstimate
    private val leadCart get() = GtRide.leadCart
    // TRACKRULES-2026-10-19: MyTrack (my cart's reports -> a track nobody drew) removed -- my track is the recorder's WRITTEN points (MyCartProcess).
    // BOARDA2-2026-12-03: THE CART BOARD is shared code (GtBoard, commonMain). It is installed HERE, before init, with this ViewModel's
    // values (boardHost) and the same thread-safe maps as before (messages on the main thread, fixes possibly from the recorder).
    private val boardInstalled = GtBoard.install(boardHost(), java.util.concurrent.ConcurrentHashMap(),
        java.util.concurrent.ConcurrentHashMap(), java.util.concurrent.ConcurrentHashMap())
    private val rideInstalled = GtRide.install(rideHost())   // RIDESHARE-2026-12-05: the riding layer's values -- before init, as the board's

    // The locked lead node ID — set by user via lead selection dialog before ride start
    private var lockedLeadNodeId: String? = null
    private val _leadLocked = MutableStateFlow(false)
    val leadLocked: StateFlow<Boolean> = _leadLocked.asStateFlow()


    private val _isOfflineMode = MutableStateFlow(false)
    val isOfflineMode: StateFlow<Boolean> = _isOfflineMode.asStateFlow()
    fun setOfflineMode(offline: Boolean) { _isOfflineMode.value = offline }
    private val _mapTypeLabel = MutableStateFlow("SAT")
    val mapTypeLabel: StateFlow<String> = _mapTypeLabel.asStateFlow()
    fun setMapTypeLabel(label: String) { _mapTypeLabel.value = label }
    private val _isLocalTiles = MutableStateFlow(false)
    val isLocalTiles: StateFlow<Boolean> = _isLocalTiles.asStateFlow()
    fun setLocalTiles(local: Boolean) { _isLocalTiles.value = local }
    private val _autoPan = MutableStateFlow(false)
    val autoPan: StateFlow<Boolean> = _autoPan.asStateFlow()
    fun setAutoPan(pan: Boolean) {
        // FOLLOWLOG-2026-11-03 (Fred 18:07): who turns following on / off -- the map jumped to NH (my cart, z18) with REC off
        if (_autoPan.value != pan) gtLogger("ConvoyVM").i { ("FOLLOWLOG following " + (if (pan) "ON" else "OFF") + " by " +
            Throwable().stackTrace.drop(1).take(3).joinToString(" < ") { it.fileName + ":" + it.lineNumber }) }
        _autoPan.value = pan
    }

    // Active phone GPS for standalone (no radio) users
    @Volatile private var livePhoneLocation: android.location.Location? = null
    // LINKFIX-2026-10-03 (Fred, after the testers' field day): THE RADIO-LINK RULES.
    // "Talking" = the radio is really passing traffic -- judged on the comm side since COMMHEALTH2-2026-10-11
    // (every report the radio passes on -- its own position, other carts' reports -- changes the list).
    // Not talking, at ANY moment -> Android-only mode: my cart at the tablet's GPS under the SAME cart id, the
    // other carts held at their last tick position, GRP Awareness red. Nothing is stored.
    // COMMHEALTH2-2026-10-11: "talking" and the recovery now come from the COMM side (CommLink.health) -- the heartbeat fields moved there.
    private var radioTalkingNow = false
    private var phoneLocationListener: TabletPosition.Listener? = null   // ONEFEED-2026-10-19: my cart listens to the ONE feed
    /** ONEFEED-2026-10-19 (Fred 10-19 12:05): this tablet has GPS -> Android, never the radio, gives my cart's position. */
    private val tabletHasGps: Boolean by lazy { TabletPosition.hasGps(appContext) }
    /** GPSLAMP-2026-10-19 (Fred 10-19 13:50): the light ABOVE REC. Tablet with GPS: green when the chip uses 4+ satellites in its fix.
     *  Tablet without GPS (my cart from the radio): green when my radio sent a fresh fix in the last 45 s. first = green, second = label. */
    fun gpsLamp(): Pair<Boolean, String> = if (tabletHasGps) {
        val n = TabletPosition.satsInFix()
        Pair(n >= 4, if (n >= 4) "MY DEVICE GPS " + n else "NO MY DEVICE GPS")   // DROIDGPS-2026-10-25 (Fred 10-24 13:48): the tablet's own GPS
        // MYDEVICE-2026-11-19 (Fred 09:50): "gps type above record mention droid s/b my device or
        // radio." This function ALREADY branches by source -- the else branch below is RADIO GPS --
        // so only this branch's wording was wrong. ⚠ 16 chars where DROID was 12, in a 12 sp
        // monospace lamp: if it clips, "DEVICE GPS" parallels "RADIO GPS" and fits.
    } else {
        val ok = System.currentTimeMillis() - GtBoard.myRadioFixMs < 45_000L
        Pair(ok, if (ok) "RADIO GPS" else "NO RADIO GPS")
    }

    /**
     * NOGPSMSG-2026-09-15: the two position states the ride panel reports to the rider.
     *
     * HARD -- no position from any source. The device cannot function. Shown
     * every time; NOT dismissible.
     * SOFT -- position came from the phone's own NETWORK fallback, not GPS
     * hardware and not a radio. Works here, will not work on the trail.
     * Dismissible permanently (the flag itself lives in ConvoyScreen; this is
     * only the condition).
     *
     * TICKREMOVE-2026-10-20: the HARD state was set only by the tick's readLiveNodes(), removed at T5.5 -- it stays false; its dialog has been off since
     * DISPLAYFIX-2026-10-15. The SOFT state follows each tablet fix (onBoardMyFix).
     */
    private val _noPositionError = kotlinx.coroutines.flow.MutableStateFlow(false)
    val noPositionError: kotlinx.coroutines.flow.StateFlow<Boolean> = _noPositionError

    private val _networkPositionWarning = kotlinx.coroutines.flow.MutableStateFlow(false)
    val networkPositionWarning: kotlinx.coroutines.flow.StateFlow<Boolean> = _networkPositionWarning

    /**
     * NETLOC-2026-09-15: ASK EVERY PROVIDER THAT EXISTS, NOT JUST GPS.
     *
     * This is the live feed that drives the cart when there is no radio. It used
     * to subscribe to GPS_PROVIDER alone. On a device with NO GPS CHIP that
     * delivers nothing, the legacy NETWORK_PROVIDER is dormant on modern Android
     * (Play Services moved network-derived positioning into FUSED), and the cart
     * ended up with a name and 0.0/0.0 -- silently, with the map left at its
     * construction default.
     *
     * Bluetooth GPS from a paired phone needs no special case: it arrives through
     * these same providers and the chain picks it up transparently.
     *
     * Each registration is guarded on its own. A provider that does not exist on
     * a given device throws, and before this one throw lost the entire feed.
     */
    private fun startPhoneGps() {
        if (phoneLocationListener != null) return

        // NETLOC-2026-09-15: keep the BETTER fix, not the latest one. Registering several
        // providers against one listener means fixes of very different quality
        // arrive interleaved; last-write-wins would let a 30 m network fix
        // overwrite a 3 m GPS fix two seconds later.
        // ONEFEED-2026-10-19 (Fred 10-19 12:21): ONE source now -- every feed position is my cart's CoT message (onMyTabletFix -> the board),
        // RECORD on or off. (The NETLOC keep-the-better-fix filter was for mixed GPS + network listeners; with one feed it would hold my
        // cart still for up to 15 s whenever accuracy dips -- removed.)
        val listener = TabletPosition.Listener { loc ->
            livePhoneLocation = loc; onMyTabletFix(loc.latitude, loc.longitude, loc)   // MYFIX-2026-10-14
        }
        phoneLocationListener = listener


        if (TabletPosition.add(appContext, listener)) gtLogger("ConvoyVM").i { "ONEFEED-2026-10-19: my cart listens to the position feed" }
        else { gtLogger("ConvoyVM").e { "ONEFEED-2026-10-19: the position feed did not start (permission?)" }; phoneLocationListener = null }
    }

    private fun stopPhoneGps() {
        phoneLocationListener?.let { listener ->
            try {
                TabletPosition.remove(appContext, listener)   // ONEFEED-2026-10-19
            } catch (_: Exception) {}
        }
        phoneLocationListener = null
    }

    fun startGroupTrack() {
        // COMMNAMES-2026-10-11: the name table is kept (and written on every real change) by the comm side -- no save at RECORD.
        GtRide.newRide()   // RIDESHARE-2026-12-05: lead track, my track, report order, Reset -- moved to the shared GtRide verbatim
        rideStartTimeMs = System.currentTimeMillis()

        // IDENTITY: Set _myCartId ONCE — my radio node from Meshtastic, or !phone if no radio
        val myNum = myRadioNum()   // COMMIDENT-2026-10-09
        _myCartId.value = if (myNum != null) "!%08x".format(myNum) else "!phone"
        val nodes = GtBoard.carts.values.toList()   // TICKREMOVE-2026-10-20: the board's carts (the carts the screen shows) -- was the tick's readLiveNodes()

        // LEADCLEAN-2026-09-29 (Fred): the lead comes from a Leader report (the tick) or the rider's pick at REC -- nothing
        // else. Only a solo ride leads itself: one cart -> it, none -> my cart. Several carts and no lead -> it stays
        // EMPTY (REC asks -- RECLEAD). The old automatic "several carts -> my cart" pick is removed.
        if (lockedLeadNodeId == null) {
            when {
                nodes.size == 1 -> setLeadCart(nodes[0].nodeId)
                nodes.isEmpty() -> setLeadCart(_myCartId.value)
                else -> convoyLog("TRACK START: several carts and no lead -- left empty (REC asks)")
            }
        }

        // TRACK: Activate AFTER identity and lead are locked
        _trackActive.value = true
        _autoPan.value = true   // autoPan ON during recording
        gtLogger("ConvoyVM").i { ("FOLLOWLOG following ON by TRACK START (REC) -- REC started by " +   // FOLLOWLOG-2026-11-03
            Throwable().stackTrace.drop(1).take(6).joinToString(" < ") { it.fileName + ":" + it.lineNumber }) }
        convoyLog("TRACK START: myCart=${_myCartId.value} lead=$lockedLeadNodeId nodes=${nodes.size}")
    }

    /** COMMMENUS-2026-10-08: open one of the comm side's menus by id (e.g. "mesh-menu"). GroupTrack never names a
     *  Meshtastic screen; the comm side answers NotSupported for an id it does not offer. */
    fun openCommMenu(id: String): com.grouptrack.comm.CommResult {
        val r = commMenus.open(id)
        gtLogger("CommMenus").i { "COMMMENUS open '$id' -> $r" }
        return r
    }
    /** COMMSETTINGS-2026-10-12: the comm-side screen open now (CODE RULE 1: null = none); closing it; the menus the comm side offers. */
    val openMenu: StateFlow<String?> = commMenus.openMenu
    fun closeCommMenu(id: String): com.grouptrack.comm.CommResult {
        val r = commMenus.close(id)
        gtLogger("CommMenus").i { "COMMSETTINGS-2026-10-12 close '$id' -> $r" }
        return r
    }
    val commMenuIds: Set<String> = commMenus.items().map { it.id }.toSet()

    fun stopGroupTrack() {
        _trackActive.value = false
        _autoPan.value = false   // autoPan OFF when recording stops
        _leadLockedFlag = false
        lockedLeadNodeId = null
        if (GroupMode.on.value) commMessaging.clearRoles()   // GRPMODE-2026-10-13 · COMMRECV-2026-10-08 (via the Comm API) · LEADCLEAN-2026-09-29 (Fred): END -- the ride's roles end with the ride (the lead is cleared above)
        _leadLocked.value = false
        rideStartTimeMs = 0L
        GtRoleReport.stop()   // ROLECHANGE-2026-09-29 (Fred): END -- the role reports stop with the ride (ROLESEND-2026-12-04: shared)
    }

    /**
     * ROLEREPORT-2026-09-29 (Fred) -- TEST: the role travels in a standard TAK POSITION REPORT that the TABLET fills in
     * (the radio only carries it; nothing on the radio changes). Only the three special roles report: Leader -> TeamLead,
     * Middle -> RTO, Tail gunner -> ForwardObserver. Sent at check-in, then every 30 s for 3 minutes (7 reports), no ack.
     * A report, not a message: nobody answers it. Logged "ROLEREPORT sent n/7 ...".
     */
    // ROLESEND-2026-12-04: the role reports are SHARED (GtRoleReport, commonMain) -- moved verbatim; this ViewModel hands in its values.
    private val roleHost = object : GtRoleReportHost {
        override fun myRadioNum(): Int? = this@ConvoyViewModel.myRadioNum()
        override val messaging: com.grouptrack.comm.CommMessaging get() = commMessaging
        override fun callsign(): String = checkIn.value?.callsign?.trim()?.ifEmpty { null } ?: profileCallsign.ifEmpty { "GroupTrack" }
        override fun rideId(): String = checkIn.value?.rideId ?: ""
        override fun rideStartMs(): Long = rideStartTimeMs
        override fun nowMs(): Long = System.currentTimeMillis()
        override val scope: kotlinx.coroutines.CoroutineScope get() = viewModelScope
    }
    fun startRoleReports(rideRole: String) = GtRoleReport.start(roleHost, rideRole)   // ROLESEND-2026-12-04

    fun setLeadCart(nodeId: String?) {
        if (nodeId != null) {
            lockedLeadNodeId = nodeId
            _leadLockedFlag = true
            _leadLocked.value = true
            val name = _convoyState.value.nodes.firstOrNull { it.nodeId == nodeId }?.callsign ?: nodeId
            convoyLog("LEAD SET: $name manually assigned as lead cart")
        } else {
            lockedLeadNodeId = null
            _leadLockedFlag = false
            _leadLocked.value = false
            convoyLog("LEAD CLEARED: no lead assigned")
        }
    }

    private val _radioInactive = MutableStateFlow(false)
    val radioInactive: StateFlow<Boolean> = _radioInactive.asStateFlow()
    private var lastMovementMs: Long = 0L
    private val RADIO_INACTIVE_TIMEOUT_MS = 5 * 60 * 1000L
    fun reconnectRadio() {
        _radioInactive.value = false
        lastMovementMs = System.currentTimeMillis()
    }


    // CHECKIN-2026-09-27 (Fred): the recording sequence starts at CHECK_IN -- you cannot record until you have checked in.
    var recordingState = androidx.compose.runtime.mutableStateOf(com.geeksville.mesh.convoy.RecordingState.CHECK_IN)
    /** The current check-in (CODE RULE 1: null = not checked in). Set by the check-in; handed to the end form at END. */
    val checkIn = androidx.compose.runtime.mutableStateOf<ConvoyRideStore.CheckIn?>(null)
    /** TICKDATA-2026-09-28 (Fred): the rider's CALLSIGN for this tablet's node -- the check-in's, else the profile's (read once,
     *  then kept: not a database read every tick), else the device model only if neither exists. */
    private val profileCallsign: String by lazy { runCatching { ConvoyProfileStore.load()?.callsign }.getOrNull()?.trim().orEmpty() }
    // CARTNAME-2026-12-04 (Fred 13:00): not checked in -> the RADIO'S OWN NAME before the profile callsign
    private fun tickCallsign(): String =
        checkIn.value?.callsign?.trim()?.takeIf { it.isNotEmpty() }
            ?: _myDevice.value?.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: profileCallsign.takeIf { it.isNotEmpty() } ?: android.os.Build.MODEL

    /** TAKROLE-2026-09-28 (Fred): a radio's RIDE ROLE from its TAK reports -- THE one mapping table (the send side uses the
     *  same). TeamMember (every radio's default), no report, or anything else = "" = a bare radio. Display only. */
    // ROLEREAD-2026-12-04: the mapping is shared (GtTakRules.rideRoleName), unchanged -- the iPad board uses the same one
    private fun takRideRole(nodeNum: Int): String =   // COMMRECV-2026-10-08
        com.grouptrack.shared.comm.GtTakRules.rideRoleName(commMessaging.reportedRole(nodeNum.toString()))
    /** The check-in of the recording being ended -- read by the end form; cleared on save or delete. */
    var endingCheckIn: ConvoyRideStore.CheckIn? = null
    var pendingTrackName = androidx.compose.runtime.mutableStateOf("")
    var showRecMenu = androidx.compose.runtime.mutableStateOf(false)
    var pendingEnrollmentEmail = androidx.compose.runtime.mutableStateOf("")
    var hasSeenNodes = androidx.compose.runtime.mutableStateOf(false)

    // RETIRE26-2026-10-08: WorkingConfig (2.6 apply chain state) removed

    // CLEANDEAD-2026-10-14: deviceProfileFlow + exportProfileToFile removed (no caller; saved configs are the comm side's, P4.3).

    // SAVEDCFG-2026-10-12: importProfileFromFile removed -- the saved-configs screen asks CommConfig (P4.3).

    // RADIOCFG4-2026-09-25: the radio configurator's links to the radio (RadioConfigWriter.RadioOps).
    fun radioNodeNum(): Int? = myRadioNum()

    // SAVEDCFG-2026-10-12: currentProfile removed -- "Radio now" is CommConfig.RADIO_NOW (P4.3).

    // COMMREPORT-2026-10-12: the radio-adapter accessor removed -- its last user (the GPS interval) goes through CommMessaging.setReporting.
    /** COMMCONFIG-2026-10-12 (P4.2): applying a ride (or a save) to the radio goes through the Comm API -- the ride file in, the report out. */
    val radioConfig: com.grouptrack.comm.CommConfig get() = commConfig

    // CLEANDEAD-2026-10-14: installProfileToRadio removed (no caller -- whole-image restore was never offered).

    // COMMSAVES-2026-10-14: ConvoyProfilePaths removed (unused; the save folder belongs to the comm side)


    var persistentWebView: android.webkit.WebView? = null
    /** COSMETICS-2026-10-06 (Fred): the HUD text colour chosen with the toggle, PER MAP TYPE, for this session only
     *  (true = white text). A map type with no entry uses its default (HUDSCHEME-2026-09-29). */
    val hudTextWhiteByMap = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
    /** RIDEMAPSTATE-2026-10-05 (Fred): the ride map's bridge-written state (detail target, lists, viewport, long-press, route mode),
     *  shared by every visit -- it must live as long as persistentWebView, whose JavaScript keeps calling the first bridge. */
    val convoyRideMapStates = HashMap<String, androidx.compose.runtime.MutableState<*>>()


    private val _myCartId = MutableStateFlow("!phone")   // [2026-07-01] device-default (was ConvoySimulation.MY_CART_ID / HOTEL-10 sim ghost); radio overrides on connect via observer
    private fun resolveMyCartId(): String {
        val num = myRadioNum()
        return if (num != null) "!%08x".format(num) else _myCartId.value
    }
    val myCartId: StateFlow<String> = _myCartId.asStateFlow()

    private val _showLeadTrack = MutableStateFlow(true)
    val showLeadTrack: StateFlow<Boolean> = _showLeadTrack.asStateFlow()

    val leadTrackSegments: StateFlow<List<GtConvoyEngine.LeadTrackSegment>> get() = GtRide.leadTrack   // RIDESHARE-2026-12-05
    val gpsTrailSegments: StateFlow<List<GtConvoyEngine.LeadTrackSegment>> get() = GtRide.myTrail      // RIDESHARE-2026-12-05
    private val _routeTrailSegments get() = GtRide.routeTrail   // RIDESHARE-2026-12-05
    val routeTrailSegments: StateFlow<List<GtConvoyEngine.LeadTrackSegment>> get() = GtRide.routeTrail
    private var rideStartTimeMs: Long = 0L  // Unix ms when startGroupTrack() was called

    private val _routeRecording = MutableStateFlow(false)
    val routeRecording: StateFlow<Boolean> = _routeRecording.asStateFlow()
    private val _offTrackNodes = MutableStateFlow<List<GtConvoyNode>>(emptyList())
    val offTrackNodes: StateFlow<List<GtConvoyNode>> = _offTrackNodes.asStateFlow()
    private var admissionWindowHours: Int = 1

    // CARTACTIVE-2026-09-30 (Fred): nodeId -> callsign of carts removed on this tablet today (the settings store,
    // cleared by day). One tap in SELECT CART toggles Active <-> Removed. My own cart is never removed.
    private val _removedCarts = MutableStateFlow<Map<String, String>>(emptyMap())
    val removedCarts: StateFlow<Map<String, String>> = _removedCarts.asStateFlow()
    fun toggleCartActive(nodeId: String, callsign: String) {
        if (nodeId == resolveMyCartId()) return
        viewModelScope.launch {
            if (_removedCarts.value.containsKey(nodeId)) settingsRepository.reinstateCart(nodeId)
            else settingsRepository.removeCart(nodeId, callsign.ifBlank { nodeId }.replace("|", "/"))
        }
    }

    init {
        // GRPMODE-2026-10-13: group awareness -- read once; off -> the comm side goes quiet and the HUD shows MY CART.
        GroupMode.load(appContext)
        if (!GroupMode.on.value) { _hudMode.value = HudMode.MY_CART; viewModelScope.launch { commLink.setActive(false) }; enterAndroidMode() }   // ANDROIDMODE1-2026-10-14
        viewModelScope.launch {
            settingsRepository.admissionWindowHours.collect { admissionWindowHours = it }
        }
        // GRPMODE2-2026-10-13 (bug fix): the saved alert values were never read back -- after every restart the built-in ones applied.
        // BOARDA1-2026-12-03: the shared GtConvoyEngine reads its own two values (BOARDMATH seam) -- set from the SAME saved settings.
        viewModelScope.launch { settingsRepository.signalDropMinutes.collect { ConvoyConfig.SIGNAL_DROP_MINUTES = it; GtConvoyEngine.dropMinutes = it } }
        viewModelScope.launch { settingsRepository.signalLostMinutes.collect { ConvoyConfig.LOST_MINUTES = it; GtConvoyEngine.lostMinutes = it } }
        viewModelScope.launch { settingsRepository.offTrackMilesSaved.collect { v -> if (v != null) ConvoyConfig.OFF_TRACK_MILES = v } }
        // CARTACTIVE-2026-09-30 (Fred): carts removed on this tablet today -- the tick skips them, SELECT CART lists them.
        viewModelScope.launch {
            settingsRepository.removedCartsForToday.collect { _removedCarts.value = it }
        }

        viewModelScope.launch {
            commIdentity.device.collect { d ->   // COMMIDENT-2026-10-09: this radio through the Comm API
                _myDevice.value = d
                val num = d?.id?.toIntOrNull()
                // [2026-07-01] Event-driven identity: device-default, radio overrides on connect.
                // Guard: never reassign identity mid-recording (record-lock).
                if (!_trackActive.value) {
                    _myCartId.value = if (num != null) "!%08x".format(num) else "!phone"
                }
            }
        }
        GtRide.start(viewModelScope)   // RIDESHARE-2026-12-05: the receiving queue's ONE consumer and the LEADEST 1-second tick (shared)
        // HEARDBOARD-2026-10-14: the cart board's ONLY radio input -- a message received from a radio (MemberHeard). Nothing at start-up.
        viewModelScope.launch {
            // COTBOARD-2026-10-15 (T5.4a-2): the board reads the CoT message (Received); MemberHeard no longer feeds it
            commMessaging.events.collect { e ->
                if (e is com.grouptrack.comm.CommEvent.PolylineReceived) { GtRide.onGapPolylineReceived(e.polyline); return@collect }   // POLYLINE-2026-10-20
                if (e is com.grouptrack.comm.CommEvent.Received) onBoardMessage(e.message)
                else if (e is com.grouptrack.comm.CommEvent.MemberHeard) {
                    // TICKSMALL-2026-10-15: channel use (not CoT -- link quality) -> the average over the board's carts, as the tick did
                    // HOTUTIL-2026-10-28: a null put crashed every start (10-28). CODE RULE 1: null = no device report from that radio yet -> not in the average.
                    val util = e.member.channelUtilPct
                    if (util != null) boardUtil[e.member.id] = util else boardUtil.remove(e.member.id)
                    val utils = GtBoard.carts.keys.mapNotNull { id -> id.removePrefix("!").toLongOrNull(16)?.toInt()?.toString()?.let { boardUtil[it] } }
                    _avgChannelUtil.value = if (utils.isEmpty()) 0f else utils.average().toFloat().takeIf { !it.isNaN() } ?: 0f
                    GtRide.onMemberHeard(e.member)   // STATSPANEL-2026-10-20 / RIDESHARE-2026-12-05: the ride statistics feed (shared)
                }
            }
        }
        // GROUPOFF-2026-10-15 (Fred 10-15 11:30): ANDROID ONLY (group awareness OFF) clears the other carts on EVERY copy's board at once --
        // the board's own group-off rule runs the moment the switch goes off (no radio message will come to trigger it).
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { GroupMode.on.value }.collect { on ->
                if (!on) {
                    boardRecompute(System.currentTimeMillis())
                    gtLogger("TICKSHADOW").i { "GROUPOFF-2026-10-15: group awareness off -- board now ${GtBoard.carts.size} cart(s)" }
                }
            }
        }
        // ROLESHOW-2026-10-15: the moment this tablet checks in or ENDs, re-set every board cart's role (the same rule as cartFromMessage)
        // and republish -- otherwise a cart keeps its old role until its next message.
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { checkIn.value != null }.collect { checkedIn ->
                val myNum = myRadioNum()
                for ((id, c) in GtBoard.carts) {
                    val num = id.removePrefix("!").toLongOrNull(16)?.toInt() ?: continue   // "!phone" (no radio): no role to set
                    val role = if (!checkedIn) "" else takRideRole(num).ifBlank { if (num == myNum) (checkIn.value?.role ?: "") else "" }
                    if (role != c.rideRole) GtBoard.carts[id] = c.copy(rideRole = role)
                }
                boardRecompute(System.currentTimeMillis())
                gtLogger("TICKSHADOW").i { "ROLESHOW-2026-10-15: checked in = $checkedIn -- roles " + (if (checkedIn) "shown" else "hidden") }
            }
        }
        // FAILCLEAR-2026-10-15 (T5.4e, Fred 10-14 22:21 / 10-15 14:24): the 3rd failed reconnect (not talking, attempts >= 3 -- the power-cycle
        // banner's condition) = ANDROID ONLY: the other carts and the lead are cleared; group awareness stays ON so the recovery keeps
        // trying, and the carts come back as they are heard. Once per failure -- re-armed when the radio talks again.
        viewModelScope.launch {
            var clearedForThisFailure = false
            commLink.health.collect { h ->
                if (h.talking) { clearedForThisFailure = false; return@collect }
                if (!clearedForThisFailure && h.attempts >= 3 && GroupMode.on.value) {
                    clearedForThisFailure = true
                    enterAndroidMode()   // ANDROIDMODE1: the tick's stores, the lead, the lead track; the screen keeps my cart only
                    GtBoard.reportedLeadId = null
                    val mine = resolveMyCartId()
                    GtBoard.carts.keys.retainAll { it == mine }; GtBoard.speedStart.keys.retainAll { it == mine }; GtBoard.speedLast.keys.retainAll { it == mine }
                    boardRecompute(System.currentTimeMillis())
                    gtLogger("ANDROIDMODE").i { "FAILCLEAR-2026-10-15: 3 failed reconnects -- Android only (other carts cleared, group awareness stays on; board ${GtBoard.carts.size} cart(s))" }
                }
            }
        }
        // TICKSMALL-2026-10-15: radio talking / the GRP Awareness light / the tablet's GPS -- on the radio's health event (was every tick)
        viewModelScope.launch {
            commLink.health.collect { h ->
                radioTalkingNow = GroupMode.on.value && h.talking
                GrpAwarenessLauncher.talking.value = radioTalkingNow
                // CHIPALWAYS-2026-10-18 (Fred 10-18 17:11): the tablet's GPS chip runs ALL THE TIME, both modes -- was only while the radio was not
                // talking, so in group mode REC started a cold chip (no fix for minutes without internet). startPhoneGps() is once-only.
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                        appContext, android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    startPhoneGps()   // the chip always on (was: Android mode / Android data only)
                }
            }
        }
        // COMMNAMES-2026-10-11: the name table (load, the node-list names) moved to the comm side (MeshCommLink).
        viewModelScope.launch(Dispatchers.IO) { scanImportDirectory() }
    }

    suspend fun scanImportDirectory() {
        try {
            val importDir = java.io.File(GtPathsAndroid.files(appContext), "convoy_import").also { it.mkdirs() }
            // MediaStore.Downloads query removed — was legacy code replaced by ConvoyFileReceiver.
            // The query blocked main thread on devices with large Downloads (tiles/tracks).
            if (!importDir.exists()) return
            val files = importDir.listFiles { f -> f.extension == "convoy" || f.extension == "json" } ?: return
            var importCount = 0
            var lastImportedName = ""
            for (file in files) {
                try {
                    val json = org.json.JSONObject(file.readText())
                    val docType = json.optString("convoyDocType", "convoy_ride")
                    when (docType) {
                        "convoy_ride" -> {
                            val event = ConvoyEventConfig.fromJson(json)
                            ConvoyEventStore.save(appContext, event)
                            lastImportedName = event.eventName
                            importCount++
                        }
                        else -> gtLogger("ConvoyImport").w { "Unknown convoy doc type: $docType" }
                    }
                    file.delete()
                } catch (e: Exception) {
                    gtLogger("ConvoyImport").e { "Failed to process ${file.name}: ${e.message}" }
                    file.delete()
                }
            }
            if (importCount > 0) {
                val msg = if (importCount == 1) "NEW RIDE IMPORTED: $lastImportedName" else "$importCount NEW RIDES IMPORTED"
                _pendingImportBanner.value = msg
            }
        } catch (e: Exception) {
            gtLogger("ConvoyImport").e { "Import scan failed: ${e.message}" }
        }
    }

    fun setHudMode(mode: HudMode) {   // GRPMODE-2026-10-13: GROUP while group awareness is off -> the popup, MY CART stays
        if (mode == HudMode.GROUP && !GroupMode.on.value) { GroupMode.askToActivate(); _hudMode.value = HudMode.MY_CART; return }
        _hudMode.value = mode
    }
    /** GRPMODE-2026-10-13 (Fred): group awareness on/off, from Settings -- any time. The comm side is told once (setActive). */
    fun setGroupMode(on: Boolean) {
        GroupMode.set(appContext, on)
        viewModelScope.launch { commLink.setActive(on) }
        if (!on && _hudMode.value == HudMode.GROUP) _hudMode.value = HudMode.MY_CART
        if (!on) { GtRoleReport.stop(); GrpAwarenessLauncher.close(); enterAndroidMode() }   // ANDROIDMODE1-2026-10-14
    }

    /**
     * ANDROIDMODE1-2026-10-14 (tick replacement task 1, Fred 10-14): ANDROID MODE starts EMPTY -- everything the tick keeps about other carts
     * is cleared, so nothing from before can come back. Android mode = group awareness off (Settings; later also 3 failed automatic
     * reconnects). NOT called on a plain radio disconnect: Android DATA keeps the held carts until the radio reconnects.
     */
    private fun enterAndroidMode() {
        val mine = resolveMyCartId()
        val myNodes = _convoyState.value.nodes.filter { it.isMyCart || it.nodeId == mine }
        setLeadCart(null)                                   // no group, no lead (Fred 10-14)
        _routeTrailSegments.value = emptyList()             // the drawn lead track
        GtRide.reset()                                       // LEADTRACKBOARD-2026-10-18: Android mode -- the board's lead track too (RIDESHARE-2026-12-05)
        _convoyState.value = if (myNodes.isEmpty()) GtConvoyEngine.ConvoyState.empty()
            else GtConvoyEngine.compute(nodes = myNodes, myCartId = mine, nowMs = System.currentTimeMillis())
        gtLogger("ANDROIDMODE").i { "ANDROIDMODE1-2026-10-14: Android mode -- other carts cleared (kept my cart: ${myNodes.size})" }
    }
    fun onMarkerTapped(node: GtConvoyNode) { _selectedNode.value = node; _hudMode.value = HudMode.NODE }
    fun dismissNodeHud() { _selectedNode.value = null; _hudMode.value = if (GroupMode.on.value) HudMode.GROUP else HudMode.MY_CART }   // GRPMODE-2026-10-13

    private val _currentIntervalSecs = MutableStateFlow(5)
    val currentIntervalSecs: StateFlow<Int> = _currentIntervalSecs.asStateFlow()

    // CLEANDEAD-2026-10-14: setGpsInterval removed -- the retired HUD slider's writer (slider under if(false) since 09-29).

    // === GPSPANEL-2026-09-29 (Fred): "Sent every XX seconds" -- the location interval, written to the radio ONCE ===
    // Replaces setGpsInterval (the retired HUD slider), which wrote gps_update_interval -- the GPS FIX rate, not the
    // SENDING rate -- on every drag step, as a two-field PositionConfig that wiped the radio's other position settings.
    // This reads the radio's FULL current position section and changes ONLY broadcast_smart_minimum_interval_secs
    // (how often it sends its location while moving; the ride configuration's 4 s), with the configurator's own
    // awaited calls (radioOps): begin -> write -> commit, then 3 s -> disconnect -> 10 s -> reconnect (Fred 09-29).
    // Runs on viewModelScope so closing the panel cannot cut it off between the disconnect and the reconnect.
    // FUTURE (Fred 09-29): the LEADER's panel request broadcast in a REPORT (as the ride roles are) and applied by
    //   every cart's tablet to its own radio -- the whole group changes together; only a Leader's request honoured.
    // FUTURE (Fred 09-29): the interval set by group VOLUME at check-in (carts -> seconds, from collected field data).
    private val _gpsApply = MutableStateFlow<String?>(null)          // CODE RULE 1: null = nothing to report (idle)
    val gpsApply: StateFlow<String?> = _gpsApply.asStateFlow()
    private val _gpsApplyBusy = MutableStateFlow(false)
    val gpsApplyBusy: StateFlow<Boolean> = _gpsApplyBusy.asStateFlow()
    fun clearGpsApplyStatus() { if (!_gpsApplyBusy.value) _gpsApply.value = null }
    // STATSPANEL-2026-10-20: Settings -> Group awareness -> Ride statistics
    /** POLYTEST-2026-10-20 (Fred 14:13): ONE fixed polyline to prove TAK V2 delivery -- 20 points on a ~400 m square around my radio, 30 s apart,
     *  starting 10 min ago. The receiver logs it whole (TAKDUMP V2). Returns what happened, for the Settings line. */
    fun sendTestPolyline(done: (String) -> Unit) {
        // the REAL Long Fast gap 1 (Droid 1 11:12:46-11:20:26, 460 s) -- gt_gap_polyline_model_2026-10-20.py, the test target
        val lats = listOf(42.7954083, 42.7923040, 42.7897953, 42.7875197, 42.7857813, 42.7842233, 42.7843220, 42.7862126, 42.7886974, 42.7907664,
            42.7927863, 42.7936231, 42.7968046, 42.8000065, 42.8012579, 42.8039844, 42.8055270, 42.8060717, 42.8071402, 42.8086935)
        val lons = listOf(-71.2772086, -71.2792966, -71.2827386, -71.2865197, -71.2906323, -71.2948318, -71.2986707, -71.2987069, -71.2984514, -71.3012102,
            -71.3041991, -71.3047036, -71.3039747, -71.3036906, -71.3035923, -71.3002903, -71.2957910, -71.2908897, -71.2864581, -71.2814826)
        val cs = checkIn.value?.callsign?.trim()?.ifEmpty { null } ?: profileCallsign.ifEmpty { "GroupTrack" }
        val p = com.grouptrack.comm.GapPolyline((myRadioNum() ?: 0).toString(), cs, System.currentTimeMillis() - 460_000L, 24_234L, lats, lons)
        viewModelScope.launch {
            val r = commMessaging.deliverPolyline(p)
            done(when (r) {
                is com.grouptrack.comm.CommResult.Ok -> "Sent: 20 points as a TAK u-d-f polyline at " + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + ". Watch the other tablet for the pop-up."
                is com.grouptrack.comm.CommResult.Failed -> "Not sent: " + r.reason
                else -> "Not sent: " + r
            })
        }
    }
    fun rideStatsJson(): String = RideStatsJson.json(System.currentTimeMillis())   // RIDESTATSSEND-2026-10-26; RIDESTATS-2026-11-21: json() stayed on Android
    fun leadTrackWritten(): List<WPoint> = leadCart.writtenPoints()             // RIDESTATSSEND-2026-10-26
    // RIDESTATS-2026-11-21: shared code has no time zone, so the host passes the device's offset.
    fun rideStatsReport(): String = System.currentTimeMillis().let { now ->
        RideStats.report(now, java.util.TimeZone.getDefault().getOffset(now) / 60_000, reportingPreset.value, reportingNowSecs.value, _avgChannelUtil.value)
    }
    fun resetRideStats() = RideStats.reset()
    /** SETTINGSHARE-2026-12-02 (option C): the shared panel wrote the store; re-read it so the collectors (:558-560) set ConvoyConfig. */
    fun settingsClosed() = settingsRepository.refresh()

    fun applyLocationInterval(secs: Int, preset: String) {   // PRESETPANEL-2026-10-20 (Fred 10-20): + the preset, through the radio SETUP (one process)
        if (_gpsApplyBusy.value) return
        if (secs !in 3..10) { _gpsApply.value = "Enter a number from 3 to 10."; return }
        if (GpsPresets.choices.none { it.first == preset }) { _gpsApply.value = "Choose Medium Fast or Long Fast."; return }
        if (link.value != com.grouptrack.comm.Link.CONNECTED) { _gpsApply.value = "Connect your radio first (GRP Awareness)."; return }
        val pw = GpsPresets.label(preset)
        _gpsApplyBusy.value = true
        _gpsApply.value = "Writing every $secs s on $pw to the radio..."
        // Runs on viewModelScope so closing the panel cannot cut it off in the middle of the radio's restart.
        viewModelScope.launch {
            // the setup's own progress lines while it runs (write, restart, wait for the radio, read every value back)
            val progress = launch {
                commConfig.applyReport.collect { r -> if (r != null && r.running) r.log.lastOrNull()?.let { _gpsApply.value = it } }
            }
            try {
                val r = commConfig.applyRadioChange(preset, secs)
                _gpsApply.value = when {
                    r is com.grouptrack.comm.CommResult.Applied && r.verified -> {
                        _currentIntervalSecs.value = secs
                        "Done -- every $secs s while moving, on $pw. Checked on the radio."
                    }
                    r is com.grouptrack.comm.CommResult.Applied -> "Written, but the check found a difference: " + r.failedChecks.joinToString(", ")
                    r is com.grouptrack.comm.CommResult.Failed && r.reason == "NO_RADIO" -> "Connect your radio first (GRP Awareness)."
                    r is com.grouptrack.comm.CommResult.Failed && r.reason == "STOPPED" ->
                        commConfig.applyReport.value?.let { "Stopped at ${it.stoppedAt}: ${it.stopReason}" } ?: "Stopped -- the radio did not come back."
                    r is com.grouptrack.comm.CommResult.Failed -> "Could not apply: ${r.reason}"
                    else -> "Could not apply."
                }
            } finally {
                progress.cancel()
                _gpsApplyBusy.value = false
            }
        }
    }

    fun removeNode(nodeId: String) {
        _selectedNode.value = null
        _hudMode.value = HudMode.GROUP
        val current = _convoyState.value
        GtBoard.carts.remove(nodeId)   // BOARDSHOW2-2026-10-15: off the board too, or the next payload redraws it
        _convoyState.value = current.copy(nodes = current.nodes.filter { it.nodeId != nodeId })
    }


    fun setMyCartId(nodeId: String) { _myCartId.value = nodeId }
    fun toggleLeadTrack() { _showLeadTrack.value = !_showLeadTrack.value }
    fun setShowLeadTrack(visible: Boolean) { _showLeadTrack.value = visible }

    private var gpsServiceConn: android.content.ServiceConnection? = null
    private val _distanceMiles = MutableStateFlow(0.0)
    val distanceMiles: StateFlow<Double> = _distanceMiles.asStateFlow()
    private val _avgChannelUtil = MutableStateFlow(0f)
    val avgChannelUtil: StateFlow<Float> = _avgChannelUtil.asStateFlow()
    private var gpsService: ConvoyGpsService? = null
    private var pendingTempFile: java.io.File? = null

    private fun bindGpsService(context: android.content.Context, onBound: (ConvoyGpsService) -> Unit) {
        val conn = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
                val svc = (service as ConvoyGpsService.LocalBinder).getService()
                gpsService = svc
                svc.onSleepTriggered = { recordingState.value = RecordingState.SLEEPING }
                // TRACKRULES-2026-10-19 (Fred 10-19): my track = the points the recorder WROTE (MyCartProcess) -- the GPX and the screen are the same points.
                svc.onTrackWritten = { written -> GtRide.onTrackWritten(written) }   // RIDESHARE-2026-12-05: moved to the shared GtRide verbatim
                svc.onLocationUpdate = { lat, lon, _ ->
                    _distanceMiles.value = svc.totalDistanceMiles
                    onMyTabletFix(lat, lon, null)   // MYFIX-2026-10-14
                }
                onBound(svc)
            }
            override fun onServiceDisconnected(name: android.content.ComponentName) { gpsService = null }
        }
        gpsServiceConn = conn
        val intent = android.content.Intent(context, ConvoyGpsService::class.java)
        context.bindService(intent, conn, android.content.Context.BIND_AUTO_CREATE)
    }

    fun startRecording(context: android.content.Context) {
        ConvoyGpsService.start(context)
        bindGpsService(context) { svc -> svc.startTrack(); _routeRecording.value = true }
    }
    fun pauseRecording() { gpsService?.pauseTrack(); _routeRecording.value = false }
    // SLEEPCOMM-2026-10-14 (P5.3): sleep / wake through the comm side (was ConvoyScreen -> UIViewModel.setDeviceAddress). Same calls
    // underneath: the radio dropped ("n") on sleep, the same radio put back on wake. Fred 10-14: the app's sleep drops
    // Bluetooth after 25 min without movement (ZZZ25-2026-10-16; was 10 -- one timer, ConvoyGpsService) on purpose, before the
    // T1000-E's own sleep. Held in memory only, as before.
    private var radioBeforeSleep = ""
    fun sleepRadio() {
        radioBeforeSleep = commLink.selectedRadioId.value ?: ""
        viewModelScope.launch { commLink.disconnect() }
        gtLogger("ConvoyScreen").i { "SLEEP: BLE disconnected" }
    }
    fun wakeRadio() {
        val r = radioBeforeSleep
        if (r.isNotBlank()) viewModelScope.launch { commLink.resume(r) }
        gtLogger("ConvoyScreen").i { "WAKE: BLE reconnecting" }
    }
    fun wakeFromSleep(context: android.content.Context) {
        gpsService?.wakeSleep()
        resumeRecording(context)
    }
    fun resumeRecording(context: android.content.Context) {
        if (gpsService == null) {
            bindGpsService(context) { svc -> svc.resumeTrack(); _routeRecording.value = true }
        } else { gpsService?.resumeTrack(); _routeRecording.value = true }
    }
    fun stopRecording() {
        // CARTRESET-2026-09-30 (Fred): END resets every cart to Active, ride or no ride -- nothing hidden carries over.
        _removedCarts.value = emptyMap()
        viewModelScope.launch { settingsRepository.clearRemovedCarts() }
        endingCheckIn = checkIn.value; checkIn.value = null   // CHECKIN-2026-09-27: the next recording needs a new check-in
        pendingTempFile = gpsService?.stopTrack()
    }

    fun deleteTempTrack() {
        endingCheckIn = null; pendingSurvey = null   // CHECKIN-2026-09-27
        val temp = pendingTempFile ?: return
        if (temp.exists()) {
            temp.delete()
            gtLogger("ConvoyVM").d { "Deleted temp track: ${temp.name}" }
        }
        pendingTempFile = null
        GtRide.endMyTrack(); _distanceMiles.value = 0.0; _routeRecording.value = false
    }
    /** CHECKIN-2026-09-27: set by the end-of-ride form just before finalizeTrack; written only if the track exists.
     *  CODE RULE 1: null = no survey (a private ride, or not part of a ride). */
    var pendingSurvey: ConvoyRideStore.RideSurveyInput? = null

    fun finalizeTrack(name: String, context: android.content.Context) {
        val temp = pendingTempFile ?: return
        // Finalize the temp file to a clean {name}.gpx (GpsService no longer timestamps).
        val finalized = gpsService?.finalizeTrack(temp, name)
        pendingTempFile = null
        gpsServiceConn?.let { context.unbindService(it) }
        gpsServiceConn = null; gpsService = null
        // CREATE: inline insert into spatial DB + normalize file to <hash>.gpx.
        // Self-contained (does NOT call sync). Shares only insertTrackToDb.
        try {
            val f = finalized ?: return
            var text = f.readText()
            // Inject the user's typed name into the GPX <trk><name> (recorder hardcodes "Convoy Track").
            val esc = name.trim()
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            text = text.replace("<trk><name>Convoy Track</name>", "<trk><name>$esc</name>")
            f.writeText(text)
            val coords = com.geeksville.mesh.convoy.SpatialDbManager.parseGpxTrackPoints(text)
            // TRACKSFIX-2026-11-03: no points = not a track -- the file goes too (it was left in my_tracks forever)
            if (coords.isEmpty()) { gtLogger("ConvoyVM").w { "finalizeTrack: no geometry, not a track: ${f.name} -- file deleted=${f.delete()}" }; return }
            var minLat = Double.MAX_VALUE; var maxLat = -Double.MAX_VALUE
            var minLon = Double.MAX_VALUE; var maxLon = -Double.MAX_VALUE
            for ((lon, lat) in coords) {
                if (lat < minLat) minLat = lat; if (lat > maxLat) maxLat = lat
                if (lon < minLon) minLon = lon; if (lon > maxLon) maxLon = lon
            }
            // UNIFIED ADD: the resolver rereads `f`, inserts, and resolves
            // INSERT / DROP_NAME / DROP_ALIAS / ALIAS -- it owns the rename to
            // <hash>.gpx, the source-file delete, the metric feed, and aliasing.
            val outcome = com.geeksville.mesh.convoy.SpatialDbManager.resolveTrackAdd(name.trim(), f)
            gtLogger("ConvoyVM").i { "finalizeTrack resolveTrackAdd: $outcome name='${name.trim()}'" }
            // CHECKIN-2026-09-27: the survey is written only when the track exists (INSERT, or DROP/ALIAS onto an existing one).
            pendingSurvey?.let { sv ->
                if (outcome != com.geeksville.mesh.convoy.SpatialDbManager.AddOutcome.NO_GEOMETRY &&
                    outcome != com.geeksville.mesh.convoy.SpatialDbManager.AddOutcome.ERROR) {
                    val tid = com.geeksville.mesh.convoy.SpatialDbManager.trackIdForGpxText(text)
                    if (tid != null) ConvoyRideStore.saveSurvey(tid, sv)
                    else gtLogger("ConvoyVM").w { "ENDRIDE: no track id -- survey not saved" }
                }
            }
            pendingSurvey = null; endingCheckIn = null   // CHECKIN-2026-09-27
        } catch (e: Exception) {
            gtLogger("ConvoyVM").e { "finalizeTrack insert failed: ${e.message}" }
        }
    }

    // ── File logger ───────────────────────────────────────────────────────
    private val convoyLogFile: java.io.File by lazy {
        java.io.File(GtPathsAndroid.files(appContext), "convoy_debug.log").also {
            it.writeText("=== GroupTrack Debug Log ${System.currentTimeMillis()} ===\n")
        }
    }
    private fun convoyLog(msg: String) {
        try { convoyLogFile.appendText("${System.currentTimeMillis() % 100000} $msg\n") }
        catch (e: Exception) { /* ignore */ }
    }

    /**
     * MYFIX-2026-10-14 (tick replacement T2): my cart follows EACH tablet GPS fix while the tablet is its source -- Android mode
     * (group awareness off) or Android data (radio not talking). With the radio talking, my cart stays on the radio (the tick).
     * CODE RULE 1: loc null = the recording service's fix (position only) -- speed and heading keep the tick's last values.
     */
    private fun onMyTabletFix(lat: Double, lon: Double, loc: android.location.Location?) {
        onBoardMyFix(lat, lon, loc)   // HEARDBOARD-2026-10-14 -- TICKREMOVE-2026-10-20: the only duty left (the board owns my cart; the per-fix screen write is gone)
    }

    // === HEARDBOARD-2026-10-14 (tick replacement T3+T4): THE CART BOARD -- fed by RECEIVED PAYLOADS only, compared with the tick, shown nowhere yet ===
    // The board's fields are declared before init (beside the tick's maps) -- see there.


    /** A tablet GPS fix (T2's hook). CODE RULE 1: loc null = the recording service's fix (position only). */
    private fun onBoardMyFix(lat: Double, lon: Double, loc: android.location.Location?) {
        // BOARDA2-2026-12-03: the board is GtBoard.myFix (shared). The network-position warning stays here -- it reads Android's provider name.
        if (lat == 0.0 && lon == 0.0) return
        // TICKSMALL-2026-10-15: the network-position warning follows each tablet fix (network = will not work on the trail)
        if (loc != null) _networkPositionWarning.value = loc.provider == android.location.LocationManager.NETWORK_PROVIDER ||
            (loc.hasAccuracy() && loc.accuracy > 30f)   // ONEFEED-2026-10-19: fused has no "network" label -- worse than 30 m = a Wi-Fi/cell guess
        GtBoard.myFix(lat, lon, loc?.let { boardFix(it) })
    }

    /** EVERY message: status for every cart from the time since it was last heard, order, lead / tail, distances. No timer. */
    private fun boardRecompute(now: Long) = GtBoard.recompute(now)   // BOARDA2-2026-12-03: the board is shared (GtBoard)







    // Phone GPS helper -- used when radio has no GPS fix or no radio connected
    private fun getPhoneLocation(): android.location.Location? {
        // Prefer live GPS from ConvoyGpsService (fresh fixes via requestLocationUpdates)
        val svcLat = gpsService?.lastLat
        val svcLon = gpsService?.lastLon
        if (svcLat != null && svcLon != null && svcLat != 0.0 && svcLon != 0.0) {
            val loc = android.location.Location("gps")
            loc.latitude = svcLat
            loc.longitude = svcLon
            return loc
        }
        // Active phone GPS listener (standalone mode)
        val live = livePhoneLocation
        if (live != null && live.latitude != 0.0 && live.longitude != 0.0) {
            return live
        }
        // Fallback: system GPS cache (may be stale)
        return try {
            val lm = appContext.getSystemService(android.content.Context.LOCATION_SERVICE) as? android.location.LocationManager
            lm?.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
        } catch (e: SecurityException) { null }
    }



    /** COTBOARD-2026-10-15 (T5.4a-2): a CoT message was received -- the board's input (the twin of onBoardHeard, which T5.5 removes). */
    private fun onBoardMessage(msg: com.grouptrack.comm.CommMessage, fromTablet: Boolean = false) =
        GtBoard.message(msg, fromTablet)   // BOARDA2-2026-12-03: the board is shared (GtBoard)

    /** BOARDA2-2026-12-03: android.location.Location -> the board's fix (the same fields the board read). */
    private fun boardFix(l: android.location.Location) = GtBoardFix(l.latitude, l.longitude, l.altitude, l.hasAltitude(),
        l.speed, l.bearing, l.hasSpeed() && l.hasBearing(), l.time)

    /** BOARDA2-2026-12-03: the board's platform values -- each one the ViewModel member the board read before it moved to GtBoard.
     *  onReal / onTabletCart / onPolyline hand the board's ride-recording lines to the shared GtRide (RIDESHARE-2026-12-05). */
    private fun boardHost(): GtBoardHost = object : GtBoardHost {
        override fun nowMs(): Long = System.currentTimeMillis()
        override fun myRadioNum(): Int? = this@ConvoyViewModel.myRadioNum()
        override fun myCartId(): String = resolveMyCartId()
        override fun tabletHasGps(): Boolean = this@ConvoyViewModel.tabletHasGps
        override fun linkTalking(): Boolean = commLink.health.value.talking
        override fun reportingSecs(): Int? = reportingNowSecs.value
        override fun memberName(num: String): String? = commMessaging.memberName(num)
        override fun members(): List<com.grouptrack.comm.Member> = commMessaging.members()
        override fun rideRole(num: Int): String = takRideRole(num)
        override fun checkedIn(): Boolean = checkIn.value != null
        override fun checkInRole(): String = checkIn.value?.role ?: ""
        override fun callsign(): String = tickCallsign()
        override fun rideStartMs(): Long = rideStartTimeMs
        override fun admissionWindowHours(): Int = this@ConvoyViewModel.admissionWindowHours
        override fun removedCarts(): Map<String, String> = _removedCarts.value
        override fun tabletFix(): GtBoardFix? = getPhoneLocation()?.let { boardFix(it) }
        override fun lockedLeadId(): String? = lockedLeadNodeId
        override fun leadLocked(): Boolean = _leadLockedFlag
        override fun setLead(id: String?) = setLeadCart(id)
        override fun show(state: GtConvoyEngine.ConvoyState) { _convoyState.value = state }
        override fun refreshed(state: GtConvoyEngine.ConvoyState) {
            GrpAwarenessLauncher.ridingGroup.value = state.nodes.any { !it.isMyCart }   // TICKSMALL-2026-10-15: the power-cycle banner's condition
            // PANELBOARD-2026-10-15 (T5.4d, the tick's refresh moved): an open cart panel shows that cart's latest values on every payload
            if (_hudMode.value == HudMode.NODE && _selectedNode.value != null) {
                _selectedNode.value = state.nodes.firstOrNull { it.nodeId == _selectedNode.value?.nodeId }
            }
        }
        // android.util.Log, NOT gtLogger -- gtLogger output does not reach logcat (proven 11-20).
        override fun logcat(tag: String, msg: String) { android.util.Log.i(tag, msg) }
        override fun onPolyline(num: Int, myNum: Int?, msg: com.grouptrack.comm.CommMessage, nowMs: Long) = GtRide.onPolyline(num, myNum, msg, nowMs)
        override fun onReal(cart: GtConvoyNode?, id: String, num: Int, myNum: Int?, msg: com.grouptrack.comm.CommMessage, nowMs: Long) =
            GtRide.onReal(cart, id, num, myNum, msg, nowMs)   // RIDESHARE-2026-12-05: the ride-recording lines, moved to GtRide verbatim
        override fun onTabletCart(cart: GtConvoyNode, lat: Double, lon: Double, nowMs: Long) = GtRide.onTabletCart(cart, lat, lon, nowMs)
    }

    /** RIDESHARE-2026-12-05: the riding layer's platform values -- each one the ViewModel member GtRide's code read before it moved. */
    private fun rideHost(): GtRideHost = object : GtRideHost {
        override fun nowMs(): Long = System.currentTimeMillis()
        override fun trackActive(): Boolean = _trackActive.value
        override fun lockedLeadId(): String? = lockedLeadNodeId
        override fun myCartId(): String = resolveMyCartId()
        override fun myRadioNum(): Int? = this@ConvoyViewModel.myRadioNum()
        override fun checkInRole(): String = checkIn.value?.role ?: ""
        override fun polyCallsign(): String = checkIn.value?.callsign?.trim()?.ifEmpty { null } ?: profileCallsign.ifEmpty { "GroupTrack" }
        override fun offTrackMiles(): Double = ConvoyConfig.OFF_TRACK_MILES.toDouble()
        override fun radioFixToRecorder(): Boolean = gpsService?.useRadioGps == true && _routeRecording.value
        override fun onRadioPosition(lat: Double, lon: Double, altM: Double) { gpsService?.onRadioPosition(lat, lon, altM) }
        override suspend fun deliverPolyline(p: com.grouptrack.comm.GapPolyline): com.grouptrack.comm.CommResult = commMessaging.deliverPolyline(p)
        override fun toast(msg: String) { android.widget.Toast.makeText(appContext, msg, android.widget.Toast.LENGTH_LONG).show() }
    }

    // BOARDA2-2026-12-03: cartFromMember / cartFromMessage / myTabletCart moved to GtBoard (shared), verbatim.


    sealed class DownloadState {
        object Idle : DownloadState()
        data class Downloading(val downloaded: Int, val total: Int, val failCount: Int) : DownloadState()
        data class Complete(val summary: DownloadSummary) : DownloadState()
        object Cancelled : DownloadState()
        data class Error(val message: String) : DownloadState()
    }

    data class PendingDownload(
        val tileCount: Int, val sizeMB: Float, val withinCeiling: Boolean,
        val north: Double, val south: Double, val east: Double, val west: Double,
        val sourceName: String, val sourceUrl: String
    )

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()
    private val _pendingDownload = MutableStateFlow<PendingDownload?>(null)
    val pendingDownload: StateFlow<PendingDownload?> = _pendingDownload.asStateFlow()
    private var activeEntryId: String? = null
    var downloadStartTime: Long = 0L

    fun setPendingDownload(pending: PendingDownload) { _pendingDownload.value = pending }
    fun clearPendingDownload() { _pendingDownload.value = null }

    fun startDownload(context: android.content.Context, pending: PendingDownload) {
        clearPendingDownload()
        downloadStartTime = System.currentTimeMillis()
        // Enqueue to background download queue instead of inline coroutine
        val entry = DownloadQueueManager.enqueue(
            context, pending.north, pending.south, pending.east, pending.west,
            label = pending.sourceName
        )
        activeEntryId = entry.id
        observeQueueEntry(entry.id)
    }

    /** Observe a queue entry and bridge its progress to the existing DownloadState flow. */
    private fun observeQueueEntry(entryId: String) {
        viewModelScope.launch {
            DownloadQueueManager.queue.collect { entries ->
                val entry = entries.find { it.id == entryId } ?: return@collect
                _downloadState.value = when (entry.status) {
                    QueueStatus.QUEUED -> DownloadState.Downloading(0, entry.totalTiles, 0)
                    QueueStatus.DOWNLOADING -> DownloadState.Downloading(
                        entry.downloadedTiles, entry.totalTiles, entry.failedTiles
                    )
                    QueueStatus.COMPLETE -> {
                        val avgBytes = 15_360L
                        val mb = (entry.downloadedTiles * avgBytes) / (1024f * 1024f)
                        DownloadState.Complete(DownloadSummary(entry.downloadedTiles, entry.failedTiles, mb))
                    }
                    QueueStatus.FAILED -> DownloadState.Error("Download failed after ${entry.retryCount} retries")
                    QueueStatus.CANCELLED -> DownloadState.Cancelled
                    QueueStatus.PAUSED -> DownloadState.Downloading(
                        entry.downloadedTiles, entry.totalTiles, entry.failedTiles
                    )
                }
            }
        }
    }

    fun cancelDownload() {
        activeEntryId?.let { DownloadQueueManager.cancel(it) }
        _downloadState.value = DownloadState.Cancelled
        viewModelScope.launch {
            kotlinx.coroutines.delay(2_000L)
            _downloadState.value = DownloadState.Idle
        }
    }

    override fun onCleared() {
        super.onCleared()
    }
}
