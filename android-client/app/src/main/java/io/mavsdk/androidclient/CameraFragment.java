package io.mavsdk.androidclient;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.fragment.app.Fragment;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.ui.PlayerView;
import io.mavsdk.androidclient.detection.customview.OverlayView;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Self-contained live camera feed.
 *
 * <p>Plays the SIYI A8 Mini RTSP stream (see {@code camera_rtsp_url}) with ExoPlayer.
 * The camera is reached over the dedicated Microhard pMDDL2450 video radio link on the
 * fixed 192.168.144.x subnet; this fragment has no dependency on {@code MavsdkConnection}
 * or flight control - video and MAVLink are two completely separate links.
 *
 * <p><b>Network binding.</b> The radio link presents as an Ethernet transport with a
 * static IP but no internet, so Android deprioritizes it in favour of WiFi. Two sockets
 * matter: (1) the RTSP <i>control</i> socket, which we bind to the Ethernet {@link Network}
 * via {@link RtspMediaSource.Factory#setSocketFactory}; and (2) the RTP <i>media</i> UDP
 * socket, which media3 creates internally ({@code UdpDataSource -> new DatagramSocket}) with
 * NO Network binding. That internal RTP socket falls back to the process default network, so
 * when WiFi is also up the RTP media would route out the wrong interface. media3 exposes no
 * hook to bind it per-socket, so we pin the whole process default network to the radio link
 * with {@link ConnectivityManager#bindProcessToNetwork} while the feed is up, and restore it
 * on stop.
 *
 * <p><b>Decoder / media3 version.</b> The severe block/colour corruption on this H.265 stream
 * was NOT packet loss or transport: media3 &lt; 1.8.0 has no handling for H.265 RTP
 * Aggregation Packets (AP, NAL type 48), which this camera emits, so it mis-parses the
 * bitstream even with every packet delivered. Fixed by {@code RtpH265Reader
 * .processAggregationPacket()}, added in media3 1.8.0 - hence the 1.8.x floor. (VLC, which
 * handles AP, was always clean.)
 *
 * <p><b>Process isolation (why the pin is safe for simultaneous MAVLink use).</b>
 * {@link ConnectivityManager#bindProcessToNetwork} pins the default network for the whole
 * PROCESS - every unbound socket in it, not just the video ones. media3 gives us no per-socket
 * hook for the internal RTP UDP socket ({@link RtspMediaSource.Factory#setSocketFactory} binds
 * only the RTSP <i>control</i> socket), so a narrow {@code Network.bindSocket} on the media
 * stream is not possible; the process pin is the only lever. To keep that pin from touching the
 * flight-control link, {@link CameraActivity} runs in its own {@code :camera} process (see the
 * manifest), containing only the video stack. The MAVLink link ({@link MavsdkConnection}: a
 * USB-serial radio bridged to a loopback on-device {@code mavsdk_server}) lives entirely in the
 * main process and is never network-pinned, so gimbal pitch/yaw commands and telemetry keep
 * flowing while the camera streams - the camera and gimbal screens work at the same time (e.g.
 * side by side in split-screen).
 *
 * <p><b>Transport.</b> RTP is carried over UDP (see {@link #FORCE_RTP_OVER_TCP}), matching
 * what VLC negotiates and plays cleanly. Forcing TCP-interleaved instead exercises media3's
 * newer RTP-over-TCP path, which produces H.265 decode corruption on this stream.
 *
 * <p>Failure is handled gracefully: the RTSP source has a bounded timeout (so it never
 * hangs indefinitely), any error surfaces a "camera unavailable" overlay, and both the
 * stream and the Ethernet-network acquisition are retried on the same cadence while down.
 */
@OptIn(markerClass = UnstableApi.class)
public class CameraFragment extends Fragment {
  private static final Logger logger = LoggerFactory.getLogger(CameraFragment.class);

  /**
   * RTP transport for the RTSP stream. {@code false} = UDP, which matches what VLC uses and
   * plays cleanly. {@code true} forces media3's TCP-interleaved path, which shows H.265
   * decode corruption on this stream - kept as a single toggle so the two modes can be
   * compared without editing the factory chain.
   */
  private static final boolean FORCE_RTP_OVER_TCP = false;

  /** Bounded RTSP setup timeout so a dead link fails fast instead of hanging. */
  private static final long RTSP_TIMEOUT_MS = 8000L;
  /** Delay before re-attempting the stream (or re-checking for the radio network). */
  private static final long RETRY_DELAY_MS = 5000L;
  /** How often the watchdog logs playback/buffer progress while a player exists. */
  private static final long WATCHDOG_INTERVAL_MS = 1000L;

  // Stall detection: media3 stays in BUFFERING with position pinned at 0 while the buffer
  // keeps growing when the decoder never gets a keyframe to start from (e.g. the initial IDR
  // was lost over UDP). This produces no error, so without a watchdog it hangs forever. When
  // we have buffered well past the playback threshold but still are not playing for this many
  // ticks, treat it as a wedged session and reconnect - escalating to RTP-over-TCP so the
  // keyframe is delivered reliably.
  private static final long STALL_MIN_BUFFERED_MS = 3000L;
  private static final int STALL_TICKS_LIMIT = 6;
  private static final long STALL_RECONNECT_DELAY_MS = 1500L;

  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable retryRunnable = this::retryNow;
  private final Runnable watchdogRunnable = this::logPlaybackProgress;

  // Last buffered position seen by the watchdog, to tell "data still arriving" (buffered end
  // advancing) apart from "stream stopped / renderer stalled" (buffered end frozen).
  private long lastBufferedPositionMs = -1L;
  // Consecutive watchdog ticks in the "buffered but not playing" wedge (see stall constants).
  private int stallTicks;
  // Once a UDP session wedges, escalate subsequent attempts to RTP-over-TCP for this screen.
  private boolean escalateToTcp;

  private PlayerView playerView;
  private OverlayView trackingOverlay;
  private DetectionOverlayController detection;
  private TextView statusView;
  private ExoPlayer player;
  private String rtspUrl;
  private boolean active;

  private ConnectivityManager connectivityManager;
  private ConnectivityManager.NetworkCallback ethernetCallback;
  // The radio/Ethernet link we bind RTSP to. Set from the network callback (any thread),
  // read on the main thread; volatile for safe publication.
  private volatile Network ethernetNetwork;

  @Nullable
  @Override
  public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
      @Nullable Bundle savedInstanceState) {
    View root = inflater.inflate(R.layout.fragment_camera, container, false);
    playerView = root.findViewById(R.id.playerView);
    trackingOverlay = root.findViewById(R.id.trackingOverlay);
    detection = new DetectionOverlayController(requireContext(), playerView, trackingOverlay);
    statusView = root.findViewById(R.id.cameraStatus);
    rtspUrl = getString(R.string.camera_rtsp_url);
    connectivityManager =
        (ConnectivityManager) requireContext().getSystemService(Context.CONNECTIVITY_SERVICE);
    return root;
  }

  @Override
  public void onStart() {
    super.onStart();
    active = true;
    // Each fresh screen-open retests the preferred (UDP) transport before escalating.
    escalateToTcp = false;
    requestEthernetNetwork();
    initializePlayer();
    detection.start();
  }

  @Override
  public void onStop() {
    super.onStop();
    active = false;
    handler.removeCallbacks(retryRunnable);
    detection.stop();
    releasePlayer();
    releaseEthernetRequest();
  }

  /**
   * Registers a persistent request for the Ethernet (radio) network. The callback fires
   * whenever that network appears - which also covers the "adapter not plugged in yet"
   * case: as soon as the link comes up, {@code onAvailable} kicks off playback.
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
        logNetwork("Ethernet network available", network);
        // Re-attempt playback immediately now that the radio link exists.
        handler.removeCallbacks(retryRunnable);
        handler.post(retryRunnable);
      }

      @Override
      public void onLost(@NonNull Network network) {
        if (network.equals(ethernetNetwork)) {
          ethernetNetwork = null;
          handler.post(() -> {
            if (!active) {
              return;
            }
            logger.warn("Ethernet (radio) network lost; awaiting its return");
            showStatus(getString(R.string.camera_waiting_network));
            releasePlayer();
          });
        }
      }
    };
    try {
      connectivityManager.requestNetwork(request, ethernetCallback);
      logger.debug("Requested Ethernet network for camera stream");
    } catch (RuntimeException error) {
      // e.g. CHANGE_NETWORK_STATE missing, or too many outstanding requests.
      logger.error("Failed to request Ethernet network", error);
      ethernetCallback = null;
    }
  }

  private void releaseEthernetRequest() {
    if (ethernetCallback != null && connectivityManager != null) {
      try {
        connectivityManager.unregisterNetworkCallback(ethernetCallback);
      } catch (RuntimeException error) {
        logger.warn("Error unregistering Ethernet network callback", error);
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
      // Radio link not up yet - keep retrying on the same cadence until it appears (the
      // network callback will also trigger a retry the moment it does).
      logger.debug("Ethernet (radio) network not available yet; deferring RTSP start");
      showStatus(getString(R.string.camera_waiting_network));
      scheduleRetry();
      return;
    }

    logger.info("Binding RTSP stream to Ethernet network {} (iface {})",
        network, interfaceName(network));
    // Effective transport: UDP by default, but once a UDP session has wedged (stall detector)
    // we escalate to TCP-interleaved so a lost keyframe can't stall the decoder again. The
    // ACTUAL negotiated transport is confirmed by the Transport: header in the RTSP SETUP
    // response, which setDebugLoggingEnabled(true) prints (RTP/AVP = UDP, RTP/AVP/TCP = TCP).
    boolean useTcp = FORCE_RTP_OVER_TCP || escalateToTcp;
    logger.info("RTSP transport: requesting {} (forced={}, escalated={}); watch logcat for the "
        + "'Transport:' header to confirm the negotiated mode",
        useTcp ? "TCP-interleaved" : "UDP", FORCE_RTP_OVER_TCP, escalateToTcp);

    // setSocketFactory (below) only binds the RTSP CONTROL socket. The RTP media UDP socket
    // is created inside media3 with no Network binding, so pin the process default network
    // to the radio link *before* prepare() so those internal sockets inherit it. This pins the
    // isolated :camera process only (see the class Javadoc), so the main process's MAVLink link
    // is unaffected. Restored on stop/release so it does not linger past the camera screen.
    bindProcessToRadioNetwork(network);
    showStatus(getString(R.string.camera_connecting));

    ExoPlayer exoPlayer = new ExoPlayer.Builder(requireContext()).build();
    MediaSource mediaSource = new RtspMediaSource.Factory()
        .setTimeoutMs(RTSP_TIMEOUT_MS)
        .setForceUseRtpTcp(useTcp)
        // Log the RTSP message exchange so the negotiated transport is verifiable, not
        // guessed from the picture.
        .setDebugLoggingEnabled(true)
        .setSocketFactory(network.getSocketFactory())
        .createMediaSource(MediaItem.fromUri(rtspUrl));

    playerView.setPlayer(exoPlayer);
    // No transport controls: nothing in the UI can ever pause/suppress the live feed.
    playerView.setUseController(false);
    exoPlayer.addListener(new PlayerListener());
    exoPlayer.addAnalyticsListener(new CameraAnalyticsListener());
    exoPlayer.setMediaSource(mediaSource);
    exoPlayer.prepare();
    exoPlayer.setPlayWhenReady(true);
    player = exoPlayer;
    startWatchdog();
  }

  private void startWatchdog() {
    lastBufferedPositionMs = -1L;
    stallTicks = 0;
    handler.removeCallbacks(watchdogRunnable);
    handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
  }

  /**
   * Logs playback/buffer progress once per second. A growing bufferedPosition means RTP is
   * still arriving and being queued; a frozen bufferedPosition means the stream has stopped
   * delivering data (or is stalled), which distinguishes "no data" from "renderer stuck".
   *
   * <p>Also detects the wedged case (buffered well past the playback threshold but playback
   * never starts - a lost keyframe) and forces a TCP-escalated reconnect.
   */
  private void logPlaybackProgress() {
    ExoPlayer current = player;
    if (current == null) {
      return;
    }
    long buffered = current.getBufferedPosition();
    long deltaMs = lastBufferedPositionMs < 0 ? 0 : buffered - lastBufferedPositionMs;
    lastBufferedPositionMs = buffered;
    boolean playing = current.isPlaying() || current.getCurrentPosition() > 0;
    boolean wedged = !playing
        && current.getPlaybackState() != Player.STATE_READY
        && buffered > STALL_MIN_BUFFERED_MS;
    stallTicks = wedged ? stallTicks + 1 : 0;
    logger.info("watchdog: state={} playWhenReady={} isPlaying={} suppression={} "
        + "position={}ms buffered={}ms bufferedDelta={}ms stallTicks={} ({})",
        stateName(current.getPlaybackState()), current.getPlayWhenReady(), current.isPlaying(),
        current.getPlaybackSuppressionReason(), current.getCurrentPosition(), buffered, deltaMs,
        stallTicks, deltaMs > 0 ? "RTP still arriving" : "no new data buffered");

    if (stallTicks >= STALL_TICKS_LIMIT) {
      logger.warn("Playback wedged: buffered {}ms but position stuck at 0 for {}s (likely a lost "
          + "keyframe over UDP). Reconnecting over RTP-over-TCP.", buffered, stallTicks);
      escalateToTcp = true;
      releasePlayer();
      handler.postDelayed(retryRunnable, STALL_RECONNECT_DELAY_MS);
      return;
    }
    handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
  }

  private static String stateName(int state) {
    switch (state) {
      case Player.STATE_IDLE:
        return "IDLE";
      case Player.STATE_BUFFERING:
        return "BUFFERING";
      case Player.STATE_READY:
        return "READY";
      case Player.STATE_ENDED:
        return "ENDED";
      default:
        return "UNKNOWN(" + state + ")";
    }
  }

  private void releasePlayer() {
    handler.removeCallbacks(watchdogRunnable);
    if (player != null) {
      player.release();
      player = null;
    }
    if (playerView != null) {
      playerView.setPlayer(null);
    }
    // Keep the invariant: the process default network is pinned only while a player exists.
    clearProcessNetworkBinding();
  }

  /**
   * Pins the whole process's default network to the radio link so media3's internally
   * created RTP UDP socket(s) use it (they are otherwise unbound and fall back to WiFi).
   *
   * @param network the Ethernet/radio network to route through
   */
  private void bindProcessToRadioNetwork(Network network) {
    if (connectivityManager == null) {
      return;
    }
    boolean ok;
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      ok = connectivityManager.bindProcessToNetwork(network);
    } else {
      ok = ConnectivityManager.setProcessDefaultNetwork(network);
    }
    logger.info("Pinned process default network to radio link (ok={}); RTP UDP sockets now "
        + "route via {} (iface {}). getBoundNetworkForProcess={}",
        ok, network, interfaceName(network), boundNetwork());
  }

  private void clearProcessNetworkBinding() {
    if (connectivityManager == null) {
      return;
    }
    Network bound = boundNetwork();
    if (bound == null) {
      return;
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      connectivityManager.bindProcessToNetwork(null);
    } else {
      ConnectivityManager.setProcessDefaultNetwork(null);
    }
    logger.info("Cleared process default network binding (was {}); restored system default",
        bound);
  }

  @Nullable
  private Network boundNetwork() {
    if (connectivityManager == null) {
      return null;
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      return connectivityManager.getBoundNetworkForProcess();
    }
    return ConnectivityManager.getProcessDefaultNetwork();
  }

  private void retryNow() {
    if (!active) {
      return;
    }
    logger.debug("Retrying camera stream");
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

  private void showStatus(String text) {
    if (statusView != null) {
      statusView.setText(text);
      statusView.setVisibility(View.VISIBLE);
    }
  }

  private void hideStatus() {
    if (statusView != null) {
      statusView.setVisibility(View.GONE);
    }
  }

  private String interfaceName(Network network) {
    if (connectivityManager == null) {
      return "?";
    }
    LinkProperties props = connectivityManager.getLinkProperties(network);
    return props != null ? props.getInterfaceName() : "?";
  }

  private void logNetwork(String prefix, Network network) {
    LinkProperties props =
        connectivityManager != null ? connectivityManager.getLinkProperties(network) : null;
    if (props != null) {
      logger.info("{}: {} iface={} addrs={}",
          prefix, network, props.getInterfaceName(), props.getLinkAddresses());
    } else {
      logger.info("{}: {}", prefix, network);
    }
  }

  /**
   * Reacts to playback readiness and errors: hides the overlay once frames flow, and on
   * any error shows the unavailable state and schedules an automatic retry. Also logs the
   * buffering/ready transitions and play-state changes to diagnose a frozen picture.
   */
  private final class PlayerListener implements Player.Listener {
    @Override
    public void onPlaybackStateChanged(int state) {
      logger.info("onPlaybackStateChanged -> {}", stateName(state));
      if (state == Player.STATE_READY) {
        hideStatus();
      } else if (state == Player.STATE_BUFFERING) {
        showStatus(getString(R.string.camera_connecting));
      }
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
      logger.info("onIsPlayingChanged -> {}", isPlaying);
    }

    @Override
    public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
      logger.info("onPlayWhenReadyChanged -> {} (reason {})", playWhenReady, reason);
    }

    @Override
    public void onPlaybackSuppressionReasonChanged(int reason) {
      logger.info("onPlaybackSuppressionReasonChanged -> {}", reason);
    }

    @Override
    public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition,
        @NonNull Player.PositionInfo newPosition, int reason) {
      logger.info("onPositionDiscontinuity reason={} {}ms -> {}ms",
          reason, oldPosition.positionMs, newPosition.positionMs);
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
      logger.warn("Camera stream error: {}", error.getErrorCodeName(), error);
      showStatus(getString(R.string.camera_unavailable));
      releasePlayer();
      scheduleRetry();
    }
  }

  /**
   * Decoder- and network-level diagnostics for the frozen-picture case: confirms first-frame
   * render, ongoing RTP byte arrival (bandwidth samples), whether the decoder is still being
   * fed (dropped frames), video size, and any media load errors.
   */
  private final class CameraAnalyticsListener implements AnalyticsListener {
    @Override
    public void onRenderedFirstFrame(@NonNull EventTime eventTime, @NonNull Object output,
        long renderTimeMs) {
      logger.info("analytics: first frame rendered");
    }

    @Override
    public void onDroppedVideoFrames(@NonNull EventTime eventTime, int droppedFrames,
        long elapsedMs) {
      logger.info("analytics: dropped {} video frames over {}ms (decoder IS being fed data)",
          droppedFrames, elapsedMs);
    }

    @Override
    public void onVideoSizeChanged(@NonNull EventTime eventTime, @NonNull VideoSize videoSize) {
      logger.info("analytics: video size {}x{}", videoSize.width, videoSize.height);
    }

    @Override
    public void onBandwidthEstimate(@NonNull EventTime eventTime, int totalLoadTimeMs,
        long totalBytesLoaded, long bitrateEstimate) {
      logger.info("analytics: bandwidth sample bytesLoaded={} over {}ms (~{} bps) "
          + "-> RTP data is still arriving", totalBytesLoaded, totalLoadTimeMs, bitrateEstimate);
    }

    @Override
    public void onLoadError(@NonNull EventTime eventTime, @NonNull LoadEventInfo loadEventInfo,
        @NonNull MediaLoadData mediaLoadData, @NonNull IOException error, boolean wasCanceled) {
      logger.warn("analytics: media load error (wasCanceled={})", wasCanceled, error);
    }
  }
}
