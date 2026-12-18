package com.grouptrack.shared.comm

/**
 * RADIOCHANGE-2026-12-18 (Fred 14:51-14:54): the GPS panel's APPLY -- the radio's preset and moving interval -- as ONE shared process over
 * the GtRadioOps primitive and the shared engine (GtRadioEngine), the SAME path the iPad's ride apply and restore already run on
 * (CONFIGTOOL-2026-12-04, proven on a radio: GRP Awareness, writing a config, restoring a backup -- Fred 14:54).
 *   READ the radio (ops.retrieve) -> the target = what the radio holds now with ONLY the preset and the moving interval changed (the owner
 *   kept: null) -> GtRadioEngine.build (the plan; unchanged groups skipped) -> GtRadioEngine.apply (the writer's groups, waits, final
 *   reconnect, verify).
 * As Android's MeshCommConfig.applyRadioChange (RadioConfigurator.fromProfile(current()).copy(preset, smartMinIntervalSecs) -> the writer):
 * the same target rule. ORDER (CONFIGTOOL, Fred 12-04 12:42): the iPad first; Android moves onto GtRadioOps with patch 5c.
 * Replaces the iPad's direct SDK calls (GtIosCommConfig, IOSCONFIG-2026-11-20 -- never run until 12-18, "node unreachable").
 */
object GtRadioChange {

    /** What the radio holds now, with only the preset and the moving interval changed. */
    fun target(cur: GtRadioNow, preset: String, movingIntervalSecs: Int): GtManaged = GtManaged(
        ownerLongName = null,   // RADIONAME-2026-10-31: null = keep the radio's own name
        region = cur.region, preset = preset, frequencySlot = cur.frequencySlot, hopLimit = cur.hopLimit, txPower = cur.txPower,
        role = cur.role, channelName = cur.channelName, key = cur.key,
        reporting = GtReporting(
            broadcastSecs = cur.broadcastSecs, smartEnabled = cur.smartEnabled, smartMinIntervalSecs = movingIntervalSecs,
            smartMinDistanceMeters = cur.smartMinDistanceMeters, gpsMode = cur.gpsMode, gpsUpdateSecs = cur.gpsUpdateSecs,
            txEnabled = cur.txEnabled, fixedPosition = cur.fixedPosition, positionPrecision = cur.positionPrecision,
            positionFlags = cur.positionFlags, serialEnabled = cur.serialEnabled ?: false,
        ),
        bluetoothMode = cur.bluetoothMode ?: "NO_PIN",   // NOPIN-2026-10-04: GroupTrack's standard when the radio does not say
    )

    suspend fun apply(ops: GtRadioOps, preset: String, movingIntervalSecs: Int, log: (String) -> Unit): GtWriteResult {
        val cur = ops.retrieve()
        log("RADIOCHANGE: preset " + cur.preset + " -> " + preset + ", moving every " + cur.smartMinIntervalSecs + " s -> " + movingIntervalSecs + " s")
        val t = target(cur, preset, movingIntervalSecs)
        return GtRadioEngine.apply(ops, GtRadioEngine.build(cur, t), t, log)
    }
}
