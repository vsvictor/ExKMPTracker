package com.exkmptracker.model

data class TrackerConfig @Throws(IllegalArgumentException::class) constructor(
    val antiFake: Boolean = true,
    val maxGnssAccuracyMeters: Double = 65.0,
    val maxNetworkAccuracyMeters: Double = 50.0,
    val maxEstimateAccuracyMeters: Double = 100.0,
    val predictionHorizonSeconds: Double = 180.0,
    val recordDistanceMeters: Double = 25.0,
    val recordBearingDegrees: Double = 10.0,
    val recordIntervalSeconds: Double = 30.0,
    val stationaryIntervalSeconds: Double = 30.0,
) {
    init {
        require(listOf(maxGnssAccuracyMeters, maxNetworkAccuracyMeters, maxEstimateAccuracyMeters,
            predictionHorizonSeconds, recordDistanceMeters, recordBearingDegrees,
            recordIntervalSeconds, stationaryIntervalSeconds).all { it.isFinite() && it > 0 })
        require(predictionHorizonSeconds <= 180.0) { "Dead reckoning must not exceed 180 seconds" }
    }
}
