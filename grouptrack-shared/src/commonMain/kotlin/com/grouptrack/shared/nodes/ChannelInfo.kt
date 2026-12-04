// NODESHARE-2026-12-04: copied from Meshtastic's ChannelInfo.kt by gt_nodeshare (mechanical changes only -- see the script header).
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
package com.grouptrack.shared.nodes

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
@Suppress("MagicNumber")
fun ChannelInfo(
    channel: Int,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val icon =
        when (channel) {
            0 -> MeshtasticIcons.Counter0
            1 -> MeshtasticIcons.Counter1
            2 -> MeshtasticIcons.Counter2
            3 -> MeshtasticIcons.Counter3
            4 -> MeshtasticIcons.Counter4
            5 -> MeshtasticIcons.Counter5
            6 -> MeshtasticIcons.Counter6
            7 -> MeshtasticIcons.Counter7
            8 -> MeshtasticIcons.Counter8
            else -> MeshtasticIcons.Channel
        }

    IconInfo(
        modifier = modifier,
        icon = icon,
        contentDescription = stringResource(Res.string.channel),
        text = stringResource(Res.string.channel),
        contentColor = contentColor,
    )
}


