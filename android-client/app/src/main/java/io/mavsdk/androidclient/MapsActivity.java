package io.mavsdk.androidclient;

import android.content.Intent;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProviders;
import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.mapbox.mapboxsdk.Mapbox;
import com.mapbox.mapboxsdk.camera.CameraUpdateFactory;
import com.mapbox.mapboxsdk.geometry.LatLng;
import com.mapbox.mapboxsdk.maps.MapView;
import com.mapbox.mapboxsdk.maps.MapboxMap;
import com.mapbox.mapboxsdk.maps.OnMapReadyCallback;
import com.mapbox.mapboxsdk.maps.Style;
import com.mapbox.mapboxsdk.plugins.annotation.Circle;
import com.mapbox.mapboxsdk.plugins.annotation.CircleManager;
import com.mapbox.mapboxsdk.plugins.annotation.CircleOptions;
import com.mapbox.mapboxsdk.plugins.annotation.Symbol;
import com.mapbox.mapboxsdk.plugins.annotation.SymbolManager;
import com.mapbox.mapboxsdk.plugins.annotation.SymbolOptions;
import com.mapbox.mapboxsdk.utils.ColorUtils;
import io.mavsdk.System;
import io.mavsdk.telemetry.Telemetry;
import io.reactivex.disposables.CompositeDisposable;
import io.reactivex.schedulers.Schedulers;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main Activity to display map and create missions.
 *
 * <p>This app connects to a {@code mavsdk_server} running remotely on the Raspberry Pi
 * (see {@link MavsdkConnection}); it does not run the server on the device. The map,
 * live telemetry and mission controls all operate against that remote connection.
 */
public class MapsActivity extends AppCompatActivity implements OnMapReadyCallback {
  private static final Logger logger = LoggerFactory.getLogger(MapsActivity.class);

  private CircleManager circleManager;
  private SymbolManager symbolManager;

  private MapView mapView;
  private MapboxMap map;

  private Button buttonConnect;
  private TextView telemetryText;

  private MapsViewModel viewModel;
  private Symbol currentPositionMarker;

  private MavsdkConnection connection;
  private MiniCameraPreview miniCameraPreview;
  private final CompositeDisposable uiDisposables = new CompositeDisposable();
  private final List<Circle> waypoints = new ArrayList<>();

  private volatile boolean droneConnected = false;
  private volatile Telemetry.Position lastPosition;

  private final Observer<LatLng> currentPositionObserver = this::updateVehiclePosition;
  private final Observer<List<LatLng>> currentMissionPlanObserver = this::updateMarkers;

  @Override
  public void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    Mapbox.getInstance(this, getString(R.string.mapbox_access_token));
    setContentView(R.layout.activity_maps);
    Toolbar toolbar = findViewById(R.id.toolbar);
    setSupportActionBar(toolbar);
    mapView = findViewById(R.id.mapView);
    mapView.onCreate(savedInstanceState);
    mapView.getMapAsync(this);

    telemetryText = findViewById(R.id.telemetryText);
    buttonConnect = findViewById(R.id.buttonConnect);
    buttonConnect.setOnClickListener(v -> toggleConnection());

    viewModel = ViewModelProviders.of(this).get(MapsViewModel.class);

    FloatingActionButton floatingActionButton = findViewById(R.id.fab);
    floatingActionButton.setOnClickListener(v -> startMission());

    connection = MavsdkConnection.getInstance(this);
    // Connect eagerly so telemetry starts flowing; the button toggles it afterwards.
    connection.connect();
    buttonConnect.setText(R.string.disconnect);

