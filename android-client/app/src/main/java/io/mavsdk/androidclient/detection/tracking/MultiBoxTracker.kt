/* Copyright 2019 The TensorFlow Authors. All Rights Reserved.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
==============================================================================*/
package io.mavsdk.androidclient.detection.tracking

import android.content.Context
import android.graphics.*
import android.text.TextUtils
import android.util.Log
import android.util.Pair
import android.util.TypedValue
import io.mavsdk.androidclient.detection.environment.BorderedText
import io.mavsdk.androidclient.detection.environment.ImageUtils
import io.mavsdk.androidclient.detection.tflite.Classifier
import java.util.*

/** A tracker that handles non-max suppression and matches existing objects to new detections.  */
class MultiBoxTracker(context: Context) {
    val screenRects: MutableList<Pair<Float, RectF>> = LinkedList<Pair<Float, RectF>>()
//    private val logger: Logger = Logger()
    private val availableColors: Queue<Int> = LinkedList()
    private val trackedObjects: MutableList<TrackedRecognition> = LinkedList()
    private val boxPaint = Paint()
    /** Paint for compositing individual (opaque) masks into the shared mask layer. */
    private val maskSrcPaint = Paint()
    /** Paint that blits the combined mask layer onto the canvas once, at MASK_ALPHA. */
    private val maskLayerPaint = Paint()
    /** Reused full-canvas layer so overlapping masks composite once instead of stacking to opaque. */
    private var maskLayer: Bitmap? = null
    private val textSizePx: Float
    private val borderedText: BorderedText
    private var frameToCanvasMatrix: Matrix? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var sensorOrientation = 0
    @Synchronized
    fun setFrameConfiguration(
        width: Int, height: Int, sensorOrientation: Int
    ) {
        frameWidth = width
        frameHeight = height
        this.sensorOrientation = sensorOrientation
    }

    @Synchronized
    fun drawDebug(canvas: Canvas) {
        val textPaint = Paint()
        textPaint.color = Color.WHITE
        textPaint.textSize = 60.0f
        val boxPaint = Paint()
        boxPaint.color = Color.RED
        boxPaint.alpha = 200
        boxPaint.style = Paint.Style.STROKE
        for (detection in screenRects) {
            val rect: RectF = detection.second
            canvas.drawRect(rect, boxPaint)
            canvas.drawText("" + detection.first, rect.left, rect.top, textPaint)
            borderedText.drawText(canvas, rect.centerX(), rect.centerY(), "" + detection.first)
        }
    }

    @Synchronized
    fun trackResults(results: List<Classifier.Recognition>, timestamp: Long) {
        Log.d("BANANAPIE", "Processing ${results.size} results from $timestamp")
        processResults(results)
    }

    @Synchronized
    fun draw(canvas: Canvas) {
        val rotated = sensorOrientation % 180 == 90
        val multiplier =
            (canvas.height / (if (rotated) frameWidth else frameHeight).toFloat()).coerceAtMost(
                canvas.width / (if (rotated) frameHeight else frameWidth).toFloat()
            )
        frameToCanvasMatrix = ImageUtils.getTransformationMatrix(
            frameWidth,
            frameHeight,
            (multiplier * if (rotated) frameHeight else frameWidth).toInt(),
            (multiplier * if (rotated) frameWidth else frameHeight).toInt(),
            sensorOrientation,
            false
        )
        // 1) Composite all masks into one translucent layer (each drawn opaque, then the whole layer
        //    blitted once at MASK_ALPHA) so overlapping masks can never stack to opaque and hide the
        //    video feed beneath them.
        if (canvas.width > 0 && canvas.height > 0 && trackedObjects.any { it.maskBitmap != null }) {
            val layer = obtainMaskLayer(canvas.width, canvas.height)
            layer.eraseColor(Color.TRANSPARENT)
            val layerCanvas = Canvas(layer)
            for (recognition in trackedObjects) {
                val bmp = recognition.maskBitmap ?: continue
                val maskMatrix = Matrix()
                maskMatrix.postScale(frameWidth.toFloat() / bmp.width, frameHeight.toFloat() / bmp.height)
                maskMatrix.postConcat(frameToCanvasMatrix!!)
                layerCanvas.drawBitmap(bmp, maskMatrix, maskSrcPaint)
            }
            canvas.drawBitmap(layer, 0f, 0f, maskLayerPaint)
        }

        // 2) Draw bounding boxes + labels on top of the masks.
        for (recognition in trackedObjects) {
            val trackedPos = RectF(recognition.location)
            frameToCanvasMatrix!!.mapRect(trackedPos)
            boxPaint.color = recognition.color
            val cornerSize: Float = Math.min(trackedPos.width(), trackedPos.height()) / 8.0f
            canvas.drawRoundRect(trackedPos, cornerSize, cornerSize, boxPaint)
            val labelString = if (!TextUtils.isEmpty(recognition.title)) String.format(
                "%s %.2f",
                recognition.title,
                100 * recognition.detectionConfidence
            ) else String.format("%.2f", 100 * recognition.detectionConfidence)
            //            borderedText.drawText(canvas, trackedPos.left + cornerSize, trackedPos.top,
            // labelString);
            borderedText.drawText(
                canvas, trackedPos.left + cornerSize, trackedPos.top, "$labelString%", boxPaint
            )
        }
    }

