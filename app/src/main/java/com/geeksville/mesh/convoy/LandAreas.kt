// LANDSHARE-2026-11-30: LandAreas moved to grouptrack-shared commonMain (convoy/LandAreas.kt), same package. What stays here is
// Android's side of the four calls -- the app's SQLiteDatabase handle (wrapped by GtAppDb, so writes stay inside the caller's
// transaction), java.io.File, Context -- as extensions on the same object, so every existing call site reads unchanged.
// Callers outside package convoy import the extension (UtahPrivate, GtCertRun).
@file:JvmName("LandAreasAndroid")   // JVMNAME-2026-11-30: the shared file of the same name owns LandAreasKt
package com.geeksville.mesh.convoy

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.geeksville.mesh.grouptrack.GtAppDb
import com.geeksville.mesh.grouptrack.GtHttpAndroid
import com.geeksville.mesh.grouptrack.GtImportAndroid
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File

fun LandAreas.createTables(db: SQLiteDatabase): Unit = createTables(GtAppDb.wrap(db))

fun LandAreas.ensure(ctx: Context, db: SQLiteDatabase, states: List<GeofabrikState>, onStep: (String) -> Unit): Boolean =
    ensure(GtImportAndroid(ctx), GtAppDb.wrap(db), states, { folder, code -> StateData.landPages(folder, code).toOkioPath() }, onStep)

fun LandAreas.fetchState(code: String, dest: File, stop: () -> Boolean, onPage: (Int, Int, Int) -> Unit): Boolean =
    fetchState(GtHttpAndroid, FileSystem.SYSTEM, code, dest.toOkioPath(), stop, onPage)

fun LandAreas.loadIndex(db: SQLiteDatabase): LandAreas.LandIndex = loadIndex(GtAppDb.wrap(db))
