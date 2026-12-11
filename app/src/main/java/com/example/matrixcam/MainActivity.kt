package com.example.matrixcam

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

/**
 * Matrix camera: the world seen as digital rain. Camera frames are edge-
 * detected and the screen is filled with falling code — glyphs shrink near
 * scene edges so the contours read through the rain (see [MatrixRenderer]).
 * Photo capture, video recording and a gallery shortcut save to
 * DCIM/MATRIXCAM.
 *
 * Controls (same conventions as the depth-cam project): on-screen icon
 * buttons; Volume Up takes a photo (double press rotates the view manually
 * and pins it for the session), Volume Down starts/stops recording. The
 * view auto-rotates by gravity until a manual rotation is made. The color
 * button cycles the code color (long press or a long display press opens
 * the color list); the small switch button cycles through every camera,
 * including a depth camera when the device has one — a long press on it
 * cycles the encoding mode instead (edges / brightness / negatives /
 * emboss, see [CodeMode]).
 */
class MainActivity : ComponentActivity(), SensorEventListener {

    private lateinit var root: FrameLayout
    private lateinit var matrixView: MatrixView
    private lateinit var statusText: TextView
    private lateinit var buttonBar: LinearLayout
    private lateinit var colorButton: IconButton
    private lateinit var camButton: IconButton
    private lateinit var photoButton: IconButton
    private lateinit var recordButton: IconButton
    private lateinit var switchButton: IconButton
    private lateinit var galleryButton: Button

