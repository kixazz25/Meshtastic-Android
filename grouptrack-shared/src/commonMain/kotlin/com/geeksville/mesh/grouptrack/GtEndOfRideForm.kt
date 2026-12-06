package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grouptrack.shared.ride.GtRideStore

/**
 * ENDOFRIDE-2026-11-22 (2.8b, B3) -- the END-OF-RIDE FORM, shared.
 *
 * TRANSCRIBED from Android's ConvoyEndOfRideForm.kt (CHECKIN-2026-09-27), which has NO platform
 * imports at all -- it is pure Compose over our own types, so this is a move, not a rewrite.
 * Android's own description, kept because it is the contract:
 *  - A ride: the track is NAMED AFTER THE RIDE -- fixed, not editable (the server names a ride's
 *    track after the ride and keeps ONE track per ride, the first shared to arrive). PUBLIC ride:
 *    rating, difficulty, recommend (required), notes (optional), "Share this ride's track with the
 *    community?" Yes/No (REQUIRED, no default). PRIVATE ride: no survey, no sharing.
 *  - No scheduled ride: the rider names the track; no survey, no sharing.
 *  - SAVE only when everything required is done. Non-cancelable; DELETE keeps the old confirmation.
 *
 * ⚠ THE CALLER OWNS THE SAVE, and on the iPad it is ASYNCHRONOUS. [stated] Fred 11-22 09:43: "this
 * save takes time and the delay is disconcerting ... can the save be launched and confirmed after
 * the screen to save is closed." So [onSave] must return immediately: close this form, report that
 * the save started, do the work off the main thread, and confirm afterwards. This composable does
 * not know or care which the caller does -- it just hands over the survey and the name.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GtEndOfRideForm(
    name: String,
    onNameChange: (String) -> Unit,
    /** CODE RULE 1: null = no check-in (e.g. after a restart) -- then the rider names the track. */
    checkIn: GtRideStore.CheckIn?,
    /** null = no survey (a private ride, or no scheduled ride). */
    onSave: (GtRideStore.RideSurveyInput?) -> Unit,
    onDelete: () -> Unit,
) {
    val rideId = checkIn?.rideId
    val rideName = checkIn?.rideName
    LaunchedEffect(rideId) { if (rideId != null && rideName != null) onNameChange(rideName) }
    // ENDNAMEFIELD-2026-12-06: the name field keeps its OWN text and cursor (the iPad's text field lost the cursor on the String round trip, so
    // letters went in backwards). It still reports every change; an outside change (the ride's name) is taken with the cursor at the end.
    var nameField by remember { mutableStateOf(TextFieldValue(name, TextRange(name.length))) }
    val nameShown = if (nameField.text == name) nameField else TextFieldValue(name, TextRange(name.length))
    // ENDWARN-2026-11-22: ONE SOURCE for "does the survey apply", so neither the safe call nor the
    // re-test at the SAVE button is redundant. Android writes the predicate twice -- once here and
    // once as `survey && rideId != null` at the button, the second time only to smart-cast rideId --
    // and K2 flags both in commonMain. Same logic, same result; a non-null id instead of two tests.
    val surveyRideId = checkIn?.let { if (it.rideId != null && it.isPublic) it.rideId else null }
    val survey = surveyRideId != null
    var rating by remember { mutableStateOf(0) }
    var difficulty by remember { mutableStateOf("") }
    var recommend by remember { mutableStateOf<Boolean?>(null) }   // CODE RULE 1: null = not answered yet
    var notes by remember { mutableStateOf("") }
    var share by remember { mutableStateOf<Boolean?>(null) }       // CODE RULE 1: null = not answered yet (required)
    val surveyDone = !survey || (rating in 1..5 && difficulty.isNotEmpty() && recommend != null && share != null)
    val canSave = surveyDone && name.isNotBlank()
    val dim = Gt.dim

    AlertDialog(
        onDismissRequest = { },   // non-cancelable, as Android
        containerColor = Gt.panel,
        titleContentColor = Gt.text,
        textContentColor = Gt.text,
        title = { Text("Save your ride") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (rideId != null) {
                    Text("Ride: " + (rideName ?: ""), fontWeight = FontWeight.Bold)
                    if (!survey) Text(
                        "A private ride: no survey and no sharing \u2014 your track stays on this tablet.",
                        color = dim, fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                if (survey) {
                    Text("How was it?", fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        (1..5).forEach { n ->
                            TextButton(onClick = { rating = n }) {
                                Text(
                                    if (n <= rating) "\u2605" else "\u2606", fontSize = 26.sp,
                                    color = if (n <= rating) Gt.warn else dim,
                                )
                            }
                        }
                    }
                    Text("Difficulty", color = dim, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("easy" to "Easy", "moderate" to "Moderate", "hard" to "Hard").forEach { (v, l) ->
                            FilterChip(selected = difficulty == v, onClick = { difficulty = v }, label = { Text(l) })
                        }
                    }
                    Text("Would you recommend it?", color = dim, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = recommend == true, onClick = { recommend = true }, label = { Text("Yes") })
                        FilterChip(selected = recommend == false, onClick = { recommend = false }, label = { Text("No") })
                    }
                    OutlinedTextField(
                        value = notes, onValueChange = { notes = it }, modifier = Modifier.fillMaxWidth(),
                        label = { Text("Notes (optional)") }, minLines = 2,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Share this ride's track with the community?", fontWeight = FontWeight.Bold)
                    Text("Your track helps map the trails. Only you decide.", color = dim, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = share == true, onClick = { share = true }, label = { Text("Yes, share it") })
                        FilterChip(selected = share == false, onClick = { share = false }, label = { Text("No, keep it") })
                    }
                    Spacer(Modifier.height(10.dp))
                }
                OutlinedTextField(
                    value = nameShown, onValueChange = { v -> if (rideId == null) { nameField = v; onNameChange(v.text) } },   // ENDNAMEFIELD-2026-12-06
                    readOnly = rideId != null, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (rideId != null) "Track name (the ride's name)" else "Track name") },
                )
                if (!canSave) {
                    val missing = buildList {
                        if (survey && rating !in 1..5) add("a rating")
                        if (survey && difficulty.isEmpty()) add("the difficulty")
                        if (survey && recommend == null) add("recommend yes or no")
                        if (survey && share == null) add("share yes or no")
                        if (name.isBlank()) add("a track name")
                    }
                    Text(
                        "To save: " + missing.joinToString(", "), color = dim, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = {
                    onSave(
                        if (surveyRideId != null) GtRideStore.RideSurveyInput(
                            rideId = surveyRideId, rating = rating, difficulty = difficulty,
                            recommend = recommend == true, notes = notes.trim(), shareTrack = share == true,
                        ) else null,
                    )
                },
            ) { Text("SAVE") }
        },
        dismissButton = { TextButton(onClick = onDelete) { Text("DELETE") } },
    )
}
