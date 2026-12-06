package com.grouptrack.shared.ui

// IOSVM-2026-12-06 (iPad 3): THE iPAD'S PRIMITIVES for the SHARED view model (ConvoyViewModelShared) and the SHARED recorder
// (ConvoyRecorder) -- the same three interfaces Android implements (AndroidVmPlatform, ConvoySettingsRepository, ConvoyGpsService).
// Device facts and actions only, no rules: every member is a call the iPad already made before this patch (named beside it).
// The rules -- the board, the ride layer, REC, the record steps, the ONEFEED recorder rules, save / discard -- are the shared code's.

import com.geeksville.mesh.convoy.ConvoyRecorder
import com.geeksville.mesh.convoy.ConvoyRecorderHost
import com.geeksville.mesh.convoy.ConvoyViewModelPlatform
import com.geeksville.mesh.convoy.ConvoyVmSettings
import com.geeksville.mesh.convoy.GtBoardFix
import com.geeksville.mesh.convoy.TabletLocation
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.platform.GtIosLocation
import com.grouptrack.shared.platform.IosClock
import com.grouptrack.shared.platform.IosImportPaths
import com.grouptrack.shared.platform.IosSettings
import com.grouptrack.shared.settings.GtGroupMode
import com.grouptrack.shared.settings.GtRideSettings
import com.grouptrack.shared.text.GtLocalTime
import com.grouptrack.shared.track.GtTracks
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.Foundation.NSDate
import platform.Foundation.NSTimeZone
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localTimeZone
import platform.CoreTelephony.CTTelephonyNetworkInfo

/**
 * IOSGPS-2026-12-06: DOES THIS DEVICE HAVE A GPS RECEIVER? Android asks the system (LocationManager lists GPS_PROVIDER). iOS has no such
 * call; the device fact it does expose is the CELLULAR MODEM, which is where Apple puts the GPS receiver (every iPhone; an iPad only in
 * its Wi-Fi + Cellular version). CoreTelephony lists the device's cellular services: none = no modem = no GPS. Read once, logged.
 * A wrong answer is visible in the log line and on the board (with no GPS my cart comes from the radio).
 */
internal object IosDeviceGps {
    val has: Boolean by lazy {
        val services = try { CTTelephonyNetworkInfo().serviceSubscriberCellularProviders?.size ?: 0 } catch (e: Throwable) { 0 }
        val model = platform.UIKit.UIDevice.currentDevice.model
        (services > 0).also { g -> gtLogger("IOSGPS").i { "IOSGPS-2026-12-06 " + model + ": cellular services=" + services + " -> GPS " + (if (g) "YES" else "NO -- the radio's position is used") } }
    }
}

/**
 * IOSVM-2026-12-06: the iPad's ONE position feed, handed out to every listener -- Android's TabletPosition (one feed, many
 * listeners: the view model's my-cart feed and the recorder's). GtIosLocation has one onPosition slot; this owns it.
 * Main thread only, as GtIosLocation's delegate.
 */
internal object IosPositionFeed {
    private val listeners = LinkedHashMap<Any, (TabletLocation) -> Unit>()
    private fun here(lat: Double, lon: Double): TabletLocation {
        val acc = GtIosLocation.accuracyM()   // CODE RULE 1: null = CoreLocation reported no valid accuracy
        val fix = GtIosLocation.boardFix() ?: GtBoardFix(lat, lon, 0.0, false, 0f, 0f, false, IosClock.epochMs())
        return TabletLocation(lat, lon, "gps", acc != null, acc?.toFloat() ?: 0f, fix)
    }
    fun add(key: Any, l: (TabletLocation) -> Unit): Boolean {
        GtIosLocation.start()   // idempotent -- the iPad's startup already started it
        listeners[key] = l
        GtIosLocation.onPosition = { lat, lon, _ -> val t = here(lat, lon); listeners.values.toList().forEach { it(t) } }
        return true
    }
    fun remove(key: Any) { listeners.remove(key) }
    fun last(): TabletLocation? = GtIosLocation.here()?.let { here(it[0], it[1]) }
}

