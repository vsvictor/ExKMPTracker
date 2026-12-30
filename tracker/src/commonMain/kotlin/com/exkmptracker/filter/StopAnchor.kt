package com.exkmptracker.filter

import com.exkmptracker.model.*
import kotlin.math.*

internal data class DepartureConfirmation(val speedMps: Double)

internal class StopAnchor(
    private val maxDepartureAccuracyMeters: Double = 65.0,
) {
    private var anchor: TrackEstimate? = null
    private var transitionStart: TrackEstimate? = null
    private var transitionStartedAt = 0.0
    // Keep departure detection independent of refinements to the displayed position.
    private var departureAnchor: TrackEstimate? = null
    private var began = 0.0
    private var departureSamples = 0
    private val slowDepartureCandidates = mutableListOf<LocationFix>()
    /** Survives [resetDepartureEvidence]. A fix that does not continue the pair clears it. */
    private var insideCandidate: LocationFix? = null

    val active: Boolean get() = anchor != null

    fun driftMeters(fix: LocationFix): Double? =
        anchor?.let { distanceMeters(it.latitude, it.longitude, fix.latitude, fix.longitude) }

    fun begin(estimate: TrackEstimate) {
        if (active) return
        anchor = estimate.copy(speedMps = 0.0, source = LocationSource.stationary)
        transitionStart = anchor
        transitionStartedAt = estimate.monotonicSeconds
        departureAnchor = anchor
        began = estimate.monotonicSeconds
        departureSamples = 0
        slowDepartureCandidates.clear()
        insideCandidate = null
    }

    /**
     * A parked Doppler spike or one multipath jump is not a departure. Fast fixes
     * retain the two-sample speed-and-distance gate. If speed is missing or stuck at
     * zero, a sustained, accurate position cluster or consistent movement outside
     * the hold radius can release the anchor without trusting Doppler speed.
     */
    fun confirmDeparture(fix: LocationFix): DepartureConfirmation? {
        val held = departureAnchor ?: return null
        if (fix.source == LocationSource.network) {
            insideCandidate = null
            return null
        }
        if (!fix.accuracyMeters.isFinite() || fix.accuracyMeters <= 0.0 ||
            !fix.monotonicSeconds.isFinite()
        ) {
            resetDepartureEvidence()
            insideCandidate = null
            return null
        }
        val moved = distanceMeters(held.latitude, held.longitude, fix.latitude, fix.longitude)
        val outsideHold = moved > max(RELEASE_DISTANCE_METERS, 2.5 * fix.accuracyMeters)
        if (!outsideHold) {
            val released = pairedDeparture(held, fix)
            resetDepartureEvidence()
            return released
        }
        insideCandidate = null

        if (fix.speedMps > RELEASE_SPEED_MPS && fix.hasReliableSpeed()) {
            slowDepartureCandidates.clear()
            departureSamples++
            return if (departureSamples >= DEPARTURE_SAMPLES) DepartureConfirmation(fix.speedMps) else null
        }
        departureSamples = 0
        if (fix.accuracyMeters > maxDepartureAccuracyMeters) {
            slowDepartureCandidates.clear()
            return null
        }

        val previous = slowDepartureCandidates.lastOrNull()
        if (previous != null && fix.monotonicSeconds - previous.monotonicSeconds > MAX_CANDIDATE_GAP_SECONDS) {
            slowDepartureCandidates.clear()
        }
        if (slowDepartureCandidates.lastOrNull()?.monotonicSeconds?.let {
                fix.monotonicSeconds <= it
            } == true
        ) {
            return null
        }
        slowDepartureCandidates.add(fix)
        if (slowDepartureCandidates.size > MAX_CANDIDATES) {
            slowDepartureCandidates.removeAt(0)
        }
        return corroboratedSlowDepartureSpeedMps()?.let(::DepartureConfirmation)
    }

    /**
     * Two precise steps inside the hold. The candidate is stored before
     * [resetDepartureEvidence] and is not one of the fields that reset clears.
     * A fix that does not continue the pair is not kept as the next start.
     */
    private fun pairedDeparture(anchor: TrackEstimate, fix: LocationFix): DepartureConfirmation? {
        val previous = insideCandidate
        if (!startsInsidePair(fix)) {
            insideCandidate = null
            return null
        }
        if (previous == null) {
            insideCandidate = fix
            return null
        }
        val completes = startsInsidePair(previous) &&
            previous.monotonicSeconds < fix.monotonicSeconds &&
            distanceMeters(previous.latitude, previous.longitude, fix.latitude, fix.longitude) >=
            max(8.0, 0.5 * fix.accuracyMeters) &&
            distanceMeters(anchor.latitude, anchor.longitude, fix.latitude, fix.longitude) >
            distanceMeters(anchor.latitude, anchor.longitude, previous.latitude, previous.longitude) &&
            insideTurn(anchor, previous, fix) <= REVERSAL_RADIANS
        insideCandidate = null
        return if (completes) DepartureConfirmation(fix.speedMps) else null
    }

    private fun startsInsidePair(fix: LocationFix) =
        fix.isPreciseFix() && fix.speedMps > RELEASE_SPEED_MPS && fix.hasReliableSpeed()

    private fun insideTurn(anchor: TrackEstimate, first: LocationFix, second: LocationFix) =
        abs(wrapRadians(
            course(anchor.latitude, anchor.longitude, first.latitude, first.longitude) -
                course(first.latitude, first.longitude, second.latitude, second.longitude),
        ))

    private fun course(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Double {
        val north = (toLat - fromLat) * RADIANS * EARTH_RADIUS_METERS
        val east = wrapRadians((toLon - fromLon) * RADIANS) *
            EARTH_RADIUS_METERS * cos(fromLat * RADIANS)
        return atan2(east, north)
    }

    private fun resetDepartureEvidence() {
        departureSamples = 0
        slowDepartureCandidates.clear()
    }

    private fun corroboratedSlowDepartureSpeedMps(): Double? {
        if (slowDepartureCandidates.size < MIN_SLOW_CANDIDATES) return null
        val first = slowDepartureCandidates.first()
        val last = slowDepartureCandidates.last()
        val duration = last.monotonicSeconds - first.monotonicSeconds
        if (duration < MIN_SLOW_DEPARTURE_SECONDS) return null

        val maxAccuracy = slowDepartureCandidates.maxOf(LocationFix::accuracyMeters)
        val positions = slowDepartureCandidates
        val pathMeters = positions.zipWithNext { a, b ->
            distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        }.sum()
        val netMeters = distanceMeters(first.latitude, first.longitude, last.latitude, last.longitude)
        val isConsistentMovement = netMeters >= max(MIN_PROGRESS_METERS, 1.5 * maxAccuracy) &&
            pathMeters > 0.0 && netMeters / pathMeters >= MIN_PROGRESS_RATIO
        if (isConsistentMovement) return netMeters / duration

        if (pathMeters >= MIN_CURVED_PATH_METERS &&
            pathMeters / duration >= MIN_CURVED_SPEED_MPS &&
            !isOscillating(positions)
        ) {
            return pathMeters / duration
        }

        if (positions.size < MIN_STABLE_CANDIDATES || duration < MIN_STABLE_DEPARTURE_SECONDS) return null
        val clusterRadius = max(MIN_CLUSTER_RADIUS_METERS, 2.0 * maxAccuracy)
        val stable = positions.indices.all { firstIndex ->
            (firstIndex + 1 until positions.size).all { secondIndex ->
                distanceMeters(
                    positions[firstIndex].latitude,
                    positions[firstIndex].longitude,
                    positions[secondIndex].latitude,
                    positions[secondIndex].longitude,
                ) <= clusterRadius
            }
        }
        return if (stable) 0.0 else null
    }

    private fun isOscillating(positions: List<LocationFix>): Boolean {
        var reversals = 0
        var steps = 0
        for (i in 2 until positions.size) {
            val previousStep = distanceMeters(
                positions[i - 2].latitude, positions[i - 2].longitude,
                positions[i - 1].latitude, positions[i - 1].longitude,
            )
            val currentStep = distanceMeters(
                positions[i - 1].latitude, positions[i - 1].longitude,
                positions[i].latitude, positions[i].longitude,
            )
            if (previousStep < MIN_PROGRESS_STEP_METERS || currentStep < MIN_PROGRESS_STEP_METERS) continue
            steps++
            val turn = abs(wrapRadians(
                bearing(positions[i - 2], positions[i - 1]) -
                    bearing(positions[i - 1], positions[i]),
            ))
            if (turn > REVERSAL_RADIANS) reversals++
        }
        return steps >= 1 && reversals * 2 >= steps
    }

    private fun bearing(from: LocationFix, to: LocationFix): Double {
        val north = (to.latitude - from.latitude) * RADIANS * EARTH_RADIUS_METERS
        val east = wrapRadians((to.longitude - from.longitude) * RADIANS) *
            EARTH_RADIUS_METERS * cos(from.latitude * RADIANS)
        return atan2(east, north)
    }

    fun add(estimate: TrackEstimate, now: Double = estimate.monotonicSeconds) {
        val held = anchor ?: return
        if (estimate.accuracyMeters >= held.accuracyMeters) return
        transitionStart = position(now, held)
        transitionStartedAt = now
        anchor = estimate.copy(speedMps = 0.0, source = LocationSource.stationary)
        began = now
    }

    /**
     * Uncertainty grows only while precise fixes are absent.
     * [corroboratedAt] is the time of the last precise fix; null means the anchor start.
     */
    fun estimate(now: Double, corroboratedAt: Double? = null): TrackEstimate? =
        anchor?.let {
            val since = corroboratedAt?.takeIf { time -> time.isFinite() }?.let { time -> max(began, time) } ?: began
            val growth = min(ACCURACY_GROWTH_CAP_METERS, max(0.0, now - since) * 0.1)
            val current = position(now, it)
            val remaining = distanceMeters(current.latitude, current.longitude, it.latitude, it.longitude)
            current.copy(monotonicSeconds = now, accuracyMeters = it.accuracyMeters + remaining + growth)
        }

    private fun position(now: Double, target: TrackEstimate): TrackEstimate {
        val start = transitionStart ?: return target
        val distance = distanceMeters(start.latitude, start.longitude, target.latitude, target.longitude)
        val travelled = max(0.0, now - transitionStartedAt) * TRANSITION_SPEED_MPS
        if (distance <= travelled || distance < 1e-6) return target
        val latitude = start.latitude * RADIANS
        val targetLatitude = target.latitude * RADIANS
        val longitudeDelta = wrapRadians((target.longitude - start.longitude) * RADIANS)
        val bearing = atan2(sin(longitudeDelta) * cos(targetLatitude),
            cos(latitude) * sin(targetLatitude) - sin(latitude) * cos(targetLatitude) * cos(longitudeDelta))
        val arc = travelled / EARTH_RADIUS_METERS
        val resultLatitude = asin((sin(latitude) * cos(arc) + cos(latitude) * sin(arc) * cos(bearing)).coerceIn(-1.0, 1.0))
        val longitudeOffset = atan2(sin(bearing) * sin(arc) * cos(latitude),
            cos(arc) - sin(latitude) * sin(resultLatitude))
        return target.copy(latitude = resultLatitude / RADIANS,
            longitude = wrapRadians(start.longitude * RADIANS + longitudeOffset) / RADIANS)
    }

    private companion object {
        const val RELEASE_SPEED_MPS = 1.0
        const val RELEASE_DISTANCE_METERS = 20.0
        const val DEPARTURE_SAMPLES = 2
        const val MIN_SLOW_CANDIDATES = 3
        const val MIN_STABLE_CANDIDATES = 4
        const val MAX_CANDIDATES = 20
        const val MAX_CANDIDATE_GAP_SECONDS = 10.0
        const val MIN_SLOW_DEPARTURE_SECONDS = 10.0
        const val MIN_STABLE_DEPARTURE_SECONDS = 15.0
        const val MIN_PROGRESS_METERS = 25.0
        const val MIN_PROGRESS_RATIO = 0.75
        const val MIN_CURVED_PATH_METERS = 30.0
        const val MIN_CURVED_SPEED_MPS = 1.0
        const val MIN_PROGRESS_STEP_METERS = 1.0
        const val REVERSAL_RADIANS = 2.0943951023931953
        const val MIN_CLUSTER_RADIUS_METERS = 30.0
        const val ACCURACY_GROWTH_CAP_METERS = 15.0
        const val TRANSITION_SPEED_MPS = 0.2
    }
}
