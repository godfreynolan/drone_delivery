package io.mavsdk.androidclient;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.ui.PlayerView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small, non-interactive live camera preview for the map screen.
 *
 * <p>Runs its OWN independent ExoPlayer + RTSP connection to the same camera as
 * {@link CameraFragment} - a separate stream, not a shared/cross-process feed. Unlike
 * CameraFragment this lives in the MAIN process alongside {@link MavsdkConnection}, so it must
 * NOT pin the process default network: doing so would divert the USB-serial/loopback MAVLink link
 * (gimbal + telemetry). Instead it forces <b>RTP-over-TCP</b>, so the only socket is the RTSP
 * control TCP socket, which is bound straight to the pMDDL/Ethernet radio network via
 * {@link RtspMediaSource.Factory#setSocketFactory}. There is no UDP media socket to worry about
 * and no {@code bindProcessToNetwork}, so the flight-control link is untouched.
 *
 * <p><b>Trade-off.</b> media3's RTP-over-TCP path has shown H.265 decode artefacts on this camera
 * (see CameraFragment); whether that is acceptable for a thumbnail is to be confirmed on hardware.
 *
 * <p><b>Bandwidth.</b> This is a second full RTSP pull of the camera. When both this preview and
 * CameraActivity's full view are up at once (e.g. split-screen), two concurrent streams share the
 * radio link - flagged, not solved here.
 */
@OptIn(markerClass = UnstableApi.class)
final class MiniCameraPreview {
  private static final Logger logger = LoggerFactory.getLogger(MiniCameraPreview.class);

  /** Bounded RTSP setup timeout so a dead link fails fast instead of hanging. */
  private static final long RTSP_TIMEOUT_MS = 8000L;
  /** Delay before re-attempting the stream after an error. */
  private static final long RETRY_DELAY_MS = 5000L;

  private final Context context;
  private final PlayerView playerView;
  private final String rtspUrl;
  private final ConnectivityManager connectivityManager;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable retryRunnable = this::restart;

  private ConnectivityManager.NetworkCallback ethernetCallback;
  // The radio/Ethernet link we bind the RTSP socket to. Set from the network callback (any
  // thread), read on the main thread; volatile for safe publication.
  private volatile Network ethernetNetwork;
  private ExoPlayer player;
  private boolean active;

  MiniCameraPreview(Context context, PlayerView playerView, String rtspUrl) {
    this.context = context.getApplicationContext();
    this.playerView = playerView;
    this.rtspUrl = rtspUrl;
    this.connectivityManager =
        (ConnectivityManager) this.context.getSystemService(Context.CONNECTIVITY_SERVICE);
    playerView.setUseController(false);
  }

  /** Begins acquiring the radio link and streaming; safe to call from the host's onStart. */
  void start() {
    active = true;
    requestEthernetNetwork();
    initializePlayer();
  }

  /** Stops streaming and releases the network request; safe to call from the host's onStop. */
  void stop() {
    active = false;
    handler.removeCallbacks(retryRunnable);
    releasePlayer();
    releaseEthernetRequest();
  }

  /**
   * Registers a request for the Ethernet (radio) network. The callback also covers the
   * "adapter not plugged in yet" case: playback starts as soon as the link comes up.
   */
  private void requestEthernetNetwork() {
    if (ethernetCallback != null || connectivityManager == null) {
      return;
    }
    NetworkRequest request = new NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .build();
    ethernetCallback = new ConnectivityManager.NetworkCallback() {
      @Override
      public void onAvailable(@NonNull Network network) {
        ethernetNetwork = network;
        handler.post(() -> {
          if (active) {
            restart();
          }
        });
      }

      @Override
      public void onLost(@NonNull Network network) {
        if (network.equals(ethernetNetwork)) {
          ethernetNetwork = null;
        }
      }
    };
    try {
      connectivityManager.requestNetwork(request, ethernetCallback);
    } catch (RuntimeException error) {
      logger.warn("Mini preview: failed to request Ethernet network", error);
      ethernetCallback = null;
    }
  }

  private void releaseEthernetRequest() {
    if (ethernetCallback != null && connectivityManager != null) {
      try {
        connectivityManager.unregisterNetworkCallback(ethernetCallback);
      } catch (RuntimeException error) {
        logger.warn("Mini preview: error unregistering network callback", error);
      }
    }
    ethernetCallback = null;
    ethernetNetwork = null;
  }

  private void initializePlayer() {
    if (player != null || !active) {
      return;
    }
    Network network = ethernetNetwork;
    if (network == null) {
      // Radio link not up yet; the network callback restarts us when it appears.
      return;
    }
    ExoPlayer exoPlayer = new ExoPlayer.Builder(context).build();
    MediaSource mediaSource = new RtspMediaSource.Factory()
        .setTimeoutMs(RTSP_TIMEOUT_MS)
        // Forced TCP-interleaved: no UDP media socket, so binding the control socket to the radio
        // network is sufficient and NO process-wide pin is needed (keeps MAVLink safe).
        .setForceUseRtpTcp(true)
        .setSocketFactory(network.getSocketFactory())
        .createMediaSource(MediaItem.fromUri(rtspUrl));
    exoPlayer.setMediaSource(mediaSource);
    exoPlayer.addListener(new Player.Listener() {
      @Override
      public void onPlayerError(@NonNull PlaybackException error) {
        logger.warn("Mini preview stream error: {}", error.getErrorCodeName());
        releasePlayer();
        scheduleRetry();
      }
    });
    playerView.setPlayer(exoPlayer);
    exoPlayer.prepare();
    exoPlayer.setPlayWhenReady(true);
    player = exoPlayer;
  }

  private void releasePlayer() {
    if (player != null) {
      player.release();
      player = null;
    }
    playerView.setPlayer(null);
  }

  private void restart() {
    if (!active) {
      return;
    }
    releasePlayer();
    initializePlayer();
  }

  private void scheduleRetry() {
    if (!active) {
      return;
    }
    handler.removeCallbacks(retryRunnable);
    handler.postDelayed(retryRunnable, RETRY_DELAY_MS);
  }
}
