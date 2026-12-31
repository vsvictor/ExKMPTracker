# Tracking pipeline

[Українська](algorithm.uk.md)

The behavioral source is [tracking](tracking.md) and [traffic](traffic.md).
Changes since 1.0.0 are in the [changelog](changelog.md).
The rules below describe enabled section 1. See [CoopNav sections](coopnav.md)
for raw pass-through when section 1 is off and the optional cooperative branch.

## Trust and estimation

Native callbacks become `TrackerEvent`s. `TrackerBloc` processes them sequentially.
Network requests run outside the event loop; their completion carries a session
generation. A stale completion cannot acknowledge another owner's queue.

Only a nonempty authenticated session and both confirmed shift identity fields
enable tracking. The host must authenticate and obtain a successful `getShift`
**before** starting the native runtime. `performerId` maps to `driverId`.
Constructing `TrackingSession` does not itself authenticate or call `getShift`.
The host retains ownership of its existing authenticated RPC connection and supplies
`TrackingRpcTransport`; tracker calls are multiplexed through that same connection.

The four-state EKF uses east/north metres, speed and clockwise heading:

- GNSS/fused accuracy ≤ 65 m; network ≤ 150 m. Honest urban fixes stay in the
  filter. Their variance is the provider radius, with a 3 m floor, and network
  adds 30 m in quadrature so a cell/Wi-Fi radius cannot collapse the covariance.
  On Android the GNSS/fused sigma is also scaled by the mean C/N0 of satellites
  used in the fix: unchanged at ≥ 32 dB-Hz, tripled at ≤ 20 dB-Hz, linear between.
  Fewer than four used satellites count as the weak end. A missing C/N0 report,
  every iOS fix, and every network fix keep the unscaled radius. This does not
  change the 25 m precise-fix rule.
- Fix age in monotonic time: `-2 < age ≤ 10` seconds. Native providers preserve
  observation age; arrival time is never substituted for observation time.
- A precise fix has accuracy ≤ 25 m and is not network. Network and coarser fixes
  are suppressed for 10 seconds after one. A coarse fix cannot reinitialize the
  filter for 60 seconds after a precise fix, so an iOS sample of about 50–65 m
  cannot replace a tight lock. The reported radius is never below 3 m.
  Android feeds one precise stream: fused location, or platform GPS only after
  fused location fails, or network only when neither precise provider starts.
- Android 68% horizontal radius converts to per-axis variance using
  `2.27886856637673`; reported uncertainty uses the largest covariance eigenvalue.
- Position innovations must pass the 2D 99.9% chi-square gate (`13.8155`).
  A single failure leaves the state unchanged. Three agreeing precise fixes
  reinitialize the filter only when the path is not greater than speed × time × 1.25
  plus the end radii, or when `strongCn0DbHz` is at least 32, or when the gap from
  the last accepted fix is over 15 s. C/N0 not above 20 forbids that initialization.
  A missing C/N0 is not strong. A coarse cluster does not do this. The 60 s rule stays.
  When a fix has already been accepted, a network fix does not update east and
  north and does not set the state again. The latitude and longitude of the
  estimate stay. Position variance may grow and does not become tighter than the
  existing 3 m and the 30 m network addition. The first fix of an empty filter
  still sets the state. A network fix that has passed the existing entry checks
  remains the anchor of the jump check.
- Speed/course accuracy uses provider values with conservative fallbacks.
  Course updates require GNSS or fused, speed > 0.3 m/s, and a shift of at
  least 8 m from the previous accepted fix. Speed below 0.3 m/s is integrated;
  it is not forced to zero.
- Prediction uses ≤ 0.1 s steps, acceleration clamped to ±6 m/s², yaw to
  ±3 rad/s, Joseph covariance updates, and lower lateral noise in vehicle mode.
  Active native IMU requests target 50 Hz. The filter integrates timestamped control
  history between location fixes instead of applying the last sample to the whole
  interval; controls expire after one second without a fresh sample.
- Predictions stop at 180 seconds since the last real fix or uncertainty > 100 m, whichever comes first.
  Missing/stale IMU falls back to constant velocity **with an `imuUnavailable`
  flag**, not invented acceleration.
  After an accepted sample, a hole longer than 1 s and shorter than 15 s continues
  `predict` with acceleration 0 and yaw rate 0. If no sample arrived after the fix,
  the coast does not start.
  Quiet-motion magnitude remains usable without course calibration; unavailable
  navigation control components are null, not fabricated zero measurements.
  A GNSS gap coasts on `alongTrackSpeedMps` when that along-body speed is finite
  and inside 0..220 km/h. Otherwise, and when the field is null, negative, or
  above the ceiling, the coast keeps the last accepted precise gps or fused
  speed inside the same bounds. Phone longitudinal acceleration is not
  integrated into that mileage. Course after GNSS loss is trusted on two
  consecutive precise gps or fused fixes when the later speed is above 0.3 m/s,
  the path is at least 8 m, both courses are finite, yaw-rate samples lie
  between the fixes, the stop anchor is inactive, and interference flags are
  absent. Agreement is within 0.5 rad between the GNSS course change and the
  yaw-rate integral without `gyroBias`. The offset is the GNSS course minus
  that integral. A larger difference clears trust: the coast holds the last
  GNSS course and does not integrate yaw rate. The gap journal does not enter
  the queue until a trusted precise fix closes the gap. The journal path and
  the full chord of the same gap are not counted together.
