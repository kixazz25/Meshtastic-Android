// NODESHARE-2026-12-04: the NODES screens -- GroupTrack's plain frames around Meshtastic's own panels (NodeItem, NodeDetailsSection).
// Fred 12:06: "the initial nodes panel and then the details panel framed. nothing below actions." Display only (Fred 12:09).
package com.grouptrack.shared.nodes

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/** NODESHARE-2026-12-04: the NODES switch, callable from anywhere (as CartPickerLauncher). */
object NodesLauncher {
    val showing = mutableStateOf(false)
    fun open() { showing.value = true }
    fun close() { showing.value = false }
}

/**
 * The NODES list (Meshtastic's row, NodeItem) and, on a tap, the Details frame (NodeDetailsSection only).
 * The host hands over: [load] -- the comm service's ACTIVE-TODAY nodes (activeNodes(gtTodayStartMs())); [myNum] -- this radio
 * (CODE RULE 1: null = no radio connected); [connected] -- the link (Meshtastic's own-node badge); [onClose].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GtNodesScreen(load: () -> List<com.grouptrack.comm.CommNode>, myNum: Int?, connected: Boolean, onClose: () -> Unit) {
    var nodes by remember { mutableStateOf(load().map { it.toNode() }) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(3_000L); nodes = load().map { it.toNode() } } }
    var detailNum by remember { mutableStateOf<Int?>(null) }   // CODE RULE 1: null = the list is showing
    val ourNode = nodes.firstOrNull { it.num == myNum }
    val sorted = nodes.sortedWith(compareByDescending<Node> { it.num == myNum }.thenByDescending { it.lastHeard })
    Surface(modifier = Modifier.fillMaxSize().zIndex(6f), color = MaterialTheme.colorScheme.background) {
        val detail = detailNum?.let { n -> nodes.firstOrNull { it.num == n } }
        if (detail == null) {
            Column(Modifier.fillMaxSize()) {
                TopAppBar(
                    title = {
                        Column {
                            Text(stringResource(Res.string.nodes))
                            Text("active today: " + nodes.size, style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) } },
                )
                LazyColumn(Modifier.fillMaxSize()) {
                    items(sorted, key = { it.num }) { node ->
                        Box(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                            NodeItem(
                                thisNode = ourNode,
                                thatNode = node,
                                distanceUnits = DisplayUnits.IMPERIAL.value,
                                tempInFahrenheit = true,
                                onClick = { detailNum = node.num },
                                onLongClick = null,
                                connectionState = if (connected) ConnectionState.Connected else ConnectionState.Disconnected,
                            )
                        }
                    }
                    item { Spacer(modifier = Modifier.height(88.dp)) }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                TopAppBar(
                    title = { Text(stringResource(Res.string.details)) },
                    navigationIcon = { IconButton(onClick = { detailNum = null }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) } },
                )
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    item { NodeDetailsSection(detail) }   // nothing below Actions (Fred 12:06)
                }
            }
        }
    }
}
