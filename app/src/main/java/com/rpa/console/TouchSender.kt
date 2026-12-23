package com.rpa.console

import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sends a touch past RPA Console's own windows: the touch lock and the floating icon step aside
 * for it, so that it lands on what is underneath.
 */
class TouchSender(private val icon: FloatingIcon) {
    private val main = Handler(Looper.getMainLooper())

    /**
     * Sends a touch along [path], which starts at ([x], [y]), and waits until it is over. [sending]
     * is called right before it goes out. False when Android refused or cancelled it. Not on the
     * main thread.
     */
    @Throws(InterruptedException::class)
    fun send(service: TouchService, path: Path, durationMs: Long, x: Int, y: Int, sending: () -> Unit = {}): Boolean {
        val underIcon = icon.covers(x, y)
        // The touch lock catches every touch, the script's too: it steps aside for the script's touches.
        val locked = icon.touchLocked
        var lockOpened = false
        try {
            // Only when something had to step aside just now may Android not have applied it in time.
            var stepped = false
            if (locked) {
                lockOpened = true
                stepped = icon.openLock()
            }
            if (underIcon) {
                // Take the icon off screen for the touch, so it lands on what is underneath.
                val hidden = CountDownLatch(1)
                main.post {
                    icon.setAside(true)
                    icon.afterSettle { hidden.countDown() }
                }
                hidden.await(1, TimeUnit.SECONDS)
                stepped = true
            }
            val sentAt = SystemClock.uptimeMillis()
            sending()
            var ok = service.perform(path, durationMs)
            if (locked && stepped && caughtByLock(x, y, sentAt)) {
                // Android had not moved the lock aside in time and it caught the touch: send it again.
                Thread.sleep(RESEND_PAUSE_MS)
                ok = service.perform(path, durationMs)
            } else if (!locked && icon.touchLocked && caughtByLock(x, y, sentAt)) {
                // Touches were locked in the console just as this one went out: again, past the lock.
                lockOpened = true
                icon.openLock()
                ok = service.perform(path, durationMs)
            }
            return ok
        } finally {
            if (underIcon) main.post { icon.setAside(false) }
            if (lockOpened) icon.lockTouchDone()
        }
    }

    /** True when the touch lock caught a touch at ([x], [y]) since [since]: the one just sent. */
    private fun caughtByLock(x: Int, y: Int, since: Long): Boolean {
        // Let the main thread take in a touch that has just arrived.
        val seen = CountDownLatch(1)
        main.post { seen.countDown() }
        seen.await(200, TimeUnit.MILLISECONDS)
        return icon.lockCaught(x, y, since)
    }

    private companion object {
        /** Before a touch the lock caught is sent again: time for Android to finish moving it aside. */
        const val RESEND_PAUSE_MS = 40L
    }
}
