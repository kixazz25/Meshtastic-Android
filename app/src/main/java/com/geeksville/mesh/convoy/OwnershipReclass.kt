// OWNSHARE-2026-11-30: OwnershipReclass moved to grouptrack-shared commonMain (convoy/OwnershipReclass.kt), same package.
// What stays here is Android's side: the old UGRC file's path (housekeeping deletes it; TrailCheck reads it) and the
// app's SQLiteDatabase handles, wrapped by GtAppDb so step 8's writes stay on the app's own handles. Callers outside
// package convoy import these (UtahPrivate: run; GtHkAndroid: ownershipFile).
@file:JvmName("OwnershipReclassAndroid")   // JVMNAME-2026-11-30: the shared file of the same name owns OwnershipReclassKt
package com.geeksville.mesh.convoy

import android.database.sqlite.SQLiteDatabase
import com.geeksville.mesh.grouptrack.GtAppDb
import java.io.File

// STORAGEROOT2-2026-09-11: Land_Ownership.geojson -- 72 MB, a loose file at the root rather than in a subdirectory,
// which is what makes it easy to miss in the migration manifest. (FILE_NAME was private to the object.)
fun OwnershipReclass.ownershipFile(): File = File(GroupTrackStorage.root(), "Land_Ownership.geojson")

fun OwnershipReclass.run(sDb: SQLiteDatabase, eDb: SQLiteDatabase, onlyUnassigned: Boolean, onProgress: (Int, Int) -> Unit): Int =
    run(GtAppDb.wrap(sDb), GtAppDb.wrap(eDb), onlyUnassigned, onProgress)
