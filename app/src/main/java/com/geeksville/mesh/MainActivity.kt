/*
 * Copyright (c) 2025-2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
// SEAM2PATHS-2026-11-16: Context.cacheDir/filesDir -> the shared storage socket
package com.geeksville.mesh

import android.app.PendingIntent
import android.app.TaskStackBuilder
import android.content.Intent
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import co.touchlab.kermit.Logger
import com.geeksville.mesh.model.UIViewModel
import com.geeksville.mesh.ui.MainScreen
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import no.nordicsemi.kotlin.ble.core.android.AndroidEnvironment
import no.nordicsemi.kotlin.ble.environment.android.compose.LocalEnvironmentOwner
import org.meshtastic.core.model.util.dispatchMeshtasticUri
import org.meshtastic.core.navigation.DEEP_LINK_BASE_URI
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.channel_invalid
import org.meshtastic.core.ui.theme.AppTheme
import org.meshtastic.core.ui.theme.MODE_DYNAMIC
import org.meshtastic.core.ui.util.showToast
import org.meshtastic.feature.intro.AppIntroductionScreen
import javax.inject.Inject
import com.grouptrack.shared.log.gtLogger
import com.geeksville.mesh.grouptrack.GtPathsAndroid

// Session-only convoy persistence: cleared once per process (true cold launch).
// Top-level var = one instance per process; survives activity recreation (rotation),
// resets only when the process restarts.
private var convoyClearedThisProcess = false
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val model: UIViewModel by viewModels()

    /**
     * Activity-lifecycle-aware client that binds to the mesh service. Note: This is used implicitly as it registers
     * itself as a LifecycleObserver in its init block.
     */
    @Inject internal lateinit var meshServiceClient: MeshServiceClient

    @Inject internal lateinit var androidEnvironment: AndroidEnvironment
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()

        super.onCreate(savedInstanceState)
        com.geeksville.mesh.grouptrack.installStateImportSeams(this)   // CTRLSEAMS-2026-11-30: before anything can start an import
        // RECIPE-2026-08-12L: write today's map recipe if it is not already there.
        // Background, best effort, and it can never block a launch.
        // VECCONVERT-2026-10-31: the conversion to one map decides first; when it is not converting it writes the daily recipe
        com.geeksville.mesh.grouptrack.GtMapConversion.startup(this)
        // LANDSYNC-2026-11-02 (Fred 18:41): trails realigned with the public-lands data, after the map conversion. CODE RULE 3:
        //  no marker -- this line comes out when the next release is cut (the Map menu item stays).
        // NOLANDSTARTUP-2026-12-01 (Fred 15:46): removed -- step 8 classifies at the end of every import; the Map row stays for a full run.
        // com.geeksville.mesh.grouptrack.GtUtahPrivate.startup(this)

        // [Fix2] Session-only: clear convoy saved frame on cold launch so a fresh app
        // start centers on GPS, not last session frame. Once per process (not rotation).
        // STARTUPJOBS-2026-12-03: the reset now runs in the shared startup process (GtStartup.begin), once per process.
        if (false && !convoyClearedThisProcess) {
            com.geeksville.mesh.convoy.MapStateStore.deleteMap("convoy")
            convoyClearedThisProcess = true
        }

        enableEdgeToEdge()

        // Storage permission deferred — requested from UI, not during startup

        // Explicitly set the cutout mode to ALWAYS for Android 15+ to satisfy Play Console recommendations.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        // Ensure the navigation bar remains seamless on modern Android versions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        setContent {
            val theme by model.theme.collectAsStateWithLifecycle()
            val dynamic = theme == MODE_DYNAMIC
            val dark =
                when (theme) {
                    AppCompatDelegate.MODE_NIGHT_YES -> true
                    AppCompatDelegate.MODE_NIGHT_NO -> false
                    else -> isSystemInDarkTheme()
                }

            // Update system bar style when theme changes
            androidx.compose.runtime.SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                )
            }

            @Suppress("SpreadOperator")
            CompositionLocalProvider(*(LocalEnvironmentOwner provides androidEnvironment)) {
                AppTheme(dynamicColor = dynamic, darkTheme = dark) {
                    val appIntroCompleted by model.appIntroCompleted.collectAsStateWithLifecycle()

                    // Signal to the system that the initial UI is "fully drawn"
                    // once we've decided whether to show the intro or the main screen.
                    ReportDrawnWhen { true }

                    if (appIntroCompleted) {
                        MainScreen(uIViewModel = model)
                    } else {
                        AppIntroductionScreen(onDone = { model.onAppIntroCompleted() })
                    }
                }
            }
        }

        // Listen for new intents (e.g. deep links, NFC) without overriding onNewIntent
        addOnNewIntentListener { intent -> handleIntent(intent) }

        handleIntent(intent)
    }

    @Suppress("NestedBlockDepth")
    private fun handleIntent(intent: Intent) {
        gtLogger("TrackImport").d { "handleIntent action=${intent.action} data=${intent.data} type=${intent.type}" }
        val appLinkAction = intent.action
        val appLinkData: Uri? = intent.data

        when (appLinkAction) {
            Intent.ACTION_VIEW -> {
                val mimeType = intent.type ?: contentResolver.getType(appLinkData ?: android.net.Uri.EMPTY)
                val isConvoyFile = mimeType == "application/x-convoy-ride" ||
                    appLinkData?.path?.endsWith(".convoy") == true
                if (isConvoyFile && appLinkData != null) {
                    handleConvoyRideImport(appLinkData)
                } else if (isTrackFile(appLinkData, mimeType)) {
                    appLinkData?.let { handleTrackFileImport(it) }
                } else {
                    appLinkData?.let { handleMeshtasticUri(it) }
                }
            }

            NfcAdapter.ACTION_NDEF_DISCOVERED -> {
                val rawMessages =
                    IntentCompat.getParcelableArrayExtra(
                        intent,
                        NfcAdapter.EXTRA_NDEF_MESSAGES,
                        NdefMessage::class.java,
                    )
                if (rawMessages != null) {
                    for (rawMsg in rawMessages) {
                        val msg = rawMsg as NdefMessage
                        for (record in msg.records) {
                            record.toUri()?.let { handleMeshtasticUri(it) }
                        }
                    }
                }
            }

            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                Logger.d { "USB device attached" }
                showSettingsPage()
            }

            Intent.ACTION_MAIN -> {}

            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (text != null) {
                    createShareIntent(text).send()
                }
            }

            else -> {
                Logger.w { "Unexpected action $appLinkAction" }
            }
        }
    }

    private fun handleConvoyRideImport(uri: Uri) {
        try {
            val importDir = java.io.File(GtPathsAndroid.files(this), "convoy_import").also { it.mkdirs() }
            val fileName  = "ride_${System.currentTimeMillis()}.convoy"
            val destFile  = java.io.File(importDir, fileName)
            contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }
            // Peek at convoyDocType to confirm valid convoy file
            val json = org.json.JSONObject(destFile.readText())
            val docType = json.optString("convoyDocType", "unknown")
            gtLogger("ConvoyImport").i { "Convoy file received — type=$docType file=$fileName" }
        } catch (e: Exception) {
            gtLogger("ConvoyImport").e { "Failed to copy convoy file: ${e.message}" }
        }
    }

    private fun isTrackFile(uri: Uri?, mimeType: String?): Boolean {
        if (uri == null) return false
        val path = uri.path?.lowercase() ?: ""
        if (path.endsWith(".kml") || path.endsWith(".gpx")) return true
        if (mimeType == "application/vnd.google-earth.kml+xml") return true
        if (mimeType == "application/gpx+xml") return true
        // Check display name for extension
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    val name = cursor.getString(nameIdx)?.lowercase() ?: ""
                    if (name.endsWith(".kml") || name.endsWith(".gpx")) return true
                }
            }
        } catch (_: Exception) {}
        return false
    }

    private fun handleTrackFileImport(uri: Uri) {
        // GPXOPEN-2026-10-09 (Fred): ONE GPX process. A GPX/KML opened from another app goes to the same import panel
        // as every other import (tracks, routes and waypoints alike) -- no separate background import with a toast.
        lifecycleScope.launch {
            val message = com.geeksville.mesh.convoy.GpxOpen.fromUri(this@MainActivity, uri)
            gtLogger("TrackImport").i { "GPXOPEN-2026-10-09: $message" }
            android.widget.Toast.makeText(this@MainActivity, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun handleMeshtasticUri(uri: Uri) {
        Logger.d { "Handling Meshtastic URI: $uri" }
        if (uri.toString().startsWith(DEEP_LINK_BASE_URI)) {
            model.handleNavigationDeepLink(uri)
            return
        }

        uri.dispatchMeshtasticUri(
            onChannel = { model.setRequestChannelSet(it) },
            onContact = { model.setSharedContactRequested(it) },
            onInvalid = { lifecycleScope.launch { showToast(Res.string.channel_invalid) } },
        )
    }

    private fun createShareIntent(message: String): PendingIntent {
        val deepLink = "$DEEP_LINK_BASE_URI/share?message=$message"
        val startActivityIntent =
            Intent(Intent.ACTION_VIEW, deepLink.toUri(), this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

        val resultPendingIntent: PendingIntent? =
            TaskStackBuilder.create(this).run {
                addNextIntentWithParentStack(startActivityIntent)
                getPendingIntent(0, PendingIntent.FLAG_IMMUTABLE)
            }
        return resultPendingIntent!!
    }

    private fun createSettingsIntent(): PendingIntent {
        val deepLink = "$DEEP_LINK_BASE_URI/connections"
        val startActivityIntent =
            Intent(Intent.ACTION_VIEW, deepLink.toUri(), this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

        val resultPendingIntent: PendingIntent? =
            TaskStackBuilder.create(this).run {
                addNextIntentWithParentStack(startActivityIntent)
                getPendingIntent(0, PendingIntent.FLAG_IMMUTABLE)
            }
        return resultPendingIntent!!
    }

    private fun showSettingsPage() {
        createSettingsIntent().send()
    }
}
