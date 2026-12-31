package com.exkmptracker.filter

import com.exkmptracker.model.*
import kotlin.math.*
import kotlin.random.Random
import kotlin.test.*

class TrackingFilterTests {
    private fun fix(time: Double = 1.0, lat: Double = 50.0, lon: Double = 30.0,
                    accuracy: Double = 5.0, speed: Double = 0.0, heading: Double = 0.0,
                    source: LocationSource = LocationSource.gps, mock: Boolean = false) =
        LocationFix(lat, lon, accuracy, (time * 1000).toLong(), time, source, speed, heading, isMock = mock)

    private fun latitudeNorth(meters: Double) = 50.0 + meters / EARTH_RADIUS_METERS / RADIANS

    private fun shortestCourseDegrees(from: Double, to: Double): Double {
        val turn = abs(to - from) % 360.0
        return min(turn, 360.0 - turn)
    }

    @Test fun initialAccuracyUses68PercentRadius() {
        val result = assertNotNull(TrackingFilter().fix(fix(accuracy = 8.0)))
        assertEquals(8.0, result.accuracyMeters, 1e-8)
    }

    @Test fun sourceSpecificAccuracyThresholdsAreInclusive() {
        assertNotNull(TrackingFilter().fix(fix(accuracy = 65.0)))
        assertNull(TrackingFilter().fix(fix(accuracy = 65.001)))
        assertNotNull(TrackingFilter().fix(fix(accuracy = 50.0, source = LocationSource.network)))
        assertNull(TrackingFilter().fix(fix(accuracy = 50.001, source = LocationSource.network)))
    }

    @Test fun positionSigmaHasFloorAndNetworkIsWidened() {
        val gnss = assertNotNull(TrackingFilter().fix(fix(accuracy = 1.0)))
        assertEquals(3.0, gnss.accuracyMeters, 1e-6)
        val network = assertNotNull(TrackingFilter().fix(fix(accuracy = 50.0, source = LocationSource.network)))
        assertEquals(hypot(50.0, 30.0), network.accuracyMeters, 1e-6)
    }

    @Test fun slowSpeedIsIntegratedInsteadOfSnappedToZero() {
        val filter = TrackingFilter()
        filter.fix(fix(speed = 0.2).copy(speedAccuracyMps = 0.1))
        val predicted = assertNotNull(filter.predict(2.0, 0.0, 0.0))
        assertTrue(predicted.speedMps > 0.1, "speed was ${predicted.speedMps}")
    }

