package io.mavsdk.androidclient;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import androidx.core.content.ContextCompat;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import io.mavsdk.System;
import io.mavsdk.mavsdkserver.MavsdkServer;
import io.reactivex.Observable;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.schedulers.Schedulers;
import io.reactivex.subjects.BehaviorSubject;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Application-wide holder for the MAVSDK connection to the flight controller.
 *
 * <p><b>Transport: on-device server over a USB serial radio.</b> The tablet talks to the
 * Orange Cube through a Holybro SiK telemetry radio on USB. The stock {@code mavsdk_server}
 * native binary cannot open a serial fd on Android ({@code serial://fd:} and
 * {@code serial:///proc/self/fd/N} both make {@code run()} return 0), so instead we:
 * <ol>
 *   <li>open the USB serial device with usb-serial-for-android (handling the runtime USB
 *       permission dialog);</li>
 *   <li>run a {@link UsbUdpBridge} that pumps bytes between the serial port and a local UDP
 *       port ({@value #LOCAL_UDP_PORT});</li>
 *   <li>start the on-device {@link MavsdkServer} on {@code udp://:PORT} (empty host = listen);
 *       and</li>
 *   <li>point a {@link System} at {@code 127.0.0.1:<grpcPort>}.</li>
 * </ol>
 *
 * <p><b>Critical ordering:</b> the bridge is started BEFORE {@code mavsdkServer.run()}, which
 * blocks (no timeout) inside the native server until it discovers the first heartbeat - a
 * heartbeat that can only arrive through the bridge. Starting them in the other order
 * deadlocks.
 *
 * <p>The public API ({@link #connect()}, {@link #disconnect()}, {@link #observeSystem()},
 * {@link #observeConnectionState()}, {@link #drone()}) is unchanged from the earlier remote
 * transport, so telemetry/UI code is unaffected. Only the serial baud rate is configurable
 * now (there is no Pi IP any more).
 */
public final class MavsdkConnection {
  private static final Logger logger = LoggerFactory.getLogger(MavsdkConnection.class);

  private static final String PREFS_NAME = "mavsdk_connection";
  private static final String KEY_BAUD = "serial_baud";

  /** Confirmed working baud for the Holybro SiK radio on TELEM. Overridable at runtime. */
  public static final int DEFAULT_BAUD_RATE = 57600;

  /** Local UDP port the on-device server listens on and the bridge forwards to. */
  private static final int LOCAL_UDP_PORT = 14550;
  private static final String LOOPBACK = "127.0.0.1";

  // Telemetry stream rates requested on connect (Hz). MAVSDK's getPosition()/etc. only
  // register callbacks - they do NOT ask the autopilot to stream. PX4 delivers a default set
  // (ATTITUDE, GPS_RAW_INT, VFR_HUD...) unprompted, but GLOBAL_POSITION_INT (the source of
  // Telemetry.Position) is NOT streamed until requested. So we request these explicitly, the
  // same way QGroundControl requests streams on connect. Kept modest for the 57600 SiK link.
  private static final double RATE_POSITION_HZ = 4.0;
  private static final double RATE_ATTITUDE_HZ = 5.0;
  private static final double RATE_GPS_INFO_HZ = 1.0;
  private static final double RATE_BATTERY_HZ = 1.0;
  private static final double RATE_HOME_HZ = 0.5;

  private static volatile MavsdkConnection instance;

  private final Context appContext;
  private final SharedPreferences prefs;
  private final UsbManager usbManager;
  private final String actionUsbPermission;

  private final BehaviorSubject<Boolean> connectionState =
      BehaviorSubject.createDefault(Boolean.FALSE);
  private final BehaviorSubject<System> systemSubject = BehaviorSubject.create();
  private final CompositeDisposable disposables = new CompositeDisposable();
  // Serialises open/run/teardown so re-taps can't overlap; a tap that arrives mid-attempt is
  // reported and skipped rather than queued (matches the vetted usb-serial-test behaviour).
  private final ReentrantLock connectLock = new ReentrantLock();

  private int baudRate;
  private volatile boolean awaitingPermission;
  // Ensures the stream-rate requests are sent once per connection, on first discovery.
  private final java.util.concurrent.atomic.AtomicBoolean ratesConfigured =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  // Held for the lifetime of the connection.
  private volatile System drone;
  private UsbDeviceConnection usbConnection;
  private UsbSerialPort serialPort;
  private UsbUdpBridge bridge;
  private MavsdkServer mavsdkServer;

  private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent) {
      if (!actionUsbPermission.equals(intent.getAction())) {
        return;
      }
      awaitingPermission = false;
      UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
      boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
      if (granted) {
        logger.info("USB permission granted for {}", describe(device));
        openGrantedDevice(device);
      } else {
        logger.warn("USB permission denied for {}", describe(device));
        connectionState.onNext(Boolean.FALSE);
      }
    }
  };

  private MavsdkConnection(Context context) {
    appContext = context;
    prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    baudRate = prefs.getInt(KEY_BAUD, DEFAULT_BAUD_RATE);
    usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
    actionUsbPermission = context.getPackageName() + ".USB_PERMISSION";
    ContextCompat.registerReceiver(context, usbReceiver,
        new IntentFilter(actionUsbPermission), ContextCompat.RECEIVER_NOT_EXPORTED);
  }

  /**
   * Returns the process-wide singleton, creating it on first use.
   *
   * @param context any context; the application context is retained
   * @return the shared connection instance
   */
  public static MavsdkConnection getInstance(Context context) {
    if (instance == null) {
      synchronized (MavsdkConnection.class) {
        if (instance == null) {
          instance = new MavsdkConnection(context.getApplicationContext());
        }
      }
    }
    return instance;
  }

  /**
   * Detects the USB serial radio and connects to it, requesting USB permission if needed.
   * No-op if already connected.
   */
  public synchronized void connect() {
    if (drone != null) {
      return;
    }
    scanAndConnect();
  }

  private void scanAndConnect() {
    List<UsbSerialDriver> drivers =
        UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
    if (drivers.isEmpty()) {
      logger.warn("No USB serial device detected (radio unplugged?)");
      connectionState.onNext(Boolean.FALSE);
      return;
    }
    UsbSerialDriver driver = drivers.get(0);
    UsbDevice device = driver.getDevice();
    logger.info("USB serial device detected: {}", describe(device));
    if (usbManager.hasPermission(device)) {
      openAndStart(driver);
    } else {
      requestPermission(device);
    }
  }

  private void requestPermission(UsbDevice device) {
    if (awaitingPermission) {
      return;
    }
    awaitingPermission = true;
    logger.info("Requesting USB permission for {}", describe(device));
    Intent intent = new Intent(actionUsbPermission);
    intent.setPackage(appContext.getPackageName());
    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      flags |= PendingIntent.FLAG_MUTABLE;
    }
    PendingIntent pendingIntent = PendingIntent.getBroadcast(appContext, 0, intent, flags);
    usbManager.requestPermission(device, pendingIntent);
  }

  private void openGrantedDevice(UsbDevice device) {
    if (device == null) {
      scanAndConnect();
      return;
    }
    for (UsbSerialDriver driver : UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)) {
      if (driver.getDevice().equals(device)) {
        openAndStart(driver);
        return;
      }
    }
    logger.warn("Granted device no longer present; rescanning");
    scanAndConnect();
  }

  private void openAndStart(UsbSerialDriver driver) {
    final int baud = baudRate;
    Thread worker = new Thread(() -> {
      if (!connectLock.tryLock()) {
        logger.warn("Another connect attempt is still in progress; skipping this one");
        return;
      }
      try {
        teardownTransport();

        UsbDevice device = driver.getDevice();
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
          logger.error("openDevice() returned null (permission missing or device gone)");
          connectionState.onNext(Boolean.FALSE);
          return;
        }
        usbConnection = connection;

        UsbSerialPort port = driver.getPorts().get(0);
        port.open(connection);
        port.setParameters(baud, UsbSerialPort.DATABITS_8,
            UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
        serialPort = port;
        logger.info("USB serial port opened at {} baud", baud);

        // Start the bridge BEFORE run(): run() blocks with no timeout until it discovers a
        // heartbeat, which can only arrive via the bridge (USB -> udp://:PORT).
        bridge = new UsbUdpBridge(port, LOCAL_UDP_PORT);
        bridge.start();
        String connectionUrl = "udp://:" + LOCAL_UDP_PORT;
        logger.info("Bridge up; starting on-device mavsdk_server on {} (blocks until heartbeat)",
            connectionUrl);

        mavsdkServer = new MavsdkServer();
        int serverPort = mavsdkServer.run(connectionUrl);
        logger.info("mavsdkServer.run() returned gRPC port {}", serverPort);
        if (serverPort == 0) {
          logger.error("mavsdk_server failed to start (run() returned 0) for {}", connectionUrl);
          connectionState.onNext(Boolean.FALSE);
          teardownTransport();
          return;
        }

        System system = new System(LOOPBACK, serverPort);
        drone = system;
        systemSubject.onNext(system);
        subscribeConnectionState(system);
        logger.info("System connected to {}:{}", LOOPBACK, serverPort);
      } catch (Exception error) {
        logger.error("Failed to open USB serial / start mavsdk_server", error);
        connectionState.onNext(Boolean.FALSE);
      } finally {
        connectLock.unlock();
      }
    }, "mavsdk-usb-connect");
    worker.setDaemon(true);
    worker.start();
  }

  /**
   * Tears down the current connection, if any, and marks the drone as disconnected.
   */
  public synchronized void disconnect() {
    connectionState.onNext(Boolean.FALSE);
    Thread worker = new Thread(this::teardownTransport, "mavsdk-usb-teardown");
    worker.setDaemon(true);
    worker.start();
  }

  private void teardownTransport() {
    disposables.clear();
    ratesConfigured.set(false);
    System current = drone;
    drone = null;
    if (current != null) {
      current.dispose();
    }
    if (mavsdkServer != null) {
      mavsdkServer.stop();
      mavsdkServer.destroy();
      mavsdkServer = null;
    }
    if (bridge != null) {
      bridge.stop();
      bridge = null;
    }
    if (serialPort != null) {
      try {
        serialPort.close();
      } catch (Exception error) {
        logger.warn("Error closing serial port", error);
      }
      serialPort = null;
    }
    if (usbConnection != null) {
      usbConnection.close();
      usbConnection = null;
    }
  }

  /**
   * Persists a new serial baud rate and reconnects with it.
   *
   * @param newBaudRate the serial baud rate (must match the radio, e.g. 57600)
   */
  public synchronized void setBaudRate(int newBaudRate) {
    prefs.edit().putInt(KEY_BAUD, newBaudRate).apply();
    baudRate = newBaudRate;
    disconnect();
    connect();
  }

  public int getBaudRate() {
    return baudRate;
  }

  /**
   * Emits {@code true} while the flight controller is connected and {@code false} otherwise.
   *
   * @return a hot stream of connection state, seeded with the latest value
   */
  public Observable<Boolean> observeConnectionState() {
    return connectionState.hide();
  }

  /**
   * Emits the current {@link System} and any replacement created after a reconnect.
   *
   * @return a hot stream of the active drone system
   */
  public Observable<System> observeSystem() {
    return systemSubject.hide();
  }

  /**
   * Returns the active {@link System}, or {@code null} if not connected.
   *
   * @return the current drone system or {@code null}
   */
  public System drone() {
    return drone;
  }

  private void subscribeConnectionState(System system) {
    disposables.add(system.getCore().getConnectionState()
        .subscribeOn(Schedulers.io())
        .subscribe(
            state -> {
              boolean connected = state.getIsConnected();
              connectionState.onNext(connected);
              // Request the telemetry streams once the FC is actually discovered (calling the
              // rate setters before discovery throws "No System").
              if (connected && ratesConfigured.compareAndSet(false, true)) {
                configureTelemetryRates(system);
              }
            },
            error -> {
              connectionState.onNext(Boolean.FALSE);
              logger.error("Connection state stream terminated", error);
            }));
  }

  /**
   * Asks the autopilot to stream the telemetry the app consumes. Critically this includes
   * position: GLOBAL_POSITION_INT is not sent by PX4 on this link until requested, so without
   * this call {@code Telemetry.Position} (lat/lon/relative-altitude) never arrives even though
   * GPS_RAW_INT and attitude do. Mirrors QGroundControl's "request streams on connect".
   *
   * @param system the discovered drone system
   */
  private void configureTelemetryRates(System system) {
    logger.info("Requesting telemetry stream rates (position={}Hz, attitude={}Hz, gps={}Hz, "
        + "battery={}Hz, home={}Hz)", RATE_POSITION_HZ, RATE_ATTITUDE_HZ, RATE_GPS_INFO_HZ,
        RATE_BATTERY_HZ, RATE_HOME_HZ);
    requestRate("position", system.getTelemetry().setRatePosition(RATE_POSITION_HZ));
    requestRate("attitudeEuler", system.getTelemetry().setRateAttitudeEuler(RATE_ATTITUDE_HZ));
    requestRate("gpsInfo", system.getTelemetry().setRateGpsInfo(RATE_GPS_INFO_HZ));
    requestRate("battery", system.getTelemetry().setRateBattery(RATE_BATTERY_HZ));
    requestRate("home", system.getTelemetry().setRateHome(RATE_HOME_HZ));
  }

  private void requestRate(String name, io.reactivex.Completable request) {
    disposables.add(request
        .subscribeOn(Schedulers.io())
        .subscribe(
            () -> logger.info("Stream rate set: {}", name),
            error -> logger.warn("Failed to set stream rate for {} (continuing)", name, error)));
  }

  private static String describe(UsbDevice device) {
    if (device == null) {
      return "(unknown)";
    }
    String name = device.getProductName();
    return (name != null ? name : "serial")
        + " VID=" + device.getVendorId() + " PID=" + device.getProductId();
  }
}
