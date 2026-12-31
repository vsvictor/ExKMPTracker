# Changelog

[Українською](changelog.uk.md) | **English**

## 1.1.28

- Filter is not shifted while interference persists; IMU gaps do not cut prediction; stationary course is not updated from zero speed; the quiet return closes through one path; body speed is held and gaps are closed.

## 1.1.27

- Legitimate chord is computed from the anchor; rejected fixes are recorded; quiet stream is refreshed.

## 1.1.26

- Slow GNSS fixes are recorded more densely; slow turns are recorded from 8 m.
- Anchor is released after two consecutive steps inside the cluster.
- Three agreeing fixes no longer force the filter; network fixes no longer pull the average.
- Course updates from 0.3 m/s after an 8 m shift.

## 1.1.25

- Extend the maximum prediction horizon to 180 seconds while retaining the uncertainty
  limit, fresh IMU requirements, and existing 15-second fix reinitialization safeguard.

## 1.1.24

- Doppler speed only influences the filter when its reported accuracy is
  reliable. Compact, unconfirmed GNSS clouds stay anchored while their raw
  fixes remain available and are marked `motionUnconfirmed`; accumulated
  consistent progress still confirms slow travel.
- Dead-reckoning points are no longer published without fresh acceleration and
  yaw-rate samples.
- Confirmed sessions can be restored after boot or package replacement only
  through the host gate, an intact encrypted session, and valid background
  tracking permissions. Explicit stops disable the persistent restore gate.
- The tracker exposes two-minute location-gap and queued-upload-stall states;
  Android shows a health notification. Unacknowledged encrypted FIFO points
  continue to retry, and host UI can react to service disconnection.

## 1.1.23

- Position-derived travel now requires multiple accuracy-supported progress
  steps, so one accepted GPS displacement cannot trigger a movement speed.

## 1.1.22

- Confirmed coordinate-derived travel cannot be re-anchored as stationary by
  quiet IMU data and repeated zero-speed fixes; a new stationary dwell must be
  confirmed first.

## 1.1.21

- When GPS speed remains zero during confirmed travel, the tracker now reports
  speed derived from the accepted coordinate path. It reports zero only after
  a stationary dwell is confirmed; uncertain speed remains unknown.

## 1.1.20

- A stationary anchor now releases after sustained, accurate displacement or
  consistent movement even when the location provider reports zero speed. A
  single GPS jump still cannot release it.
- Stationary heartbeats stop copying raw fixes older than 10 seconds. When a
  raw observation timestamp disagrees with monotonic time by more than 30
  seconds, it is rebased to the corresponding device time.

## 1.1.17

- Stationary holds are recorded periodically using `stationaryIntervalSeconds`
  (30 seconds by default). The best accepted anchor is retained, refined
  positions are smoothed, and records preserve the latest raw fix and its
  original observation time.
- Each newly queued point includes `trackIncrementMeters` and
  `phantomIncrementMeters`; `TrackerStatistics` exposes acquisition/rejection
  counts, distances, stationary drift, dead-reckoning recovery/error, clock
  offsets and GNSS signal readings.
- Android `serviceStarts` and `serviceRestarts` counters persist across process
  lifetimes until app data is cleared.
- Cooperative vision supports the four-class Ukrainian YOLO model. Vehicle
  classification is not inferred when the host has not configured an ego class,
  and a COCO `bus` detection is not relabelled as a trolleybus.

## 1.1.6

A coarse fix that is too inaccurate to publish still anchors the next jump check.
GNSS/fused samples coarser than 65 m and network samples coarser than 150 m stay
unpublished. Displacement from that anchor uses `(distance − accuracy − 100 m) / Δt`
and is rejected immediately when it exceeds 220 km/h, including one second later.
A coarse sample that is itself a teleport does not replace the anchor. The 15 s
gap rule still applies to the last accepted fix. The 25 m precise-fix rule, the
held stop, and the 40 m reinitialization cluster are unchanged.

## 1.1.5

Parked drift of the published coordinate is zero, and the moving solution is unchanged.
Once a precise stop is held, its latitude and longitude do not move: the old
inverse-variance refinement no longer shifts the pin or adds a segment. A network
anchor is still replaced once by the first GNSS or fused fix, because that is the
accurate position. GNSS noise that reverses on itself is published at the coordinate
where the blob started, while the filter keeps every fix. Straight slow travel and a
real turn stay on the filter, so a creep or a curve is not frozen. A later stationary
copy is never queued. Reported speed that the ground track does not support does not
add a segment; a same-coordinate heartbeat still can, and its length is zero. A real
outage still clears the estimate after 15 s.

## 1.1.4