- Walking advances 0.75 m per step, 1–10 steps per event, with a GNSS-calibrated
  compass offset and the same prediction limits. It bridges gaps > 2 seconds,
  rather than double-counting fresh GNSS displacement. Step events need a
  monotonic observation timestamp no older than 2 seconds; suspended backlogs
  must not be relabelled as fresh steps.
- Mock fixes, reported speed above 220 km/h, and a position jump faster than 220 km/h
  are rejected by default. The jump check runs after a gap of more than 15 s, and
  immediately against a coarse fix that was too inaccurate to enter the filter.
  AGC/CN0 and clock checks are heuristics, not proof of authenticity.
  Radio jumps set `SUSPECTED_INTERFERENCE` and `SUSPECTED_SPOOFING`; the earlier
  camel-case flag aliases remain present for compatibility.
  While that hold is up, a precise fix does not move the filter mean and the
  cluster branch does not call `resetTo`. The flag clears on the third consecutive
  precise fix that passes the jump check, the speed check, and chi-square 13.8155
  and is not itself a new AGC/C/N0 trip. The first two do not move the mean. The
  third may update the mean through the existing gate. A new AGC/C/N0 trip raises
  the flag and zeros the counter. Time does not clear the flag. Missing AGC and
  C/N0 do not raise it.

The local tangent-plane conversion uses the specification's spherical Earth
(`R = 6371000 m`), not survey-grade geodesy. The origin recenters after a 2 km
move so the motion model stays in local metres. Polar regions still require
evaluation against reference data; no centimetre-level claim is made.
GNSS accuracy is a provider estimate, not independently measured error.
Map matching is an optional injected `MapMatcher` and is **off by default**.
No road graph or RTK correction service is bundled.

## Stationary behaviour

A confirmed stop repeats a fixed anchor at zero speed. Quiet IMU plus reported
GNSS speed < 0.5 m/s enters a hold. A precise fix that stays inside 25 m for 15 s
also enters it, even when Doppler still reports a crawl, so parked wander is not
travel. After a precise fix faster than 0.5 m/s, one later slow sample does not:
two consecutive slow precise fixes are required. Two consecutive non-network
fixes that are both faster than 1 m/s and farther than `max(20 m, 2.5 × accuracy)`
exit the hold. The hold also ends on two consecutive non-network precise fixes,
each faster than 1 m/s with a reliable speed, when the step between them is at
least `max(8 m, 0.5 × the later fix's accuracy)`, the second is farther from the
anchor than the first, and the direction does not reverse past the reversal
threshold already in the code, even if neither fix has left
`max(20 m, 2.5 × accuracy)`. A speed spike or a single position jump does not. Network fixes
cannot release a stop. Transient jolts cannot release the hold.
Five seconds of continuous IMU motion can release it only without a precise fix
during those five seconds.

The anchor coordinate is fixed after a precise hold begins. It is replaced once
from network to GNSS, and that first precise fix is the accurate position; later
fixes do not move the pin or add a segment. Oscillating GNSS noise is published
at the coordinate where that blob started. The filter still accepts every fix,
and a straight crawl or a real turn is not pinned, so slow travel keeps the
filter's accuracy. Stationary uncertainty grows 0.1 m/s
only after the last precise fix, and the added growth is capped at 15 m. A fresh
precise fix does not inflate the held circle. The published time still advances
so the map pin does not expire, but that time is not a new measurement. On Android, activity-based STILL pauses
precise sensors and raw GNSS, and slows location to a 5-second precise watchdog
instead of stopping it. The interval change does not remove the location callback,
and the first fused result is not withheld until a precise solution. iOS retains continuous Core Location: motion callbacks
alone cannot reliably wake a suspended app. Fixes received during STILL still
update the filter. The published position stays on the anchor until the hold
releases, and a release leaves STILL so the fast location stream resumes.
STILL received before the first fix is deferred until an anchor
exists, avoiding a cold-start deadlock.
STILL contradicted by a precise fix faster than 1 m/s from the last five seconds
is also deferred until it can be corroborated, rather than slowing GNSS during motion.
An expired position cannot be revived as a fresh stationary anchor. An explicit
STILL anchors the current filter estimate, not an older point skipped by the
recording throttle.