    private val camera by lazy { CameraSource(this) }
    private val renderer = MatrixRenderer()
    private val recorder by lazy { MatrixRecorder(this) }
    private val prefs by lazy { getSharedPreferences("matrixcam", MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var colorIdx = 0
    private var modeIdx = 0
    private var camMode = MatrixRenderer.CAM_OFF
    private lateinit var brightnessSlider: BrightnessSlider

    // Cameras detected on this device; camIdx is the one currently open (or
    // being opened). consecutiveFails guards the auto-advance on failure.
    private var camSources: List<CameraSource.Source>? = null
    private var camIdx = 0
    private var detecting = false
    private var consecutiveFails = 0

    // The source currently feeding frames; the status text hides when the
    // first frame of the active source arrives.
    @Volatile private var frameSeen = false

    // View rotation: gravity-driven until the user rotates manually (double
    // Volume Up), which pins manual control until the app is restarted.
    private var rotDeg = 0
    private var manualRotation = false

    // Volume Up click counting: 1 = photo, 2 = manual rotate.
    private var volUpCount = 0
    private val volUpSettle = Runnable {
        when {
            volUpCount == 1 -> takePhoto()
            volUpCount >= 2 -> manualRotate()
        }
        volUpCount = 0
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) startCamera()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildViews()
        setContentView(root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        colorIdx = prefs.getInt("color", 0).coerceIn(0, MatrixColors.SCHEMES.size - 1)
        applyColor()
        modeIdx = prefs.getInt("mode", 0).coerceIn(0, CodeMode.entries.size - 1)
        renderer.setMode(CodeMode.entries[modeIdx])
        camMode = prefs.getInt("cam_mode", 0).coerceIn(0, MatrixRenderer.CAM_MIL_NEG)
        camera.onColorFrame = { renderer.cameraFrame = it }
        val brightness = prefs.getFloat("cam_brightness", 1f)
        renderer.cameraBrightness = brightness
        brightnessSlider.value = (brightness - 0.25f) / 1.75f
        applyCamMode()

        renderer.onFrame = {
            matrixView.frame = renderer.latestBitmap
            if (frameSeen && statusText.visibility == View.VISIBLE) {
                statusText.visibility = View.GONE
            }
        }
        camera.onField = { field ->
            renderer.field = field
            if (!frameSeen) {
                frameSeen = true
                consecutiveFails = 0
            }
        }
        camera.onUnavailable = fail@{
            // This source failed to deliver; move on to the next one.
            if (!camera.isRunning) {
                val sources = camSources ?: return@fail
                consecutiveFails++
                if (consecutiveFails >= max(sources.size, 1)) {
                    statusText.text = if (sources.isEmpty()) {
                        "NO CAMERA ON THIS DEVICE"
                    } else {
                        "NO USABLE CAMERA"
                    }
                    statusText.visibility = View.VISIBLE
                } else {
                    camIdx = (camIdx + 1) % sources.size
                    startSource()
                }
            }
        }

        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filterNot {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        if (needed.isEmpty()) startCamera() else permissionLauncher.launch(needed.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        renderer.start()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        }
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        if (recorder.isRecording) toggleRecording()
        camera.stop()
        renderer.stop()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------ gravity rotation

    override fun onSensorChanged(event: SensorEvent) {
        if (manualRotation) return
        val ax = event.values[0]
        val ay = event.values[1]
        // Ignore near-flat poses: no meaningful screen-plane gravity.
        if (max(abs(ax), abs(ay)) < 4f) return
        // The activity is landscape-locked; content upright at rotation 0
        // means world-up along device +X. The device turned clockwise by 90
        // puts up along +Y, compensated by drawing at 270, and so on.
        val target = if (abs(ax) >= abs(ay)) {
            if (ax >= 0) 0 else 180
        } else {
            if (ay >= 0) 270 else 90
        }
        if (target != rotDeg) applyRotation(target)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun applyRotation(deg: Int) {
        // Rotation drives the button bar, the rain fall direction and the
        // orientation baked into saved photos/videos. The camera mapping
        // itself is fixed: the sensor turns with the screen, so the world
        // stays upright without any drawn rotation.
        rotDeg = ((deg % 360) + 360) % 360
        renderer.setRotation(rotDeg)
        positionBar()
        positionSlider()
    }

    /**
     * Rotates the WHOLE button bar with the interface and moves it to the
     * edge that is physically "down" for the viewer: bottom at 0°, left at
     * 90°, top at 180°, right at 270°. Rotating the bar as one unit keeps
     * the icons upright and their order natural.
     */
    private fun positionBar() {
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        if (w == 0f || h == 0f || buttonBar.height == 0) {
            root.post { positionBar() }
            return
        }
        val inset = buttonBar.height / 2f + 12f * resources.displayMetrics.density
        buttonBar.rotation = rotDeg.toFloat()
        when (rotDeg) {
            0 -> {
                buttonBar.translationX = 0f
                buttonBar.translationY = h / 2f - inset
            }
            90 -> {
                buttonBar.translationX = -(w / 2f - inset)
                buttonBar.translationY = 0f
            }
            180 -> {
                buttonBar.translationX = 0f
                buttonBar.translationY = -(h / 2f - inset)
            }
            else -> {
                buttonBar.translationX = w / 2f - inset
                buttonBar.translationY = 0f
            }
        }
    }

    /**
     * Places the brightness slider along the edge that is physically "up"
     * for the viewer (opposite of the button bar), inset by 10% of the
     * physical screen height, sized to 80% of the physical screen width.
     */
    private fun positionSlider() {
        if (!::brightnessSlider.isInitialized) return
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        if (w == 0f || h == 0f) {
            root.post { positionSlider() }
            return
        }
        val physW = if (rotDeg % 180 == 0) w else h
        val physH = if (rotDeg % 180 == 0) h else w
        val lp = brightnessSlider.layoutParams
        val targetW = (physW * 0.8f).toInt()
        if (lp.width != targetW) {
            lp.width = targetW
            brightnessSlider.layoutParams = lp
        }
        brightnessSlider.rotation = rotDeg.toFloat()
        val inset = physH * 0.10f + lp.height / 2f
        when (rotDeg) {
            0 -> {
                brightnessSlider.translationX = 0f
                brightnessSlider.translationY = -(h / 2f - inset)
            }
            90 -> { // physical top is the right screen edge
                brightnessSlider.translationX = w / 2f - inset
                brightnessSlider.translationY = 0f
            }
            180 -> {
                brightnessSlider.translationX = 0f
                brightnessSlider.translationY = h / 2f - inset
            }
            else -> { // physical top is the left screen edge
                brightnessSlider.translationX = -(w / 2f - inset)
                brightnessSlider.translationY = 0f
            }
        }
    }

    private fun manualRotate() {
        manualRotation = true // gravity rotation stays off until app restart
        applyRotation(rotDeg + 90)
    }

    // ------------------------------------------------------------ volume keys

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.repeatCount == 0) {
                    volUpCount++
                    mainHandler.removeCallbacks(volUpSettle)
                    mainHandler.postDelayed(volUpSettle, 350L)
                }
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> return true
            KeyEvent.KEYCODE_BACK -> {
                if (colorGallery != null) {
                    closeColorGallery()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> true
        KeyEvent.KEYCODE_VOLUME_DOWN -> {
            toggleRecording()
            true
        }
        else -> super.onKeyUp(keyCode, event)
    }

    // ---------------------------------------------------------------- views

    private fun buildViews() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        matrixView = MatrixView(this)
        root.addView(
            matrixView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        statusText = TextView(this).apply {
            text = "STARTING CAMERA..."
            setTextColor(Color.rgb(150, 150, 150))
            typeface = Typeface.MONOSPACE
            textSize = 18f
            gravity = Gravity.CENTER
        }
        root.addView(
            statusText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val dp = resources.displayMetrics.density

        // Camera brightness control: 80% of the (physical) screen width,
        // 10% below the physical screen top — positionSlider() rotates and
        // places it like the button bar. Visible only while the camera
        // sublayer is on.
        brightnessSlider = BrightnessSlider(
            this,
            onChange = { v -> renderer.cameraBrightness = 0.25f + v * 1.75f },
            onRelease = { v ->
                prefs.edit().putFloat("cam_brightness", 0.25f + v * 1.75f).apply()
            }
        )
        val dm = resources.displayMetrics
        root.addView(
            brightnessSlider,
            FrameLayout.LayoutParams(
                (dm.widthPixels * 0.8f).toInt(), (36 * dp).toInt(), Gravity.CENTER
            )
        )
        brightnessSlider.visibility = View.GONE

        buttonBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val bar = buttonBar
        colorButton = IconButton(
            this, IconButton.KIND_COLOR, onLongClick = { openColorGallery() }
        ) { cycleColor() }
        // Camera-sublayer mode button sits directly over the color button.
        camButton = IconButton(this, IconButton.KIND_CAM) { cycleCamMode() }
        val colorStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        colorStack.addView(
            camButton,
            LinearLayout.LayoutParams((64 * dp).toInt(), (26 * dp).toInt()).apply {
                bottomMargin = (4 * dp).toInt()
            }
        )
        colorStack.addView(
            colorButton,
            LinearLayout.LayoutParams((64 * dp).toInt(), (44 * dp).toInt())
        )
        bar.addView(
            colorStack,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = (6 * dp).toInt()
                rightMargin = (6 * dp).toInt()
            }
        )
        photoButton = IconButton(this, IconButton.KIND_PHOTO) { takePhoto() }
        recordButton = IconButton(this, IconButton.KIND_RECORD) { toggleRecording() }
        for (b in listOf(photoButton, recordButton)) {
            bar.addView(
                b,
                LinearLayout.LayoutParams((64 * dp).toInt(), (44 * dp).toInt()).apply {
                    leftMargin = (6 * dp).toInt()
                    rightMargin = (6 * dp).toInt()
                }
            )
        }
        // The camera switch is deliberately small: a square icon-only button.
        // Short press cycles cameras, long press cycles the encoding mode.
        switchButton = IconButton(
            this, IconButton.KIND_SWITCH, onLongClick = { switchMode() }
        ) { switchCamera() }
        bar.addView(
            switchButton,
            LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt()).apply {
                leftMargin = (6 * dp).toInt()
                rightMargin = (6 * dp).toInt()
            }
        )
        galleryButton = Button(this).apply {
            text = "GALLERY"
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(160, 40, 40, 40))
            setOnClickListener { openGallery() }
        }
        bar.addView(
            galleryButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (44 * dp).toInt()
            ).apply {
                leftMargin = (6 * dp).toInt()
                rightMargin = (6 * dp).toInt()
            }
        )
        // Centered in the root; positionBar() rotates and translates it to
        // the edge that is "down" in the current orientation.
        root.addView(
            bar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        root.clipChildren = false
        colorButton.scheme = MatrixColors.SCHEMES[colorIdx]

        setupGestures()
        root.post {
            positionBar()
            positionSlider()
        }
    }

    /** Long display press (on empty screen area) opens the color list. */
    private fun setupGestures() {
        var downX = 0f
        var downY = 0f
        val slop = 24f * resources.displayMetrics.density
        val longOpen = Runnable { openColorGallery() }
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    mainHandler.postDelayed(longOpen, 800L)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                        mainHandler.removeCallbacks(longOpen)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    mainHandler.removeCallbacks(longOpen)
                }
            }
            true
        }
    }

