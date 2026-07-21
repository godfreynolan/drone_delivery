package io.mavsdk.androidclient.detection.tflite;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.os.Build;
import android.util.Log;

import io.mavsdk.androidclient.detection.environment.Utils;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;
import org.tensorflow.lite.gpu.GpuDelegate;
import org.tensorflow.lite.gpu.GpuDelegateFactory;
import org.tensorflow.lite.nnapi.NnApiDelegate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Vector;

/**
 * TFLite detector for an anchor-free YOLO11 / YOLOv8 segmentation model (float32), used here for
 * DETECTION ONLY (the mask coefficients are ignored).
 *
 * Expected output tensor shape: [1, 4 + numClass + 32, numAnchors] (channels-first, the Ultralytics
 * segmentation default). For 640x640 with 8 classes this is [1, 44, 8400]: 4 box coords + 8 class
 * scores + 32 mask coefficients. There is NO objectness channel: each anchor column is
 * [cx, cy, w, h, class0..class7, mask0..mask31] with box coords normalized to 0..1. The 32 mask
 * coefficients are read into the buffer but not used.
 */
public class Yolo11Classifier implements Classifier {

    private static final String TAG = "Yolo11Classifier";

    /** Wall-clock time of the last throttled debug log in recognizeImage(), to keep Logcat readable. */
    private long lastDebugLogMs = 0;

    /**
     * Initializes a native TensorFlow session for classifying images.
     *
     * @param assetManager  The asset manager to be used to load assets.
     * @param modelFilename The filepath of the model GraphDef protocol buffer.
     * @param labelFilename The filepath of label file for classes.
     * @param isQuantized   Boolean representing model is quantized or not
     */
    public static Yolo11Classifier create(
            final AssetManager assetManager,
            final String modelFilename,
            final String labelFilename,
            final boolean isQuantized,
            final int inputSize)
            throws IOException {
        final Yolo11Classifier d = new Yolo11Classifier();

        InputStream labelsInput = assetManager.open(labelFilename);
        BufferedReader br = new BufferedReader(new InputStreamReader(labelsInput));
        String line;
        while ((line = br.readLine()) != null) {
            d.labels.add(line);
        }
        br.close();

        try {
            Interpreter.Options options = (new Interpreter.Options());
            options.setNumThreads(NUM_THREADS);
            if (isNNAPI) {
                d.nnapiDelegate = null;
                // Initialize interpreter with NNAPI delegate for Android Pie or above
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    d.nnapiDelegate = new NnApiDelegate();
                    options.addDelegate(d.nnapiDelegate);
                    options.setNumThreads(NUM_THREADS);
                    options.setUseNNAPI(true);
                }
            }
            if (isGPU) {
                GpuDelegate.Options gpu_options = new GpuDelegate.Options();
                gpu_options.setPrecisionLossAllowed(true); // It seems that the default is true
                gpu_options.setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED);
                d.gpuDelegate = new GpuDelegate(gpu_options);
                options.addDelegate(d.gpuDelegate);
            }
            d.tfliteModel = Utils.loadModelFile(assetManager, modelFilename);
            d.tfLite = new Interpreter(d.tfliteModel, options);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        d.isModelQuantized = isQuantized;
        // Pre-allocate buffers.
        int numBytesPerChannel;
        if (isQuantized) {
            numBytesPerChannel = 1; // Quantized
        } else {
            numBytesPerChannel = 4; // Floating point
        }
        d.INPUT_SIZE = inputSize;
        d.imgData = ByteBuffer.allocateDirect(1 * d.INPUT_SIZE * d.INPUT_SIZE * 3 * numBytesPerChannel);
        d.imgData.order(ByteOrder.nativeOrder());
        d.intValues = new int[d.INPUT_SIZE * d.INPUT_SIZE];

        if (d.isModelQuantized) {
            Tensor inpten = d.tfLite.getInputTensor(0);
            d.inp_scale = inpten.quantizationParams().getScale();
            d.inp_zero_point = inpten.quantizationParams().getZeroPoint();
            Tensor oupten = d.tfLite.getOutputTensor(0);
            d.oup_scale = oupten.quantizationParams().getScale();
            d.oup_zero_point = oupten.quantizationParams().getZeroPoint();
        }

