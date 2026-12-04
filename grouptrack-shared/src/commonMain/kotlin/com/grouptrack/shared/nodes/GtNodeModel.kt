// NODESHARE-2026-12-04: Meshtastic's model, under ITS OWN NAMES, for the copied panels -- built from the comm service's CommNode
// (NODESVC). Computed properties copied from Meshtastic's core/model Node.kt (colors, hasPKC, mismatchKey, validPosition, distance...),
// DistanceExtensions.kt, UnitConversions, DateTimeUtils.formatUptime, Node.isUnmessageableRole. Display only: nothing here writes.
package com.grouptrack.shared.nodes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.Clipboard
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import kotlin.time.Duration.Companion.seconds

// ---- the resources' call forms (compose-resources' names) ----
class StringResource(val text: String)
class DrawableResource(val build: () -> ImageVector)
@Composable fun stringResource(r: StringResource, vararg args: Any?): String = if (args.isEmpty()) r.text else r.text.format(*args)
fun getString(r: StringResource, vararg args: Any?): String = if (args.isEmpty()) r.text else r.text.format(*args)
@Composable fun vectorResource(r: DrawableResource): ImageVector = remember(r) { r.build() }

// ---- the platform's pieces (expect / actual) ----
expect fun gtRelativeTime(timestampMillis: Long): String     // Android: DateUtils.getRelativeTimeSpanString(.., MINUTE, ABBREV_RELATIVE)
expect fun gtDateTime(timestampMillis: Long): String         // the device's short date + time
expect fun gtTodayStartMs(): Long                            // local midnight (the NODES list = active today, Fred 11:54)
expect suspend fun gtCopyText(clipboard: Clipboard, text: String)

object DateFormatter { fun formatRelativeTime(timestampMillis: Long): String = gtRelativeTime(timestampMillis) }
val nowMillis: Long get() = kotlin.time.Clock.System.now().toEpochMilliseconds()
val nowSeconds: Long get() = nowMillis / 1000L

/** String.format for commonMain: %d %s %x %08x %.Nf %% and %1$s-style positions (what the copied code uses). */
fun String.format(vararg args: Any?): String {
    val re = Regex("""%(\d+\$)?(0?)(\d*)(?:\.(\d+))?([dsfx%])""")
    var next = 0
    return re.replace(this) { m ->
        val conv = m.groupValues[5]
        if (conv == "%") return@replace "%"
        val idx = m.groupValues[1].takeIf { it.isNotEmpty() }?.dropLast(1)?.toInt()?.minus(1) ?: next++
        val a = args.getOrNull(idx)
        val body = when (conv) {
            "d" -> (a as? Number)?.toLong()?.toString() ?: a.toString()
            "x" -> ((a as? Number)?.toLong() ?: 0L).let { (if (a is Int) it.toInt().toUInt().toLong() else it).toString(16) }
            "f" -> {
                val d = (a as? Number)?.toDouble() ?: 0.0
                val p = m.groupValues[4].takeIf { it.isNotEmpty() }?.toInt() ?: 6
                var f = 1.0; repeat(p) { f *= 10.0 }
                val r = kotlin.math.round(kotlin.math.abs(d) * f).toLong()
                val ip = r / f.toLong(); val fp = (r % f.toLong()).toString().padStart(p, '0')
                (if (d < 0 && r != 0L) "-" else "") + ip + (if (p > 0) ".$fp" else "")
            }
            else -> a.toString()
        }
        val width = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: 0
        if (m.groupValues[2] == "0") body.padStart(width, '0') else body.padStart(width, ' ')
    }
}

