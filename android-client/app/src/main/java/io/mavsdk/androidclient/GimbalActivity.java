package io.mavsdk.androidclient;

import android.os.Bundle;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.ViewModelProviders;

/**
 * Standalone pitch/yaw control for the SIYI A8 Mini gimbal.
 *
 * <p>Mirrors {@link CameraActivity}'s "isolated bench-test screen" pattern: a thin Activity
 * that hosts the controls and delegates all MAVSDK work to {@link GimbalViewModel}. The two
 * {@link SeekBar}s map their integer progress onto the gimbal's documented degree travel and
 * push angles into the ViewModel, which throttles and sends them. Connection state from the
 * ViewModel enables/disables the sliders so a drag while disconnected is impossible (and the
 * ViewModel drops any stray command rather than crashing).
 */
public class GimbalActivity extends AppCompatActivity {
  private GimbalViewModel viewModel;

  private TextView statusView;
  private TextView pitchLabel;
  private TextView yawLabel;
  private SeekBar pitchSeekBar;
  private SeekBar yawSeekBar;

  @Override
  protected void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    setContentView(R.layout.activity_gimbal);
    if (getSupportActionBar() != null) {
      getSupportActionBar().setTitle(R.string.gimbal_title);
    }

    statusView = findViewById(R.id.gimbalStatus);
    pitchLabel = findViewById(R.id.pitchLabel);
    yawLabel = findViewById(R.id.yawLabel);
    pitchSeekBar = findViewById(R.id.pitchSeekBar);
    yawSeekBar = findViewById(R.id.yawSeekBar);

    viewModel = ViewModelProviders.of(this).get(GimbalViewModel.class);

    configurePitch();
    configureYaw();

    viewModel.getConnected().observe(this, this::onConnectedChanged);
    viewModel.getStatus().observe(this, this::onStatusChanged);
  }

  private void configurePitch() {
    // SeekBar min is API 26+, so we keep 0..span and offset by the minimum in code.
    pitchSeekBar.setMax(Math.round(GimbalViewModel.PITCH_MAX_DEG - GimbalViewModel.PITCH_MIN_DEG));
    pitchSeekBar.setProgress(Math.round(0f - GimbalViewModel.PITCH_MIN_DEG));
    updatePitchLabel(pitchDeg(pitchSeekBar.getProgress()));
    pitchSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override
      public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        int deg = pitchDeg(progress);
        updatePitchLabel(deg);
        if (fromUser) {
          viewModel.commandPitch(deg);
        }
      }

      @Override
      public void onStartTrackingTouch(SeekBar seekBar) { }

      @Override
      public void onStopTrackingTouch(SeekBar seekBar) {
        // Guarantee the final resting angle is sent even if it fell between throttle windows.
        viewModel.commandPitch(pitchDeg(seekBar.getProgress()));
      }
    });
  }

  private void configureYaw() {
    yawSeekBar.setMax(Math.round(GimbalViewModel.YAW_MAX_DEG - GimbalViewModel.YAW_MIN_DEG));
    yawSeekBar.setProgress(Math.round(0f - GimbalViewModel.YAW_MIN_DEG));
    updateYawLabel(yawDeg(yawSeekBar.getProgress()));
    yawSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override
      public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        int deg = yawDeg(progress);
        updateYawLabel(deg);
        if (fromUser) {
          viewModel.commandYaw(deg);
        }
      }

      @Override
      public void onStartTrackingTouch(SeekBar seekBar) { }

      @Override
      public void onStopTrackingTouch(SeekBar seekBar) {
        viewModel.commandYaw(yawDeg(seekBar.getProgress()));
      }
    });
  }

  private static int pitchDeg(int progress) {
    return progress + Math.round(GimbalViewModel.PITCH_MIN_DEG);
  }

  private static int yawDeg(int progress) {
    return progress + Math.round(GimbalViewModel.YAW_MIN_DEG);
  }

  private void updatePitchLabel(int deg) {
    pitchLabel.setText(getString(R.string.gimbal_pitch_value, deg));
  }

  private void updateYawLabel(int deg) {
    yawLabel.setText(getString(R.string.gimbal_yaw_value, deg));
  }

  private void onConnectedChanged(Boolean connected) {
    boolean up = Boolean.TRUE.equals(connected);
    pitchSeekBar.setEnabled(up);
    yawSeekBar.setEnabled(up);
    if (!up) {
      statusView.setText(R.string.gimbal_not_connected);
    }
  }

  private void onStatusChanged(String status) {
    if (status != null) {
      statusView.setText(status);
    }
  }
}
