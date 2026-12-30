package com.exkmptracker.filter

import com.exkmptracker.model.LocationFix
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max

/**
 * Separates parked GNSS noise from slow travel.
 * An unconfirmed position cloud pins the published coordinate at the window origin.
 * A straight or curving ground track is left to the filter, so real motion
 * keeps its accuracy. The filter itself is always updated by the bloc.
 */
internal class ParkedMotion {
    private data class Sample(
        val time: Double,
        val latitude: Double,
        val longitude: Double,
        val speed: Double,
        val reliableSpeed: Boolean,
        val accuracy: Double,
    )

    private val samples = ArrayDeque<Sample>()
    private var departureSamples = 0
    /** Two precise steps inside the hold. [clear] and a fix that breaks the pair erase it. */
    private var insideCandidate: LocationFix? = null
    var confirmedTravelSpeedMps: Double? = null
        private set

    fun clear() {
        samples.clear()
        departureSamples = 0
        confirmedTravelSpeedMps = null
        insideCandidate = null
    }

    fun hasSamples(): Boolean = samples.isNotEmpty()

    /** Hold a compact, unconfirmed position cloud at its origin until travel is established. */
    fun pinned(): Boolean {
        if (!contained()) return false
        if (oscillating()) return true
        val first = samples.firstOrNull() ?: return false
        val last = samples.last()
        if (samples.size < MIN_PIN_SAMPLES || last.time - first.time < MIN_PIN_SECONDS) return false
        return !consistentTravel() && !realManeuver()
    }

    /** True when a precise fix has stayed in a non-travelling blob for the whole window. */
    fun observe(fix: LocationFix): Boolean {
        confirmedTravelSpeedMps = null
        if (!fix.isPreciseFix()) {
            insideCandidate = null
            return false
        }
        val previous = samples.lastOrNull()
        if (previous != null && fix.monotonicSeconds < previous.time) clear()
        val reliableDrivingSpeed = fix.speedMps >= DRIVING_SPEED_MPS && fix.hasReliableSpeed()
        if (samples.isEmpty() && reliableDrivingSpeed) return false
        val origin = samples.firstOrNull()
        val candidate = Sample(fix.monotonicSeconds, fix.latitude, fix.longitude, fix.speedMps,
            fix.hasReliableSpeed(), fix.accuracyMeters)
        if (origin != null && distance(origin, candidate) > gate(fix.accuracyMeters)) {
            if (leaving(origin, candidate)) {
                insideCandidate = null
                departureSamples++
            } else if (releaseByInsidePair(origin, fix)) {
                return false
            }
            samples.addLast(candidate)
            val travelSpeed = confirmedTravelSpeed()
            samples.removeLast()
            if (travelSpeed != null || departureSamples >= DEPARTURE_SAMPLES) {
                val reportedSpeed = travelSpeed ?: fix.speedMps
                clear()
                confirmedTravelSpeedMps = reportedSpeed
            }
            return false
        }
        if (origin != null && releaseByInsidePair(origin, fix)) return false
        departureSamples = 0
        samples.addLast(candidate)
        val newest = fix.monotonicSeconds
        while (samples.size > 1 && newest - samples.first().time > WINDOW_SECONDS) samples.removeFirst()
        val travelSpeed = confirmedTravelSpeed()
        if (travelSpeed != null) {
            clear()
            confirmedTravelSpeedMps = travelSpeed
            return false
        }
        val oldest = samples.first()
        if (newest - oldest.time < WINDOW_SECONDS) return false
        return contained()
    }