Parked Doppler noise and multipath no longer become mileage. A precise fix that
stays inside 25 m for 15 s anchors the position even when the reported speed is
a crawl. The anchor releases only after two consecutive non-network fixes that
are each faster than 1 m/s and farther than `max(20 m, 2.5 × accuracy)`. One
speed spike or one position jump does not release it. A step shorter than 30 m
while both speeds stay under 3 m/s is not recorded, and the same stationary
anchor is not written again on every tick.

## 1.1.3

The Android map pin could disappear, and the first fix could take a long time.
Every fused request waited for a high-accuracy location and refused a cached fix
(`setWaitForAccurateLocation(true)`, `setMaxUpdateAgeMillis(0)`). Entering `STILL`
removed that request and started another one, so delivery paused. After 15 seconds
without an accepted fix the estimate was cleared, and the map hides a null position.

1.1.3 does not withhold the first fused result until a precise solution. A cached
fix at most 5 seconds old may be delivered; an older cache is still outside the
bloc's 10-second acceptance window. Changing the 1 s / 5 s interval replaces the
request parameters without removing the callback, so the stream does not go silent.
A real outage still clears the estimate after 15 seconds.

## 1.1.2

On Android, GNSS and fused measurement variance widens when the satellites used in
the fix are weak. The mean C/N0 of those satellites comes from `GnssStatus`. At
32 dB-Hz and above the provider radius is unchanged. At 20 dB-Hz and below the
effective sigma is tripled, with a linear scale between those points. Fewer than
four satellites used in the fix counts as the weak end. The wider variance lowers
the Kalman gain, so a multipath-prone fix pulls the pin less. A missing report does
not widen anything. The 25 m precise-fix rule is unchanged. Network fixes are not
scaled by C/N0. iOS still has no raw satellite measurements, so its variance is
unchanged.

## 1.1.1

The map circle is the filter radius, not the latest `CLLocation.horizontalAccuracy`.
On iOS a 50–65 m sample is still labelled `gps` because there is no network source
and the acceptance gate is 65 m. In 1.1.0 three such samples, or one of them after
a 15-second gap, could reinitialize a tight estimate, so a circle could jump from
about 3 m to about 59 m. A separate `CLLocationManager` is a different sample and
is not expected to match.

1.1.1 keeps a fix of ≤ 25 m as the precise lock. A coarser fix is ignored for 10
seconds after it and cannot reinitialize the filter for 60 seconds. Chi-square
reinitialization requires that same precise accuracy. Reported radius does not go
below 3 m. While precise fixes continue, the stationary circle does not grow; the
0.1 m/s growth, capped at 15 m, starts only after the last precise fix. The held
position can still receive a new timestamp so the pin does not expire. That
timestamp is not a new measurement.

## 1.1.0

Compared with library **1.0.0**, this release changes filter, stop and vision
behaviour. The library remains Kotlin Multiplatform.

### Position acceptance

| Behaviour | 1.0.0 | 1.1.0 |
|---|---|---|
| Default GNSS/fused gate | 20 m | 65 m (`TrackerConfig.maxGnssAccuracyMeters`) |
| Default network gate | 50 m | 150 m (`TrackerConfig.maxNetworkAccuracyMeters`) |
| Position variance | `accuracy² / CHI_68` | `σ = max(3 m, hypot(accuracy, 30 m if network))`, then `σ² / CHI_68` |
| χ² miss | State restored, origin not snapshotted | State and tangent origin restored |
| Repeated χ² misses | Stay rejected | Three precise fixes within `max(40 m, 2 × accuracy)` of the previous rejected fix reinitialize the filter. Network does not |
| Course update | Speed > 2 m/s | Speed > 0.5 m/s |
| Speed below 0.3 m/s | Forced to zero when acceleration is also small | Integrated, not snapped to zero |
| Tangent plane | Fixed at initialization | Recenters after `hypot(east, north) ≥ 2000 m`. The conversion uses the old origin latitude and stays invertible |
| Course age for longitudinal acceleration | 15 s | 3 s on Android and iOS |

Hosts that construct `TrackerConfig` with their own accuracy gates keep those gates.
The 65 m and 150 m values are the new defaults. Reported accuracy is still the largest
position-covariance eigenvalue converted back through `CHI_68 = 2.27886856637673`.
The 99.9% gate remains `13.8155`.

### Stop hold and STILL

