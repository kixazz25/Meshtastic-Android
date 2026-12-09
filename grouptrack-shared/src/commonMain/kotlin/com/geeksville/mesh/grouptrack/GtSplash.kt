package com.geeksville.mesh.grouptrack

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale

/**
 * SPLASHSHARE-2026-12-09 (Fred 09:13): the convoy splash -- Android's block from GroupTrackScreen (2010568de, d0ef10d4c) moved AS IS.
 * On a cold start it covers the map for 3 s while the map page loads and moves to where the rider is; then [seen] turns true
 * (the view model's hasSeenNodes) and the host shows its map. [image] is the platform's picture of the splash (Android:
 * R.drawable.grouptrack_splash; iPad: the same PNG in the bundle) -- a fact handed in at the call site, not a seam.
 */
@Composable
fun GtSplashCover(seen: MutableState<Boolean>, image: Painter) {
    LaunchedEffect(Unit) {
        val log = com.grouptrack.shared.log.gtLogger("Splash")   // SPLASHLOG-2026-12-09: the app's logger, so the console shows it
        log.i { "SPLASHLOG start -- the cover is composed, seen=" + seen.value }
        // SPLASHTIME-2026-12-09 (Fred 09:41: about 1 s on the Droid, none on the iPad): count from the first frames actually DRAWN --
        //  building the map page holds the first frame back, and a count started at composition ran out before anything showed.
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
        log.i { "SPLASHLOG drawn -- first frames shown, counting 3 s" }
        kotlinx.coroutines.delay(3000)
        log.i { "SPLASHLOG end -- 3 s up, the map is shown" }
        seen.value = true
    }
    if (!seen.value) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = image,
                contentDescription = "GroupTrack OG",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
