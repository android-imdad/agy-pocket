package io.github.androidimdad.agypocket.net

/**
 * Tracks the event position for one Mac: the daemon `epoch` and the highest `seq`
 * handled in it (the value sent as `ack`).
 *
 * Events with a `seq` at or below [ack] were already handled in this epoch and are
 * dropped. A `welcome` with a different epoch means the daemon restarted: the cursor
 * resets to 0, and the caller discards its cached session list.
 */
class EventCursor(epoch: String?, ack: Long) {
    var epoch: String? = epoch
        private set

    var ack: Long = ack.coerceAtLeast(0)
        private set

    /**
     * Applies a `welcome`.
     *
     * @return true if the epoch changed (ack reset to 0).
     */
    fun onWelcome(newEpoch: String, lastSeq: Long): Boolean {
        if (newEpoch != epoch) {
            epoch = newEpoch
            ack = 0
            return true
        }
        // Same epoch: seq never goes backwards, so an ack above last_seq can only come
        // from local corruption. Clamp it so later events are not all dropped.
        if (ack > lastSeq) ack = lastSeq.coerceAtLeast(0)
        return false
    }

    /**
     * Returns true when [seq] is new in this epoch and should be handled; advances [ack].
     * Returns false for a duplicate (already seen) event.
     */
    fun accept(seq: Long): Boolean {
        if (seq <= ack) return false
        ack = seq
        return true
    }
}