**Deliberate safety refinement:** quiet accelerometer readings alone do not
trigger zero velocity while the last reported GNSS speed indicates driving.
A car at constant speed has near-zero acceleration. ZUPT therefore also requires
corroborating low speed (or an explicit STILL transition). Gyro bias is learned
only from quiet samples with corroborated stationary evidence, so a gentle
driving turn is not calibrated away; pressure-rate veto prevents quiet vertical motion from
being mistaken for a stop when pressure data is available.

## Persistence and delivery

Recording follows speed. The configured 25 m / 10° / 30 s gates apply at 8 m/s.
For `gps` and `fused` at 0.5–3 m/s the distance gate is not wider than 40 m,
the interval gate is not wider than 30 s, and the course gate is not wider than 30°.
Below 0.5 m/s, 100 m / 30° / 120 s remains. At 8 m/s, 25 m / 10° / 30 s remains.
From 20 m/s, 10 m / 6° / 12 s remains. A start from under 1 m/s to at least 2 m/s,
a speed change of at least 5 m/s, a turn, a return from network/dead reckoning/
stationary to GPS or fused, the first stationary point, and a 40 m accuracy
worsening or a recovery to ≤ 25 m also record immediately. A step under 30 m
while both speeds stay under 3 m/s does not record, except a course change
not less than the course threshold when the path is not less than 8 m.
Reported speed that the
ground track does not support does not record either. Repeating a stationary
anchor does not record again, even when the copies differ. Ingest follows the
same speed scale: 30 s at 2 m/s and below, 10 s at 8 m/s, and 5 s at 20 m/s
and above. While a stationary hold is active, both recording and flush use
`stationaryIntervalSeconds` (30 s by default). The server stores every accepted
point and does not choose this cadence.
The throttle commits only after durable append succeeds. Prediction/stationary
points have null raw fields; network points omit speed/course via JSON null.
Identifiers contain 16 secure random bytes in lowercase hex. Each new point also
contains `trackIncrementMeters` (distance from the preceding new point) and
`phantomIncrementMeters` (the same distance only for consecutive stationary
points); older queued points may not have these optional fields.

Queues are partitioned by **both** `driverId` and `brandId` and use native
SQLCipher databases. Platform key protection, migration from the earlier
SQLite/protected-file queues and backup constraints are covered in
[storage](storage.md).

At the speed-scaled flush interval, upload at most 100 FIFO points. This interval
is 5–30 seconds while moving and is `stationaryIntervalSeconds` during a held
stop (30 seconds by default). Server time is refreshed after 60 seconds;
references expire after 300 seconds. A flush has a 30-second timeout. Errors
remain visible in `TrackerState.error` and are logged; the next interval retries
without deleting data.

`acceptedIds` must contain unique members of the submitted batch. Only its
accepted FIFO prefix is removed atomically. An unaccepted head or malformed
response removes nothing. An unreadable record aborts delivery; corruption is
never treated as an empty queue. Delivery is at-least-once; the server **must**
deduplicate on point `id`. There is no queue-size cap or automatic eviction:
provision storage and monitor errors during extended offline use.

`RpcTrackingTransport` sends these business parameters through the host's existing
authenticated JSON-RPC connection (QUIC for phase one):

```json
{"jsonrpc":"2.0","id":1,"method":"tracking.ingest","params":{
  "sessionId":"authenticated-session","driverId":"performer-id","brandId":"brand-id",
  "points":[]
}}
```

Nonempty real batches are required by the implementation. Successful ingest
returns `{"acceptedIds":["point-id"]}` inside `result`.
`serverTime` takes `sessionId` and returns `{"serverTimeMs":123456789}`.
The host adds PASETO authentication parameters and owns the client, connection
lifecycle and TLS policy. See [CoopNav](coopnav.md).

## Operating-system limits

Foreground does not mean impossible to terminate. Explicit force-stop/force-quit,
revoked permissions, disabled location, battery restrictions, reboot, protected
data unavailability and vendor task killers can interrupt tracking. Neither
platform guarantees exact 1 Hz delivery or uninterrupted background execution.
iOS does not expose Android's GNSS raw measurements or app-wide UID traffic.
See the platform integration guides for permission and lifecycle requirements.

No background algorithm can recover the true vehicle route from phone IMU alone
through a long tunnel. Predictions are marked `deadReckoning`/`predicted`, and
stop rather than masquerading as GNSS observations. Section 2 can continue only
with fresh confirmed visual donors, labels its corrections `cooperative`, and
never changes the independent section-1 fallback.
