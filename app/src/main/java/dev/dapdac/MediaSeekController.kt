package dev.dapdac

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import kotlin.math.roundToInt

object SeekCurve {
    fun stepForElapsed(elapsedHoldMs: Long): Int {
        val base = Bus.seekStepSec.coerceIn(1, 30)
        if (!Bus.seekExponential) return base
        val mult = when {
            elapsedHoldMs < 700L -> 1.0f
            elapsedHoldMs < 1400L -> 1.5f
            elapsedHoldMs < 2300L -> 2.5f
            elapsedHoldMs < 3400L -> 4.0f
            elapsedHoldMs < 4800L -> 6.0f
            else -> 10.0f
        }
        return (base * mult).roundToInt().coerceIn(1, 60)
    }

    fun formatStepStatus(forward: Boolean, stepSec: Int): String {
        val sign = if (forward) "+" else "−"
        val expTag = if (Bus.seekExponential) " (exp)" else ""
        return "Seek $sign${stepSec}s$expTag"
    }
}

class HoldSeekTicker(
    private val onTick: (forward: Boolean, stepSec: Int) -> Unit,
    private val onEnd: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var forward = true
    private var holdStartMs = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            val elapsed = (SystemClock.elapsedRealtime() - holdStartMs).coerceAtLeast(0L)
            val step = SeekCurve.stepForElapsed(elapsed)
            onTick(forward, step)
            val interval = Bus.seekRepeatMs.toLong().coerceIn(50L, 1500L)
            handler.postDelayed(this, interval)
        }
    }

    fun start(isForward: Boolean) {
        handler.removeCallbacks(tickRunnable)
        forward = isForward
        active = true
        holdStartMs = SystemClock.elapsedRealtime()
        tickRunnable.run()
    }

    fun stop(sendEnd: Boolean = true) {
        val wasActive = active
        active = false
        handler.removeCallbacks(tickRunnable)
        if (wasActive && sendEnd) {
            onEnd()
        }
    }

    fun isRunning(): Boolean = active
}

/**
 * Unified tap-vs-hold router for hardware NEXT/PREV and FAST_FORWARD/REWIND buttons.
 * Ensures short taps skip tracks while holding (>= 380 ms) repeats seek commands
 * at [Bus.seekRepeatMs] with Fixed or Exponential step sizing until key release.
 */
class HardwareMediaKeyRouter(
    private val onSkip: (forward: Boolean) -> Unit,
    private val onSeekStep: (forward: Boolean, stepSec: Int) -> Unit,
    private val onSeekEnd: () -> Unit
) {
    companion object {
        private const val LONG_PRESS_THRESHOLD_MS = 380L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = HoldSeekTicker(onTick = onSeekStep, onEnd = onSeekEnd)
    private var pendingKeyCode: Int = 0
    private var pendingForward: Boolean = true
    private var holdActivated: Boolean = false

    private val holdTrigger = Runnable {
        if (pendingKeyCode != 0 && !holdActivated) {
            holdActivated = true
            ticker.start(pendingForward)
        }
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isNextPrev = code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS
        val isFfRw = code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || code == KeyEvent.KEYCODE_MEDIA_REWIND
        if (!isNextPrev && !isFfRw) return false

        val forward = code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (isFfRw) {
                    if (event.repeatCount == 0 && (!ticker.isRunning() || pendingKeyCode != code)) {
                        cancelPending()
                        pendingKeyCode = code
                        pendingForward = forward
                        holdActivated = true
                        ticker.start(forward)
                    }
                    return true
                }

                // NEXT / PREVIOUS: defer skip until ACTION_UP or enter hold-seek after 380ms
                if (event.repeatCount == 0 && pendingKeyCode != code) {
                    cancelPending()
                    pendingKeyCode = code
                    pendingForward = forward
                    holdActivated = false
                    if ((event.flags and KeyEvent.FLAG_LONG_PRESS) != 0) {
                        holdActivated = true
                        ticker.start(forward)
                    } else {
                        handler.postDelayed(holdTrigger, LONG_PRESS_THRESHOLD_MS)
                    }
                } else if (!holdActivated &&
                    ((event.flags and KeyEvent.FLAG_LONG_PRESS) != 0 || event.repeatCount > 0)
                ) {
                    handler.removeCallbacks(holdTrigger)
                    holdActivated = true
                    ticker.start(pendingForward)
                }
                return true
            }

            KeyEvent.ACTION_UP -> {
                if (pendingKeyCode == code) {
                    handler.removeCallbacks(holdTrigger)
                    val wasHold = holdActivated
                    val dir = pendingForward
                    pendingKeyCode = 0
                    holdActivated = false
                    if (wasHold) {
                        ticker.stop(sendEnd = true)
                    } else if (isNextPrev) {
                        onSkip(dir)
                    }
                    return true
                }
                if (ticker.isRunning()) {
                    ticker.stop(sendEnd = true)
                    return true
                }
                return true
            }

            else -> return true
        }
    }

    fun cancelPending() {
        handler.removeCallbacks(holdTrigger)
        pendingKeyCode = 0
        holdActivated = false
        ticker.stop(sendEnd = false)
    }
}
