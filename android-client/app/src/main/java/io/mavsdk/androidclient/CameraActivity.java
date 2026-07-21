package io.mavsdk.androidclient;

import android.os.Bundle;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

/**
 * Thin host for {@link CameraFragment}.
 *
 * <p>Keeps the live camera feed fully isolated from {@code MapsActivity} and flight
 * control; it simply displays the fragment full-screen so the raw RTSP feed can be
 * bench-tested on its own.
 */
public class CameraActivity extends AppCompatActivity {
  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_camera);
    if (getSupportActionBar() != null) {
      getSupportActionBar().setTitle(R.string.camera_title);
    }
  }
}
