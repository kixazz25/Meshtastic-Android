// CONFIGTOOL-2026-12-04 (gt_iosapply_2026-12-04_v1.py)
package com.grouptrack.shared.comm

import com.grouptrack.comm.Link
import com.grouptrack.shared.platform.IosClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import okio.ByteString.Companion.toByteString
import org.meshtastic.proto.AdminMessage
import org.meshtastic.proto.Config
import org.meshtastic.proto.ModuleConfig
import org.meshtastic.proto.ModuleSettings
import org.meshtastic.sdk.AdminResult
import org.meshtastic.sdk.RadioClient

/**
 * CONFIGTOOL-2026-12-04 (patch 2): the iPad's RADIO OPERATIONS for the shared apply engine (GtRadioEngine / GtRadioOps) -- over the
 * Meshtastic SDK admin API. Every write is READ-MODIFY-WRITE: the radio's own section is read, ONLY the managed fields are changed on
 * it, and it goes back whole (as GtIosCommConfig.applyRadioChange, IOSCONFIG-2026-11-20 v2). ⛔ Never the SDK's setLoraConfig /
 * setPositionConfig helpers: they start from an EMPTY section and would reset region and every other field.
 * Group 1b, serial and Bluetooth go inside editSettings (the SDK's begin/commit envelope = Android's beginEdit/commitEdit).
 * Every call holds the link recovery for 90 s (COMMRADIOOPS-2026-10-12: an apply restarts the radio ON PURPOSE).
 * A failed read or write THROWS -- the apply stops there and says where (Android's RadioOps does the same).
 */
class GtIosRadioOps(private val link: GtIosCommLink, private val clientOf: () -> RadioClient?) : GtRadioOps {
    private fun c(): RadioClient { link.holdReconnects(); return clientOf() ?: throw IllegalStateException("no radio connected") }
    private fun <T> AdminResult<T>.ok(what: String): T =
        if (this is AdminResult.Success) value else throw IllegalStateException(what + ": " + this)

    /** RADIOACK-2026-12-18: a WRITE. A settings commit restarts the radio at once, often before it answers -- no answer is not a failure:
     *  the engine waits for the radio to come back and VERIFIES what it holds (as Android's writer). Logged, never thrown. */
    private fun <T> AdminResult<T>.sent(what: String) {
        if (this !is AdminResult.Success) com.grouptrack.shared.log.gtLogger("RadioOps").w {
            "RADIOACK-2026-12-18 " + what + ": no answer (" + this + ") -- the radio restarts on a commit; the verify decides" }
    }

    override val connected: Flow<Boolean> = link.link.map { it == Link.CONNECTED }
    override fun isConnected(): Boolean = link.link.value == Link.CONNECTED
    override fun ownNodeNum(): Int? = clientOf()?.ownNode?.value?.num

    override suspend fun setOwner(longName: String) {
        val cl = c()
        val u = cl.admin.getOwner().ok("owner.read")
        cl.admin.setOwner(u.newBuilder().also { b -> b.long_name = longName }.build()).sent("owner.write")
    }

    override suspend fun writeSettings(lora: GtLoraWrite?, device: GtDeviceWrite?, position: GtPositionWrite?) {
        val cl = c()
        val loraNew = lora?.let { w ->
            val cur = cl.admin.getConfig(AdminMessage.ConfigType.LORA_CONFIG).ok("lora.read").lora ?: throw IllegalStateException("lora.read: no section")
            cur.newBuilder().also { b ->
                b.use_preset = true; b.modem_preset = Config.LoRaConfig.ModemPreset.valueOf(w.preset)
                b.region = Config.LoRaConfig.RegionCode.valueOf(w.region); b.channel_num = w.frequencySlot
                b.hop_limit = w.hopLimit; b.tx_power = w.txPower; b.tx_enabled = w.txEnabled
            }.build()
        }
        val devNew = device?.let { w ->
            val cur = cl.admin.getConfig(AdminMessage.ConfigType.DEVICE_CONFIG).ok("device.read").device ?: throw IllegalStateException("device.read: no section")
            cur.newBuilder().also { b ->
                b.role = Config.DeviceConfig.Role.valueOf(w.role); b.rebroadcast_mode = Config.DeviceConfig.RebroadcastMode.ALL
            }.build()
        }
        val posNew = position?.let { w ->
            val cur = cl.admin.getConfig(AdminMessage.ConfigType.POSITION_CONFIG).ok("position.read").position ?: throw IllegalStateException("position.read: no section")
            cur.newBuilder().also { b ->
                b.position_broadcast_secs = w.broadcastSecs; b.position_broadcast_smart_enabled = w.smartEnabled
                b.broadcast_smart_minimum_interval_secs = w.smartMinIntervalSecs; b.broadcast_smart_minimum_distance = w.smartMinDistanceMeters
                b.gps_mode = Config.PositionConfig.GpsMode.valueOf(w.gpsMode); b.gps_update_interval = w.gpsUpdateSecs
                b.fixed_position = w.fixedPosition; b.position_flags = w.positionFlags; b.gps_en_gpio = 0   // GPSPINOFF
            }.build()
        }
        cl.admin.editSettings {
            loraNew?.let { setConfig(Config.Builder().also { w -> w.lora = it }.build()) }
            devNew?.let { setConfig(Config.Builder().also { w -> w.device = it }.build()) }
            posNew?.let { setConfig(Config.Builder().also { w -> w.position = it }.build()) }
        }.sent("settings.write")
    }