    @Test fun courseUpdatesWhileWalking() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(speed = 1.0, heading = 0.0).copy(
            speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0)))
        val next = assertNotNull(filter.fix(fix(time = 2.0, lat = 50.000009, speed = 1.0, heading = 90.0)
            .copy(speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0)))
        assertTrue(shortestCourseDegrees(first.bearingDegrees, next.bearingDegrees) < 1.0)
    }

    @Test fun courseUpdatesAfterAnEightMeterShift() {
        for (source in listOf(LocationSource.gps, LocationSource.fused)) {
            val filter = TrackingFilter()
            val first = assertNotNull(filter.fix(fix(
                time = 1.0, speed = 0.4, heading = 0.0, source = source,
            ).copy(speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0)))
            assertTrue(shortestCourseDegrees(0.0, first.bearingDegrees) < 1.0)
            val lat = latitudeNorth(10.0)
            assertTrue(distanceMeters(50.0, 30.0, lat, 30.0) >= 8.0)
            val next = assertNotNull(filter.fix(fix(
                time = 2.0, lat = lat, speed = 0.4, heading = 40.0, source = source,
            ).copy(speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0)))
            assertTrue(next.bearingDegrees > 20.0)
        }
    }

    @Test fun courseStaysWithoutAnEightMeterShift() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(time = 1.0, speed = 0.4, heading = 0.0).copy(
            speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0)))
        val next = assertNotNull(filter.fix(fix(time = 2.0, speed = 0.4, heading = 40.0).copy(
            speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0)))
        assertTrue(shortestCourseDegrees(first.bearingDegrees, next.bearingDegrees) < 1.0)
    }

    @Test fun inaccurateDopplerDoesNotSeedOrPullTheVelocityEstimate() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(speed = 15.0).copy(speedAccuracyMps = 6.0)))
        assertEquals(0.0, first.speedMps, 1e-8)
        val next = assertNotNull(filter.fix(fix(time = 2.0, lat = 50.00001, speed = 15.0)
            .copy(speedAccuracyMps = 6.0)))
        assertTrue(next.speedMps < 3.0, "unreliable Doppler speed was ${next.speedMps}")
    }

    @Test fun threeAgreeingOutliersReplaceABiasedLock() {
        val filter = TrackingFilter()
        filter.fix(fix())
        assertNull(filter.fix(fix(time = 2.0, lat = 50.01)))
        assertNull(filter.fix(fix(time = 3.0, lat = 50.01)))
        assertNull(filter.fix(fix(time = 4.0, lat = 50.01)))
    }

    @Test fun kinematicClusterReplacesABiasedLock() {
        val filter = TrackingFilter()
        val lat = latitudeNorth(50.0)
        val moved = distanceMeters(50.0, 30.0, lat, 30.0)
        assertTrue(moved <= 12.0 * 3.0 * 1.25 + 5.0 + 5.0, "moved was $moved")
        filter.fix(fix(time = 1.0, speed = 0.0, accuracy = 5.0))
        assertNull(filter.fix(fix(time = 2.0, lat = lat, speed = 12.0, accuracy = 5.0)))
        assertNull(filter.fix(fix(time = 3.0, lat = lat, speed = 12.0, accuracy = 5.0)))
        val recovered = assertNotNull(filter.fix(fix(time = 4.0, lat = lat, speed = 12.0, accuracy = 5.0)))
        assertEquals(lat, recovered.latitude, 1e-9)
    }

    @Test fun shortUnreachableClusterDoesNotJump() {
        val filter = TrackingFilter()
        val lat = latitudeNorth(80.0)
        val moved = distanceMeters(50.0, 30.0, lat, 30.0)
        assertTrue(moved > 5.0 * 3.0 * 1.25 + 10.0, "moved was $moved")
        filter.fix(fix(time = 1.0, speed = 0.0, accuracy = 5.0))
        assertNull(filter.fix(fix(time = 2.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        assertNull(filter.fix(fix(time = 3.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        assertNull(filter.fix(fix(time = 4.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        val kept = assertNotNull(filter.fix(fix(time = 5.0, accuracy = 5.0)))
        assertEquals(50.0, kept.latitude, 1e-4)
    }

    @Test fun sameClusterAfterFifteenSecondsReinitializes() {
        val filter = TrackingFilter()
        val lat = latitudeNorth(80.0)
        filter.fix(fix(time = 1.0, speed = 5.0, accuracy = 5.0))
        assertNull(filter.fix(fix(time = 2.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        assertNull(filter.fix(fix(time = 3.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        assertNull(filter.fix(fix(time = 4.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        val recovered = assertNotNull(filter.fix(fix(time = 20.0, lat = lat, speed = 5.0, accuracy = 5.0)))
        assertEquals(lat, recovered.latitude, 1e-9)
    }

    @Test fun strongCn0ClusterReinitializesImmediately() {
        val filter = TrackingFilter()
        val lat = latitudeNorth(80.0)
        filter.fix(fix())
        assertNull(filter.fix(fix(time = 2.0, lat = lat), strongCn0DbHz = 32.0))
        assertNull(filter.fix(fix(time = 3.0, lat = lat), strongCn0DbHz = 32.0))
        val recovered = assertNotNull(filter.fix(fix(time = 4.0, lat = lat), strongCn0DbHz = 32.0))
        assertEquals(lat, recovered.latitude, 1e-9)
    }

    @Test fun cn0AtThirtyOneDoesNotReinitializeImmediately() {
        val filter = TrackingFilter()
        val lat = latitudeNorth(80.0)
        filter.fix(fix())
        assertNull(filter.fix(fix(time = 2.0, lat = lat), strongCn0DbHz = 31.0))
        assertNull(filter.fix(fix(time = 3.0, lat = lat), strongCn0DbHz = 31.0))
        assertNull(filter.fix(fix(time = 4.0, lat = lat), strongCn0DbHz = 31.0))
    }

    @Test fun weakCn0ForbidsKinematicAndFifteenSecondReinit() {
        val near = latitudeNorth(50.0)
        val far = latitudeNorth(80.0)
        val blockedNear = TrackingFilter()
        blockedNear.fix(fix(time = 1.0, speed = 0.0, accuracy = 5.0))
        assertNull(blockedNear.fix(fix(time = 2.0, lat = near, speed = 12.0, accuracy = 5.0), strongCn0DbHz = 20.0))
        assertNull(blockedNear.fix(fix(time = 3.0, lat = near, speed = 12.0, accuracy = 5.0), strongCn0DbHz = 20.0))
        assertNull(blockedNear.fix(fix(time = 4.0, lat = near, speed = 12.0, accuracy = 5.0), strongCn0DbHz = 20.0))
        val stayedNear = assertNotNull(blockedNear.fix(fix(time = 5.0, accuracy = 5.0)))
        assertEquals(50.0, stayedNear.latitude, 1e-4)

        val blockedFar = TrackingFilter()
        blockedFar.fix(fix(time = 1.0, speed = 5.0, accuracy = 5.0))
        assertNull(blockedFar.fix(fix(time = 20.0, lat = far, speed = 5.0, accuracy = 5.0), strongCn0DbHz = 20.0))
        val stayed = assertNotNull(blockedFar.fix(fix(time = 21.0, accuracy = 5.0)))
        assertEquals(50.0, stayed.latitude, 1e-4)

        val allowedNear = TrackingFilter()
        allowedNear.fix(fix(time = 1.0, speed = 0.0, accuracy = 5.0))
        assertNull(allowedNear.fix(fix(time = 2.0, lat = near, speed = 12.0, accuracy = 5.0), strongCn0DbHz = 21.0))
        assertNull(allowedNear.fix(fix(time = 3.0, lat = near, speed = 12.0, accuracy = 5.0), strongCn0DbHz = 21.0))
        val moved = assertNotNull(allowedNear.fix(fix(time = 4.0, lat = near, speed = 12.0, accuracy = 5.0), strongCn0DbHz = 21.0))
        assertEquals(near, moved.latitude, 1e-9)

        val allowedFar = TrackingFilter()
        allowedFar.fix(fix(time = 1.0, speed = 5.0, accuracy = 5.0))
        val jumped = assertNotNull(allowedFar.fix(fix(time = 20.0, lat = far, speed = 5.0, accuracy = 5.0), strongCn0DbHz = 21.0))
        assertEquals(far, jumped.latitude, 1e-9)
    }

    @Test fun networkFixDoesNotEnterTheRejectedCluster() {
        val filter = TrackingFilter()
        filter.fix(fix())
        assertNull(filter.fix(fix(time = 2.0, lat = 50.01), strongCn0DbHz = 32.0))
        assertNull(filter.fix(fix(time = 3.0, lat = 50.01, accuracy = 50.0, source = LocationSource.network)))
        assertNull(filter.fix(fix(time = 4.0, lat = 50.01), strongCn0DbHz = 32.0))
        val recovered = assertNotNull(filter.fix(fix(time = 5.0, lat = 50.01), strongCn0DbHz = 32.0))
        assertEquals(50.01, recovered.latitude, 1e-9)
    }

    @Test fun networkFixAfterThirtySecondsDoesNotMoveTheEstimate() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(time = 1.0, accuracy = 5.0, speed = 0.0)))
        val networkLat = latitudeNorth(100.0)
        val moved = distanceMeters(50.0, 30.0, networkLat, 30.0)
        assertTrue(moved > 50.0 && moved < 2.0 * 30.0 * 1.25 + 5.0 + 40.0)
        assertNull(filter.fix(fix(
            time = 31.0, lat = networkLat, accuracy = 40.0, speed = 0.0, source = LocationSource.network,
        )))
        assertEquals("Network fix does not move an existing filter", filter.rejection)
        assertNull(filter.predict(200.0, 0.0, 0.0))
        val held = assertNotNull(filter.stationary())
        assertTrue(distanceMeters(first.latitude, first.longitude, held.latitude, held.longitude) < 0.05)
        assertTrue(held.accuracyMeters >= first.accuracyMeters)
        val nextLat = latitudeNorth(15.0)
        val next = assertNotNull(filter.fix(fix(time = 33.0, lat = nextLat, speed = 5.0, accuracy = 5.0)))
        assertEquals(nextLat, next.latitude, 1e-9)
        assertTrue(distanceMeters(first.latitude, first.longitude, next.latitude, next.longitude) > 10.0)
    }

    @Test fun networkFixAfterTheCoarseWindowDoesNotReinitialize() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(time = 1.0, accuracy = 5.0, speed = 0.0)))
        val networkLat = latitudeNorth(100.0)
        val moved = distanceMeters(50.0, 30.0, networkLat, 30.0)
        assertTrue(moved > 50.0 && moved < 2.0 * 70.0 * 1.25 + 5.0 + 40.0)
        assertNull(filter.fix(fix(
            time = 71.0, lat = networkLat, accuracy = 40.0, speed = 0.0, source = LocationSource.network,
        )))
        val held = assertNotNull(filter.stationary())
        assertTrue(distanceMeters(first.latitude, first.longitude, held.latitude, held.longitude) < 0.05)
        assertTrue(held.accuracyMeters >= first.accuracyMeters)
    }

    @Test fun networkFixInsideTheChiSquareGateDoesNotMoveEastOrNorth() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(time = 1.0, accuracy = 5.0, speed = 0.0)))
        val networkLat = latitudeNorth(80.0)
        val moved = distanceMeters(50.0, 30.0, networkLat, 30.0)
        assertTrue(moved > 50.0)
        assertNull(filter.fix(fix(
            time = 6.0, lat = networkLat, accuracy = 40.0, speed = 0.0, source = LocationSource.network,
        )))
        val held = assertNotNull(filter.stationary())
        assertTrue(distanceMeters(first.latitude, first.longitude, held.latitude, held.longitude) < 0.05)
    }

    @Test fun laterNetworkFixDoesNotReplaceTheFirstNetworkFix() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(time = 1.0, accuracy = 40.0, source = LocationSource.network)))
        val networkLat = latitudeNorth(100.0)
        val moved = distanceMeters(first.latitude, first.longitude, networkLat, 30.0)
        assertTrue(moved < 2.0 * 30.0 * 1.25 + 40.0 + 40.0)
        assertNull(filter.fix(fix(
            time = 31.0, lat = networkLat, accuracy = 40.0, speed = 0.0, source = LocationSource.network,
        )))
        val held = assertNotNull(filter.stationary())
        assertTrue(distanceMeters(first.latitude, first.longitude, held.latitude, held.longitude) < 0.05)
    }

    @Test fun networkFixRemainsTheJumpAnchor() {
        val filter = TrackingFilter()
        val first = assertNotNull(filter.fix(fix(time = 1.0, accuracy = 5.0, speed = 0.0)))
        val far = latitudeNorth(10_000.0)
        val fromNetwork = distanceMeters(far, 30.0, 50.0, 30.0)
        assertTrue(fromNetwork > (220.0 / 3.6) * 130.0 + 5.0 + 100.0)
        assertNull(filter.fix(fix(
            time = 10.0, lat = far, accuracy = 40.0, speed = 0.0, source = LocationSource.network,
        )))
        val held = assertNotNull(filter.stationary())
        assertTrue(distanceMeters(first.latitude, first.longitude, held.latitude, held.longitude) < 0.05)
        assertNull(filter.fix(fix(time = 140.0, accuracy = 5.0, speed = 0.0)))
        assertContains(assertNotNull(filter.rejection), "Implausible position jump")
        val still = assertNotNull(filter.stationary())
        assertTrue(distanceMeters(first.latitude, first.longitude, still.latitude, still.longitude) < 0.05)
    }

    @Test fun coarseClusterCannotReplaceAPreciseLock() {
        val filter = TrackingFilter()
        val locked = assertNotNull(filter.fix(fix(accuracy = 5.0)))
        repeat(3) { index ->
            assertNull(filter.fix(fix(time = 2.0 + index, lat = 50.01, accuracy = 59.0)))
        }
        val kept = assertNotNull(filter.fix(fix(time = 6.0, accuracy = 5.0)))
        assertEquals(locked.latitude, kept.latitude, 1e-6)
        assertTrue(kept.accuracyMeters >= 3.0)
    }

    @Test fun coarseFixCannotReinitializeWithinAMinuteOfAPreciseFix() {
        val filter = TrackingFilter()
        filter.fix(fix(accuracy = 5.0))
        assertNull(filter.fix(fix(time = 20.0, lat = 50.0002, accuracy = 59.0)))
        val later = assertNotNull(filter.fix(fix(time = 70.0, lat = 50.0002, accuracy = 59.0)))
        assertEquals(50.0002, later.latitude, 1e-9)
        assertEquals(59.0, later.accuracyMeters, 1e-6)
    }

    @Test fun repeatedFixesDoNotReportAccuracyBelowThreeMeters() {
        val filter = TrackingFilter()
        var last = assertNotNull(filter.fix(fix(accuracy = 4.0)))
        repeat(8) { index -> last = assertNotNull(filter.fix(fix(time = 2.0 + index, accuracy = 4.0))) }
        assertTrue(last.accuracyMeters >= 3.0)
    }

    @Test fun healthyCn0KeepsTheProviderRadius() {
        val result = assertNotNull(TrackingFilter().fix(fix(accuracy = 8.0), strongCn0DbHz = 40.0))
        assertEquals(8.0, result.accuracyMeters, 1e-6)
        val boundary = assertNotNull(TrackingFilter().fix(fix(accuracy = 8.0), strongCn0DbHz = STRONG_CN0_DB_HZ))
        assertEquals(8.0, boundary.accuracyMeters, 1e-6)
    }

    @Test fun weakCn0TriplesGnssSigmaAndSaturates() {
        val weak = assertNotNull(TrackingFilter().fix(fix(accuracy = 8.0), strongCn0DbHz = WEAK_CN0_DB_HZ))
        assertEquals(24.0, weak.accuracyMeters, 1e-6)
        val worse = assertNotNull(TrackingFilter().fix(fix(accuracy = 8.0), strongCn0DbHz = 5.0))
        assertEquals(24.0, worse.accuracyMeters, 1e-6)
        val mid = assertNotNull(TrackingFilter().fix(fix(accuracy = 8.0), strongCn0DbHz = 26.0))
        assertEquals(16.0, mid.accuracyMeters, 1e-6)
        val lifted = assertNotNull(TrackingFilter().fix(fix(accuracy = 2.0), strongCn0DbHz = WEAK_CN0_DB_HZ))
        assertEquals(6.0, lifted.accuracyMeters, 1e-6)
    }

    @Test fun networkVarianceIgnoresCn0() {
        val result = assertNotNull(TrackingFilter().fix(
            fix(accuracy = 50.0, source = LocationSource.network), strongCn0DbHz = WEAK_CN0_DB_HZ))
        assertEquals(hypot(50.0, 30.0), result.accuracyMeters, 1e-6)
    }

    @Test fun weakCn0PullsATightLockLessThanAHealthyFix() {
        val offset = 10.0 / (6_371_000.0 * PI / 180.0)
        val strong = TrackingFilter()
        val weak = TrackingFilter()
        repeat(4) { index ->
            val sample = fix(time = 1.0 + index, accuracy = 5.0)
            assertNotNull(strong.fix(sample, strongCn0DbHz = 40.0))
            assertNotNull(weak.fix(sample, strongCn0DbHz = 40.0))
        }
        val shifted = fix(time = 6.0, lat = 50.0 + offset, accuracy = 8.0)
        val strongResult = assertNotNull(strong.fix(shifted, strongCn0DbHz = 40.0))
        val weakResult = assertNotNull(weak.fix(shifted, strongCn0DbHz = WEAK_CN0_DB_HZ))
        val strongShift = abs(strongResult.latitude - 50.0)
        val weakShift = abs(weakResult.latitude - 50.0)
        assertTrue(strongShift > 0.0)
        assertTrue(weakShift < strongShift / 2.0, "weak=$weakShift strong=$strongShift")
    }

    @Test fun strongCn0NeedsFourUsedSatellites() {
        assertNull(strongCn0FromUsed(emptyList()))
        assertEquals(WEAK_CN0_DB_HZ, strongCn0FromUsed(listOf(45.0, 45.0, 45.0)))
        assertEquals(40.0, strongCn0FromUsed(listOf(40.0, 42.0, 38.0, 40.0)))
        assertEquals(15.0, strongCn0FromUsed(listOf(15.0, 15.0, 15.0, 15.0)))
    }

    @Test fun invalidInputsAreRejected() {
        for (invalid in listOf(
            fix(lat = Double.NaN), fix(lon = 181.0), fix(accuracy = 0.0), fix(speed = -0.5),
            fix(speed = Double.POSITIVE_INFINITY), fix(heading = 360.0),
            fix(source = LocationSource.deadReckoning),
        )) {
            val filter = TrackingFilter()
            assertNull(filter.fix(invalid))
            assertNotNull(filter.rejection)
        }
    }

    @Test fun antiFakeRejectsMockAndExcessiveSpeed() {
        assertNull(TrackingFilter().fix(fix(mock = true)))
        assertNull(TrackingFilter().fix(fix(speed = 220.0 / 3.6 + 0.001)))
        assertNotNull(TrackingFilter(TrackerConfig(antiFake = false)).fix(fix(mock = true)))
    }

    @Test fun unpublishedCoarseFixRejectsAnImmediateTeleport() {
        val filter = TrackingFilter()
        assertNull(filter.fix(fix(time = 1.0, accuracy = 100.0)))
        assertContains(assertNotNull(filter.rejection), "Accuracy exceeds")
        assertNull(filter.fix(fix(time = 2.0, lat = 51.0, accuracy = 12.0, speed = 55.0)))
        assertContains(assertNotNull(filter.rejection), "Implausible position jump")
        assertNull(filter.fix(fix(time = 3.0, lat = 51.0005, accuracy = 12.0, speed = 55.0)))
        val kept = assertNotNull(filter.fix(fix(time = 4.0, lat = 50.0001, accuracy = 12.0, speed = 0.0)))
        assertEquals(50.0001, kept.latitude, 1e-6)
    }

    @Test fun parkedFilterRejectsAFusedTeleportBeyondItsAccuracy() {
        val filter = TrackingFilter()
        for (t in 1..10) assertNotNull(filter.fix(fix(time = t.toDouble(), accuracy = 9.0)))
        assertNull(filter.fix(fix(time = 14.0, lat = 50.0 + 195.0 / 111_320.0, accuracy = 9.7,
            speed = 4.28, source = LocationSource.fused)))
        assertNotNull(filter.rejection)
    }

    @Test fun recordedFusedSequenceFrom29DecemberIsNotAccepted() {
        val samples = listOf(
            doubleArrayOf(0.0, 50.507948, 30.428040, 8.1, 5.26), doubleArrayOf(4.0, 50.507961, 30.428099, 8.7, 11.05),
            doubleArrayOf(7.0, 50.507934, 30.427742, 8.1, 11.05), doubleArrayOf(8.0, 50.507927, 30.427649, 7.4, 4.23),
            doubleArrayOf(24.0, 50.507822, 30.427372, 4.2, 3.41), doubleArrayOf(92.0, 50.508085, 30.427056, 9.5, 7.06),
            doubleArrayOf(96.0, 50.508085, 30.427249, 9.6, 7.06), doubleArrayOf(105.0, 50.508146, 30.427945, 10.0, 4.28),
            doubleArrayOf(114.0, 50.508198, 30.428665, 9.7, 4.28), doubleArrayOf(142.0, 50.508185, 30.431432, 9.7, 4.28),
            doubleArrayOf(147.0, 50.508127, 30.429171, 12.9, 4.28), doubleArrayOf(169.0, 50.508117, 30.430991, 10.9, 4.28),
            doubleArrayOf(177.0, 50.508144, 30.430582, 8.7, 4.28), doubleArrayOf(178.0, 50.508155, 30.430527, 8.8, 4.28),
            doubleArrayOf(182.0, 50.508154, 30.430164, 9.0, 4.28), doubleArrayOf(186.0, 50.508164, 30.429890, 9.1, 4.28),
        )
        val filter = TrackingFilter()
        val accepted = mutableListOf<Int>()
        samples.forEachIndexed { i, s ->
            val t = 100.0 + s[0]
            if (filter.fix(fix(time = t, lat = s[1], lon = s[2], accuracy = s[3], speed = s[4], source = LocationSource.fused)) != null) accepted += i
        }
        assertFalse(9 in accepted, "accepted=$accepted")
    }

    @Test fun coarseFixStillAllowsAPlausibleNextPreciseFix() {
        val filter = TrackingFilter()
        assertNull(filter.fix(fix(time = 1.0, accuracy = 100.0, source = LocationSource.fused)))
        val next = assertNotNull(filter.fix(fix(time = 10.0, lat = 50.001, accuracy = 12.0, source = LocationSource.fused)))
        assertEquals(50.001, next.latitude, 1e-6)
    }

    @Test fun coarseTeleportDoesNotReplaceTheJumpAnchor() {
        val filter = TrackingFilter()
        assertNotNull(filter.fix(fix(time = 1.0, accuracy = 8.0)))
        assertNull(filter.fix(fix(time = 2.0, lat = 51.0, accuracy = 100.0)))
        assertNull(filter.fix(fix(time = 20.0, lat = 51.0, accuracy = 12.0, speed = 55.0)))
        assertContains(assertNotNull(filter.rejection), "Implausible position jump")
        val kept = assertNotNull(filter.fix(fix(time = 21.0, accuracy = 8.0)))
        assertEquals(50.0, kept.latitude, 1e-4)
    }

    @Test fun outlierDoesNotMutateFilter() {
        val filter = TrackingFilter()
        filter.fix(fix())
        assertNull(filter.fix(fix(time = 2.0, lat = 50.01)))
        assertContains(assertNotNull(filter.rejection), "chi-square")
        val next = assertNotNull(filter.fix(fix(time = 2.0)))
        assertEquals(50.0, next.latitude, 1e-10)
    }

    @Test fun rejectsDuplicateAndOutOfOrderFixes() {
        val filter = TrackingFilter()
        filter.fix(fix(time = 2.0))
        assertNull(filter.fix(fix(time = 2.0)))
        assertNull(filter.fix(fix(time = 1.0)))
    }

    @Test fun reinitializesAfterGapButStillRejectsTeleport() {
        val filter = TrackingFilter()
        filter.fix(fix())
        assertNull(filter.fix(fix(time = 20.0, lat = 51.0)))
        val result = assertNotNull(filter.fix(fix(time = 20.0, lat = 50.0001)))
        assertEquals(50.0001, result.latitude, 1e-9)
    }

    @Test fun predictionHorizonIsMeasuredFromLastRealFix() {
        val filter = TrackingFilter(TrackerConfig(maxEstimateAccuracyMeters = 1_000_000.0))
        filter.fix(fix())
        assertNotNull(filter.predict(4.0, 0.0, 0.0))
        assertNotNull(filter.predict(181.0, 0.0, 0.0))
        assertNull(filter.predict(181.001, 0.0, 0.0))
    }

    @Test fun predictionsOver100MetersUncertaintyAreWithheld() {
        val filter = TrackingFilter(TrackerConfig(maxEstimateAccuracyMeters = 6.0))
        filter.fix(fix(speed = 20.0))
        assertNull(filter.predict(10.0, 0.0, 0.0))
    }

    @Test fun walkingStepsAreBoundedAndMoveExactlyStrideDistance() {
        val filter = TrackingFilter()
        filter.fix(fix())
        assertNull(filter.pedestrianSteps(2.0, 11, 0.0))
        val result = assertNotNull(filter.pedestrianSteps(2.0, 10, 90.0))
        assertEquals(7.5, distanceMeters(50.0, 30.0, result.latitude, result.longitude), 0.001)
        assertEquals(0.0, result.speedMps)
        assertNull(filter.pedestrianSteps(181.001, 1, 0.0))
    }

    @Test fun invalidDopplerAccuraciesFallBackWithoutRejectingFix() {
        val filter = TrackingFilter()
        assertNotNull(filter.fix(fix(speed = 10.0).copy(speedAccuracyMps = Double.NaN,
            bearingAccuracyDegrees = Double.POSITIVE_INFINITY)))
        assertNotNull(filter.fix(fix(time = 2.0, lat = 50.00009, speed = 10.0).copy(
            speedAccuracyMps = -10.0, bearingAccuracyDegrees = -1.0)))
    }

    @Test fun speedIsReliableOnlyWithFiniteBoundedAccuracy() {
        val measured = fix(speed = 12.0).copy(speedAccuracyMps = 0.5)
        assertTrue(measured.hasReliableSpeed())
        assertFalse(measured.copy(speedAccuracyMps = 1.01).hasReliableSpeed())
        assertFalse(measured.copy(speedAccuracyMps = null).hasReliableSpeed())
        assertFalse(measured.copy(speedAccuracyMps = Double.NaN).hasReliableSpeed())
        assertTrue(fix(speed = 0.0).hasReliableSpeed())
    }

    @Test fun josephUpdatesRemainFiniteUnderRepeatedUpdates() {
        val filter = TrackingFilter()
        for (t in 1..300) {
            val latitude = 50.0 + 10 * (t - 1) / EARTH_RADIUS_METERS / RADIANS
            val result = assertNotNull(filter.fix(fix(time = t.toDouble(), lat = latitude, speed = 10.0)))
            assertTrue(result.accuracyMeters.isFinite() && result.accuracyMeters > 0)
            assertTrue(result.speedMps >= 0)
        }
    }

    @Test fun dateLineCrossingDoesNotLookLikeTeleport() {
        val filter = TrackingFilter()
        filter.fix(fix(lat = 0.0, lon = 179.99999, speed = 2.0, heading = 90.0))
        assertNotNull(filter.fix(fix(time = 2.0, lat = 0.0, lon = -179.99999, speed = 2.0, heading = 90.0)))
    }

    @Test fun seededDrivingTraceReducesPositionNoiseWithoutDroppingNormalFixes() {
        val filter = TrackingFilter()
        val random = Random(42)
        fun noise(): Double = sqrt(-2 * ln(random.nextDouble().coerceAtLeast(1e-12))) *
            cos(2 * PI * random.nextDouble()) * 4.0
        var rawSquared = 0.0
        var filteredSquared = 0.0
        var accepted = 0
        repeat(300) { index ->
            val trueLatitude = 50.0 + index * 15.0 / EARTH_RADIUS_METERS / RADIANS
            val rawLatitude = trueLatitude + noise() / EARTH_RADIUS_METERS / RADIANS
            val rawLongitude = 30.0 + noise() / (EARTH_RADIUS_METERS * cos(50.0 * RADIANS)) / RADIANS
            val measured = fix(time = index + 1.0, lat = rawLatitude, lon = rawLongitude,
                accuracy = 8.0, speed = 15.0).copy(speedAccuracyMps = 0.1, bearingAccuracyDegrees = 0.5)
            filter.fix(measured)?.let {
                if (index >= 10) {
                    rawSquared += distanceMeters(trueLatitude, 30.0, rawLatitude, rawLongitude).pow(2)
                    filteredSquared += distanceMeters(trueLatitude, 30.0, it.latitude, it.longitude).pow(2)
                    accepted++
                }
            }
        }
        assertTrue(accepted >= 280, "Normal Gaussian-noise fixes should not be over-rejected")
        assertTrue(filteredSquared < rawSquared * 0.8, "Smoothing must measurably reduce seeded position noise")
    }

    @Test fun agcDropRaisesInterference() {
        val guard = TimeGuard()
        assertTrue(guard.evidence(GnssEvidence(1.0, 1_000.0)))
        assertFalse(guard.interference)
        assertTrue(guard.evidence(GnssEvidence(2.0, 2_000.0, meanAgcDb = 40.0)))
        assertFalse(guard.interference)
        assertTrue(guard.evidence(GnssEvidence(3.0, 3_000.0, meanCn0DbHz = 35.0)))
        assertFalse(guard.interference)
        assertTrue(guard.evidence(GnssEvidence(4.0, 4_000.0, meanAgcDb = 40.0, meanCn0DbHz = 35.0)))
        assertTrue(guard.evidence(GnssEvidence(5.0, 5_000.0, meanAgcDb = 34.0, meanCn0DbHz = 25.0)))
        assertFalse(guard.interference)
        assertTrue(guard.evidence(GnssEvidence(6.0, 6_000.0, meanAgcDb = 40.0, meanCn0DbHz = 35.0)))
        assertTrue(guard.evidence(GnssEvidence(7.0, 7_000.0, meanAgcDb = 30.0, meanCn0DbHz = 20.0)))
        assertTrue(guard.interference)
        assertContains(guard.flags(7.0, 7_000, false), "suspectedInterference")
    }

    @Test fun threeAgreeingFixesClearInterferenceOnTheThird() {
        val filter = TrackingFilter()
        val guard = TimeGuard()
        assertNotNull(filter.fix(fix(time = 1.0, accuracy = 5.0)))
        assertTrue(guard.evidence(GnssEvidence(1.1, 1_100.0, meanAgcDb = 40.0, meanCn0DbHz = 35.0)))
        assertTrue(guard.evidence(GnssEvidence(1.2, 1_200.0, meanAgcDb = 30.0, meanCn0DbHz = 20.0)))
        assertTrue(guard.interference)
        filter.restartInterferenceHold()
        assertNull(filter.fix(fix(time = 2.0, accuracy = 5.0), strongCn0DbHz = 32.0, interferenceHeld = true))
        assertEquals("Interference hold", filter.rejection)
        assertNull(filter.fix(fix(time = 3.0, accuracy = 5.0), strongCn0DbHz = 32.0, interferenceHeld = true))
        assertEquals(50.0, assertNotNull(filter.stationary()).latitude, 1e-4)
        val third = assertNotNull(filter.fix(
            fix(time = 4.0, accuracy = 5.0), strongCn0DbHz = 32.0, interferenceHeld = true,
        ))
        assertEquals(50.0, third.latitude, 1e-4)
        assertTrue(filter.interferenceHoldReleased)
        guard.clearInterference()
        assertFalse(guard.interference)
    }

    @Test fun heldClusterDoesNotResetAtEightyMeters() {
        val filter = TrackingFilter()
        val guard = TimeGuard()
        filter.fix(fix())
        assertTrue(guard.evidence(GnssEvidence(1.1, 1_100.0, meanAgcDb = 40.0, meanCn0DbHz = 35.0)))
        assertTrue(guard.evidence(GnssEvidence(1.2, 1_200.0, meanAgcDb = 30.0, meanCn0DbHz = 20.0)))
        assertTrue(guard.interference)
        filter.restartInterferenceHold()
        val lat = latitudeNorth(80.0)
        assertNull(filter.fix(fix(time = 2.0, lat = lat), strongCn0DbHz = 32.0, interferenceHeld = true))
        assertNull(filter.fix(fix(time = 3.0, lat = lat), strongCn0DbHz = 32.0, interferenceHeld = true))
        assertNull(filter.fix(fix(time = 4.0, lat = lat), strongCn0DbHz = 32.0, interferenceHeld = true))
        assertEquals(50.0, assertNotNull(filter.stationary()).latitude, 1e-4)
        assertTrue(guard.interference)
        assertFalse(filter.interferenceHoldReleased)
    }

    @Test fun kinematicClusterWorksAfterTheHoldClears() {
        val filter = TrackingFilter()
        val guard = TimeGuard()
        assertNotNull(filter.fix(fix(time = 1.0, accuracy = 5.0)))
        assertTrue(guard.evidence(GnssEvidence(1.1, 1_100.0, meanAgcDb = 40.0, meanCn0DbHz = 35.0)))
        assertTrue(guard.evidence(GnssEvidence(1.2, 1_200.0, meanAgcDb = 30.0, meanCn0DbHz = 20.0)))
        filter.restartInterferenceHold()
        assertNull(filter.fix(fix(time = 2.0, accuracy = 5.0), strongCn0DbHz = 32.0, interferenceHeld = true))
        assertNull(filter.fix(fix(time = 3.0, accuracy = 5.0), strongCn0DbHz = 32.0, interferenceHeld = true))
        val cleared = assertNotNull(filter.fix(
            fix(time = 4.0, accuracy = 5.0), strongCn0DbHz = 32.0, interferenceHeld = true,
        ))
        assertEquals(50.0, cleared.latitude, 1e-4)
        assertTrue(filter.interferenceHoldReleased)
        guard.clearInterference()
        val lat = latitudeNorth(50.0)
        val moved = distanceMeters(50.0, 30.0, lat, 30.0)
        assertTrue(moved <= 12.0 * 3.0 * 1.25 + 5.0 + 5.0, "moved was $moved")
        assertNull(filter.fix(fix(time = 5.0, lat = lat, speed = 12.0, accuracy = 5.0)))
        assertNull(filter.fix(fix(time = 6.0, lat = lat, speed = 12.0, accuracy = 5.0)))
        val recovered = assertNotNull(filter.fix(fix(time = 7.0, lat = lat, speed = 12.0, accuracy = 5.0)))
        assertEquals(lat, recovered.latitude, 1e-9)
    }
}

class TrackThrottleTests {
    private fun point(
        time: Double = 1.0, lat: Double = 50.0, heading: Double = 0.0, speed: Double = 0.0,
        accuracy: Double = 5.0, source: LocationSource = LocationSource.gps,
    ) = TrackEstimate(lat, 30.0, accuracy, speed, heading, time, source)

    private fun latitudeNorth(meters: Double) = 50.0 + meters / EARTH_RADIUS_METERS / RADIANS

    @Test fun confirmedStandstillRejectsJumpsBeyondFixError() {
        val throttle = TrackThrottle()
        throttle.recorded(point(accuracy = 5.0))
        assertFalse(throttle.shouldRecord(point(time = 40.0, lat = 50.001, accuracy = 5.0), stationary = true))
        assertTrue(throttle.shouldRecord(point(time = 40.0, lat = 50.001, accuracy = 5.0)))
    }

    @Test fun throttleCommitsOnlyWhenRecordedIsCalled() {
        val throttle = TrackThrottle()
        assertTrue(throttle.shouldRecord(point()))
        assertTrue(throttle.shouldRecord(point()))
        throttle.recorded(point())
        assertFalse(throttle.shouldRecord(point(time = 2.0)))
        assertFalse(throttle.shouldRecord(point(time = 31.0)))
        assertFalse(throttle.shouldRecord(point(time = 121.0)))
        assertTrue(throttle.shouldRecord(point(time = 121.0, lat = 50.001)))
    }

    @Test fun cityReferenceKeepsTheConfiguredGates() {
        val throttle = TrackThrottle()
        throttle.recorded(point(speed = 8.0))
        assertFalse(throttle.shouldRecord(point(time = 30.0, speed = 8.0)))
        assertTrue(throttle.shouldRecord(point(time = 31.0, speed = 8.0)))
        assertTrue(throttle.shouldRecord(point(lat = 50.0003, speed = 8.0)))
        assertFalse(throttle.shouldRecord(point(heading = 9.0, speed = 8.0)))
        assertTrue(throttle.shouldRecord(point(heading = 10.0, speed = 8.0)))
    }

    @Test fun slowSpeedUsesAWiderGateAndFastSpeedATighterOne() {
        val slow = TrackThrottle()
        slow.recorded(point())
        assertFalse(slow.shouldRecord(point(lat = 50.0003)))
        assertTrue(slow.shouldRecord(point(lat = 50.001)))
        val fast = TrackThrottle()
        fast.recorded(point(speed = 20.0))
        assertTrue(fast.shouldRecord(point(lat = 50.0003, speed = 20.0)))
        assertFalse(fast.shouldRecord(point(heading = 5.0, speed = 20.0)))
        assertTrue(fast.shouldRecord(point(heading = 6.0, speed = 20.0)))
        val crawl = TrackThrottle()
        crawl.recorded(point(speed = 2.0))
        assertFalse(crawl.shouldRecord(point(heading = 30.0, speed = 2.0)))
        assertTrue(crawl.shouldRecord(point(lat = 50.0004, heading = 30.0, speed = 2.0)))
    }

    @Test fun slowTurnOverEightMetersRecordsAndACourseGlitchDoesNot() {
        val throttle = TrackThrottle()
        throttle.recorded(point(speed = 2.0))
        val moved = distanceMeters(50.0, 30.0, 50.00018, 30.0)
        assertTrue(moved >= 8.0 && moved < 30.0, "moved was $moved")
        assertTrue(throttle.shouldRecord(point(lat = 50.00018, heading = 30.0, speed = 2.0)))
        assertFalse(throttle.shouldRecord(point(heading = 30.0, speed = 2.0)))
    }

    @Test fun slowGnssCapsDistanceAtFortyMetersAndIntervalAtThirtySeconds() {
        val far = latitudeNorth(47.0)
        val mid = latitudeNorth(37.0)
        val near = latitudeNorth(22.0)
        val farMoved = distanceMeters(50.0, 30.0, far, 30.0)
        val midMoved = distanceMeters(50.0, 30.0, mid, 30.0)
        val nearMoved = distanceMeters(50.0, 30.0, near, 30.0)
        assertTrue(farMoved >= 45.0 && farMoved < 50.0, "far was $farMoved")
        assertTrue(midMoved >= 35.0 && midMoved < 40.0, "mid was $midMoved")
        assertTrue(nearMoved >= 20.0 && nearMoved < 25.0, "near was $nearMoved")

        fun record(speed: Double, lat: Double, elapsed: Double, source: LocationSource): Boolean {
            val throttle = TrackThrottle()
            throttle.recorded(point(speed = speed, source = source))
            return throttle.shouldRecord(point(time = 1.0 + elapsed, lat = lat, speed = speed, source = source))
        }

        assertTrue(record(2.0, far, 25.0, LocationSource.fused))
        assertFalse(record(2.0, near, 10.0, LocationSource.fused))
        assertFalse(record(2.0, mid, 25.0, LocationSource.fused))
        assertTrue(record(2.0, mid, 30.0, LocationSource.fused))
        assertFalse(record(2.0, near, 30.0, LocationSource.fused))
        assertFalse(record(0.4, far, 25.0, LocationSource.fused))
        assertTrue(record(0.5, far, 25.0, LocationSource.fused))
        assertTrue(record(3.0, far, 25.0, LocationSource.fused))
        assertFalse(record(4.0, far, 25.0, LocationSource.fused))
        assertFalse(record(2.0, far, 25.0, LocationSource.deadReckoning))
        assertTrue(record(2.0, far, 25.0, LocationSource.gps))
    }

    @Test fun bearingDifferenceWrapsAcrossNorth() {
        val throttle = TrackThrottle()
        throttle.recorded(point(heading = 359.0, speed = 10.0))
        assertFalse(throttle.shouldRecord(point(heading = 1.0, speed = 10.0)))
    }

    @Test fun departureBrakeAndGnssRecoveryRecordImmediately() {
        val throttle = TrackThrottle()
        throttle.recorded(point())
        assertFalse(throttle.shouldRecord(point(time = 2.0, speed = 1.5)))
        assertFalse(throttle.shouldRecord(point(time = 2.0, speed = 2.0)))
        assertTrue(throttle.shouldRecord(point(time = 2.0, lat = 50.0004, speed = 2.0)))
        throttle.recorded(point(speed = 20.0))
        assertFalse(throttle.shouldRecord(point(time = 2.0, speed = 16.0)))
        assertTrue(throttle.shouldRecord(point(time = 2.0, speed = 15.0)))
        throttle.recorded(point(source = LocationSource.deadReckoning))
        assertTrue(throttle.shouldRecord(point(time = 2.0, source = LocationSource.gps)))
        throttle.recorded(point())
        assertTrue(throttle.shouldRecord(point(time = 2.0, source = LocationSource.stationary)))
        throttle.recorded(point(source = LocationSource.stationary))
        assertFalse(throttle.shouldRecord(point(time = 30.999, source = LocationSource.stationary)))
        assertTrue(throttle.shouldRecord(point(time = 31.0, source = LocationSource.stationary)))
        throttle.recorded(point(time = 31.0, source = LocationSource.stationary))
        assertFalse(throttle.shouldRecord(point(time = 60.999, source = LocationSource.stationary)))
        assertTrue(throttle.shouldRecord(point(time = 61.0, source = LocationSource.stationary)))
    }

    @Test fun reportedSpeedWithoutGroundTrackDoesNotRecord() {
        val throttle = TrackThrottle()
        throttle.recorded(point(speed = 4.0))
        assertFalse(throttle.shouldRecord(point(time = 61.0, lat = 50.0002, speed = 4.0)))
        assertTrue(throttle.shouldRecord(point(time = 31.0, lat = 50.002, speed = 8.0)))
    }

    @Test fun accuracyCollapseAndRecoveryRecordImmediately() {
        val throttle = TrackThrottle()
        throttle.recorded(point(accuracy = 10.0))
        assertTrue(throttle.shouldRecord(point(time = 2.0, accuracy = 50.0)))
        throttle.recorded(point(accuracy = 60.0))
        assertFalse(throttle.shouldRecord(point(time = 2.0, accuracy = 40.0)))
        assertTrue(throttle.shouldRecord(point(time = 2.0, accuracy = 20.0)))
    }

    @Test fun flushIntervalFollowsTheSameSpeedScale() {
        val throttle = TrackThrottle()
        assertEquals(30.0, throttle.flushIntervalSeconds(0.0))
        assertEquals(20.0, throttle.flushIntervalSeconds(4.0))
        assertEquals(10.0, throttle.flushIntervalSeconds(8.0))
        assertEquals(5.0, throttle.flushIntervalSeconds(20.0))
        assertEquals(30.0, throttle.flushIntervalSeconds(0.0, stationary = true))
        assertEquals(30.0, throttle.flushIntervalSeconds(0.0, stationary = false))
        val debug = TrackThrottle(TrackerConfig(stationaryIntervalSeconds = 5.0))
        debug.recorded(point(source = LocationSource.stationary))
        assertFalse(debug.shouldRecord(point(time = 5.999, source = LocationSource.stationary)))
        assertTrue(debug.shouldRecord(point(time = 6.0, source = LocationSource.stationary)))
        assertEquals(5.0, debug.flushIntervalSeconds(0.0, stationary = true))
        assertEquals(30.0, debug.flushIntervalSeconds(0.0, stationary = false))
        assertFailsWith<IllegalArgumentException> { TrackerConfig(stationaryIntervalSeconds = 0.0) }
    }
}

class StopReacquisitionTests {
    private fun fix(time: Double, latitude: Double = 50.0, observedAtMs: Long = (time * 1000).toLong()) =
        LocationFix(latitude, 30.0, 5.0, observedAtMs, time, LocationSource.gps, 0.0)

    @Test fun requiresDistinctConsistentFreshObservations() {
        val recovery = StopReacquisition()
        assertFalse(recovery.observe(fix(1.0)))
        assertFalse(recovery.observe(fix(2.0, observedAtMs = 1_000)))
        assertFalse(recovery.observe(fix(2.0)))
        assertTrue(recovery.observe(fix(3.0)))
    }

    @Test fun implausibleSpikeDoesNotConfirmASeparateCluster() {
        val recovery = StopReacquisition()
        assertFalse(recovery.observe(fix(1.0, latitude = 51.0)))
        assertFalse(recovery.observe(fix(2.0)))
        assertFalse(recovery.observe(fix(3.0)))
        assertTrue(recovery.observe(fix(4.0)))
    }

    @Test fun highFrequencyFixesCanConfirmAfterTheMinimumSpan() {
        val recovery = StopReacquisition()
        for (index in 0..7) {
            assertFalse(recovery.observe(fix(1.0 + index * 0.25)))
        }
        assertTrue(recovery.observe(fix(3.0)))
    }
}

class StopAnchorTests {
    private fun estimate(source: LocationSource = LocationSource.gps) =
        TrackEstimate(50.0, 30.0, 8.0, 0.0, 0.0, 1.0, source)
    private fun fix(time: Double = 2.0, lat: Double = 50.0, accuracy: Double = 8.0, speed: Double = 0.0,
                    lon: Double = 30.0, source: LocationSource = LocationSource.gps) =
        LocationFix(lat, lon, accuracy, (time * 1000).toLong(), time, source, speed)

    @Test fun activeAnchorPublishesTheAnchorCourse() {
        val stop = StopAnchor()
        stop.begin(estimate().copy(bearingDegrees = 25.0))
        assertEquals(25.0, assertNotNull(stop.estimate(31.0)).bearingDegrees, 1e-6)
    }

    @Test fun fixedAnchorDoesNotDriftAndUncertaintyGrows() {
        val stop = StopAnchor()
        stop.begin(estimate())
        repeat(30) { stop.add(estimate().copy(latitude = 50.00001 + (it % 2) * 0.00001)) }
        val held = assertNotNull(stop.estimate(31.0))
        val later = assertNotNull(stop.estimate(61.0))
        assertEquals(50.0, held.latitude, 1e-9)
        assertEquals(held.latitude, later.latitude)
        assertEquals(3.0, later.accuracyMeters - held.accuracyMeters, 1e-8)
        assertTrue(held.accuracyMeters >= 8.0 / 4)
    }

    @Test fun releaseNeedsTwoFastFixesBeyondTheHold() {
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(fix(speed = 1.001)))
        assertNull(stop.confirmDeparture(fix(lat = 50.001)))
        assertNull(stop.confirmDeparture(fix(lat = 51.0, speed = 20.0, source = LocationSource.network)))
        assertNull(stop.confirmDeparture(fix(lat = 50.0003, speed = 1.5).copy(speedAccuracyMps = 0.1)))
        assertEquals(1.5, assertNotNull(
            stop.confirmDeparture(fix(time = 3.0, lat = 50.0005, speed = 1.5)
                .copy(speedAccuracyMps = 0.1)),
        ).speedMps)
    }

    @Test fun unreliableFastSpeedCannotReleaseAStationaryAnchor() {
        val stop = StopAnchor()
        stop.begin(estimate())
        val spike = fix(lat = 50.0005, speed = 20.0).copy(speedAccuracyMps = 8.0)
        assertNull(stop.confirmDeparture(spike))
        assertNull(stop.confirmDeparture(spike.copy(monotonicSeconds = 3.0, observedAtMs = 3_000)))
    }

    @Test fun zeroSpeedMovementReleasesAfterConsistentDisplacedFixes() {
        val stop = StopAnchor()
        stop.begin(estimate())

        assertNull(stop.confirmDeparture(fix(time = 2.0, lat = 50.0005)))
        assertNull(stop.confirmDeparture(fix(time = 7.0, lat = 50.001)))
        assertTrue(assertNotNull(stop.confirmDeparture(fix(time = 12.0, lat = 50.0015))).speedMps > 0.0)
    }

    @Test fun curvedZeroSpeedMovementReleasesWithPositionDerivedSpeed() {
        val stop = StopAnchor()
        stop.begin(estimate())
        val centerLatitude = 50.0005
        val radiusMeters = 20.0
        val metersPerDegreeLongitude = 111_195.0 * cos(centerLatitude * PI / 180.0)
        var departure: DepartureConfirmation? = null

        for (index in 0..4) {
            val angle = index * PI / 4.0
            val northMeters = radiusMeters * cos(angle)
            val eastMeters = radiusMeters * sin(angle)
            departure = stop.confirmDeparture(fix(
                time = 2.0 + index * 5.0,
                lat = centerLatitude + northMeters / 111_195.0,
                lon = 30.0 + eastMeters / metersPerDegreeLongitude,
                accuracy = 5.0,
            ))
        }

        assertTrue(assertNotNull(departure).speedMps > 0.0)
    }

    @Test fun stableDisplacedFixClusterReleasesWithoutReportedSpeed() {
        val stop = StopAnchor()
        stop.begin(estimate())

        assertNull(stop.confirmDeparture(fix(time = 2.0, lat = 50.001)))
        assertNull(stop.confirmDeparture(fix(time = 7.0, lat = 50.001)))
        assertNull(stop.confirmDeparture(fix(time = 12.0, lat = 50.001)))
        assertEquals(0.0, assertNotNull(
            stop.confirmDeparture(fix(time = 17.0, lat = 50.001)),
        ).speedMps)
    }

    @Test fun frequentStableDisplacedFixesReleaseAfterSustainedConfirmation() {
        val stop = StopAnchor()
        stop.begin(estimate())

        for (second in 2..16) {
            assertNull(stop.confirmDeparture(fix(time = second.toDouble(), lat = 50.001)))
        }
        assertEquals(0.0, assertNotNull(
            stop.confirmDeparture(fix(time = 17.0, lat = 50.001)),
        ).speedMps)
    }

    @Test fun isolatedDisplacedFixDoesNotReleaseTheAnchor() {
        val stop = StopAnchor()
        stop.begin(estimate())

        assertNull(stop.confirmDeparture(fix(time = 2.0, lat = 50.001)))
        assertNull(stop.confirmDeparture(fix(time = 7.0)))
        assertNull(stop.confirmDeparture(fix(time = 12.0, lat = 50.001)))
    }

    @Test fun stationaryUncertaintyGrowthIsCapped() {
        val stop = StopAnchor()
        stop.begin(estimate())
        assertEquals(23.0, assertNotNull(stop.estimate(10_000.0)).accuracyMeters, 1e-6)
    }

    @Test fun freshPreciseFixesDoNotInflateTheHeldAccuracy() {
        val stop = StopAnchor()
        stop.begin(estimate())
        val early = assertNotNull(stop.estimate(31.0, corroboratedAt = 30.0))
        val later = assertNotNull(stop.estimate(61.0, corroboratedAt = 60.0))
        assertEquals(early.accuracyMeters, later.accuracyMeters, 1e-8)
        assertTrue(later.accuracyMeters < assertNotNull(stop.estimate(61.0)).accuracyMeters)
    }

    @Test fun anchorMovesGraduallyOnlyTowardMoreAccurateSmoothedEstimates() {
        val stop = StopAnchor()
        stop.begin(estimate())
        stop.add(estimate().copy(latitude = 50.0001, accuracyMeters = 9.0, monotonicSeconds = 2.0))
        stop.add(estimate().copy(latitude = 50.0002, accuracyMeters = 8.0, monotonicSeconds = 3.0))
        assertEquals(50.0, assertNotNull(stop.estimate(3.0, 3.0)).latitude)
        stop.add(estimate().copy(latitude = 50.0003, accuracyMeters = 5.0, monotonicSeconds = 4.0))
        val improved = assertNotNull(stop.estimate(4.0, 4.0))
        assertEquals(50.0, improved.latitude, 1e-9)
        val targetDistance = distanceMeters(50.0, 30.0, 50.0003, 30.0)
        assertEquals(5.0 + targetDistance, improved.accuracyMeters, 1e-6)
        stop.add(estimate().copy(latitude = 50.0004, accuracyMeters = 6.0, monotonicSeconds = 5.0))
        val later = assertNotNull(stop.estimate(9.0, 9.0))
        assertEquals(1.0, distanceMeters(improved.latitude, improved.longitude, later.latitude, later.longitude), 1e-6)
        assertEquals(5.0 + targetDistance - 1.0, later.accuracyMeters, 1e-6)
        val arrived = assertNotNull(stop.estimate(204.0, 204.0))
        assertEquals(50.0003, arrived.latitude, 1e-9)
        assertEquals(5.0, arrived.accuracyMeters, 1e-8)
    }

    @Test fun improvedTargetDuringTransitionHasNoJumpAndFollowsShortestDatelinePath() {
        val stop = StopAnchor()
        stop.begin(estimate().copy(latitude = 0.0, longitude = 179.99999))
        stop.add(estimate().copy(latitude = 0.0, longitude = -179.99999, accuracyMeters = 6.0, monotonicSeconds = 2.0))
        val before = assertNotNull(stop.estimate(7.0, 7.0))
        assertEquals(1.0, distanceMeters(0.0, 179.99999, before.latitude, before.longitude), 1e-6)
        stop.add(estimate().copy(latitude = 0.00001, longitude = -179.99999, accuracyMeters = 5.0, monotonicSeconds = 7.0))
        val after = assertNotNull(stop.estimate(7.0, 7.0))
        assertEquals(0.0, distanceMeters(before.latitude, before.longitude, after.latitude, after.longitude), 1e-6)
        val next = assertNotNull(stop.estimate(12.0, 12.0))
        assertTrue(distanceMeters(after.latitude, after.longitude, next.latitude, next.longitude) <= 1.000001)
        assertTrue(next.accuracyMeters >= 5.0 + distanceMeters(next.latitude, next.longitude, 0.00001, -179.99999) - 1e-6)
    }

    @Test fun refiningAnchorDoesNotHideDeparture() {
        val stop = StopAnchor()
        stop.begin(estimate())
        stop.add(estimate().copy(latitude = 50.0003, accuracyMeters = 5.0, monotonicSeconds = 2.0))
        assertNull(stop.confirmDeparture(fix(time = 3.0, lat = 50.0003, accuracy = 5.0, speed = 1.5)
            .copy(speedAccuracyMps = 0.1)))
        assertEquals(1.5, assertNotNull(
            stop.confirmDeparture(fix(time = 4.0, lat = 50.0003, accuracy = 5.0, speed = 1.5)
                .copy(speedAccuracyMps = 0.1)),
        ).speedMps)
    }

    @Test fun twoPreciseStepsInsideTheHoldReleaseTheAnchor() {
        val first = moving(2.0, 5.0)
        val second = moving(3.0, 20.0)
        assertInsideSteps(first, second)
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(first))
        assertEquals(2.0, assertNotNull(stop.confirmDeparture(second)).speedMps)
        val fused = StopAnchor()
        fused.begin(estimate())
        assertNull(fused.confirmDeparture(first.copy(source = LocationSource.fused)))
        assertEquals(2.0, assertNotNull(
            fused.confirmDeparture(second.copy(source = LocationSource.fused)),
        ).speedMps)
    }

    @Test fun oneFixInsideTheOldHoldDoesNotReleaseTheAnchor() {
        val jump = moving(2.0, 40.0)
        val moved = distanceMeters(50.0, 30.0, jump.latitude, jump.longitude)
        assertTrue(moved > 25.0 && moved < 62.5)
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(jump))
    }

    @Test fun returnToTheAnchorErasesTheInsideCandidate() {
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(moving(2.0, 5.0)))
        assertNull(stop.confirmDeparture(moving(3.0, 0.0)))
        assertNull(stop.confirmDeparture(moving(4.0, 20.0)))
    }

    @Test fun networkFixErasesTheInsideCandidate() {
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(moving(2.0, 5.0)))
        assertNull(stop.confirmDeparture(moving(3.0, 20.0, source = LocationSource.network)))
        assertNull(stop.confirmDeparture(moving(4.0, 20.0)))
    }

    @Test fun reversalInsideTheHoldDoesNotReleaseTheAnchor() {
        val (first, second) = reversedPair()
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(first))
        assertNull(stop.confirmDeparture(second))
    }

    @Test fun speedOfOneMeterPerSecondDoesNotStartTheInsidePair() {
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(moving(2.0, 5.0, speed = 1.0)))
        assertNull(stop.confirmDeparture(moving(3.0, 20.0, speed = 1.0)))
    }

    @Test fun missingSpeedAccuracyDoesNotStartTheInsidePair() {
        val stop = StopAnchor()
        stop.begin(estimate())
        assertNull(stop.confirmDeparture(moving(2.0, 5.0, speedAccuracy = null)))
        assertNull(stop.confirmDeparture(moving(3.0, 20.0, speedAccuracy = null)))
    }

    private fun moving(
        time: Double,
        northMeters: Double,
        eastMeters: Double = 0.0,
        speed: Double = 2.0,
        speedAccuracy: Double? = 0.1,
        source: LocationSource = LocationSource.gps,
    ) = fix(
        time = time,
        lat = 50.0 + northMeters / EARTH_RADIUS_METERS / RADIANS,
        lon = 30.0 + eastMeters / (EARTH_RADIUS_METERS * cos(50.0 * RADIANS)) / RADIANS,
        accuracy = 25.0,
        speed = speed,
        source = source,
    ).copy(speedAccuracyMps = speedAccuracy)

    private fun assertInsideSteps(first: LocationFix, second: LocationFix) {
        val firstDistance = distanceMeters(50.0, 30.0, first.latitude, first.longitude)
        val secondDistance = distanceMeters(50.0, 30.0, second.latitude, second.longitude)
        val step = distanceMeters(first.latitude, first.longitude, second.latitude, second.longitude)
        assertTrue(firstDistance > 0.0 && firstDistance < 8.0)
        assertTrue(secondDistance > firstDistance && secondDistance < 25.0 && secondDistance < 62.5)
        assertTrue(step >= 15.0 - 1e-4 && step < 25.0)
        assertTrue(step >= max(8.0, 0.5 * second.accuracyMeters))
    }

    private fun reversedPair(): Pair<LocationFix, LocationFix> {
        val stepMeters = 16.0
        val bearing = 150.0 * RADIANS
        val north = 5.0 + stepMeters * cos(bearing)
        val east = stepMeters * sin(bearing)
        val first = moving(2.0, 5.0)
        val second = moving(3.0, north, east)
        val firstDistance = distanceMeters(50.0, 30.0, first.latitude, first.longitude)
        val secondDistance = distanceMeters(50.0, 30.0, second.latitude, second.longitude)
        val step = distanceMeters(first.latitude, first.longitude, second.latitude, second.longitude)
        val turn = abs(wrapRadians(
            course(50.0, 30.0, first.latitude, first.longitude) -
                course(first.latitude, first.longitude, second.latitude, second.longitude),
        ))
        assertTrue(secondDistance > firstDistance)
        assertTrue(firstDistance < 25.0 && secondDistance < 25.0)
        assertTrue(step >= 15.0 - 1e-4 && step < 25.0)
        assertTrue(turn > 2.0943951023931953)
        return first to second
    }

    private fun course(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Double {
        val north = (toLat - fromLat) * RADIANS * EARTH_RADIUS_METERS
        val east = wrapRadians((toLon - fromLon) * RADIANS) *
            EARTH_RADIUS_METERS * cos(fromLat * RADIANS)
        return atan2(east, north)
    }
}