    private fun contained(): Boolean {
        val origin = samples.firstOrNull() ?: return false
        val north = samples.map { (it.latitude - origin.latitude) * RADIANS * EARTH_RADIUS_METERS }
        val longitudeScale = max(1e-6, cos(origin.latitude * RADIANS))
        val east = samples.map {
            wrapRadians((it.longitude - origin.longitude) * RADIANS) * EARTH_RADIUS_METERS * longitudeScale
        }
        val centerLatitude = origin.latitude + median(north) / (RADIANS * EARTH_RADIUS_METERS)
        val centerLongitude = origin.longitude +
            median(east) / (RADIANS * EARTH_RADIUS_METERS * longitudeScale)
        val radius = max(BLOB_METERS, 1.5 * median(samples.map { it.accuracy }))
        val inliers = samples.count {
            distanceMeters(centerLatitude, centerLongitude, it.latitude, it.longitude) <= radius
        }
        return inliers * 5 >= samples.size * 4
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[middle - 1] + sorted[middle]) / 2.0
        else sorted[middle]
    }

    /** Net movement in one direction. A parked cloud does not do this. */
    private fun consistentTravel(): Boolean {
        if (samples.size < 2) return false
        val net = distance(samples.first(), samples.last())
        val path = pathLength()
        val minimumTravel = max(TRAVEL_NET_METERS,
            2.0 * max(samples.first().accuracy, samples.last().accuracy) + ACCURACY_MARGIN_METERS)
        return hasMultipleProgressSteps() && net >= minimumTravel &&
            path > 0.0 && net / path > TRAVEL_RATIO
    }

    private fun confirmedTravelSpeed(): Double? {
        val first = samples.firstOrNull() ?: return null
        val last = samples.lastOrNull() ?: return null
        val duration = last.time - first.time
        if (duration <= 0.0) return null
        if (consistentTravel()) return distance(first, last) / duration
        if (realManeuver()) return pathLength() / duration
        return null
    }

    /**
     * A curve or a turn still has a long ground track.
     * Oscillation is excluded: its path is long only because it reverses.
     */
    private fun realManeuver(): Boolean {
        if (samples.size < 2 || !hasMultipleProgressSteps() || oscillating()) return false
        val dt = samples.last().time - samples.first().time
        if (dt < 1.0) return false
        val path = pathLength()
        return path >= MANEUVER_PATH_METERS && path / dt >= MANEUVER_SPEED_MPS
    }

    private fun hasMultipleProgressSteps(): Boolean {
        var progressSteps = 0
        var anchor = samples.firstOrNull() ?: return false
        for (sample in samples.drop(1)) {
            val minimumStep = max(STEP_METERS, 0.5 * max(anchor.accuracy, sample.accuracy))
            if (distance(anchor, sample) >= minimumStep) {
                progressSteps++
                anchor = sample
            }
        }
        return progressSteps >= MIN_PROGRESS_STEPS
    }

    private fun oscillating(): Boolean {
        var reversals = 0
        var steps = 0
        for (i in 2 until samples.size) {
            val prev = distance(samples[i - 2], samples[i - 1])
            val step = distance(samples[i - 1], samples[i])
            if (prev < STEP_METERS || step < STEP_METERS) continue
            steps++
            val turn = abs(wrapRadians(bearing(samples[i - 2], samples[i - 1]) - bearing(samples[i - 1], samples[i])))
            if (turn > REVERSAL_RADIANS) reversals++
        }
        return steps >= 1 && reversals * 2 >= steps
    }

    private fun leaving(origin: Sample, fix: Sample) =
        fix.reliableSpeed && fix.speed > RELEASE_SPEED_MPS &&
            distance(origin, fix) > max(RELEASE_DISTANCE_METERS, 2.5 * fix.accuracy)

    /**
     * Same pair as [StopAnchor], on the window origin. A fix that does not continue
     * the pair is not stored as the next start. [clear] runs before the reported speed.
     */
    private fun releaseByInsidePair(origin: Sample, fix: LocationFix): Boolean {
        val previous = insideCandidate
        if (!startsInsidePair(fix)) {
            insideCandidate = null
            return false
        }
        if (previous == null) {
            insideCandidate = fix
            return false
        }
        val completes = startsInsidePair(previous) &&
            previous.monotonicSeconds < fix.monotonicSeconds &&
            distanceMeters(previous.latitude, previous.longitude, fix.latitude, fix.longitude) >=
            max(8.0, 0.5 * fix.accuracyMeters) &&
            distanceMeters(origin.latitude, origin.longitude, fix.latitude, fix.longitude) >
            distanceMeters(origin.latitude, origin.longitude, previous.latitude, previous.longitude) &&
            insideTurn(origin, previous, fix) <= REVERSAL_RADIANS
        val speed = fix.speedMps
        insideCandidate = null
        if (!completes) return false
        clear()
        confirmedTravelSpeedMps = speed
        return true
    }

    private fun startsInsidePair(fix: LocationFix) =
        fix.isPreciseFix() && fix.speedMps > RELEASE_SPEED_MPS && fix.hasReliableSpeed()

    private fun insideTurn(origin: Sample, first: LocationFix, second: LocationFix) =
        abs(wrapRadians(
            course(origin.latitude, origin.longitude, first.latitude, first.longitude) -
                course(first.latitude, first.longitude, second.latitude, second.longitude),
        ))

    private fun course(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Double {
        val north = (toLat - fromLat) * RADIANS * EARTH_RADIUS_METERS
        val east = wrapRadians((toLon - fromLon) * RADIANS) *
            EARTH_RADIUS_METERS * cos(fromLat * RADIANS)
        return atan2(east, north)
    }

    private fun pathLength(): Double {
        var path = 0.0
        for (i in 1 until samples.size) path += distance(samples[i - 1], samples[i])
        return path
    }

    private fun distance(a: Sample, b: Sample) =
        distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)

    private fun bearing(a: Sample, b: Sample): Double {
        val north = (b.latitude - a.latitude) * RADIANS * EARTH_RADIUS_METERS
        val east = wrapRadians((b.longitude - a.longitude) * RADIANS) *
            EARTH_RADIUS_METERS * cos(a.latitude * RADIANS)
        return atan2(east, north)
    }

    private fun gate(accuracy: Double) = max(BLOB_METERS, accuracy)

    private companion object {
        const val WINDOW_SECONDS = 15.0
        const val BLOB_METERS = 25.0
        const val TRAVEL_NET_METERS = 8.0
        const val ACCURACY_MARGIN_METERS = 1.0
        const val TRAVEL_RATIO = 0.65
        const val MANEUVER_PATH_METERS = 12.0
        const val MANEUVER_SPEED_MPS = 1.0
        const val STEP_METERS = 1.0
        const val MIN_PROGRESS_STEPS = 2
        const val MIN_PIN_SAMPLES = 3
        const val MIN_PIN_SECONDS = 8.0
        const val REVERSAL_RADIANS = 2.0943951023931953
        const val DRIVING_SPEED_MPS = 3.0
        const val RELEASE_SPEED_MPS = 1.0
        const val RELEASE_DISTANCE_METERS = 20.0
        const val DEPARTURE_SAMPLES = 2
    }
}
