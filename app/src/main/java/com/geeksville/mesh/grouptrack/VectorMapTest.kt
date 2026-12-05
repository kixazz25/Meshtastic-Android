package com.geeksville.mesh.grouptrack

import android.annotation.SuppressLint
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.geeksville.mesh.convoy.MBTilesStore
import com.geeksville.mesh.convoy.VectorTiles
import com.grouptrack.shared.log.gtLogger

/**
 * VECMAP-2026-10-30 (2.7e step 4.1): the app answers the vector page's requests itself -- nothing goes to the internet.
 *   https://gtvec.local/a/<file>       -> assets/vecmap/<file>  (MapLibre, style, fonts, the page)
 *   https://gtvec.local/t/z/x/y.pbf    -> the VEC store; a tile not held is an EMPTY tile (the map shows background, no error)
 * One host for page, style, fonts and tiles: same origin, so no file:// fetch limits; CORS header added anyway.
 */
object VecMapServer {
    const val HOST = "gtvec.local"
    private const val TAG = "VecMap"
    private val CORS = mapOf("Access-Control-Allow-Origin" to "*")
    private fun ok(mime: String, bytes: ByteArray) =
        WebResourceResponse(mime, null, 200, "OK", CORS, java.io.ByteArrayInputStream(bytes))
    private fun notFound() =
        WebResourceResponse("text/plain", null, 404, "Not Found", CORS, java.io.ByteArrayInputStream(ByteArray(0)))

    /** Null = not ours (the web view handles it). */
    fun serve(context: android.content.Context, req: WebResourceRequest): WebResourceResponse? {
        val u = req.url
        if (u.host != HOST) return null
        val path = u.path ?: return notFound()
        return try {
            when {
                path.startsWith("/t/") -> {
                    val seg = path.removePrefix("/t/").removeSuffix(".pbf").split("/")
                    val z = seg.getOrNull(0)?.toIntOrNull(); val x = seg.getOrNull(1)?.toIntOrNull(); val y = seg.getOrNull(2)?.toIntOrNull()
                    if (z == null || x == null || y == null) notFound()
                    else {
                        // TILESERVE-2026-12-05: the rules are the SHARED GtVecServe (moved verbatim from here and VecOnline)
                        val t = VecOnline.serve(context).tile(z, x, y)
                        WebResourceResponse("application/x-protobuf", null, 200, "OK", CORS + mapOf("X-GT-Held" to (if (t.held) "1" else "0")),
                            java.io.ByteArrayInputStream(t.bytes))
                    }
                }
                // VEC3D-2026-10-30: elevation for 3D / hillshade from the DEM store, as received; not stored -> 404 (flat there)
                path.startsWith("/d/") -> {
                    val seg = path.removePrefix("/d/").removeSuffix(".png").split("/")
                    val z = seg.getOrNull(0)?.toIntOrNull(); val x = seg.getOrNull(1)?.toIntOrNull(); val y = seg.getOrNull(2)?.toIntOrNull()
                    // TILESERVE-2026-12-05: the SHARED GtVecServe (moved verbatim)
                    val d = if (z == null || x == null || y == null) null else VecOnline.serve(context).dem(z, x, y)
                    if (d == null) notFound() else ok("image/png", d)
                }
                path.startsWith("/a/") -> {
                    val rel = path.removePrefix("/a/")
                    if (rel.contains("..")) notFound()
                    else ok(mimeOf(rel), context.assets.open("vecmap/$rel").use { it.readBytes() })
                }
                else -> notFound()
            }
        } catch (e: java.io.FileNotFoundException) {
            // VECMAPGLYPH-2026-10-30: a font range we do not bundle is served EMPTY, not 404 -- MapLibre drops the whole tile
            // when a glyph range fails (13:11: peaks with a triangle blanked whole areas). It then just lacks those glyphs.
            gtLogger(TAG).w { "VECMAPGLYPH not bundled $path" }
            if (path.startsWith("/a/fonts/")) ok("application/x-protobuf", ByteArray(0)) else notFound()
        } catch (e: Exception) {
            gtLogger(TAG).e { "VECMAP-2026-10-30 $path: ${e.message}" }
            notFound()
        }
    }


    private fun mimeOf(p: String): String = when {
        p.endsWith(".html") -> "text/html"
        p.endsWith(".js") -> "application/javascript"
        p.endsWith(".css") -> "text/css"
        p.endsWith(".json") -> "application/json"
        p.endsWith(".pbf") -> "application/x-protobuf"
        p.endsWith(".png") -> "image/png"   // VECLIB-2026-10-30: the sprite sheet
        else -> "application/octet-stream"
    }
}