| Behaviour | 1.0.0 | 1.1.0 |
|---|---|---|
| Release speed | > 1.5 m/s | > 1.0 m/s |
| Release displacement | Accuracy ≤ 20 m and moved > `max(50 m, 3 × accuracy)` | Moved > `max(20 m, 2.5 × accuracy)`. Network never releases |
| Uncertainty growth | 0.1 m/s, unbounded | 0.1 m/s, added growth capped at 15 m |
| Anchor refinement | Required accuracy ≤ 20 m | Any non-network fix may contribute. Network still cannot refine |
| Auto-ZUPT after motion | One slow precise sample | After a precise fix ≥ 0.5 m/s, two consecutive slow precise fixes. The first fix of a session can still anchor |
| Fixes during STILL | Rejected as "Stationary activity: GNSS paused" | Accepted. If the hold is not active afterwards, activity becomes UNKNOWN and `setStationary(false)` resumes the fast stream |
| STILL contradicted by a recent precise fix | Deferred above 1.5 m/s in the last 5 s | Deferred above 1.0 m/s in the last 5 s |
| Android location in STILL | Stopped with the precise sensors | Precise sensors and raw GNSS still pause. Location continues as a 5 s high-accuracy watchdog |

An explicit STILL still anchors immediately. Quiet IMU alone still does not zero
velocity while GNSS speed indicates driving. The barometer veto is unchanged.

### Android location stream

1.0.0 could consume more than one provider, including passive updates. 1.1.0 keeps
one stream:

- fused high accuracy with `setWaitForAccurateLocation(true)` first;
- `GPS_PROVIDER` only if the fused request fails or throws;
- network only if neither precise provider starts, plus a `PlatformError` that network
  is not a precise fallback;
- the passive provider is not read;
- moving interval 1 s, stationary watchdog 5 s;
- a generation counter prevents a late failure from tearing down a newer request.

Network fixes are still ignored for 10 s after an accepted precise fix, so a cell or
Wi-Fi point is not a second measurement in the EKF.

### iOS source label

On iOS 14 and later, a fix is `gps` only with full-accuracy authorization and a radius
inside the GNSS gate. 1.0.0 also required `iosMajorVersion() >= 14`, so older systems
were never labelled `gps`. 1.1.0 treats iOS before 14 as full accuracy, because that
OS has no reduced-accuracy switch. Core Location is still not stopped in STILL.
`MLComputeUnitsAll` is unchanged.

### On-device vision

1.0.0 built the Android interpreter with four threads and no delegate.
1.1.0, on the default `androidEdgeVision()` path:

- uses the bundled LiteRT 1.4.1 interpreter together with `litert-gpu` and `litert-gpu-api`;
- selects a GPU delegate when `CompatibilityList` says the device supports one;
- otherwise an NNAPI delegate with FP16 allowed, the NNAPI reference CPU disabled, and
  sustained-speed preference;
- otherwise four XNNPACK threads;
- if that interpreter constructor throws, releases the delegate and retries once on CPU.
  The fallback is not reported as `onError` or a vision failure;
- a host `optionsFactory` replaces this policy and is not retried. `cpuAndroidVisionOptions()`
  forces CPU. `acceleratedAndroidVisionOptions()` exposes the GPU, then NNAPI, then CPU choice.

Delegates may leave unsupported ops on CPU. The runtime does not download a model or a
delegate: the AARs are in the app, and the `.tflite` file is supplied by the host.
Play Services TFLite is not used. Letterboxing is unchanged. iOS still uses
`MLComputeUnitsAll` unless the host injects another `MLModelConfiguration`.

### Documentation

`docs/tracking.md` and `docs/tracking.uk.md` describe this pipeline.
`docs/traffic.md` and `docs/traffic.uk.md` describe `TrafficCounter`: an Android UID
baseline taken at counter creation, and an iOS method that throws. This repository
has no statistics screen.

### Send cadence

1.0.0 recorded a point every 25 m, every 10° while faster than 1 m/s, or every 30 s,
and flushed the queue every 10 s. 1.1.0 scales those configured gates with speed.
They still apply unchanged at 8 m/s. At 2 m/s and below the default schedule is
100 m, 30°, and 120 s. At 20 m/s and above it is 10 m, 6°, and 12 s. A point is
also kept at once for a departure (under 1 m/s to at least 2 m/s), a speed change
of at least 5 m/s, the speed-scaled turn, the first precise fix after network,
dead reckoning or a stop, the first stationary point, and a 40 m accuracy drop or
a recovery to 25 m or better.

The ingest attempt uses the same scale: 30 s while slow, 10 s at 8 m/s, and 5 s
at highway speed. An empty queue still does not call `tracking.ingest`. ExServerTracker
accepts and stores every valid point. It has no speed, no minimum spacing and no
way to slow the phone down before the point is sent, so the cadence stays on the
client. The batch cap remains 100 points.

### Unchanged

- Prediction horizon 15 s and uncertainty limit 100 m.
- No bundled RTK service and no road graph. `MapMatcher` stays off unless the host injects one.
- SQLCipher queue, owner partitioning, and exact FIFO-prefix acknowledgement.
- No Rust rewrite of the filter or the platform adapters.