// ---- Meshtastic's proto / model names ----
object Config {
    object DeviceConfig {
        enum class Role(val value: Int) { CLIENT(0), CLIENT_MUTE(1), ROUTER(2), ROUTER_CLIENT(3), REPEATER(4), TRACKER(5), SENSOR(6), TAK(7),
            CLIENT_HIDDEN(8), LOST_AND_FOUND(9), TAK_TRACKER(10), ROUTER_LATE(11), CLIENT_BASE(12) }
    }
    object DisplayConfig {
        enum class DisplayUnits(val value: Int) { METRIC(0), IMPERIAL(1);
            companion object { fun fromValue(v: Int): DisplayUnits? = entries.firstOrNull { it.value == v } } }
    }
}
typealias DisplayUnits = Config.DisplayConfig.DisplayUnits
object MeshPacket {
    enum class TransportMechanism(val value: Int) { TRANSPORT_INTERNAL(0), TRANSPORT_LORA(1), TRANSPORT_LORA_ALT1(2), TRANSPORT_LORA_ALT2(3),
        TRANSPORT_LORA_ALT3(4), TRANSPORT_MQTT(5), TRANSPORT_MULTICAST_UDP(6), TRANSPORT_API(7) }
}
object DataPacket { fun nodeNumToDefaultId(n: Int): String = "!%08x".format(n) }
sealed interface ConnectionState {
    data object Connected : ConnectionState
    data object Connecting : ConnectionState
    data object Disconnected : ConnectionState
    data object DeviceSleep : ConnectionState
}
class HwModel(val name: String)
data class User(val long_name: String = "", val short_name: String = "", val id: String = "", val hw_model: HwModel = HwModel("UNSET"),
    val role: Config.DeviceConfig.Role = Config.DeviceConfig.Role.CLIENT, val public_key: ByteString = ByteString.EMPTY,
    val is_unmessagable: Boolean? = null)
data class DeviceMetrics(val battery_level: Int? = null, val voltage: Float? = null, val channel_utilization: Float? = null,
    val air_util_tx: Float? = null, val uptime_seconds: Int? = null)
data class Position(val latitude_i: Int? = null, val longitude_i: Int? = null, val altitude: Int? = null, val sats_in_view: Int? = null,
    val time: Int = 0)
data class EnvironmentMetrics(val temperature: Float? = null, val relative_humidity: Float? = null, val barometric_pressure: Float? = null,
    val soil_temperature: Float? = null, val soil_moisture: Int? = null, val voltage: Float? = null, val current: Float? = null,
    val iaq: Int? = null)
data class Paxcount(val ble: Int? = null, val wifi: Int? = null)

data class Node(
    val num: Int,
    val user: User = User(),
    val position: Position = Position(),
    val snr: Float = Float.MAX_VALUE,
    val rssi: Int = Int.MAX_VALUE,
    val lastHeard: Int = 0,
    val deviceMetrics: DeviceMetrics = DeviceMetrics(),
    val channel: Int = 0,
    val viaMqtt: Boolean = false,
    val hopsAway: Int = -1,
    val isFavorite: Boolean = false,
    val isIgnored: Boolean = false,
    val isMuted: Boolean = false,
    val environmentMetrics: EnvironmentMetrics = EnvironmentMetrics(),
    val paxcounter: Paxcount = Paxcount(),
    val publicKey: ByteString? = null,
    val notes: String = "",
    val manuallyVerified: Boolean = false,
    val nodeStatus: String? = null,
    val lastTransport: Int = MeshPacket.TransportMechanism.TRANSPORT_LORA.value,
) {
    val colors: Pair<Int, Int>
        get() { // returns foreground and background @ColorInt for each 'num'
            val r = (num and 0xFF0000) shr 16
            val g = (num and 0x00FF00) shr 8
            val b = num and 0x0000FF
            val brightness = ((r * 0.299) + (g * 0.587) + (b * 0.114)) / 255
            val foreground = if (brightness > 0.5) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            val background = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            return foreground to background
        }
    val isUnknownUser get() = user.hw_model.name == "UNSET"
    val hasPKC get() = (publicKey ?: user.public_key).size > 0
    val mismatchKey get() = (publicKey ?: user.public_key) == ERROR_BYTE_STRING
    val batteryLevel get() = deviceMetrics.battery_level
    val voltage get() = deviceMetrics.voltage
    val latitude get() = (position.latitude_i ?: 0) * 1e-7
    val longitude get() = (position.longitude_i ?: 0) * 1e-7
    private fun hasValidPosition(): Boolean = latitude != 0.0 && longitude != 0.0 &&
        (latitude >= -90 && latitude <= 90.0) && (longitude >= -180 && longitude <= 180)
    val validPosition: Position? get() = position.takeIf { hasValidPosition() }
    fun distance(o: Node): Int? = when {
        validPosition == null || o.validPosition == null -> null
        else -> latLongToMeter(latitude, longitude, o.latitude, o.longitude).toInt()
    }
    companion object { val ERROR_BYTE_STRING: ByteString = ByteArray(32) { 0 }.toByteString() }
}

