package com.exkmptracker.filter

import com.exkmptracker.model.LocationSource
import com.exkmptracker.model.TrackEstimate
import com.exkmptracker.model.TrackerConfig
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Records fewer points while the vehicle is slow and more while it is fast.
 *
 * [TrackerConfig.recordDistanceMeters], [TrackerConfig.recordBearingDegrees] and
 * [TrackerConfig.recordIntervalSeconds] are the gates at [REFERENCE_SPEED_MPS].
 * The scale is `reference / max(speed, 1 m/s)`, clamped to 0.4..4. Speeds of
 * 20 m/s and above share the densest schedule. Each gate is then clamped to a
 * physical range. A gps or fused fix from 0.5 m/s through 3 m/s then keeps
 * distance no wider than 40 m and the interval no wider than 30 s.
 */
class TrackThrottle(private val config: TrackerConfig = TrackerConfig()) {
    private var previous: TrackEstimate? = null

    fun shouldRecord(estimate: TrackEstimate, stationary: Boolean = false): Boolean {
        val last = previous ?: return true
        // A held stop remains one coordinate, but is recorded periodically.
        if (last.source == LocationSource.stationary && estimate.source == LocationSource.stationary) {
            return estimate.monotonicSeconds - last.monotonicSeconds >= config.stationaryIntervalSeconds
        }
        if (becameStationary(last, estimate) || sourceRecovered(last, estimate) ||
            accuracyShifted(last, estimate)) return true
        // A same-place speed glitch is jitter. A departure that actually moved is kept.
        if (parkedJitter(last, estimate)) return false
        if (stationary && displacedBeyondError(last, estimate)) return false
        if (departure(last, estimate) || speedStep(last, estimate)) return true
        if (unmatchedDrift(last, estimate)) return false
        val gates = gates(estimate.speedMps, estimate.source)
        val turned = estimate.speedMps >= turnSpeedFloor(estimate.speedMps) &&
            bearingDeltaDegrees(last.bearingDegrees, estimate.bearingDegrees) >= gates.bearingDegrees
        return distanceMeters(last.latitude, last.longitude, estimate.latitude, estimate.longitude) >=
            gates.distanceMeters || turned ||
            estimate.monotonicSeconds - last.monotonicSeconds >= gates.intervalSeconds
    }

    fun recorded(estimate: TrackEstimate) { previous = estimate }

    /** How long the bloc waits before the next ingest attempt. Empty queues do not call ingest. */
    fun flushIntervalSeconds(speedMps: Double): Double =
        (REFERENCE_FLUSH_SECONDS * scale(speedMps)).coerceIn(MIN_FLUSH_SECONDS, MAX_FLUSH_SECONDS)

    fun flushIntervalSeconds(speedMps: Double, stationary: Boolean): Double =
        if (stationary) config.stationaryIntervalSeconds else flushIntervalSeconds(speedMps)

