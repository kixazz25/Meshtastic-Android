package com.grouptrack.shared.comm

import com.grouptrack.comm.CommEvent
import com.grouptrack.comm.CommMessage
import com.grouptrack.comm.CommMessaging
import com.grouptrack.comm.CommResult
import com.grouptrack.comm.CotPoint
import com.grouptrack.comm.CotTrack
import com.grouptrack.comm.Member
import com.grouptrack.comm.ReportingRequest
import com.grouptrack.comm.Role
import com.grouptrack.comm.Transport
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.platform.IosClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map   // PKTDIAGFIX2-2026-12-03
import kotlinx.coroutines.launch
import org.meshtastic.proto.NodeInfo
import org.meshtastic.sdk.nodeMap

/**
 * BOARDB2-2026-12-03 (Fred 18:58 "go for the TD") -- the iPad's CommMessaging, RECEIVE SIDE: what the radio has heard, to the board.
 * The contract already exists (GroupTrackComm.kt, COMMRECV-2026-10-08 / COTMSG-2026-10-15) and Android's MeshCommMessaging implements
 * it; this is the same mapping over the Meshtastic SDK's node map (RadioClient.nodeMap()) instead of Android's NodeRepository.
 * Not a new service. The translation is inside the implementation, as the contract says.
 *
 * MeshCommMessaging, line for line:
 *   nodeRepository.nodeDBbyNum.collect      -> radioClient().nodeMap().collect (a new client per connect: follows GtIosCommLink.health)
 *   heardEvents: lastHeard changed, heard since this session and within 120 s -> MemberHeard + Received(CoT from the same node record)
 *   memberOf / messageOf                    -> the same fields from org.meshtastic.proto.NodeInfo (Android's Node wraps the same protos)
 *   members()                               -> the latest node map, every node, no filtering (GroupTrack's display rules decide)
 *   currentReportingSecs                    -> not read on the iPad yet: null (the contract's default) -> the board's 6 s
 * ⚠ NOT ON THE iPAD YET (each answers the contract's own "not supported / not known"):
 *   deliver / deliverText / setReporting     -> NotSupported (the SEND side; the radio still broadcasts its own position)
 *   reportedRole / lastReportFromMs           -> null (Android reads Meshtastic's TAK receive stores; the iPad has none yet)
 *   memberName                                -> the node's long name (Android: RadioNameStore, the name last used)
 *   gap polylines (PolylineReceived)          -> none (TAK shapes are not read on the iPad yet)
 *   rssi                                      -> null (NodeInfo carries no rssi; Android's Node adds it from the packet)
 */
class GtIosCommMessaging(private val link: GtIosCommLink, scope: CoroutineScope) : CommMessaging {
    private val log = gtLogger("GtIosCommMessaging")
    private val sessionStartMs = IosClock.epochMs()
    private var latest: Map<Int, NodeInfo> = emptyMap()   // main thread only (the screen's scope)
    private val nodeKeys = GtNodeKeys()   // NODESVC-2026-12-04: the session key rule
    private val _events = MutableSharedFlow<CommEvent>(extraBufferCapacity = 64)
    override val events: Flow<CommEvent> = _events.asSharedFlow()

    // TAKRECV-2026-12-03: what the radios' TAK reports told us, per radio number (Android: RadioNameStore, TakRoleStore, TakSeenStore).
    // Main thread only (the screen's scope), as `latest`.
    private val takName = HashMap<Int, String>()
    // TAKSHARE-2026-12-05: roles and last-seen are the shared TakRoleStore / TakSeenStore (Android's, moved from Meshtastic core)

