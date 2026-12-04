package com.geeksville.mesh.grouptrack

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geeksville.mesh.convoy.GtConvoyEngine
import com.geeksville.mesh.convoy.GtConvoyNode
import com.geeksville.mesh.convoy.GtConvoyStatus
import com.grouptrack.shared.text.GtFmt

/**
 * HUDSHARE-2026-12-04 (Fred 13:28-13:29: "the HUDs ... a show stopper" / "shared screens, shared code, no new seams, shared
 * launched"): THE ride HUD -- MOVED from Android's GroupTrackScreen.kt (same package, so Android's references resolve unchanged).
 * The cards read only the shared convoy state (GtConvoyEngine.ConvoyState / GtConvoyNode), which both hosts already hold.
 * [GtHudLayer] is the choice of card that was Android's inline `when (hudMode)` -- one copy, both platforms.
 */

/**
 * HUDSHARE-2026-12-04: THE HUD readout -- the gate, the backing, the colours and which card the view shows (was GroupTrackScreen.kt's
 * `if ((onRideHud || hudMode == NODE) && hudMode != HIDDEN) Box { ... when (hudMode) }`).
 * @param selectedNode the tapped cart; null = none tapped, and NODE then draws nothing (Android's `selectedNode?.let`) -- a real
 *   absence, not a shortcut (CODE RULE 1).
 * @param onView the host's own view change (Android viewModel.setHudMode; the iPad its hudView) -- the pill's tap.
 */
@Composable
fun GtHudLayer(
    view: GtHudView,
    onRide: Boolean,
    state: GtConvoyEngine.ConvoyState,
    myCartId: String,
    selectedNode: GtConvoyNode?,
    onDark: Boolean,
    defaultWhite: Boolean,
    groupOn: Boolean,
    onView: (GtHudView) -> Unit,
) {
    // HUDRIDE-2026-11-01: no readout before the ride; a tapped cart still shows. HUDHIDE-2026-11-01: View: No HUD draws nothing.
    if (!((onRide || view == GtHudView.NODE) && view != GtHudView.HIDDEN)) return
    // HUDBACK-2026-11-03 (#2): a ~70 % backing behind the readout, opposite its text colour (flips with the black-and-white button).
    // HUDSWITCH-2026-11-03 (Fred 11:15): dark by default; white text on dark, black on white.
    Box(modifier = Modifier
        .background(if (onDark == defaultWhite) Color(0xB3000000) else Color(0xB3FFFFFF), RoundedCornerShape(10.dp))
        .padding(horizontal = 8.dp, vertical = 6.dp)) {
        CompositionLocalProvider(LocalHudOnDark provides (onDark == defaultWhite)) {
            when (view) {
                GtHudView.GROUP -> GroupHud(state)
                GtHudView.MY_CART -> MyCartHud(state, myCartId)
                GtHudView.NODE -> selectedNode?.let { NodeDetailHud(it) }
                GtHudView.COLLAPSED -> CollapsedPill(state.nodes.size, state.lostCount, state.hasLost) {
                    onView(if (groupOn) GtHudView.GROUP else GtHudView.MY_CART)   // GRPMODE-2026-10-13
                }
                GtHudView.HIDDEN -> {}
            }
        }
    }
}

/** HUDSHARE-2026-12-04: the CONTACT LOST banner and its gate (was GroupTrackScreen.kt's `if (convoyState.hasLost && hudMode != COLLAPSED)`). */
@Composable
fun GtHudLostBanner(view: GtHudView, state: GtConvoyEngine.ConvoyState, modifier: Modifier) {
    if (state.hasLost && view != GtHudView.COLLAPSED) ContactLostBanner(
        lostCount = state.lostCount,
        lostNames = state.nodes.filter { it.status == GtConvoyStatus.LOST }.map { it.callsign },
        modifier = modifier,
    )
}

// ── GROUP HUD ─────────────────────────────────────────────────────────────────
// HUDSHARE-2026-12-04: the HUDINTGATE slider and the CH% block were `if (false)` since GPSPANEL-2026-09-29 (the GPS row carries
// both) -- not moved, with the parameters only they used.

@Composable
fun GroupHud(state: GtConvoyEngine.ConvoyState) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
        HudCard {
            HiVisText("GROUP", color = Color.White, fontSize = 13.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 2.sp,
                modifier = Modifier.padding(bottom = 4.dp))
            // Row 1: SPAN big
            Row(verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    HiVisText("SPAN", color = Color.White, fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                        modifier = Modifier.padding(end = 4.dp, bottom = 6.dp))
                    HiVisText(GtFmt.f(state.span_miles.toDouble(), 1),
                        color = Color.White,
                        fontSize = 36.sp, fontWeight = FontWeight.Black, lineHeight = 36.sp)
                    HiVisText(" mi", color = Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 6.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
            // Row 2: Carts · Active · Lost · Lead · Tail
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom) {
                HudStat("Carts",       "${state.nodes.size}")
                HudStat("Active", "${state.activeCount}", Color(0xFF00CC44))
                HudStat("Lost", "${state.lostCount}", Color(0xFFFF4444))
                HudStat("▲ Lead", state.lead?.callsign ?: "--", Color(0xFF1CF0A0))
                HudStat("▽ Tail", state.tail?.callsign ?: "--", Color(0xFFFF8C42))
            }
        }
    }
}

