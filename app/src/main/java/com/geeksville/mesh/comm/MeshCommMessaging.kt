package com.geeksville.mesh.comm

import com.grouptrack.comm.CommResult
import com.grouptrack.comm.ReportingRequest
import com.grouptrack.comm.ReportingStep
import com.grouptrack.shared.comm.GtMeshHost
import com.grouptrack.shared.comm.GtMeshMessaging
import com.grouptrack.shared.comm.GtNodeRec
import com.grouptrack.shared.comm.GtTakV1
import com.grouptrack.shared.comm.GtTakV2Shape
import com.grouptrack.shared.log.gtLogger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first   // COMMREPORT-2026-10-12
import kotlinx.coroutines.flow.map   // REPORTNOW-2026-10-13
import javax.inject.Inject

/**
 * COMMSEND-2026-10-08 (2.7b cycle 1 step 2a, design v16 §R6.5) -- the MESH implementation of CommMessaging.
 * Lives in the app module (the comm side); GroupTrack only sees the contract (com.grouptrack.comm).
 * MESHSHARE-2026-12-05 (2.8b RESTART, patch 5b): this class's code MOVED AS IS to the shared GtMeshMessaging (commonMain), which the
 * iPad runs too. MeshCommMessaging is that class with ANDROID'S HOST: the node record read from NodeRepository into plain fields, the TAK
 * V1 / V2 protobufs encoded with core:proto's Wire classes (MeshTakTranslator's encoder, moved here; its role table is GtTakRules), the
 * send through RadioController, the config read from RadioConfigRepository, RadioNameStore, and setReporting (until patch 5c).
 */
@javax.inject.Singleton   // COMMREPORT-2026-10-12: one instance -- the reporting change runs here, not in a screen's scope
class MeshCommMessaging @Inject constructor(
    radioController: org.meshtastic.core.model.RadioController,
    @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,   // COMMREPORT-2026-10-12
    radioOps: MeshRadioOps,   // COMMREPORT-2026-10-12: the radio adapter (keep-alive held while it is used)
    nodeRepository: org.meshtastic.core.repository.NodeRepository,   // HEARDSHADOW-2026-10-13: what the radio has heard
    radioConfigRepository: org.meshtastic.core.repository.RadioConfigRepository,   // REPORTNOW-2026-10-13: read only
) : GtMeshMessaging(AndroidMeshHost(radioController, context, radioOps, nodeRepository, radioConfigRepository))