/** VECMAP-2026-10-30: the proof -- MapLibre drawing the VEC store offline, in its own web view. Opens on the newest recipe's first box. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun GtVectorMapTestScreen(online: Boolean, onDone: () -> Unit) {   // VECMAPONLINE-2026-10-30: online = OpenFreeMap's own style (A/B)
    val start = remember { try { VectorTiles.recipeBoxes()?.second?.firstOrNull() } catch (e: Exception) { null } }
    // VECMAPDIAG-2026-10-30: what the VEC store holds, per zoom, and where z12 is
    remember {
        Thread {
            try {
                val lv = MBTilesStore.zoomLevelsPresent(VectorTiles.SLOT)
                val per = lv.joinToString(" ") { z -> "z$z=" + MBTilesStore.countInTileRange(VectorTiles.SLOT, z, 0L, (1L shl z) - 1, 0L, (1L shl z) - 1) }
                gtLogger("VecMap").i { "VECMAPDIAG store VEC levels=$lv  $per" }
                val e = MBTilesStore.tileExtentAtZoom(VectorTiles.SLOT, 12)
                gtLogger("VecMap").i { "VECMAPDIAG z12 extent x ${e?.getOrNull(0)}..${e?.getOrNull(1)} y ${e?.getOrNull(2)}..${e?.getOrNull(3)}  start=${start?.joinToString()}" }
            } catch (ex: Exception) { gtLogger("VecMap").e { "VECMAPDIAG store: ${ex.message}" } }
        }.start(); true
    }
    // VECMAPGPS-2026-10-30 (Fred 13:04): open where the rider IS -- last known GPS / network / passive fix, zoom 13.
    val gpsCtx = androidx.compose.ui.platform.LocalContext.current
    val here = remember {
        try {
            val lm = gpsCtx.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
            listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER,
                android.location.LocationManager.PASSIVE_PROVIDER)
                .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (e: SecurityException) { null } }
                .maxByOrNull { it.time }
        } catch (e: Exception) { null }
    }
    val hash = when {
        here != null -> "#13/${here.latitude}/${here.longitude}"
        start != null -> "#12/${(start[0] + start[1]) / 2}/${(start[2] + start[3]) / 2}"
        else -> "#5/40/-100"
    }
    remember { gtLogger("VecMap").i { "VECMAPGPS open at $hash (" + (if (here != null) "last fix ${here.provider}" else "no fix -- recipe box") + ")" }; true }
    // VECMAPSIZE-2026-10-30: the Dialog window wraps its content, so the web view started at zero height and MapLibre drew
    // nothing (12:30: three tiles requested, one row). The test map is given the screen's size explicitly.
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    Dialog(onDismissRequest = onDone, properties = DialogProperties(usePlatformDefaultWidth = false)) {
      androidx.compose.foundation.layout.Box(modifier = Modifier.size(cfg.screenWidthDp.dp, cfg.screenHeightDp.dp)) {
        GtScreenFrame(if (online) "Vector map (test, ONLINE)" else "Vector map (test)", "map.recipes", onDone) {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
                WebView(ctx).apply {
                    // VECMAPSIZE2-2026-10-30: fill the parent both ways (a view made in code defaults to WRAP_CONTENT)
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        gtLogger("VecMap").i { "VECMAPSIZE2 view ${v.width}x${v.height}" }
                    }
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                            gtLogger("VecMapJS").i { "${m.message()} (${m.sourceId()}:${m.lineNumber()})" }
                            return true
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
                            request?.let { VecMapServer.serve(ctx.applicationContext, it) } ?: super.shouldInterceptRequest(view, request)
                    }
                    loadUrl("https://${VecMapServer.HOST}/a/vecmap_test.html" + (if (online) "?online=1" else "") + hash)
                }
            })
        }
      }   // VECMAPSIZE-2026-10-30
    }
}

/** VECONLINE-2026-10-31 (Fred 08:03): a tile NOT STORED comes from the internet when online.
 *  TILESERVE-2026-12-05: the RULES moved verbatim to the shared GtVecServe (commonMain mapsource). This object is Android's
 *  HOST -- the primitives (store read, validated-internet check, VecOnline's OkHttp call with its own timeouts, clock,
 *  sleep) -- and the OFFLINE MODE flag GroupTrackScreen sets. */
object VecOnline {
    /** Fred 08:04: OFFLINE MODE (the STATUS toggle) -- stored maps only, even with internet. Set by GroupTrackScreen. */
    @Volatile var localOnly = false

    private val http by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(6, java.util.concurrent.TimeUnit.SECONDS)   // VECONLINE2-2026-10-31: a hard total limit, name lookup included
            .build()
    }

    @Volatile private var instance: com.grouptrack.shared.mapsource.GtVecServe? = null

    /** The one shared tile process for this app (TILESERVE-2026-12-05). */
    fun serve(ctx: android.content.Context): com.grouptrack.shared.mapsource.GtVecServe =
        instance ?: synchronized(this) {
            instance ?: com.grouptrack.shared.mapsource.GtVecServe(Host(ctx.applicationContext)).also { instance = it }
        }

    private class Host(private val ctx: android.content.Context) : com.grouptrack.shared.mapsource.GtVecServeHost {
        override fun readTile(slot: String, z: Int, x: Int, y: Int): ByteArray? = MBTilesStore.readTile(slot, z, x, y)
        override fun localOnly(): Boolean = VecOnline.localOnly
        override fun hasInternet(): Boolean {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        override fun quickGet(url: String): com.grouptrack.shared.mapsource.GtVecFetch = try {
            http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
                com.grouptrack.shared.mapsource.GtVecFetch(r.code, if (r.isSuccessful) r.body?.bytes() else null, null)
            }
        } catch (e: Exception) {
            com.grouptrack.shared.mapsource.GtVecFetch(0, null, "${e.message}")
        }
        override fun mapSpec(): com.grouptrack.shared.mapsource.GtMapSpecEnv = GtMapSpecAndroid.Env(ctx)
        override fun nowMs(): Long = System.currentTimeMillis()
        override fun sleepMs(ms: Long) = Thread.sleep(ms)
    }
}