// ── MY CART HUD ───────────────────────────────────────────────────────────────

@Composable
fun MyCartHud(state: GtConvoyEngine.ConvoyState, myCartId: String) {
    val myCart = state.nodes.firstOrNull { it.isMyCart }
    HudCard {
        // Title
        HiVisText("My Cart  ★ ${myCart?.callsign ?: myCartId.takeLast(8)}", color = Color.White, fontSize = 13.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 2.sp,
            modifier = Modifier.padding(bottom = 6.dp))
        if (myCart == null) {
            HiVisText("MY CART not found", color = Color.White, fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold)
        } else {
            // Row 1: Heading · Battery · Altitude
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                HudStat("Heading", GtFmt.f(myCart.heading_deg.toDouble(), 0) + "°")
                HudStat("Battery", "${myCart.battery_pct}%")
                HudStat("Altitude", "${myCart.altitude_m} ft")
            }
            Spacer(Modifier.height(4.dp))
            // Row 2: Speed big + 2x2 grid
            Row(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 4.dp)
            ) {
                Column {
                    HiVisText("Speed", color = Color.White, fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
                    Row(verticalAlignment = Alignment.Bottom) {
                        HiVisText(GtFmt.f(myCart.speed_mph.toDouble(), 0), color = Color.White,
                            fontSize = 36.sp, fontWeight = FontWeight.Black, lineHeight = 36.sp)
                        HiVisText(" mph", color = Color.White, fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(bottom = 6.dp))
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        HudStat("↑↑ To Lead", GtFmt.f(myCart.milesToLead.toDouble(), 1) + " mi")
                        HudStat("↓↓ To Tail", GtFmt.f(myCart.milesToTail.toDouble(), 1) + " mi")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        HudStat("↑ Gap Ahead", GtFmt.f(myCart.feetToNodeAhead.toDouble(), 0) + " ft")
                        HudStat("↓ Gap Behind", GtFmt.f(myCart.feetToNodeBehind.toDouble(), 0) + " ft")
                    }
                }
            }
        }
    }
}

// ── NODE DETAIL HUD ───────────────────────────────────────────────────────────

@Composable
fun NodeDetailHud(node: GtConvoyNode) {
    HudCard {
        // Title — cart callsign
        HiVisText(node.callsign, color = Color.White, fontSize = 13.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 2.sp,
            modifier = Modifier.padding(bottom = 6.dp))
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            HudStat("STATUS", node.status.name,
                when (node.status) {
                    GtConvoyStatus.LOST        -> Color(0xFFF44336)
                    GtConvoyStatus.SIGNAL_DROP -> Color(0xFFFFFF00)
                    GtConvoyStatus.ACTIVE      -> Color(0xFF00CC44)
                })
            HudStat("SPD", GtFmt.f(node.speed_mph.toDouble(), 0) + " mph")
            HudStat("BAT", "${node.battery_pct}%")
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            HudStat("POS", "#${node.convoyPosition}")
            HudStat("HDG", GtFmt.f(node.heading_deg.toDouble(), 0) + "°")
            HudStat("ALT", "${node.altitude_m} ft")   // DISPLAYFIX-2026-10-15: the value is feet (altitude_m is misnamed); the label said m
            HudStat("GAP", node.reportGap)   // PANELGAP-2026-10-15 (Fred 14:36): time between the last two reports (was SEEN, drawn-time age)
        }
        Spacer(Modifier.height(8.dp))
        // CARTACTIVE-2026-09-30 (Fred): SET AS LEAD and REMOVE FROM RIDE removed -- the lead comes from the roles, and a
        // cart is removed or reactivated in SELECT CART (REMOVE FROM RIDE never stuck: the next tick put the cart back).
    }
}

// ── COLLAPSED PILL ────────────────────────────────────────────────────────────

@Composable
fun CollapsedPill(
    totalNodes: Int,
    lostCount: Int,
    hasLost: Boolean,
    onExpand: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "pill_blink")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 1f, targetValue = if (hasLost) 0.3f else 1f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
        label = "blink"
    )
    Surface(
        modifier = Modifier
            .padding(bottom = 16.dp)
            .clickable { onExpand() },
        shape = RoundedCornerShape(20.dp),
        color = Color(0xFF1E252F),
        shadowElevation = 8.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("$totalNodes UNITS", color = Color(0xFFE8EEF5), fontSize = 13.sp,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            if (lostCount > 0) {
                Spacer(Modifier.width(12.dp))
                Text("$lostCount LOST", color = Color(0xFFF44336), fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                    modifier = Modifier.alpha(alpha))
            }
        }
    }
}

