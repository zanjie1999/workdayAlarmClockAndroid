package com.zyyme.workdayalarmclock.clockface

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Four independently tilted figures, sharing one time base when several carry at once. */
internal class DynamicDigitRoll {
    class Slot {
        var number = -1
            private set
        var previous = -1
            private set
        var angle = 0f
            private set
        var previousAngle = 0f
            private set
        val changed get() = previous != number

        fun update(next: Int) {
            previous = number
            previousAngle = angle
            if (number == next) return
            number = next
            // Sample once on entry, never on redraw or a neighbouring digit's carry.
            val tilt = 1f + Random.nextFloat() * 3.5f
            angle = if (Random.nextBoolean()) tilt else -tilt
        }
    }

    val slots = Array(4) { Slot() }
    private var start = -1L

    fun setTime(hour: Int, minute: Int, now: Long, animate: Boolean) {
        start = if (animate && slots[0].number >= 0) now else -1L
        slots[0].update(hour / 10)
        slots[1].update(hour % 10)
        slots[2].update(minute / 10)
        slots[3].update(minute % 10)
    }

    fun isMoving(now: Long) = start >= 0L && now - start < DURATION

    /** Settle the horizontal reflow at the first landing, without the vertical rebound. */
    fun layoutProgress(now: Long): Float {
        if (!isMoving(now)) return 1f
        val t = ((now - start) / 500f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Incoming baseline: cross home at ~500 ms, peak at 720 ms, then settle without a second bounce. */
    fun offset(now: Long, stacked: Boolean): Float {
        if (!isMoving(now)) return 0f
        val elapsed = (now - start).coerceAtLeast(0L)
        val t = minOf(elapsed, PEAK) / 1000.0
        val omega = PI * 1000 / PEAK
        // More damping keeps the portrait rebound clear of the seam between the two rows.
        val damping = if (stacked) 5.2 else 2.95
        val remaining = exp(-damping * t) * (cos(omega * t) + damping / omega * sin(omega * t))
        val u = (elapsed - PEAK).coerceAtLeast(0L).toFloat() / (DURATION - PEAK)
        val settle = 1f - u * u * (3f - 2f * u)
        return TRAVEL * remaining.toFloat() * settle
    }

    companion object {
        const val TRAVEL = 494f
        private const val PEAK = 720L
        private const val DURATION = 1340L
    }
}