    // --------------------------------------------------------------- camera

    private fun startCamera() {
        if (camera.isRunning || detecting) return
        val sources = camSources
        if (sources == null) {
            detecting = true
            statusText.text = "SEARCHING FOR CAMERAS..."
            statusText.visibility = View.VISIBLE
            // Characteristics queries (incl. the hidden-id probe) can be
            // slow on some OEM builds; detect off the main thread.
            thread {
                val found = camera.findSources()
                runOnUiThread {
                    detecting = false
                    camSources = found
                    camIdx = prefs.getInt("camera", 0)
                        .coerceIn(0, max(found.size - 1, 0))
                    startSource()
                }
            }
        } else {
            startSource()
        }
    }

    /** Opens the current source, or reports that there is none. */
    private fun startSource() {
        if (camera.isRunning) return
        val sources = camSources ?: return
        val src = sources.getOrNull(camIdx)
        if (src == null) {
            statusText.text = "NO CAMERA ON THIS DEVICE"
            statusText.visibility = View.VISIBLE
            return
        }
        frameSeen = false
        statusText.text = "STARTING ${src.label}..."
        statusText.visibility = View.VISIBLE
        camera.start(src)
    }

    /** Small switch button: cycles cameras one by one (depth included). */
    private fun switchCamera() {
        val sources = camSources ?: return
        if (sources.size < 2) {
            Toast.makeText(this, "Only one camera", Toast.LENGTH_SHORT).show()
            return
        }
        camera.stop()
        consecutiveFails = 0
        camIdx = (camIdx + 1) % sources.size
        prefs.edit().putInt("camera", camIdx).apply()
        Toast.makeText(this, sources[camIdx].label, Toast.LENGTH_SHORT).show()
        startSource()
    }