private fun latLongToMeter(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val rad = kotlin.math.PI / 180.0
    val dLat = (lat2 - lat1) * rad; val dLon = (lon2 - lon1) * rad
    val a = kotlin.math.sin(dLat / 2).let { it * it } +
        kotlin.math.cos(lat1 * rad) * kotlin.math.cos(lat2 * rad) * kotlin.math.sin(dLon / 2).let { it * it }
    return 6371000.0 * 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
}

fun Config.DeviceConfig.Role?.isUnmessageableRole(): Boolean = this in listOf(
    Config.DeviceConfig.Role.REPEATER, Config.DeviceConfig.Role.ROUTER, Config.DeviceConfig.Role.ROUTER_LATE,
    Config.DeviceConfig.Role.SENSOR, Config.DeviceConfig.Role.TRACKER, Config.DeviceConfig.Role.TAK_TRACKER)
fun celsiusToFahrenheit(celsius: Float): Float = (celsius * 1.8F) + 32
fun formatUptime(seconds: Int): String {
    if (seconds == 0) return "0s"
    return seconds.toLong().seconds.toComponents { days, hours, minutes, secs, _ ->
        listOfNotNull("${days}d".takeIf { days > 0 }, "${hours}h".takeIf { hours > 0 }, "${minutes}m".takeIf { minutes > 0 },
            "${secs}s".takeIf { secs > 0 }).joinToString(" ")
    }
}
enum class DistanceUnit(val symbol: String, val multiplier: Float, val system: Int) {
    METER("m", multiplier = 1F, DisplayUnits.METRIC.value), KILOMETER("km", multiplier = 0.001F, DisplayUnits.METRIC.value),
    FOOT("ft", multiplier = 3.28084F, DisplayUnits.IMPERIAL.value), MILE("mi", multiplier = 0.000621371F, DisplayUnits.IMPERIAL.value),
}
fun Int.metersIn(unit: DistanceUnit): Float = this * unit.multiplier
fun Int.metersIn(system: DisplayUnits): Float = this.metersIn(if (system.value == DisplayUnits.IMPERIAL.value) DistanceUnit.FOOT else DistanceUnit.METER)
fun Float.toString(unit: DistanceUnit): String =
    (if (unit in setOf(DistanceUnit.METER, DistanceUnit.FOOT)) "%.0f %s" else "%.1f %s").format(this, unit.symbol)
fun Float.toString(system: DisplayUnits): String = this.toString(if (system.value == DisplayUnits.IMPERIAL.value) DistanceUnit.FOOT else DistanceUnit.METER)
fun Int.toDistanceString(system: DisplayUnits): String {
    val unit = if (system.value == DisplayUnits.METRIC.value) { if (this < 1000) DistanceUnit.METER else DistanceUnit.KILOMETER }
        else { if (this < 1609) DistanceUnit.FOOT else DistanceUnit.MILE }
    return (this * unit.multiplier).toString(unit)
}

/** NODESHARE: one comm-service node (CommNode, NODESVC) as Meshtastic's Node -- values handed over, nothing computed beyond Meshtastic's own. */
fun com.grouptrack.comm.CommNode.toNode(): Node {
    val m = member
    val num = m.id.toIntOrNull() ?: 0
    val key = publicKey?.decodeBase64() ?: ByteString.EMPTY
    return Node(
        num = num,
        user = User(long_name = longName, short_name = shortName, id = userId ?: "", hw_model = HwModel(hwModel ?: "UNSET"),
            role = Config.DeviceConfig.Role.entries.firstOrNull { it.name == deviceRole } ?: Config.DeviceConfig.Role.CLIENT,
            public_key = key),
        position = Position(latitude_i = m.latitude?.let { (it * 1e7).toInt() }, longitude_i = m.longitude?.let { (it * 1e7).toInt() },
            altitude = m.altitudeM, time = ((m.fixTimeMs ?: 0L) / 1000L).toInt()),
        snr = m.snr ?: Float.MAX_VALUE,
        rssi = m.rssi ?: Int.MAX_VALUE,
        lastHeard = (m.lastHeardMs / 1000L).toInt(),
        deviceMetrics = DeviceMetrics(battery_level = m.batteryPct, voltage = voltage, channel_utilization = m.channelUtilPct,
            air_util_tx = m.airUtilPct, uptime_seconds = uptimeSecs),
        viaMqtt = viaMqtt,
        hopsAway = m.hopsAway ?: -1,
        publicKey = if (keyMismatch) Node.ERROR_BYTE_STRING else null,   // Meshtastic's own mismatch marker (NodeInfoDao.resolvePublicKey)
    )
}