/** MESHSHARE-2026-12-05: Android's side of GtMeshMessaging -- each member is the line MeshCommMessaging had, unchanged. */
private class AndroidMeshHost(
    private val radioController: org.meshtastic.core.model.RadioController,
    private val context: android.content.Context,
    private val radioOps: MeshRadioOps,
    private val nodeRepository: org.meshtastic.core.repository.NodeRepository,
    private val radioConfigRepository: org.meshtastic.core.repository.RadioConfigRepository,
) : GtMeshHost {

    override fun nowMs(): Long = System.currentTimeMillis()

    override val nodeDb: Flow<Map<Int, GtNodeRec>> = nodeRepository.nodeDBbyNum.map { db -> db.mapValues { recOf(it.value) } }

    // CODE RULE 1: the node database may be unreadable (radio service not up yet) -- then nothing has been heard.
    override fun nodeDbNow(): Map<Int, GtNodeRec>? =
        runCatching { nodeRepository.nodeDBbyNum.value }.getOrNull()?.mapValues { recOf(it.value) }

    // REPORTNOW-2026-10-13 (P5.2): the value ChannelViewModel showed (position.broadcast_smart_minimum_interval_secs). Passive -- no radio call.
    // CODE RULE 1: the proto field is optional; 0 / missing = not read yet -> null.
    override val reportingSecs: Flow<Int?> = radioConfigRepository.localConfigFlow
        .map { cfg -> cfg.position?.broadcast_smart_minimum_interval_secs?.takeIf { it > 0 } }
    // PRESETPANEL-2026-10-20: the preset the radio holds. CODE RULE 1: null = lora not read yet, or the radio uses custom (non-preset) settings.
    override val preset: Flow<String?> = radioConfigRepository.localConfigFlow
        .map { cfg -> cfg.lora?.takeIf { it.use_preset }?.let { it.modem_preset.name } }

    override fun nameOf(num: Int): String? = org.meshtastic.core.data.manager.RadioNameStore.nameOf(num)   // COMMNAMES-2026-10-11

    /** MeshTakTranslator.toV1TakPacket (COMMSEND-2026-10-08), from the shared values: uncompressed, contact = callsign (twice),
     *  group = role + team (an unknown team name is Cyan -- MeshTakTranslator.team), PLI = lat/lon in 1e-7 degrees. */
    override fun encodeTakV1(v: GtTakV1): ByteArray = org.meshtastic.proto.TAKPacket.ADAPTER.encode(
        org.meshtastic.proto.TAKPacket(
            is_compressed = false,
            contact = org.meshtastic.proto.Contact(callsign = v.callsign, device_callsign = v.callsign),
            group = org.meshtastic.proto.Group(role = org.meshtastic.proto.MemberRole.valueOf(v.roleName),
                team = org.meshtastic.proto.Team.values().firstOrNull { it.name == v.team } ?: org.meshtastic.proto.Team.Cyan),
            pli = org.meshtastic.proto.PLI(latitude_i = v.latitudeI, longitude_i = v.longitudeI),
        ))

    /** POLYTEST-2026-10-20: the drawn shape in a TAK V2 packet, from the shared values (the 0xFF wrap is the shared code's). */
    override fun encodeTakV2Shape(s: GtTakV2Shape): ByteArray = org.meshtastic.proto.TAKPacketV2.ADAPTER.encode(
        org.meshtastic.proto.TAKPacketV2(
            cot_type_id = org.meshtastic.proto.CotType.valueOf(s.cotType),
            callsign = s.callsign, uid = s.uid,
            latitude_i = s.latitudeI, longitude_i = s.longitudeI, stale_seconds = s.staleSeconds,
            remarks = s.remarks,
            shape = org.meshtastic.proto.DrawnShape(
                kind = org.meshtastic.proto.DrawnShape.Kind.valueOf(s.kind),
                vertex_lat_deltas = s.latDeltas,
                vertex_lon_deltas = s.lonDeltas,
                truncated = s.truncated),
        ))

    override suspend fun send(port: Int, bytes: ByteArray, wantAck: Boolean) {
        radioController.sendMessage(org.meshtastic.core.model.DataPacket(bytes = okio.ByteString.of(*bytes),
            dataType = port, wantAck = wantAck))
    }

    /**
     * COMMREPORT-2026-10-12 (P4.4) -- GPSPANEL-2026-09-29 moved from ConvoyViewModel.applyLocationInterval, calls/values/waits unchanged:
     * the radio's FULL position section with the ride's standard values (GroupTrack default network.standalone, GPSRIDE) and ONLY
     * the moving interval from the request; begin -> write -> commit; 3 s -> disconnect -> 20 s (GPSRECON20) -> reconnect; then
     * GPSCYCLE2: wait for Connected (max 60 s) -> settleWaitSecs -> disconnect -> reconnectGapSecs -> reconnect.
     * Every managed field is set explicitly, so a zero read back is never written (09-29). Runs on the caller's scope.
     * Failed reasons: NO_RADIO, NO_DEFAULT (the default settings unreadable -- nothing written), else the error text.
     * MESHSHARE-2026-12-05: stays on Android until patch 5c (Android on GtRadioOps); then it moves to the shared code over GtRadioOps.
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

    /** MESHSHARE-2026-12-05: Meshtastic's node record (core:model Node) into the shared plain fields -- the reads memberOf / messageOf /
     *  activeNodes / the heard collector made, unchanged values (including Meshtastic's 'not set' values). */
    private fun recOf(n: org.meshtastic.core.model.Node): GtNodeRec {
        val pos = n.position
        return GtNodeRec(
            num = n.num, lastHeard = n.lastHeard,
            latitudeI = pos.latitude_i, longitudeI = pos.longitude_i, posTime = pos.time, altitude = pos.altitude,
            altitudeHae = pos.altitude_hae, groundSpeed = pos.ground_speed, groundTrack = pos.ground_track,
            longName = n.user.long_name, shortName = n.user.short_name, publicKey = n.user.public_key?.toByteArray(),
            hwModel = n.user.hw_model.name, deviceRole = n.user.role.name, userId = n.user.id,
            uptimeSecs = n.deviceMetrics.uptime_seconds, voltage = n.deviceMetrics.voltage, batteryLevel = n.deviceMetrics.battery_level,
            channelUtil = n.deviceMetrics.channel_utilization, airUtilTx = n.deviceMetrics.air_util_tx,
            snr = n.snr, rssi = n.rssi, hopsAway = n.hopsAway, viaMqtt = n.viaMqtt == true,
        )
    }
}