    private val camModeNames = listOf("CAMERA OFF", "CAMERA", "MILITARY", "MILITARY NEG")

    /** Cycles the camera sublayer feed: off -> true color -> high-contrast
     *  "military" display in the scheme's color -> its negative. */
    private fun cycleCamMode() {
        camMode = (camMode + 1) % camModeNames.size
        applyCamMode()
        prefs.edit().putInt("cam_mode", camMode).apply()
        Toast.makeText(this, camModeNames[camMode], Toast.LENGTH_SHORT).show()
    }

    private fun applyCamMode() {
        renderer.cameraMode = camMode
        camera.wantFrames = camMode != MatrixRenderer.CAM_OFF
        if (::camButton.isInitialized) {
            camButton.active = camMode != MatrixRenderer.CAM_OFF
        }
        if (::brightnessSlider.isInitialized) {
            brightnessSlider.visibility =
                if (camMode != MatrixRenderer.CAM_OFF) View.VISIBLE else View.GONE
            positionSlider()
        }
    }

    /** Long press on the switch button: cycles the encoding mode — what
     *  drives glyph sizes (edges, brightness, their negatives, emboss). */
    private fun switchMode() {
        modeIdx = (modeIdx + 1) % CodeMode.entries.size
        renderer.setMode(CodeMode.entries[modeIdx])
        prefs.edit().putInt("mode", modeIdx).apply()
        Toast.makeText(this, CodeMode.entries[modeIdx].label, Toast.LENGTH_SHORT).show()
    }

    // -------------------------------------------------------------- actions

    private fun cycleColor() {
        colorIdx = (colorIdx + 1) % MatrixColors.SCHEMES.size
        applyColor()
        prefs.edit().putInt("color", colorIdx).apply()
        Toast.makeText(this, MatrixColors.SCHEMES[colorIdx].name, Toast.LENGTH_SHORT).show()
    }

