package com.grouptrack.shared.comm

/**
 * NODESVC-2026-12-04 (Fred 11:50 "mismatch on public keys and public key are important troubleshooting tools"; 11:52 "real-time
 * advisory is fine") -- Meshtastic's key-mismatch rule (NodeInfoDao.resolvePublicKey), per SESSION, shared by both platforms:
 *   a valid 32-byte key DIFFERENT from the one held  -> MISMATCH (the held key is dropped -- Meshtastic's all-zeros marker)
 *   a valid key when none is held (new, or after a mismatch) -> held, mismatch cleared (Meshtastic's "recovery from Error state")
 *   the same key, or no key                          -> unchanged
 * [received] is called where a node update is actually RECEIVED (each platform's HEARDBOARD collector), never on a stored copy.
 */
class GtNodeKeys {
    private val held = HashMap<Int, ByteArray>()
    private val mismatched = HashSet<Int>()
    fun received(num: Int, key: ByteArray?) {
        if (key == null || key.size != 32 || key.all { it == 0.toByte() }) return
        val h = held[num]
        if (h != null && !h.contentEquals(key)) { mismatched.add(num); held.remove(num) }
        else { held[num] = key; mismatched.remove(num) }
    }
    fun mismatch(num: Int): Boolean = num in mismatched
}
