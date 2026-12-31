package com.exkmptracker.bloc

import com.exkmptracker.model.*
import com.exkmptracker.ports.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TrackerBlocTests {
    private val session = TrackingSession.fromConfirmedShift("session", "driver", "brand")

    private class Clock : TrackerClock {
        var now = 1.0
        override fun wallTimeMs() = (now * 1000).toLong()
        override fun monotonicSeconds() = now
    }

    private class Queue : TrackQueue {
        val points = mutableMapOf<TrackingIdentity, MutableList<TrackPoint>>()
        var failAppend = false
        override suspend fun append(identity: TrackingIdentity, point: TrackPoint) {
            check(!failAppend) { "Disk full" }
            points.getOrPut(identity) { mutableListOf() }.add(point)
        }
        override suspend fun peek(identity: TrackingIdentity, limit: Int) = points[identity].orEmpty().take(limit)
        override suspend fun acknowledge(identity: TrackingIdentity, ids: List<String>) {
            val queue = points.getValue(identity)
            check(queue.take(ids.size).map { it.id } == ids)
            repeat(ids.size) { queue.removeAt(0) }
        }
        override suspend fun size(identity: TrackingIdentity) = points[identity].orEmpty().size.toLong()
    }

    private class Transport : TrackingTransport {
        var accepted: ((List<TrackPoint>) -> List<String>) = { points -> points.map { it.id } }
        var beforeResponse: (suspend () -> Unit)? = null
        var calls = 0
        val batches = mutableListOf<List<TrackPoint>>()
        override suspend fun serverTime(session: TrackingSession) = ServerTime(1000)
        override suspend fun ingest(session: TrackingSession, points: List<TrackPoint>): List<String> {
            calls++
            batches.add(points.toList())
            beforeResponse?.invoke()
            return accepted(points)
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        config: TrackerConfig = TrackerConfig(),
        matcher: MapMatcher? = null,
    ) {
        val clock = Clock()
        val queue = Queue()
        val transport = Transport()
        val logged = mutableListOf<String>()
        var nextId = 0
        val bloc = TrackerBloc(scope, clock, queue, transport,
            object : PointIdGenerator { override fun newId() = (++nextId).toString(16).padStart(32, '0') },
            object : TrackerLogger { override fun error(message: String, cause: Throwable?) { logged.add(message) } },
            object : SensorController { override fun setStationary(stationary: Boolean) {} },
            config = config, mapMatcher = matcher)
        fun fix(time: Double = clock.now, source: LocationSource = LocationSource.gps) {
            bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0,
                (time * 1000).toLong(), time, source, 0.0, 0.0)))
        }
        fun gps(time: Double, lat: Double, lon: Double, speed: Double, heading: Double = 0.0,
            source: LocationSource = LocationSource.gps,
        ) {
            clock.now = time
            bloc.dispatch(TrackerEvent.Position(LocationFix(
                lat, lon, 5.0, (time * 1000).toLong(), time, source, speed, heading,
                speedAccuracyMps = 0.1, bearingAccuracyDegrees = 1.0,
            )))
        }
        fun sample(time: Double, yaw: Double, along: Double? = null, magnitude: Double = 0.3) {
            clock.now = time
            bloc.dispatch(TrackerEvent.Motion(MotionSample(
                time, 0.0, yaw, magnitude, alongTrackSpeedMps = along,
            )))
        }
    }

    private fun northOf(lat: Double, meters: Double) =
        lat + meters / com.exkmptracker.filter.EARTH_RADIUS_METERS / com.exkmptracker.filter.RADIANS

    private fun eastOf(lat: Double, lon: Double, meters: Double) =
        lon + meters / (com.exkmptracker.filter.EARTH_RADIUS_METERS *
            kotlin.math.cos(lat * com.exkmptracker.filter.RADIANS).coerceAtLeast(1e-8)) /
            com.exkmptracker.filter.RADIANS

    private fun courseDelta(from: Double, to: Double): Double {
        val turn = kotlin.math.abs(to - from) % 360.0
        return kotlin.math.min(turn, 360.0 - turn)
    }

    private suspend fun Fixture.points() = transport.batches.flatten() + queue.peek(session.identity, 200)

    @Test fun sensorsDoNotRecordBeforeConfirmedSession() = runTest {
        val f = Fixture(backgroundScope)
        f.fix()
        runCurrent()
        assertFalse(f.bloc.state.value.running)
        assertEquals(0, f.queue.size(session.identity))
    }

    @Test fun rejectsStaleFutureAndRedundantNetworkFixes() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix(time = -10.0)
        runCurrent()
        assertContains(assertNotNull(f.bloc.state.value.rejection), "age")
        f.fix(time = 4.0)
        runCurrent()
        assertEquals(0, f.bloc.state.value.acceptedFixes)
        f.fix()
        runCurrent()
        f.clock.now = 2.0
        f.fix(source = LocationSource.network)
        runCurrent()
        assertEquals(1, f.bloc.state.value.acceptedFixes)
        assertEquals(1, f.bloc.state.value.networkFixes)
    }

    @Test fun appendFailureDoesNotAdvanceThrottle() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.queue.failAppend = true
        f.fix()
        runCurrent()
        assertEquals(0, f.queue.size(session.identity))
        assertEquals(0.0, f.bloc.state.value.statistics.trackMeters)
        assertEquals(0.0, f.bloc.state.value.statistics.stationaryTrackMeters)
        assertNotNull(f.bloc.state.value.error)
        f.queue.failAppend = false
        f.clock.now = 2.0
        f.fix()
        runCurrent()
        assertEquals(1, f.queue.size(session.identity))
        assertEquals(0.0, f.queue.peek(session.identity, 1).single().trackIncrementMeters)
    }

    @Test fun acknowledgesOnlyAcceptedFifoPrefix() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 120.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.002, 30.0, 5.0, 120_000, 120.0,
            LocationSource.gps, 8.0, 0.0)))
        runCurrent()
        f.clock.now = 239.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.004, 30.0, 5.0, 239_000, 239.0,
            LocationSource.gps, 8.0, 0.0)))
        runCurrent()
        val original = f.queue.peek(session.identity, 100)
        assertEquals(3, original.size)
        assertEquals(0.0, original.first().trackIncrementMeters)
        original.zipWithNext { previous, point ->
            val distance = com.exkmptracker.filter.distanceMeters(previous.smoothedLatitude, previous.smoothedLongitude,
                point.smoothedLatitude, point.smoothedLongitude)
            assertEquals(distance, assertNotNull(point.trackIncrementMeters), 1e-9)
            assertEquals(0.0, point.phantomIncrementMeters)
        }
        assertEquals(original.sumOf { assertNotNull(it.trackIncrementMeters) }, f.bloc.state.value.statistics.trackMeters, 1e-9)
        f.transport.accepted = { listOf(it[0].id, it[2].id) }
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(original.drop(1).map { it.id }, f.queue.peek(session.identity, 100).map { it.id })
    }

    @Test fun unacceptedHeadOrForeignAcceptedIdLeavesQueueUntouched() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.transport.accepted = { emptyList() }
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(1, f.queue.size(session.identity))
        assertNotNull(f.bloc.state.value.error)
        f.clock.now += 10
        f.transport.accepted = { listOf("foreign") }
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(1, f.queue.size(session.identity))
    }

    @Test fun slowNetworkDoesNotBlockSensorEvents() = runTest {
        val f = Fixture(backgroundScope)
        val response = CompletableDeferred<Unit>()
        f.transport.beforeResponse = { response.await() }
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        f.clock.now = 2.0
        f.fix()
        runCurrent()
        assertEquals(2, f.bloc.state.value.acceptedFixes)
        response.complete(Unit)
        runCurrent()
        assertEquals(0, f.queue.size(session.identity))
    }

    @Test fun sessionChangeCannotAcknowledgeOldOwnersPoints() = runTest {
        val f = Fixture(backgroundScope)
        val response = CompletableDeferred<Unit>()
        f.transport.beforeResponse = { withContext(NonCancellable) { response.await() } }
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        val newSession = TrackingSession.fromConfirmedShift("newSession", "newDriver", "brand")
        f.bloc.dispatch(TrackerEvent.Start(newSession))
        runCurrent()
        response.complete(Unit)
        runCurrent()
        assertEquals(1, f.queue.size(session.identity))
        assertEquals(newSession.identity, f.bloc.state.value.identity)
    }

    @Test fun sameIdentityStartDoesNotResetFilterOrThrottle() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.bloc.dispatch(TrackerEvent.Start(session.copy(sessionId = "refreshed")))
        f.clock.now = 2.0
        f.fix()
        runCurrent()
        assertEquals(2, f.bloc.state.value.acceptedFixes)
        assertEquals(1, f.queue.size(session.identity))
    }

    @Test fun brandChangeUsesAnotherQueueEvenForSameDriver() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        val otherBrand = session.copy(identity = TrackingIdentity("driver", "other-brand"))
        f.bloc.dispatch(TrackerEvent.Start(otherBrand))
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(1, f.queue.size(session.identity))
        assertEquals(0, f.transport.calls)
        assertEquals(otherBrand.identity, f.bloc.state.value.identity)
    }

    @Test fun stationaryHoldPreventsNoiseAndRestoresMotionOnWake() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.fix()
        runCurrent()
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        repeat(3) { i ->
            f.clock.now = 2.0 + i / 10.0
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(f.clock.now, 0.0, 0.0, 1.0)))
            runCurrent()
        }
        runCurrent()
        assertEquals(Activity.UNKNOWN, f.bloc.state.value.activity)
    }

    @Test fun stationaryPointsAreRecordedAndUploadedEveryThirtySeconds() = runTest {
        assertStationaryCadence(TrackerConfig(), 30)
    }

    @Test fun stationaryPointsAreRecordedAndUploadedEveryFiveSeconds() = runTest {
        assertStationaryCadence(TrackerConfig(stationaryIntervalSeconds = 5.0), 5)
    }

    private suspend fun TestScope.assertStationaryCadence(config: TrackerConfig, interval: Int) {
        val f = Fixture(backgroundScope, config)
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.fix()
        runCurrent()
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)

        for (second in 1..1 + interval * 3) {
            f.clock.now = second.toDouble()
            f.bloc.dispatch(TrackerEvent.Tick)
            runCurrent()
        }

        val points = f.transport.batches.flatten().filter { it.source == LocationSource.stationary }
        assertEquals((0..3).map { (1L + it * interval) * 1_000L }, points.map { it.deviceTimeMs })
        val rawBackedPoints = points.filter { it.rawLatitude != null }
        val syntheticPoints = points.filter { it.rawLatitude == null }
        assertTrue(rawBackedPoints.isNotEmpty())
        assertTrue(rawBackedPoints.all {
            it.rawLatitude == 50.0 && it.rawLongitude == 30.0 && it.rawAccuracyMeters == 5.0
        })
        assertTrue(rawBackedPoints.all { it.observedAtMs == 1_000L })
        assertTrue(syntheticPoints.isNotEmpty())
        assertTrue(syntheticPoints.all { it.observedAtMs == it.deviceTimeMs })
        assertTrue(syntheticPoints.all { "rawFixStale" in it.flags })
        assertEquals(4, f.transport.batches.size)
        assertTrue(f.transport.batches.all { it.size == 1 })
        assertEquals(0, f.queue.size(session.identity))
    }

    @Test fun stationaryHeartbeatUsesImprovedFilteredPosition() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 20.0, 1000, 1.0,
            LocationSource.gps, 0.0, 0.0)))
        runCurrent()
        val initial = assertNotNull(f.bloc.state.value.estimate)
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()

        f.clock.now = 2.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00001, 30.0, 4.0, 2000, 2.0,
            LocationSource.gps, 0.0, 0.0)))
        runCurrent()
        val improved = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(initial.latitude, improved.latitude, 1e-9)

        f.clock.now = 31.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        val heartbeat = f.transport.batches.flatten().last()
        assertEquals(LocationSource.stationary, heartbeat.source)
        assertNotEquals(improved.latitude, heartbeat.smoothedLatitude)
        assertNull(heartbeat.rawLatitude)
        assertNull(heartbeat.rawLongitude)
        assertNull(heartbeat.rawAccuracyMeters)
        assertEquals(heartbeat.deviceTimeMs, heartbeat.observedAtMs)
        assertContains(heartbeat.flags, "rawFixStale")
        assertEquals(31_000L, heartbeat.deviceTimeMs)
        assertEquals(0, f.queue.size(session.identity))
    }

    @Test fun stationaryUploadedCoordinatesMoveAtMostOneMeterPerFiveSeconds() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(stationaryIntervalSeconds = 5.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 20.0, 1_000L, 1.0,
            LocationSource.gps, 0.0, 0.0)))
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        f.clock.now = 2.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00009, 30.0, 4.0, 2_000L, 2.0,
            LocationSource.gps, 0.0, 0.0)))
        runCurrent()
        for (second in listOf(6.0, 11.0, 16.0)) {
            f.clock.now = second
            f.bloc.dispatch(TrackerEvent.Tick)
            runCurrent()
        }
        val points = f.transport.batches.flatten().filter { it.source == LocationSource.stationary }
        assertEquals(4, points.size)
        val distances = points.zipWithNext { a, b ->
            com.exkmptracker.filter.distanceMeters(a.smoothedLatitude, a.smoothedLongitude,
                b.smoothedLatitude, b.smoothedLongitude)
        }
        assertTrue(distances.any { it > 0.1 })
        assertTrue(distances.all { it <= 1.000001 })
        points.drop(1).zip(distances).forEach { (point, distance) ->
            assertEquals(distance, assertNotNull(point.trackIncrementMeters), 1e-9)
            assertEquals(distance, assertNotNull(point.phantomIncrementMeters), 1e-9)
        }
        assertTrue(points.drop(1).dropLast(1).all {
            it.rawLatitude == 50.00009 && it.observedAtMs == 2_000L
        })
        assertNull(points.last().rawLatitude)
        assertEquals(points.last().deviceTimeMs, points.last().observedAtMs)
    }

    @Test fun stationaryRecordingUsesLatestAcceptedRawFixAndPreservesObservationTime() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(stationaryIntervalSeconds = 5.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.fix()
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()

        f.clock.now = 5.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00001, 30.0, 4.0, 4_500L, 5.0,
            LocationSource.gps, 0.0, 0.0)))
        runCurrent()
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00002, 30.0, 150.0, 5_000L, 5.0,
            LocationSource.gps, 0.0, 0.0)))
        runCurrent()
        f.clock.now = 6.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        f.clock.now = 11.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()

        val points = f.transport.batches.flatten()
        assertEquals(3, points.size)
        for (point in points.drop(1)) {
            assertEquals(50.00001, point.rawLatitude)
            assertEquals(30.0, point.rawLongitude)
            assertEquals(4.0, point.rawAccuracyMeters)
            assertEquals(4_500L, point.observedAtMs)
            assertTrue(point.deviceTimeMs > point.observedAtMs)
        }
    }

    @Test fun stationaryTicksDoNotReuseStaleRawFixes() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(stationaryIntervalSeconds = 5.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()

        f.clock.now = 12.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()

        val point = f.transport.batches.flatten().last()
        assertEquals(LocationSource.stationary, point.source)
        assertNull(point.rawLatitude)
        assertNull(point.rawLongitude)
        assertNull(point.rawAccuracyMeters)
        assertEquals(point.deviceTimeMs, point.observedAtMs)
        assertContains(point.flags, "rawFixStale")
    }

    @Test fun expiredStopReacquiresWithoutConnectingOrCountingTheMissingRoute() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(stationaryIntervalSeconds = 5.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertEquals(Activity.STILL, f.bloc.state.value.activity)

        f.clock.now = 121.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertNull(f.bloc.state.value.estimate)
        assertTrue(f.bloc.state.value.locationStale)
        val beforeRecovery = f.transport.batches.flatten().size + f.queue.peek(session.identity, 100).size
        f.clock.now = 122.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(beforeRecovery, f.transport.batches.flatten().size + f.queue.peek(session.identity, 100).size)

        for (second in 123..125) {
            f.clock.now = second.toDouble()
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(
                50.03, 30.0, 3.0, second * 1000L, second.toDouble(),
                LocationSource.gps, 0.0, 0.0,
            )))
            runCurrent()
        }
        val points = f.transport.batches.flatten() + f.queue.peek(session.identity, 100)
        val recovered = points.takeLast(3)
        assertEquals(3, recovered.size)
        assertTrue(recovered.take(2).all {
            it.trackIncrementMeters == null && "positionUnconfirmed" in it.flags && "routeBreak" in it.flags
        })
        assertTrue(recovered.all { it.smoothedLatitude > 50.02 })
        assertFalse("positionUnconfirmed" in recovered.last().flags)
        assertFalse("routeBreak" in recovered.last().flags)
        val increment = assertNotNull(recovered.last().trackIncrementMeters)
        assertTrue(increment > 2_000.0)
        assertEquals(increment, f.bloc.state.value.statistics.trackMeters, 1.0)
        assertFalse(f.bloc.state.value.locationStale)
    }

    @Test fun throttleGapKeepsMileageWhenBothFixesArePrecise() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 121.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.002, 30.0, 5.0, 121_000L, 121.0, LocationSource.gps, 8.0, 0.0,
        )))
        runCurrent()
        val points = f.queue.peek(session.identity, 100)
        assertEquals(2, points.size)
        assertFalse("routeBreak" in points.last().flags)
        val increment = assertNotNull(points.last().trackIncrementMeters)
        assertTrue(increment > 200.0)
        assertEquals(increment, f.bloc.state.value.statistics.trackMeters, 1e-6)
    }

    @Test fun predictionHorizonKeepsALegalChord() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 182.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.002, 30.0, 5.0, 182_000L, 182.0, LocationSource.gps, 8.0, 0.0,
        )))
        runCurrent()
        val points = f.queue.peek(session.identity, 100)
        assertEquals(2, points.size)
        assertFalse("routeBreak" in points.last().flags)
        val increment = assertNotNull(points.last().trackIncrementMeters)
        assertTrue(increment > 200.0)
        assertEquals(increment, f.bloc.state.value.statistics.trackMeters, 1e-6)
    }

    @Test fun chordFasterThanTheVehicleOmitsMileage() = runTest {
        val f = Fixture(backgroundScope, matcher = object : MapMatcher {
            override suspend fun match(estimate: TrackEstimate) =
                if (estimate.monotonicSeconds > 100.0) estimate.copy(latitude = 50.2) else estimate
        })
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 121.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.002, 30.0, 5.0, 121_000L, 121.0, LocationSource.gps, 8.0, 0.0,
        )))
        runCurrent()
        val points = f.queue.peek(session.identity, 100)
        assertEquals(2, points.size)
        assertContains(points.last().flags, "routeBreak")
        assertNull(points.last().trackIncrementMeters)
        assertEquals(0.0, f.bloc.state.value.statistics.trackMeters)
    }

    @Test fun longStopTransitionPublishesTheRawFix() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        f.clock.now = 171.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.09, 30.0, 5.0, 171_000L, 171.0, LocationSource.gps, 0.0, 0.0,
        )))
        runCurrent()
        val point = f.queue.peek(session.identity, 10).last()
        assertEquals(50.09, assertNotNull(point.rawLatitude), 1e-9)
        assertEquals(50.09, point.smoothedLatitude, 1e-4)
        assertTrue(point.smoothedAccuracyMeters < 100.0)
        assertContains(point.flags, "positionUnconfirmed")
        assertContains(point.flags, "routeBreak")
        assertNull(point.trackIncrementMeters)
    }

    @Test fun shortStopTransitionKeepsTheCrawl() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        f.clock.now = 21.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.00027, 30.0, 5.0, 21_000L, 21.0, LocationSource.gps, 0.0, 0.0,
        )))
        runCurrent()
        val point = f.queue.peek(session.identity, 10).last()
        assertEquals(50.00027, assertNotNull(point.rawLatitude), 1e-9)
        assertTrue(point.smoothedLatitude < 50.0001)
        assertFalse("routeBreak" in point.flags)
    }

    @Test fun rejectedFixesLeaveOneMarkedPointAfterTheHorizon() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 182.0
        val rejected = LocationFix(50.001, 30.0, 5.0, 182_000L, 182.0, LocationSource.gps, 80.0, 0.0)
        f.bloc.dispatch(TrackerEvent.Position(rejected))
        f.bloc.dispatch(TrackerEvent.Position(rejected))
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        val points = f.transport.batches.flatten() + f.queue.peek(session.identity, 10)
        assertEquals(2, points.size)
        assertContains(points.last().flags, "positionUnconfirmed")
        assertContains(points.last().flags, "routeBreak")
        assertNull(points.last().trackIncrementMeters)
        assertEquals(50.001, assertNotNull(points.last().rawLatitude), 1e-9)
        assertEquals(0.0, points.last().speedMps)
        assertEquals(1, f.logged.count { it.startsWith("Rejected fix:") })
    }

    @Test fun rejectedFixesFollowTheThrottleInsteadOfTheHorizon() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        fun rejectAt(time: Double, latitude: Double) {
            f.clock.now = time
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(
                latitude, 30.0, 5.0, (time * 1000).toLong(), time, LocationSource.gps, 80.0, 0.0,
            )))
            runCurrent()
        }
        rejectAt(31.0, 50.0001)
        rejectAt(40.0, 50.0002)
        rejectAt(62.0, 50.0003)
        val marked = f.queue.peek(session.identity, 10).filter { "positionUnconfirmed" in it.flags }
        assertEquals(2, marked.size)
        assertTrue(marked.all { it.trackIncrementMeters == null && it.speedMps == 0.0 && "routeBreak" in it.flags })
        assertEquals(0.0, f.bloc.state.value.statistics.trackMeters)
    }

    @Test fun gnssTimeDisagreeingWithTheServerStaysInTheTrack() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        f.bloc.dispatch(TrackerEvent.Gnss(GnssEvidence(
            monotonicSeconds = f.clock.now,
            utcTimeMs = 60_000.0,
            uncertaintyMs = 0.0,
        )))
        f.fix()
        runCurrent()
        val point = f.queue.peek(session.identity, 10).single()
        assertContains(point.flags, "gnssTimeUnverified")
        assertEquals(1L, f.bloc.state.value.acceptedFixes)
        assertFalse(f.logged.any { it.startsWith("Rejected fix:") })
    }

    @Test fun accuracyAboveTheCapKeepsALegalChord() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(maxEstimateAccuracyMeters = 1.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 40.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.002, 30.0, 5.0, 40_000L, 40.0, LocationSource.gps, 8.0, 0.0,
        )))
        runCurrent()
        val point = f.queue.peek(session.identity, 10).last()
        assertTrue(point.smoothedAccuracyMeters > 1.0)
        val increment = assertNotNull(point.trackIncrementMeters)
        assertTrue(increment > 200.0)
        assertFalse("routeBreak" in point.flags)
        assertEquals(increment, f.bloc.state.value.statistics.trackMeters, 1e-6)
    }

    @Test fun rawObservationTimestampIsRebasedWhenItDisagreesWithMonotonicTime() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.clock.now = 600.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(
            50.0, 30.0, 5.0, observedAtMs = 0L, monotonicSeconds = 600.0,
            source = LocationSource.gps, speedMps = 0.0, bearingDegrees = 0.0,
        )))
        runCurrent()

        val point = f.queue.peek(session.identity, 10).single()
        assertEquals(point.deviceTimeMs, point.observedAtMs)
        assertContains(point.flags, "rawObservationTimeRebased")
    }

    @Test fun stationaryPositionEventRecordsItsRawFixWhenIntervalIsDue() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(stationaryIntervalSeconds = 5.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.fix()
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        f.clock.now = 6.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00001, 30.0, 4.0, 5_500L, 6.0,
            LocationSource.gps, 0.0, 0.0)))
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        val point = f.transport.batches.flatten().last()
        assertEquals(LocationSource.stationary, point.source)
        assertEquals(50.00001, point.rawLatitude)
        assertEquals(4.0, point.rawAccuracyMeters)
        assertEquals(5_500L, point.observedAtMs)
    }

    @Test fun parkedColdStartDoesNotRequireMovingCourseToDetectQuietImu() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, null, null, 0.01)))
        }
        f.fix()
        runCurrent()
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
    }

    @Test fun walkingStepsRequireFreshObservationAndCannotDoubleCountFreshGnss() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.WALKING))
        f.fix()
        f.bloc.dispatch(TrackerEvent.Motion(MotionSample(1.0, 0.0, 0.0, 0.3, compassDegrees = 90.0)))
        f.bloc.dispatch(TrackerEvent.Steps(1, 1.0))
        runCurrent()
        assertEquals(LocationSource.gps, f.bloc.state.value.estimate?.source)
        f.clock.now = 4.0
        f.bloc.dispatch(TrackerEvent.Motion(MotionSample(4.0, 0.0, 0.0, 0.3, compassDegrees = 90.0)))
        f.bloc.dispatch(TrackerEvent.Steps(10, 1.0))
        runCurrent()
        assertContains(assertNotNull(f.bloc.state.value.rejection), "Stale step")
        f.bloc.dispatch(TrackerEvent.Steps(1, 4.0))
        runCurrent()
        val estimated = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(LocationSource.deadReckoning, estimated.source)
        assertEquals(0.75, com.exkmptracker.filter.distanceMeters(50.0, 30.0,
            estimated.latitude, estimated.longitude), 0.001)
    }

    @Test fun stillBeforeFirstFixDoesNotPreventInitialPosition() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        f.fix()
        runCurrent()
        assertEquals(1, f.bloc.state.value.acceptedFixes)
        assertEquals(Activity.STILL, f.bloc.state.value.activity)
        assertEquals(1, f.queue.size(session.identity))
    }

    @Test fun oneSlowSampleAfterDrivingDoesNotAnchor() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 12.0, 0.0, speedAccuracyMps = 0.1)))
        runCurrent()
        val continued = 50.0 + 12.0 * 3.2 / 6_371_000.0 * 180.0 / kotlin.math.PI
        f.clock.now = 4.2
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(3.3 + i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(continued, 30.0, 5.0, 4200, 4.2,
            LocationSource.gps, 0.0, 0.0, speedAccuracyMps = 0.1)))
        runCurrent()
        assertEquals(LocationSource.gps, f.bloc.state.value.estimate?.source)
        f.clock.now = 6.0
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(5.1 + i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(continued, 30.0, 5.0, 6000, 6.0,
            LocationSource.gps, 0.1, 0.0, speedAccuracyMps = 0.1)))
        runCurrent()
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
    }

    @Test fun stillFollowsAMovingFixInsteadOfDroppingIt() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.fix()
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        f.clock.now = 3.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00011, 30.0, 8.0, 3000, 3.0,
            LocationSource.gps, 2.0, 0.0)))
        runCurrent()
        f.clock.now = 4.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00022, 30.0, 8.0, 4000, 4.0,
            LocationSource.gps, 2.0, 0.0)))
        runCurrent()
        assertEquals(Activity.STILL, f.bloc.state.value.activity)
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
        f.clock.now = 5.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00033, 30.0, 8.0, 5000, 5.0,
            LocationSource.gps, 2.0, 0.0)))
        runCurrent()
        assertEquals(Activity.UNKNOWN, f.bloc.state.value.activity)
        // Posterior lags the raw 12 m steps. 0.00015° is about 17 m clear of the anchor.
        assertTrue(assertNotNull(f.bloc.state.value.estimate).latitude > 50.00015)
        assertEquals(LocationSource.gps, f.bloc.state.value.estimate?.source)
    }

    @Test fun zeroDopplerSpeedUsesConfirmedTravelAndOnlyReturnsToZeroWhenParked() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(i / 10.0, 0.0, 0.0, 0.01)))
        }
        f.fix()
        runCurrent()
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
        assertEquals(0.0, assertNotNull(f.bloc.state.value.estimate).speedMps)

        fun latitudeAt(meters: Double) = 50.0 + meters / 111_320.0
        for ((time, meters) in listOf(3.0 to 6.0, 4.0 to 14.0, 5.0 to 24.0)) {
            f.clock.now = time
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(latitudeAt(meters), 30.0, 5.0,
                (time * 1000).toLong(), time, LocationSource.gps, 0.0, 0.0)))
            runCurrent()
        }
        val moving = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(LocationSource.gps, moving.source)
        assertTrue(moving.speedMps > 0.0)

        for (i in 0..9) {
            f.clock.now = 5.0 + i / 10.0
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(f.clock.now, 0.0, 0.0, 0.01)))
        }
        for (second in 6..30) {
            f.clock.now = second.toDouble()
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(latitudeAt(40.0), 30.0, 5.0,
                second * 1000L, second.toDouble(), LocationSource.gps, 0.0, 0.0)))
            runCurrent()
        }
        val parked = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(LocationSource.stationary, parked.source)
        assertEquals(0.0, parked.speedMps)
    }

    @Test fun parkedDopplerNoiseDoesNotExtendTheTrack() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        for (second in 0..16) {
            f.clock.now = 1.0 + second
            val lat = 50.0 + (if (second % 2 == 0) 3.0 else -3.0) / 111_320.0
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(lat, 30.0, 5.0,
                (f.clock.now * 1000).toLong(), f.clock.now, LocationSource.gps, 1.6, (second * 40 % 360).toDouble())))
            runCurrent()
        }
        val parkedEstimate = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(LocationSource.stationary, parkedEstimate.source)
        val parked = f.queue.points.getValue(session.identity)
        assertTrue(parked.all { kotlin.math.abs(it.smoothedLatitude - 50.0) < 25.0 / 111_320.0 })
        f.clock.now = 18.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00003, 30.0, 5.0, 18_000, 18.0,
            LocationSource.gps, 1.6, 40.0)))
        runCurrent()
        val refined = assertNotNull(f.bloc.state.value.estimate)
        assertTrue(com.exkmptracker.filter.distanceMeters(parkedEstimate.latitude, parkedEstimate.longitude,
            refined.latitude, refined.longitude) <= 0.200001)
        val before = f.queue.size(session.identity)
        f.clock.now = 20.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 20_000, 20.0,
            LocationSource.gps, 2.5, 90.0)))
        runCurrent()
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
        assertEquals(before, f.queue.size(session.identity))
    }

    @Test fun unverifiedFastSpeedAndPositionJitterDoNotAccumulateRouteDistance() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(
            recordIntervalSeconds = 1.0,
            recordDistanceMeters = 1.0,
            recordBearingDegrees = 1.0,
        ))
        f.bloc.dispatch(TrackerEvent.Start(session))
        for (second in 1..16) {
            f.clock.now = second.toDouble()
            val offsetMeters = if (second % 2 == 0) 4.0 else -4.0
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(
                50.0 + offsetMeters / 111_320.0, 30.0, 5.0, second * 1_000L,
                second.toDouble(), LocationSource.gps, 15.0, 0.0, speedAccuracyMps = 6.0,
            )))
            runCurrent()
        }

        val points = f.queue.peek(session.identity, 100)
        assertTrue(points.isNotEmpty())
        assertTrue(f.bloc.state.value.statistics.trackMeters < 20.0)
        assertTrue(points.all { it.rawLatitude != null && it.rawLongitude != null })
        assertTrue(points.any { "motionUnconfirmed" in it.flags })
        assertEquals(LocationSource.stationary, f.bloc.state.value.estimate?.source)
    }

    @Test fun straightCreepKeepsTheFilterPosition() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        for (second in 0..12) {
            f.clock.now = 1.0 + second
            val lat = 50.0 + second * 1.5 / 111_320.0
            f.bloc.dispatch(TrackerEvent.Position(LocationFix(lat, 30.0, 5.0,
                (f.clock.now * 1000).toLong(), f.clock.now, LocationSource.gps, 1.5, 0.0,
                speedAccuracyMps = 0.1)))
            runCurrent()
        }
        val estimated = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(LocationSource.gps, estimated.source)
        assertTrue(estimated.latitude > 50.0 + 8.0 / 111_320.0)
    }

    @Test fun quietImuAtDrivingSpeedDoesNotForceZeroVelocity() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 20.0, 0.0, speedAccuracyMps = 0.1)))
        runCurrent()
        repeat(10) { i ->
            f.clock.now = 1.0 + i / 10.0
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(f.clock.now, 0.0, 0.0, 0.01)))
            runCurrent()
        }
        f.clock.now = 3.5
        f.bloc.dispatch(TrackerEvent.Motion(MotionSample(3.5, 0.0, 0.0, 0.01)))
        runCurrent()
        f.clock.now = 4.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(LocationSource.deadReckoning, f.bloc.state.value.estimate?.source)
        assertEquals(20.0, assertNotNull(f.bloc.state.value.estimate).speedMps, 1e-8)
    }

    @Test fun stillContradictingRecentDrivingFixCannotPauseGnss() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 20.0, 0.0, speedAccuracyMps = 0.1)))
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertEquals(Activity.UNKNOWN, f.bloc.state.value.activity)
        assertEquals(20.0, assertNotNull(f.bloc.state.value.estimate).speedMps, 1e-8)
    }

    @Test fun inaccurateHighSpeedDoesNotVetoStationaryActivity() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 15.0, 0.0, speedAccuracyMps = 6.0)))
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertEquals(Activity.STILL, f.bloc.state.value.activity)
    }

    @Test fun missingImuDoesNotPublishDeadReckoningTrackPoints() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 12.0, 0.0, speedAccuracyMps = 0.1)))
        runCurrent()
        f.clock.now = 4.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(LocationSource.gps, f.bloc.state.value.estimate?.source)
        assertEquals(1, f.transport.batches.flatten().size)
        assertTrue(f.transport.batches.flatten().none { it.source == LocationSource.deadReckoning })
    }

    @Test fun predictionContinuesBeyondOldHorizonWithFreshMotion() = runTest {
        val f = Fixture(backgroundScope, TrackerConfig(maxEstimateAccuracyMeters = 1_000_000.0))
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 12.0, 0.0, speedAccuracyMps = 0.1)))
        runCurrent()
        for (second in 2..61) {
            f.clock.now = second.toDouble()
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(f.clock.now, 0.0, 0.0, 0.3)))
            f.bloc.dispatch(TrackerEvent.Tick)
            runCurrent()
        }
        assertEquals(LocationSource.deadReckoning, f.bloc.state.value.estimate?.source)
        assertTrue(f.bloc.state.value.statistics.enqueuedPoints > 1)
    }

    @Test fun missingMotionStillClearsAnOldEstimate() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 17.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertNull(f.bloc.state.value.estimate)
    }

    @Test fun imuHoleKeepsConstantSpeed() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        f.gps(1.0, 50.0, 30.0, 8.0, 0.0)
        runCurrent()
        f.bloc.dispatch(TrackerEvent.Motion(MotionSample(1.0, 0.0, 0.0, 0.3)))
        runCurrent()
        f.clock.now = 4.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        val coast = assertNotNull(f.bloc.state.value.estimate)
        assertEquals(LocationSource.deadReckoning, coast.source)
        assertContains(f.bloc.state.value.flags, "imuUnavailable")
        assertEquals(24.0, com.exkmptracker.filter.distanceMeters(50.0, 30.0, coast.latitude, 30.0), 1.0)
        assertEquals(30.0, coast.longitude, 1e-4)
        assertEquals(8.0, coast.speedMps, 0.5)
        f.clock.now = 182.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertNull(f.bloc.state.value.estimate)

        val fresh = Fixture(backgroundScope)
        fresh.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        fresh.gps(1.0, 50.0, 30.0, 8.0, 0.0)
        runCurrent()
        fresh.clock.now = 4.0
        fresh.bloc.dispatch(TrackerEvent.Motion(MotionSample(4.0, null, null, 0.3)))
        runCurrent()
        fresh.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        val held = assertNotNull(fresh.bloc.state.value.estimate)
        assertEquals(LocationSource.deadReckoning, held.source)
        assertContains(fresh.bloc.state.value.flags, "imuUnavailable")
        assertEquals(24.0, com.exkmptracker.filter.distanceMeters(50.0, 30.0, held.latitude, 30.0), 1.0)
    }

    @Test fun gentleDrivingTurnCannotBeLearnedAsGyroBias() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.0, 30.0, 5.0, 1000, 1.0,
            LocationSource.gps, 20.0, 0.0, speedAccuracyMps = 0.1, bearingAccuracyDegrees = 0.5)))
        runCurrent()
        repeat(50) { i ->
            f.clock.now = 1.0 + i / 5.0
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(f.clock.now, 0.0, 0.008, 0.16)))
            runCurrent()
        }
        f.clock.now = 11.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(0.008 * 10 * 180 / kotlin.math.PI,
            assertNotNull(f.bloc.state.value.estimate).bearingDegrees, 0.001)
    }

    @Test fun failedOrTimedOutUploadIsRetryable() = runTest {
        val f = Fixture(backgroundScope)
        val never = CompletableDeferred<Unit>()
        f.transport.beforeResponse = { never.await() }
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        advanceTimeBy(30_001)
        runCurrent()
        assertNotNull(f.bloc.state.value.error)
        assertEquals(1, f.queue.size(session.identity))
        f.transport.beforeResponse = null
        f.clock.now = 32.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(0, f.queue.size(session.identity))
        assertNull(f.bloc.state.value.error)
    }

    @Test fun reportsLocationGapAfterTwoMinutesAndClearsOnAcceptedFix() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()

        f.clock.now = 121.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertTrue(f.bloc.state.value.locationStale)

        f.fix()
        runCurrent()
        assertFalse(f.bloc.state.value.locationStale)
        assertEquals(121_000L, f.bloc.state.value.lastFixTimeMs)
    }

    @Test fun reportsQueuedUploadStallAfterTwoMinutes() = runTest {
        val f = Fixture(backgroundScope)
        val never = CompletableDeferred<Unit>()
        f.transport.beforeResponse = { never.await() }
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        assertEquals(1, f.queue.size(session.identity))

        f.clock.now = 121.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertTrue(f.bloc.state.value.uploadStalled)

        never.complete(Unit)
        runCurrent()
        f.clock.now = 122.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertFalse(f.bloc.state.value.uploadStalled)
    }

    @Test fun ageAtFutureBoundaryIsRejected() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix(time = 3.0)
        runCurrent()
        assertEquals(0, f.bloc.state.value.acceptedFixes)
    }

    @Test fun expiredPredictionDoesNotAppearAsLivePosition() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 17.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertNull(f.bloc.state.value.estimate)
        assertContains(f.bloc.state.value.flags, "positionStale")
    }

    @Test fun stillCannotTurnExpiredPositionIntoFreshAnchor() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 17.0
        f.bloc.dispatch(TrackerEvent.Tick)
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertNull(f.bloc.state.value.estimate)
        assertEquals(Activity.UNKNOWN, f.bloc.state.value.activity)
    }

    @Test fun explicitStillAnchorsLatestEstimateNotOlderThrottledPoint() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 2.0
        f.bloc.dispatch(TrackerEvent.Position(LocationFix(50.00009, 30.0, 5.0, 2000, 2.0,
            LocationSource.gps, 0.0, 0.0)))
        runCurrent()
        val latest = assertNotNull(f.bloc.state.value.estimate)
        assertTrue(latest.latitude > 50.0)
        assertEquals(1, f.queue.size(session.identity))
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        f.clock.now = 3.0
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertEquals(latest.latitude, assertNotNull(f.bloc.state.value.estimate).latitude, 1e-5)
        assertTrue(assertNotNull(f.bloc.state.value.estimate).latitude > 50.0)
    }

    @Test fun shutdownCancelsNetworkAndRejectsLateCallbacks() = runTest {
        val f = Fixture(backgroundScope)
        val pending = CompletableDeferred<Unit>()
        var cancelled = false
        f.transport.beforeResponse = {
            try { pending.await() } finally { cancelled = true }
        }
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        f.bloc.shutdown()
        assertTrue(cancelled)
        assertFalse(f.bloc.state.value.running)
        assertFailsWith<IllegalStateException> { f.bloc.dispatch(TrackerEvent.Tick) }
        assertEquals(1, f.queue.size(session.identity))
    }

    @Test fun identityRequiresAllConfirmedShiftFields() {
        assertFailsWith<IllegalArgumentException> { TrackingSession.fromConfirmedShift("s", "", "brand") }
        assertFailsWith<IllegalArgumentException> { TrackingSession.fromConfirmedShift("", "driver", "brand") }
    }

    @Test fun quietImuCannotReviveAnExpiredFixAsAStationaryAnchor() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        runCurrent()
        f.clock.now = 18.0
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(17.82 + i * 0.02, null, null, 0.01)))
        }
        f.bloc.dispatch(TrackerEvent.Tick)
        runCurrent()
        assertNull(f.bloc.state.value.estimate)
        assertContains(f.bloc.state.value.flags, "positionStale")
    }

    @Test fun staleMotionCannotCountTowardStationaryDetection() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.clock.now = 5.0
        repeat(10) { i ->
            f.bloc.dispatch(TrackerEvent.Motion(MotionSample(1.0 + i * 0.02, null, null, 0.01)))
        }
        f.fix()
        runCurrent()
        assertEquals(LocationSource.gps, f.bloc.state.value.estimate?.source)
    }

    @Test fun barometerVetoUsesMeasuredRateAndPreventsExplicitStill() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.fix()
        f.bloc.dispatch(TrackerEvent.Motion(MotionSample(1.0, null, null, 0.01, pressureHpa = 1000.0)))
        runCurrent()
        f.clock.now = 2.0
        f.bloc.dispatch(TrackerEvent.Motion(MotionSample(2.0, null, null, 0.01, pressureHpa = 1000.03)))
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertEquals(Activity.UNKNOWN, f.bloc.state.value.activity)
        f.clock.now = 5.0
        f.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertEquals(Activity.STILL, f.bloc.state.value.activity)
    }

    @Test fun coastYawOffsetFollowsTheGnssCourse() = runTest {
        val trusted = Fixture(backgroundScope)
        trusted.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        trusted.gps(1.0, 50.0, 30.0, 8.0)
        runCurrent()
        trusted.sample(1.0, 0.15)
        runCurrent()
        var yawTime = 1.5
        while (yawTime < 3.0) {
            trusted.sample(yawTime, 0.15)
            runCurrent()
            yawTime += 0.5
        }
        trusted.sample(3.0, 0.15)
        runCurrent()
        trusted.gps(3.0, northOf(50.0, 16.0), 30.0, 8.0)
        runCurrent()
        assertEquals(2, trusted.bloc.state.value.acceptedFixes)
        for (step in 1..20) {
            trusted.sample(3.0 + step, 0.0)
            trusted.bloc.dispatch(TrackerEvent.Tick)
            runCurrent()
        }
        val bearing = assertNotNull(trusted.bloc.state.value.estimate).bearingDegrees
        assertTrue(courseDelta(bearing, 0.0) < 1.0)
        assertTrue(courseDelta(bearing, 0.3 * 180.0 / kotlin.math.PI) > 10.0)

        val shortPath = Fixture(backgroundScope)
        shortPath.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        shortPath.gps(1.0, 50.0, 30.0, 8.0)
        runCurrent()
        shortPath.sample(1.0, 0.15)
        runCurrent()
        shortPath.sample(3.0, 0.15)
        runCurrent()
        shortPath.gps(3.0, northOf(50.0, 5.0), 30.0, 8.0)
        runCurrent()
        assertEquals(1, addedOnClose(shortPath, 3.0, northOf(50.0, 5.0), 30.0))

        val slow = Fixture(backgroundScope)
        slow.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        slow.gps(1.0, 50.0, 30.0, 0.2)
        runCurrent()
        slow.sample(1.0, 0.0075)
        runCurrent()
        slow.sample(41.0, 0.0075)
        runCurrent()
        val slowLat = northOf(50.0, 8.0)
        slow.gps(41.0, slowLat, 30.0, 0.2)
        runCurrent()
        assertEquals(1, addedOnClose(slow, 41.0, slowLat, 30.0))

        val network = Fixture(backgroundScope)
        network.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        network.gps(1.0, 50.0, 30.0, 8.0)
        runCurrent()
        network.sample(1.0, 0.15)
        runCurrent()
        network.sample(12.0, 0.15)
        runCurrent()
        network.gps(12.0, northOf(50.0, 16.0), 30.0, 8.0, source = LocationSource.network)
        runCurrent()
        assertEquals(1, network.bloc.state.value.acceptedFixes)
        assertEquals(1, addedOnClose(network, 12.0, northOf(50.0, 16.0), 30.0))

        val anchored = Fixture(backgroundScope)
        anchored.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        anchored.gps(1.0, 50.0, 30.0, 0.0)
        runCurrent()
        anchored.bloc.dispatch(TrackerEvent.ActivityChanged(Activity.STILL))
        runCurrent()
        assertEquals(Activity.STILL, anchored.bloc.state.value.activity)
        anchored.sample(2.0, 0.012)
        runCurrent()
        anchored.gps(10.0, northOf(50.0, 4.0), 30.0, 0.4)
        runCurrent()
        anchored.sample(20.0, 0.012)
        runCurrent()
        anchored.gps(35.0, northOf(50.0, 12.0), 30.0, 0.4)
        runCurrent()
        val held = assertNotNull(anchored.bloc.state.value.estimate)
        assertEquals(LocationSource.stationary, held.source)
        assertTrue(courseDelta(held.bearingDegrees, 0.0) < 1.0)
    }

    @Test fun closedGapWritesTheCoastOnce() = runTest {
        val (f, origin, start) = trustSegment()
        coast(f, start, 20, null)
        assertTrue(f.points().none { it.source == LocationSource.deadReckoning })
        val endLat = northOf(origin.latitude, 160.0)
        // predict() already advanced the filter to start+20; a fix at that instant is non-monotonic.
        f.gps(start + 20.05, endLat, origin.longitude, 8.0)
        runCurrent()
        val points = f.points()
        val journal = points.filter { it.source == LocationSource.deadReckoning }
        val summed = journal.sumOf { it.trackIncrementMeters ?: 0.0 }
        assertTrue(summed in 155.0..165.0)
        val closing = points.last()
        assertEquals(LocationSource.gps, closing.source)
        assertTrue((closing.trackIncrementMeters ?: 99.0) < 5.0)
        assertTrue(journal.none { "routeBreak" in it.flags })
        assertFalse("routeBreak" in closing.flags)
        assertEquals(f.bloc.state.value.statistics.trackMeters, points.sumOf { it.trackIncrementMeters ?: 0.0 }, 1.0)
    }

    @Test fun disagreedGapKeepsTheLegalChord() = runTest {
        val (f, origin, start) = trustSegment()
        coast(f, start, 20, null)
        val north = northOf(origin.latitude, 160.0)
        f.gps(start + 20.05, north, eastOf(north, origin.longitude, 160.0), 12.0)
        runCurrent()
        val points = f.points()
        assertTrue(points.none { it.source == LocationSource.deadReckoning })
        val closing = points.last()
        val increment = assertNotNull(closing.trackIncrementMeters)
        assertTrue(increment in 220.0..235.0)
        assertFalse("routeBreak" in closing.flags)
        assertEquals(f.bloc.state.value.statistics.trackMeters, points.sumOf { it.trackIncrementMeters ?: 0.0 }, 1.0)
    }

    @Test fun hostSpeedReplacesTheHeldGnssSpeed() = runTest {
        assertTrue(coastLength(4.0, 80.0) in 75.0..85.0)
        assertTrue(coastLength(-1.0, 160.0) in 155.0..165.0)
        assertTrue(coastLength(80.0, 160.0) in 155.0..165.0)
    }

    @Test fun untrustedGapDoesNotFlushTheJournal() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        f.gps(1.0, 50.0, 30.0, 8.0)
        runCurrent()
        coast(f, 1.0, 20, null)
        val before = f.points().size
        f.gps(21.05, northOf(50.0, 160.0), 30.0, 8.0)
        runCurrent()
        val points = f.points()
        assertEquals(before + 1, points.size)
        val closing = points.last()
        val previous = points[points.lastIndex - 1]
        val chord = com.exkmptracker.filter.distanceMeters(
            previous.smoothedLatitude, previous.smoothedLongitude, closing.smoothedLatitude, closing.smoothedLongitude,
        )
        assertEquals(chord, assertNotNull(closing.trackIncrementMeters), 1.0)
        assertFalse("routeBreak" in closing.flags)
    }

    @Test fun interferenceFlagDoesNotCloseTheJournal() = runTest {
        val (f, origin, start) = trustSegment()
        coast(f, start, 20, null)
        val before = f.points().size
        f.clock.now = start + 19.4
        f.bloc.dispatch(TrackerEvent.Gnss(GnssEvidence(start + 19.4, 1_000.0, meanAgcDb = 40.0, meanCn0DbHz = 35.0)))
        f.clock.now = start + 19.8
        f.bloc.dispatch(TrackerEvent.Gnss(GnssEvidence(start + 19.8, 1_000.0, meanAgcDb = 30.0, meanCn0DbHz = 20.0)))
        runCurrent()
        f.gps(start + 20.05, northOf(origin.latitude, 160.0), origin.longitude, 8.0)
        runCurrent()
        val points = f.points()
        assertEquals(before + 1, points.size)
        assertTrue(points.none { it.source == LocationSource.deadReckoning })
        val closing = points.last()
        assertEquals(0.0, closing.speedMps)
        assertContains(closing.flags, "suspectedInterference")
        assertContains(closing.flags, "positionUnconfirmed")
        assertContains(closing.flags, "routeBreak")
        assertNull(closing.trackIncrementMeters)
    }

    @Test fun quietReturnClosesTheCoastOnce() = runTest {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        f.gps(1.0, 50.0, 30.0, 0.4)
        runCurrent()
        f.sample(2.0, 0.0)
        runCurrent()
        f.sample(25.0, 0.0)
        runCurrent()
        f.gps(26.0, northOf(50.0, 10.0), 30.0, 0.4)
        runCurrent()
        assertEquals(2, f.bloc.state.value.acceptedFixes)
        val origin = assertNotNull(f.bloc.state.value.estimate)
        assertNotEquals(LocationSource.stationary, origin.source)
        // One tick at 30.4 s is inside the 1 s journal gate. Its metres stay in the next row.
        val times = doubleArrayOf(29.0, 30.0, 30.4, 31.0, 32.0, 33.0, 34.0, 35.0, 36.0, 37.0, 38.0)
        for (time in times) {
            f.sample(time, 0.0, magnitude = 0.1)
            f.bloc.dispatch(TrackerEvent.Tick)
            runCurrent()
        }
        assertTrue(f.points().none { it.source == LocationSource.deadReckoning })
        val endLat = northOf(origin.latitude, 4.8)
        f.gps(38.05, endLat, origin.longitude, 0.4)
        runCurrent()
        val points = f.points()
        val journal = points.filter { it.source == LocationSource.deadReckoning }
        val summed = journal.sumOf { it.trackIncrementMeters ?: 0.0 }
        assertTrue(summed in 4.75..4.85)
        assertTrue(journal.none { "routeBreak" in it.flags })
        val closing = points.last()
        assertEquals(LocationSource.gps, closing.source)
        assertTrue((closing.trackIncrementMeters ?: 99.0) < 1.0)
        assertFalse("routeBreak" in closing.flags)
        assertTrue(points.filter { it.source != LocationSource.deadReckoning }
            .none { (it.trackIncrementMeters ?: 0.0) >= 4.0 })
        val journalCount = journal.size
        f.gps(39.05, northOf(endLat, 1.0), origin.longitude, 0.4)
        runCurrent()
        val again = f.points().filter { it.source == LocationSource.deadReckoning }
        assertEquals(journalCount, again.size)
        assertEquals(summed, again.sumOf { it.trackIncrementMeters ?: 0.0 }, 1e-9)
    }

    private suspend fun TestScope.trustSegment(): Triple<Fixture, TrackEstimate, Double> {
        val f = Fixture(backgroundScope)
        f.bloc.dispatch(TrackerEvent.Start(session))
        runCurrent()
        f.gps(10.0, 50.0, 30.0, 8.0)
        runCurrent()
        f.sample(10.0, 0.0)
        runCurrent()
        f.sample(12.0, 0.0)
        runCurrent()
        f.gps(13.75, northOf(50.0, 30.0), 30.0, 8.0)
        runCurrent()
        assertEquals(2, f.bloc.state.value.acceptedFixes)
        return Triple(f, assertNotNull(f.bloc.state.value.estimate), 13.75)
    }

    private suspend fun TestScope.coast(f: Fixture, start: Double, seconds: Int, along: Double?) {
        for (step in 1..seconds) {
            f.sample(start + step, 0.0, along)
            f.bloc.dispatch(TrackerEvent.Tick)
            runCurrent()
        }
    }

    private suspend fun TestScope.coastLength(along: Double, northMeters: Double): Double {
        val (f, origin, start) = trustSegment()
        coast(f, start, 20, along)
        f.gps(start + 20.05, northOf(origin.latitude, northMeters), origin.longitude, 8.0)
        runCurrent()
        return f.points().filter { it.source == LocationSource.deadReckoning }
            .sumOf { it.trackIncrementMeters ?: 0.0 }
    }

    /** Points added when a later precise fix closes a gap that must not flush a journal. */
    private suspend fun TestScope.addedOnClose(f: Fixture, start: Double, lat: Double, lon: Double): Int {
        coast(f, start, 10, null)
        val before = f.points().size
        f.gps(start + 12.0, northOf(lat, 20.0), lon, 8.0)
        runCurrent()
        return f.points().size - before
    }
}
