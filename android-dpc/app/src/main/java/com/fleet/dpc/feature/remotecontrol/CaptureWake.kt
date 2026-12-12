package com.fleet.dpc.feature.remotecontrol

import java.util.concurrent.locks.ReentrantLock

/**
 * Schedules [request] to run once, [delayMs] from now, coalescing repeats.
 *
 * Used to look for the screen *after* an input event has been dispatched rather
 * than at the same instant. That distinction is the whole point: an
 * accessibility gesture is applied asynchronously by the system, so sampling
 * the moment it is dispatched captures the screen as it was before the tap, and
 * that frame is then discarded as unchanged. An earlier version of this feature
 * did exactly that and had to be rolled back.
 */
class DelayedCaptureWake(
    private val wake: CaptureWake,
    private val scheduler: java.util.concurrent.ScheduledExecutorService,
) {
    private val pending = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Requests a capture after [delayMs], replacing any request that has not
     * fired yet.
     *
     * Replacing rather than adding is deliberate: a held-down key or a drag
     * would otherwise schedule a wake per event, and the screen only settles
     * once.
     */
    fun requestAfter(delayMs: Long) {
        if (pending.getAndSet(true)) return
        try {
            scheduler.schedule({
                pending.set(false)
                wake.request()
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Shutting down; the next capture happens on its own interval.
            pending.set(false)
        }
    }
}

/**
 * A one-shot "do the next step early" signal for the capture loop.
 *
 * The capture loop normally paces itself by sleeping for the current interval.
 * When something external needs a capture to happen sooner -- an input event
 * that has just changed the screen -- the loop has to stop waiting. A plain
 * `Thread.sleep` cannot be woken early without an interrupt, and interrupting the
 * capture thread would unwind it out of the sleep by throwing, which is exactly
 * the kind of control flow a pacing sleep must not have.
 *
 * So the wait is a timed wait on a lock, and a request is a signal on the same
 * lock. That gives interruptible early wake-up with no exceptions in the normal
 * path.
 *
 * Two properties matter for latency:
 *
 *  - **Coalescing.** Several requests arriving before the loop wakes up become
 *    one wake-up. A burst of pointer-move events, or a key held down, must not
 *    turn into a burst of extra captures: the loop cannot capture faster than
 *    the screenshot API allows anyway, so the extra requests would only queue
 *    work that finds nothing new.
 *
 *  - **No lost wake-ups.** [await] checks the pending state *before* sleeping,
 *    so a request that arrives between one capture finishing and the loop
 *    reaching the wait is still seen. A bare volatile flag read only after
 *    sleeping would drop it.
 *
 * Thread-safe: the capture loop calls [await], any thread may call [request].
 */
class CaptureWake {

    private val lock = ReentrantLock()
    private val signaled = lock.newCondition()

    /** True while a request is outstanding and not yet consumed by [await]. */
    private var pending = false

    /**
     * Waits up to [timeoutMs] for either a request or the timeout.
     *
     * @return true if a request was consumed, false if the timeout elapsed.
     */
    fun await(timeoutMs: Long): Boolean {
        lock.lock()
        try {
            if (pending) {
                pending = false
                return true
            }
            // Bounds the wait so a missed or spurious wake-up can never wedge the
            // capture loop: it degrades to the normal interval rather than
            // stopping entirely.
            signaled.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (pending) {
                pending = false
                return true
            }
            return false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            lock.unlock()
        }
    }

    /**
     * Requests an early capture.
     *
     * Idempotent while a request is already outstanding: the flag is set rather
     * than counted, so the loop is woken once however many times this is called.
     */
    fun request() {
        lock.lock()
        try {
            if (!pending) {
                pending = true
                signaled.signalAll()
            }
        } finally {
            lock.unlock()
        }
    }

    /** Clears any outstanding request. Used when the loop restarts. */
    fun reset() {
        lock.lock()
        try {
            pending = false
        } finally {
            lock.unlock()
        }
    }
}
