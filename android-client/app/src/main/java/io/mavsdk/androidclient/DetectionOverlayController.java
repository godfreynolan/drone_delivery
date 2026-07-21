package io.mavsdk.androidclient;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.TextureView;
import android.view.View;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.ui.PlayerView;
import io.mavsdk.androidclient.detection.customview.OverlayView;
import io.mavsdk.androidclient.detection.environment.Utils;
import io.mavsdk.androidclient.detection.tflite.Classifier;
import io.mavsdk.androidclient.detection.tflite.Yolo11Classifier;
import io.mavsdk.androidclient.detection.tracking.MultiBoxTracker;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drives the ported YOLO11-seg detector over the ExoPlayer video and renders the boxes/masks on an
 * {@link OverlayView}, replacing the source sample's {@code ClassifierPipeline} frame source.
 *
 * <p>The original pipeline received decoded frames pushed from its camera SDK (an {@code onFrame}
 * callback); we have no such callback, so instead we <b>pull</b> frames from the video's
 * {@link TextureView} with {@link TextureView#getBitmap(int, int)}. Everything downstream is the
 * vendored detection code unchanged: {@link Yolo11Classifier#recognizeImage} and
 * {@link MultiBoxTracker}.
 *
 * <p><b>Rate.</b> Matching the original, this uses a drop-if-busy gate rather than a fixed rate: a
 * poll every {@value #POLL_INTERVAL_MS} ms grabs a frame only when the previous inference has
 * finished (see {@link #processing}), so effective throughput self-limits to the model's speed and
 * frames never queue. Inference runs on a single background thread; grabbing the bitmap and drawing
 * stay on the main thread.
 *
 * <p><b>Coordinates.</b> {@code getBitmap(640, 640)} captures the whole video surface, so detection
 * boxes (in 640-space) map straight onto the overlay via {@link Utils#getTransformationMatrix}, and
 * the tracker's frame is configured to the overlay size so its own frame&rarr;canvas transform is
 * an identity. The overlay sits directly over the {@link PlayerView}, so boxes align with the feed
 * (letterbox bars from {@code resize_mode="fit"} are captured too but never yield detections).
 *
 * <p>Lives entirely in the isolated {@code :camera} process (see {@link CameraActivity}), so the
 * ~12&nbsp;MB model load and inference never touch the MAVLink link.
 */
@OptIn(markerClass = UnstableApi.class)
final class DetectionOverlayController {
  private static final Logger logger = LoggerFactory.getLogger(DetectionOverlayController.class);

  private static final int INPUT_SIZE = 640;
  private static final String MODEL_FILE = "model.tflite";
  private static final String LABELS_FILE = "coco.txt";
  private static final boolean IS_QUANTIZED = false;
  /** Only draw detections at or above this confidence (matches the source sample's 0.5 gate). */
  private static final float MIN_CONFIDENCE = 0.5f;
  /** How often to attempt a frame; the drop-if-busy gate makes the effective rate model-bound. */
  private static final long POLL_INTERVAL_MS = 100L;

  private final Context appContext;
  private final PlayerView playerView;
  private final OverlayView overlayView;
  private final MultiBoxTracker tracker;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable pollRunnable = this::poll;
  private final AtomicBoolean processing = new AtomicBoolean(false);
  private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
    Thread thread = new Thread(runnable, "detection-inference");
    thread.setDaemon(true);
    return thread;
  });

  private volatile Yolo11Classifier classifier;
  private boolean active;

  DetectionOverlayController(Context context, PlayerView playerView, OverlayView overlayView) {
    this.appContext = context.getApplicationContext();
    this.playerView = playerView;
    this.overlayView = overlayView;
    this.tracker = new MultiBoxTracker(this.appContext);
    overlayView.addCallback(canvas -> {
      if (canvas != null) {
        tracker.draw(canvas);
      }
    });
  }

  /** Loads the model (off the main thread) and starts the frame pump; safe to call from onStart. */
  void start() {
    if (active) {
      return;
    }
    active = true;
    executor.execute(this::initClassifier);
    handler.post(pollRunnable);
  }

  /** Stops the pump and releases the model; safe to call from onStop. */
  void stop() {
    active = false;
    handler.removeCallbacks(pollRunnable);
    executor.execute(() -> {
      Yolo11Classifier detector = classifier;
      classifier = null;
      if (detector != null) {
        detector.close();
      }
    });
  }

  private void initClassifier() {
    try {
      classifier = Yolo11Classifier.create(
          appContext.getAssets(), MODEL_FILE, LABELS_FILE, IS_QUANTIZED, INPUT_SIZE);
      logger.info("Detection classifier loaded (input={}, model={})", INPUT_SIZE, MODEL_FILE);
    } catch (Exception error) {
      logger.error("Detection classifier init failed; overlay will stay empty", error);
    }
  }

  private void poll() {
    if (!active) {
      return;
    }
    handler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
    if (classifier == null) {
      return;
    }
    TextureView textureView = textureView();
    if (textureView == null || !textureView.isAvailable()) {
      return;
    }
    // Claim the in-flight slot before the (non-trivial) readback so a backed-up model just skips.
    if (!processing.compareAndSet(false, true)) {
      return;
    }
    Bitmap frame = textureView.getBitmap(INPUT_SIZE, INPUT_SIZE);
    if (frame == null) {
      processing.set(false);
      return;
    }
    executor.execute(() -> {
      try {
        runInference(frame);
      } finally {
        processing.set(false);
      }
    });
  }

  private void runInference(Bitmap frame) {
    Yolo11Classifier detector = classifier;
    if (detector == null) {
      return;
    }
    List<Classifier.Recognition> recognitions = detector.recognizeImage(frame);
    handler.post(() -> publish(recognitions));
  }

  private void publish(List<Classifier.Recognition> recognitions) {
    int width = overlayView.getWidth();
    int height = overlayView.getHeight();
    if (width <= 0 || height <= 0) {
      return;
    }
    Matrix inputToOverlay = Utils.getTransformationMatrix(INPUT_SIZE, INPUT_SIZE, width, height, 0,
        false);
    List<Classifier.Recognition> mapped = new ArrayList<>();
    for (Classifier.Recognition recognition : recognitions) {
      Float confidence = recognition.getConfidence();
      if (confidence == null || confidence < MIN_CONFIDENCE) {
        continue;
      }
      RectF location = recognition.getLocation();
      inputToOverlay.mapRect(location);
      recognition.setLocation(location);
      mapped.add(recognition);
    }
    tracker.setFrameConfiguration(width, height, 0);
    tracker.trackResults(mapped, System.currentTimeMillis());
    overlayView.postInvalidate();
  }

  private TextureView textureView() {
    View surface = playerView.getVideoSurfaceView();
    return surface instanceof TextureView ? (TextureView) surface : null;
  }
}
