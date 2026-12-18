package com.grouptrack.shared.comm

import com.grouptrack.comm.CommResult
import com.grouptrack.comm.ReportingRequest
import com.grouptrack.comm.ReportingStep
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.platform.IosClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.collectLatest   // RADIOCHANGE-2026-12-18
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.NodeInfo
import org.meshtastic.sdk.nodeMap

/**
 * MESHSHARE-2026-12-05 (2.8b RESTART, patch 5b) -- the iPad's side of the SHARED GtMeshMessaging (Android's MeshCommMessaging, moved as
 * is). Replaces GtIosCommMessaging (deleted): the iPad's own messaging code is gone; what is left is only what the Meshtastic SDK's
 * protobuf classes and radio stack force on the iPad -- the GtMeshHost members, over the SDK's RadioClient (a new client per connect:
 * follows GtIosCommLink.health).
 *
 * The node record: Android's NodeRepository is fed by Meshtastic's packet handling; the SDK's node map does not see every packet, so the
 * lines Meshtastic runs on each received packet are done here, on the SDK's packets, before the node map is read:
 *   MeshMessageProcessorImpl: lastHeard = the packet's rx_time; snr/rssi of a DIRECT LoRa packet (not via MQTT) -- the SDK's NodeInfo
 *                             carries no rssi, so rssi comes only from here (Int.MAX_VALUE = not set, Meshtastic's own value)
 *   MeshDataHandlerImpl:      port 72 (TAK V1) -> the shared GtTakReceive.onTakV1 / takPosition (patch 5a); port 78 (TAK V2) -> the
 *                             shared GtTakV2 (unwrap, isPosition, toPosition) + GtTakReceive.onTakV2Shape -- the gap polyline arrives
 *   NodeManagerImpl.handleReceivedPosition: a TAK position becomes the sender's position (my own radio's 0/0 ignored)
 * Main thread only (the screen's scope), as GtIosCommMessaging was.
 * ⚠ NOT ON THE iPAD YET (each answers the contract's own "not supported / not known", as before 5b):
 *   setReporting -> NotSupported (moves to the shared code over GtRadioOps in patch 5c); reportingSecs / preset -> null (not read yet)
 *   nameOf -> the readable TAK callsign, else the node's long name: RadioNameStore's sources ("TAK payload", the node list) until
 *             RadioNameStore itself moves
 *   compressed TAK V2 (Natak's zstd path) -> dropped (row 28 NATAKDEAD)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IosMeshHost(private val link: GtIosCommLink, scope: CoroutineScope) : GtMeshHost {
    private val log = gtLogger("IosMeshHost")

    override fun nowMs(): Long = IosClock.epochMs()

    // Meshtastic's per-packet bookkeeping (see the header), per radio number
    private val heardSec = HashMap<Int, Int>()
    private val rssiOf = HashMap<Int, Int>()
    private val takPos = HashMap<Int, GtTakV2.Pos>()
    private val takName = HashMap<Int, String>()   // RADIONAMES-2026-10-03: the readable TAK callsign ("TAK payload")
    private val packetSeq = MutableStateFlow(0L)   // a packet was handled -> the node record is read again (as nodeDBbyNum emits)

    private val db: StateFlow<Map<Int, GtNodeRec>> =
        combine(link.health.flatMapLatest { _ -> link.radioClient()?.nodeMap() ?: flowOf(emptyMap()) }, packetSeq) { m, _ ->
            m.entries.associate { it.key.raw to recOf(it.value) }
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override val nodeDb: Flow<Map<Int, GtNodeRec>> = db
    override fun nodeDbNow(): Map<Int, GtNodeRec>? = db.value
    // RADIOCHANGE-2026-12-18: READ from the radio when the link is CONNECTED (5 s after, and after every reconnect -- an apply restarts the
    // radio), with Android's rules (MeshCommMessaging.kt:53-57). CODE RULE 1: null = not read yet / the radio uses custom settings.
    private val _reportingSecs = MutableStateFlow<Int?>(null)
    private val _preset = MutableStateFlow<String?>(null)
    override val reportingSecs: Flow<Int?> = _reportingSecs
    override val preset: Flow<String?> = _preset
    override fun nameOf(num: Int): String? = takName[num] ?: db.value[num]?.longName?.takeIf { it.isNotBlank() }

    /** RADIOCHANGE-2026-12-18: the radio's moving interval and preset (position + LoRa sections). A failed read leaves the last values. */
    private suspend fun readReporting() {
        val c = link.radioClient() ?: return
        val pos = c.admin.getConfig(org.meshtastic.proto.AdminMessage.ConfigType.POSITION_CONFIG)
        val lora = c.admin.getConfig(org.meshtastic.proto.AdminMessage.ConfigType.LORA_CONFIG)
        if (pos is org.meshtastic.sdk.AdminResult.Success)
            _reportingSecs.value = pos.value.position?.broadcast_smart_minimum_interval_secs?.takeIf { it > 0 }
        if (lora is org.meshtastic.sdk.AdminResult.Success)
            _preset.value = lora.value.lora?.takeIf { it.use_preset }?.modem_preset?.name
        log.i { "RADIOCHANGE-2026-12-18 reporting read: every " + _reportingSecs.value + " s, preset " + _preset.value +
            (if (pos !is org.meshtastic.sdk.AdminResult.Success || lora !is org.meshtastic.sdk.AdminResult.Success) " (position " + pos + ", lora " + lora + ")" else "") }
    }

    init {
        scope.launch {   // RADIOCHANGE-2026-12-18: the reporting read
            link.link.collectLatest { l ->
                if (l == com.grouptrack.comm.Link.CONNECTED) { kotlinx.coroutines.delay(5_000L); readReporting() }
            }
        }
        scope.launch {
            link.health.flatMapLatest { _ -> link.radioClient()?.packets ?: emptyFlow<MeshPacket>() }
                .collect { p -> onPacket(p) }
        }
    }

    /** One received packet: Meshtastic's bookkeeping (MeshMessageProcessorImpl), then the TAK ports (MeshDataHandlerImpl). */
    private fun onPacket(p: MeshPacket) {
        val now = nowMs()
        val viaMqtt = p.via_mqtt == true
        val isDirect = p.hop_start == p.hop_limit
        // lastHeard = rx_time (a radio without a clock stamps 0 -> the receive time, so the packet still counts as heard now)
        // MESHSHAREFIX-2026-12-05: the SDK's rx_time / rx_rssi are optional. CODE RULE 1: null = not stamped / not reported
        val rxTime = p.rx_time ?: 0
        heardSec[p.from] = if (rxTime != 0) rxTime else (now / 1000L).toInt()
        if (isDirect && isLora(p) && !viaMqtt) p.rx_rssi?.let { rssiOf[p.from] = it }
        val d = p.decoded
        if (d != null) when (d.portnum) {
            org.meshtastic.proto.PortNum.ATAK_PLUGIN -> onTakV1(p, d.payload.toByteArray(), now)
            org.meshtastic.proto.PortNum.ATAK_PLUGIN_V2 -> onTakV2(p, d.payload.toByteArray(), now)
            else -> {}
        }
        packetSeq.value = packetSeq.value + 1
    }

    /** core:model MeshPacket.isLora(), on the SDK's packet. */
    private fun isLora(p: MeshPacket): Boolean = p.transport_mechanism == MeshPacket.TransportMechanism.TRANSPORT_LORA ||
        p.transport_mechanism == MeshPacket.TransportMechanism.TRANSPORT_LORA_ALT1 ||
        p.transport_mechanism == MeshPacket.TransportMechanism.TRANSPORT_LORA_ALT2 ||
        p.transport_mechanism == MeshPacket.TransportMechanism.TRANSPORT_LORA_ALT3

    private fun myNum(): Int? = link.radioClient()?.ownNode?.value?.num

    /** MeshDataHandlerImpl.handleTakPosition: port 72 -> the shared receive rules (TAKSHARE-2026-12-05) -> the sender's position. */
    private fun onTakV1(p: MeshPacket, payload: ByteArray, now: Long) {
        val tak = runCatching { org.meshtastic.proto.TAKPacket.ADAPTER.decode(payload) }.getOrElse {
            log.w { "TAKRECV: port 72 from " + p.from + " not decodable: " + it.message }; return }
        val my = myNum()
        val v1 = GtTakReceive.onTakV1(p.from, my, tak.is_compressed, tak.contact?.callsign, tak.group?.role?.name,
            tak.status != null, tak.pli != null, now) ?: return
        v1.name?.takeIf { it.isNotBlank() }?.let { takName[p.from] = it }   // RADIONAMES-2026-10-03 (RadioNameStore.put on Android)
        if (!v1.usePosition) return
        val pli = tak.pli ?: return
        val tp = GtTakReceive.takPosition(pli.latitude_i, pli.longitude_i, pli.altitude, pli.speed, pli.course, now)
        assignPosition(p.from, my, GtTakV2.Pos(tp.latitudeI, tp.longitudeI, tp.altitude, tp.groundSpeed, tp.groundTrack, tp.timeSec))
    }

    /** MeshDataHandlerImpl.handleTakV2 (port 78): the shared wrapper + shape + position rules; the decode is the SDK's protobuf. */
    private fun onTakV2(p: MeshPacket, payload: ByteArray, now: Long) {
        val tak = try {
            org.meshtastic.proto.TAKPacketV2.ADAPTER.decode(GtTakV2.unwrap(payload) { dictId, _ ->
                throw IllegalArgumentException("compressed TAK V2 (dictionary $dictId) -- Natak's path, not decoded (row 28)") })
        } catch (e: Exception) {
            log.w { "TAKV2-2026-09-25: undecodable TAK V2 from " + p.from + ": " + e.message }
            return
        }
        // TAKSHARE-2026-12-05: ANY drawn shape -> the SHARED GtTakReceive.onTakV2Shape (POLYLINE-2026-10-20)
        tak.shape?.let { s ->
            GtTakReceive.onTakV2Shape(p.from, tak.uid, tak.callsign, tak.remarks, tak.cot_type_id.name,
                tak.latitude_i, tak.longitude_i, s.vertex_lat_deltas, s.vertex_lon_deltas, now)
        }
        val arm = tak.chat != null || tak.aircraft != null || tak.raw_detail != null || tak.shape != null ||
            tak.marker != null || tak.rab != null || tak.route != null || tak.casevac != null ||
            tak.emergency != null || tak.task != null || tak.taktalk != null || tak.taktalk_room != null
        if (!GtTakV2.isPosition(tak.cot_type_id.name, tak.cot_type_str, arm)) return
        val pos = GtTakV2.toPosition(tak.latitude_i, tak.longitude_i, tak.altitude, tak.speed, tak.course, now) ?: return
        log.i { "TAKV2-2026-09-25: TAK V2 position from " + p.from + " callsign=" + tak.callsign }
        assignPosition(p.from, myNum(), pos)
    }

    /** NodeManagerImpl.handleReceivedPosition: my own radio's 0/0 is a no-op; otherwise the position is the sender's. */
    private fun assignPosition(from: Int, my: Int?, pos: GtTakV2.Pos) {
        if (my == from && pos.latitudeI == 0 && pos.longitudeI == 0) return
        takPos[from] = pos
    }

    /** The SDK's NodeInfo + this host's per-packet bookkeeping -> the shared plain fields. A TAK position replaces the node's position
     *  while it is the newer one (handleReceivedPosition writes the whole position, so no altitude_hae with it). */
    private fun recOf(n: NodeInfo): GtNodeRec {
        val num = n.num
        val pos = n.position
        val t = takPos[num]?.takeIf { it.timeSec >= (pos?.time ?: 0) }
        val u = n.user
        val dm = n.device_metrics
        return GtNodeRec(
            num = num, lastHeard = maxOf(n.last_heard, heardSec[num] ?: 0),
            latitudeI = if (t != null) t.latitudeI else pos?.latitude_i,
            longitudeI = if (t != null) t.longitudeI else pos?.longitude_i,
            posTime = if (t != null) t.timeSec else pos?.time,
            altitude = if (t != null) t.altitude else pos?.altitude,
            altitudeHae = if (t != null) null else pos?.altitude_hae,
            groundSpeed = if (t != null) t.groundSpeed else pos?.ground_speed,
            groundTrack = if (t != null) t.groundTrack else pos?.ground_track,
            longName = u?.long_name ?: "", shortName = u?.short_name ?: "", publicKey = u?.public_key?.toByteArray(),
            hwModel = u?.hw_model?.name, deviceRole = u?.role?.name, userId = u?.id ?: "",
            uptimeSecs = dm?.uptime_seconds, voltage = dm?.voltage, batteryLevel = dm?.battery_level,
            channelUtil = dm?.channel_utilization, airUtilTx = dm?.air_util_tx,
            snr = n.snr, rssi = rssiOf[num] ?: Int.MAX_VALUE, hopsAway = n.hops_away ?: -1, viaMqtt = n.via_mqtt == true,
        )
    }

    /** ROLESEND-2026-12-04 / ROLESENDFIX: the TAK V1 report with the SDK's protos, built through Builders -- the values are the shared code's. */
    override fun encodeTakV1(v: GtTakV1): ByteArray {
        val tak = org.meshtastic.proto.TAKPacket.Builder().also { t ->
            t.is_compressed = false
            t.contact = org.meshtastic.proto.Contact.Builder().also { c ->
                c.callsign = v.callsign; c.device_callsign = v.callsign }.build()
            t.group = org.meshtastic.proto.Group.Builder().also { g ->
                g.role = org.meshtastic.proto.MemberRole.values().first { it.name == v.roleName }
                g.team = org.meshtastic.proto.Team.values().firstOrNull { it.name == v.team } ?: org.meshtastic.proto.Team.Cyan }.build()
            t.pli = org.meshtastic.proto.PLI.Builder().also { l ->
                l.latitude_i = v.latitudeI; l.longitude_i = v.longitudeI }.build()
        }.build()
        return org.meshtastic.proto.TAKPacket.ADAPTER.encode(tak)
    }

    /** POLYTEST-2026-10-20: the drawn shape in a TAK V2 packet with the SDK's protos (Builders); the 0xFF wrap is the shared code's. */
    override fun encodeTakV2Shape(s: GtTakV2Shape): ByteArray {
        val shape = org.meshtastic.proto.DrawnShape.Builder().also { b ->
            b.kind = org.meshtastic.proto.DrawnShape.Kind.values().first { it.name == s.kind }
            b.vertex_lat_deltas = s.latDeltas
            b.vertex_lon_deltas = s.lonDeltas
            b.truncated = s.truncated
        }.build()
        val tak = org.meshtastic.proto.TAKPacketV2.Builder().also { t ->
            t.cot_type_id = org.meshtastic.proto.CotType.values().first { it.name == s.cotType }
            t.callsign = s.callsign; t.uid = s.uid
            t.latitude_i = s.latitudeI; t.longitude_i = s.longitudeI; t.stale_seconds = s.staleSeconds
            t.remarks = s.remarks
            t.shape = shape
        }.build()
        return org.meshtastic.proto.TAKPacketV2.ADAPTER.encode(tak)
    }

    /** The SDK's send: broadcast on the port (no ack -- the SDK's send as ROLESEND used it). */
    override suspend fun send(port: Int, bytes: ByteArray, wantAck: Boolean) {
        val c = link.radioClient() ?: throw IllegalStateException("NOT_CONNECTED")
        val portNum = org.meshtastic.proto.PortNum.fromValue(port) ?: throw IllegalArgumentException("unknown port $port")
        c.send(portNum, bytes)
    }

    override suspend fun setReporting(request: ReportingRequest, onStep: (ReportingStep) -> Unit): CommResult = CommResult.NotSupported

    /** PKTDIAG-2026-12-03 (DIAGNOSTIC, Fred 20:13): every inbound packet the SDK hands us, as one line of text. Look-only. (Moved from
     *  GtIosCommMessaging as is; the name from nameOf, GtIosCommMessaging.memberName's order.) */
    fun packetLines(): Flow<String> = link.health.flatMapLatest { _ ->
        (link.radioClient()?.packets ?: emptyFlow<MeshPacket>()).map { p ->   // PKTDIAGFIX-2026-12-03
            val now = IosClock.epochMs()
            val d = p.decoded
            val port = d?.portnum?.name ?: "ENCRYPTED/none"
            val bytes = d?.payload?.size ?: 0
            val pos = if (d?.portnum == org.meshtastic.proto.PortNum.POSITION_APP) runCatching {
                val q = org.meshtastic.proto.Position.ADAPTER.decode(d.payload)
                " POSITION " + ((q.latitude_i ?: 0) * 1e-7) + "," + ((q.longitude_i ?: 0) * 1e-7) +
                    " fix " + (if (q.time != 0) ((now / 1000L - q.time.toLong()).toString() + " s ago") else "no time")
            }.getOrElse { " POSITION (undecodable)" } else ""
            val t = IosClock.localNow().let { c -> listOf(c.hour, c.minute, c.second).joinToString(":") { it.toString().padStart(2, '0') } }
            "PKT " + t + " from " + p.from + " " + (nameOf(p.from) ?: "?") + " port " + port + " " + bytes + " B" + pos
        }
    }
}
