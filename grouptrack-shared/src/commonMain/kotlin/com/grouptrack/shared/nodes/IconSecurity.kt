// NODESHARE-2026-12-04: copied from Meshtastic's Security.kt by gt_nodeshare (mechanical changes only -- see the script header).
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
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.KeyOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.ui.graphics.vector.ImageVector

val MeshtasticIcons.Lock: ImageVector
    get() = Icons.Rounded.Lock
val MeshtasticIcons.LockOpen: ImageVector
    get() = Icons.Rounded.LockOpen
val MeshtasticIcons.Warning: ImageVector
    get() = Icons.Rounded.Warning
val MeshtasticIcons.KeyOff: ImageVector
    get() = Icons.Rounded.KeyOff
val MeshtasticIcons.Verified: ImageVector
    get() = Icons.Rounded.Verified
val MeshtasticIcons.Fingerprint: ImageVector
    get() = Icons.Rounded.Fingerprint
