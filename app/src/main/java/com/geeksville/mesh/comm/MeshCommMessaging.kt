package com.geeksville.mesh.comm

import com.grouptrack.comm.CommEvent
import com.grouptrack.comm.CommMessage
import com.grouptrack.comm.CommMessaging
import com.grouptrack.comm.CommResult
import com.grouptrack.comm.GapPolyline   // POLYTESTIMPORT-2026-10-20
import com.grouptrack.comm.Member
import com.grouptrack.comm.ReportingRequest
import com.grouptrack.comm.ReportingStep   // COMMREPORT-2026-10-12
import com.grouptrack.comm.Role
import com.grouptrack.shared.comm.TakRoleStore   // TAKSHARE-2026-12-05
import com.grouptrack.shared.comm.TakSeenStore   // TAKSHARE-2026-12-05
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.shareIn   // HEARDBOARDIMPORT-2026-10-14
import kotlinx.coroutines.launch   // COTMSG-2026-10-15
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first   // COMMREPORT-2026-10-12
import kotlinx.coroutines.flow.map   // REPORTNOW-2026-10-13
import kotlinx.coroutines.flow.mapNotNull   // POLYLINE-2026-10-20
import javax.inject.Inject
import com.grouptrack.shared.log.gtLogger

/**
 * COMMSEND-2026-10-08 (2.7b cycle 1 step 2a, design v16 §R6.5) -- the MESH implementation of CommMessaging.
 * Lives in the app module (the comm side); GroupTrack only sees the contract (com.grouptrack.comm).
 * Step 2a = SEND only: deliver() turns a CoT CommMessage into today's TAK V1 report (port 72) through the translator --
 * the bytes on the air are unchanged. Receive (events: roles, the hand-off heartbeat) and plain text come in step 2b;
 * until then they answer NotSupported / nothing (contract rule R3).
 */