class ParkedMotionTests {
    private fun fix(time: Double, lat: Double = 50.0, lon: Double = 30.0, accuracy: Double = 5.0,
                    speed: Double = 1.6) =
        LocationFix(lat, lon, accuracy, (time * 1000).toLong(), time, LocationSource.gps, speed, 0.0)

    @Test fun aStationaryBlobBecomesParkedAndTravelDoesNot() {
        val parked = ParkedMotion()
        assertFalse(parked.observe(fix(1.0)))
        assertFalse(parked.observe(fix(8.0, lat = 50.00005)))
        assertFalse(parked.pinned())
        assertTrue(parked.observe(fix(16.0, lat = 50.00001)))
        val moving = ParkedMotion()
        assertFalse(moving.observe(fix(1.0)))
        assertFalse(moving.observe(fix(16.0, lat = 50.0004)))
        val straight = ParkedMotion()
        assertFalse(straight.observe(fix(1.0, lat = 50.0)))
        assertFalse(straight.observe(fix(8.0, lat = 50.00012)))
        assertFalse(straight.pinned())
    }

    @Test fun confirmedTravelExposesPositionDerivedSpeed() {
        val moving = ParkedMotion()
        assertFalse(moving.observe(fix(1.0, speed = 0.0)))
        assertFalse(moving.observe(fix(5.0, lat = 50.00006, speed = 0.0)))
        assertFalse(moving.observe(fix(9.0, lat = 50.00012, speed = 0.0)))
        assertTrue(assertNotNull(moving.confirmedTravelSpeedMps) > 0.0)
    }

