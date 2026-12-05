package com.grouptrack.shared.comm

/**
 * MESHSHARE-2026-12-05 (2.8b RESTART, patch 5b) -- the GROUPTRACK PARTS of Android's TakV2Decoder (TAKV2-2026-09-25), MOVED AS IS:
 *   [unwrap]     the wire wrapper (TAKPacket-SDK v0.9.1 WIRE_FORMAT.md section 9): byte 0 = flags; 0xFF = a raw TAKPacketV2 protobuf follows
 *                -- GroupTrack's own TAK V2 (the gap polyline) is sent this way. Any other flag = a zstd frame with a dictionary: the
 *                caller's [compressed] decodes it (Android: zstd-jni + the two dictionaries; the iPad: none -- that path is Natak's, row 28).
 *   [isPosition] a POSITION report = a UNIT event (CoT type "a-...") with NO payload arm set (the platform reads the arms off its protobuf).
 *   [toPosition] a V2 position in Meshtastic Position's fields and units.
 * The protobuf decode stays with each platform (Android: core:proto; iPad: the Meshtastic SDK -- the same .proto schema).
 */
object GtTakV2 {
    const val DICT_ID_UNCOMPRESSED = 0xFF
    const val MAX_DECOMPRESSED_SIZE = 4096
    /**
     * "No altitude" sentinels: ATAK sends hae=9999999, WebTAK 999999 (SDK golden frame pli_webtak).
     * Anything at or above this is treated as no altitude.
     */
    const val NO_ALTITUDE_MIN = 999_999

    /** Wire payload -> TAKPacketV2 protobuf bytes (WIRE_FORMAT.md section 9, steps 2-5). Throws on bad input.
     *  [compressed] (dictionary id, the bytes after the flags) -> the decompressed protobuf bytes. */
    fun unwrap(wire: ByteArray, compressed: (dictId: Int, body: ByteArray) -> ByteArray): ByteArray {
        require(wire.size >= 2) { "payload too short: ${wire.size} bytes" }
        val flags = wire[0].toInt() and 0xFF
        val body = wire.copyOfRange(1, wire.size)
        if (flags == DICT_ID_UNCOMPRESSED) {
            require(body.size <= MAX_DECOMPRESSED_SIZE) { "raw payload ${body.size} exceeds $MAX_DECOMPRESSED_SIZE" }
            return body
        }
        val dictId = flags and 0x3F
        return compressed(dictId, body)
    }

    /**
     * A POSITION report = a UNIT event (CoT type "a-...") with NO payload arm set. In V2, PLI is the implicit
     * payload (the old `bool pli`, tag 30, was dropped), so any arm -- chat, a marker, a route, a shape... --
     * is not a position. The unit test excludes other arm-less events such as a delete (t-x-d-d).
     * Proven on all 47 SDK golden frames: exactly the 7 pli_* frames pass.
     * [cotTypeName] = cot_type_id's enum name; [cotTypeStr] = cot_type_str; [hasPayloadArm] = any of chat, aircraft, raw_detail, shape,
     * marker, rab, route, casevac, emergency, task, taktalk, taktalk_room is set.
     */
    fun isPosition(cotTypeName: String, cotTypeStr: String, hasPayloadArm: Boolean): Boolean = isUnit(cotTypeName, cotTypeStr) && !hasPayloadArm

    private fun isUnit(cotTypeName: String, cotTypeStr: String): Boolean =
        cotTypeName.startsWith("CotType_a_") ||
            (cotTypeName == "CotType_Other" && cotTypeStr.startsWith("a-"))

    /** A V2 position in Meshtastic Position's fields. CODE RULE 1 (altitude): null = no altitude (a sentinel was sent). */
    class Pos(val latitudeI: Int, val longitudeI: Int, val altitude: Int?, val groundSpeed: Int, val groundTrack: Int, val timeSec: Int)

    /**
     * A V2 position as a Meshtastic Position, in Meshtastic's units: lat/lon copied (both 1e-7 degrees);
     * altitude HAE metres as sent, a sentinel (>= 999999) -> none; speed cm/s -> m/s; course degrees*100 ->
     * ground_track degrees*1e5; time = receive time. Null when there is no fix (0,0).
     */
    fun toPosition(latitudeI: Int, longitudeI: Int, altitude: Int, speed: Int, course: Int, rxTimeMillis: Long): Pos? {
        if (latitudeI == 0 && longitudeI == 0) return null
        return Pos(
            latitudeI = latitudeI,
            longitudeI = longitudeI,
            altitude = if (altitude >= NO_ALTITUDE_MIN) null else altitude,
            groundSpeed = speed / 100,
            groundTrack = course * 1000,
            timeSec = (rxTimeMillis / 1000L).toInt(),
        )
    }
}
