package io.github.androidimdad.agypocket.chat

import io.github.androidimdad.agypocket.protocol.FEATURE_CHAT

/** Whether a Mac sends the chat view, from the `features` of its `welcome`. */
enum class ChatSupport {
    /** No `welcome` from this Mac yet: wait rather than guess. */
    UNKNOWN,

    /** The daemon lists `chat`. */
    YES,

    /** A daemon from before M4 (v0.1.0): screens only. */
    NO,
    ;

    companion object {
        /** [features] from the Mac's last `welcome`, or null before the first one. */
        fun of(features: Collection<String>?): ChatSupport = when {
            features == null -> UNKNOWN
            FEATURE_CHAT in features -> YES
            else -> NO
        }
    }
}
