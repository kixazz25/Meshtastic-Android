// CONFIGTOOL-2026-12-04 (gt_radioengine_2026-12-04_v1.py)
package com.grouptrack.shared.comm

import com.grouptrack.comm.ConfigCheck
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/**
 * CONFIGTOOL-2026-12-04 (Fred 12:38-12:42 "common code to two separate platform-independent APIs to handle the writes") --
 * APPLY RIDE TO RADIO, the engine, SHARED as PLAIN values. Moved from Android's RadioConfigurator (the values, the plan, the verify)
 * and RadioConfigWriter (the process): the same rules, the same order, the same numbers -- each keeps its owner tag:
 *   RADIOCFG-2026-09-25 / RADIONAME-2026-10-31 / TXMAX-2026-09-26 / POLYLINE-2026-10-20 (rebroadcast ALL) / RADIODEFAULTS-2026-10-06
 *   (position flags, serial) / NOPIN-2026-10-04 (Bluetooth NO_PIN) / RELEASEF-2026-10-08 GPSPINOFF / RADIOORDER-2026-10-31 (channel LAST)
 *   / GAP3 / FINALCYCLE-2026-09-26 / OWNNODE-2026-09-26.
 * Enum values travel as their Meshtastic NAMES (e.g. "US", "MEDIUM_FAST", "CLIENT") -- each platform maps them to its own protos.
 * The radio is reached ONLY through [GtRadioOps]; each platform implements it over its own stack and writes a section by READING the
 * radio's section and changing ONLY the managed fields (a Meshtastic config write replaces the whole section).
 * ORDER (Fred 12:42): the iPad uses this first; Android keeps its proven RadioConfigurator/Writer until the iPad apply is proven on a
 * real radio, then SYNC-CONFIG moves Android onto this.
 */

/** The reporting group: what a radio needs to send its own position (RadioConfigurator.ReportingValues). */
data class GtReporting(
    val broadcastSecs: Int, val smartEnabled: Boolean, val smartMinIntervalSecs: Int, val smartMinDistanceMeters: Int,
    val gpsMode: String, val gpsUpdateSecs: Int, val txEnabled: Boolean, val fixedPosition: Boolean,
    val positionPrecision: Int,      // on the CHANNEL (module settings); 32 = full precision
    val positionFlags: Int, val serialEnabled: Boolean,
)

/** Every value the apply manages (RadioConfigurator.ManagedValues). */
class GtManaged(
    val ownerLongName: String?,      // RADIONAME-2026-10-31 CODE RULE 1: null = KEEP the radio's own name (nothing typed) -- group 1a skipped
    val region: String, val preset: String, val frequencySlot: Int, val hopLimit: Int, val txPower: Int,
    val role: String, val channelName: String, val key: ByteArray,
    val reporting: GtReporting,
    val bluetoothMode: String,       // NOPIN-2026-10-04: GroupTrack's standard is NO_PIN; Bluetooth always enabled
)

/** What the radio holds now, for the managed fields only (Android: read from its DeviceProfile). CODE RULE 1: a null section value =
 *  the radio returned no such section (bluetooth / serial may be absent on a fresh radio -- written whole, as Android does). */
class GtRadioNow(
    val ownerLongName: String,
    val usePreset: Boolean, val region: String, val preset: String, val frequencySlot: Int, val hopLimit: Int, val txPower: Int,
    val txEnabled: Boolean, val role: String, val rebroadcastMode: String,
    val channelName: String, val key: ByteArray, val positionPrecision: Int,
    val broadcastSecs: Int, val smartEnabled: Boolean, val smartMinIntervalSecs: Int, val smartMinDistanceMeters: Int,
    val gpsMode: String, val gpsUpdateSecs: Int, val fixedPosition: Boolean, val positionFlags: Int, val gpsEnGpio: Int,
    val bluetoothEnabled: Boolean?, val bluetoothMode: String?, val serialEnabled: Boolean?,
)

