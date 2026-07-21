package io.mavsdk.androidclient;

import android.app.Application;
import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import io.mavsdk.System;
import io.mavsdk.gimbal.Gimbal;
import io.reactivex.Completable;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.schedulers.Schedulers;
import io.reactivex.subjects.PublishSubject;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drives the SIYI A8 Mini gimbal through MAVSDK's {@link Gimbal} plugin, mirroring
 * QGroundControl's on-screen gimbal control but sourced from our PX4/MAVSDK stack.
 *
 * <p>Follows the app's established state pattern (LiveData in a ViewModel fed by RxJava2
 * subscriptions on a background scheduler - see {@link TelemetryViewModel}). It subscribes
 * through {@link MavsdkConnection#observeConnectionState()} and issues commands against the
 * active {@link System} from {@link MavsdkConnection#drone()}, so it survives reconnects.
 *
 * <p><b>Control ownership (MAVLink gimbal protocol v2).</b> Under the gimbal-manager protocol
 * a sender must own the gimbal before its angle commands are honoured - the same auto
 * take-control QGroundControl performs. So whenever the flight controller (re)connects we call
 * {@link Gimbal#takeControl(Gimbal.ControlMode) takeControl(PRIMARY)} once, then pin
 * {@link Gimbal.GimbalMode#YAW_FOLLOW} so slider yaw is interpreted body-relative (0 = pointing
 * forward). Without the take-control step {@link Gimbal#setPitchAndYaw(Float, Float)} is
 * accepted by MAVSDK but silently ignored by the manager.
 *
 * <p><b>Command rate.</b> A {@link SeekBar}-style drag fires a value on every pixel; flooding
 * MAVLink with a command per pixel is pointless on this link. Slider updates are fed into
 * {@link #commandSubject} and rate-limited with
 * {@code throttleLatest(}{@value #SEND_INTERVAL_MS}{@code ms, emitLast=true)} - at most ~
 * {@code 1000 / }{@value #SEND_INTERVAL_MS} Hz, and the {@code emitLast} guarantees the final
 * resting angle is always sent once the drag stops. {@code switchMapCompletable} supersedes an
 * in-flight command with a newer one so stale intermediate angles never queue up.
 *
 * <p><b>Angle ranges.</b> See {@link #PITCH_MIN_DEG} etc. - these are the A8 Mini's documented
 * controllable travel, not an assumption.
 */
public class GimbalViewModel extends AndroidViewModel {
  private static final Logger logger = LoggerFactory.getLogger(GimbalViewModel.class);

  /**
   * Usable pitch travel exposed by the slider, in degrees. 0 = horizon, negative = looking down.
   * Narrowed to our setup's practical range (-90 ~ +25), inside the A8 Mini's full mechanical
   * spec ("Controllable Pitch Angle -135&deg; ~ +45&deg;"). Adjust these two constants to
   * re-scope the pitch slider.
   */
  public static final float PITCH_MIN_DEG = -90f;
  public static final float PITCH_MAX_DEG = 25f;

  /**
   * A8 Mini controllable yaw travel, in degrees. Source: SIYI's published A8 mini specification
   * ("Controllable Yaw Angle -160&deg; ~ +160&deg;"). In {@link Gimbal.GimbalMode#YAW_FOLLOW}
   * this is body-relative: 0 = pointing forward along the airframe nose.
   */
  public static final float YAW_MIN_DEG = -160f;
  public static final float YAW_MAX_DEG = 160f;

  /** Minimum gap between commands sent to the gimbal (ms); ~6.7 Hz. */
  private static final long SEND_INTERVAL_MS = 150L;

  private final MavsdkConnection connection;
  private final CompositeDisposable disposables = new CompositeDisposable();

  // Latest slider positions; read on the RxJava send thread, written from the UI thread.
  private volatile float commandedPitchDeg;
  private volatile float commandedYawDeg;

  // Carries {pitch, yaw} pairs from the sliders into the throttled send pipeline.
  private final PublishSubject<float[]> commandSubject = PublishSubject.create();

  private final MutableLiveData<Boolean> connected = new MutableLiveData<>(Boolean.FALSE);
  private final MutableLiveData<String> status = new MutableLiveData<>();

  public GimbalViewModel(@NonNull Application application) {
    super(application);
    connection = MavsdkConnection.getInstance(application);
    setupCommandPipeline();
    disposables.add(connection.observeConnectionState()
        .subscribe(this::onConnectionChanged,
            error -> logger.error("gimbal connection state stream", error)));
  }

  /**
   * Wires the throttled slider-to-gimbal pipeline. Per-command failures are swallowed (logged
   * and surfaced to {@link #status}) so a single rejected angle can never terminate the
   * pipeline and stop later commands from going out.
   */
  private void setupCommandPipeline() {
    disposables.add(commandSubject
        .throttleLatest(SEND_INTERVAL_MS, TimeUnit.MILLISECONDS, true)
        .switchMapCompletable(angles -> sendAngles(angles[0], angles[1]))
        .subscribe(() -> { }, error -> logger.error("gimbal command pipeline terminated", error)));
  }

  private void onConnectionChanged(Boolean isConnected) {
    boolean up = Boolean.TRUE.equals(isConnected);
    connected.postValue(up);
    if (up) {
      acquireControl();
    } else {
      status.postValue(getApplication().getString(R.string.gimbal_not_connected));
    }
  }

  /**
   * Takes primary control of the gimbal and selects yaw-follow mode, once per (re)connect.
   * This is the take-control step the gimbal-manager protocol requires before
   * {@link Gimbal#setPitchAndYaw(Float, Float)} commands are honoured.
   */
  private void acquireControl() {
    System drone = connection.drone();
    if (drone == null) {
      return;
    }
    status.postValue(getApplication().getString(R.string.gimbal_acquiring));
    disposables.add(drone.getGimbal().takeControl(Gimbal.ControlMode.PRIMARY)
        .andThen(drone.getGimbal().setMode(Gimbal.GimbalMode.YAW_FOLLOW))
        .subscribeOn(Schedulers.io())
        .subscribe(
            () -> {
              logger.info("Gimbal control acquired (PRIMARY, YAW_FOLLOW)");
              status.postValue(getApplication().getString(R.string.gimbal_ready));
            },
            error -> {
              logger.warn("Failed to acquire gimbal control", error);
              status.postValue(getApplication().getString(R.string.gimbal_control_failed));
            }));
  }

  /**
   * Commands a new pitch angle. Records it as the latest slider value and pushes the current
   * {pitch, yaw} pair through the throttled send pipeline.
   *
   * @param pitchDeg pitch in degrees (0 = horizon, negative = down)
   */
  public void commandPitch(float pitchDeg) {
    commandedPitchDeg = pitchDeg;
    commandSubject.onNext(new float[] {commandedPitchDeg, commandedYawDeg});
  }

  /**
   * Commands a new yaw angle. Records it as the latest slider value and pushes the current
   * {pitch, yaw} pair through the throttled send pipeline.
   *
   * @param yawDeg yaw in degrees, body-relative in yaw-follow mode (0 = forward)
   */
  public void commandYaw(float yawDeg) {
    commandedYawDeg = yawDeg;
    commandSubject.onNext(new float[] {commandedPitchDeg, commandedYawDeg});
  }

  /**
   * Builds a never-erroring {@link Completable} that sends one {@code setPitchAndYaw}. If the
   * drone is not connected the command is dropped (with a status update) rather than crashing;
   * a rejected command is logged and swallowed so the pipeline survives.
   *
   * @param pitchDeg pitch to command, in degrees
   * @param yawDeg yaw to command, in degrees
   * @return a Completable that always completes
   */
  private Completable sendAngles(float pitchDeg, float yawDeg) {
    System drone = connection.drone();
    if (drone == null) {
      status.postValue(getApplication().getString(R.string.gimbal_not_connected));
      return Completable.complete();
    }
    return drone.getGimbal().setPitchAndYaw(pitchDeg, yawDeg)
        .doOnComplete(() -> logger.debug("gimbal setPitchAndYaw({}, {}) ok", pitchDeg, yawDeg))
        .doOnError(error -> {
          logger.warn("gimbal setPitchAndYaw({}, {}) rejected", pitchDeg, yawDeg, error);
          status.postValue(getApplication().getString(R.string.gimbal_command_failed));
        })
        .onErrorComplete();
  }

  public LiveData<Boolean> getConnected() {
    return connected;
  }

  public LiveData<String> getStatus() {
    return status;
  }

  @Override
  protected void onCleared() {
    super.onCleared();
    // Hand the gimbal back so the next controller (RC / QGC) is not locked out.
    System drone = connection.drone();
    if (drone != null) {
      drone.getGimbal().releaseControl()
          .subscribeOn(Schedulers.io())
          .subscribe(() -> { }, error -> logger.warn("gimbal releaseControl failed", error));
    }
    disposables.clear();
  }
}