        // Hardcoded class count (bike, car, driveway, person, road, roof, sidewalk, yard).
        // Reading it from the output tensor is unreliable.
        int numClass = 8;
        d.numClass = numClass;

        // Channels-first YOLO11 segmentation layout [1, 4+numClass+32, numAnchors] = [1, 44, 8400]:
        // 4 box coords + numClass class scores + 32 mask coefficients (mask coeffs ignored here).
        int channels = numClass + 4 + NUM_MASK_COEFFS;
        int[] shape = d.tfLite.getOutputTensor(0).shape();
        if (shape.length != 3 || shape[1] != channels) {
            Log.w(TAG, "Unexpected output shape " + java.util.Arrays.toString(shape)
                    + "; expected [1," + channels + ",N] (channels-first YOLO11)");
        }
        d.output_box = shape[shape.length - 1]; // numAnchors, e.g. 8400 for 640x640
        Log.i(TAG, "create: initialized inputSize=" + d.INPUT_SIZE
                + " isQuantized=" + isQuantized
                + " labels=" + d.labels.size()
                + " outputShape=" + java.util.Arrays.toString(shape)
                + " anchors=" + d.output_box
                + " numClass=" + numClass
                + " objThresh=" + d.getObjThresh());

        d.outData = ByteBuffer.allocateDirect(d.output_box * channels * numBytesPerChannel);
        d.outData.order(ByteOrder.nativeOrder());