    override suspend fun writeSerial(enabled: Boolean) {
        val cl = c()
        val cur = (cl.admin.getModuleConfig(AdminMessage.ModuleConfigType.SERIAL_CONFIG) as? AdminResult.Success)?.value?.serial
        val ser = (cur?.newBuilder() ?: ModuleConfig.SerialConfig.Builder()).also { b -> b.enabled = enabled }.build()
        cl.admin.editSettings { setModuleConfig(ModuleConfig.Builder().also { w -> w.serial = ser }.build()) }.sent("serial.write")
    }

    override suspend fun writeBluetooth(w: GtBluetoothWrite) {
        val cl = c()
        val cur = (cl.admin.getConfig(AdminMessage.ConfigType.BLUETOOTH_CONFIG) as? AdminResult.Success)?.value?.bluetooth
        val bt = (cur?.newBuilder() ?: Config.BluetoothConfig.Builder()).also { b ->
            b.enabled = true; b.mode = Config.BluetoothConfig.PairingMode.valueOf(w.mode)
        }.build()
        cl.admin.editSettings { setConfig(Config.Builder().also { x -> x.bluetooth = bt }.build()) }.sent("bluetooth.write")
    }

    override suspend fun writeChannel(w: GtChannelWrite) {
        val cl = c()
        val ch = cl.admin.listChannels().ok("channel.read").firstOrNull { it.index == 0 } ?: throw IllegalStateException("channel.read: no primary channel")
        val s = ch.settings ?: throw IllegalStateException("channel.read: primary channel has no settings")
        val ns = s.newBuilder().also { b ->
            b.name = w.name; b.psk = w.key.toByteString()
            b.module_settings = (s.module_settings?.newBuilder() ?: ModuleSettings.Builder()).also { m -> m.position_precision = w.positionPrecision }.build()
        }.build()
        cl.admin.setChannel(ch.newBuilder().also { b -> b.settings = ns }.build()).sent("channel.write")
    }

    override suspend fun disconnect() { link.holdReconnects(); link.disconnect() }
    override suspend fun reconnect() { link.holdReconnects(); link.reconnect() }

    override suspend fun retrieve(): GtRadioNow {
        val cl = c()
        val owner = cl.admin.getOwner().ok("owner.read")
        val lora = cl.admin.getConfig(AdminMessage.ConfigType.LORA_CONFIG).ok("lora.read").lora ?: throw IllegalStateException("lora.read: no section")
        val dev = cl.admin.getConfig(AdminMessage.ConfigType.DEVICE_CONFIG).ok("device.read").device ?: throw IllegalStateException("device.read: no section")
        val pos = cl.admin.getConfig(AdminMessage.ConfigType.POSITION_CONFIG).ok("position.read").position ?: throw IllegalStateException("position.read: no section")
        val bt = (cl.admin.getConfig(AdminMessage.ConfigType.BLUETOOTH_CONFIG) as? AdminResult.Success)?.value?.bluetooth
        val ser = (cl.admin.getModuleConfig(AdminMessage.ModuleConfigType.SERIAL_CONFIG) as? AdminResult.Success)?.value?.serial
        val prim = cl.admin.listChannels().ok("channel.read").firstOrNull { it.index == 0 }?.settings
            ?: throw IllegalStateException("channel.read: no primary channel")
        return GtRadioNow(
            ownerLongName = owner.long_name,
            usePreset = lora.use_preset, region = lora.region.name, preset = lora.modem_preset.name, frequencySlot = lora.channel_num,
            hopLimit = lora.hop_limit, txPower = lora.tx_power, txEnabled = lora.tx_enabled,
            role = dev.role.name, rebroadcastMode = dev.rebroadcast_mode.name,
            channelName = prim.name, key = prim.psk.toByteArray(), positionPrecision = prim.module_settings?.position_precision ?: 0,
            broadcastSecs = pos.position_broadcast_secs, smartEnabled = pos.position_broadcast_smart_enabled,
            smartMinIntervalSecs = pos.broadcast_smart_minimum_interval_secs, smartMinDistanceMeters = pos.broadcast_smart_minimum_distance,
            gpsMode = pos.gps_mode.name, gpsUpdateSecs = pos.gps_update_interval, fixedPosition = pos.fixed_position,
            positionFlags = pos.position_flags, gpsEnGpio = pos.gps_en_gpio,
            bluetoothEnabled = bt?.enabled, bluetoothMode = bt?.mode?.name, serialEnabled = ser?.enabled,
        )
    }
}

/** CONFIGTOOL-2026-12-04: the iPad's apply records (Android: RadioBackups' meta) -- what feeds Last applied and the check-in's
 *  "radio ready" (GtRadioApply.lastAppliedRide / lastAppliedLine). Kept in the iPad's settings store, newest first, per radio. */
internal object GtIosApplyRecords {
    private val store get() = com.grouptrack.shared.platform.IosSettings().store("gt_comm_applied")
    fun list(memberId: String): List<com.grouptrack.comm.AppliedRecord> =
        (store.getString("applied|" + memberId, null) ?: "").split("\n").filter { it.isNotBlank() }.mapNotNull { l ->
            val p = l.split("\t"); if (p.size < 3) null else com.grouptrack.comm.AppliedRecord(p[0], p[1].ifEmpty { null }, p[2])
        }
    fun add(memberId: String, title: String, rideId: String?) {
        val t = IosClock.localNow()
        val at = com.grouptrack.shared.text.GtTime.local(t, "yyyy-MM-dd'T'HH:mm:ss")
        val line = title.replace("\t", " ").replace("\n", " ") + "\t" + (rideId ?: "") + "\t" + at
        val keep = (listOf(line) + (store.getString("applied|" + memberId, null) ?: "").split("\n").filter { it.isNotBlank() }).take(50)
        store.edit { putString("applied|" + memberId, keep.joinToString("\n")) }
    }
}
