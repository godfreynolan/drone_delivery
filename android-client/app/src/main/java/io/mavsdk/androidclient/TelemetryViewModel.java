package io.mavsdk.androidclient;

import android.app.Application;
import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import io.mavsdk.System;
import io.mavsdk.telemetry.Telemetry;
import io.reactivex.Observable;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.functions.Function;
import io.reactivex.schedulers.Schedulers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds live flight telemetry from the MAVSDK {@link System} and exposes it as LiveData for
 * the UI, mirroring the prior app's telemetry-to-HUD flow but sourced from PX4/MAVSDK.
 *
 * <p>Follows the app's established state pattern (LiveData in a ViewModel fed by RxJava2
 * subscriptions on a background scheduler - see {@code MapsViewModel}). It subscribes through
 * {@link MavsdkConnection#observeSystem()}, so it is transport-agnostic and automatically
 * re-subscribes when the underlying System is replaced after a reconnect.
 *
 * <p><b>Unit notes (MAVSDK 2.1.0, verified against telemetry.proto) - vs. the prior app:</b>
 * <ul>
 *   <li>Battery {@code remainingPercent} is <b>0-100</b> (NOT 0.0-1.0); {@code currentBatteryA}
 *       / {@code temperatureDegc} are NaN when the autopilot doesn't report them.</li>
 *   <li>Altitude: {@link Telemetry.Position#getRelativeAltitudeM()} is relative to takeoff -
 *       the same reference the prior app showed; {@code absoluteAltitudeM} is AMSL.</li>
 *   <li>GPS: {@code fixType} is an enum (NO_GPS..RTK_FIXED), not a 0-5 signal level;
 *       {@code numSatellites} is a raw count.</li>
 *   <li>Flight mode is a MAVSDK enum mapped to a display string here; prior names won't match.</li>
 * </ul>
 */
public class TelemetryViewModel extends AndroidViewModel {
  private static final Logger logger = LoggerFactory.getLogger(TelemetryViewModel.class);

  private final MavsdkConnection connection;
  private final CompositeDisposable disposables = new CompositeDisposable();

  private final MutableLiveData<Boolean> connected = new MutableLiveData<>(Boolean.FALSE);
  private final MutableLiveData<Telemetry.EulerAngle> attitude = new MutableLiveData<>();
  private final MutableLiveData<Telemetry.Battery> battery = new MutableLiveData<>();
  private final MutableLiveData<Telemetry.Position> position = new MutableLiveData<>();
  private final MutableLiveData<Telemetry.GpsInfo> gpsInfo = new MutableLiveData<>();
  private final MutableLiveData<String> flightMode = new MutableLiveData<>();
  private final MutableLiveData<Boolean> armed = new MutableLiveData<>();
  private final MutableLiveData<Telemetry.Position> home = new MutableLiveData<>();

  public TelemetryViewModel(@NonNull Application application) {
    super(application);
    connection = MavsdkConnection.getInstance(application);
    subscribe();
  }

  private void subscribe() {
    disposables.add(connection.observeConnectionState()
        .subscribe(connected::postValue, error -> logger.error("connection state stream", error)));

    disposables.add(stream(system -> system.getTelemetry().getAttitudeEuler())
        .subscribe(attitude::postValue, error -> logger.error("attitude stream", error)));
    disposables.add(stream(system -> system.getTelemetry().getBattery())
        .subscribe(battery::postValue, error -> logger.error("battery stream", error)));
    disposables.add(stream(system -> system.getTelemetry().getPosition())
        .subscribe(position::postValue, error -> logger.error("position stream", error)));
    disposables.add(stream(system -> system.getTelemetry().getGpsInfo())
        .subscribe(gpsInfo::postValue, error -> logger.error("gpsInfo stream", error)));
    disposables.add(stream(system -> system.getTelemetry().getFlightMode())
        .subscribe(mode -> flightMode.postValue(flightModeLabel(mode)),
            error -> logger.error("flightMode stream", error)));
    disposables.add(stream(system -> system.getTelemetry().getArmed())
        .subscribe(armed::postValue, error -> logger.error("armed stream", error)));
    disposables.add(stream(system -> system.getTelemetry().getHome())
        .subscribe(home::postValue, error -> logger.error("home stream", error)));
  }

  /**
   * Builds a telemetry stream that follows the active {@link System}: it re-subscribes when a
   * new System arrives (reconnect) and swallows a per-System error so the outer subscription
   * survives to pick up the next System.
   *
   * @param selector picks the telemetry Flowable off a System
   * @param <T> the telemetry value type
   * @return an Observable of that telemetry, on a background scheduler
   */
  private <T> Observable<T> stream(Function<System, io.reactivex.Flowable<T>> selector) {
    return connection.observeSystem()
        .switchMap(system -> selector.apply(system).toObservable()
            .doOnError(error -> logger.warn("telemetry stream error (will await next System)", error))
            .onErrorResumeNext(Observable.<T>empty()))
        .subscribeOn(Schedulers.io());
  }

  public LiveData<Boolean> getConnected() {
    return connected;
  }

  public LiveData<Telemetry.EulerAngle> getAttitude() {
    return attitude;
  }

  public LiveData<Telemetry.Battery> getBattery() {
    return battery;
  }

  public LiveData<Telemetry.Position> getPosition() {
    return position;
  }

  public LiveData<Telemetry.GpsInfo> getGpsInfo() {
    return gpsInfo;
  }

  public LiveData<String> getFlightMode() {
    return flightMode;
  }

  public LiveData<Boolean> getArmed() {
    return armed;
  }

  public LiveData<Telemetry.Position> getHome() {
    return home;
  }

  /**
   * Rounds MAVSDK's battery remaining to a 0-100 integer for display. NOTE: MAVSDK 2.1.0's
   * {@code remainingPercent} is already 0-100 (unlike some SDKs' 0.0-1.0), so no scaling.
   *
   * @param batteryState the battery telemetry, may be null
   * @return 0-100, or -1 if unknown/NaN
   */
  public static int batteryPercent(Telemetry.Battery batteryState) {
    if (batteryState == null || batteryState.getRemainingPercent() == null
        || Float.isNaN(batteryState.getRemainingPercent())) {
      return -1;
    }
    return Math.round(batteryState.getRemainingPercent());
  }

  /**
   * Maps a MAVSDK flight mode to a human-readable label for the UI (prior mode names do not map
   * 1:1, so we translate explicitly rather than surfacing raw enum names).
   *
   * @param mode the MAVSDK flight mode, may be null
   * @return a display label
   */
  public static String flightModeLabel(Telemetry.FlightMode mode) {
    if (mode == null) {
      return "—";
    }
    switch (mode) {
      case READY:
        return "Ready";
      case TAKEOFF:
        return "Takeoff";
      case HOLD:
        return "Hold";
      case MISSION:
        return "Mission";
      case RETURN_TO_LAUNCH:
        return "Return to Launch";
      case LAND:
        return "Landing";
      case OFFBOARD:
        return "Offboard";
      case FOLLOW_ME:
        return "Follow Me";
      case MANUAL:
        return "Manual";
      case ALTCTL:
        return "Altitude";
      case POSCTL:
        return "Position";
      case ACRO:
        return "Acro";
      case STABILIZED:
        return "Stabilized";
      case RATTITUDE:
        return "Rattitude";
      case UNKNOWN:
      default:
        return "Unknown";
    }
  }

  /**
   * Maps a MAVSDK GPS fix type to a display label (replaces the prior 0-5 signal-level concept).
   *
   * @param fixType the MAVSDK fix type, may be null
   * @return a display label
   */
  public static String gpsFixLabel(Telemetry.FixType fixType) {
    if (fixType == null) {
      return "—";
    }
    switch (fixType) {
      case NO_GPS:
        return "No GPS";
      case NO_FIX:
        return "No Fix";
      case FIX_2D:
        return "2D";
      case FIX_3D:
        return "3D";
      case FIX_DGPS:
        return "DGPS";
      case RTK_FLOAT:
        return "RTK Float";
      case RTK_FIXED:
        return "RTK Fixed";
      default:
        return "Unknown";
    }
  }

  @Override
  protected void onCleared() {
    super.onCleared();
    disposables.clear();
  }
}
