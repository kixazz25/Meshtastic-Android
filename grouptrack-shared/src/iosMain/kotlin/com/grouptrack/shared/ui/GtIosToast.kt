package com.grouptrack.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay

/**
 * IOSTOASTSHOW-2026-12-02 (Fred 14:25 "our toast messages inform user of things they need to be aware of ... without those
 * messages our app flys blind"): the iPad's DELIVERY of a rider message -- Android's Toast, on the iPad's glass. Until now every
 * iPad message went only to the certification log (hidden behind LOG +), so the rider saw nothing.
 *
 * Content is not this object's business: it shows the text it is given. The log still records every message (the host calls
 * onMessage AND this). Android's LENGTH_LONG is 3.5 s; a newer message replaces the one showing.
 */
object GtIosToast {
    val text = mutableStateOf<String?>(null)
    val serial = mutableIntStateOf(0)
    fun show(m: String) {
        if (m.isBlank()) return
        text.value = m
        serial.intValue = serial.intValue + 1
    }
}

/** Drawn once by the iPad screen. A Popup, so it sits over every panel and dialog; not focusable, so it takes no taps. */
@Composable
fun GtIosToastHost() {
    val m = GtIosToast.text.value ?: return
    val n = GtIosToast.serial.intValue
    LaunchedEffect(n) {
        delay(3_500)
        if (GtIosToast.serial.intValue == n) GtIosToast.text.value = null
    }
    Popup(alignment = Alignment.BottomCenter, offset = IntOffset(0, -180), properties = PopupProperties(focusable = false)) {
        Text(
            m,
            color = Color.White,
            fontSize = 16.sp,
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 640.dp)
                .background(Color(0xE6303030), RoundedCornerShape(22.dp))
                .padding(horizontal = 18.dp, vertical = 11.dp),
        )
    }
}
