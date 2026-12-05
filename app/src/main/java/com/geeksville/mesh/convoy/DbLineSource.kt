package com.geeksville.mesh.convoy

import com.geeksville.mesh.grouptrack.GtAppDb
import com.grouptrack.shared.track.GtDbLineSource
import com.grouptrack.shared.track.LineSource

/** PANELMOVE3-2026-11-19: ANDROID'S LineSource, split out of TrackRules when the rules moved to commonMain.
 *  TRACKGROUNDS-2026-11-19: Android SETS TrackGrounds.source = DbLineSource at startup; the recorder ASSERTS it at record-start.
 *  MYCARTREC1-2026-12-05: its SQL, WKT parse and cache MOVED AS IS to the shared GtDbLineSource (the iPad runs the same lookup). What
 *  stays here is the platform's part only: SpatialDbManager's SQLite handle, through GtAppDb.wrap (the app's own handle, as before).
 *  CODE RULE 1: getSpatialDb() null = the database is not open -> every lookup answers nothing (as the old query's db == null). */
object DbLineSource : LineSource by GtDbLineSource({ SpatialDbManager.getSpatialDb()?.let { GtAppDb.wrap(it) } })