/** Group 1b's sections: only the managed fields; the platform keeps every other field of the radio's section. CODE RULE 1: null = unchanged. */
data class GtLoraWrite(val preset: String, val region: String, val frequencySlot: Int, val hopLimit: Int, val txPower: Int, val txEnabled: Boolean)   // + use_preset = true
data class GtDeviceWrite(val role: String)                                                                                                          // + rebroadcast_mode = ALL
data class GtPositionWrite(val broadcastSecs: Int, val smartEnabled: Boolean, val smartMinIntervalSecs: Int, val smartMinDistanceMeters: Int,
    val gpsMode: String, val gpsUpdateSecs: Int, val fixedPosition: Boolean, val positionFlags: Int)                                                // + gps_en_gpio = 0
data class GtChannelWrite(val name: String, val key: ByteArray, val positionPrecision: Int)                                                         // the PRIMARY channel
data class GtBluetoothWrite(val mode: String)                                                                                                       // + enabled = true

/** The writes for one apply, in Nathan's groups (RadioConfigurator.ConfigPlan). A null member = already right -> that write is SKIPPED. */
class GtPlan(
    val ownerLongName: String?, val lora: GtLoraWrite?, val device: GtDeviceWrite?, val position: GtPositionWrite?,
    val channel: GtChannelWrite?, val bluetooth: GtBluetoothWrite?, val serialEnabled: Boolean?,
    val changes: List<String>,       // "field: old -> new", managed fields only
) { val isEmpty: Boolean get() = changes.isEmpty() }

/** Everything the writer needs from the radio (RadioConfigWriter.RadioOps), as plain values. Each platform implements it. */
interface GtRadioOps {
    /** true = the link is CONNECTED (Android: ConnectionState.Connected). */
    val connected: Flow<Boolean>
    fun isConnected(): Boolean
    suspend fun setOwner(longName: String)
    /** Group 1b: lora + device + position in ONE settings transaction (begin edit .. commit edit). Each null = not written. */
    suspend fun writeSettings(lora: GtLoraWrite?, device: GtDeviceWrite?, position: GtPositionWrite?)
    suspend fun writeSerial(enabled: Boolean)
    suspend fun writeBluetooth(w: GtBluetoothWrite)
    suspend fun writeChannel(w: GtChannelWrite)
    /** Drop the app's Bluetooth link. */
    suspend fun disconnect()
    /** Reconnect to the saved radio. */
    suspend fun reconnect()
    /** All managed values, as the radio holds them after the latest (re)connect. */
    suspend fun retrieve(): GtRadioNow
    /** OWNNODE-2026-09-26: the app's OWN radio's node number as it currently holds it. CODE RULE 1: null = not (yet) received -- the
     *  real state being waited for. */
    fun ownNodeNum(): Int?
}

data class GtWriterTiming(
    val settleMs: Long = 15_000, val dropWaitMs: Long = 10_000, val cycleGapMs: Long = 3_000, val ownNodeTimeoutMs: Long = 30_000,
    val finalWaitMs: Long = 30_000, val reconnectTimeoutMs: Long = 60_000, val afterConnectMs: Long = 1_500, val pollMs: Long = 1_000,
)

sealed class GtWriteResult {
    class Done(val after: GtRadioNow, val checks: List<ConfigCheck>, val groupsWritten: List<String>) : GtWriteResult() {
        val verified: Boolean get() = checks.all { it.ok }
    }
    class Stopped(val group: String, val reason: String, val groupsWritten: List<String>) : GtWriteResult()
}

