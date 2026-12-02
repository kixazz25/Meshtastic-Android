package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.route.GtRoute

/** ROUTECLEAR2-2026-12-01: route.clear's shared launch -- both hosts' rows call open(); both draw GtRouteClearScreen while showing. */
object RouteClearLauncher {
    val showing = mutableStateOf(false)
    fun open() { showing.value = true }
    fun close() { showing.value = false }
}

/**
 * CLEARROUTES-2026-10-22, ROUTECLEAR-2026-11-23 -- one rule ROUTECLEAR2-2026-12-01. "Leftover routes" = every route json in the route
 * tree (routes in progress) and the open AI compare set. Finished, saved routes live elsewhere and are never touched.
 */
object GtRouteClear {
    private val log = gtLogger("RouteClear")
    private const val BATCH = "batch/open_batch.json"   // RouteDraftStore's batchDir()/open_batch.json, and the iPad's same path
    class Found(val names: List<String>, val batch: Boolean)

    fun found(): Found = try {
        Found(GtRoute.env.jsonList().map { it.removeSuffix(".json") }.sorted(), GtRoute.env.jsonRead(BATCH) != null)
    } catch (e: Throwable) { log.e { "found: ${e.message}" }; Found(emptyList(), false) }

    /** The compare set first, then every route json (RouteDraftStore.deleteAllRouteFiles' order). The route files deleted. */
    fun clear(): Int {
        val env = GtRoute.env
        env.jsonDelete(BATCH)
        var n = 0
        for (f in env.jsonList()) if (env.jsonDelete(f)) n++
        log.i { "ROUTECLEAR2-2026-12-01: compare set cleared, $n route file(s) deleted" }
        return n
    }
}

/** Route > Clear leftover routes. NO, KEEP is the default; the result stays on screen with DONE. */
@Composable
fun GtRouteClearScreen(onDone: () -> Unit) {
    val f = remember { GtRouteClear.found() }
    var result by remember { mutableStateOf(-1) }   // -1 = not run
    androidx.compose.ui.window.Dialog(onDismissRequest = onDone,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        GtScreenFrame("Clear leftover routes", "route.clear", onDone) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    result >= 0 -> {
                        Text("Cleared " + result + " route file(s)" + (if (f.batch) " and the AI compare set." else "."),
                            color = Gt.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        GtButton("DONE", onDone)
                    }
                    f.names.isEmpty() && !f.batch -> {
                        Text("Nothing to clear — no routes in progress and no compare set.", color = Gt.text, fontSize = 14.sp)
                        GtButton("DONE", onDone)
                    }
                    else -> {
                        Text("These are deleted. Finished, saved routes are NOT touched.", color = Gt.text, fontSize = 14.sp)
                        if (f.batch) Text("• the open AI compare set", color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        f.names.forEach { Text("• " + it, color = Gt.text, fontSize = 14.sp) }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            GtButton("NO, KEEP", onDone)   // the safe answer is the framed one (PICKERDELETE-2026-12-01)
                            TextButton(onClick = { result = GtRouteClear.clear() }) {
                                Text("YES, DELETE THEM", color = Gt.bad, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}
