package com.fleet.dpc.feature.remotecontrol

/**
 * Decides whether a freshly captured frame is worth sending, and remembers what
 * has already been sent.
 *
 * The invariant this exists to hold:
 *
 * > A screen is only remembered as sent **after** it has actually been encoded
 * > and handed to the sender.
 *
 * Getting that backwards is a deadlock that looks like a broken feature. The
 * capture loop computes a fingerprint, decides "this screen is new", records it,
 * and only then encodes. If the encode fails, the placeholder goes out and the
 * screen has still been marked as seen -- so the next capture of that same
 * unchanged screen is discarded as a duplicate, and so is every one after it.
 * Nothing is sent until the screen content *changes*, at which point the
 * fingerprint finally differs and a frame appears.
 *
 * That is precisely the reported symptom: a live session showing "no screen from
 * the device", on a device that is unlocked and perfectly capturable, where the
 * picture suddenly appears the moment something is pressed. The capture path was
 * never broken; it was refusing to send the same frame twice, including the
 * once it had never sent at all.
 *
 * Not thread-safe: the capture loop owns it and is single threaded.
 */
class FrameChangeGate {

    private var lastSent: IntArray? = null

    /** The last fingerprint actually sent, or null if nothing has been sent yet. */
    val lastSentFingerprint: IntArray?
        get() = lastSent

    /**
     * Whether [fingerprint] differs from the last one successfully sent.
     *
     * True for the very first frame, and after any screen change. False means
     * the caller must not send, because this exact screen is already on screen.
     */
    fun shouldSend(fingerprint: IntArray): Boolean {
        val previous = lastSent
        return previous == null || !FrameFingerprint.equals(previous, fingerprint)
    }

    /**
     * Records that [fingerprint] has been encoded and handed off.
     *
     * Called only on the success path. Calling it when nothing was sent is the
     * bug this class prevents, so it is deliberately a separate step from
     * [shouldSend] rather than something the decision does for you.
     */
    fun markSent(fingerprint: IntArray) {
        lastSent = fingerprint
    }

    /**
     * Forgets what was sent, so the next capture is sent regardless.
     *
     * Used when the session state changes under the device -- after a keyguard
     * dismissal, or a restart -- where the screen on the viewer is stale even if
     * the fingerprint happens to match.
     */
    fun reset() {
        lastSent = null
    }
}