        // Second output: YOLO11-seg prototype masks, channels-last NHWC [1, H, W, C]
        // (confirmed on-device as [1, 160, 160, 32]). Used to decode per-detection masks.
        int[] protoShape = d.tfLite.getOutputTensor(1).shape();
        d.protoH = protoShape[1];
        d.protoW = protoShape[2];
        d.protoC = protoShape[3];
        Log.i(TAG, "create: proto(seg) tensor shape=" + java.util.Arrays.toString(protoShape));
        d.protoData = ByteBuffer.allocateDirect(d.protoH * d.protoW * d.protoC * numBytesPerChannel);
        d.protoData.order(ByteOrder.nativeOrder());
        return d;
    }

    public int getInputSize() {
        return INPUT_SIZE;
    }

    /** Prototype-mask grid width (e.g. 160); used by landing-zone analysis. */
    public int getProtoWidth() {
        return protoW;
    }

    /** Prototype-mask grid height (e.g. 160); used by landing-zone analysis. */
    public int getProtoHeight() {
        return protoH;
    }

    @Override
    public void enableStatLogging(final boolean logStats) {
    }

    @Override
    public String getStatString() {
        return "";
    }

    @Override
    public void close() {
        tfLite.close();
        tfLite = null;
        if (gpuDelegate != null) {
            gpuDelegate.close();
            gpuDelegate = null;
        }
        if (nnapiDelegate != null) {
            nnapiDelegate.close();
            nnapiDelegate = null;
        }
        tfliteModel = null;
    }

    public void setNumThreads(int num_threads) {
        tfliteOptions.setNumThreads(num_threads);
        recreateInterpreter();
    }

    private void recreateInterpreter() {
        if (tfLite != null) {
            tfLite.close();
            tfLite = new Interpreter(tfliteModel, tfliteOptions);
        }
    }

    public void useGpu() {
        if (gpuDelegate == null) {
            gpuDelegate = new GpuDelegate();
            tfliteOptions.addDelegate(gpuDelegate);
            recreateInterpreter();
        }
    }

    public void useCPU() {
        recreateInterpreter();
    }

    public void useNNAPI() {
        nnapiDelegate = new NnApiDelegate();
        tfliteOptions.addDelegate(nnapiDelegate);
        recreateInterpreter();
    }

    @Override
    public float getObjThresh() {
        return 0.5f;
    }

    // Float model
    private final float IMAGE_MEAN = 0;

    private final float IMAGE_STD = 255.0f;

    //config yolo
    private int INPUT_SIZE = -1;

    private int output_box;

    // Number of threads in the java app
    private static final int NUM_THREADS = 1;

    /** Mask-coefficient channels in the YOLO11-seg output; read into the buffer but ignored (detection only). */
    private static final int NUM_MASK_COEFFS = 32;
    private static boolean isNNAPI = false;
    private static boolean isGPU = false;

    private boolean isModelQuantized;

    /** holds a gpu delegate */
    GpuDelegate gpuDelegate = null;
    /** holds an nnapi delegate */
    NnApiDelegate nnapiDelegate = null;

    /** The loaded TensorFlow Lite model. */
    private MappedByteBuffer tfliteModel;

    /** Options for configuring the Interpreter. */
    private final Interpreter.Options tfliteOptions = new Interpreter.Options();

    // Pre-allocated buffers.
    private Vector<String> labels = new Vector<String>();
    private int[] intValues;

    private ByteBuffer imgData;
    private ByteBuffer outData;

    /** Second output buffer: YOLO11-seg prototype masks, NHWC [1, protoH, protoW, protoC]. */
    private ByteBuffer protoData;
    private int protoH;
    private int protoW;
    private int protoC;

    private Interpreter tfLite;
    private float inp_scale;
    private int inp_zero_point;
    private float oup_scale;
    private int oup_zero_point;
    private int numClass;

    private Yolo11Classifier() {
    }

    //non maximum suppression
    protected ArrayList<Recognition> nms(ArrayList<Recognition> list) {
        ArrayList<Recognition> nmsList = new ArrayList<Recognition>();

        for (int k = 0; k < labels.size(); k++) {
            //1.find max confidence per class
            PriorityQueue<Recognition> pq =
                    new PriorityQueue<Recognition>(
                            50,
                            new Comparator<Recognition>() {
                                @Override
                                public int compare(final Recognition lhs, final Recognition rhs) {
                                    // Intentionally reversed to put high confidence at the head of the queue.
                                    return Float.compare(rhs.getConfidence(), lhs.getConfidence());
                                }
                            });

            for (int i = 0; i < list.size(); ++i) {
                if (list.get(i).getDetectedClass() == k) {
                    pq.add(list.get(i));
                }
            }

            //2.do non maximum suppression
            while (pq.size() > 0) {
                //insert detection with max confidence
                Recognition[] a = new Recognition[pq.size()];
                Recognition[] detections = pq.toArray(a);
                Recognition max = detections[0];
                nmsList.add(max);
                pq.clear();

                for (int j = 1; j < detections.length; j++) {
                    Recognition detection = detections[j];
                    RectF b = detection.getLocation();
                    if (box_iou(max.getLocation(), b) < mNmsThresh) {
                        pq.add(detection);
                    }
                }
            }
        }
        return nmsList;
    }

    protected float mNmsThresh = 0.6f;

    protected float box_iou(RectF a, RectF b) {
        return box_intersection(a, b) / box_union(a, b);
    }

    protected float box_intersection(RectF a, RectF b) {
        float w = overlap((a.left + a.right) / 2, a.right - a.left,
                (b.left + b.right) / 2, b.right - b.left);
        float h = overlap((a.top + a.bottom) / 2, a.bottom - a.top,
                (b.top + b.bottom) / 2, b.bottom - b.top);
        if (w < 0 || h < 0) return 0;
        float area = w * h;
        return area;
    }

    protected float box_union(RectF a, RectF b) {
        float i = box_intersection(a, b);
        float u = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - i;
        return u;
    }

    protected float overlap(float x1, float w1, float x2, float w2) {
        float l1 = x1 - w1 / 2;
        float l2 = x2 - w2 / 2;
        float left = l1 > l2 ? l1 : l2;
        float r1 = x1 + w1 / 2;
        float r2 = x2 + w2 / 2;
        float right = r1 < r2 ? r1 : r2;
        return right - left;
    }

    protected static final int BATCH_SIZE = 1;
    protected static final int PIXEL_SIZE = 3;

    /**
     * Writes Image data into a {@code ByteBuffer}.
     */
    protected ByteBuffer convertBitmapToByteBuffer(Bitmap bitmap) {
        bitmap.getPixels(intValues, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());

        imgData.rewind();
        for (int i = 0; i < INPUT_SIZE; ++i) {
            for (int j = 0; j < INPUT_SIZE; ++j) {
                int pixelValue = intValues[i * INPUT_SIZE + j];
                if (isModelQuantized) {
                    // Quantized model
                    imgData.put((byte) ((((pixelValue >> 16) & 0xFF) - IMAGE_MEAN) / IMAGE_STD / inp_scale + inp_zero_point));
                    imgData.put((byte) ((((pixelValue >> 8) & 0xFF) - IMAGE_MEAN) / IMAGE_STD / inp_scale + inp_zero_point));
                    imgData.put((byte) (((pixelValue & 0xFF) - IMAGE_MEAN) / IMAGE_STD / inp_scale + inp_zero_point));
                } else { // Float model
                    imgData.putFloat((((pixelValue >> 16) & 0xFF) - IMAGE_MEAN) / IMAGE_STD);
                    imgData.putFloat((((pixelValue >> 8) & 0xFF) - IMAGE_MEAN) / IMAGE_STD);
                    imgData.putFloat(((pixelValue & 0xFF) - IMAGE_MEAN) / IMAGE_STD);
                }
            }
        }
        return imgData;
    }

    public ArrayList<Recognition> recognizeImage(Bitmap bitmap) {
        convertBitmapToByteBuffer(bitmap);

        Map<Integer, Object> outputMap = new HashMap<>();
        outData.rewind();
        outputMap.put(0, outData);
        // Second output: YOLO11-seg prototype masks (NHWC). Needed for mask decoding below.
        protoData.rewind();
        outputMap.put(1, protoData);

        Object[] inputArray = {imgData};
        tfLite.runForMultipleInputsOutputs(inputArray, outputMap);

        ByteBuffer byteBuffer = (ByteBuffer) outputMap.get(0);
        byteBuffer.rewind();

        ArrayList<Recognition> detections = new ArrayList<Recognition>();

        // Throttle the verbose per-frame logs below to at most ~1/sec so Logcat stays readable.
        final boolean debugLog = (System.currentTimeMillis() - lastDebugLogMs) > 1000;

        // Output is channels-first [1, 4+numClass+32, numAnchors]; read the full buffer into a flat
        // array. Box + class channels (0..11) are used; the 32 mask channels (12..43) are ignored.
        final int channels = numClass + 4 + NUM_MASK_COEFFS;
        final int n = output_box;
        float[] arr = new float[n * channels];
        float rawMin = Float.POSITIVE_INFINITY;
        float rawMax = Float.NEGATIVE_INFINITY;
        for (int idx = 0; idx < arr.length; ++idx) {
            if (isModelQuantized) {
                arr[idx] = oup_scale * (((int) byteBuffer.get() & 0xFF) - oup_zero_point);
            } else {
                arr[idx] = byteBuffer.getFloat();
            }
            if (arr[idx] < rawMin) rawMin = arr[idx];
            if (arr[idx] > rawMax) rawMax = arr[idx];
        }

        // Highest class score across ALL anchors (regardless of threshold), for confidence visibility.
        float globalMaxClassScore = 0;
        int globalMaxClass = -1;

        for (int a = 0; a < n; ++a) {
            // Box: cx, cy, w, h normalized 0..1 -> input-size pixels.
            final float cx = arr[a];
            final float cy = arr[n + a];
            final float bw = arr[2 * n + a];
            final float bh = arr[3 * n + a];

            // YOLO11 has no separate objectness channel: confidence == best class score.
            int detectedClass = -1;
            float maxClass = 0;
            for (int c = 0; c < numClass; ++c) {
                final float score = arr[(4 + c) * n + a];
                if (score > maxClass) {
                    maxClass = score;
                    detectedClass = c;
                }
            }

            if (maxClass > globalMaxClassScore) {
                globalMaxClassScore = maxClass;
                globalMaxClass = detectedClass;
            }

            if (detectedClass >= 0 && maxClass > getObjThresh()) {
                final float xPos = cx * getInputSize();
                final float yPos = cy * getInputSize();
                final float w = bw * getInputSize();
                final float h = bh * getInputSize();

                final RectF rect =
                        new RectF(
                                Math.max(0, xPos - w / 2),
                                Math.max(0, yPos - h / 2),
                                Math.min(bitmap.getWidth() - 1, xPos + w / 2),
                                Math.min(bitmap.getHeight() - 1, yPos + h / 2));
                final Recognition recognition =
                        new Recognition("" + a, labels.get(detectedClass), maxClass, rect, detectedClass);
                // Capture the 32 mask coefficients (channels 12..43) for seg-mask decoding after NMS.
                final float[] coeffs = new float[protoC];
                for (int c = 0; c < protoC; ++c) {
                    coeffs[c] = arr[(4 + numClass + c) * n + a];
                }
                recognition.setMaskCoeffs(coeffs);
                detections.add(recognition);
            }
        }

        ArrayList<Recognition> nmsList = nms(detections);

        // Decode a segmentation mask for each surviving detection from the prototype masks.
        decodeMasks(nmsList, (ByteBuffer) outputMap.get(1));

        if (debugLog) {
            lastDebugLogMs = System.currentTimeMillis();
            // Raw output sample: first anchor's box (cx,cy,w,h) + each class score.
            StringBuilder firstAnchor = new StringBuilder();
            firstAnchor.append("cx=").append(arr[0])
                    .append(" cy=").append(arr[n])
                    .append(" w=").append(arr[2 * n])
                    .append(" h=").append(arr[3 * n]);
            for (int c = 0; c < numClass; ++c) {
                firstAnchor.append(" class").append(c).append('=').append(arr[(4 + c) * n]);
            }
            Log.d(TAG, "recognizeImage: rawOutput min=" + rawMin + " max=" + rawMax
                    + " | firstAnchor[" + firstAnchor + "]");
            Log.d(TAG, "recognizeImage: maxConfidence=" + globalMaxClassScore
                    + " (class=" + globalMaxClass + ") objThresh=" + getObjThresh()
                    + " | passedThreshold=" + detections.size()
                    + " afterNMS=" + nmsList.size());
        }

        return nmsList;
    }

    private static float sigmoid(float x) {
        return (float) (1.0 / (1.0 + Math.exp(-x)));
    }

    /**
     * Decodes a YOLO11-seg binary mask for each surviving detection. The prototype tensor is
     * channels-last NHWC [protoH, protoW, protoC]; for each detection the final mask is
     * {@code mask(y,x) = sigmoid(sum_c coeff[c] * proto(y,x,c))}, thresholded at 0.5 and cropped to
     * the detection's bounding box. The result is stored on the {@link Recognition} as a row-major
     * byte[] (1 = inside, 0 = outside) at proto resolution.
     */
    private void decodeMasks(ArrayList<Recognition> recognitions, ByteBuffer protoBuffer) {
        if (recognitions.isEmpty()) {
            return;
        }
        // Read the prototype tensor once into a flat float array (NHWC: (y*protoW + x)*protoC + c).
        protoBuffer.rewind();
        final float[] proto = new float[protoH * protoW * protoC];
        for (int idx = 0; idx < proto.length; ++idx) {
            if (isModelQuantized) {
                proto[idx] = oup_scale * (((int) protoBuffer.get() & 0xFF) - oup_zero_point);
            } else {
                proto[idx] = protoBuffer.getFloat();
            }
        }
        for (Recognition r : recognitions) {
            decodeMask(r, proto);
        }
    }

    private void decodeMask(Recognition r, float[] proto) {
        final float[] coeffs = r.getMaskCoeffs();
        if (coeffs == null) {
            return;
        }
        final byte[] mask = new byte[protoW * protoH];
        // Box is in input-size pixels; scale to the proto grid (e.g. 640 -> 160).
        final RectF box = r.getLocation();
        final float sx = (float) protoW / INPUT_SIZE;
        final float sy = (float) protoH / INPUT_SIZE;
        final int x0 = Math.max(0, (int) Math.floor(box.left * sx));
        final int y0 = Math.max(0, (int) Math.floor(box.top * sy));
        final int x1 = Math.min(protoW - 1, (int) Math.ceil(box.right * sx));
        final int y1 = Math.min(protoH - 1, (int) Math.ceil(box.bottom * sy));
        for (int y = y0; y <= y1; ++y) {
            for (int x = x0; x <= x1; ++x) {
                final int base = (y * protoW + x) * protoC;
                float s = 0f;
                for (int c = 0; c < protoC; ++c) {
                    s += coeffs[c] * proto[base + c];
                }
                if (sigmoid(s) >= 0.5f) {
                    mask[y * protoW + x] = (byte) 1;
                }
            }
        }
        r.setMask(mask, protoW, protoH);
    }
}