object GtRadioEngine {
    // ---------------------------------------------------------------- targets (RadioConfigurator.fromRideFile)
    /** A ride (or the GroupTrack default): network.mesh from the ride; the reporting group from the DEFAULT's network.standalone;
     *  the owner = the rider's callsign. */
    fun fromRideFile(rideDoc: String, defaultDoc: String, callsign: String): GtManaged {
        fun obj(e: JsonObject, k: String): JsonObject = (e[k] ?: throw IllegalArgumentException("no '$k'")).jsonObject
        fun str(e: JsonObject, k: String): String = (e[k] ?: throw IllegalArgumentException("no '$k'")).jsonPrimitive.content
        fun int(e: JsonObject, k: String): Int = (e[k] ?: throw IllegalArgumentException("no '$k'")).jsonPrimitive.int
        fun bool(e: JsonObject, k: String): Boolean = (e[k] ?: throw IllegalArgumentException("no '$k'")).jsonPrimitive.boolean
        val mesh = obj(obj(Json.parseToJsonElement(rideDoc).jsonObject, "network"), "mesh")
        val st = obj(obj(Json.parseToJsonElement(defaultDoc).jsonObject, "network"), "standalone")
        return GtManaged(
            ownerLongName = callsign.trim().ifEmpty { null },
            region = str(mesh, "region"), preset = str(mesh, "preset"), frequencySlot = int(mesh, "frequencySlot"),
            hopLimit = int(mesh, "hopLimit"), txPower = int(mesh, "txPower"), role = str(mesh, "role"),
            channelName = str(mesh, "channelName"),
            key = (str(mesh, "key").decodeBase64() ?: throw IllegalArgumentException("key is not base64")).toByteArray(),
            reporting = GtReporting(
                broadcastSecs = int(st, "positionBroadcastSecs"), smartEnabled = bool(st, "smartPositionEnabled"),
                smartMinIntervalSecs = int(st, "smartMinIntervalSecs"), smartMinDistanceMeters = int(st, "smartMinDistanceMeters"),
                gpsMode = str(st, "gpsMode"), gpsUpdateSecs = int(st, "gpsUpdateSecs"), txEnabled = bool(st, "txEnabled"),
                fixedPosition = bool(st, "fixedPosition"), positionPrecision = int(st, "positionPrecision"),
                positionFlags = int(st, "positionFlags"), serialEnabled = bool(st, "serialEnabled"),
            ),
            bluetoothMode = str(st, "bluetoothMode"),
        )
    }

