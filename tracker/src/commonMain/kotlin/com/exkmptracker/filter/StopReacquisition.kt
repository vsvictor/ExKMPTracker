package com.exkmptracker.filter

import com.exkmptracker.model.LocationFix

internal class StopReacquisition {
    private var first: LocationFix? = null
    private var previous: LocationFix? = null
    private var count = 0

    fun observe(fix: LocationFix): Boolean {
        if (!fix.isPreciseFix()) return false
        val previous = previous
        if (previous != null) {
            if (fix.monotonicSeconds <= previous.monotonicSeconds || fix.observedAtMs <= previous.observedAtMs) {
                return false
            }
            val elapsed = fix.monotonicSeconds - previous.monotonicSeconds
            val distance = distanceMeters(previous.latitude, previous.longitude, fix.latitude, fix.longitude)
            if (elapsed > MAX_SAMPLE_GAP_SECONDS ||
                distance > MAX_SPEED_MPS * elapsed + previous.accuracyMeters + fix.accuracyMeters
            ) {
                first = null
                count = 0
            }
        }
        if (first == null) first = fix
        this.previous = fix
        count++
        return count >= REQUIRED_FIXES &&
            fix.monotonicSeconds - checkNotNull(first).monotonicSeconds >= MIN_SPAN_SECONDS
    }

    private companion object {
        const val REQUIRED_FIXES = 3
        const val MIN_SPAN_SECONDS = 2.0
        const val MAX_SAMPLE_GAP_SECONDS = 10.0
        const val MAX_SPEED_MPS = 220.0 / 3.6
    }
}
