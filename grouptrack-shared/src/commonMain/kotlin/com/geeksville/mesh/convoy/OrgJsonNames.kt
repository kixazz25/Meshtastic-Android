// CTRLSEAMS-2026-11-30: org.json's READ names over kotlinx JsonObject / JsonArray, through GtOrgJson (org.json's semantics, certified
// STEP15A-2026-11-08). For records code only reads -- the state import's records (HomeStateImportController.importRecords) and
// their readers (StateCounts). The same names GtRides.kt:260-294 carries privately; these are public because two files read them.
package com.geeksville.mesh.convoy

import com.grouptrack.shared.json.GtOrgJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

fun JsonObject.optString(k: String, d: String = ""): String = GtOrgJson.optString(this, k, d)
fun JsonObject.optInt(k: String, d: Int = 0): Int = GtOrgJson.optInt(this, k, d)
fun JsonObject.optBoolean(k: String, d: Boolean = false): Boolean = GtOrgJson.optBoolean(this, k, d)
fun JsonObject.optJSONObject(k: String): JsonObject? = this[k] as? JsonObject
fun JsonObject.optJSONArray(k: String): JsonArray? = this[k] as? JsonArray
fun JsonObject.has(k: String): Boolean = containsKey(k)
fun JsonArray.length(): Int = size
fun JsonArray.optJSONObject(i: Int): JsonObject? = getOrNull(i) as? JsonObject
fun JsonArray.getJSONObject(i: Int): JsonObject = this[i] as? JsonObject ?: throw IllegalStateException("JSONArray[" + i + "] is not a JSONObject.")
fun JsonArray.optString(i: Int, d: String = ""): String = GtOrgJson.optString(this, i, d)
fun JsonArray.getDouble(i: Int): Double = GtOrgJson.optDouble(this, i, Double.NaN).also { if (it.isNaN()) throw IllegalStateException("JSONArray[" + i + "] is not a number.") }