@javax.inject.Singleton   // COMMREPORT-2026-10-12: one instance -- the reporting change runs here, not in a screen's scope
class MeshCommMessaging @Inject constructor(
    private val radioController: org.meshtastic.core.model.RadioController,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,   // COMMREPORT-2026-10-12
    private val radioOps: MeshRadioOps,   // COMMREPORT-2026-10-12: the radio adapter (keep-alive held while it is used)
    private val nodeRepository: org.meshtastic.core.repository.NodeRepository,   // HEARDSHADOW-2026-10-13: what the radio has heard
    private val radioConfigRepository: org.meshtastic.core.repository.RadioConfigRepository,   // REPORTNOW-2026-10-13: read only
) : CommMessaging {

    override suspend fun deliver(message: CommMessage): CommResult = try {
        radioController.sendMessage(MeshTakTranslator.toV1DataPacket(message))
        CommResult.Ok
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        CommResult.Failed(e.message ?: e.javaClass.simpleName)
    }

    override suspend fun deliverText(text: String): CommResult = CommResult.NotSupported      // step 2b
    /** POLYTEST-2026-10-20: the gap polyline as a STANDARD TAK message -- CoT u-d-f (user-drawn polyline) in a TAK V2 packet: anchor = the first
     *  point (latitude_i / longitude_i), every point a 1e-7 degree delta from it (DrawnShape packed columns, max 32), uncompressed
     *  (flag 0xFF), port 78, no ack. Step in remarks ("GT gap step=.."; t0 = the uid). CommResult.Failed("TOO_BIG") over 230 bytes. */
    override suspend fun deliverPolyline(p: GapPolyline): CommResult = try {
        val n = minOf(p.lats.size, p.lons.size, 32)
        if (n < 2) CommResult.Failed("TOO_FEW_POINTS") else {
            val aLat = Math.round(p.lats[0] * 1e7).toInt(); val aLon = Math.round(p.lons[0] * 1e7).toInt()
            val tak = org.meshtastic.proto.TAKPacketV2(
                cot_type_id = org.meshtastic.proto.CotType.CotType_u_d_f,
                callsign = p.callsign, uid = "GT-gap-" + p.senderUid + "-" + p.t0Ms / 1000,
                latitude_i = aLat, longitude_i = aLon, stale_seconds = 600,
                remarks = "GT gap step=" + p.stepMs,
                shape = org.meshtastic.proto.DrawnShape(
                    kind = org.meshtastic.proto.DrawnShape.Kind.Kind_Freeform,
                    vertex_lat_deltas = (0 until n).map { (Math.round(p.lats[it] * 1e7) - aLat).toInt() },
                    vertex_lon_deltas = (0 until n).map { (Math.round(p.lons[it] * 1e7) - aLon).toInt() },
                    truncated = p.lats.size > 32),
            )
            val body = org.meshtastic.proto.TAKPacketV2.ADAPTER.encode(tak)
            val wire = ByteArray(body.size + 1); wire[0] = 0xFF.toByte(); body.copyInto(wire, 1)
            gtLogger("POLYLINE").i { "POLYTEST-2026-10-20 send u-d-f " + n + " points, " + wire.size + " bytes, uid " + tak.uid }
            if (wire.size > 230) CommResult.Failed("TOO_BIG " + wire.size + " bytes") else {
                radioController.sendMessage(org.meshtastic.core.model.DataPacket(bytes = okio.ByteString.of(*wire),
                    dataType = org.meshtastic.proto.PortNum.ATAK_PLUGIN_V2.value, wantAck = false))
                CommResult.Ok
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        gtLogger("POLYLINE").w { "POLYTEST-2026-10-20 send failed: " + e.message }
        CommResult.Failed(e.message ?: e.javaClass.simpleName)
    }
    override suspend fun setReporting(request: ReportingRequest): CommResult = setReporting(request) {}

    /**
     * COMMREPORT-2026-10-12 (P4.4) -- GPSPANEL-2026-09-29 moved from ConvoyViewModel.applyLocationInterval, calls/values/waits unchanged:
     * the radio's FULL position section with the ride's standard values (GroupTrack default network.standalone, GPSRIDE) and ONLY
     * the moving interval from the request; begin -> write -> commit; 3 s -> disconnect -> 20 s (GPSRECON20) -> reconnect; then
     * GPSCYCLE2: wait for Connected (max 60 s) -> settleWaitSecs -> disconnect -> reconnectGapSecs -> reconnect.
     * Every managed field is set explicitly, so a zero read back is never written (09-29). Runs on the caller's scope.
     * Failed reasons: NO_RADIO, NO_DEFAULT (the default settings unreadable -- nothing written), else the error text.
     */
    override suspend fun setReporting(request: ReportingRequest, onStep: (ReportingStep) -> Unit): CommResult {
        val ops = radioOps.ops() ?: return CommResult.Failed("NO_RADIO")
        val secs = request.meshIntervalSecs
        val st = runCatching {
            org.json.JSONObject(context.assets.open("grouptrack_default.json").bufferedReader().use { it.readText() })
                .getJSONObject("network").getJSONObject("standalone")
        }.getOrNull() ?: return CommResult.Failed("NO_DEFAULT")
        var disconnected = false
        return try {
            // CODE RULE 1: the radio's position section may not be read yet (null) -- the managed fields are all set below.
            val pos = ops.retrieve().config?.position ?: org.meshtastic.proto.Config.PositionConfig()
            val newPos = pos.copy(
                position_broadcast_secs = request.stationaryIntervalSecs,
                position_broadcast_smart_enabled = st.getBoolean("smartPositionEnabled"),
                broadcast_smart_minimum_interval_secs = secs,
                broadcast_smart_minimum_distance = st.getInt("smartMinDistanceMeters"),
                gps_mode = org.meshtastic.proto.Config.PositionConfig.GpsMode.valueOf(st.getString("gpsMode")),
                gps_update_interval = st.getInt("gpsUpdateSecs"),
                fixed_position = st.getBoolean("fixedPosition"),
            )
            val was = pos.broadcast_smart_minimum_interval_secs
            if (newPos == pos) { onStep(ReportingStep.UNCHANGED); return CommResult.Ok }
            gtLogger("GPSINT").i { ("apply smart ${was}s -> ${secs}s, standing ${pos.position_broadcast_secs}s -> " +
                "${newPos.position_broadcast_secs}s at ${System.currentTimeMillis()}") }
            onStep(ReportingStep.WRITING)
            ops.beginEdit()
            ops.writeConfig(org.meshtastic.proto.Config(position = newPos))
            ops.commitEdit()
            gtLogger("GPSINT").i { "written at ${System.currentTimeMillis()}" }
            onStep(ReportingStep.WRITTEN)
            kotlinx.coroutines.delay(3_000)
            ops.disconnect(); disconnected = true
            gtLogger("GPSINT").i { "disconnect at ${System.currentTimeMillis()}" }
            onStep(ReportingStep.RESTARTING)
            kotlinx.coroutines.delay(20_000)   // GPSRECON20-2026-09-29 (Fred): 10 s was too short for the radio to restart
            ops.reconnect(); disconnected = false
            gtLogger("GPSINT").i { "reconnect at ${System.currentTimeMillis()}" }
            // GPSCYCLE2-2026-09-30 (Fred): once the reconnect has CONNECTED, one more cycle -- wait -> disconnect -> gap -> reconnect.
            onStep(ReportingStep.RECONNECTING_AGAIN)
            val firstUp = kotlinx.coroutines.withTimeoutOrNull(60_000) {
                ops.connection.first { it == org.meshtastic.core.model.ConnectionState.Connected }
            } != null
            gtLogger("GPSINT").i { ("cycle2 first reconnect connected=$firstUp wait=${request.settleWaitSecs}s " +
                "gap=${request.reconnectGapSecs}s at ${System.currentTimeMillis()}") }   // GPSTIMING-2026-09-30
            kotlinx.coroutines.delay(request.settleWaitSecs * 1000L)
            ops.disconnect(); disconnected = true
            gtLogger("GPSINT").i { "cycle2 disconnect at ${System.currentTimeMillis()}" }
            kotlinx.coroutines.delay(request.reconnectGapSecs * 1000L)
            ops.reconnect(); disconnected = false
            gtLogger("GPSINT").i { "cycle2 reconnect at ${System.currentTimeMillis()}" }
            onStep(ReportingStep.DONE)
            CommResult.Ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            gtLogger("GPSINT").e(e) { "failed: ${e.message}" }
            if (disconnected) runCatching { ops.reconnect() }.onSuccess { gtLogger("GPSINT").i { "reconnect after failure" } }
            CommResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }
    // HEARDBOARD-2026-10-14 (Fred 10-14): a MemberHeard event is a RECEIVED MESSAGE -- raised only when a radio's last-heard time moves to a
    // moment inside this app session and within the last 2 minutes (a packet arrived now). The stored node list Meshtastic loads at
    // start-up and the radio's node dump at connect (old heard times) raise nothing. Runs only while someone listens. Reads only.
    private val eventScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private val eventSessionStartMs = System.currentTimeMillis()
    private val nodeKeys = com.grouptrack.shared.comm.GtNodeKeys()   // NODESVC-2026-12-04: the session key rule
    // COTMSG-2026-10-15: the reporting interval for CoT stale. CODE RULE 1 (both): null = not read from the radio yet (-> 6 s) / not watching yet.
    @Volatile private var reportSecsCache: Int? = null
    private var reportSecsJob: kotlinx.coroutines.Job? = null
    private fun watchReportSecs() {
        if (reportSecsJob == null) reportSecsJob = eventScope.launch { currentReportingSecs.collect { reportSecsCache = it } }
    }
    private val heardEvents: Flow<CommEvent> = kotlinx.coroutines.flow.flow {   // POLYLINE-2026-10-20: was events (now merged below)
        val lastHeard = HashMap<Int, Int>()
        watchReportSecs()   // COTMSG-2026-10-15
        nodeRepository.nodeDBbyNum.collect { db ->
            val now = System.currentTimeMillis()
            for ((num, n) in db) {
                val heardMs = n.lastHeard.toLong() * 1000L
                if (n.lastHeard != lastHeard[num] && heardMs >= eventSessionStartMs && heardMs >= now - 120_000L) {
                    lastHeard[num] = n.lastHeard
                    nodeKeys.received(num, n.user.public_key?.toByteArray())   // NODESVC-2026-12-04: the key rule, on a received update
                    emit(CommEvent.MemberHeard(memberOf(n)))
                    gtLogger("RXSTATS").i { ("LEADVIS-2026-10-20 from " + num + " snr " + n.snr + " rssi " + n.rssi + " hops " + n.hopsAway +
                        " ch " + n.deviceMetrics.channel_utilization + " air " + n.deviceMetrics.air_util_tx + " at " + n.latitude + "," + n.longitude) }   // diagnostic (T6b records it)
                    // COTMSG-2026-10-15 (T5.4a-1): the same received report as a CoT message -- nobody listens yet (T5.4a-2 switches the board)
                    val msg = messageOf(n, reportSecsCache ?: 6)
                    if (msg != null) emit(CommEvent.Received(msg, setOf(com.grouptrack.comm.Transport.LORA)))
                }
            }
        }
    }
    // POLYLINE-2026-10-20 (Fred 10-20 14:27): the comm layer turns a received TAK drawn shape into GroupTrack's event -- a CoT u-d-f with uid
    // "GT-gap-<radio>-<t0 s>" and remarks "GT gap step=<ms>" is a GAP POLYLINE. Anything else is not ours (ignored).
    private val polylineEvents: Flow<CommEvent> = com.grouptrack.shared.comm.TakShapeInbox.shapes.mapNotNull { s ->
        polylineOf(s)?.let { CommEvent.PolylineReceived(it, setOf(com.grouptrack.comm.Transport.LORA)) }
    }
    private fun polylineOf(s: com.grouptrack.shared.comm.TakShapeInbox.Shape): GapPolyline? {
        if (s.cotType != "CotType_u_d_f" || !s.uid.startsWith("GT-gap-")) return null
        val t0s = s.uid.substringAfterLast('-').toLongOrNull() ?: return null
        val step = Regex("step=(\\d+)").find(s.remarks)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val n = minOf(s.lats.size, s.lons.size)
        if (n < 2) return null
        gtLogger("POLYLINE").i { "POLYLINE-2026-10-20 comm: gap polyline from " + s.from + " uid " + s.uid + " " + n + " points, step " + step + " ms" }
        return GapPolyline(s.from.toString(), s.callsign, t0s * 1000L, step, s.lats.take(n), s.lons.take(n))
    }
    override val events: Flow<CommEvent> = kotlinx.coroutines.flow.merge(heardEvents, polylineEvents)
        .shareIn(eventScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(), 0)
    // REPORTNOW-2026-10-13 (P5.2): the value ChannelViewModel showed (position.broadcast_smart_minimum_interval_secs). Passive -- no radio call.
    // CODE RULE 1: the proto field is optional; 0 / missing = not read yet -> null.
    override val currentReportingSecs: Flow<Int?> = radioConfigRepository.localConfigFlow
        .map { cfg -> cfg.position?.broadcast_smart_minimum_interval_secs?.takeIf { it > 0 } }
    // PRESETPANEL-2026-10-20: the preset the radio holds. CODE RULE 1: null = lora not read yet, or the radio uses custom (non-preset) settings.
    override val currentPreset: Flow<String?> = radioConfigRepository.localConfigFlow
        .map { cfg -> cfg.lora?.takeIf { it.use_preset }?.let { it.modem_preset.name } }
    /**
     * HEARDSHADOW-2026-10-13 (P5.1a) -- what the radio has heard, RAW: one Member per node in Meshtastic's node database. No filtering:
     * the admission window, stale fixes, removed carts, the previous-tick hold and speed are GroupTrack's display rules (Fred
     * 10-13, D3). Seconds -> milliseconds here (the one place). memberId = node number as text (as reportedRole / memberName).
     */
    override fun members(): List<Member> {
        // CODE RULE 1: the node database may be unreadable (radio service not up yet) -- then nothing has been heard.
        val nodes = runCatching { nodeRepository.nodeDBbyNum.value }.getOrNull() ?: return emptyList()
        return nodes.values.map { memberOf(it) }
    }

    // NODESVC-2026-12-04: the NODES screens' data -- the nodes heard since [sinceMs], from the LIVE node list; the key from the node's own
    // user record (not the phone's resolved copy); its mismatch from the shared session rule (nodeKeys, declared above the collector).
    override fun activeNodes(sinceMs: Long): List<com.grouptrack.comm.CommNode> {
        val nodes = runCatching { nodeRepository.nodeDBbyNum.value }.getOrNull() ?: return emptyList()
        return nodes.values.filter { it.lastHeard.toLong() * 1000L >= sinceMs }.map { n ->
            val key = n.user.public_key?.toByteArray()?.takeIf { it.isNotEmpty() }
            com.grouptrack.comm.CommNode(
                member = memberOf(n),
                longName = n.user.long_name, shortName = n.user.short_name,
                hwModel = n.user.hw_model.name, deviceRole = n.user.role.name,
                uptimeSecs = n.deviceMetrics.uptime_seconds, voltage = n.deviceMetrics.voltage,
                viaMqtt = n.viaMqtt == true, userId = n.user.id.takeIf { it.isNotBlank() },
                publicKey = key?.let { com.grouptrack.shared.net.GtBase64.encode(it) },
                keyMismatch = nodeKeys.mismatch(n.num),
            )
        }
    }

    private fun memberOf(node: org.meshtastic.core.model.Node): Member {
        val id = node.num.toString()
        val pos = node.position
        val latI = pos.latitude_i ?: 0
        val lonI = pos.longitude_i ?: 0
        val hasPos = latI != 0 || lonI != 0
        val fixMs = (pos.time ?: 0).toLong() * 1000L
        return Member(
            id = id,
            // RADIONAMES-2026-10-03: the name last used (radio name table), else the node database's long / short name.
            callsign = memberName(id) ?: node.user.long_name.ifBlank { node.user.short_name }.ifBlank { "!${node.num}" },
            staleAtMs = null,                                   // CODE RULE 1: the mesh report carries no CoT stale yet (tick replacement)
            latitude = if (hasPos) latI * 1e-7 else null,       // CODE RULE 1 (lat, lon): null = no position from this radio (0/0)
            longitude = if (hasPos) lonI * 1e-7 else null,
            altitudeM = pos.altitude,                           // metres; null = not reported
            fixTimeMs = if (fixMs > 0L) fixMs else null,        // CODE RULE 1: null = no fix time reported
            lastHeardMs = node.lastHeard.toLong() * 1000L,
            reportedRole = reportedRole(id),
            channelUtilPct = node.deviceMetrics.channel_utilization,
            headingDeg = pos.ground_track?.let { ((it.toFloat() / 100000f) % 360f + 360f) % 360f },
            batteryPct = node.deviceMetrics.battery_level,
            // STATSPANEL-2026-10-20: Meshtastic's 'not set' values -> null
            snr = node.snr.takeIf { it != Float.MAX_VALUE },
            rssi = node.rssi.takeIf { it != Int.MAX_VALUE },
            hopsAway = node.hopsAway.takeIf { it >= 0 },
            airUtilPct = node.deviceMetrics.air_util_tx,
        )
    }

    /**
     * COTMSG-2026-10-15 (T5.4a-1, Plan v3 4a/4d) -- the received report as CoT, from the same node record as memberOf(). The comm side converts;
     * GroupTrack will only see this. uid = the RADIO id (Fred 10-15 09:20: the radio is the cart -- a bare radio has no GroupTrack user id).
     * CODE RULE 1 (return): never null since BROADCASTONLY-2026-12-03 -- a report with point = null keeps the cart heard at its saved position.
     */
    private fun messageOf(node: org.meshtastic.core.model.Node, reportSecs: Int): CommMessage? {
        val m = memberOf(node)
        val pos = node.position
        // BROADCASTONLY-2026-12-03 (Fred 19:44): a POINT only for a position RECEIVED THIS SESSION (fix time >= the session start). A stored
        // record (the node list reloading at a reconnect) is not a broadcast -> no point -> the board keeps the cart's saved broadcast position.
        val fresh = m.latitude != null && m.longitude != null && (m.fixTimeMs ?: 0L) >= eventSessionStartMs
        if (!fresh && m.latitude != null) gtLogger("BROADCASTONLY").i { "BROADCASTONLY-2026-12-03: " + node.num + " position fix " + m.fixTimeMs + " is not from this session -- not used" }
        val hae = (pos.altitude_hae ?: pos.altitude)?.toDouble()   // CODE RULE 1: null = no altitude sent at all
        val speed = pos.ground_speed?.toDouble()                   // m/s; CODE RULE 1: null = the radio did not send it
        val course = m.headingDeg?.toDouble()
        val fix = m.fixTimeMs ?: m.lastHeardMs
        return CommMessage(
            uid = "MESHTASTIC-!%08x".format(node.num), type = "a-f-G-U-C", how = "m-g",
            timeMs = fix, startMs = fix, staleAtMs = m.lastHeardMs + reportSecs * 1000L,
            point = if (fresh) com.grouptrack.comm.CotPoint(m.latitude!!, m.longitude!!, haeM = hae, ceM = null, leM = null) else null,   // BROADCASTONLY: fresh => both non-null
            callsign = m.callsign, role = m.reportedRole ?: Role.RIDER, team = "Cyan",
            track = if (fresh && speed != null && course != null) com.grouptrack.comm.CotTrack(speed, course) else null,
            batteryPct = m.batteryPct, groupTrack = null,
        )
    }


    // COMMRECV-2026-10-08 (step 2b): what Meshtastic's receive path recorded (MeshDataHandlerImpl -> TakRoleStore /
    // TakSeenStore, unchanged), read through the translator's role table. memberId = node number as text.
    override fun reportedRole(memberId: String): Role? =
        memberId.toIntOrNull()?.let { MeshTakTranslator.roleFromName(TakRoleStore.roleOf(it)) }
    override fun lastReportFromMs(memberId: String): Long? =
        memberId.toIntOrNull()?.let { TakSeenStore.lastFrom(it) }
    override fun memberName(memberId: String): String? =   // COMMNAMES-2026-10-11
        memberId.toIntOrNull()?.let { org.meshtastic.core.data.manager.RadioNameStore.nameOf(it) }
    override fun recordOwnRole(memberId: String, role: Role) {
        memberId.toIntOrNull()?.let { TakRoleStore.put(it, MeshTakTranslator.memberRole(role).name) }
    }
    override fun clearRoles() = TakRoleStore.clear()
}
