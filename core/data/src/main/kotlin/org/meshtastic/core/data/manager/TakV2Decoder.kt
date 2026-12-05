package org.meshtastic.core.data.manager

import com.github.luben.zstd.ZstdDecompressCtx
import com.github.luben.zstd.ZstdDictDecompress
import com.grouptrack.shared.comm.GtTakV2
import org.meshtastic.proto.Position
import org.meshtastic.proto.TAKPacketV2

/**
 * TAKV2-2026-09-25 (GroupTrack) -- decodes a TAK V2 wire payload exactly as TAKPacket-SDK v0.9.1 specifies
 * (WIRE_FORMAT.md, section 9) -- the SDK Natak's Nucleus bridge uses (V3_OS pyproject.toml pins v0.9.1).
 *
 *   byte 0     flags: 0xFF = raw TAKPacketV2 protobuf follows; otherwise bits 0-5 = dictionary id
 *   bytes 1..N zstd frame body compressed with that dictionary, the 4-byte zstd magic STRIPPED
 *
 * MESHSHARE-2026-12-05 (patch 5b): GroupTrack's parts -- the wrapper (0xFF = raw), the position rule and the position mapping -- are the
 * SHARED GtTakV2 (moved as is). What stays here is Android's: the zstd path (Natak's -- dead since Fred 12-05 11:38, row 28 NATAKDEAD)
 * and the Wire protobuf decode.
 * The zstd path uses zstd-jni -- the reference zstd. zstd is a standard format: any correct decoder gives the same bytes, which the SDK's
 * golden frames prove. (The SDK's own codec, kzstd, needs Kotlin 2.4; the project has been on Kotlin 2.4.21 since 11-20 -- KOTLIN2421 --
 * but nothing of GroupTrack's needs zstd.) The protobuf is decoded with OUR Wire classes (protobufs v2.7.26, the version the SDK is
 * built against), so no SDK proto classes enter the app.
 *
 * The two dictionaries are the SDK's files, byte-identical, shipped as Java resources under /tak/.
 */
object TakV2Decoder {
    const val DICT_ID_NON_AIRCRAFT = 0x00
    const val DICT_ID_AIRCRAFT = 0x01
    const val DICT_ID_UNCOMPRESSED = GtTakV2.DICT_ID_UNCOMPRESSED
    const val MAX_DECOMPRESSED_SIZE = GtTakV2.MAX_DECOMPRESSED_SIZE
    /**
     * "No altitude" sentinels: ATAK sends hae=9999999, WebTAK 999999 (SDK golden frame pli_webtak).
     * Anything at or above this is treated as no altitude.
     */
    const val NO_ALTITUDE_MIN = GtTakV2.NO_ALTITUDE_MIN

    private val ZSTD_MAGIC = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte())

    private val dictionaries: Map<Int, ZstdDictDecompress> by lazy {
        mapOf(
            DICT_ID_NON_AIRCRAFT to ZstdDictDecompress(loadDictionary("dict_non_aircraft.zstd")),
            DICT_ID_AIRCRAFT to ZstdDictDecompress(loadDictionary("dict_aircraft.zstd")),
        )
    }

    private fun loadDictionary(name: String): ByteArray =
        TakV2Decoder::class.java.getResourceAsStream("/tak/$name")?.use { it.readBytes() }
            ?: throw IllegalStateException("TAK dictionary missing: /tak/$name")

    /** Wire payload -> TAKPacketV2 protobuf bytes (WIRE_FORMAT.md section 9, steps 2-5). Throws on bad input.
     *  MESHSHARE-2026-12-05: the wrapper is the shared GtTakV2.unwrap; the zstd step below is Android's. */
    fun unwrap(wire: ByteArray): ByteArray = GtTakV2.unwrap(wire) { dictId, body ->
        val dictionary = dictionaries[dictId] ?: throw IllegalArgumentException("unknown dictionary id $dictId")
        val framed = ByteArray(ZSTD_MAGIC.size + body.size)
        ZSTD_MAGIC.copyInto(framed, 0)
        body.copyInto(framed, ZSTD_MAGIC.size)
        // The 4096-byte buffer IS the size cap: output that would exceed it makes zstd throw.
        val out = ByteArray(MAX_DECOMPRESSED_SIZE)
        val n = ZstdDecompressCtx().use { ctx ->
            ctx.loadDict(dictionary)
            ctx.decompressByteArray(out, 0, out.size, framed, 0, framed.size)
        }
        out.copyOf(n)
    }

    /** Wire payload -> TAKPacketV2 (steps 2-6). Throws on malformed input; callers log and drop. */
    fun decode(wire: ByteArray): TAKPacketV2 = TAKPacketV2.ADAPTER.decode(unwrap(wire))

    /**
     * A POSITION report = a UNIT event (CoT type "a-...") with NO payload arm set -- the shared rule GtTakV2.isPosition
     * (MESHSHARE-2026-12-05); the arms are read off Android's protobuf here.
     */
    fun isPosition(t: TAKPacketV2): Boolean = GtTakV2.isPosition(t.cot_type_id.name, t.cot_type_str, !noPayloadArm(t))

    private fun noPayloadArm(t: TAKPacketV2): Boolean =
        t.chat == null && t.aircraft == null && t.raw_detail == null && t.shape == null &&
            t.marker == null && t.rab == null && t.route == null && t.casevac == null &&
            t.emergency == null && t.task == null && t.taktalk == null && t.taktalk_room == null

    /**
     * A V2 position as a Meshtastic Position -- the shared mapping GtTakV2.toPosition (MESHSHARE-2026-12-05), built into Android's
     * Position here. Null when there is no fix (0,0).
     */
    fun toPosition(t: TAKPacketV2, rxTimeMillis: Long): Position? {
        val p = GtTakV2.toPosition(t.latitude_i, t.longitude_i, t.altitude, t.speed, t.course, rxTimeMillis) ?: return null
        return Position(
            latitude_i = p.latitudeI,
            longitude_i = p.longitudeI,
            altitude = p.altitude,
            ground_speed = p.groundSpeed,
            ground_track = p.groundTrack,
            time = p.timeSec,
        )
    }
}