    // ---------------------------------------------------------------- the overlay (RadioConfigurator.build)
    /** The writes: ONLY managed fields; unchanged groups skipped. */
    fun build(cur: GtRadioNow, t: GtManaged): GtPlan {
        val changes = mutableListOf<String>()
        fun <T> note(field: String, old: T, new: T) { if (old != new) changes += "$field: $old -> $new" }
        val owner = if (t.ownerLongName != null && cur.ownerLongName != t.ownerLongName) t.ownerLongName else null   // RADIONAME-2026-10-31
        note("owner", cur.ownerLongName, t.ownerLongName ?: cur.ownerLongName)

        val txPower = if (t.txPower == 0 && cur.txPower > 0) cur.txPower else t.txPower   // TXMAX-2026-09-26
        note("use_preset", cur.usePreset, true); note("region", cur.region, t.region)
        note("preset", cur.preset, t.preset); note("frequency slot", cur.frequencySlot, t.frequencySlot)
        note("hop limit", cur.hopLimit, t.hopLimit); note("tx power", cur.txPower, txPower)
        note("tx enabled", cur.txEnabled, t.reporting.txEnabled)
        val loraChanged = !cur.usePreset || cur.region != t.region || cur.preset != t.preset || cur.frequencySlot != t.frequencySlot ||
            cur.hopLimit != t.hopLimit || cur.txPower != txPower || cur.txEnabled != t.reporting.txEnabled

        note("role", cur.role, t.role)
        note("rebroadcast mode", cur.rebroadcastMode, "ALL")   // POLYLINE-2026-10-20: relays every packet (TAK included)
        val deviceChanged = cur.role != t.role || cur.rebroadcastMode != "ALL"

        val r = t.reporting
        note("channel name", cur.channelName, t.channelName)
        note("position precision", cur.positionPrecision, r.positionPrecision)
        val keyChanged = !cur.key.contentEquals(t.key)
        if (keyChanged) changes += "channel key: changed"
        val channelChanged = cur.channelName != t.channelName || cur.positionPrecision != r.positionPrecision || keyChanged

        note("broadcast interval", cur.broadcastSecs, r.broadcastSecs)
        note("smart position", cur.smartEnabled, r.smartEnabled)
        note("smart interval", cur.smartMinIntervalSecs, r.smartMinIntervalSecs)
        note("smart distance", cur.smartMinDistanceMeters, r.smartMinDistanceMeters)
        note("gps mode", cur.gpsMode, r.gpsMode); note("gps update", cur.gpsUpdateSecs, r.gpsUpdateSecs)
        note("fixed position", cur.fixedPosition, r.fixedPosition)
        note("position flags", cur.positionFlags, r.positionFlags)
        note("gps power pin", cur.gpsEnGpio, 0)   // RELEASEF-2026-10-08 GPSPINOFF
        val positionChanged = cur.broadcastSecs != r.broadcastSecs || cur.smartEnabled != r.smartEnabled ||
            cur.smartMinIntervalSecs != r.smartMinIntervalSecs || cur.smartMinDistanceMeters != r.smartMinDistanceMeters ||
            cur.gpsMode != r.gpsMode || cur.gpsUpdateSecs != r.gpsUpdateSecs || cur.fixedPosition != r.fixedPosition ||
            cur.positionFlags != r.positionFlags || cur.gpsEnGpio != 0

        // RADIODEFAULTS-2026-10-06: a radio without a serial section gets one written (Android: SerialConfig() default enabled=false)
        val serNow = cur.serialEnabled ?: false
        note("serial enabled", serNow, r.serialEnabled)
        val serialChanged = cur.serialEnabled == null || serNow != r.serialEnabled
        // NOPIN-2026-10-04: Bluetooth enabled, pairing NO_PIN; a radio without a Bluetooth section gets a full one written
        note("bluetooth pairing", cur.bluetoothMode ?: "RANDOM_PIN", t.bluetoothMode)
        note("bluetooth enabled", cur.bluetoothEnabled ?: false, true)
        val btChanged = cur.bluetoothMode == null || cur.bluetoothMode != t.bluetoothMode || cur.bluetoothEnabled != true

        return GtPlan(
            ownerLongName = owner,
            lora = if (loraChanged) GtLoraWrite(t.preset, t.region, t.frequencySlot, t.hopLimit, txPower, r.txEnabled) else null,
            device = if (deviceChanged) GtDeviceWrite(t.role) else null,
            position = if (positionChanged) GtPositionWrite(r.broadcastSecs, r.smartEnabled, r.smartMinIntervalSecs, r.smartMinDistanceMeters,
                r.gpsMode, r.gpsUpdateSecs, r.fixedPosition, r.positionFlags) else null,
            channel = if (channelChanged) GtChannelWrite(t.channelName, t.key, r.positionPrecision) else null,
            bluetooth = if (btChanged) GtBluetoothWrite(t.bluetoothMode) else null,
            serialEnabled = if (serialChanged) r.serialEnabled else null,
            changes = changes,
        )
    }

