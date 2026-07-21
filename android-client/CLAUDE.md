# Project: PX4 Drone Delivery App — Android Client (MAVSDK-Java)

## What this is
Porting a working drone delivery Android app (originally built on a proprietary
drone-vendor SDK) to a PX4 drone using MAVSDK-Java. Starting point: the official
`mavlink/MAVSDK-Java`
`examples/android-client` project, cloned into this repo.

## What the finished app does
- Shows a satellite MapLibre map where the operator taps to place GPS waypoints
- Flies the drone to a destination via an uploaded waypoint mission
- Runs a TFLite YOLO11 segmentation model (8 classes: bike, car, driveway,
  person, road, roof, sidewalk, yard) on a live camera feed to find a safe
  landing zone
- Centers the drone over a driveway, descends to 7 meters, and hovers
- Payload is lowered via an external cable/winch — the drone never lands
- Operator taps Abort to return control at any point

## Hardware / network setup
- PX4 drone, Orange Cube (CubePilot) flight controller, PX4 firmware
- Here 3+ GPS on CAN bus (confirmed working, 8+ satellites)
- Raspberry Pi 4 runs `mavsdk_server`, connected to the Orange Cube over
  UART (TELEM1, 57600 baud). Pi hostname `delivery.local`, SSH user `dexa`.
  Start command:
  `/home/dexa/.local/lib/python3.13/site-packages/mavsdk/bin/mavsdk_server -p 50051 serial:///dev/serial0:57600`
- The Android app connects to the Pi's `mavsdk_server` over gRPC on port
  50051 — NOT the on-device mavsdk_server the example ships with.
- SIYI A8 Mini camera, fixed nadir, RTSP at `rtsp://192.168.144.25:8554/main.264`
- All devices share one WiFi network in the field. The Pi's IP is NOT
  fixed — must always be runtime-configurable in the app, never hardcoded.

## Architecture
```
App (Android tablet)
  ├── gRPC :50051 → mavsdk_server on Pi → UART → Orange Cube (PX4)
  └── RTSP stream → A8 Mini camera → ExoPlayer → TFLite inference
```

## Confirmed MAVSDK facts
- `io.mavsdk:mavsdk:3.14.0-1`, uses RxJava2 (`io.reactivex.rxjava2`) —
  NOT RxJava3. All MAVSDK subscriptions must use `io.reactivex.*` types on
  background schedulers, never the UI thread.
- `System(host, port)` connects to a remote `mavsdk_server` — this is how
  we connect to the Pi.
- Mission plugin: `uploadMission()` → `startMission()`.
- Offboard plugin: `setVelocityBody(VelocityBodyYawspeed(forward, right, down, yaw))`.
  **`down` is POSITIVE for descent — opposite of the previous SDK's convention.** Any
  code translating the legacy velocity logic must go through one
  centralized sign-mapping function, not scattered sign flips.
- Telemetry: `drone.telemetry.position` → `relativeAltitudeM` (AGL from
  takeoff). Always use this, not `absoluteAltitudeM`, for the 7m hover stop.

## Hard rules — do not violate these
1. **Never hardcode the Pi's IP address.** Always read it from a
   configurable source (settings screen / SharedPreferences).
2. **Never modify `LandingZoneAnalyzer.kt` logic.** It is flight-safety
   critical. Treat it as a black box to wire into, not code to refactor,
   even if asked to "clean it up."
3. **No proprietary drone-vendor SDK dependencies anywhere** in this app.
4. **Build must succeed after every change** before moving to the next task.
5. Double- and triple-check the MAVSDK down-is-positive sign convention
   anywhere velocity/descent logic is touched.

## Files that transfer unchanged from the original app
(I will paste these in when we reach the step that needs them — do not
invent their contents)
- `LandingZoneAnalyzer.kt` (flight-safety critical, do not touch logic)
- `GeoDistance.kt`
- `Yolo11Classifier.java`
- `MultiBoxTracker.kt`
- `model.tflite`, `coco.txt` (assets)
- `PlanWaypoint.kt` (minor: remove the proprietary-SDK error import)

## Build roadmap (build and test each step before starting the next)
1. **Remote connection** — remove on-device `mavsdk_server`, connect to
   the Pi's `mavsdk_server` via `System(host, port)` over gRPC, add a
   `MavsdkConnection` singleton with configurable Pi IP, display live
   telemetry.
2. **Basic mission** — hardcoded test waypoints, `uploadMission()` →
   `startMission()`, arm handling, clear error surfacing.
3. **MapLibre waypoint map** — satellite map, tap-to-place waypoints,
   route polyline + distances, Mapbox geocoding search, live GPS marker.
4. **A8 Mini camera feed** — ExoPlayer + RTSP, graceful failure handling.
5. **TFLite segmentation overlay** — wire the unchanged legacy model
   files into the camera feed, render segmentation masks.
6. **Landing servo loop (MAVSDK Offboard)** — port the legacy landing
   approach logic to `setVelocityBody()`, preserving the `LandingPhase`
   enum, `servoTick()` math, the 7m hover stop condition, Abort behavior,
   and the manual "Begin Landing" confirmation. This is the most
   safety-critical step — flag the sign-convention mapping clearly.
7. **MavsdkConnection polish** — audit the whole app for stray hardcoded
   IPs, confirm all MAVSDK calls run on background schedulers, and make
   sure connection loss during descent aborts safely.

I will give you one step at a time as a separate prompt. Wait for each
prompt rather than trying to build ahead — I want to test each step on
real hardware before moving on.