    @Test fun oneAcceptedPositionJumpCannotConfirmTravel() {
        val parked = ParkedMotion()
        assertFalse(parked.observe(fix(1.0, lat = 50.0, speed = 0.0)))
        assertFalse(parked.observe(fix(2.0, lat = 50.00012, speed = 0.0)))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun reversingDopplerPinsAndACurveDoesNot() {
        val noise = ParkedMotion()
        assertFalse(noise.observe(fix(1.0, lat = 50.00003)))
        assertFalse(noise.observe(fix(2.0, lat = 49.99997)))
        assertFalse(noise.observe(fix(3.0, lat = 50.00003)))
        assertTrue(noise.pinned())
        val turn = ParkedMotion()
        assertFalse(turn.observe(fix(1.0, lat = 50.0, speed = 2.0)))
        assertFalse(turn.observe(fix(6.0, lat = 50.00008, speed = 2.0)))
        assertFalse(turn.observe(fix(12.0, lat = 50.00008, lon = 30.00008, speed = 2.0)))
        assertFalse(turn.pinned())
        assertFalse(turn.observe(fix(20.0, lat = 50.00002, lon = 30.00012, speed = 2.0)))
    }

    @Test fun inaccurateHighSpeedDoesNotBypassStationaryBlobDetection() {
        val parked = ParkedMotion()
        for (second in 1..16) {
            val offsetMeters = if (second % 2 == 0) 4.0 else -4.0
            val fix = LocationFix(50.0 + offsetMeters / 111_320.0, 30.0, 5.0,
                second * 1_000L, second.toDouble(), LocationSource.gps, 15.0, 0.0,
                speedAccuracyMps = 6.0)
            assertEquals(second == 16, parked.observe(fix))
        }
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun accurateDrivingSpeedDoesNotEnterTheParkedWindow() {
        val moving = ParkedMotion()
        assertFalse(moving.observe(fix(1.0, speed = 15.0).copy(speedAccuracyMps = 0.2)))
        assertFalse(moving.hasSamples())
    }

    @Test fun twoPreciseStepsInsideTheBlobReleaseThePark() {
        val parked = freshPark()
        val first = moving(2.0, 5.0)
        val second = moving(3.0, 20.0)
        assertInsideSteps(first, second)
        assertFalse(parked.observe(first))
        assertNull(parked.confirmedTravelSpeedMps)
        assertFalse(parked.observe(second))
        assertEquals(2.0, parked.confirmedTravelSpeedMps)
        val fused = freshPark()
        assertFalse(fused.observe(first.copy(source = LocationSource.fused)))
        assertFalse(fused.observe(second.copy(source = LocationSource.fused)))
        assertEquals(2.0, fused.confirmedTravelSpeedMps)
    }

    @Test fun oneFixBeyondTheBlobAndInsideTheHoldDoesNotRelease() {
        val parked = freshPark()
        val jump = moving(2.0, 40.0)
        val moved = distanceMeters(50.0, 30.0, jump.latitude, jump.longitude)
        assertTrue(moved > 25.0 && moved < 62.5)
        assertFalse(parked.observe(jump))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun returnToTheAnchorErasesTheParkedCandidate() {
        val parked = freshPark()
        assertFalse(parked.observe(moving(2.0, 5.0)))
        assertFalse(parked.observe(moving(3.0, 0.0)))
        assertFalse(parked.observe(moving(4.0, 20.0)))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun networkFixErasesTheParkedCandidateAndKeepsTheWindow() {
        val parked = freshPark()
        assertFalse(parked.observe(moving(2.0, 5.0)))
        assertTrue(parked.hasSamples())
        assertFalse(parked.observe(moving(3.0, 20.0, source = LocationSource.network)))
        assertTrue(parked.hasSamples())
        assertFalse(parked.observe(moving(4.0, 20.0)))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun reversalInsideTheBlobDoesNotReleaseThePark() {
        val (first, second) = reversedPair()
        val parked = freshPark()
        assertFalse(parked.observe(first))
        assertFalse(parked.observe(second))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun speedOfOneMeterPerSecondDoesNotStartTheParkedPair() {
        val parked = freshPark()
        assertFalse(parked.observe(moving(2.0, 5.0, speed = 1.0)))
        assertFalse(parked.observe(moving(3.0, 20.0, speed = 1.0)))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    @Test fun missingSpeedAccuracyDoesNotStartTheParkedPair() {
        val parked = freshPark()
        assertFalse(parked.observe(moving(2.0, 5.0, speedAccuracy = null)))
        assertFalse(parked.observe(moving(3.0, 20.0, speedAccuracy = null)))
        assertNull(parked.confirmedTravelSpeedMps)
    }

    private fun freshPark(): ParkedMotion {
        val parked = ParkedMotion()
        assertFalse(parked.observe(fix(1.0, speed = 0.0)))
        assertNull(parked.confirmedTravelSpeedMps)
        return parked
    }

    private fun moving(
        time: Double,
        northMeters: Double,
        eastMeters: Double = 0.0,
        speed: Double = 2.0,
        speedAccuracy: Double? = 0.1,
        source: LocationSource = LocationSource.gps,
    ) = LocationFix(
        50.0 + northMeters / EARTH_RADIUS_METERS / RADIANS,
        30.0 + eastMeters / (EARTH_RADIUS_METERS * cos(50.0 * RADIANS)) / RADIANS,
        25.0,
        (time * 1000).toLong(),
        time,
        source,
        speed,
        0.0,
        speedAccuracyMps = speedAccuracy,
    )

    private fun assertInsideSteps(first: LocationFix, second: LocationFix) {
        val firstDistance = distanceMeters(50.0, 30.0, first.latitude, first.longitude)
        val secondDistance = distanceMeters(50.0, 30.0, second.latitude, second.longitude)
        val step = distanceMeters(first.latitude, first.longitude, second.latitude, second.longitude)
        assertTrue(firstDistance > 0.0 && firstDistance < 8.0)
        assertTrue(secondDistance > firstDistance && secondDistance < 25.0 && secondDistance < 62.5)
        assertTrue(step >= 15.0 - 1e-4 && step < 25.0)
        assertTrue(step >= max(8.0, 0.5 * second.accuracyMeters))
    }

    private fun reversedPair(): Pair<LocationFix, LocationFix> {
        val stepMeters = 16.0
        val bearing = 150.0 * RADIANS
        val north = 5.0 + stepMeters * cos(bearing)
        val east = stepMeters * sin(bearing)
        val first = moving(2.0, 5.0)
        val second = moving(3.0, north, east)
        val firstDistance = distanceMeters(50.0, 30.0, first.latitude, first.longitude)
        val secondDistance = distanceMeters(50.0, 30.0, second.latitude, second.longitude)
        val step = distanceMeters(first.latitude, first.longitude, second.latitude, second.longitude)
        val turn = abs(wrapRadians(
            course(50.0, 30.0, first.latitude, first.longitude) -
                course(first.latitude, first.longitude, second.latitude, second.longitude),
        ))
        assertTrue(secondDistance > firstDistance)
        assertTrue(firstDistance < 25.0 && secondDistance < 25.0)
        assertTrue(step >= 15.0 - 1e-4 && step < 25.0)
        assertTrue(turn > 2.0943951023931953)
        return first to second
    }

    private fun course(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): Double {
        val north = (toLat - fromLat) * RADIANS * EARTH_RADIUS_METERS
        val east = wrapRadians((toLon - fromLon) * RADIANS) *
            EARTH_RADIUS_METERS * cos(fromLat * RADIANS)
        return atan2(east, north)
    }
}

class TimeGuardTests {
    @Test fun rejectsNonMonotonicAndNonFiniteRadioEvidence() {
        val guard = TimeGuard()
        assertTrue(guard.evidence(GnssEvidence(2.0, 2000.0)))
        assertFalse(guard.evidence(GnssEvidence(1.0, 1000.0)))
        assertFalse(guard.evidence(GnssEvidence(3.0, 3000.0, meanAgcDb = Double.NaN)))
        assertEquals(2.0, guard.gnss?.monotonicSeconds)
    }

    @Test fun missingOrExpiredReferencesAreExplicitlyUnverified() {
        val guard = TimeGuard()
        assertContains(guard.flags(1.0, 1000, true), "gnssTimeUnverified")
        guard.reference = TimeReference(1000, 1.0, 20.0)
        guard.evidence(GnssEvidence(1.0, 1000.0))
        assertFalse(guard.suspect(2.0))
        assertContains(guard.flags(7.0, 7000, true), "gnssTimeUnverified")
        assertTrue(guard.needsReference(61.0))
    }

    @Test fun checksGnssAgainstMonotonicServerExtrapolation() {
        val guard = TimeGuard()
        guard.reference = TimeReference(100_000, 10.0, 50.0)
        guard.evidence(GnssEvidence(11.0, 104_000.0, 10.0))
        assertTrue(guard.suspect(12.0))
        assertContains(guard.flags(12.0, 999_999, true), "deviceTimeMismatch")
    }

    @Test fun agcAndCn0JumpLatchesInterferenceFlags() {
        val guard = TimeGuard()
        guard.evidence(GnssEvidence(1.0, null, meanAgcDb = -1.0, meanCn0DbHz = 40.0))
        guard.evidence(GnssEvidence(2.0, null, meanAgcDb = -8.0, meanCn0DbHz = 29.0))
        assertContains(guard.flags(2.0, 2000, true), "SUSPECTED_INTERFERENCE")
        assertContains(guard.flags(2.0, 2000, true), "SUSPECTED_SPOOFING")
        assertContains(guard.flags(2.0, 2000, true), "suspectedInterference")
        assertContains(guard.flags(2.0, 2000, true), "suspectedSpoofing")
    }

    @Test fun strongCn0IsFreshOnlyBesideTheFix() {
        val guard = TimeGuard()
        assertFalse(guard.evidence(GnssEvidence(1.0, null, strongCn0DbHz = Double.NaN)))
        assertTrue(guard.evidence(GnssEvidence(10.0, null, strongCn0DbHz = 22.0)))
        assertEquals(22.0, guard.strongCn0(10.0))
        assertEquals(22.0, guard.strongCn0(12.0))
        assertEquals(22.0, guard.strongCn0(9.0))
        assertNull(guard.strongCn0(13.0))
        assertNull(guard.strongCn0(8.0))
    }
}
