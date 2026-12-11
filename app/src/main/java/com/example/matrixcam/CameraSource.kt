package com.example.matrixcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.min

/**
 * Direct Camera2 grayscale source for the Matrix pipeline. Handles both
 * regular RGB cameras (YUV_420_888, Y plane only) and DEPTH16 time-of-flight
 * sensors (adaptive near/far normalization, near = bright), producing a
 * downsampled [SceneField] per frame: luminance plus an edge-proximity map
 * (3x3 blur, Sobel, threshold, chamfer distance transform).
 *
 * Depth detection reuses the permissive strategy from the depth-cam project:
 * listed DEPTH16 cameras, physical sub-cameras of logical ones, and hidden
 * numeric ids probed 0..79 (Huawei / newer One UI / OPPO hide ToF modules).
 */
class CameraSource(private val context: Context) {

    private companion object {
        const val AN_W = 160          // analysis grid width
        const val EDGE_T = 0.4f       // Sobel |gx|+|gy| edge threshold
        const val CAP_CELLS = 8       // prox falls to 0 this many cells out
        const val MIN_SPAN_MM = 150f  // depth: smallest normalization span
        const val RANGE_ALPHA = 0.25f // depth: near/far range smoothing
        // Tracing neighbors, 4-connected first so straight runs are
        // preferred over diagonals.
        val NBR_X = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
        val NBR_Y = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)
    }

    /**
     * One selectable camera. [depth] streams DEPTH16 instead of YUV;
     * [physicalId] routes to a sub-camera of a logical multi-camera;
     * [listed] is false for probed hidden ids.
     */
    data class Source(
        val cameraId: String,
        val physicalId: String? = null,
        val depth: Boolean = false,
        val facing: Int? = null,
        val listed: Boolean = true
    ) {
        val label: String
            get() = buildString {
                append(
                    when {
                        depth -> "DEPTH"
                        facing == CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                        facing == CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                        else -> "EXT"
                    }
                )
                append(" ID ").append(cameraId)
                physicalId?.let { append("/").append(it) }
                if (!listed) append(" (HIDDEN)")
            }
    }

    /** Invoked on the camera thread with each analyzed frame. */
    var onField: ((SceneField) -> Unit)? = null

    /** When true, each frame is also converted to a small color bitmap
     *  (display-oriented) and delivered via [onColorFrame] — the camera
     *  sublayer. Depth sources deliver their normalized grayscale. */
    @Volatile var wantFrames = false

    /** Invoked on the camera thread with the latest color frame. */
    var onColorFrame: ((android.graphics.Bitmap) -> Unit)? = null

    /** Invoked on the main thread when a [start] attempt fails — the caller
     *  can try the next source. Not invoked by [stop]. */
    var onUnavailable: (() -> Unit)? = null

    private val mainHandler = Handler(context.mainLooper)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    val isRunning: Boolean get() = device != null || opening

    @Volatile private var opening = false

    private val manager: CameraManager
        get() = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private fun characteristics(id: String): CameraCharacteristics? = try {
        manager.getCameraCharacteristics(id)
    } catch (_: Throwable) {
        null // unknown/forbidden id; OEMs throw various things here
    }

    private fun sizes(id: String, format: Int) =
        characteristics(id)?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(format)?.takeIf { it.isNotEmpty() }

    /**
     * Every camera this device offers, RGB first (back, then front, then
     * external), depth sources after them. Never throws; may be slow on
     * some OEM builds — call off the main thread.
     */
    fun findSources(): List<Source> {
        val listed = try {
            manager.cameraIdList.toList()
        } catch (_: Throwable) {
            emptyList()
        }

        val rgb = mutableListOf<Source>()
        for (id in listed) {
            if (sizes(id, ImageFormat.YUV_420_888) == null) continue
            rgb += Source(id, facing = characteristics(id)?.get(CameraCharacteristics.LENS_FACING))
        }
        rgb.sortBy {
            when (it.facing) {
                CameraCharacteristics.LENS_FACING_BACK -> 0
                CameraCharacteristics.LENS_FACING_FRONT -> 1
                else -> 2
            }
        }

        val depth = mutableListOf<Source>()
        val covered = mutableSetOf<String>()
        // Pass 1: publicly listed depth cameras.
        for (id in listed) {
            if (sizes(id, ImageFormat.DEPTH16) != null) {
                depth += Source(id, depth = true)
                covered += id
            }
        }
        // Pass 2: depth as a physical sub-camera of a listed logical camera.
        for (id in listed) {
            val physical = try {
                characteristics(id)?.physicalCameraIds ?: emptySet()
            } catch (_: Throwable) {
                emptySet()
            }
            for (pid in physical) {
                if (pid in covered || sizes(pid, ImageFormat.DEPTH16) == null) continue
                covered += pid
                depth += if (pid in listed) {
                    Source(pid, depth = true)
                } else {
                    Source(id, physicalId = pid, depth = true)
                }
            }
        }
        // Pass 3: hidden ids absent from the public list.
        for (n in 0..79) {
            val id = n.toString()
            if (id in listed || id in covered) continue
            if (sizes(id, ImageFormat.DEPTH16) != null) {
                depth += Source(id, depth = true, listed = false)
                covered += id
            }
        }
        return rgb + depth
    }

    private fun notifyUnavailable() {
        mainHandler.post { onUnavailable?.invoke() }
    }

    @SuppressLint("MissingPermission")
    fun start(source: Source) {
        if (isRunning) return
        opening = true
        val format = if (source.depth) ImageFormat.DEPTH16 else ImageFormat.YUV_420_888
        val all = sizes(source.physicalId ?: source.cameraId, format)
        val size = if (source.depth) {
            all?.maxByOrNull { it.width * it.height }
        } else {
            // Modest preview resolution: the analysis grid is tiny anyway.
            all?.minByOrNull { abs(it.width * it.height - 640 * 480) }
        }
        if (size == null) {
            opening = false
            notifyUnavailable()
            return
        }
        // Orientation correction: the raw buffer is displayed as-is, so the
        // analysis grid samples it pre-rotated (and mirrored for the front
        // camera) to match what the screen shows for THIS camera.
        val ch = characteristics(source.physicalId ?: source.cameraId)
        val sensor = ch?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val display = displayRotationDeg()
        if (ch?.get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
        ) {
            frameRot = (sensor + display) % 360
            mirror = true
        } else {
            frameRot = (sensor - display + 360) % 360
            mirror = false
        }
        rangeInit = false
        lumaInit = false
        smoothInit = false
        thread = HandlerThread("matrix-cam").also { it.start() }
        handler = Handler(thread!!.looper)
        reader = ImageReader.newInstance(size.width, size.height, format, 2).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    process(img, source.depth)
                } finally {
                    img.close()
                }
            }, handler)
        }
        try {
            manager.openCamera(source.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    opening = false
                    device = cam
                    createSession(cam, source.physicalId)
                }

                override fun onDisconnected(cam: CameraDevice) {
                    opening = false
                    cam.close()
                    device = null
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    opening = false
                    cam.close()
                    device = null
                    notifyUnavailable()
                }
            }, handler)
        } catch (_: Throwable) {
            opening = false
            stop()
            notifyUnavailable()
        }
    }

    private fun createSession(cam: CameraDevice, physicalId: String?) {
        val surface = reader?.surface ?: return
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                try {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    req.addTarget(surface)
                    s.setRepeatingRequest(req.build(), null, handler)
                } catch (_: Exception) {
                    notifyUnavailable()
                }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) = notifyUnavailable()
        }
        try {
            val output = OutputConfiguration(surface).apply {
                if (physicalId != null) setPhysicalCameraId(physicalId)
            }
            val executor = java.util.concurrent.Executor { r ->
                handler?.post(r) ?: r.run()
            }
            cam.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, listOf(output), executor, callback
                )
            )
        } catch (_: Throwable) {
            stop()
            notifyUnavailable()
        }
    }

    fun stop() {
        opening = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        thread?.quitSafely()
        thread = null
        handler = null
    }

    // ------------------------------------------------------------- analysis

    // Camera-thread scratch state; double-buffered fields so the renderer
    // never reads the one being written.
    private var fields: Array<SceneField>? = null
    private var flip = 0
    private var raw = FloatArray(0)
    private var blur = FloatArray(0)
    private var dist = IntArray(0)
    // Temporal stabilization: smoothed luma (kills sensor noise before the
    // Sobel pass), a slow edge accumulator, and a hysteresis (Schmitt
    // trigger) mask — an edge must persist ~3 frames to appear and be gone
    // ~3 frames to vanish, so the traced vectors don't flicker.
    private var lumaEma = FloatArray(0)
    private var edgeEma = FloatArray(0)
    private var edgeOn = BooleanArray(0)
    private var smoothInit = false
    private var visited = BooleanArray(0)

    // Buffer-to-screen correction for the current camera: rotate the frame
    // by frameRot degrees clockwise, then mirror horizontally if [mirror].
    private var frameRot = 0
    private var mirror = false

    @Suppress("DEPRECATION")
    private fun displayRotationDeg(): Int = try {
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.rotation
        }
        r * 90
    } catch (_: Exception) {
        0
    }

    // Depth normalization range, smoothed across frames.
    private var rangeMin = 0f
    private var rangeMax = 0f
    private var rangeInit = false

    // Luma contrast-stretch range, smoothed across frames: flat indoor
    // scenes sit in a narrow band of gray; stretching them over the full
    // range makes the code texture actually show the picture.
    private var lumaLo = 0f
    private var lumaHi = 1f
    private var lumaInit = false

    private fun process(img: Image, depth: Boolean) {
        // The analysis grid lives in DISPLAY orientation: swapped source
        // dimensions when the correction rotates by 90/270.
        val dispW = if (frameRot % 180 == 0) img.width else img.height
        val dispH = if (frameRot % 180 == 0) img.height else img.width
        val anW = AN_W
        val anH = (dispH * AN_W / dispW).coerceAtLeast(2)
        var fs = fields
        if (fs == null || fs[0].w != anW || fs[0].h != anH) {
            fs = arrayOf(SceneField(anW, anH), SceneField(anW, anH))
            fields = fs
            raw = FloatArray(anW * anH)
            blur = FloatArray(anW * anH)
            dist = IntArray(anW * anH)
            lumaEma = FloatArray(anW * anH)
            edgeEma = FloatArray(anW * anH)
            edgeOn = BooleanArray(anW * anH)
            visited = BooleanArray(anW * anH)
            smoothInit = false
        }
        if (depth) sampleDepth(img, anW, anH) else sampleLuma(img, anW, anH)
        val field = fs[flip]
        flip = flip xor 1
        analyze(field, anW, anH)
        if (wantFrames) {
            if (depth) grayFrame(anW, anH) else colorFrame(img)
        }
        onField?.invoke(field)
    }

    // Camera-sublayer scratch: half-resolution color frames in display
    // orientation, double-buffered.
    private var camPixels = IntArray(0)
    private val camBmps = arrayOfNulls<android.graphics.Bitmap>(2)
    private var camFlip = 0

    private fun deliverFrame(outW: Int, outH: Int) {
        var bmp = camBmps[camFlip]
        if (bmp == null || bmp.width != outW || bmp.height != outH) {
            bmp = android.graphics.Bitmap.createBitmap(
                outW, outH, android.graphics.Bitmap.Config.ARGB_8888
            )
            camBmps[camFlip] = bmp
        }
        camFlip = camFlip xor 1
        bmp.setPixels(camPixels, 0, outW, 0, 0, outW, outH)
        onColorFrame?.invoke(bmp)
    }

    /** Half-resolution YUV -> RGB with the frameRot/mirror correction. */
    private fun colorFrame(img: Image) {
        val yP = img.planes[0]
        val uP = img.planes[1]
        val vP = img.planes[2]
        val yBuf = yP.buffer
        val uBuf = uP.buffer
        val vBuf = vP.buffer
        val yRs = yP.rowStride
        val uRs = uP.rowStride
        val uPs = uP.pixelStride
        val vRs = vP.rowStride
        val vPs = vP.pixelStride
        val w = img.width
        val h = img.height
        val dispW = if (frameRot % 180 == 0) w else h
        val dispH = if (frameRot % 180 == 0) h else w
        val outW = dispW / 2
        val outH = dispH / 2
        if (camPixels.size != outW * outH) camPixels = IntArray(outW * outH)
        for (oy in 0 until outH) {
            val dy = oy * 2
            val out = oy * outW
            for (ox in 0 until outW) {
                var dx = ox * 2
                if (mirror) dx = dispW - 1 - dx
                val sx: Int
                val sy: Int
                when (frameRot) {
                    0 -> { sx = dx; sy = dy }
                    90 -> { sx = dy; sy = h - 1 - dx }
                    180 -> { sx = w - 1 - dx; sy = h - 1 - dy }
                    else -> { sx = w - 1 - dy; sy = dx }
                }
                val yv = yBuf.get(sy * yRs + sx).toInt() and 0xFF
                val uv = (uBuf.get((sy / 2) * uRs + (sx / 2) * uPs).toInt() and 0xFF) - 128
                val vv = (vBuf.get((sy / 2) * vRs + (sx / 2) * vPs).toInt() and 0xFF) - 128
                val r = (yv + (359 * vv shr 8)).coerceIn(0, 255)
                val g = (yv - (88 * uv + 183 * vv shr 8)).coerceIn(0, 255)
                val b = (yv + (454 * uv shr 8)).coerceIn(0, 255)
                camPixels[out + ox] =
                    (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        deliverFrame(outW, outH)
    }

    /** Depth sources have no color: the normalized near-bright grayscale
     *  from the analysis grid (already display-oriented). */
    private fun grayFrame(anW: Int, anH: Int) {
        if (camPixels.size != anW * anH) camPixels = IntArray(anW * anH)
        for (i in 0 until anW * anH) {
            val v = (raw[i] * 255f).toInt().coerceIn(0, 255)
            camPixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        deliverFrame(anW, anH)
    }

    /** Point-samples the Y plane onto the analysis grid, applying the
     *  frameRot/mirror display correction. */
    private fun sampleLuma(img: Image, anW: Int, anH: Int) {
        val plane = img.planes[0]
        val buf = plane.buffer
        val rs = plane.rowStride
        val w = img.width
        val h = img.height
        val dispW = if (frameRot % 180 == 0) w else h
        val dispH = if (frameRot % 180 == 0) h else w
        for (ay in 0 until anH) {
            val dy = ay * dispH / anH
            val out = ay * anW
            for (ax in 0 until anW) {
                var dx = ax * dispW / anW
                if (mirror) dx = dispW - 1 - dx
                val sx: Int
                val sy: Int
                when (frameRot) {
                    0 -> { sx = dx; sy = dy }
                    90 -> { sx = dy; sy = h - 1 - dx }
                    180 -> { sx = w - 1 - dx; sy = h - 1 - dy }
                    else -> { sx = w - 1 - dy; sy = dx }
                }
                raw[out + ax] = (buf.get(sy * rs + sx).toInt() and 0xFF) / 255f
            }
        }
    }

    /** Normalizes DEPTH16 onto the grid: near = bright, no reading = dark. */
    private fun sampleDepth(img: Image, anW: Int, anH: Int) {
        val plane = img.planes[0]
        val buf = plane.buffer.asShortBuffer()
        val rowShorts = plane.rowStride / 2
        val w = img.width
        val h = img.height
        var lo = Int.MAX_VALUE
        var hi = 0
        for (ay in 0 until anH) {
            val base = (ay * h / anH) * rowShorts
            for (ax in 0 until anW) {
                val mm = buf.get(base + ax * w / anW).toInt() and 0x1FFF
                if (mm > 0) {
                    if (mm < lo) lo = mm
                    if (mm > hi) hi = mm
                }
            }
        }
        if (hi > 0) {
            if (!rangeInit) {
                rangeMin = lo.toFloat()
                rangeMax = hi.toFloat()
                rangeInit = true
            } else {
                rangeMin += RANGE_ALPHA * (lo - rangeMin)
                rangeMax += RANGE_ALPHA * (hi - rangeMax)
            }
        }
        val near = rangeMin
        val span = kotlin.math.max(rangeMax - rangeMin, MIN_SPAN_MM)
        val dispW = if (frameRot % 180 == 0) w else h
        val dispH = if (frameRot % 180 == 0) h else w
        for (ay in 0 until anH) {
            val dy = ay * dispH / anH
            val out = ay * anW
            for (ax in 0 until anW) {
                var dx = ax * dispW / anW
                if (mirror) dx = dispW - 1 - dx
                val sx: Int
                val sy: Int
                when (frameRot) {
                    0 -> { sx = dx; sy = dy }
                    90 -> { sx = dy; sy = h - 1 - dx }
                    180 -> { sx = w - 1 - dx; sy = h - 1 - dy }
                    else -> { sx = w - 1 - dy; sy = dx }
                }
                val mm = buf.get(sy * rowShorts + sx).toInt() and 0x1FFF
                raw[out + ax] = if (mm == 0) {
                    0f
                } else {
                    (1f - (mm - near) / span).coerceIn(0f, 1f)
                }
            }
        }
    }

    /** Contrast stretch -> 3x3 blur -> Sobel + emboss -> threshold -> 3-4
     *  chamfer distance -> proximity. */
    private fun analyze(field: SceneField, w: Int, h: Int) {
        var lo = 1f
        var hi = 0f
        for (i in 0 until w * h) {
            val v = raw[i]
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        if (hi > lo) {
            if (!lumaInit) {
                lumaLo = lo
                lumaHi = hi
                lumaInit = true
            } else {
                lumaLo += RANGE_ALPHA * (lo - lumaLo)
                lumaHi += RANGE_ALPHA * (hi - lumaHi)
            }
        }
        val span = kotlin.math.max(lumaHi - lumaLo, 0.05f)
        for (i in 0 until w * h) {
            raw[i] = ((raw[i] - lumaLo) / span).coerceIn(0f, 1f)
        }
        // Temporal smoothing: sensor noise averages out over a few frames
        // before any edge math sees the image.
        if (!smoothInit) {
            smoothInit = true
            System.arraycopy(raw, 0, lumaEma, 0, w * h)
            java.util.Arrays.fill(edgeEma, 0f)
            java.util.Arrays.fill(edgeOn, false)
        } else {
            for (i in 0 until w * h) {
                lumaEma[i] += 0.4f * (raw[i] - lumaEma[i])
            }
        }
        System.arraycopy(lumaEma, 0, field.luma, 0, w * h)
        for (y in 0 until h) {
            val y0 = (y - 1).coerceAtLeast(0) * w
            val y1 = y * w
            val y2 = (y + 1).coerceAtMost(h - 1) * w
            for (x in 0 until w) {
                val x0 = (x - 1).coerceAtLeast(0)
                val x2 = (x + 1).coerceAtMost(w - 1)
                blur[y1 + x] = (
                    lumaEma[y0 + x0] + lumaEma[y0 + x] + lumaEma[y0 + x2] +
                        lumaEma[y1 + x0] + lumaEma[y1 + x] + lumaEma[y1 + x2] +
                        lumaEma[y2 + x0] + lumaEma[y2 + x] + lumaEma[y2 + x2]
                    ) / 9f
            }
        }
        val cap = CAP_CELLS * 3
        for (y in 0 until h) {
            val y0 = (y - 1).coerceAtLeast(0) * w
            val y1 = y * w
            val y2 = (y + 1).coerceAtMost(h - 1) * w
            for (x in 0 until w) {
                val x0 = (x - 1).coerceAtLeast(0)
                val x2 = (x + 1).coerceAtMost(w - 1)
                val gx = (blur[y0 + x2] + 2f * blur[y1 + x2] + blur[y2 + x2]) -
                    (blur[y0 + x0] + 2f * blur[y1 + x0] + blur[y2 + x0])
                val gy = (blur[y2 + x0] + 2f * blur[y2 + x] + blur[y2 + x2]) -
                    (blur[y0 + x0] + 2f * blur[y0 + x] + blur[y0 + x2])
                val isEdge = abs(gx) + abs(gy) > EDGE_T
                // Slow accumulator + hysteresis: an edge appears only after
                // ~3 consistent frames and stays until ~3 frames of absence.
                edgeEma[y1 + x] =
                    edgeEma[y1 + x] * 0.7f + (if (isEdge) 0.3f else 0f)
                val on = if (edgeOn[y1 + x]) {
                    edgeEma[y1 + x] > 0.35f
                } else {
                    edgeEma[y1 + x] > 0.6f
                }
                edgeOn[y1 + x] = on
                dist[y1 + x] = if (on) 0 else cap
                // Emboss: diagonal relief (light from the top-left); flat
                // areas sit at 0.5, lines deviate toward 0 or 1.
                field.emboss[y1 + x] =
                    (0.5f + (blur[y0 + x0] - blur[y2 + x2]) * 2f).coerceIn(0f, 1f)
            }
        }
        // Forward chamfer pass.
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                var d = dist[i]
                if (d > 0) {
                    if (x > 0) d = min(d, dist[i - 1] + 3)
                    if (y > 0) {
                        d = min(d, dist[i - w] + 3)
                        if (x > 0) d = min(d, dist[i - w - 1] + 4)
                        if (x < w - 1) d = min(d, dist[i - w + 1] + 4)
                    }
                    dist[i] = d
                }
            }
        }
        // Backward chamfer pass.
        for (y in h - 1 downTo 0) {
            for (x in w - 1 downTo 0) {
                val i = y * w + x
                var d = dist[i]
                if (d > 0) {
                    if (x < w - 1) d = min(d, dist[i + 1] + 3)
                    if (y < h - 1) {
                        d = min(d, dist[i + w] + 3)
                        if (x < w - 1) d = min(d, dist[i + w + 1] + 4)
                        if (x > 0) d = min(d, dist[i + w - 1] + 4)
                    }
                    dist[i] = d
                }
            }
        }
        for (i in 0 until w * h) {
            field.prox[i] = 1f - min(dist[i], cap).toFloat() / cap
        }
        tracePaths(field, w, h)
    }

    /**
     * Links the stable edge cells into polylines ("vectors") for VECTOR
     * mode: from every unvisited stable cell, greedily walk 8-connected
     * stable neighbors in both directions. Short specks are dropped;
     * path count and length are capped to bound the per-frame cost.
     */
    private fun tracePaths(field: SceneField, w: Int, h: Int) {
        java.util.Arrays.fill(visited, false)
        val paths = ArrayList<FloatArray>()

        fun stable(i: Int) = edgeOn[i]

        fun walk(from: Int, out: MutableList<Int>) {
            var cx = from % w
            var cy = from / w
            var steps = 0
            while (steps++ < 400) {
                var next = -1
                for (d in 0 until 8) {
                    val nx = cx + NBR_X[d]
                    val ny = cy + NBR_Y[d]
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val ni = ny * w + nx
                    if (!visited[ni] && stable(ni)) {
                        next = ni
                        break
                    }
                }
                if (next < 0) return
                visited[next] = true
                out.add(next)
                cx = next % w
                cy = next / w
            }
        }

        for (i in 0 until w * h) {
            if (paths.size >= 60) break
            if (visited[i] || !stable(i)) continue
            visited[i] = true
            val fwd = ArrayList<Int>(64)
            val back = ArrayList<Int>(64)
            walk(i, fwd)
            walk(i, back)
            val m = back.size + 1 + fwd.size
            if (m < 6) continue // noise speck, not a contour
            val pts = FloatArray(m * 2)
            var o = 0
            for (k in back.indices.reversed()) {
                pts[o++] = (back[k] % w) + 0.5f
                pts[o++] = (back[k] / w) + 0.5f
            }
            pts[o++] = (i % w) + 0.5f
            pts[o++] = (i / w) + 0.5f
            for (k in fwd.indices) {
                pts[o++] = (fwd[k] % w) + 0.5f
                pts[o++] = (fwd[k] / w) + 0.5f
            }
            paths.add(pts)
        }
        field.paths = paths
    }
}
