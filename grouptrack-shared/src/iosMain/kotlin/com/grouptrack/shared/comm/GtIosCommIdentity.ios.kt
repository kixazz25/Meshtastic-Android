package com.grouptrack.shared.comm

import com.grouptrack.comm.CommIdentity
import com.grouptrack.comm.DeviceInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.meshtastic.proto.NodeInfo

/**
 * BOARDB2A-2026-12-03 (Fred 18:48 "group awareness is on and radio is connected, the cart name is incorrect") --
 * the iPad's CommIdentity: THIS RADIO. The contract already exists (GroupTrackComm.kt, COMMIDENT-2026-10-09) and Android's
 * MeshCommIdentity implements it; GtIosCommLink.radioClient()'s own comment names this as its next sibling. Not a new service.
 *
 * Source: the Meshtastic SDK's own record of the connected radio, RadioClient.ownNode (populated after the handshake).
 * Nothing new is asked of the radio.
 *   id   = the node number as text (decimal) -- the SAME form MeshCommIdentity gives (my.myNodeNum.toString())
 *   name = the radio's long name; "" until its own user record arrives (as MeshCommIdentity)
 *   model / firmware / deviceId = null: CODE RULE 1 -- "not reported by this transport" (the contract's own meaning);
 *        Android reads them from MyNodeInfo, which ownNode does not carry. Nothing on the iPad reads them yet.
 * CODE RULE 1: null = no radio connected, or the SDK has no record of it yet (the contract's own meaning).
 */
class GtIosCommIdentity(private val link: GtIosCommLink) : CommIdentity {

    private fun toDevice(n: NodeInfo?): DeviceInfo? = n?.let {
        DeviceInfo(id = it.num.toString(), name = it.user?.long_name.orEmpty(), model = null, firmware = null, deviceId = null)
    }

    /** The latest value now, for the board's host (called on every fix, synchronously). */
    fun current(): DeviceInfo? = toDevice(link.radioClient()?.ownNode?.value)

    /** A new client arrives with each connect (GtIosCommLink.health changes) -> follow that client's ownNode. */
    @OptIn(ExperimentalCoroutinesApi::class)
    override val device: Flow<DeviceInfo?> =
        link.health.flatMapLatest { _ -> link.radioClient()?.ownNode?.map { toDevice(it) } ?: flowOf(null) }
            .distinctUntilChanged()

    override suspend fun myDevice(): DeviceInfo? = current()
}