    private fun processResults(results: List<Classifier.Recognition>) {
        val rectsToTrack: MutableList<Pair<Float, Classifier.Recognition>> =
            LinkedList<Pair<Float, Classifier.Recognition>>()
        screenRects.clear()
        val rgbFrameToScreen = Matrix(
            frameToCanvasMatrix
        )
        for (result in results) {
            val detectionFrameRect = RectF(result.getLocation())
            val detectionScreenRect = RectF()
            rgbFrameToScreen.mapRect(detectionScreenRect, detectionFrameRect)
            Log.d("BANANAPIE",
                "Result! Frame: " + result.getLocation()
                    .toString() + " mapped to screen:" + detectionScreenRect
            )
            screenRects.add(Pair<Float, RectF>(result.confidence, detectionScreenRect))
            if (detectionFrameRect.width() < MIN_SIZE || detectionFrameRect.height() < MIN_SIZE) {
                Log.d("BANANAPIE","Degenerate rectangle! $detectionFrameRect")
                continue
            }
            rectsToTrack.add(Pair<Float, Classifier.Recognition>(result.confidence, result))
        }
        trackedObjects.clear()
        if (rectsToTrack.isEmpty()) {
            Log.d("BANANAPIE","Nothing to track, aborting.")
            return
        }
        for (potential in rectsToTrack) {
            val rec = potential.second
            val trackedRecognition = TrackedRecognition()
            trackedRecognition.detectionConfidence = potential.first
            trackedRecognition.location = RectF(rec.getLocation())
            trackedRecognition.title = rec.title
            trackedRecognition.detectedClass = rec.detectedClass
            val color = CLASS_COLORS[rec.detectedClass % CLASS_COLORS.size]
            trackedRecognition.color = color
            trackedRecognition.maskBitmap = buildMaskBitmap(rec, color)
            trackedObjects.add(trackedRecognition)
            if (trackedObjects.size >= COLORS.size) {
                break
            }
        }
    }

    /**
     * Builds a semi-transparent, per-class-colored mask bitmap (ARGB_8888) at proto resolution from
     * the detection's binary mask. Returns null if the detection has no mask. The bitmap spans the
     * full model-input frame, so it is later scaled proto-grid -> frame -> canvas at draw time.
     */
    private fun buildMaskBitmap(rec: Classifier.Recognition, color: Int): Bitmap? {
        val mask = rec.mask ?: return null
        val w = rec.maskWidth
        val h = rec.maskHeight
        if (w <= 0 || h <= 0) return null
        // Opaque class color; the shared layer is blitted once at MASK_ALPHA, so opacity is applied
        // uniformly and overlapping masks do not compound.
        val fill = color or (0xFF shl 24)
        val pixels = IntArray(w * h)
        for (i in pixels.indices) {
            if (mask[i].toInt() != 0) pixels[i] = fill
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    /** Returns a reusable transparent ARGB_8888 layer sized to the canvas. */
    private fun obtainMaskLayer(width: Int, height: Int): Bitmap {
        val existing = maskLayer
        if (existing == null || existing.width != width || existing.height != height) {
            existing?.recycle()
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { maskLayer = it }
        }
        return existing
    }

    private class TrackedRecognition {
        var location: RectF? = null
        var detectionConfidence = 0f
        var color = 0
        var title: String? = null
        var detectedClass = 0
        /** Pre-colored, semi-transparent segmentation mask at proto resolution; null if none. */
        var maskBitmap: Bitmap? = null
    }

    companion object {
        private const val TEXT_SIZE_DIP = 18f
        private const val MIN_SIZE = 16.0f

        /** Alpha (0..255) for the semi-transparent filled segmentation masks. */
        private const val MASK_ALPHA = 100

        /**
         * Fixed per-class colors, indexed by detectedClass in coco.txt order:
         * 0=bike, 1=car, 2=driveway, 3=person, 4=road, 5=roof, 6=sidewalk, 7=yard.
         * Keeps masks and boxes consistent per class (e.g. cyan driveways, pink/magenta yards).
         */
        private val CLASS_COLORS = intArrayOf(
            Color.parseColor("#FFA500"),  // bike     (orange)
            Color.RED,                    // car
            Color.CYAN,                   // driveway
            Color.YELLOW,                 // person
            Color.BLUE,                   // road
            Color.parseColor("#8B4513"),  // roof     (brown)
            Color.GREEN,                  // sidewalk
            Color.MAGENTA                 // yard
        )
        private val COLORS = intArrayOf(
            Color.BLUE,
            Color.RED,
            Color.GREEN,
            Color.YELLOW,
            Color.CYAN,
            Color.MAGENTA,
            Color.WHITE,
            Color.parseColor("#55FF55"),
            Color.parseColor("#FFA500"),
            Color.parseColor("#FF8888"),
            Color.parseColor("#AAAAFF"),
            Color.parseColor("#FFFFAA"),
            Color.parseColor("#55AAAA"),
            Color.parseColor("#AA33AA"),
            Color.parseColor("#0D0068")
        )
    }

    init {
        for (color in COLORS) {
            availableColors.add(color)
        }
        boxPaint.color = Color.RED
        boxPaint.style = Paint.Style.STROKE
        boxPaint.strokeWidth = 10.0f
        boxPaint.strokeCap = Paint.Cap.ROUND
        boxPaint.strokeJoin = Paint.Join.ROUND
        boxPaint.strokeMiter = 100f
        // Masks are composited opaque into a shared layer, then the layer is blitted once at
        // MASK_ALPHA, so overlapping masks never stack toward opaque and black out the feed.
        maskSrcPaint.isAntiAlias = true
        maskSrcPaint.isFilterBitmap = true
        maskLayerPaint.alpha = MASK_ALPHA
        maskLayerPaint.isAntiAlias = true
        maskLayerPaint.isFilterBitmap = true
        textSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, TEXT_SIZE_DIP, context.resources.displayMetrics
        )
        borderedText = BorderedText(textSizePx)
    }
}