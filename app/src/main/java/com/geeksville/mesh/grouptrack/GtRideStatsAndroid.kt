package com.geeksville.mesh.grouptrack

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import androidx.core.content.FileProvider
import java.io.File

/**
 * RIDESTATS2-2026-12-01: ANDROID's pieces for the shared GtRideStatsSend -- the 2.7e code (RIDESTATSSEND-2026-10-26), moved: the
 * screenshot through PixelCopy just after the menu closes, and the email intent to support. [lastGpx]: CODE RULE 1 -- null = no track
 * recorded on this tablet yet (tracksDir has no .gpx), which is a real state the caller cannot avoid.
 */
class GtRideStatsAndroid(
    private val ctx: Context, private val report: String, private val json: String,
    private val lead: List<com.geeksville.mesh.convoy.WPoint>, private val lastGpx: File?,
) : GtRideStatsPlatform {
    override fun report() = report
    override fun statsJson() = json
    override fun leadRows() = lead.map { p -> "${p.tMs},${p.lat},${p.lon},${p.alt},${p.real},${p.rule.replace(',', ';')}" }
    override fun lastTrackPath() = lastGpx?.takeIf { it.exists() }?.path ?: ""
    override fun workDir() = File(GtPathsAndroid.cache(ctx), "ride_stats").path
    override fun version() = runCatching { com.geeksville.mesh.BuildConfig.VERSION_NAME }.getOrDefault("?")

    override fun capture(path: String, done: () -> Unit) {
        val act = ctx.findActivity()
        if (act == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) { done(); return }
        Handler(Looper.getMainLooper()).postDelayed({
            val w = act.window; val v = w.decorView
            if (v.width <= 0 || v.height <= 0) { done(); return@postDelayed }
            val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(w, bmp, { r ->
                if (r == PixelCopy.SUCCESS) runCatching { File(path).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
                done()
            }, Handler(Looper.getMainLooper()))
        }, 500L)
    }

    override fun emailTo(to: String, paths: List<String>, subject: String, body: String): Boolean {
        val uris = ArrayList<Uri>(paths.map { FileProvider.getUriForFile(ctx, ctx.packageName + ".provider", File(it)) })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching { ctx.startActivity(Intent.createChooser(send, "Email the ride statistics").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}
