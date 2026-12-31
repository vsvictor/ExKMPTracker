package com.exkmptracker.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi

@Serializable
enum class LocationSource { fused, gps, network, deadReckoning, stationary, cooperative }

enum class Activity { UNKNOWN, STILL, WALKING, IN_VEHICLE }

@Serializable
data class TrackingIdentity @Throws(IllegalArgumentException::class) constructor(val driverId: String, val brandId: String) {
    init {
        require(driverId.isNotBlank() && brandId.isNotBlank()) { "Confirmed shift identity is required" }
    }
}

@Serializable
data class TrackingSession @Throws(IllegalArgumentException::class) constructor(
    val sessionId: String,
    val identity: TrackingIdentity,
    val vehicleId: String? = null,
) {
    init {
        require(sessionId.isNotBlank()) { "Authenticated sessionId is required" }
        require(vehicleId == null || vehicleId.isNotBlank()) { "vehicleId must not be blank when provided" }
    }

    companion object {
        @Throws(IllegalArgumentException::class)
        fun fromConfirmedShift(sessionId: String, performerId: String, brandId: String, vehicleId: String? = null) =
            TrackingSession(sessionId, TrackingIdentity(performerId, brandId), vehicleId)
    }
}

data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double,
    val observedAtMs: Long,
    val monotonicSeconds: Double,
    val source: LocationSource,
    val speedMps: Double = -1.0,
    val bearingDegrees: Double = -1.0,
    val speedAccuracyMps: Double? = null,
    val bearingAccuracyDegrees: Double? = null,
    val isMock: Boolean = false,
)

data class TrackEstimate(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double,
    val speedMps: Double,
    val bearingDegrees: Double,
    val monotonicSeconds: Double,
    val source: LocationSource,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class TrackPoint(
    val id: String,
    val rawLatitude: Double?,
    val rawLongitude: Double?,
    val rawAccuracyMeters: Double?,
    val smoothedLatitude: Double,
    val smoothedLongitude: Double,
    val smoothedAccuracyMeters: Double,
    val speedMps: Double?,
    val bearingDegrees: Double?,
    val deviceTimeMs: Long,
    val observedAtMs: Long,
    val source: LocationSource,
    val isMock: Boolean,
    val flags: List<String>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val trackIncrementMeters: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val phantomIncrementMeters: Double? = null,
)

data class MotionSample(
    val monotonicSeconds: Double,
    val longitudinalAcceleration: Double?,
    val yawRateRadians: Double?,
    val linearAccelerationMagnitude: Double,
    val pressureHpa: Double? = null,
    val compassDegrees: Double? = null,
    /** Metres per second along the vehicle, when the host has one. Null leaves the last precise speed. */
    val alongTrackSpeedMps: Double? = null,
)

data class GnssEvidence(
    val monotonicSeconds: Double,
    val utcTimeMs: Double?,
    val uncertaintyMs: Double = 0.0,
    val meanAgcDb: Double? = null,
    val meanCn0DbHz: Double? = null,
    /** Mean C/N0 of satellites used in the fix. Null when the receiver did not report them. */
    val strongCn0DbHz: Double? = null,
)
