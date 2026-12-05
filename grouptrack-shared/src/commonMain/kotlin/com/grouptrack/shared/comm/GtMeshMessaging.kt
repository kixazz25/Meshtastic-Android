package com.grouptrack.shared.comm

import com.grouptrack.comm.CommEvent
import com.grouptrack.comm.CommMessage
import com.grouptrack.comm.CommMessaging
import com.grouptrack.comm.CommResult
import com.grouptrack.comm.GapPolyline
import com.grouptrack.comm.Member
import com.grouptrack.comm.ReportingRequest
import com.grouptrack.comm.ReportingStep
import com.grouptrack.comm.Role
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * MESHSHARE-2026-12-05 (2.8b RESTART, patch 5b; Fred 12-05 11:33 "move android code to shared code ... no code changes only shared
 * existing code") -- Android's MeshCommMessaging (COMMSEND-2026-10-08 ... NODESVC-2026-12-04), MOVED AS IS: the mesh implementation of
 * the CommMessaging contract, for BOTH platforms.
 *   Android: MeshCommMessaging (app module, Hilt) is this class with Android's host.
 *   iPad:    GtIosCommMessaging is DELETED; this class with the iPad's host (IosMeshHost) replaces it.
 *
 * What stays with each platform ([GtMeshHost]) is only what its generated protobuf classes force on it -- Android's are Kotlin data
 * classes (Meshtastic-Android core:proto); the iPad's come from the Meshtastic SDK and are built through Builders:
 *   - the node record, read into plain fields ([GtNodeRec]) -- Android: NodeRepository.nodeDBbyNum; iPad: the SDK's node map + packets
 *   - the TAK V1 report and the TAK V2 drawn shape, encoded from plain fields ([GtTakV1] / [GtTakV2Shape])
 *   - sending bytes on a port; the radio's config as plain values (reporting seconds, preset); the radio name table (RadioNameStore)
 *   - setReporting -- stays with each platform until patch 5c puts Android on GtRadioOps; then it moves here, over GtRadioOps
 * Everything below is Android's lines, unchanged apart from the plain-field reads (n.user.long_name -> n.longName ...) and the JVM calls
 * a common file cannot make, each marked MESHSHARE: System.currentTimeMillis -> h.nowMs(), "%08x".format -> hex8, Math.round -> jround,
 * javaClass.simpleName -> ::class.simpleName. MeshTakTranslator's role table is GtTakRules (memberRoleName / roleFromName: the same table).
 */
open class GtMeshMessaging(private val h: GtMeshHost) : CommMessaging {

    override suspend fun deliver(message: CommMessage): CommResult = try {
        h.send(PORT_TAK_V1, h.encodeTakV1(v1Of(message)), wantAck = false)
        CommResult.Ok
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        CommResult.Failed(e.message ?: (e::class.simpleName ?: "Exception"))   // MESHSHARE: javaClass.simpleName
    }

    /** COMMSEND-2026-10-08: MeshTakTranslator.toV1TakPacket's values, field for field what GroupTrack sent before (ROLEREPORT-2026-09-29):
     *  uncompressed, contact = callsign (twice), group = role + team, PLI = lat/lon in 1e-7 degrees. CoT fields V1 cannot carry (uid, type,
     *  how, time/start/stale, the GroupTrack detail) are not sent. The platform's encodeTakV1 builds its protobuf from exactly these. */
    private fun v1Of(m: CommMessage): GtTakV1 {
        val p = requireNotNull(m.point) { "TAK V1 report needs a position" }
        return GtTakV1(callsign = m.callsign, roleName = GtTakRules.memberRoleName(m.role), team = m.team,
            latitudeI = (p.latitude * 1e7).toInt(), longitudeI = (p.longitude * 1e7).toInt())
    }

    override suspend fun deliverText(text: String): CommResult = CommResult.NotSupported      // step 2b
    /** POLYTEST-2026-10-20: the gap polyline as a STANDARD TAK message -- CoT u-d-f (user-drawn polyline) in a TAK V2 packet: anchor = the first
     *  point (latitude_i / longitude_i), every point a 1e-7 degree delta from it (DrawnShape packed columns, max 32), uncompressed
     *  (flag 0xFF), port 78, no ack. Step in remarks ("GT gap step=.."; t0 = the uid). CommResult.Failed("TOO_BIG") over 230 bytes. */
    override suspend fun deliverPolyline(p: GapPolyline): CommResult = try {
        val n = minOf(p.lats.size, p.lons.size, 32)
        if (n < 2) CommResult.Failed("TOO_FEW_POINTS") else {
            val aLat = jround(p.lats[0] * 1e7).toInt(); val aLon = jround(p.lons[0] * 1e7).toInt()
            val tak = GtTakV2Shape(
                cotType = "CotType_u_d_f",
                callsign = p.callsign, uid = "GT-gap-" + p.senderUid + "-" + p.t0Ms / 1000,
                latitudeI = aLat, longitudeI = aLon, staleSeconds = 600,
                remarks = "GT gap step=" + p.stepMs,
                kind = "Kind_Freeform",
                latDeltas = (0 until n).map { (jround(p.lats[it] * 1e7) - aLat).toInt() },
                lonDeltas = (0 until n).map { (jround(p.lons[it] * 1e7) - aLon).toInt() },
                truncated = p.lats.size > 32,
            )
            val body = h.encodeTakV2Shape(tak)
            val wire = ByteArray(body.size + 1); wire[0] = 0xFF.toByte(); body.copyInto(wire, 1)
            gtLogger("POLYLINE").i { "POLYTEST-2026-10-20 send u-d-f " + n + " points, " + wire.size + " bytes, uid " + tak.uid }
            if (wire.size > 230) CommResult.Failed("TOO_BIG " + wire.size + " bytes") else {
                h.send(PORT_TAK_V2, wire, wantAck = false)
                CommResult.Ok
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        gtLogger("POLYLINE").w { "POLYTEST-2026-10-20 send failed: " + e.message }
        CommResult.Failed(e.message ?: (e::class.simpleName ?: "Exception"))   // MESHSHARE: javaClass.simpleName
    }
    override suspend fun setReporting(request: ReportingRequest): CommResult = setReporting(request) {}

    /** COMMREPORT-2026-10-12 (P4.4): the radio's position section with the ride's standard values -- the platform's (see the header). */
    override suspend fun setReporting(request: ReportingRequest, onStep: (ReportingStep) -> Unit): CommResult = h.setReporting(request, onStep)

    // HEARDBOARD-2026-10-14 (Fred 10-14): a MemberHeard event is a RECEIVED MESSAGE -- raised only when a radio's last-heard time moves to a
    // moment inside this app session and within the last 2 minutes (a packet arrived now). The stored node list Meshtastic loads at
    // start-up and the radio's node dump at connect (old heard times) raise nothing. Runs only while someone listens. Reads only.
    private val eventScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private val eventSessionStartMs = h.nowMs()   // MESHSHARE: System.currentTimeMillis()
    private val nodeKeys = GtNodeKeys()   // NODESVC-2026-12-04: the session key rule
    // COTMSG-2026-10-15: the reporting interval for CoT stale. CODE RULE 1 (both): null = not read from the radio yet (-> 6 s) / not watching yet.
    @Volatile private var reportSecsCache: Int? = null
    private var reportSecsJob: kotlinx.coroutines.Job? = null
    private fun watchReportSecs() {
        if (reportSecsJob == null) reportSecsJob = eventScope.launch { currentReportingSecs.collect { reportSecsCache = it } }
    }
    private val heardEvents: Flow<CommEvent> = kotlinx.coroutines.flow.flow {   // POLYLINE-2026-10-20: was events (now merged below)
        val lastHeard = HashMap<Int, Int>()
        watchReportSecs()   // COTMSG-2026-10-15
        h.nodeDb.collect { db ->
            val now = h.nowMs()   // MESHSHARE: System.currentTimeMillis()
            for ((num, n) in db) {
                val heardMs = n.lastHeard.toLong() * 1000L
                if (n.lastHeard != lastHeard[num] && heardMs >= eventSessionStartMs && heardMs >= now - 120_000L) {
                    lastHeard[num] = n.lastHeard
                    nodeKeys.received(num, n.publicKey)   // NODESVC-2026-12-04: the key rule, on a received update
                    emit(CommEvent.MemberHeard(memberOf(n)))
                    gtLogger("RXSTATS").i { ("LEADVIS-2026-10-20 from " + num + " snr " + n.snr + " rssi " + n.rssi + " hops " + n.hopsAway +
                        " ch " + n.channelUtil + " air " + n.airUtilTx + " at " + (n.latitudeI ?: 0) * 1e-7 + "," + (n.longitudeI ?: 0) * 1e-7) }   // diagnostic (T6b records it)
                    // COTMSG-2026-10-15 (T5.4a-1): the same received report as a CoT message -- nobody listens yet (T5.4a-2 switches the board)
                    val msg = messageOf(n, reportSecsCache ?: 6)
                    if (msg != null) emit(CommEvent.Received(msg, setOf(com.grouptrack.comm.Transport.LORA)))
                }
            }
        }
    }
    // POLYLINE-2026-10-20 (Fred 10-20 14:27): the comm layer turns a received TAK drawn shape into GroupTrack's event -- a CoT u-d-f with uid
    // "GT-gap-<radio>-<t0 s>" and remarks "GT gap step=<ms>" is a GAP POLYLINE. Anything else is not ours (ignored).
    private val polylineEvents: Flow<CommEvent> = TakShapeInbox.shapes.mapNotNull { s ->
        polylineOf(s)?.let { CommEvent.PolylineReceived(it, setOf(com.grouptrack.comm.Transport.LORA)) }
    }
    private fun polylineOf(s: TakShapeInbox.Shape): GapPolyline? {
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
    // CODE RULE 1: the proto field is optional; 0 / missing = not read yet -> null. (The platform reads its config: see GtMeshHost.)
    override val currentReportingSecs: Flow<Int?> = h.reportingSecs
    // PRESETPANEL-2026-10-20: the preset the radio holds. CODE RULE 1: null = lora not read yet, or the radio uses custom (non-preset) settings.
    override val currentPreset: Flow<String?> = h.preset
    /**
     * HEARDSHADOW-2026-10-13 (P5.1a) -- what the radio has heard, RAW: one Member per node in Meshtastic's node database. No filtering:
     * the admission window, stale fixes, removed carts, the previous-tick hold and speed are GroupTrack's display rules (Fred
     * 10-13, D3). Seconds -> milliseconds here (the one place). memberId = node number as text (as reportedRole / memberName).
     */
    override fun members(): List<Member> {
        // CODE RULE 1: the node database may be unreadable (radio service not up yet) -- then nothing has been heard.
        val nodes = h.nodeDbNow() ?: return emptyList()
        return nodes.values.map { memberOf(it) }
    }

    // NODESVC-2026-12-04: the NODES screens' data -- the nodes heard since [sinceMs], from the LIVE node list; the key from the node's own
    // user record (not the phone's resolved copy); its mismatch from the shared session rule (nodeKeys, declared above the collector).
    override fun activeNodes(sinceMs: Long): List<com.grouptrack.comm.CommNode> {
        val nodes = h.nodeDbNow() ?: return emptyList()
        return nodes.values.filter { it.lastHeard.toLong() * 1000L >= sinceMs }.map { n ->
            val key = n.publicKey?.takeIf { it.isNotEmpty() }
            com.grouptrack.comm.CommNode(
                member = memberOf(n),
                longName = n.longName, shortName = n.shortName,
                hwModel = n.hwModel, deviceRole = n.deviceRole,
                uptimeSecs = n.uptimeSecs, voltage = n.voltage,
                viaMqtt = n.viaMqtt, userId = n.userId.takeIf { it.isNotBlank() },
                publicKey = key?.let { com.grouptrack.shared.net.GtBase64.encode(it) },
                keyMismatch = nodeKeys.mismatch(n.num),
            )
        }
    }

    private fun memberOf(node: GtNodeRec): Member {
        val id = node.num.toString()
        val latI = node.latitudeI ?: 0
        val lonI = node.longitudeI ?: 0
        val hasPos = latI != 0 || lonI != 0
        val fixMs = (node.posTime ?: 0).toLong() * 1000L
        return Member(
            id = id,
            // RADIONAMES-2026-10-03: the name last used (radio name table), else the node database's long / short name.
            callsign = memberName(id) ?: node.longName.ifBlank { node.shortName }.ifBlank { "!${node.num}" },
            staleAtMs = null,                                   // CODE RULE 1: the mesh report carries no CoT stale yet (tick replacement)
            latitude = if (hasPos) latI * 1e-7 else null,       // CODE RULE 1 (lat, lon): null = no position from this radio (0/0)
            longitude = if (hasPos) lonI * 1e-7 else null,
            altitudeM = node.altitude,                          // metres; null = not reported
            fixTimeMs = if (fixMs > 0L) fixMs else null,        // CODE RULE 1: null = no fix time reported
            lastHeardMs = node.lastHeard.toLong() * 1000L,
            reportedRole = reportedRole(id),
            channelUtilPct = node.channelUtil,
            headingDeg = node.groundTrack?.let { ((it.toFloat() / 100000f) % 360f + 360f) % 360f },
            batteryPct = node.batteryLevel,
            // STATSPANEL-2026-10-20: Meshtastic's 'not set' values -> null
            snr = node.snr.takeIf { it != Float.MAX_VALUE },
            rssi = node.rssi.takeIf { it != Int.MAX_VALUE },
            hopsAway = node.hopsAway.takeIf { it >= 0 },
            airUtilPct = node.airUtilTx,
        )
    }

    /**
     * COTMSG-2026-10-15 (T5.4a-1, Plan v3 4a/4d) -- the received report as CoT, from the same node record as memberOf(). The comm side converts;
     * GroupTrack will only see this. uid = the RADIO id (Fred 10-15 09:20: the radio is the cart -- a bare radio has no GroupTrack user id).
     * CODE RULE 1 (return): never null since BROADCASTONLY-2026-12-03 -- a report with point = null keeps the cart heard at its saved position.
     */
    private fun messageOf(node: GtNodeRec, reportSecs: Int): CommMessage? {
        val m = memberOf(node)
        // BROADCASTONLY-2026-12-03 (Fred 19:44): a POINT only for a position RECEIVED THIS SESSION (fix time >= the session start). A stored
        // record (the node list reloading at a reconnect) is not a broadcast -> no point -> the board keeps the cart's saved broadcast position.
        val fresh = m.latitude != null && m.longitude != null && (m.fixTimeMs ?: 0L) >= eventSessionStartMs
        if (!fresh && m.latitude != null) gtLogger("BROADCASTONLY").i { "BROADCASTONLY-2026-12-03: " + node.num + " position fix " + m.fixTimeMs + " is not from this session -- not used" }
        val hae = (node.altitudeHae ?: node.altitude)?.toDouble()   // CODE RULE 1: null = no altitude sent at all
        val speed = node.groundSpeed?.toDouble()                     // m/s; CODE RULE 1: null = the radio did not send it
        val course = m.headingDeg?.toDouble()
        val fix = m.fixTimeMs ?: m.lastHeardMs
        return CommMessage(
            uid = "MESHTASTIC-!" + hex8(node.num), type = "a-f-G-U-C", how = "m-g",   // MESHSHARE: "MESHTASTIC-!%08x".format(node.num)
            timeMs = fix, startMs = fix, staleAtMs = m.lastHeardMs + reportSecs * 1000L,
            point = if (fresh) com.grouptrack.comm.CotPoint(m.latitude!!, m.longitude!!, haeM = hae, ceM = null, leM = null) else null,   // BROADCASTONLY: fresh => both non-null
            callsign = m.callsign, role = m.reportedRole ?: Role.RIDER, team = "Cyan",
            track = if (fresh && speed != null && course != null) com.grouptrack.comm.CotTrack(speed, course) else null,
            batteryPct = m.batteryPct, groupTrack = null,
        )
    }


    // COMMRECV-2026-10-08 (step 2b): what the TAK receive recorded (GtTakReceive -> TakRoleStore / TakSeenStore), read through the role
    // table (GtTakRules: MeshTakTranslator's table). memberId = node number as text.
    override fun reportedRole(memberId: String): Role? =
        memberId.toIntOrNull()?.let { GtTakRules.roleFromName(TakRoleStore.roleOf(it)) }
    override fun lastReportFromMs(memberId: String): Long? =
        memberId.toIntOrNull()?.let { TakSeenStore.lastFrom(it) }
    override fun memberName(memberId: String): String? =   // COMMNAMES-2026-10-11 (the platform's radio name table until RadioNameStore moves)
        memberId.toIntOrNull()?.let { h.nameOf(it) }
    override fun recordOwnRole(memberId: String, role: Role) {
        memberId.toIntOrNull()?.let { TakRoleStore.put(it, GtTakRules.memberRoleName(role)) }
    }
    override fun clearRoles() = TakRoleStore.clear()

    companion object {
        /** PortNum.ATAK_PLUGIN (TAK V1) and PortNum.ATAK_PLUGIN_V2 (TAK V2) -- Meshtastic's port numbers. */
        const val PORT_TAK_V1 = 72
        const val PORT_TAK_V2 = 78
        /** MESHSHARE: java.lang.Math.round(double) -- floor(x + 0.5) -- so every delta is the one Android computed. */
        fun jround(x: Double): Long = kotlin.math.floor(x + 0.5).toLong()
        /** MESHSHARE: String.format("%08x", num) -- the radio number as 8 hex digits, unsigned. */
        fun hex8(num: Int): String = (num.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
    }
}

/** MESHSHARE-2026-12-05: one radio in the node database, read into plain fields by the platform (Android: core:model Node; iPad: the SDK's
 *  NodeInfo + its packets). The values are Meshtastic's own, unconverted -- including its 'not set' values (snr Float.MAX_VALUE, rssi
 *  Int.MAX_VALUE, hopsAway -1), which memberOf turns into null. CODE RULE 1 (each nullable): null = the radio has not reported it. */
class GtNodeRec(
    val num: Int, val lastHeard: Int,
    val latitudeI: Int?, val longitudeI: Int?, val posTime: Int?, val altitude: Int?, val altitudeHae: Int?,
    val groundSpeed: Int?, val groundTrack: Int?,
    val longName: String, val shortName: String, val publicKey: ByteArray?,
    val hwModel: String?, val deviceRole: String?, val userId: String,
    val uptimeSecs: Int?, val voltage: Float?, val batteryLevel: Int?, val channelUtil: Float?, val airUtilTx: Float?,
    val snr: Float, val rssi: Int, val hopsAway: Int, val viaMqtt: Boolean,
)

/** MESHSHARE-2026-12-05: the TAK V1 report's values (MeshTakTranslator.toV1TakPacket). roleName = MemberRole's name; team = Team's name
 *  (an unknown name is Cyan, the 2.7a team -- MeshTakTranslator.team). */
class GtTakV1(val callsign: String, val roleName: String, val team: String, val latitudeI: Int, val longitudeI: Int)

/** MESHSHARE-2026-12-05: the TAK V2 drawn shape's values (POLYTEST-2026-10-20). cotType = CotType's name; kind = DrawnShape.Kind's name. */
class GtTakV2Shape(
    val cotType: String, val callsign: String, val uid: String, val latitudeI: Int, val longitudeI: Int, val staleSeconds: Int,
    val remarks: String, val kind: String, val latDeltas: List<Int>, val lonDeltas: List<Int>, val truncated: Boolean,
)

/** MESHSHARE-2026-12-05: what each platform plugs into [GtMeshMessaging] -- only what its protobuf classes and radio stack force on it. */
interface GtMeshHost {
    fun nowMs(): Long
    /** The node database, as it changes (Android: NodeRepository.nodeDBbyNum). */
    val nodeDb: Flow<Map<Int, GtNodeRec>>
    /** The node database now. CODE RULE 1: null = unreadable (Android: the radio service not up yet). */
    fun nodeDbNow(): Map<Int, GtNodeRec>?
    /** REPORTNOW-2026-10-13: the radio's moving reporting interval in seconds; null = not read yet. */
    val reportingSecs: Flow<Int?>
    /** PRESETPANEL-2026-10-20: the radio's modem preset name; null = not read yet, or custom settings. */
    val preset: Flow<String?>
    /** RADIONAMES-2026-10-03: the radio name table (Android: RadioNameStore). CODE RULE 1: null = no name recorded for this radio. */
    fun nameOf(num: Int): String?
    fun encodeTakV1(v: GtTakV1): ByteArray
    fun encodeTakV2Shape(s: GtTakV2Shape): ByteArray
    /** Sends [bytes] on Meshtastic port [port], broadcast. Throws when it cannot send (the caller answers CommResult.Failed). */
    suspend fun send(port: Int, bytes: ByteArray, wantAck: Boolean)
    /** COMMREPORT-2026-10-12 -- per platform until patch 5c (see GtMeshMessaging's header). */
    suspend fun setReporting(request: ReportingRequest, onStep: (ReportingStep) -> Unit): CommResult
}