/** IOSVM-2026-12-06: ConvoyViewModelPlatform -- Android's AndroidVmPlatform, member for member, with the iPad's calls. */
internal class IosVmPlatform(private val say: (String, String) -> Unit, private val onMessage: (String, String) -> Unit) : ConvoyViewModelPlatform {
    // the iPad's own calls (GtIosPanels: `group` / applyMode)
    override fun loadGroupMode() { GtGroupMode.load(IosSettings(), defaultWhenUnset = true) }
    override fun setGroupMode(on: Boolean) { GtGroupMode.set(IosSettings(), on) }
    override fun tabletHasGps(): Boolean = IosDeviceGps.has   // IOSGPS-2026-12-06: the device's answer (was a hard-coded true)
    // CoreLocation exposes no satellite count (GtIosLocation.lamp's note). Read only by gpsLamp(); the iPad's lamp is GtIosLocation.lamp().
    override fun satsInFix(): Int = 0
    override fun addTabletListener(l: (TabletLocation) -> Unit): Boolean = IosPositionFeed.add(l, l)
    override fun removeTabletListener(l: (TabletLocation) -> Unit) { IosPositionFeed.remove(l) }
    override fun lastKnownGps(): TabletLocation? = IosPositionFeed.last()
    override fun hasFineLocation(): Boolean = CLLocationManager.authorizationStatus().let {
        it == kCLAuthorizationStatusAuthorizedWhenInUse || it == kCLAuthorizationStatusAuthorizedAlways }
    override fun deviceModel(): String = platform.UIKit.UIDevice.currentDevice.model   // the iPad board host's last callsign fallback
    override fun profileCallsign(): String? = IosProfile.store.load()?.callsign        // the check-in sheet's loadProfile
    override fun toast(msg: String) { say("toast", msg) }
    // the iPad board host's logcat: gtLogger, plus BOARDB2DIAG-2026-12-03 (DIAGNOSTIC) ADMITWINDOW to LOG + on a change, else every 30 s
    private var diagHead = ""
    private var diagMs = 0L
    override fun logcat(tag: String, msg: String) {
        gtLogger(tag).i { msg }
        if (tag == "ADMITWINDOW") {
            val head = msg.substringBefore(" in the node db")
            val t = IosClock.epochMs()
            if (head != diagHead || t - diagMs > 30_000L) { diagHead = head; diagMs = t; onMessage("board", msg) }
        }
    }
    override fun convoyLog(msg: String) { gtLogger("ConvoyVM").i { msg } }   // the iPad rec host's log
    override fun callers(drop: Int, take: Int): String =
        Throwable().stackTraceToString().lines().drop(drop + 2).take(take).joinToString(" < ") { it.trim() }
    override fun localNow(): GtLocalTime = IosClock.localNow()
    override fun zoneOffsetMs(epochMs: Long): Int =
        NSTimeZone.localTimeZone.secondsFromGMTForDate(NSDate.dateWithTimeIntervalSince1970(epochMs / 1000.0)).toInt() * 1000
    // the iPad board's maps were plain HashMaps -- it runs on the main thread only (GtBoard.kt header)
    override fun <K, V> concurrentMap(): MutableMap<K, V> = HashMap()
    // iOS has no service to start or bind: the recorder runs in the app; its primitives are installed here, then "connected"
    override fun startRecorderService() { ConvoyRecorder.host = IosRecorderHost }
    override fun bindRecorder(onConnected: () -> Unit, onDisconnected: () -> Unit) { ConvoyRecorder.host = IosRecorderHost; onConnected() }
    override fun unbindRecorder() {}
    // the iPad END save's own calls (IosWriteDb.tracks / IosWriteDb.reader). CODE RULE 1: the database did not open -> ERROR / null
    override fun resolveTrackAdd(name: String, file: Path): GtTracks.AddOutcome =
        IosWriteDb.tracks()?.resolveTrackAdd(name, file) ?: GtTracks.AddOutcome.ERROR
    override fun trackIdForGpxText(text: String): String? = IosWriteDb.reader()?.trackIdForGpxText(text)
}

/** IOSVM-2026-12-06: ConvoyVmSettings -- the iPad's GtRideSettings (NSUserDefaults "convoy_settings", Android's keys) as flows. */
internal class IosVmSettings(private val s: GtRideSettings) : ConvoyVmSettings {
    private val drop = MutableStateFlow(s.signalDropMinutes())
    private val lost = MutableStateFlow(s.signalLostMinutes())
    private val off = MutableStateFlow(s.offTrackMilesSaved())
    private val adm = MutableStateFlow(s.admissionWindowHours())
    private val removed = MutableStateFlow(s.removedCartsForToday())
    override val signalDropMinutes: Flow<Float> = drop
    override val signalLostMinutes: Flow<Float> = lost
    override val offTrackMilesSaved: Flow<Float?> = off
    override val admissionWindowHours: Flow<Int> = adm
    override val removedCartsForToday: Flow<Map<String, String>> = removed
    override fun refresh() {
        drop.value = s.signalDropMinutes(); lost.value = s.signalLostMinutes(); off.value = s.offTrackMilesSaved()
        adm.value = s.admissionWindowHours(); removed.value = s.removedCartsForToday()
    }
    override suspend fun removeCart(nodeId: String, callsign: String) { s.removeCart(nodeId, callsign); removed.value = s.removedCartsForToday() }
    override suspend fun clearRemovedCarts() { s.clearRemovedCarts(); removed.value = s.removedCartsForToday() }
    override suspend fun reinstateCart(nodeId: String) { s.reinstateCart(nodeId); removed.value = s.removedCartsForToday() }
}

/** IOSVM-2026-12-06: ConvoyRecorderHost -- Android's ConvoyGpsService primitives, with the iPad's calls. */
internal object IosRecorderHost : ConvoyRecorderHost {
    override val clock = IosClock
    override fun tracksDir(): Path = IosImportPaths().tracksDir()   // the iPad END save's folder
    override fun hasGps(): Boolean = IosDeviceGps.has               // IOSGPS-2026-12-06: the device's answer, as tabletHasGps
    private val key = Any()
    override fun startFeed(onFix: (Double, Double, Double, Float?) -> Unit): Boolean =
        IosPositionFeed.add(key) { t -> onFix(t.latitude, t.longitude, t.fix.altitudeM, if (t.hasAccuracy()) t.accuracy else null) }
    override fun stopFeed() { IosPositionFeed.remove(key) }
    // Android: wake lock + notification. iOS keeps a recording alive through location-Always (GtRecFlow asks for it); nothing to hold.
    override fun keepAlive(state: ConvoyRecorder.State) {}
}
