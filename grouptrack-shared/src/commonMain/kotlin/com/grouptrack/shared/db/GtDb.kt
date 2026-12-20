package com.grouptrack.shared.db

import androidx.sqlite.SQLiteConnection

/**
 * GTBATCH1A-2026-11-06: open a GroupTrack database the platform's way -- ONE SQLite per platform.
 *  - Android: the system SQLite (androidx.sqlite AndroidSQLiteDriver) -- the same engine as the app's own SQLiteDatabase handles, so the
 *    shared code is one more connection on that engine. [readOnly] is not enforced there (the driver opens read-write); the shared
 *    queries only read.
 *  - iPad: the bundled SQLite, read-only when asked.
 */
expect fun gtOpenDatabase(path: String, readOnly: Boolean): SQLiteConnection

/** DBWAIT-2026-12-20 (Fred 12-20 "resolve this at the db layer"; the iPad 5 TestFlight crash: the map's trail read met the start-up
 *  import's write lock and the uncaught SQLITE_BUSY ended the app). Every connection opened by [gtOpenDatabase] WAITS up to this long
 *  for another writer (SQLite's own busy_timeout, set once per connection) instead of failing at once. Same value as CARDSAFE's. */
const val GT_DB_BUSY_WAIT_MS = 5000

/** DBWAIT-2026-12-20: set the busy wait on a freshly opened connection and hand it back. Setting it never fails the open -- a failure
 *  is logged and the connection is returned as it was (the 2.8.5 behaviour). */
internal fun gtWaitWhenBusy(c: SQLiteConnection): SQLiteConnection {
    try {
        val st = c.prepare("PRAGMA busy_timeout = " + GT_DB_BUSY_WAIT_MS)
        try { st.step() } finally { st.close() }
    } catch (e: Exception) {
        com.grouptrack.shared.log.gtLogger("GtDb").w { "DBWAIT busy_timeout not set: " + e.message }
    }
    return c
}
