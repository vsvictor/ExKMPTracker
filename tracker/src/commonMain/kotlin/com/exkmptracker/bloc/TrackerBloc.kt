package com.exkmptracker.bloc

import com.exkmptracker.filter.*
import com.exkmptracker.model.*
import com.exkmptracker.ports.*
import com.exkmptracker.cooperative.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlin.math.*

private const val MAX_POSITION_FIX_AGE_SECONDS = 10.0
private const val RAW_OBSERVATION_TIME_SKEW_MS = 30_000.0
private const val MISSING_MOTION_CLEAR_SECONDS = 15.0
private const val TRACKING_GAP_WARNING_SECONDS = 120.0
private const val UPLOAD_STALL_WARNING_SECONDS = 120.0
private const val MAX_TRACK_SPEED_MPS = 220.0 / 3.6
private const val MOUNT_YAW_AGREEMENT_RADIANS = 0.5
private const val COAST_JOURNAL_LIMIT = 180

private data class CoastMark(
    val time: Double,
    val intervalSeconds: Double,
    val speedMps: Double,
    val courseRadians: Double,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double,
)

class TrackerBloc(
    scope: CoroutineScope,
    private val clock: TrackerClock,
    private val queue: TrackQueueStorage,
    private val transport: TrackingTransport,
    private val idGenerator: PointIdGenerator,
    private val logger: TrackerLogger,
    private val sensors: PlatformSensorProvider,
    private val config: TrackerConfig = TrackerConfig(),
    private val mapMatcher: MapMatcher? = null,
    private val cooperativeTransport: CooperativeTransport? = null,
    vision: EdgeVisionController? = null,
    private val vehicleClass: VehicleClass? = VehicleClass.CAR,
    private val vehicleClassSource: (() -> VehicleClass?)? = null,
    visionBuiltFor: VehicleClass? = null,
    private val visionFactory: ((VehicleClass) -> EdgeVisionController?)? = null,
) {
    private sealed interface Message {
        data class Event(val event: TrackerEvent) : Message
        data class Section(val number: Int, val enabled: Boolean, val completion: CompletableDeferred<Unit>) : Message
        data class Observations(val token: Long, val value: ObservedPeers) : Message
        data class VisionError(val token: Long, val reason: String) : Message
        data class CooperativeTick(val token: Long) : Message
        data class ReplaceVision(
            val controller: EdgeVisionController?,
            val builtFor: VehicleClass?,
            val completion: CompletableDeferred<Unit>,
        ) : Message
        data class CooperativeResult(
            val token: Long, val snapshot: TrackingFilter, val observations: ObservedPeers,
            val timestamp: Long, val donors: List<MatchedDonor>, val error: Exception?,
        ) : Message
        data class Flushed(
            val generation: Long,
            val session: TrackingSession,
            val batch: List<TrackPoint>,
            val acceptedIds: List<String>,
            val reference: TimeReference?,
            val error: Exception?,
        ) : Message
    }

    private val messages = Channel<Message>(Channel.UNLIMITED)
    private val lifecycle = SupervisorJob(scope.coroutineContext[Job])
    private val blocScope = CoroutineScope(scope.coroutineContext + lifecycle)
    private val mutableState = MutableStateFlow(TrackerState())
    val state: StateFlow<TrackerState> = mutableState.asStateFlow()
    private var session: TrackingSession? = null
    private var generation = 0L
    private var filter = TrackingFilter(config)
    private var throttle = TrackThrottle(config)
    private var guard = TimeGuard()
    private var stop = StopAnchor(config.maxGnssAccuracyMeters)
    private var park = ParkedMotion()
    /** Published coordinate at the start of a parked blob. Noise must not move it. */
    private var parkHold: TrackEstimate? = null
    private var stationaryConfirmed = false
    private var movementConfirmed = false
    private var confirmedMovementSpeedMps: Double? = null
    private var lastRaw: LocationFix? = null
    private var lastDelivered: LocationFix? = null
    private var loggedRejection: String? = null
    private var lastRecorded: TrackEstimate? = null
    private var lastStatisticsPoint: TrackPoint? = null
    private var lastStatisticsTime: Double? = null
    /** Mileage anchor. An unconfirmed breadcrumb must not eat the next legal chord. */
    private var lastConfirmedPoint: TrackPoint? = null
    private var lastConfirmedTime: Double? = null
    private var pendingRouteBreak = false
    private var stopReacquisition: StopReacquisition? = null
    private val stationaryStatisticsOrigins = mutableMapOf<LocationSource, LocationFix>()
    private val stationaryStatisticsMaxima = mutableMapOf<LocationSource, Double>()
    private var lastPreciseTime = Double.NEGATIVE_INFINITY
    private var lastFlush = Double.NEGATIVE_INFINITY
    private var sessionStartedAt = Double.NEGATIVE_INFINITY
    private var queuedSince: Double? = null
    private var flushJob: Job? = null
    private var motion: MotionSample? = null
    private var quietSamples = 0
    private var wakeSamples = 0
    private var gyroBias = 0.0
    /** Phone-to-vehicle yaw once a GNSS segment agrees with the raw yaw integral. */
    private var trustedCourse = false
    private var mountYawOffset = 0.0
    private var coastYawIntegral = 0.0
    private var segmentFix: LocationFix? = null
    private var segmentYaw = 0.0
    private var segmentYawSamples = 0
    private var yawMarkTime: Double? = null
    private var yawMarkRate: Double? = null
    private var heldPreciseSpeed: Double? = null
    private var heldLatitude = Double.NaN
    private var heldLongitude = Double.NaN
    private var coastLat = Double.NaN
    private var coastLon = Double.NaN
    private var coastCursor = Double.NaN
    private var coastStarted = false
    private var coastFrozen = false
    private var coastFrozenRadius = 100.0
    private var coastAccuracy = 100.0
    private var lastJournalTime = Double.NaN
    private var coastPendingSeconds = 0.0
    private var coastPendingMeters = 0.0
    private val coastJournal = mutableListOf<CoastMark>()
    private var pressureRate = 0.0
    private var previousPressure: Pair<Double, Double>? = null
    private var movingSince: Double? = null
    private var compassOffset = 0.0
    private var pendingStill = false
    private var sawPreciseMotion = false
    private var consecutiveSlowPreciseFixes = 0
    private var cooperativeGeneration = 0L
    private var cooperativeTimer: Job? = null
    private var cooperativeJob: Job? = null
    private var observations: ObservedPeers? = null
    private var lastObservationTime = Double.NEGATIVE_INFINITY
    private var cooperativeEstimate: TrackEstimate? = null
    private var cooperativeFilter: TrackingFilter? = null
    private var activeVision: EdgeVisionController? = vision
    private val boundVisionClass = MutableStateFlow(visionBuiltFor)
    private var visionFailure: String? = null
    private var lastCooperativeCapture = Double.NEGATIVE_INFINITY
    private val actor = blocScope.launch {
        try {
            for (message in messages) {
                try {
                    when (message) {
                        is Message.Event -> handle(message.event)
                        is Message.Flushed -> completed(message)
                        is Message.Section -> {
                            try {
                                changeSection(message.number, message.enabled)
                                message.completion.complete(Unit)
                            } catch (error: Exception) {
                                if (error is CancellationException) {
                                    message.completion.cancel(error)
                                    throw error
                                }
                                val failure = when (error) {
                                    is IllegalArgumentException, is IllegalStateException -> error
                                    else -> IllegalStateException("Section transition failed", error)
                                }
                                message.completion.completeExceptionally(failure)
                                fail("Section transition failed: ${error.message}", error)
                            }
                        }
                        is Message.Observations -> if (message.token == cooperativeGeneration) observe(message.value)
                        is Message.VisionError -> if (message.token == cooperativeGeneration) {
                            visionFailure = message.reason
                            observations = null
                            lastCooperativeCapture = clock.monotonicSeconds()
                            cooperativeJob?.cancel()
                            cooperativeJob = null
                            mutableState.value = state.value.copy(cooperativeStatus = message.reason,
                                estimate = state.value.autonomousEstimate)
                            cooperativeEstimate = null
                            cooperativeFilter = null
                            logger.error("Edge vision: ${message.reason}", null)
                        }
                        is Message.CooperativeTick -> if (message.token == cooperativeGeneration) syncPeers()
                        is Message.ReplaceVision -> {
                            try {
                                installVision(message.controller, message.builtFor)
                                message.completion.complete(Unit)
                            } catch (error: Exception) {
                                if (error is CancellationException) {
                                    message.completion.cancel(error)
                                    throw error
                                }
                                val failure = when (error) {
                                    is IllegalArgumentException, is IllegalStateException -> error
                                    else -> IllegalStateException("Vision replacement failed", error)
                                }
                                message.completion.completeExceptionally(failure)
                                fail("Vision replacement failed: ${error.message}", error)
                            }
                        }
                        is Message.CooperativeResult -> cooperativeCompleted(message)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    fail("Tracker event failed", error)
                }
            }
        } finally {
            stopCooperative()
            mutableState.value = state.value.copy(running = false)
        }
    }

    @Throws(IllegalStateException::class)
    fun dispatch(event: TrackerEvent) {
        check(actor.isActive && messages.trySend(Message.Event(event)).isSuccess) { "TrackerBloc is closed" }
    }

    suspend fun shutdown() {
        messages.close()
        lifecycle.cancelAndJoin()
    }

    /** Class the installed controller was built for. Null when no class-bound camera is installed. */
    fun visionClass(): VehicleClass? = boundVisionClass.value

    /**
     * Install a controller built for [builtFor]. A null controller stops the camera.
     * Section 2 stays on only while a controller for the live class is installed.
     */
    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    suspend fun replaceVision(controller: EdgeVisionController?, builtFor: VehicleClass?) {
        val completion = CompletableDeferred<Unit>()
        check(actor.isActive) { "TrackerBloc is closed" }
        messages.send(Message.ReplaceVision(controller, builtFor, completion))
        selectCompletion(completion)
    }

    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    suspend fun section(number: Int, enabled: Boolean) {
        require(number in 1..3) { "Section must be 1, 2 or 3" }
        require(number != 3 || !enabled) { "Section 3 (MoQ) is not implemented" }
        val completion = CompletableDeferred<Unit>()
        check(actor.isActive) { "TrackerBloc is closed" }
        messages.send(Message.Section(number, enabled, completion))
        selectCompletion(completion)
    }

    private suspend fun selectCompletion(completion: CompletableDeferred<Unit>) =
        kotlinx.coroutines.selects.select<Unit> {
            completion.onAwait { }
            actor.onJoin {
                check(completion.isCompleted) { "TrackerBloc closed during section transition" }
                completion.await()
            }
        }

    private fun changeSection(number: Int, enabled: Boolean) {
        val old = state.value.sections
        if (number == 2 && enabled) {
            check(old.stage1) { "Section 2 requires section 1" }
            check(cooperativeTransport != null && activeVision != null) {
                "Section 2 requires an injected cooperative transport, licensed model and calibrated vision controller"
            }
        }
        val next = when (number) {
            1 -> old.copy(stage1 = enabled, stage2 = old.stage2 && enabled, stage3 = false)
            2 -> old.copy(stage2 = enabled)
            else -> old.copy(stage3 = false)
        }
        if (old == next) return
        if (!next.stage2 || old.stage2 != next.stage2) stopCooperative()
        if (old.stage1 != next.stage1) {
            generation++
            flushJob?.cancel()
            flushJob = null
            lastFlush = Double.NEGATIVE_INFINITY
            filter = TrackingFilter(config)
            stop = StopAnchor(config.maxGnssAccuracyMeters)
            stopReacquisition = null
            pendingRouteBreak = lastStatisticsPoint != null
            stationaryStatisticsOrigins.clear()
            stationaryStatisticsMaxima.clear()
            clearPark()
            clearMotionClassification()
            throttle = TrackThrottle(config)
            pendingStill = false
            quietSamples = 0
            movingSince = null
            resetMotionEvidence()
            sensors.setStationary(false)
        }
        mutableState.value = state.value.copy(sections = next,
            estimate = when {
                !next.stage1 -> lastRaw?.let(::rawEstimate)
                old.stage1 != next.stage1 -> null
                else -> state.value.autonomousEstimate
            },
            autonomousEstimate = if (old.stage1 != next.stage1) null else state.value.autonomousEstimate,
            cooperativeStatus = null,
            activity = if (!next.stage1) Activity.UNKNOWN else state.value.activity)
        if (next.stage2 && session != null) startCooperative()
    }

    private fun rawEstimate(fix: LocationFix) = TrackEstimate(fix.latitude, fix.longitude, fix.accuracyMeters,
        fix.speedMps, fix.bearingDegrees, fix.monotonicSeconds, fix.source)

    private fun startCooperative() {
        if (cooperativeTimer != null || !state.value.sections.stage2) return
        val token = ++cooperativeGeneration
        visionFailure = null
        mutableState.value = state.value.copy(cooperativeStatus = "Waiting for calibrated camera observations")
        try {
            activeVision?.start(
                { messages.trySend(Message.Observations(token, it)) },
                { messages.trySend(Message.VisionError(token, it)) },
            )
        } catch (error: Exception) {
            stopCooperative()
            throw error
        }
        cooperativeTimer = blocScope.launch {
            while (isActive) {
                messages.send(Message.CooperativeTick(token))
                delay(100)
            }
        }
    }

    private fun stopCooperative() {
        cooperativeGeneration++
        cooperativeTimer?.cancel()
        cooperativeTimer = null
        cooperativeJob?.cancel()
        cooperativeJob = null
        observations = null
        cooperativeEstimate = null
        cooperativeFilter = null
        visionFailure = null
        lastObservationTime = Double.NEGATIVE_INFINITY
        lastCooperativeCapture = Double.NEGATIVE_INFINITY
        stopController(activeVision)
    }

    private fun stopController(controller: EdgeVisionController?) {
        if (controller == null) return
        try {
            controller.stop()
        } catch (error: Exception) {
            mutableState.value = state.value.copy(error = "Unable to stop edge vision resources")
            logger.error("Unable to stop edge vision", error)
        }
    }

    private fun observe(value: ObservedPeers) {
        if (!state.value.sections.stage2 || session == null) return
        require(value.captureMonotonicSeconds.isFinite() &&
            clock.monotonicSeconds() - value.captureMonotonicSeconds in 0.0..0.5) { "Stale or future vision frame" }
        if (value.captureMonotonicSeconds <= lastObservationTime) return
        require(value.observations.size <= 8 &&
            value.observations.map { it.observationId }.distinct().size == value.observations.size)
        value.observations.forEach { it.validate() }
        lastObservationTime = value.captureMonotonicSeconds
        visionFailure = null
        observations = value.copy(observations = value.observations.toList())
    }

    /** A present source is authoritative, including when it returns null. Null must not fall back to [vehicleClass]. */
    private fun resolveEgo(): VehicleClass? =
        if (vehicleClassSource != null) vehicleClassSource.invoke() else vehicleClass

    private fun markEgoUnset() {
        if (vehicleClassSource != null && boundVisionClass.value != null) dropBoundVision()
        mutableState.value = state.value.copy(cooperativeStatus = "Ego vehicle class is not set")
    }

    private fun dropBoundVision() {
        if (state.value.sections.stage2) changeSection(2, false) else stopController(activeVision)
        activeVision = null
        boundVisionClass.value = null
    }

    /**
     * Keeps the camera that was calibrated for [ego]. An injected controller with no bound class
     * stays, so callers that omit [vehicleClassSource] are unchanged. A mismatch stops the old
     * camera before this sync publishes.
     */
    private fun alignVision(ego: VehicleClass): Boolean {
        if (vehicleClassSource == null) return true
        if (boundVisionClass.value == ego && activeVision != null) return true
        if (boundVisionClass.value == null && activeVision != null && visionFactory == null) return true
        val factory = visionFactory
        if (factory == null) {
            if (boundVisionClass.value != null) dropBoundVision()
            return false
        }
        val created = try {
            factory(ego)
        } catch (error: Exception) {
            logger.error("Unable to rebuild edge vision", error)
            null
        }
        if (created == null || vehicleClassSource.invoke() != ego) {
            created?.let(::stopController)
            if (boundVisionClass.value != null) dropBoundVision()
            return false
        }
        val restart = state.value.sections.stage2
        if (restart) stopCooperative() else stopController(activeVision)
        activeVision = created
        boundVisionClass.value = ego
        observations = null
        lastObservationTime = Double.NEGATIVE_INFINITY
        if (!restart) return true
        return try {
            startCooperative()
            true
        } catch (error: Exception) {
            logger.error("Unable to start rebuilt edge vision", error)
            activeVision = null
            boundVisionClass.value = null
            false
        }
    }

    private fun installVision(controller: EdgeVisionController?, builtFor: VehicleClass?) {
        val live = if (vehicleClassSource != null) vehicleClassSource.invoke() else builtFor
        if (controller != null && vehicleClassSource != null && live != builtFor) {
            stopController(controller)
            return
        }
        if (state.value.sections.stage2) changeSection(2, false) else stopController(activeVision)
        activeVision = controller
        boundVisionClass.value = if (controller != null) builtFor else null
        when {
            controller != null && state.value.sections.stage1 -> changeSection(2, true)
            controller == null && live == null && vehicleClassSource != null ->
                mutableState.value = state.value.copy(cooperativeStatus = "Ego vehicle class is not set")
        }
    }

    private fun syncPeers() {
        val now = clock.monotonicSeconds()
        expireCooperative(now)
        val active = session ?: return
        if (!state.value.sections.stage2) return
        val ego = resolveEgo() ?: run {
            cooperativeJob?.cancel()
            cooperativeJob = null
            markEgoUnset()
            return
        }
        val visionChanged = boundVisionClass.value != null && boundVisionClass.value != ego
        if (visionChanged) {
            cooperativeJob?.cancel()
            cooperativeJob = null
        }
        if (cooperativeJob != null) return
        if (!alignVision(ego) || !state.value.sections.stage2) return
        val baseline = state.value.autonomousEstimate
        val reference = guard.reference?.takeIf {
            now - it.atMonotonic in 0.0..60.0 && it.uncertaintyMs <= 100
        } ?: run {
            mutableState.value = state.value.copy(cooperativeStatus =
                visionFailure ?: "Waiting for precise authenticated server time")
            return
        }
        val frame = observations?.takeIf { now - it.captureMonotonicSeconds in 0.0..0.3 &&
            it.captureMonotonicSeconds >= (baseline?.monotonicSeconds ?: Double.NEGATIVE_INFINITY) &&
            it.captureMonotonicSeconds > lastCooperativeCapture }
            ?: ObservedPeers(now, emptyList())
        val controls = controls(now)
        val freshGnss = lastRaw?.let { now - it.monotonicSeconds in 0.0..1.0 } == true && baseline != null
        val snapshot = if (freshGnss) filter.fork() else cooperativeFilter?.fork() ?: filter.fork()
        val predicted = snapshot.predict(frame.captureMonotonicSeconds, controls.first, controls.second, true)
            ?: baseline?.takeIf { frame.captureMonotonicSeconds == it.monotonicSeconds } ?: return
        val activeFlags = flags(now, baseline?.source)
        val independent = lastRaw?.let {
            it.source != LocationSource.network && !it.isMock && now - it.monotonicSeconds in 0.0..1.0
        } == true && baseline?.source in setOf(LocationSource.fused, LocationSource.gps) &&
            activeFlags.none { it in setOf("SUSPECTED_SPOOFING", "SUSPECTED_INTERFERENCE", "deviceTimeMismatch") }
        val peerState = CooperativeState(predicted.latitude, predicted.longitude, predicted.accuracyMeters,
            predicted.speedMps.coerceAtLeast(0.0), predicted.bearingDegrees,
            if (independent) (1.0 - predicted.accuracyMeters / 50.0).coerceIn(0.0, 0.95) else 0.0,
            ego, activeFlags.sorted())
        val timestamp = (reference.serverTimeMs + (frame.captureMonotonicSeconds - reference.atMonotonic) * 1000).toLong()
        val token = cooperativeGeneration
        cooperativeJob = blocScope.launch {
            var failure: Exception? = null
            val donors = try {
                withTimeout(500) { requireNotNull(cooperativeTransport).syncPeers(active, timestamp, peerState, frame.observations) }
            } catch (timeout: TimeoutCancellationException) {
                failure = timeout
                emptyList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
                emptyList()
            }
            messages.send(Message.CooperativeResult(token, snapshot, frame, timestamp, donors, failure))
        }
    }

    private suspend fun cooperativeCompleted(result: Message.CooperativeResult) {
        if (result.token != cooperativeGeneration || !state.value.sections.stage2 || session == null) return
        cooperativeJob = null
        if (result.error != null) {
            cooperativeEstimate = null
            mutableState.value = state.value.copy(estimate = state.value.autonomousEstimate,
                cooperativeStatus = "Cooperative sync failed: ${result.error.message}")
            logger.error("Cooperative sync failed", result.error)
            return
        }
        val capture = result.observations.captureMonotonicSeconds
        val now = clock.monotonicSeconds()
        if (now - capture !in 0.0..0.5 || capture <= lastCooperativeCapture ||
            state.value.autonomousEstimate?.let { it.monotonicSeconds > capture } == true) return
        require(result.donors.size <= 3 && result.donors.map { it.observationId }.distinct().size == result.donors.size &&
            result.donors.map { it.donorId }.distinct().size == result.donors.size) { "Invalid cooperative donor assignments" }
        var estimate: TrackEstimate? = null
        for (donor in result.donors) {
            require(donor.captureTimestampMs == result.timestamp) { "Mismatched donor timestamp" }
            val observation = result.observations.observations.singleOrNull { it.observationId == donor.observationId }
                ?: error("Unsolicited donor")
            val speedBound = (state.value.autonomousEstimate?.speedMps ?: 0.0).coerceAtLeast(0.0) + donor.speedMps
            val timeVariance = (speedBound * (guard.reference?.uncertaintyMs ?: 100.0) / 1000).pow(2)
            val corrected = result.snapshot.cooperativeFix(donor, observation.copy(
                visionVarianceMeters2 = observation.visionVarianceMeters2 + timeVariance), capture)
            if (corrected != null) estimate = corrected
        }
        if (estimate != null) {
            lastCooperativeCapture = capture
            cooperativeEstimate = estimate
            cooperativeFilter = result.snapshot
            mutableState.value = state.value.copy(cooperativeStatus = null)
            record(estimate, null)
        } else {
            mutableState.value = state.value.copy(cooperativeStatus = visionFailure ?:
                if (result.observations.observations.isEmpty()) "Waiting for calibrated camera observations"
                else "No geometrically confirmed donor passed the innovation gate")
        }
    }

    private suspend fun handle(event: TrackerEvent) {
        when (event) {
            is TrackerEvent.Start -> start(event.session)
            TrackerEvent.Stop -> {
                stopCooperative()
                generation++
                flushJob?.cancel()
                flushJob = null
                session = null
                clearMotionClassification()
                mutableState.value = state.value.copy(running = false)
            }
            is TrackerEvent.PlatformError -> fail(event.message, null)
            else -> if (session != null) {
                when (event) {
                    TrackerEvent.Tick -> tick()
                    is TrackerEvent.Position -> position(event.fix)
                    is TrackerEvent.Motion -> if (state.value.sections.stage1) motion(event.sample)
                    is TrackerEvent.ActivityChanged -> if (state.value.sections.stage1) activity(event.activity)
                    is TrackerEvent.Steps -> if (state.value.sections.stage1) steps(event)
                    is TrackerEvent.Gnss -> if (state.value.sections.stage1) {
                        if (!guard.evidence(event.evidence)) fail("Invalid GNSS evidence", null)
                        else if (guard.consumeTrip()) filter.restartInterferenceHold()
                    }
                }
            }
        }
    }

    private suspend fun start(value: TrackingSession) {
        val old = session
        if (old == value && state.value.running) return
        generation++
        stopCooperative()
        flushJob?.cancel()
        flushJob = null
        session = value
        lastFlush = Double.NEGATIVE_INFINITY
        sessionStartedAt = clock.monotonicSeconds()
        queuedSince = null
        if (old?.identity != value.identity) {
            filter = TrackingFilter(config)
            throttle = TrackThrottle(config)
            guard = TimeGuard()
            stop = StopAnchor(config.maxGnssAccuracyMeters)
            clearPark()
            clearMotionClassification()
            lastRaw = null
            lastDelivered = null
            loggedRejection = null
            lastRecorded = null
            lastStatisticsPoint = null
            lastStatisticsTime = null
            lastConfirmedPoint = null
            lastConfirmedTime = null
            pendingRouteBreak = false
            stopReacquisition = null
            stationaryStatisticsOrigins.clear()
            stationaryStatisticsMaxima.clear()
            lastPreciseTime = Double.NEGATIVE_INFINITY
            motion = null
            quietSamples = 0
            wakeSamples = 0
            gyroBias = 0.0
            clearCoast()
            previousPressure = null
            pressureRate = 0.0
            movingSince = null
            compassOffset = 0.0
            pendingStill = false
            resetMotionEvidence()
            mutableState.value = TrackerState(running = true, identity = value.identity, sections = state.value.sections)
        } else {
            mutableState.value = state.value.copy(running = true, identity = value.identity)
        }
        val queued = queue.size(value.identity)
        if (queued > 0) queuedSince = sessionStartedAt
        mutableState.value = state.value.copy(
            queuedPoints = queued,
            locationStale = false,
            uploadStalled = false,
        )
        if (state.value.sections.stage2) startCooperative()
    }

    private suspend fun position(fix: LocationFix) {
        val now = clock.monotonicSeconds()
        if (fix.source in setOf(LocationSource.fused, LocationSource.gps, LocationSource.network)) {
            val stats = state.value.statistics
            mutableState.value = state.value.copy(statistics = stats.copy(
                acquisitions = stats.acquisitions + (fix.source to ((stats.acquisitions[fix.source] ?: 0L) + 1)),
            ))
        }
        if (fix.source == LocationSource.network) {
            mutableState.value = state.value.copy(networkFixes = state.value.networkFixes + 1)
        }
        val age = now - fix.monotonicSeconds
        if (!age.isFinite() || age <= -2.0 || age > MAX_POSITION_FIX_AGE_SECONDS) {
            return reject("Fix outside -2..10 second age window")
        }
        if (fix.latitude.isFinite() && fix.longitude.isFinite() &&
            fix.accuracyMeters.isFinite() && fix.accuracyMeters > 0.0) {
            lastDelivered = fix
        }
        if (!state.value.sections.stage1) {
            require(listOf(fix.latitude, fix.longitude, fix.accuracyMeters, fix.speedMps, fix.bearingDegrees).all { it.isFinite() } &&
                abs(fix.latitude) <= 90 && abs(fix.longitude) <= 180 && fix.accuracyMeters > 0) { "Invalid raw position" }
            if (lastRaw?.let { fix.monotonicSeconds <= it.monotonicSeconds } == true) return
            lastRaw = fix
            mutableState.value = state.value.copy(
                estimate = rawEstimate(fix),
                lastFixTimeMs = clock.wallTimeMs(),
                locationStale = false,
                flags = emptySet(),
                rejection = null,
            )
            return
        }
        if (!fix.isPreciseFix() && now - lastPreciseTime <= 10.0) {
            return reject(if (fix.source == LocationSource.network) "Network fix superseded by recent GNSS"
                else "Coarse fix superseded by recent precise fix")
        }
        val rawGap = lastRaw?.let { now - it.monotonicSeconds }
        if (rawGap != null && rawGap >= TRACKING_GAP_WARNING_SECONDS &&
            stop.active && stopReacquisition == null) {
            stopReacquisition = StopReacquisition()
            stationaryConfirmed = false
            movementConfirmed = false
            confirmedMovementSpeedMps = null
            pendingRouteBreak = true
        }
        if (rawGap != null && rawGap >= config.predictionHorizonSeconds) pendingRouteBreak = true
        val previousPrediction = state.value.autonomousEstimate?.takeIf { it.source == LocationSource.deadReckoning }
        val controls = controls(now)
        val estimate = filter.fix(fix, controls.first, controls.second, state.value.activity == Activity.IN_VEHICLE,
            guard.strongCn0(fix.monotonicSeconds), guard.interference)
            ?: return reject(filter.rejection ?: "Rejected fix", fix)
        if (filter.interferenceHoldReleased) guard.clearInterference()
        lastRaw = fix
        if (previousPrediction != null && fix.source in setOf(LocationSource.gps, LocationSource.fused)) {
            val stats = state.value.statistics
            mutableState.value = state.value.copy(statistics = stats.copy(
                deadReckoningErrorMeters = stats.deadReckoningErrorMeters + distanceMeters(
                    previousPrediction.latitude, previousPrediction.longitude, fix.latitude, fix.longitude,
                ),
                deadReckoningRecoveries = stats.deadReckoningRecoveries + 1,
            ))
        }
        if (fix.isPreciseFix()) {
            lastPreciseTime = fix.monotonicSeconds
            notePreciseMotion(fix)
        }
        mutableState.value = state.value.copy(
            acceptedFixes = state.value.acceptedFixes + 1,
            lastFixTimeMs = clock.wallTimeMs(),
            locationStale = false,
            rejection = null,
        )
        val reacquisition = stopReacquisition
        if (reacquisition != null) {
            if (!reacquisition.observe(fix)) {
                record(estimate, fix, setOf("positionUnconfirmed", "routeBreak"), force = true)
                mutableState.value = state.value.copy(locationStale = true)
                return
            }
            stopReacquisition = null
            stop = StopAnchor(config.maxGnssAccuracyMeters)
            stationaryStatisticsOrigins.clear()
            stationaryStatisticsMaxima.clear()
            clearPark()
            resetMotionEvidence()
            sensors.setStationary(false)
            pendingRouteBreak = true
        }
        if (state.value.activity == Activity.WALKING && fix.speedMps > 0.7 && fix.bearingDegrees >= 0) {
            freshCompass(now)?.let { compassOffset = wrapRadians((fix.bearingDegrees - it) * RADIANS) / RADIANS }
        }
        val anchorAtFix = stop.active
        val departure = stop.confirmDeparture(fix)
        if (departure != null) {
            stop = StopAnchor(config.maxGnssAccuracyMeters)
            stationaryStatisticsOrigins.clear()
            stationaryStatisticsMaxima.clear()
            clearPark()
            stationaryConfirmed = departure.speedMps == 0.0
            movementConfirmed = departure.speedMps > 0.0
            confirmedMovementSpeedMps = departure.speedMps.takeIf { movementConfirmed }
        }

        val hadParkSamples = park.hasSamples()
        val parked = park.observe(fix)
        park.confirmedTravelSpeedMps?.let { speed ->
            stationaryConfirmed = false
            movementConfirmed = true
            confirmedMovementSpeedMps = speed
            if (stop.active) {
                stop = StopAnchor(config.maxGnssAccuracyMeters)
                stationaryStatisticsOrigins.clear()
                stationaryStatisticsMaxima.clear()
            }
        }
        if (parked) {
            stationaryConfirmed = true
            movementConfirmed = false
            confirmedMovementSpeedMps = null
            if (!stop.active) {
                filter.stationary()
                stop.begin((parkHold ?: estimate).copy(monotonicSeconds = estimate.monotonicSeconds))
            }
            sensors.setStationary(true)
            mutableState.value = state.value.copy(activity = Activity.STILL)
            clearPark()
        } else if (!park.hasSamples()) {
            parkHold = null
        } else if (!hadParkSamples && !stop.active) {
            parkHold = estimate.copy(speedMps = 0.0)
        }

        if (!stop.active && !movementConfirmed && quietMotion(now) && fix.speedMps in 0.0..<0.5 &&
            fix.source != LocationSource.network && slowSpeedConfirmed() && !pressureVeto(now)) {
            stationaryConfirmed = true
            movementConfirmed = false
            confirmedMovementSpeedMps = null
            filter.stationary()
            stop.begin(parkHold ?: estimate)
            clearPark()
        }
        if (state.value.activity == Activity.STILL && !stop.active) {
            sensors.setStationary(false)
            mutableState.value = state.value.copy(activity = Activity.UNKNOWN)
        }
        val pinned = if (!stop.active) parkHold?.takeIf { park.pinned() } else null
        // `estimate` is the filter fix from before a quiet return calls `filter.stationary`.
        val published = pinned?.copy(monotonicSeconds = estimate.monotonicSeconds) ?: estimate
        if (stop.active) {
            if (fix.source in setOf(LocationSource.gps, LocationSource.fused, LocationSource.network) &&
                (!config.antiFake || !fix.isMock)) {
                val origin = stationaryStatisticsOrigins.getOrPut(fix.source) { fix }
                val drift = distanceMeters(origin.latitude, origin.longitude, fix.latitude, fix.longitude)
                val previous = stationaryStatisticsMaxima[fix.source] ?: 0.0
                if (drift > previous) {
                    stationaryStatisticsMaxima[fix.source] = drift
                    val stats = state.value.statistics
                    val total = stats.stationaryDriftMetersBySource[fix.source] ?: 0.0
                    mutableState.value = state.value.copy(statistics = stats.copy(
                        stationaryDriftMetersBySource = stats.stationaryDriftMetersBySource +
                            (fix.source to (total + drift - previous)),
                    ))
                }
            }
            stop.driftMeters(fix)?.let { drift ->
                val old = state.value
                val count = old.stationaryDriftSamples + 1
                mutableState.value = old.copy(stationaryDriftSamples = count,
                    stationaryDriftMeanMeters = old.stationaryDriftMeanMeters +
                        (drift - old.stationaryDriftMeanMeters) / count,
                    stationaryDriftMaxMeters = max(old.stationaryDriftMaxMeters, drift))
            }
            stop.add(estimate, now)
        }
        if (!closeCoast(fix, published, now)) {
            if (stop.active) recordHold(now, fix)
            else record(published, fix, if (pinned != null) setOf("motionUnconfirmed") else emptySet())
        }
        noteSegment(fix, estimate, anchorAtFix, now)
        if (pendingStill && !movementConfirmed) {
            pendingStill = false
            activity(Activity.STILL)
        }
    }

    private suspend fun tick() {
        if (!state.value.sections.stage1) return
        val now = clock.monotonicSeconds()
        expireCooperative(now)
        val raw = lastRaw
        if (stop.active && raw != null &&
            now - raw.monotonicSeconds >= TRACKING_GAP_WARNING_SECONDS && stopReacquisition == null) {
            stopReacquisition = StopReacquisition()
            pendingRouteBreak = true
            stationaryConfirmed = false
            movementConfirmed = false
            confirmedMovementSpeedMps = null
        }
        if (stopReacquisition != null) {
            mutableState.value = state.value.copy(estimate = null, autonomousEstimate = null)
        } else if (stop.active) {
            recordHold(now, raw)
        } else if (raw != null && now - raw.monotonicSeconds > 2.0 &&
            state.value.activity != Activity.WALKING && state.value.activity != Activity.STILL) {
            // Quiet IMU alone cannot distinguish a parked car from constant-speed driving.
            if (stationaryConfirmed && quietMotion(now) && raw.speedMps in 0.0..<0.5 &&
                slowSpeedConfirmed() && !pressureVeto(now) &&
                now - raw.monotonicSeconds <= config.predictionHorizonSeconds) {
                val held = state.value.autonomousEstimate
                if (held != null) {
                    filter.stationary()
                    stop.begin(held.copy(monotonicSeconds = now))
                    heldEstimate(now)?.let { record(it, raw) }
                } else {
                    filter.stationary()
                    predict(now)
                }
            } else {
                predict(now)
            }
        }
        val missingMotion = motion?.let {
            now - it.monotonicSeconds !in 0.0..1.0 ||
                it.longitudinalAcceleration == null || it.yawRateRadians == null
        } != false
        if (!stop.active && raw != null &&
            (now - raw.monotonicSeconds > config.predictionHorizonSeconds ||
                missingMotion && now - raw.monotonicSeconds > MISSING_MOTION_CLEAR_SECONDS)) {
            val cooperative = freshCooperative(now)
            mutableState.value = state.value.copy(estimate = cooperative, autonomousEstimate = null,
                rejection = if (cooperative == null) "No reliable position: prediction horizon exceeded" else null)
        }
        recordDeliveryMark(now)
        val speed = state.value.estimate?.speedMps ?: 0.0
        if (now - lastFlush >= throttle.flushIntervalSeconds(speed, stop.active) && flushJob == null) scheduleFlush(now)
        val source = state.value.estimate?.source
        val ref = guard.reference?.takeIf { now - it.atMonotonic in 0.0..300.0 }
        val gnss = guard.gnss?.takeIf { now - it.monotonicSeconds in 0.0..5.0 }
        val wall = clock.wallTimeMs()
        val stats = state.value.statistics.copy(
            serverClockOffsetMs = ref?.let { wall - (it.serverTimeMs + (now - it.atMonotonic) * 1000) },
            gnssClockOffsetMs = gnss?.utcTimeMs?.let { wall - (it + (now - gnss.monotonicSeconds) * 1000) },
            gnssMeanCn0DbHz = gnss?.meanCn0DbHz,
            gnssUsedCn0DbHz = gnss?.strongCn0DbHz,
        )
        val lastFixAge = lastRaw?.let { now - it.monotonicSeconds } ?: (now - sessionStartedAt)
        val pendingSince = queuedSince
        mutableState.value = state.value.copy(
            flags = flags(now, source),
            statistics = stats,
            locationStale = stopReacquisition != null || lastFixAge >= TRACKING_GAP_WARNING_SECONDS,
            uploadStalled = pendingSince?.let { now - it >= UPLOAD_STALL_WARNING_SECONDS } ?: false,
        )
    }

    private fun heldEstimate(now: Double) =
        stop.estimate(now, lastPreciseTime.takeIf { it.isFinite() && it > 0.0 })

    /**
     * A crawl that is still farther from the raw fix than the estimate cap is not a position.
     * One point is stored on the raw fix, and the anchor restarts there.
     * A speed-legal chord from the last confirmed point is kept; `routeBreak` is not forced.
     */
    private suspend fun recordHold(now: Double, raw: LocationFix?) {
        val held = heldEstimate(now) ?: return
        val fresh = raw?.takeIf {
            val age = now - it.monotonicSeconds
            age.isFinite() && age > -2.0 && age <= MAX_POSITION_FIX_AGE_SECONDS && it.isPreciseFix()
        }
        if (fresh != null &&
            distanceMeters(held.latitude, held.longitude, fresh.latitude, fresh.longitude) >
            config.maxEstimateAccuracyMeters
        ) {
            val snapped = held.copy(
                latitude = fresh.latitude,
                longitude = fresh.longitude,
                accuracyMeters = fresh.accuracyMeters,
                speedMps = 0.0,
                monotonicSeconds = now,
                source = LocationSource.stationary,
            )
            stop = StopAnchor(config.maxGnssAccuracyMeters)
            stop.begin(snapped)
            pendingRouteBreak = true
            record(heldEstimate(now) ?: snapped, fresh, force = true)
            return
        }
        record(held, raw)
    }

    private suspend fun recordDeliveryMark(now: Double) {
        val delivered = lastDelivered ?: return
        val age = now - delivered.monotonicSeconds
        val recordedAt = lastStatisticsTime ?: sessionStartedAt
        if (!delivered.isPreciseFix() || age !in -2.0..MAX_POSITION_FIX_AGE_SECONDS ||
            now - recordedAt < config.predictionHorizonSeconds) return
        val mark = TrackEstimate(
            latitude = delivered.latitude,
            longitude = delivered.longitude,
            accuracyMeters = delivered.accuracyMeters,
            speedMps = 0.0,
            bearingDegrees = delivered.bearingDegrees.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
            monotonicSeconds = now,
            source = delivered.source,
        )
        pendingRouteBreak = true
        record(mark, delivered, setOf("positionUnconfirmed", "routeBreak"), force = true)
    }

    private suspend fun predict(now: Double) {
        val sample = motion
        val preciseAt = lastRaw?.takeIf { it.isPreciseFix() }?.monotonicSeconds
            ?: lastPreciseTime.takeIf { it > Double.NEGATIVE_INFINITY }
        // A sample motion() rejected never lands in `motion`. One earlier than the last precise fix does not start a coast.
        if (sample == null || preciseAt == null || sample.monotonicSeconds < preciseAt) return
        val age = now - sample.monotonicSeconds
        val gap = now - preciseAt
        val fresh = age in 0.0..1.0
        // Exactly 1 s still uses the sample. A longer hole keeps speed only while the gap stays under 15 s.
        val constantSpeedHole = !fresh && age > 1.0 && gap > 2.0 && gap < MISSING_MOTION_CLEAR_SECONDS
        if (!fresh && !constantSpeedHole) return
        val acceleration = if (constantSpeedHole) 0.0 else sample.longitudinalAcceleration ?: 0.0
        val yawRate = if (constantSpeedHole) 0.0 else (sample.yawRateRadians?.minus(gyroBias) ?: 0.0)
        val estimate = filter.predict(now, acceleration, yawRate,
            state.value.activity == Activity.IN_VEHICLE)
        if (estimate == null) {
            if (trustedCourse && coastStarted && !coastFrozen) {
                coastFrozen = true
                coastFrozenRadius = coastAccuracy
            }
            val cooperative = freshCooperative(now)
            mutableState.value = state.value.copy(estimate = cooperative, autonomousEstimate = null,
                rejection = if (cooperative == null) "Prediction exceeds time or uncertainty limit" else null)
        } else if (trustedCourse) {
            val shown = estimate.copy(bearingDegrees = bearingDegrees(coastCourseRadians()))
            extendCoast(now, sample, shown)
            mutableState.value = state.value.copy(estimate = shown, autonomousEstimate = shown, rejection = null)
        } else {
            record(estimate, null)
        }
    }

    private fun freshCooperative(now: Double): TrackEstimate? =
        cooperativeEstimate?.takeIf { state.value.sections.stage2 && now - it.monotonicSeconds in 0.0..0.5 }

    private fun expireCooperative(now: Double) {
        if (cooperativeEstimate?.let { now - it.monotonicSeconds > 0.5 } == true) {
            cooperativeEstimate = null
            mutableState.value = state.value.copy(estimate = state.value.autonomousEstimate,
                cooperativeStatus = visionFailure ?: "No fresh confirmed donor")
        }
    }

    private fun motion(sample: MotionSample) {
        if (!(listOf(sample.monotonicSeconds, sample.linearAccelerationMagnitude) +
                listOfNotNull(sample.longitudinalAcceleration, sample.yawRateRadians)).all { it.isFinite() } ||
            sample.linearAccelerationMagnitude < 0) {
            reject("Invalid motion sample")
            return
        }
        if (clock.monotonicSeconds() - sample.monotonicSeconds !in 0.0..1.0) {
            reject("Stale or future motion sample")
            return
        }
        if (motion?.let { sample.monotonicSeconds <= it.monotonicSeconds } == true) return
        val quiet = sample.linearAccelerationMagnitude < 0.2
        quietSamples = if (quiet) min(quietSamples + 1, 1000) else 0
        val yawRate = sample.yawRateRadians
        val stationaryEvidence = stop.active || state.value.activity == Activity.STILL || lastRaw?.let {
            it.source != LocationSource.network && it.speedMps in 0.0..<0.5 &&
                sample.monotonicSeconds - it.monotonicSeconds in 0.0..5.0
        } == true
        if (quiet && stationaryEvidence && yawRate != null && abs(yawRate - gyroBias) < 0.05) {
            gyroBias = 0.98 * gyroBias + 0.02 * yawRate
        }
        sample.pressureHpa?.takeIf { it.isFinite() && it > 0 }?.let { pressure ->
            previousPressure?.let { (time, previous) ->
                val dt = sample.monotonicSeconds - time
                if (dt > 0) pressureRate = (pressure - previous) / dt
            }
            previousPressure = sample.monotonicSeconds to pressure
        }
        motion = sample
        filter.observeMotion(sample.monotonicSeconds, sample.longitudinalAcceleration,
            sample.yawRateRadians?.minus(gyroBias))
        cooperativeFilter?.observeMotion(sample.monotonicSeconds, sample.longitudinalAcceleration,
            sample.yawRateRadians?.minus(gyroBias))
        if (sample.linearAccelerationMagnitude > 0.8) {
            wakeSamples++
            if (movingSince == null) movingSince = sample.monotonicSeconds
        } else {
            wakeSamples = 0
            movingSince = null
        }
        noteYaw(sample)
        if (state.value.activity == Activity.STILL && wakeSamples >= 3) {
            stationaryConfirmed = false
            sensors.setStationary(false)
            mutableState.value = state.value.copy(activity = Activity.UNKNOWN)
        }
        val moving = movingSince
        if (stop.active && moving != null && sample.monotonicSeconds - moving >= 5.0 &&
            sample.monotonicSeconds - lastPreciseTime > 5.0) {
            stop = StopAnchor(config.maxGnssAccuracyMeters)
            stationaryConfirmed = false
            stationaryStatisticsOrigins.clear()
            stationaryStatisticsMaxima.clear()
            clearPark()
        }
    }

    private fun clearPark() {
        park = ParkedMotion()
        parkHold = null
    }

    private fun clearMotionClassification() {
        stationaryConfirmed = false
        movementConfirmed = false
        confirmedMovementSpeedMps = null
    }

    private fun activity(value: Activity) {
        if (value == Activity.STILL && movementConfirmed) return
        if (value == Activity.STILL && pressureVeto(clock.monotonicSeconds())) {
            pendingStill = true
            return
        }
        if (value == Activity.STILL && !stop.active &&
            (lastRaw == null || state.value.estimate == null ||
                clock.monotonicSeconds() - (lastRaw?.monotonicSeconds ?: 0.0) > config.predictionHorizonSeconds)) {
            pendingStill = true
            return
        }
        if (value == Activity.STILL && lastRaw?.let {
                it.source != LocationSource.network && it.speedMps > 1.0 &&
                    it.hasReliableSpeed() &&
                    clock.monotonicSeconds() - it.monotonicSeconds <= 5.0
            } == true) {
            pendingStill = true
            return
        }
        if (value != Activity.STILL) pendingStill = false
        if (value != Activity.STILL) stationaryConfirmed = false
        if (value == state.value.activity) return
        if (value == Activity.STILL) {
            filter.stationary()?.let { estimate ->
                stop.begin(estimate.copy(monotonicSeconds = clock.monotonicSeconds()))
            }
        }
        sensors.setStationary(value == Activity.STILL)
        mutableState.value = state.value.copy(activity = value)
    }

    private suspend fun steps(event: TrackerEvent.Steps) {
        if (state.value.activity != Activity.WALKING || stop.active) return
        if (event.count !in 1..10) return reject("Step count outside 1..10")
        val now = clock.monotonicSeconds()
        val observed = event.monotonicSeconds ?: return reject("Step observation time missing")
        if (!observed.isFinite() || now - observed !in 0.0..2.0) return reject("Stale step observation")
        val lastFix = lastRaw ?: return
        if (now - lastFix.monotonicSeconds <= 2.0) return
        val compass = freshCompass(now) ?: return reject("Walking prediction requires fresh compass heading")
        filter.pedestrianSteps(observed, event.count, compass + compassOffset)?.let { record(it, null) }
    }

    private fun freshCompass(now: Double): Double? =
        motion?.takeIf { now - it.monotonicSeconds in 0.0..2.0 }?.compassDegrees?.takeIf { it.isFinite() }

    private fun controls(now: Double): Pair<Double, Double> =
        motion?.takeIf { now - it.monotonicSeconds in 0.0..1.0 }?.let {
            (it.longitudinalAcceleration ?: 0.0) to (it.yawRateRadians?.minus(gyroBias) ?: 0.0)
        } ?: (0.0 to 0.0)

    private fun resetMotionEvidence() {
        sawPreciseMotion = false
        consecutiveSlowPreciseFixes = 0
    }

    private fun notePreciseMotion(fix: LocationFix) {
        if (fix.speedMps >= 0.5 && fix.hasReliableSpeed()) {
            sawPreciseMotion = true
            consecutiveSlowPreciseFixes = 0
        } else if (fix.speedMps >= 0.0) {
            consecutiveSlowPreciseFixes++
        }
    }

    /** A single slow Doppler sample after real motion is a dropout, not a stop. */
    private fun slowSpeedConfirmed() = !sawPreciseMotion || consecutiveSlowPreciseFixes >= 2

    private fun quietMotion(now: Double): Boolean =
        quietSamples >= 10 && motion?.let { now - it.monotonicSeconds in 0.0..1.0 } == true

    private fun pressureVeto(now: Double): Boolean =
        previousPressure?.let { now - it.first in 0.0..2.0 && abs(pressureRate) >= 0.02 } == true

    private fun flags(now: Double, source: LocationSource?): Set<String> = buildSet {
        addAll(guard.flags(now, clock.wallTimeMs(), source != LocationSource.network))
        // A GNSS clock that disagrees with the server is evidence, not a dropped fix.
        if (source != LocationSource.network && guard.suspect(now)) add("gnssTimeUnverified")
        if (source == LocationSource.network || lastRaw?.source == LocationSource.network) add("networkFallback")
        if (!stop.active && lastRaw?.let {
                now - it.monotonicSeconds > config.predictionHorizonSeconds ||
                    state.value.estimate == null && now - it.monotonicSeconds > MISSING_MOTION_CLEAR_SECONDS
            } == true) {
            add(if (source == LocationSource.cooperative) "gnssStale" else "positionStale")
        }
        if (source == LocationSource.cooperative) add("cooperative")
        if (source == LocationSource.deadReckoning) {
            add("predicted")
            if (motion?.let { now - it.monotonicSeconds > 1.0 ||
                    it.longitudinalAcceleration == null || it.yawRateRadians == null } != false) add("imuUnavailable")
        }
    }

    private suspend fun record(
        estimate: TrackEstimate,
        raw: LocationFix?,
        extraFlags: Set<String> = emptySet(),
        force: Boolean = false,
        publish: Boolean = true,
        stepMeters: Double? = null,
    ) {
        val active = session ?: return
        val now = clock.monotonicSeconds()
        val deviceTimeMs = clock.wallTimeMs()
        val currentRaw = raw?.takeIf {
            val age = now - it.monotonicSeconds
            age.isFinite() && age > -2.0 && age <= MAX_POSITION_FIX_AGE_SECONDS
        }
        val movingSpeed = confirmedMovementSpeedMps?.takeIf {
            movementConfirmed && currentRaw != null && currentRaw.source != LocationSource.network
        }
        val recordSpeed = when {
            stationaryConfirmed -> 0.0
            movingSpeed != null -> movingSpeed.coerceIn(0.0, MAX_TRACK_SPEED_MPS)
            else -> estimate.speedMps.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(MAX_TRACK_SPEED_MPS)
        }
        val estimateForRecord = recordSpeed?.let { estimate.copy(speedMps = it) } ?: estimate
        val activeFlags = flags(now, estimate.source)
        val due = force ||
            (pendingRouteBreak && "positionUnconfirmed" !in extraFlags) ||
            throttle.shouldRecord(estimateForRecord, stationary = stationaryConfirmed)
        if (publish) {
            mutableState.value = state.value.copy(estimate = estimateForRecord, flags = activeFlags + extraFlags,
                autonomousEstimate = if (estimate.source == LocationSource.cooperative)
                    state.value.autonomousEstimate else estimateForRecord)
        }
        if (!due) return
        val pointFlags = activeFlags.toMutableSet()
        pointFlags.addAll(extraFlags)
        if (raw != null && currentRaw == null) pointFlags += "rawFixStale"
        val observedAtMs = currentRaw?.let { fix ->
            val ageSeconds = (now - fix.monotonicSeconds).coerceAtLeast(0.0)
            val monotonicObservedAtMs = deviceTimeMs - (ageSeconds * 1000.0).toLong()
            val timeSkewMs = fix.observedAtMs.toDouble() - monotonicObservedAtMs.toDouble()
            if (abs(timeSkewMs) > RAW_OBSERVATION_TIME_SKEW_MS) {
                pointFlags += "rawObservationTimeRebased"
                monotonicObservedAtMs
            } else {
                fix.observedAtMs
            }
        } ?: deviceTimeMs
        val matched = mapMatcher?.match(estimateForRecord) ?: estimateForRecord
        require(listOf(matched.latitude, matched.longitude, matched.accuracyMeters, matched.speedMps,
            matched.bearingDegrees).all { it.isFinite() } && abs(matched.latitude) <= 90 &&
            abs(matched.longitude) <= 180 && matched.accuracyMeters > 0) { "Invalid map matching result" }
        val confirmed = "positionUnconfirmed" !in pointFlags
        val anchor = lastConfirmedPoint
        val elapsed = lastConfirmedTime?.let { now - it }
        val chord = anchor?.let {
            distanceMeters(it.smoothedLatitude, it.smoothedLongitude, matched.latitude, matched.longitude)
        }
        // Accuracy and a long gap do not drop a chord the vehicle could actually have driven.
        val tooFast = stepMeters == null && anchor != null && chord != null && chord > 0.0 &&
            (elapsed == null || elapsed <= 0.0 || chord / elapsed > MAX_TRACK_SPEED_MPS)
        val routeBreak = stepMeters == null && anchor != null && (!confirmed || tooFast)
        if (routeBreak) pointFlags += "routeBreak"
        val distance = when {
            routeBreak -> null
            stepMeters != null -> stepMeters
            anchor == null -> 0.0
            else -> chord
        }
        val phantomDistance = if (routeBreak) null else if (anchor?.source == LocationSource.stationary &&
            matched.source == LocationSource.stationary
        ) distance else 0.0
        val point = TrackPoint(
            id = idGenerator.newId(),
            rawLatitude = currentRaw?.latitude, rawLongitude = currentRaw?.longitude,
            rawAccuracyMeters = currentRaw?.accuracyMeters,
            smoothedLatitude = matched.latitude, smoothedLongitude = matched.longitude,
            smoothedAccuracyMeters = matched.accuracyMeters,
            speedMps = when {
                stationaryConfirmed -> 0.0
                movingSpeed != null -> movingSpeed.coerceIn(0.0, MAX_TRACK_SPEED_MPS)
                matched.source == LocationSource.network -> null
                matched.speedMps.isFinite() && matched.speedMps > 0.0 ->
                    matched.speedMps.coerceAtMost(MAX_TRACK_SPEED_MPS)
                "positionUnconfirmed" in pointFlags -> 0.0
                else -> null
            },
            bearingDegrees = matched.bearingDegrees.takeUnless { matched.source == LocationSource.network },
            deviceTimeMs = deviceTimeMs,
            observedAtMs = observedAtMs,
            source = matched.source, isMock = currentRaw?.isMock ?: lastRaw?.isMock ?: false,
            flags = pointFlags.sorted(),
            trackIncrementMeters = distance,
            phantomIncrementMeters = phantomDistance,
        )
        require(point.id.matches(Regex("[0-9a-f]{32}"))) { "Point ID must be 16 secure random bytes in hex" }
        queue.append(active.identity, point)
        if (state.value.queuedPoints == 0L) queuedSince = now
        val stats = state.value.statistics
        mutableState.value = state.value.copy(statistics = stats.copy(
            enqueuedPoints = stats.enqueuedPoints + 1,
            trackMeters = stats.trackMeters + (distance ?: 0.0),
            stationaryTrackMeters = stats.stationaryTrackMeters + (phantomDistance ?: 0.0),
        ))
        lastStatisticsPoint = point
        lastStatisticsTime = now
        if ("positionUnconfirmed" !in point.flags) {
            lastConfirmedPoint = point
            lastConfirmedTime = now
        }
        pendingRouteBreak = false
        throttle.recorded(matched)
        lastRecorded = matched
        mutableState.value = state.value.copy(queuedPoints = state.value.queuedPoints + 1)
    }

    private fun scheduleFlush(now: Double) {
        val active = session ?: return
        val token = generation
        val needsTime = guard.needsReference(now)
        lastFlush = now
        flushJob = blocScope.launch {
            var reference: TimeReference? = null
            var batch = emptyList<TrackPoint>()
            var accepted = emptyList<String>()
            var failure: Exception? = null
            try {
                withTimeout(30_000) {
                    if (needsTime) {
                        val start = clock.monotonicSeconds()
                        val server = transport.serverTime(active)
                        val end = clock.monotonicSeconds()
                        require(end >= start && server.serverTimeMs > 0) { "Invalid server time sample" }
                        reference = TimeReference(server.serverTimeMs, (start + end) / 2, (end - start) * 500)
                    }
                    batch = queue.peek(active.identity, 100)
                    if (batch.isNotEmpty()) accepted = transport.ingest(active, batch)
                }
            } catch (timeout: TimeoutCancellationException) {
                failure = timeout
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
            }
            messages.send(Message.Flushed(token, active, batch, accepted, reference, failure))
        }
    }

    private suspend fun completed(result: Message.Flushed) {
        if (result.generation != generation || result.session != session) return
        flushJob = null
        result.reference?.let { guard.reference = it }
        if (result.error != null) {
            fail("Upload failed", result.error)
            return
        }
        val submitted = result.batch.map { it.id }.toSet()
        val accepted = result.acceptedIds.toSet()
        require(accepted.size == result.acceptedIds.size && accepted.all { it in submitted }) { "Invalid acceptedIds response" }
        val prefix = result.batch.takeWhile { it.id in accepted }.map { it.id }
        if (result.batch.isNotEmpty()) {
            require(prefix.isNotEmpty()) { "Server did not accept the FIFO head" }
            queue.acknowledge(result.session.identity, prefix)
        }
        val remaining = queue.size(result.session.identity)
        queuedSince = when {
            remaining == 0L -> null
            result.batch.isNotEmpty() -> clock.monotonicSeconds()
            else -> queuedSince
        }
        mutableState.value = state.value.copy(
            queuedPoints = remaining,
            lastUploadTimeMs = clock.wallTimeMs(), error = null,
        )
    }

    /**
     * A rejected precise fix still marks where the receiver was. The throttle keeps the cadence,
     * and the point does not move the mileage anchor. Without an interference hold the speed
     * stays inside 0..220 km/h. While the hold is up the speed is 0.
     */
    private suspend fun recordRejected(fix: LocationFix) {
        val legalSpeed = if (guard.interference) 0.0
            else fix.speedMps.takeIf { it.isFinite() && it in 0.0..MAX_TRACK_SPEED_MPS } ?: 0.0
        val stationary = legalSpeed < 0.5
        record(
            TrackEstimate(
                latitude = fix.latitude,
                longitude = fix.longitude,
                accuracyMeters = fix.accuracyMeters,
                speedMps = if (stationary) 0.0 else legalSpeed,
                bearingDegrees = fix.bearingDegrees.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                monotonicSeconds = fix.monotonicSeconds,
                source = if (stationary) LocationSource.stationary else fix.source,
            ),
            fix,
            setOf("positionUnconfirmed"),
            publish = false,
        )
    }

    /** Raw phone yaw, without the learned [gyroBias]. The mount offset is applied only after agreement. */
    private fun noteYaw(sample: MotionSample) {
        val rate = sample.yawRateRadians?.takeIf { it.isFinite() }
        val markTime = yawMarkTime
        val markRate = yawMarkRate
        if (markTime != null && markRate != null && sample.monotonicSeconds > markTime) {
            val turn = markRate * (sample.monotonicSeconds - markTime)
            val start = segmentFix?.monotonicSeconds
            if (start != null && markTime >= start && sample.monotonicSeconds > start) {
                segmentYaw += turn
                segmentYawSamples++
            }
            if (trustedCourse) coastYawIntegral = wrapRadians(coastYawIntegral + turn)
        }
        yawMarkTime = sample.monotonicSeconds
        yawMarkRate = rate
    }

    private fun noteSegment(fix: LocationFix, estimate: TrackEstimate, anchorAtFix: Boolean, now: Double) {
        if (!fix.isPreciseFix() || fix.isMock ||
            (fix.source != LocationSource.gps && fix.source != LocationSource.fused)
        ) return
        fix.speedMps.takeIf { it.isFinite() && it in 0.0..MAX_TRACK_SPEED_MPS }?.let { heldPreciseSpeed = it }
        heldLatitude = estimate.latitude
        heldLongitude = estimate.longitude
        val start = segmentFix
        if (start != null) considerTrust(start, fix, anchorAtFix, now)
        segmentFix = fix
        segmentYaw = 0.0
        segmentYawSamples = 0
        yawMarkTime = fix.monotonicSeconds
        yawMarkRate = null
        coastStarted = false
    }

    private fun considerTrust(start: LocationFix, later: LocationFix, anchorAtFix: Boolean, now: Double) {
        if (anchorAtFix || interferenceFlags(now, later.source)) return
        if (start.source != LocationSource.gps && start.source != LocationSource.fused) return
        if (!start.isPreciseFix() || !later.isPreciseFix() || start.isMock || later.isMock) return
        if (later.speedMps <= 0.3) return
        if (start.bearingDegrees < 0.0 || later.bearingDegrees < 0.0) return
        if (!start.bearingDegrees.isFinite() || !later.bearingDegrees.isFinite()) return
        if (segmentYawSamples < 1) return
        if (distanceMeters(start.latitude, start.longitude, later.latitude, later.longitude) < 8.0) return
        val gnssDelta = wrapRadians((later.bearingDegrees - start.bearingDegrees) * RADIANS)
        if (abs(wrapRadians(gnssDelta - segmentYaw)) <= MOUNT_YAW_AGREEMENT_RADIANS) {
            trustedCourse = true
            mountYawOffset = wrapRadians(later.bearingDegrees * RADIANS - segmentYaw)
            coastYawIntegral = segmentYaw
        } else {
            trustedCourse = false
            mountYawOffset = 0.0
            coastYawIntegral = 0.0
            discardCoastJournal()
        }
    }

    private fun coastCourseRadians() = wrapRadians(mountYawOffset + coastYawIntegral)

    private fun coastSpeed(sample: MotionSample): Double? {
        val host = sample.alongTrackSpeedMps
        if (host != null && host.isFinite() && host >= 0.0 && host <= MAX_TRACK_SPEED_MPS) return host
        return heldPreciseSpeed
    }

    private fun extendCoast(now: Double, sample: MotionSample, estimate: TrackEstimate) {
        val speed = coastSpeed(sample) ?: return
        if (!heldLatitude.isFinite() || !heldLongitude.isFinite()) return
        if (!coastStarted) {
            val origin = segmentFix?.monotonicSeconds ?: return
            coastLat = heldLatitude
            coastLon = heldLongitude
            coastCursor = origin
            coastStarted = true
        }
        if (!coastCursor.isFinite() || now <= coastCursor) return
        val course = coastCourseRadians()
        val dt = now - coastCursor
        val stepMeters = speed * dt
        val moved = moveBy(coastLat, coastLon, course, stepMeters)
        coastLat = moved.first
        coastLon = moved.second
        coastCursor = now
        coastAccuracy = estimate.accuracyMeters
        coastPendingSeconds += dt
        coastPendingMeters += stepMeters
        if (coastFrozen) return
        val sinceFix = segmentFix?.let { now - it.monotonicSeconds } ?: return
        if (sinceFix > config.predictionHorizonSeconds || estimate.accuracyMeters > config.maxEstimateAccuracyMeters ||
            coastJournal.size >= COAST_JOURNAL_LIMIT
        ) {
            coastFrozen = true
            coastFrozenRadius = estimate.accuracyMeters
            return
        }
        if (lastJournalTime.isFinite() && now - lastJournalTime < 1.0) return
        val interval = coastPendingSeconds
        val rowSpeed = if (interval > 0.0) coastPendingMeters / interval else speed
        coastJournal.add(CoastMark(now, interval, rowSpeed, course, coastLat, coastLon, estimate.accuracyMeters))
        lastJournalTime = now
        coastPendingSeconds = 0.0
        coastPendingMeters = 0.0
    }

    private fun moveBy(lat: Double, lon: Double, courseRadians: Double, meters: Double): Pair<Double, Double> {
        val north = meters * cos(courseRadians)
        val east = meters * sin(courseRadians)
        val nextLat = lat + north / EARTH_RADIUS_METERS / RADIANS
        val nextLon = lon + east /
            (EARTH_RADIUS_METERS * cos(lat * RADIANS).coerceAtLeast(1e-8)) / RADIANS
        return nextLat to nextLon
    }

    private suspend fun closeCoast(fix: LocationFix, estimate: TrackEstimate, now: Double): Boolean {
        if (coastJournal.isEmpty()) return false
        val closing = fix.isPreciseFix() && !fix.isMock &&
            (fix.source == LocationSource.gps || fix.source == LocationSource.fused)
        if (!closing || !trustedCourse || interferenceFlags(now, fix.source)) {
            if (closing) discardCoastJournal()
            return false
        }
        val end = coastJournal.last()
        val radius = if (coastFrozen) coastFrozenRadius else min(coastAccuracy, config.maxEstimateAccuracyMeters)
        val miss = distanceMeters(end.latitude, end.longitude, fix.latitude, fix.longitude)
        val anchor = lastConfirmedPoint
        val elapsed = lastConfirmedTime?.let { now - it }
        val chord = anchor?.let {
            distanceMeters(it.smoothedLatitude, it.smoothedLongitude, fix.latitude, fix.longitude)
        }
        val tooFast = anchor != null && chord != null && chord > 0.0 &&
            (elapsed == null || elapsed <= 0.0 || chord / elapsed > MAX_TRACK_SPEED_MPS)
        if (miss > radius || tooFast) {
            discardCoastJournal()
            return false
        }
        val marks = coastJournal.toList()
        discardCoastJournal()
        for (mark in marks) {
            record(
                TrackEstimate(
                    latitude = mark.latitude,
                    longitude = mark.longitude,
                    accuracyMeters = mark.accuracyMeters.coerceAtLeast(3.0),
                    speedMps = mark.speedMps,
                    bearingDegrees = bearingDegrees(mark.courseRadians),
                    monotonicSeconds = mark.time,
                    source = LocationSource.deadReckoning,
                ),
                null,
                force = true,
                stepMeters = mark.speedMps * mark.intervalSeconds,
            )
        }
        val tail = marks.last()
        val remainder = distanceMeters(tail.latitude, tail.longitude, fix.latitude, fix.longitude)
        record(estimate, fix, force = true, stepMeters = remainder)
        return true
    }

    private fun interferenceFlags(now: Double, source: LocationSource): Boolean {
        val active = flags(now, source)
        return "suspectedInterference" in active || "suspectedSpoofing" in active
    }

    private fun discardCoastJournal() {
        coastJournal.clear()
        coastStarted = false
        coastFrozen = false
        coastFrozenRadius = config.maxEstimateAccuracyMeters
        coastAccuracy = config.maxEstimateAccuracyMeters
        coastCursor = Double.NaN
        lastJournalTime = Double.NaN
        coastPendingSeconds = 0.0
        coastPendingMeters = 0.0
    }

    private fun clearCoast() {
        trustedCourse = false
        mountYawOffset = 0.0
        coastYawIntegral = 0.0
        segmentFix = null
        segmentYaw = 0.0
        segmentYawSamples = 0
        yawMarkTime = null
        yawMarkRate = null
        heldPreciseSpeed = null
        heldLatitude = Double.NaN
        heldLongitude = Double.NaN
        discardCoastJournal()
    }

    private fun reject(reason: String) {
        val stats = state.value.statistics
        mutableState.value = state.value.copy(rejection = reason, rejectedFixes = state.value.rejectedFixes + 1,
            statistics = stats.copy(rejections = stats.rejections + (reason to ((stats.rejections[reason] ?: 0L) + 1))))
        if (loggedRejection != reason) {
            loggedRejection = reason
            logger.error("Rejected fix: $reason", null)
        }
    }

    private suspend fun reject(reason: String, fix: LocationFix) {
        reject(reason)
        val candidate = fix.takeIf {
            it.isPreciseFix() && !it.isMock &&
                it.latitude.isFinite() && it.longitude.isFinite() &&
                it.accuracyMeters.isFinite() && it.accuracyMeters > 0.0 &&
                it.monotonicSeconds.isFinite()
        } ?: return
        val age = clock.monotonicSeconds() - candidate.monotonicSeconds
        if (!age.isFinite() || age <= -2.0 || age > MAX_POSITION_FIX_AGE_SECONDS) return
        recordRejected(candidate)
    }

    private fun fail(message: String, cause: Throwable?) {
        logger.error(message, cause)
        mutableState.value = state.value.copy(error = if (cause == null) message else "$message: ${cause.message}")
    }
}
