// NODESHARE-2026-12-04: copied from Meshtastic's Hardware.kt by gt_nodeshare (mechanical changes only -- see the script header).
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

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.ui.graphics.vector.ImageVector

val MeshtasticIcons.Bluetooth: ImageVector
    get() = Icons.Rounded.Bluetooth
val MeshtasticIcons.Usb: ImageVector
    get() = Icons.Rounded.Usb
val MeshtasticIcons.Wifi: ImageVector
    get() = Icons.Rounded.Wifi
