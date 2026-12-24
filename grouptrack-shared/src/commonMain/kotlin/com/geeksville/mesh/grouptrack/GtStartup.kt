package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable   // T5CONVERT-2026-12-18
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grouptrack.shared.net.GtRiderProfile
import com.geeksville.mesh.convoy.GtRiderProfilePanel
import com.geeksville.mesh.convoy.HomeStateImportController
import com.geeksville.mesh.convoy.HomeStatePickerScreen
import com.grouptrack.shared.log.gtLogger
import com.grouptrack.shared.platform.GtBuildInfo
import com.grouptrack.shared.settings.GtGroupMode
import com.grouptrack.shared.settings.GtSettings
import com.grouptrack.shared.startup.GtStartupHousekeeping
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * STARTUPSTD-2026-12-03 (Fred 12-03 05:44-06:25): THE ONE STARTUP PROCESS, shared by Android and the iPad.
 *
 * Both platforms call GtStartupScreen. Every rule and the order live here; a platform supplies only the
 * PRIMITIVES in GtStartupPrims (facts and actions only it can do). Order, every launch:
 *
 *   1. INSTALL AND UPDATE  -- version-specific checks (the register below). Tested every launch; each ACTS only
 *                             when its condition is true; RESOLVED is recorded in the install ledger and the
 *                             ledger entry is the proof (Fred 06:16: "we have to trust it is completed").
 *                             A check may STOP the app (the unsupported-version screen).
 *   2. HOUSEKEEPING        -- every-launch jobs (GtStartupHousekeeping.run, through the platform's existing call).
 *                             Creates/opens the databases (initDb): a check that moves files runs BEFORE it
 *                             (beforeDb = true), one that needs the databases runs after it.
 *   3. BACKGROUND LOCATION -- "all the time". SKIP moves to the next step (Fred 06:25: on Android it used to jump
 *                             to the map and skip the radio question and the Home State import).
 *   4. RIDER PROFILE       -- until one is saved. (PROFILEFIRST-2026-12-03, Fred 08:57: "profile first, then radio, then state";
 *                             the radio screen names the radio after the profile callsign)
 *   5. RADIO QUESTION      -- asked until answered NO or a radio setup is saved; YES opens GRP Awareness.
 *   6. HOME STATE          -- when there are no trails (or housekeeping cleared them). LAST (Fred 08:55): the maps are
 *                             a ~20 minute unattended process, so every question is answered before it starts.
 *   7. DONE                -- the first document is decided (Quick Start on a new install, release notes after an
 *                             update), the last installed RELEASE is written to the ledger; the app opens.
 *   8. AFTER THE MAP OPENS -- every-launch jobs that need the map host: DB audit, file home, backup check
 *                             (STARTUPJOBS-2026-12-03, Fred 06:41: everything on startup in the common process).
 *  (once per process, at the start: the convoy saved frame is cleared so a cold start centres on GPS -- was MainActivity)
 *
 * HOW TO ADD A VERSION-SPECIFIC STARTUP CHANGE (read before adding anything):
 *  WHEN:  a change that must act once on existing installs because of a release -- a data move, a schema change,
 *         a file reset, or "this install is too old to update". Work that runs every launch is housekeeping.
 *  WHERE: one entry in REGISTER below. Never in platform code, a screen, MainActivity or the iPad app. Both
 *         platforms run the same register; a check that can never fire on a platform still runs there.
 *  ENTRY: id + release, beforeDb, TEST (reads platform facts), ACTION (STOP today; add actions here as needed).
 *         The ledger entry is written ONLY when the check passed or its action succeeded -- never on failure,
 *         so the next launch tries again.
 *  RECORD: install_ledger.txt in the GroupTrack folder, one line per event, fields split by "|":
 *         resolved|<check id>|<app version>|<time>|<result>   and   last|<app version>|<time>.
 *         The file -- no SharedPreferences, no new dotfiles. Restores copy
 *         the GroupTrack folder over the top, never replace it, or resolved checks run again.
 *  EXISTING version jobs are NOT moved (Fred 06:14): schema converge (.schema_2026-09-03A, housekeeping),
 *         the Android DB generation (.db_schema_version, SpatialDbManager) and the file-home reset
 *         (GtFileHome.resetOnce) keep their own markers where they are.
 *
 * SCREEN STANDARD (Fred 06:24): every panel here is drawn by StartupPanel -- GtDialogHead (title, HELP, ISSUE, close)
 * on Gt.panel with Gt.text, GtButton for actions. Text is never drawn on the screen background, only on the panel,
 * so there is no blue-on-blue in either scheme.
 */

/** The platform's half. Facts and actions only; no rules. */
interface GtStartupPrims {
    /** Data from before the private-storage change (2.6g). Android: an update with no completed conversion record.
     *  iPad: false -- no iPad version ever stored data that way. */
    fun legacyStorageData(): Boolean
    /** Housekeeping through the platform's existing entry (Android StartupHousekeeping.run, iPad GtIosStartup.run). */
    fun housekeeping(): GtStartupHousekeeping.Result
    /** Location "all the time". */
    fun backgroundLocationGranted(): Boolean
    /** Returns the action that asks for location "all the time"; [onAnswered] runs once the rider has answered. */
    @Composable fun rememberBackgroundLocationRequest(onAnswered: () -> Unit): () -> Unit
    /** A radio setup has been saved (then the radio question is not asked). */
    fun radioSetupSaved(): Boolean
    /** YES to the radio question: open GRP Awareness. */
    fun openRadioConnect()
    fun settings(): GtSettings
    fun build(): GtBuildInfo
    fun profileLoad(): GtRiderProfile?
    /** Returns the user_id, or null when the save was refused (as GtProfileStore). */
    fun profileSave(p: GtRiderProfile): String?
    /** The release a rider would name (Android VERSION_NAME, iPad CFBundleShortVersionString) -- no build stamp. */
    fun releaseVersion(): String
    /** The last release whose first document was shown, from before the ledger (Android: docs_shown_version). "" = none. */
    fun legacyLastShownVersion(): String
    /** STARTJOBS-2026-12-23: every launch, BEFORE the map opens, run to completion (synchronous): the database repair. */
    fun dbAudit()
    /** STARTJOBS-2026-12-23: every launch, before the map opens, after the repair: the four file-home folders. */
    fun fileHome()
    /** True where the app may close itself (Android). False on the iPad (Apple does not allow it). */
    val canExit: Boolean
}

object GtStartup {
    private val log = gtLogger("Startup")
    private const val MARK = "STARTJOBS-2026-12-23"

    enum class Step { CHECKING, UNSUPPORTED, READY, RESTORE, RIDE_ZONES, BACKGROUND, RADIO, HOME_STATE, PROFILE, BACKUP_INTERVAL, BACKUP_DUE, DONE }   // T5CONVERT-2026-12-18: + RIDE_ZONES; DRCYCLE-2026-12-23: + BACKUP_INTERVAL, BACKUP_DUE
    enum class Action { STOP_UNSUPPORTED }

    /** One version-specific check. [test] true = the condition is present and [action] is needed. */
    class Check(val id: String, val release: String, val beforeDb: Boolean, val test: (GtStartupPrims) -> Boolean, val action: Action)

    /** THE REGISTER -- every version-specific startup check, in order. Add new ones at the end. */
    val REGISTER: List<Check> = listOf(
        // CONVOUT-2026-12-03 (Fred 05:38/05:53/06:06): the storage conversion is removed; its test now identifies an
        // install too old to update. The iPad runs it too and it never fires there.
        Check("storage-2.6g", "2.6g", beforeDb = true, test = { it.legacyStorageData() }, action = Action.STOP_UNSUPPORTED),
    )

    val step = mutableStateOf(Step.CHECKING)
    val line = mutableStateOf("")
    private var needsReload = false
    private var backgroundSkipped = false
    private var radioAnswered = false
    private var homeStateDone = false
    // DRAUTO-2026-12-24 (S6): an UNASSISTED restore kept before a restart runs FIRST, before every other step
    private var restoreDone = false
    val restoreOpened = mutableStateOf<GtDrPack.Opened?>(null)
    fun restoreFinished() { restoreDone = true; restoreOpened.value = null; com.geeksville.mesh.convoy.GtImportLane.restore.value = "" }
    private var backupAsked = false   // DRCYCLE-2026-12-23: the backup panel was answered this run (EMAIL NOW or SKIP)
    // T5CONVERT-2026-12-18 (Fred 12-18 08:34): rides saved before 2.8.5 have no time zone -- asked ONCE, first after housekeeping.
    private var rideZonesDone = false
    val rideZoneCount = mutableStateOf(0)
    private fun rideZonesPending(): Int = try {
        HomeStateImportController.extConn()?.let { com.grouptrack.shared.ride.GtRideZoneConversion.pending(it) } ?: 0
    } catch (e: Exception) { log.w { "T5CONVERT: count failed: " + e.message }; 0 }
    /** The chosen zone goes on every ride without one; then the start-up goes on (never asked again this run). */
    fun rideZonesApply(zoneId: String) {
        try { HomeStateImportController.extConn()?.let { com.grouptrack.shared.ride.GtRideZoneConversion.apply(it, zoneId) } }
        catch (e: Exception) { log.e { "T5CONVERT: apply failed: " + e.message } }
        rideZonesDone = true
    }
    private var started = false

    // -- the install ledger --------------------------------------------------------------------------------------
    private const val LEDGER = "install_ledger.txt"
    private fun ledgerPath() = HomeStateImportController.env().paths.groupTrackRoot() / LEDGER
    private fun ledgerLines(): List<String> = try {
        val fs = HomeStateImportController.env().files.fs
        val p = ledgerPath()
        if (fs.exists(p)) fs.read(p) { readUtf8() }.lines().filter { it.isNotBlank() } else emptyList()
    } catch (e: Exception) { log.w { "ledger read: ${e.message}" }; emptyList() }
    private fun resolvedIds(): Set<String> =
        ledgerLines().filter { it.startsWith("resolved|") }.map { it.split("|").getOrElse(1) { "" } }.toSet()
    private fun ledgerAppend(text: String) {
        try {
            val fs = HomeStateImportController.env().files.fs
            val p = ledgerPath()
            p.parent?.let { fs.createDirectories(it) }
            val old = if (fs.exists(p)) fs.read(p) { readUtf8() } else ""
            fs.write(p) { writeUtf8(old + text + "\n") }
        } catch (e: Exception) { log.e { "ledger write FAILED: ${e.message}" } }
    }
    private fun now(): String = HomeStateImportController.env().clock.nowInstant()
    /** The last version that completed startup ("" = a new install). */
    fun lastVersion(): String =
        ledgerLines().lastOrNull { it.startsWith("last|") }?.split("|")?.getOrElse(1) { "" } ?: ""

    /** Runs the checks for one side of initDb. Returns false when the app must stop. */
    private fun runChecks(p: GtStartupPrims, beforeDb: Boolean): Boolean {
        val done = resolvedIds()
        for (c in REGISTER.filter { it.beforeDb == beforeDb }) {
            if (c.id in done) continue
            val present = try { c.test(p) } catch (e: Exception) {
                log.e { "check ${c.id} failed: ${e.message} -- not recorded, retried next launch" }; continue
            }
            if (!present) {
                ledgerAppend("resolved|${c.id}|${p.build().appVersion()}|${now()}|not-present")
                log.i { "check ${c.id}: not present -- resolved" }
                continue
            }
            when (c.action) {
                Action.STOP_UNSUPPORTED -> {
                    log.w { "check ${c.id}: present -- this install is too old to update; stopping" }
                    step.value = Step.UNSUPPORTED
                    return false
                }
            }
        }
        return true
    }

    /** Called once per process by GtStartupScreen. */
    suspend fun begin(p: GtStartupPrims) {
        if (started) { next(p); return }
        started = true
        // STARTUPJOBS-2026-12-03: [Fix2] once per process -- clear the convoy saved frame so a cold start centres on GPS (was MainActivity).
        try {
            val env = HomeStateImportController.env()
            com.grouptrack.shared.mapstate.GtMapState(env.files, env.paths).deleteMap("convoy")
        } catch (e: Exception) { log.w { "convoy frame reset: ${e.message}" } }
        step.value = Step.CHECKING
        val go = withContext(Dispatchers.Default) { runChecks(p, beforeDb = true) }
        if (!go) return
        step.value = Step.READY
        line.value = "Checking your data before the map opens."
        val hk = withContext(Dispatchers.Default) { p.housekeeping() }
        needsReload = hk.needsReload
        if (hk.error != null) log.w { "housekeeping: ${hk.error}" }
        val go2 = withContext(Dispatchers.Default) { runChecks(p, beforeDb = false) }
        if (!go2) return
        // STARTJOBS-2026-12-23 (Fred 08:54): each job runs to completion before the next -- and before the map opens -- so a slow iPad
        // finishes each database update before anything else starts (the repair used to start 10 s after the map, beside it).
        line.value = "Checking your tracks and trails."
        withContext(Dispatchers.Default) { try { p.dbAudit() } catch (e: Exception) { log.e { "dbAudit: ${e.message}" } } }
        line.value = "Checking your GroupTrack folders."
        withContext(Dispatchers.Default) { try { p.fileHome() } catch (e: Exception) { log.e { "fileHome: ${e.message}" } } }
        log.i { "$MARK: database repair and folders finished before the map" }
        next(p)
    }

    private fun radioNeedsAsking(p: GtStartupPrims): Boolean {
        if (radioAnswered) return false
        val a = p.settings().store(RADIO_STORE).getString(RADIO_KEY, "") ?: ""
        if (a.isNotEmpty()) return false
        if (p.radioSetupSaved()) return false
        return true
    }

    /** Decides the next screen. Order = the 2.7f gate's order. */
    suspend fun next(p: GtStartupPrims) {
        val s = withContext(Dispatchers.Default) {
            when {
                // DRAUTO-2026-12-24 (Fred 12-24 09:34-09:36): a pending unassisted restore runs first -- before the ride zones and the home-state
                // question, so nothing asks for data the restore is about to bring back
                !restoreDone && GtDrAuto.pending()?.also { restoreOpened.value = it } != null -> Step.RESTORE
                // T5CONVERT-2026-12-18 (Fred 10:12): FIRST after housekeeping -- the column now exists -- and before the map.
                !rideZonesDone && rideZonesPending().also { rideZoneCount.value = it } > 0 -> Step.RIDE_ZONES
                !backgroundSkipped && !p.backgroundLocationGranted() -> Step.BACKGROUND
                p.profileLoad() == null -> Step.PROFILE   // PROFILEFIRST-2026-12-03 (Fred 08:57): profile, then radio, then state
                // DRCYCLE-2026-12-23 (Fred 09:01, 10:59): the backup interval -- after the profile, before the radio -- until one is set
                GtBackup.intervalDays() == 0 -> Step.BACKUP_INTERVAL
                radioNeedsAsking(p) -> Step.RADIO
                !homeStateDone && (needsReload || HomeStateImportController.needsTrailData(Unit)) -> Step.HOME_STATE
                // DRCYCLE-2026-12-23 (Fred 09:02, 10:59): the LAST step, synchronous -- a backup is due and there is something to back up
                !backupAsked && GtBackup.due() && (try { GtBackup.fingerprint().isNotEmpty() } catch (e: Exception) { false }) -> Step.BACKUP_DUE
                else -> {
                    // STARTUPJOBS-2026-12-03: the first document -- decided BEFORE the last release is written (was MeshNavFold.docToShow).
                    val v = p.releaseVersion()
                    val prev = lastVersion().ifEmpty { p.legacyLastShownVersion() }
                    pendingDoc = when { prev.isEmpty() -> DOC_QUICKSTART; prev != v -> DOC_NOTES; else -> "" }
                    if (lastVersion() != v) ledgerAppend("last|$v|${now()}")
                    Step.DONE
                }
            }
        }
        log.i { "next -> $s" }
        step.value = s
    }

    const val DOC_QUICKSTART = "quickstart"
    const val DOC_NOTES = "notes"
    private var pendingDoc = ""
    private var afterMapDone = false
    /** The host's map screen asks once: which document to open first ("", DOC_QUICKSTART or DOC_NOTES). */
    fun takeFirstDocument(): String { val d = pendingDoc; pendingDoc = ""; return d }
    /** Every-launch jobs that need the map host (GtMapHost), once per process. Was GroupTrackScreen's C28-26333 block. */
    fun afterMapOpened(p: GtStartupPrims) {
        if (afterMapDone) return
        afterMapDone = true
        // STARTJOBS-2026-12-23: the repair and the folders now run in begin(), before the map -- nothing is left to run here.
        // DRCYCLE-2026-12-23: the silent start-up save (GtBackup.autoCheck -- weekly or changed, never emailed) is no longer run:
        // the BACKUP_DUE startup panel replaces it (a backup counts only when emailed -- Fred 12-22 EOD).
    }

    fun skipBackground() { backgroundSkipped = true }
    fun radioYes(p: GtStartupPrims) {
        GtGroupMode.set(p.settings(), true)   // GRPMODE-2026-10-13: YES = group awareness on (before GRP Awareness opens)
        radioAnswered = true                  // YES is not stored: asked again next launch until a setup is saved (2.7f)
        p.openRadioConnect()
    }
    fun radioNo(p: GtStartupPrims) {
        GtGroupMode.set(p.settings(), false)  // GRPMODE-2026-10-13: NO = this tablet only
        radioAnswered = true
        p.settings().store(RADIO_STORE).edit { putString(RADIO_KEY, "no") }
    }
    fun homeStateClosed() { homeStateDone = true }
    fun backupAnswered() { backupAsked = true }   // DRCYCLE-2026-12-23

    /** Android's RadioSetupState store and key, so answers given in 2.7f carry over. */
    const val RADIO_STORE = "grouptrack_radio_setup"
    const val RADIO_KEY = "answer"
}

/** The one startup screen. [onProceed] opens the app; [onExit] closes it (Android only). */
@Composable
fun GtStartupScreen(p: GtStartupPrims, onProceed: () -> Unit, onExit: () -> Unit) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { GtStartup.begin(p) }
    val advance: () -> Unit = { scope.launch { GtStartup.next(p) } }
    val exit: () -> Unit = { if (p.canExit) onExit() }
    when (GtStartup.step.value) {
        GtStartup.Step.CHECKING, GtStartup.Step.READY ->
            StartupPanel("GroupTrack OG — getting ready", "install.ready", exit, p.canExit) {
                Text(GtStartup.line.value.ifEmpty { "Checking this install." }, color = Gt.text, fontSize = 15.sp)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Gt.text)
                Text("Please wait — do not interrupt.", color = Gt.text, fontSize = 13.sp)
            }
        GtStartup.Step.UNSUPPORTED ->
            StartupPanel("GroupTrack OG has detected an older unsupported version", "install.tooold", exit, false) {
                Text("Update process can no longer continue.", color = Gt.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text("Press TERMINATE UPDATE to cancel this update.", color = Gt.text, fontSize = 15.sp)
                Text("Then uninstall GroupTrack OG from your device. Once the uninstall has completed, install GroupTrack OG " +
                    "again from Google Play to get the current version.", color = Gt.text, fontSize = 15.sp)
                if (p.canExit) GtButton("TERMINATE UPDATE", onExit)
            }
        GtStartup.Step.RIDE_ZONES -> {
            // T5CONVERT-2026-12-18 (Fred 08:34): ONE zone for every ride saved before rides had one -- preset to this phone's, changeable.
            val zone = androidx.compose.runtime.remember { mutableStateOf(com.grouptrack.shared.ride.GtRideTime.deviceZoneId()) }
            val pick = androidx.compose.runtime.remember { mutableStateOf(false) }
            val n = GtStartup.rideZoneCount.value
            StartupPanel("Your rides need a time zone", "install.ridezones", exit, p.canExit) {
                Text((if (n == 1) "1 ride on this tablet was" else "$n rides on this tablet were") +
                    " saved before rides had a time zone. Choose the time zone " +
                    (if (n == 1) "its start time is in \u2014 it is applied to that ride." else "their start times are in \u2014 it is applied to all of them."),
                    color = Gt.text, fontSize = 15.sp)
                Text("Time zone", color = Gt.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Text(com.grouptrack.shared.ride.GtRideTime.label(zone.value) +
                    (if (zone.value == com.grouptrack.shared.ride.GtRideTime.deviceZoneId()) " \u2014 your time zone" else "") + "  \u25BE",
                    color = Gt.text, fontSize = 15.sp,
                    modifier = Modifier.fillMaxWidth().clickable { pick.value = true }.padding(vertical = 10.dp))
                GtButton(if (n == 1) "APPLY TO THE RIDE" else "APPLY TO ALL $n RIDES", {
                    scope.launch { withContext(Dispatchers.Default) { GtStartup.rideZonesApply(zone.value) }; GtStartup.next(p) } })
            }
            if (pick.value) com.geeksville.mesh.convoy.RideZonePickerDialog(zone.value,
                onPick = { zone.value = it; pick.value = false }, onDismiss = { pick.value = false })
        }
        GtStartup.Step.RESTORE -> {   // DRAUTO-2026-12-24: the unassisted restore, no questions; CONTINUE goes on with startup
            val o = GtStartup.restoreOpened.value
            LaunchedEffect(o) { if (o != null) com.geeksville.mesh.convoy.GtImportLane.restore.value = o.title }
            val finish: () -> Unit = { scope.launch { withContext(Dispatchers.Default) { GtDrAuto.clearPending() }; GtStartup.restoreFinished(); GtStartup.next(p) } }
            StartupPanel("Restoring " + (o?.title ?: "your recovery data"), "map.backup", exit, false) {
                if (o == null || o.items.isEmpty()) { Text("Nothing was left to restore.", color = Gt.text, fontSize = 15.sp); GtButton("CONTINUE", finish) }
                else GtDrAutoRun(o, "CONTINUE", finish)
            }
        }
        GtStartup.Step.BACKGROUND -> {
            val ask = p.rememberBackgroundLocationRequest { advance() }
            StartupPanel("Location all the time", "install.permissions", exit, p.canExit) {
                Text("GroupTrack OG reports your position to your convoy while riding, even when the screen is off. " +
                    "Without \"all the time\" location, track recording stops when the screen sleeps.", color = Gt.text, fontSize = 15.sp)
                Text("You can continue without it and grant it later.", color = Gt.text, fontSize = 15.sp)
                GtButton("ALLOW ALL THE TIME", ask)
                GtButton("SKIP FOR NOW", { GtStartup.skipBackground(); advance() })
            }
        }
        GtStartup.Step.RADIO ->
            StartupPanel("Will you use a Meshtastic radio to see your group on the map?", "install.radio", exit, p.canExit) {
                Text("GroupTrack OG uses TAK messaging. Any radio used with GroupTrack OG must be set up with the new " +
                    "GroupTrack configuration.", color = Gt.text, fontSize = 14.sp)
                Text("YES", color = Gt.text, fontWeight = FontWeight.Bold)
                Text("Confirm you have the radio and it is now powered on. Then connect, select the GroupTrack default, and apply.",
                    color = Gt.text, fontSize = 14.sp)
                Text("If your tablet asks for a pairing code: 123456 is the default. If your radio has a screen and shows a " +
                    "different code, use that one.", color = Gt.text, fontSize = 12.sp)
                Text("Your user-profile callsign becomes the radio's name.", color = Gt.text, fontSize = 14.sp)
                Text("More than one radio? Repeat this for each one: connect it in GRP Awareness and apply the GroupTrack " +
                    "default to it. Change the callsign for each additional radio so it does not inherit yours.",
                    color = Gt.text, fontSize = 12.sp)
                Text("NO", color = Gt.text, fontWeight = FontWeight.Bold)
                Text("You can change this later in Settings (Group awareness).", color = Gt.text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text("You will set up your radio later. Before your first ride, use GRP Awareness to connect, select a ride, " +
                    "and apply the new configuration.", color = Gt.text, fontSize = 14.sp)
                GtButton("YES, I HAVE A RADIO", { GtStartup.radioYes(p); advance() })
                GtButton("NO, THIS TABLET ONLY", { scope.launch { withContext(Dispatchers.Default) { GtStartup.radioNo(p) }; GtStartup.next(p) } })
            }
        GtStartup.Step.HOME_STATE ->
            GtImportFrame(onClose = { GtStartup.homeStateClosed(); advance() }) {
                HomeStatePickerScreen(onNavigateBack = { GtStartup.homeStateClosed(); advance() })
            }
        GtStartup.Step.PROFILE ->
            Box(Modifier.fillMaxSize().background(GtScheme.current.value.bg), contentAlignment = Alignment.Center) {
                GtRiderProfilePanel(
                    onSaved = advance,
                    onCancel = null,   // first start: no Cancel (PROFILE-2026-09-22)
                    load = { p.profileLoad() },
                    save = { g -> p.profileSave(g) },
                    help = {
                        val chrome = LocalGtPanelChrome.current
                        androidx.compose.material3.TextButton(onClick = { chrome.openHelp("install.profile") }) {
                            Text("HELP", color = Gt.text)
                        }
                        chrome.IssueButton("install.profile", Gt.text)
                    },
                )
            }
        // DRCYCLE-2026-12-23: how often to back up (install step) and the backup panel (last step)
        GtStartup.Step.BACKUP_INTERVAL ->
            StartupPanel("How often should GroupTrack OG remind you to back up?", "install.backup", exit, p.canExit) {
                GtBackupIntervalBody("SAVE", advance)
            }
        GtStartup.Step.BACKUP_DUE ->
            StartupPanel("Time to email a backup of your GroupTrack OG data", "install.backupdue", exit, p.canExit) {
                GtBackupDueBody("SKIP") { GtStartup.backupAnswered(); advance() }
            }
        GtStartup.Step.DONE -> LaunchedEffect(Unit) { onProceed() }
    }
}

/** The startup panel: the common header on the standard panel, text only on the panel (no blue-on-blue). */
@Composable
private fun StartupPanel(title: String, helpId: String, onClose: () -> Unit, closeEnabled: Boolean,
                         content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(GtScheme.current.value.bg).padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 560.dp)
                .background(Gt.panel, RoundedCornerShape(14.dp))
                .border(1.dp, Gt.line, RoundedCornerShape(14.dp))
                .padding(14.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GtDialogHead(title, helpId, onClose, closeEnabled = closeEnabled)
            content()
        }
    }
}