    // Independent corner preview of the camera feed (its own RTSP stream over forced RTP-over-TCP,
    // so it never pins the process network and cannot disturb the MAVLink link - see the class).
    miniCameraPreview = new MiniCameraPreview(
        this, findViewById(R.id.miniCameraPreview), getString(R.string.camera_rtsp_url));
  }

  @Override
  public void onStart() {
    super.onStart();
    mapView.onStart();
    miniCameraPreview.start();
  }

  @Override
  public void onResume() {
    super.onResume();
    mapView.onResume();
    viewModel.currentPositionLiveData.observe(this, currentPositionObserver);
    viewModel.currentMissionPlanLiveData.observe(this, currentMissionPlanObserver);

    uiDisposables.add(connection.observeConnectionState()
        .subscribe(this::onConnectionState,
            throwable -> logger.error("Connection state stream error", throwable)));
    uiDisposables.add(connection.observeSystem()
        .switchMap(system -> system.getTelemetry().getPosition().toObservable())
        .subscribeOn(Schedulers.io())
        .subscribe(this::onPosition,
            throwable -> logger.error("Telemetry position stream error", throwable)));
  }

  @Override
  public void onPause() {
    super.onPause();
    mapView.onPause();
    viewModel.currentPositionLiveData.removeObserver(currentPositionObserver);
    viewModel.currentMissionPlanLiveData.removeObserver(currentMissionPlanObserver);
    uiDisposables.clear();
  }

  @Override
  public void onStop() {
    super.onStop();
    mapView.onStop();
    miniCameraPreview.stop();
  }

  @Override
  public void onLowMemory() {
    super.onLowMemory();
    mapView.onLowMemory();
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
    mapView.onDestroy();
  }

  @Override
  public void onSaveInstanceState(Bundle outState) {
    super.onSaveInstanceState(outState);
    mapView.onSaveInstanceState(outState);
  }

  @Override
  public boolean onCreateOptionsMenu(Menu menu) {
    getMenuInflater().inflate(R.menu.menu_maps, menu);
    return true;
  }

  @Override
  public boolean onOptionsItemSelected(MenuItem item) {
    // Handle item selection
    int itemId = item.getItemId();
    if (itemId == R.id.disarm) {
      withDrone(drone -> drone.getAction().kill().subscribe());
    } else if (itemId == R.id.land) {
      withDrone(drone -> drone.getAction().land().subscribe());
    } else if (itemId == R.id.return_home) {
      withDrone(drone -> drone.getAction().returnToLaunch().subscribe());
    } else if (itemId == R.id.takeoff) {
      withDrone(drone -> drone.getAction().arm().andThen(drone.getAction().takeoff()).subscribe());
    } else if (itemId == R.id.open_camera) {
      startActivity(new Intent(this, CameraActivity.class));
    } else if (itemId == R.id.open_gimbal) {
      startActivity(new Intent(this, GimbalActivity.class));
    } else if (itemId == R.id.backend_settings) {
      showBackendSettingsDialog();
    } else {
      return super.onOptionsItemSelected(item);
    }
    return true;
  }

  /**
   * Update [currentPositionMarker] position with a new [position].
   *
   * @param newLatLng new position of the vehicle
   */
  private void updateVehiclePosition(@Nullable LatLng newLatLng) {
    if (newLatLng == null || map == null || symbolManager == null) {
      // Not ready
      return;
    }

    // Add a vehicle marker and move the camera
    if (currentPositionMarker == null) {
      SymbolOptions symbolOptions = new SymbolOptions();
      symbolOptions.withLatLng(newLatLng);
      symbolOptions.withIconImage("marker-icon-id");
      currentPositionMarker = symbolManager.create(symbolOptions);

      map.moveCamera(CameraUpdateFactory.tiltTo(0));
      map.moveCamera(CameraUpdateFactory.newLatLngZoom(newLatLng, 14.0f));
    } else {
      currentPositionMarker.setLatLng(newLatLng);
      symbolManager.update(currentPositionMarker);
    }
  }

  /**
   * Update the [map] with the current mission plan waypoints.
   *
   * @param latLngs current mission waypoints
   */
  private void updateMarkers(@NonNull List<LatLng> latLngs) {
    if (circleManager != null) {
      circleManager.delete(waypoints);
      waypoints.clear();
    }

    for (LatLng latLng : latLngs) {
      CircleOptions circleOptions = new CircleOptions()
              .withLatLng(latLng)
              .withCircleColor(ColorUtils.colorToRgbaString(Color.BLUE))
              .withCircleStrokeColor(ColorUtils.colorToRgbaString(Color.BLACK))
              .withCircleStrokeWidth(1.0f)
              .withCircleRadius(12f)
              .withDraggable(false);

      circleManager.create(circleOptions);
    }
  }

  /**
   * Manipulates the map once available.
   * This callback is triggered when the map is ready to be used.
   * This is where we can add markers or lines, add listeners or move the camera.
   */
  @Override
  public void onMapReady(@NonNull MapboxMap mapboxMap) {
    mapboxMap.getUiSettings().setRotateGesturesEnabled(false);
    mapboxMap.getUiSettings().setTiltGesturesEnabled(false);
    mapboxMap.addOnMapLongClickListener(point -> {
      viewModel.addWaypoint(point);
      return true;
    });

    mapboxMap.setStyle(Style.LIGHT, style -> {
      // Add the marker image to map
      style.addImage("marker-icon-id",
              BitmapFactory.decodeResource(
                      MapsActivity.this.getResources(), com.mapbox.mapboxsdk.plugins.annotation.R.drawable.mapbox_marker_icon_default));

      symbolManager = new SymbolManager(this.mapView, this.map, style);
      symbolManager.setIconAllowOverlap(true);
      circleManager = new CircleManager(this.mapView, this.map, style);
    });

    map = mapboxMap;
  }

  private void toggleConnection() {
    if (connection.drone() == null) {
      connection.connect();
      buttonConnect.setText(R.string.disconnect);
    } else {
      connection.disconnect();
      buttonConnect.setText(R.string.connect);
    }
  }

  private void startMission() {
    System drone = connection.drone();
    if (drone == null) {
      logger.warn("Cannot start mission: not connected to mavsdk_server");
      return;
    }
    viewModel.startMission(drone);
  }

  private void withDrone(DroneAction action) {
    System drone = connection.drone();
    if (drone == null) {
      logger.warn("Ignoring action: not connected to mavsdk_server");
      return;
    }
    action.run(drone);
  }

  private void onConnectionState(Boolean connected) {
    droneConnected = Boolean.TRUE.equals(connected);
    runOnUiThread(this::renderTelemetry);
  }

  private void onPosition(Telemetry.Position position) {
    lastPosition = position;
    LatLng latLng = new LatLng(position.getLatitudeDeg(), position.getLongitudeDeg());
    viewModel.currentPositionLiveData.postValue(latLng);
    runOnUiThread(this::renderTelemetry);
  }

  private void renderTelemetry() {
    String status = droneConnected
        ? getString(R.string.telemetry_connected)
        : getString(R.string.telemetry_disconnected);
    Telemetry.Position position = lastPosition;
    String positionText = position == null
        ? getString(R.string.telemetry_no_position)
        : getString(R.string.telemetry_position,
            position.getLatitudeDeg(),
            position.getLongitudeDeg(),
            position.getRelativeAltitudeM());
    telemetryText.setText(getString(R.string.telemetry_two_lines, status, positionText));
  }

  private void showBackendSettingsDialog() {
    View view = LayoutInflater.from(this).inflate(R.layout.dialog_backend_settings, null);
    EditText baudEdit = view.findViewById(R.id.editBaudRate);
    baudEdit.setText(String.valueOf(connection.getBaudRate()));

    new AlertDialog.Builder(this)
        .setTitle(R.string.backend_settings_title)
        .setView(view)
        .setPositiveButton(R.string.save, (dialog, which) -> {
          int newBaud = parseBaud(baudEdit.getText().toString());
          connection.setBaudRate(newBaud);
          buttonConnect.setText(R.string.disconnect);
        })
        .setNegativeButton(R.string.cancel, null)
        .show();
  }

  private int parseBaud(String text) {
    try {
      return Integer.parseInt(text.trim());
    } catch (NumberFormatException error) {
      logger.warn("Invalid baud '{}', falling back to default", text);
      return MavsdkConnection.DEFAULT_BAUD_RATE;
    }
  }

  /**
   * Small functional interface so drone actions can share a null-safe guard.
   */
  private interface DroneAction {
    void run(System drone);
  }
}