    private fun applyColor() {
        renderer.setColor(colorIdx)
        if (::colorButton.isInitialized) {
            colorButton.scheme = MatrixColors.SCHEMES[colorIdx]
        }
    }

    // ------------------------------------------------------- color gallery

    private var colorGallery: View? = null

    /**
     * Fullscreen scrim with the list of code colors (name over a trail-like
     * gradient strip); tapping a row selects it, tapping the scrim closes
     * the list. The panel is rotated to the current view rotation so it
     * reads upright.
     */
    private fun openColorGallery() {
        if (colorGallery != null) return
        val dp = resources.displayMetrics.density
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
        }
        for (i in MatrixColors.SCHEMES.indices) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
                if (i == colorIdx) setBackgroundColor(Color.argb(255, 70, 70, 70))
                setOnClickListener { selectColor(i) }
            }
            row.addView(
                TextView(this).apply {
                    text = MatrixColors.SCHEMES[i].name
                    setTextColor(Color.WHITE)
                    typeface = Typeface.MONOSPACE
                    textSize = 13f
                }
            )
            row.addView(
                ColorStrip(this, MatrixColors.SCHEMES[i]),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (22 * dp).toInt()
                ).apply { topMargin = (4 * dp).toInt() }
            )
            rows.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val panel = ScrollView(this).apply {
            addView(rows)
            setBackgroundColor(Color.argb(235, 25, 25, 25))
            isClickable = true // keep panel taps from reaching the scrim
            rotation = rotDeg.toFloat()
        }
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener { closeColorGallery() }
            addView(
                panel,
                FrameLayout.LayoutParams(
                    (300 * dp).toInt(), (330 * dp).toInt(), Gravity.CENTER
                )
            )
        }
        root.addView(
            scrim,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        colorGallery = scrim
    }

    private fun selectColor(idx: Int) {
        colorIdx = idx
        applyColor()
        prefs.edit().putInt("color", idx).apply()
        closeColorGallery()
        Toast.makeText(this, MatrixColors.SCHEMES[idx].name, Toast.LENGTH_SHORT).show()
    }

    private fun closeColorGallery() {
        colorGallery?.let { root.removeView(it) }
        colorGallery = null
    }

    // ------------------------------------------------------- photo + video

    /** The composed rain FILL_CENTER on black, content rotated by
     *  [contentRot] degrees so saved media comes out world-upright. */
    private fun composeFrame(canvas: Canvas, w: Float, h: Float, contentRot: Int) {
        canvas.drawColor(MatrixColors.SCHEMES[colorIdx].bg)
        val bmp = renderer.latestBitmap ?: return
        val effW = if (contentRot % 180 == 0) w else h
        val effH = if (contentRot % 180 == 0) h else w
        val fill = max(effW / bmp.width, effH / bmp.height)
        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.rotate(contentRot.toFloat())
        canvas.scale(fill, fill)
        canvas.drawBitmap(
            bmp, null,
            RectF(-bmp.width / 2f, -bmp.height / 2f, bmp.width / 2f, bmp.height / 2f),
            null
        )
        canvas.restore()
    }

    /** The content rotation that makes saved media upright for the pose the
     *  capture was taken in (the raw frame counter-rotates vs the world). */
    private fun captureRotation(): Int = (360 - rotDeg) % 360

    private fun takePhoto() {
        if (renderer.latestBitmap == null) {
            Toast.makeText(this, "No frame yet", Toast.LENGTH_SHORT).show()
            return
        }
        val rot = captureRotation()
        val baseW = if (matrixView.width > 0) matrixView.width else 1280
        val baseH = if (matrixView.height > 0) matrixView.height else 720
        val w = if (rot % 180 == 0) baseW else baseH
        val h = if (rot % 180 == 0) baseH else baseW
        val shot = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        synchronized(renderer.frameLock) {
            composeFrame(Canvas(shot), w.toFloat(), h.toFloat(), rot)
        }
        thread { savePhoto(shot) }
    }

    private fun savePhoto(bitmap: Bitmap) {
        val name = "MATRIXCAM_" + java.text.SimpleDateFormat(
            "yyyyMMdd_HHmmss", java.util.Locale.US
        ).format(java.util.Date()) + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/MATRIXCAM")
        }
        val ok = try {
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri != null && contentResolver.openOutputStream(uri)?.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            } != null
        } catch (_: Exception) {
            false
        } finally {
            bitmap.recycle()
        }
        runOnUiThread {
            Toast.makeText(
                this, if (ok) "Photo saved: $name" else "Photo failed", Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun toggleRecording() {
        if (recorder.isRecording) {
            val saved = recorder.stop()
            recordButton.recording = false
            Toast.makeText(
                this,
                if (saved != null) "Video saved: $saved" else "Recording failed",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val withAudio = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            // Frames are stored unrotated; the container orientation hint
            // (captured at start) makes players show the video upright.
            recorder.frameLock = renderer.frameLock
            val ok = recorder.start(1920, 1080, 8_000_000, withAudio, captureRotation()) { canvas ->
                composeFrame(canvas, 1920f, 1080f, 0)
            }
            if (ok) {
                recordButton.recording = true
            } else {
                Toast.makeText(this, "Recording failed to start", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Opens the default gallery application. */
    private fun openGallery() {
        try {
            startActivity(
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY)
            )
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                )
            } catch (_: Exception) {
                Toast.makeText(this, "No gallery app found", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/**
 * Fullscreen Matrix display: draws the latest composed rain frame
 * FILL_CENTER. No drawn rotation — the rain renderer already aims the fall
 * direction and glyph orientation at the physical "down".
 */
class MatrixView(context: Context) : View(context) {

    var frame: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    private val dst = RectF()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val bmp = frame ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return
        val fill = max(w / bmp.width, h / bmp.height)
        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.scale(fill, fill)
        dst.set(-bmp.width / 2f, -bmp.height / 2f, bmp.width / 2f, bmp.height / 2f)
        canvas.drawBitmap(bmp, null, dst, null)
        canvas.restore()
    }
}

/**
 * Icon buttons: color (trail-gradient swatch of the current code color),
 * photo (camera glyph), record (red circle; red square while recording) and
 * switch (circular flip arrows).
 */
class IconButton(
    context: Context,
    private val kind: Int,
    private val onLongClick: (() -> Unit)? = null,
    private val onClick: () -> Unit
) : View(context) {

    companion object {
        const val KIND_COLOR = 0
        const val KIND_PHOTO = 1
        const val KIND_RECORD = 2
        const val KIND_SWITCH = 3
        const val KIND_CAM = 4
    }

    /** Toggle state for KIND_CAM: filled glyph when the layer is on. */
    var active = false
        set(value) {
            field = value
            invalidate()
        }

    var scheme: MatrixColors.Scheme? = null
        set(value) {
            field = value
            gradient = null
            invalidate()
        }

    var recording = false
        set(value) {
            field = value
            invalidate()
        }

    private var gradient: Shader? = null
    private val dp get() = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(160, 40, 40, 40)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
    }
    private val rect = RectF()
    private val path = Path()

    init {
        setOnClickListener { onClick() }
        onLongClick?.let { handler ->
            setOnLongClickListener {
                handler()
                true
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 8f * dp, 8f * dp, bg)
        val cx = w / 2f
        val cy = h / 2f
        when (kind) {
            KIND_COLOR -> {
                val s = scheme ?: return
                if (gradient == null) {
                    // Chain-trail gradient: head over body fading into the
                    // scheme's background.
                    gradient = LinearGradient(
                        8f * dp, 0f, w - 8f * dp, 0f,
                        intArrayOf(s.head, MatrixColors.mix(s.body, s.bg, 0.35f), s.bg),
                        null, Shader.TileMode.CLAMP
                    )
                }
                fill.shader = gradient
                rect.set(8f * dp, cy - 10f * dp, w - 8f * dp, cy + 10f * dp)
                canvas.drawRoundRect(rect, 4f * dp, 4f * dp, fill)
                fill.shader = null
            }
            KIND_PHOTO -> {
                stroke.strokeWidth = 2f * dp
                // Camera body with a top viewfinder bump and a lens.
                rect.set(cx - 14f * dp, cy - 8f * dp, cx + 14f * dp, cy + 10f * dp)
                canvas.drawRoundRect(rect, 3f * dp, 3f * dp, stroke)
                rect.set(cx - 5f * dp, cy - 12f * dp, cx + 5f * dp, cy - 8f * dp)
                canvas.drawRect(rect, stroke)
                canvas.drawCircle(cx, cy + 1f * dp, 5f * dp, stroke)
            }
            KIND_RECORD -> {
                fill.color = Color.RED
                if (recording) {
                    rect.set(cx - 8f * dp, cy - 8f * dp, cx + 8f * dp, cy + 8f * dp)
                    canvas.drawRect(rect, fill) // stop square
                } else {
                    canvas.drawCircle(cx, cy, 9f * dp, fill) // record circle
                }
            }
            KIND_CAM -> {
                // Video-camera glyph: body + side lens; filled when active.
                stroke.strokeWidth = 2f * dp
                fill.color = Color.WHITE
                val p = if (active) fill else stroke
                rect.set(cx - 12f * dp, cy - 6f * dp, cx + 2f * dp, cy + 6f * dp)
                canvas.drawRoundRect(rect, 2f * dp, 2f * dp, p)
                path.reset()
                path.moveTo(cx + 4f * dp, cy)
                path.lineTo(cx + 11f * dp, cy - 5f * dp)
                path.lineTo(cx + 11f * dp, cy + 5f * dp)
                path.close()
                canvas.drawPath(path, p)
            }
            KIND_SWITCH -> {
                stroke.strokeWidth = 2f * dp
                val r = 9f * dp
                // Two opposing arcs with arrowheads: the flip-camera glyph.
                rect.set(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(rect, -160f, 140f, false, stroke)
                canvas.drawArc(rect, 20f, 140f, false, stroke)
                fill.color = Color.WHITE
                arrowHead(canvas, cx + r * 0.94f, cy - r * 0.34f, down = true)
                arrowHead(canvas, cx - r * 0.94f, cy + r * 0.34f, down = false)
            }
        }
    }

    private fun arrowHead(canvas: Canvas, x: Float, y: Float, down: Boolean) {
        val s = 4f * dp * if (down) 1f else -1f
        path.reset()
        path.moveTo(x - s, y)
        path.lineTo(x + s, y)
        path.lineTo(x, y + s)
        path.close()
        canvas.drawPath(path, fill)
    }
}

/** Minimal horizontal slider for the camera-feed brightness: dark rounded
 *  panel, thin track, white knob. Reports 0..1 via [onChange]. */
class BrightnessSlider(
    context: Context,
    private val onChange: (Float) -> Unit,
    private val onRelease: (Float) -> Unit = {}
) : View(context) {

    var value = 0.43f // 0..1; the default maps to brightness 1.0
        set(v) {
            field = v.coerceIn(0f, 1f)
            invalidate()
        }

    private val dp get() = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 40, 40, 40)
    }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 120, 120, 120)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 8f * dp, 8f * dp, bg)
        val pad = 14f * dp
        val cy = h / 2f
        rect.set(pad, cy - 2f * dp, w - pad, cy + 2f * dp)
        canvas.drawRoundRect(rect, 2f * dp, 2f * dp, track)
        val x = pad + (w - 2f * pad) * value
        rect.set(pad, cy - 2f * dp, x, cy + 2f * dp)
        canvas.drawRoundRect(rect, 2f * dp, 2f * dp, fill)
        canvas.drawCircle(x, cy, 8f * dp, fill)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val pad = 14f * dp
                value = (event.x - pad) / (width - 2f * pad)
                onChange(value)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onRelease(value)
        }
        return true
    }
}

/** Horizontal strip rendering a chain-trail gradient for one scheme:
 *  head over body fading into the scheme's background. */
class ColorStrip(context: Context, private val scheme: MatrixColors.Scheme) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        paint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(
                scheme.head,
                MatrixColors.mix(scheme.body, scheme.bg, 0.35f),
                scheme.bg
            ),
            null, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val r = 4f * resources.displayMetrics.density
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, paint)
    }
}