    init {
        // TAKRECV-2026-12-03: port 72 (TAK V1) -> the shared receive rules -> the board. A new client per connect (follows health).
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch {
            link.health.flatMapLatest { _ -> link.radioClient()?.packets ?: kotlinx.coroutines.flow.emptyFlow<org.meshtastic.proto.MeshPacket>() }
                .collect { p -> onTak(p) }
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch {
            val lastHeard = HashMap<Int, Int>()
            link.health.flatMapLatest { _ -> link.radioClient()?.nodeMap() ?: flowOf(emptyMap()) }.collect { db ->
                latest = db.mapKeys { it.key.raw }
                val now = IosClock.epochMs()
                for ((num, n) in latest) {
                    val heardMs = n.last_heard.toLong() * 1000L
                    if (n.last_heard != lastHeard[num] && heardMs >= sessionStartMs && heardMs >= now - 120_000L) {
                        lastHeard[num] = n.last_heard
                        nodeKeys.received(num, n.user?.public_key?.toByteArray())   // NODESVC-2026-12-04: the key rule, on a received update
                        _events.emit(CommEvent.MemberHeard(memberOf(n)))
                        log.i { "BOARDB2 heard " + num + " snr " + n.snr + " hops " + n.hops_away + " at " + n.position?.latitude_i + "," + n.position?.longitude_i }
                        val msg = messageOf(n, 6)   // CODE RULE 1: reporting interval not read on the iPad -> 6 s (the board's own default)
                        if (msg != null) _events.emit(CommEvent.Received(msg, setOf(Transport.LORA)))
                    }
                }
            }
        }
    }

    override fun members(): List<Member> = latest.values.map { memberOf(it) }

    /** TAKRECV-2026-12-03: one received packet. Only port 72; a report that cannot be decoded is logged and dropped (as Android). */
    private suspend fun onTak(p: org.meshtastic.proto.MeshPacket) {
        val d = p.decoded ?: return
        if (d.portnum != org.meshtastic.proto.PortNum.ATAK_PLUGIN) return
        val tak = runCatching { org.meshtastic.proto.TAKPacket.ADAPTER.decode(d.payload) }.getOrElse {
            log.w { "TAKRECV: port 72 from " + p.from + " not decodable: " + it.message }; return }
        val now = IosClock.epochMs()
        val from = p.from
        val myNum = link.radioClient()?.ownNode?.value?.num
        // TAKSHARE-2026-12-05: GroupTrack's TAK receive is the SHARED GtTakReceive -- Android's MeshDataHandlerImpl lines, moved as is
        val v1 = GtTakReceive.onTakV1(from, myNum, tak.is_compressed, tak.contact?.callsign, tak.group?.role?.name,
            tak.status != null, tak.pli != null, now) ?: return
        v1.name?.takeIf { it.isNotBlank() }?.let { takName[from] = it }   // RADIONAMES (the iPad's name table until RadioNameStore moves)
        val pli = tak.pli
        if (!v1.usePosition || pli == null) return
        // TAKSHARE-2026-12-05: the TAK position is the SHARED GtTakReceive.takPosition -- Android's TAKPOS mapping, moved as is
        val tp = GtTakReceive.takPosition(pli.latitude_i, pli.longitude_i, pli.altitude, pli.speed, pli.course, now)
        val id = from.toString()
        val name = memberName(id) ?: ("!" + from)
        val msg = CommMessage(
            uid = "MESHTASTIC-!" + (from.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0'), type = "a-f-G-U-C", how = "m-g",
            timeMs = now, startMs = now, staleAtMs = now + 6_000L,                 // the PLI carries no fix time: received now (Android stamps the same)
            point = CotPoint(tp.latitudeI * 1e-7, tp.longitudeI * 1e-7, haeM = tp.altitude.toDouble(), ceM = null, leM = null),
            callsign = name, role = reportedRole(id) ?: Role.RIDER, team = "Cyan",
            track = CotTrack(tp.groundSpeed.toDouble(), tp.groundTrack / 100_000.0),   // ground_track (1e-5 deg) back to degrees, as memberOf reads it
            batteryPct = latest[from]?.device_metrics?.battery_level, groupTrack = null,
        )
        _events.emit(CommEvent.Received(msg, setOf(Transport.LORA)))
    }

    /** PKTDIAG-2026-12-03 (DIAGNOSTIC, Fred 20:13): every inbound packet the SDK hands us, as one line of text. Look-only. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun packetLines(): Flow<String> = link.health.flatMapLatest { _ ->
        (link.radioClient()?.packets ?: kotlinx.coroutines.flow.emptyFlow<org.meshtastic.proto.MeshPacket>()).map { p ->   // PKTDIAGFIX-2026-12-03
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
            "PKT " + t + " from " + p.from + " " + (memberName(p.from.toString()) ?: "?") + " port " + port + " " + bytes + " B" + pos
        }
    }

    // NODESVC-2026-12-04: the NODES screens' data -- as MeshCommMessaging.activeNodes, from the SDK's live node map.
    override fun activeNodes(sinceMs: Long): List<com.grouptrack.comm.CommNode> =
        latest.values.filter { it.last_heard.toLong() * 1000L >= sinceMs }.map { n ->
            val u = n.user
            val key = u?.public_key?.toByteArray()?.takeIf { it.isNotEmpty() }
            com.grouptrack.comm.CommNode(
                member = memberOf(n),
                longName = u?.long_name ?: "", shortName = u?.short_name ?: "",
                hwModel = u?.hw_model?.name, deviceRole = u?.role?.name,
                uptimeSecs = n.device_metrics?.uptime_seconds, voltage = n.device_metrics?.voltage,
                viaMqtt = n.via_mqtt == true, userId = u?.id?.takeIf { it.isNotBlank() },
                publicKey = key?.let { com.grouptrack.shared.net.GtBase64.encode(it) },
                keyMismatch = nodeKeys.mismatch(n.num),
            )
        }

    private fun memberOf(node: NodeInfo): Member {
        val id = node.num.toString()
        val pos = node.position
        val latI = pos?.latitude_i ?: 0
        val lonI = pos?.longitude_i ?: 0
        val hasPos = latI != 0 || lonI != 0
        val fixMs = (pos?.time ?: 0).toLong() * 1000L
        val u = node.user
        return Member(
            id = id,
            callsign = memberName(id) ?: (u?.short_name ?: "").ifBlank { "!" + node.num },
            staleAtMs = null,
            latitude = if (hasPos) latI * 1e-7 else null,
            longitude = if (hasPos) lonI * 1e-7 else null,
            altitudeM = pos?.altitude,
            fixTimeMs = if (fixMs > 0L) fixMs else null,
            lastHeardMs = node.last_heard.toLong() * 1000L,
            reportedRole = reportedRole(id),
            channelUtilPct = node.device_metrics?.channel_utilization,
            headingDeg = pos?.ground_track?.let { ((it.toFloat() / 100000f) % 360f + 360f) % 360f },
            batteryPct = node.device_metrics?.battery_level,
            snr = node.snr.takeIf { it != Float.MAX_VALUE },
            rssi = null,
            hopsAway = node.hops_away?.takeIf { it >= 0 },
            airUtilPct = node.device_metrics?.air_util_tx,
        )
    }

    /** COTMSG-2026-10-15: the received report as CoT. CODE RULE 1 (return): null = this radio has no position yet. */
    private fun messageOf(node: NodeInfo, reportSecs: Int): CommMessage? {
        val m = memberOf(node)
        val pos = node.position
        // BROADCASTONLY-2026-12-03 (Fred 19:44): a POINT only for a position received THIS SESSION -- as MeshCommMessaging.messageOf
        val fresh = m.latitude != null && m.longitude != null && (m.fixTimeMs ?: 0L) >= sessionStartMs
        val hae = (pos?.altitude_hae ?: pos?.altitude)?.toDouble()
        val speed = pos?.ground_speed?.toDouble()
        val course = m.headingDeg?.toDouble()
        val fix = m.fixTimeMs ?: m.lastHeardMs
        return CommMessage(
            uid = "MESHTASTIC-!" + (node.num.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0'), type = "a-f-G-U-C", how = "m-g",
            timeMs = fix, startMs = fix, staleAtMs = m.lastHeardMs + reportSecs * 1000L,
            point = if (fresh) CotPoint(m.latitude!!, m.longitude!!, haeM = hae, ceM = null, leM = null) else null,   // BROADCASTONLY: fresh => both non-null
            callsign = m.callsign, role = m.reportedRole ?: Role.RIDER, team = "Cyan",
            track = if (fresh && speed != null && course != null) CotTrack(speed, course) else null,
            batteryPct = m.batteryPct, groupTrack = null,
        )
    }

    // TAKRECV-2026-12-03: the name last used (a readable TAK callsign), else the node's long name -- MeshCommMessaging's order
    override fun memberName(memberId: String): String? = memberId.toIntOrNull()?.let { n ->
        takName[n] ?: latest[n]?.user?.long_name?.takeIf { it.isNotBlank() } }
    override fun reportedRole(memberId: String): Role? = memberId.toIntOrNull()?.let { GtTakRules.roleFromName(TakRoleStore.roleOf(it)) }   // TAKSHARE
    override fun lastReportFromMs(memberId: String): Long? = memberId.toIntOrNull()?.let { TakSeenStore.lastFrom(it) }   // TAKSHARE
    // ROLESEND-2026-12-04: my role in the same table as everyone else's (Android: TakRoleStore.put / clear)
    override fun recordOwnRole(memberId: String, role: Role) { memberId.toIntOrNull()?.let { TakRoleStore.put(it, GtTakRules.memberRoleName(role)) } }   // TAKSHARE
    override fun clearRoles() { TakRoleStore.clear() }   // TAKSHARE
    /** ROLESEND-2026-12-04: MeshTakTranslator.toV1TakPacket with the SDK's protos -- uncompressed, contact = callsign (twice), group = role +
     *  team, PLI = lat/lon in 1e-7 degrees -- on port 72 (ATAK_PLUGIN), broadcast, no ack: the same bytes Android puts on the air. */
    override suspend fun deliver(message: CommMessage): CommResult {
        val c = link.radioClient() ?: return CommResult.Failed("NOT_CONNECTED")
        val p = message.point ?: return CommResult.Failed("TAK V1 report needs a position")
        return try {
            val roleName = GtTakRules.memberRoleName(message.role)
            // ROLESENDFIX-2026-12-04: the SDK's protos are built through Builders (as GtIosCommConfig: Config.Builder().also { .. }.build())
            val tak = org.meshtastic.proto.TAKPacket.Builder().also { t ->
                t.is_compressed = false
                t.contact = org.meshtastic.proto.Contact.Builder().also { c ->
                    c.callsign = message.callsign; c.device_callsign = message.callsign }.build()
                t.group = org.meshtastic.proto.Group.Builder().also { g ->
                    g.role = org.meshtastic.proto.MemberRole.values().first { it.name == roleName }
                    g.team = org.meshtastic.proto.Team.values().firstOrNull { it.name == message.team } ?: org.meshtastic.proto.Team.Cyan }.build()
                t.pli = org.meshtastic.proto.PLI.Builder().also { l ->
                    l.latitude_i = (p.latitude * 1e7).toInt(); l.longitude_i = (p.longitude * 1e7).toInt() }.build()
            }.build()
            c.send(org.meshtastic.proto.PortNum.ATAK_PLUGIN, org.meshtastic.proto.TAKPacket.ADAPTER.encode(tak))
            CommResult.Ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            CommResult.Failed(e.message ?: "deliver failed")
        }
    }
    override suspend fun deliverText(text: String): CommResult = CommResult.NotSupported
    override suspend fun setReporting(request: ReportingRequest): CommResult = CommResult.NotSupported
}