    private fun gates(speedMps: Double, source: LocationSource): Gates {
        val factor = scale(speedMps)
        val scaled = Gates(
            distanceMeters = (config.recordDistanceMeters * factor)
                .coerceIn(MIN_DISTANCE_METERS, MAX_DISTANCE_METERS),
            bearingDegrees = (config.recordBearingDegrees * factor)
                .coerceIn(MIN_BEARING_DEGREES, MAX_BEARING_DEGREES),
            intervalSeconds = (config.recordIntervalSeconds * factor)
                .coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS),
        )
        if (!slowGnss(speedMps, source)) return scaled
        return scaled.copy(
            distanceMeters = scaled.distanceMeters.coerceIn(MIN_DISTANCE_METERS, SLOW_GNSS_DISTANCE_METERS),
            bearingDegrees = min(scaled.bearingDegrees, MAX_BEARING_DEGREES),
            intervalSeconds = scaled.intervalSeconds.coerceIn(MIN_INTERVAL_SECONDS, SLOW_GNSS_INTERVAL_SECONDS),
        )
    }

    /** Gps and fused in 0.5..3 m/s. Below 0.5 m/s, and every other source, keep the wide scale. */
    private fun slowGnss(speedMps: Double, source: LocationSource): Boolean {
        val precise = source == LocationSource.gps || source == LocationSource.fused
        return precise && speedMps.isFinite() && speedMps in SLOW_GNSS_MIN_MPS..SLOW_GNSS_MAX_MPS
    }

    private fun scale(speedMps: Double): Double {
        val speed = speedMps.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        return (REFERENCE_SPEED_MPS / max(speed, SLOW_SPEED_FLOOR_MPS)).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    private fun turnSpeedFloor(speedMps: Double) = if (speedMps < MOVING_SPEED_MPS) SLOW_TURN_SPEED_MPS else MOVING_SPEED_MPS

    /** Smallest course change in degrees. Stays exact at the gate; radian wrapping does not. */
    private fun bearingDeltaDegrees(from: Double, to: Double): Double {
        val delta = (to - from) % 360.0
        val wrapped = when {
            delta > 180.0 -> delta - 360.0
            delta <= -180.0 -> delta + 360.0
            else -> delta
        }
        return abs(wrapped)
    }

    /** A crawl that becomes real motion is sent at once, before the slow distance gate. */
    private fun departure(last: TrackEstimate, next: TrackEstimate) =
        last.speedMps in 0.0..<DEPARTURE_FROM_MPS && next.speedMps >= DEPARTURE_TO_MPS

    /** Braking or acceleration of at least 5 m/s is kept even when the car has not moved far. */
    private fun speedStep(last: TrackEstimate, next: TrackEstimate) =
        last.speedMps >= 0.0 && next.speedMps >= 0.0 && abs(next.speedMps - last.speedMps) >= SHARP_SPEED_CHANGE_MPS

    /** The first precise fix after a gap, a network fallback, or a stop replaces the held point. */
    private fun sourceRecovered(last: TrackEstimate, next: TrackEstimate): Boolean {
        val lost = last.source == LocationSource.deadReckoning || last.source == LocationSource.stationary ||
            last.source == LocationSource.network
        val precise = next.source == LocationSource.gps || next.source == LocationSource.fused
        return lost && precise
    }

    private fun becameStationary(last: TrackEstimate, next: TrackEstimate) =
        last.source != LocationSource.stationary && next.source == LocationSource.stationary

    /**
     * Both ends are slower than a real departure and the point has not left the parking blob.
     * A course change of at least this call's bearing gate, on a path of at least 8 m, is a
     * turn, so the later turn check records it. A shorter step, and a course change with no
     * move, stays noise.
     */
    private fun parkedJitter(last: TrackEstimate, next: TrackEstimate): Boolean {
        if (last.speedMps >= PARK_JITTER_SPEED_MPS || next.speedMps >= PARK_JITTER_SPEED_MPS) return false
        val moved = distanceMeters(last.latitude, last.longitude, next.latitude, next.longitude)
        if (moved >= PARK_JITTER_METERS) return false
        if (moved >= SLOW_TURN_METERS &&
            bearingDeltaDegrees(last.bearingDegrees, next.bearingDegrees) >= gates(next.speedMps, next.source).bearingDegrees
        ) return false
        return true
    }

    /** While the vehicle is confirmed stationary, a jump beyond the fix error is noise, not travel. */
    private fun displacedBeyondError(last: TrackEstimate, next: TrackEstimate) =
        distanceMeters(last.latitude, last.longitude, next.latitude, next.longitude) > next.accuracyMeters

    /**
     * Reported speed without a matching ground track is Doppler noise.
     * A heartbeat that stays on the same coordinate still passes: its length is zero.
     * A real relocation over the same interval has an implied speed near the reported one.
     */
    private fun unmatchedDrift(last: TrackEstimate, next: TrackEstimate): Boolean {
        val moved = distanceMeters(last.latitude, last.longitude, next.latitude, next.longitude)
        val dt = next.monotonicSeconds - last.monotonicSeconds
        if (moved < 1.0 || dt < 1.0) return false
        // A gap that already crosses the distance gate is missed travel, not noise.
        if (moved >= gates(next.speedMps, next.source).distanceMeters) return false
        val reported = max(last.speedMps, next.speedMps)
        return reported >= 1.0 && moved / dt < reported * 0.25
    }

    private fun accuracyShifted(last: TrackEstimate, next: TrackEstimate): Boolean {
        val worse = next.accuracyMeters - last.accuracyMeters >= ACCURACY_WORSE_METERS
        val better = last.accuracyMeters - next.accuracyMeters >= ACCURACY_BETTER_METERS &&
            next.accuracyMeters <= ACCURACY_RECOVERED_METERS
        return worse || better
    }

    private data class Gates(val distanceMeters: Double, val bearingDegrees: Double, val intervalSeconds: Double)

    private companion object {
        const val REFERENCE_SPEED_MPS = 8.0
        const val SLOW_SPEED_FLOOR_MPS = 1.0
        const val SLOW_GNSS_MIN_MPS = 0.5
        const val SLOW_GNSS_MAX_MPS = 3.0
        const val SLOW_GNSS_DISTANCE_METERS = 40.0
        const val SLOW_GNSS_INTERVAL_SECONDS = 30.0
        const val MIN_SCALE = 0.4
        const val MAX_SCALE = 4.0
        const val MIN_DISTANCE_METERS = 8.0
        const val MAX_DISTANCE_METERS = 100.0
        const val MIN_BEARING_DEGREES = 6.0
        const val MAX_BEARING_DEGREES = 30.0
        const val MIN_INTERVAL_SECONDS = 5.0
        const val MAX_INTERVAL_SECONDS = 120.0
        const val REFERENCE_FLUSH_SECONDS = 10.0
        const val MIN_FLUSH_SECONDS = 5.0
        const val MAX_FLUSH_SECONDS = 30.0
        const val MOVING_SPEED_MPS = 1.0
        const val SLOW_TURN_SPEED_MPS = 0.5
        const val DEPARTURE_FROM_MPS = 1.0
        const val DEPARTURE_TO_MPS = 2.0
        const val PARK_JITTER_SPEED_MPS = 3.0
        const val PARK_JITTER_METERS = 30.0
        const val SLOW_TURN_METERS = 8.0
        const val SHARP_SPEED_CHANGE_MPS = 5.0
        const val ACCURACY_WORSE_METERS = 40.0
        const val ACCURACY_BETTER_METERS = 25.0
        const val ACCURACY_RECOVERED_METERS = 25.0
    }
}