    // ---------------------------------------------------------------- the verify (RadioConfigurator.verify)
    fun verify(a: GtRadioNow, t: GtManaged): List<ConfigCheck> {
        val r = t.reporting
        fun c(f: String, e: Any?, x: Any?) = ConfigCheck(f, e.toString(), x.toString())
        fun keyId(k: ByteArray) = k.toByteString().sha256().hex().take(12)
        return listOf(
            c("owner", t.ownerLongName ?: a.ownerLongName, a.ownerLongName),
            c("region", t.region, a.region), c("preset", t.preset, a.preset),
            c("use preset", true, a.usePreset), c("frequency slot", t.frequencySlot, a.frequencySlot),
            c("hop limit", t.hopLimit, a.hopLimit), c("tx power", if (t.txPower == 0 && a.txPower > 0) a.txPower else t.txPower, a.txPower),
            c("tx enabled", r.txEnabled, a.txEnabled), c("role", t.role, a.role),
            c("rebroadcast mode", "ALL", a.rebroadcastMode),
            c("channel name", t.channelName, a.channelName),
            c("channel key", keyId(t.key), keyId(a.key)),
            c("broadcast interval", r.broadcastSecs, a.broadcastSecs),
            c("smart position", r.smartEnabled, a.smartEnabled),
            c("smart interval", r.smartMinIntervalSecs, a.smartMinIntervalSecs),
            c("smart distance", r.smartMinDistanceMeters, a.smartMinDistanceMeters),
            c("gps mode", r.gpsMode, a.gpsMode), c("gps update", r.gpsUpdateSecs, a.gpsUpdateSecs),
            c("fixed position", r.fixedPosition, a.fixedPosition),
            c("position precision", r.positionPrecision, a.positionPrecision),
            c("bluetooth pairing", t.bluetoothMode, a.bluetoothMode),
            c("bluetooth enabled", true, a.bluetoothEnabled),
            c("position flags", r.positionFlags, a.positionFlags),
            c("serial enabled", r.serialEnabled, a.serialEnabled),
            c("gps power pin", 0, a.gpsEnGpio),
        )
    }

    // ---------------------------------------------------------------- the writer process (RadioConfigWriter.apply)
    suspend fun apply(ops: GtRadioOps, plan: GtPlan, target: GtManaged, log: (String) -> Unit,
                      timing: GtWriterTiming = GtWriterTiming()): GtWriteResult {
        val written = mutableListOf<String>()
        val ownAtStart = ops.ownNodeNum()   // OWNNODE-2026-09-26
        if (plan.isEmpty) log("RADIOWRITER: nothing to change -- verify only")
        plan.ownerLongName?.let { name ->
            log("RADIOWRITER: group 1a -- owner '$name'")
            ops.setOwner(name)
            written += "1a owner"
            if (!waitBack(ops, "1a owner", log, timing)) return GtWriteResult.Stopped("1a owner", "radio did not come back", written)
        }
        if (plan.lora != null || plan.device != null || plan.position != null) {
            val parts = listOfNotNull(plan.lora?.let { "lora" }, plan.device?.let { "device" }, plan.position?.let { "position" })
            log("RADIOWRITER: group 1b -- begin, ${parts.joinToString(" + ")}, commit")
            ops.writeSettings(plan.lora, plan.device, plan.position)
            written += "1b " + parts.joinToString("+")
            if (!waitBack(ops, "1b settings", log, timing)) return GtWriteResult.Stopped("1b settings", "radio did not come back", written)
        }
        // RADIOORDER-2026-10-31 (Fred 15:48): serial (3) and Bluetooth (4) BEFORE the channel (2), which is LAST.
        plan.serialEnabled?.let { en ->
            log("RADIOWRITER: group 3 -- serial enabled=$en")
            ops.writeSerial(en)
            written += "3 serial"
            if (!waitBack(ops, "3 serial", log, timing)) return GtWriteResult.Stopped("3 serial", "radio did not come back", written)
        }
        plan.bluetooth?.let { bt ->
            log("RADIOWRITER: group 4 -- bluetooth enabled=true pairing=${bt.mode} (before the channel)")
            ops.writeBluetooth(bt)
            written += "4 bluetooth"
            if (!waitBack(ops, "4 bluetooth", log, timing)) return GtWriteResult.Stopped("4 bluetooth",
                "the radio's Bluetooth pairing changed to No PIN -- forget the radio in Bluetooth settings, pair it again, then check in again", written)
        }
        plan.channel?.let { ch ->
            log("RADIOWRITER: group 2 -- channel '${ch.name}' (key, precision)")
            ops.writeChannel(ch)
            written += "2 channel"
            if (!waitBack(ops, "2 channel", log, timing)) return GtWriteResult.Stopped("2 channel", "radio did not come back", written)
        }
        if (!ops.isConnected()) {
            log("RADIOWRITER: not connected before the retrieve -- waiting")
            if (!waitConnected(ops, timing)) return GtWriteResult.Stopped("retrieve", "radio not connected", written)
        }
        if (written.isNotEmpty()) {   // FINALCYCLE-2026-09-26
            log("RADIOWRITER: final wait ${timing.finalWaitMs / 1000}s, then a clean reconnect")
            delay(timing.finalWaitMs)
            if (!cycle(ops, "final reconnect", log, timing)) return GtWriteResult.Stopped("final reconnect", "radio did not come back", written)
        }
        if (written.isNotEmpty() && !waitOwnNode(ops, ownAtStart, log, timing)) {   // OWNNODE-2026-09-26
            log("RADIOWRITER: own radio record not received -- one more Bluetooth cycle")
            if (!cycle(ops, "own-radio record", log, timing) || !waitOwnNode(ops, ownAtStart, log, timing)) {
                return GtWriteResult.Stopped("reconnect", "the app did not receive its own radio's record -- disconnect and reconnect the radio", written)
            }
        }
        val after = ops.retrieve()
        val checks = verify(after, target)
        log("RADIOWRITER: verify ${checks.count { it.ok }}/${checks.size}" +
            checks.filter { !it.ok }.joinToString("") { " | FAIL ${it.field}: expected ${it.expected}, got ${it.actual}" })
        return GtWriteResult.Done(after, checks, written)
    }