// ── CONTACT LOST BANNER ───────────────────────────────────────────────────────

@Composable
fun ContactLostBanner(lostCount: Int, lostNames: List<String> = emptyList(), modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition(label = "banner_blink")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 1f, targetValue = 0.2f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
        label = "blink"
    )
    val nameStr = if (lostNames.isNotEmpty()) lostNames.joinToString(", ") else ""
    Surface(
        modifier = modifier.padding(top = 8.dp).alpha(alpha),
        shape = RoundedCornerShape(6.dp),
        color = Color(0xFFF44336)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(
                text = "CONTACT LOST  $lostCount NODE${if (lostCount > 1) "S" else ""}",
                color = Color.White,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold
            )
            if (nameStr.isNotEmpty()) {
                Text(
                    text = nameStr,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

// ── SHARED COMPOSABLES ────────────────────────────────────────────────────────

@Composable
fun HudCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .wrapContentWidth()
            .padding(start = 0.dp, bottom = 12.dp),
        content = content
    )
}

@Composable
fun HudStat(label: String, value: String, valueColor: Color = Color.White) {   // HUDTEXT-2026-09-29: default white
    Column(horizontalAlignment = Alignment.Start) {
        HiVisText(label, color = Color.White, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
        HiVisText(value, color = valueColor, fontSize = 16.sp,
            fontWeight = FontWeight.Black)
    }
}

// HUDSHARE-2026-12-04: moved verbatim from GroupTrackScreen.kt.
// === HUDTEXT-2026-09-29 (Fred): OUTDOOR LEGIBILITY -- the shared high-visibility text ===
// The fill drawn over a CRISP DARK STROKE -- no blur (the white 6-10 px blurred glow read as haze over SAT imagery).
// Readable over SAT (the light fill) and over TOPO / TOPO+ (the dark edge). Same parameters as Text. No colour given ->
// the surrounding content colour, as Text does. Nullable parameters mirror Text's own API (null = inherit) -- CODE RULE 1.
// HUDEDGE-2026-09-29 (Fred): the edge SCALES WITH THE TEXT -- a fixed 6 px flooded the small letters. Tune outdoors, here only.
const val HIVIS_EDGE_RATIO = 0.06f    // edge = 6% of the font size in pixels
const val HIVIS_EDGE_MIN_PX = 1.5f    // never thinner than this
// HUDSCHEME-2026-09-29 (Fred): NO edge -- plain text, white on the dark map (SAT), dark on the light maps (TOPO / TOPO+).
const val HIVIS_EDGE_ON = false       // the outline, kept for the field: set true to bring it back
/** HUDSCHEME-2026-09-29: true when the HUD sits over a DARK map (SAT). Provided around the HUD strip by the ride map. */
val LocalHudOnDark = androidx.compose.runtime.compositionLocalOf { true }

@Composable
fun HiVisText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    fontStyle: androidx.compose.ui.text.font.FontStyle? = null,
    fontWeight: androidx.compose.ui.text.font.FontWeight? = null,
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
    letterSpacing: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    textAlign: androidx.compose.ui.text.style.TextAlign? = null,
    lineHeight: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    overflow: androidx.compose.ui.text.style.TextOverflow = androidx.compose.ui.text.style.TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    edgeColor: Color = Color(0xFF111111),
) {
    val onDark = LocalHudOnDark.current   // HUDSCHEME-2026-09-29
    val fill = when {
        color == Color.Unspecified -> androidx.compose.material3.LocalContentColor.current
        color == Color.White && !onDark -> Color(0xFF111111)   // labels: dark on the light maps
        else -> color                                           // colours unchanged
    }
    val sizePx = with(androidx.compose.ui.platform.LocalDensity.current) {
        (if (fontSize.isSp) fontSize else 14.sp).toPx()
    }
    val edgePx = maxOf(HIVIS_EDGE_MIN_PX, sizePx * HIVIS_EDGE_RATIO)   // HUDEDGE-2026-09-29
    Box(modifier) {
        if (HIVIS_EDGE_ON) androidx.compose.material3.Text(text, color = edgeColor, fontSize = fontSize, fontStyle = fontStyle,
            fontWeight = fontWeight, fontFamily = fontFamily, letterSpacing = letterSpacing, textAlign = textAlign,
            lineHeight = lineHeight, overflow = overflow, softWrap = softWrap, maxLines = maxLines,
            style = androidx.compose.ui.text.TextStyle(drawStyle = androidx.compose.ui.graphics.drawscope.Stroke(
                width = edgePx, join = androidx.compose.ui.graphics.StrokeJoin.Round)))
        androidx.compose.material3.Text(text, color = fill, fontSize = fontSize, fontStyle = fontStyle,
            fontWeight = fontWeight, fontFamily = fontFamily, letterSpacing = letterSpacing, textAlign = textAlign,
            lineHeight = lineHeight, overflow = overflow, softWrap = softWrap, maxLines = maxLines)
    }
}