    /** Nathan's settle + the forced Bluetooth cycle + an EXACT connected (RadioConfigWriter.waitBack). */
    private suspend fun waitBack(ops: GtRadioOps, group: String, log: (String) -> Unit, t: GtWriterTiming): Boolean {
        var droppedAfter: Long? = null
        var waited = 0L
        while (waited < t.settleMs) {
            if (droppedAfter == null && !ops.isConnected()) droppedAfter = waited
            delay(t.pollMs); waited += t.pollMs
        }
        log("RADIOWRITER: $group -- settle ${t.settleMs / 1000}s done; radio restarted by itself: " +
            (droppedAfter?.let { "yes, after ~${it / 1000}s" } ?: "no"))
        log("RADIOWRITER: $group -- forced Bluetooth cycle")
        ops.disconnect()
        withTimeoutOrNull(t.dropWaitMs) { ops.connected.first { !it } }
        delay(t.cycleGapMs)
        ops.reconnect()
        val back = waitConnected(ops, t)
        log("RADIOWRITER: $group -- " + if (back) "back (connected)" else "NOT back")
        if (back) delay(t.afterConnectMs)
        return back
    }

    private suspend fun waitOwnNode(ops: GtRadioOps, expected: Int?, log: (String) -> Unit, t: GtWriterTiming): Boolean {
        val ok = withTimeoutOrNull(t.ownNodeTimeoutMs) {
            while (true) {
                val n = ops.ownNodeNum()
                if (n != null && (expected == null || n == expected)) break
                delay(t.pollMs)
            }
            true
        } ?: false
        log("RADIOWRITER: own radio record " + (if (ok) "present" else "NOT received within ${t.ownNodeTimeoutMs / 1000}s"))
        return ok
    }

    private suspend fun cycle(ops: GtRadioOps, label: String, log: (String) -> Unit, t: GtWriterTiming): Boolean {
        log("RADIOWRITER: $label -- extra Bluetooth cycle")
        ops.disconnect()
        withTimeoutOrNull(t.dropWaitMs) { ops.connected.first { !it } }
        delay(t.cycleGapMs)
        ops.reconnect()
        val back = waitConnected(ops, t)
        if (back) delay(t.afterConnectMs)
        log("RADIOWRITER: $label -- " + if (back) "back (connected)" else "NOT back")
        return back
    }

    private suspend fun waitConnected(ops: GtRadioOps, t: GtWriterTiming): Boolean =
        withTimeoutOrNull(t.reconnectTimeoutMs) { ops.connected.first { it } } != null
}
