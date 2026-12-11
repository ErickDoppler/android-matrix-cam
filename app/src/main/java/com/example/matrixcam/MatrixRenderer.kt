package com.example.matrixcam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import java.util.Random
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The scene as the rain sees it, at analysis resolution covering the whole
 * camera frame: [luma] 0..1 scene brightness (for depth sources: 1 = near),
 * [prox] 0..1 edge proximity (1 = on an edge, 0 = far from any edge),
 * [emboss] 0..1 relief (0.5 = flat, deviations = lines).
 */
class SceneField(val w: Int, val h: Int) {
    val luma = FloatArray(w * h)
    val prox = FloatArray(w * h)
    val emboss = FloatArray(w * h)

    /** Edge contours traced into polylines for VECTOR mode: each entry is
     *  [x0,y0, x1,y1, ...] in analysis-grid coordinates. */
    @Volatile var paths: List<FloatArray> = emptyList()
}

/**
 * What drives the code: which scene signal picks glyph sizes and whether
 * the image is shown as a negative. The camera switch button cycles every
 * camera in each mode, then restarts the camera list in the next mode.
 */
enum class CodeMode(val label: String) {
    EDGE("EDGE"),             // size from edge proximity
    BRIGHT("BRIGHT"),         // size from image brightness
    EDGE_NEG("EDGE NEG"),     // edges over a negative image
    BRIGHT_NEG("BRIGHT NEG"), // size from negative brightness
    EMBOSS("EMBOSS"),         // relief lines smallest, flat biggest (14px)
    VECTOR("VECTOR")          // EDGE mosaic + code flowing along edge vectors
}

/** The switchable code color schemes. */
object MatrixColors {

    /**
     * One scheme: code drawn in [body] (the 4 brightness steps come from
     * alpha over [bg]) with chain heads in [head]. [glow] bakes a soft halo
     * of the head's own color around the leading glyph — the "glowing
     * black" effect of the dark-on-light schemes.
     */
    class Scheme(
        val name: String,
        val bg: Int,
        val body: Int,
        val head: Int,
        val glow: Boolean
    )

    fun mix(from: Int, to: Int, t: Float): Int = Color.rgb(
        (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
        (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
        (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
    )

    /** Near-white tinted head color for the colored-over-black schemes. */
    private fun head(color: Int): Int = mix(color, Color.WHITE, 0.75f)

    private fun colored(name: String, color: Int) =
        Scheme(name, Color.BLACK, color, head(color), glow = false)

    val SCHEMES = listOf(
        colored("GREEN", Color.rgb(0, 255, 70)),
        colored("RED", Color.rgb(255, 45, 45)),
        colored("YELLOW", Color.rgb(255, 235, 0)),
        colored("GOLD", Color.rgb(255, 176, 0)),
        colored("BLUE", Color.rgb(70, 140, 255)),
        // White + grey over black.
        Scheme(
            "WHITE", Color.BLACK,
            Color.rgb(210, 210, 210), Color.WHITE, glow = false
        ),
        // Black + dark grey over white; glowing black head.
        Scheme(
            "BLACK ON WHITE", Color.WHITE,
            Color.rgb(45, 45, 45), Color.BLACK, glow = true
        ),
        // Black + dark grey over red; glowing black head.
        Scheme(
            "BLACK ON RED", Color.rgb(200, 25, 25),
            Color.rgb(45, 45, 45), Color.BLACK, glow = true
        )
    )
}

/**
 * Digital-rain renderer. A dedicated thread composes [latestBitmap]
 * (~30 fps) as a SOLID adaptive code mosaic with no voids: the screen is
 * tiled by a quadtree of glyph cells. Where the size-driving signal of the
 * current [CodeMode] is weak the cell keeps one large glyph; where it rises
 * the cell splits recursively down to tightly packed small glyphs — in EDGE
 * mode the smallest code lines up along the detected contours and visibly
 * traces them, in BRIGHT mode it fills the brightest areas, in EMBOSS mode
 * it follows the relief lines (flat areas capped at 14px glyphs).
 *
 * Falling chains (2..16 symbols) ride over the mosaic as brightness waves
 * on the finest cell lattice, each with a near-white head; glyphs mutate
 * continuously. Scene luminance (inverted in the NEG modes, relief in
 * EMBOSS) sets glyph brightness, so the world shows through the code.
 *
 * Rain always falls toward the physically-down screen edge: [setRotation]
 * (same 0/90/180/270 the button bar uses) re-rasterizes the glyph atlas
 * rotated and re-aims the fall direction.
 */
class MatrixRenderer {

    companion object {
        const val W = 1280
        const val H = 720
        // Camera sublayer modes.
        const val CAM_OFF = 0
        const val CAM_NORMAL = 1  // true-color video + translucent tint
        const val CAM_MIL = 2     // high-contrast "military" monochrome
        const val CAM_MIL_NEG = 3 // its negative
        const val MIL_CONTRAST = 2.2f
        // Quadtree cell sizes (buffer px) and split thresholds per mode:
        // a cell splits to the next level while the signal exceeds the
        // threshold for its level.
        private val CELLS_DEFAULT = floatArrayOf(16f, 8f)
        private val SPLITS_DEFAULT = floatArrayOf(0.30f)
        private val CELLS_EMBOSS = floatArrayOf(14f, 7f)
        private val SPLITS_EMBOSS = floatArrayOf(0.30f)
        // VECTOR mode: glyph size of the code flowing along the edge
        // vectors, drawn OVER the regular mosaic — even finer than the
        // smallest (near-edge) mosaic glyphs.
        private const val VEC_CELL = 6f
        // The classic encoding: half-width katakana, digits and symbols.
        private const val GLYPHS =
            "ｱｲｳｴｵｶｷｸｹｺｻｼｽｾｿﾀﾁﾂﾃﾄﾅﾆﾇﾈﾉﾊﾋﾌﾍﾎﾏﾐﾑﾒﾓﾔﾕﾖﾗﾘﾙﾚﾛﾜｦﾝ" +
                "0123456789Z:･.\"=*+-<>¦｜"
        private const val FRAME_MS = 33L
        private const val MIN_CHAIN = 2
        private const val MAX_CHAIN = 16
        private const val MIN_SPEED = 12f // fine cells per second
        private const val MAX_SPEED = 44f
        // Base texture alpha per quantized scene-luminance step (dark ->
        // bright), matching the 4-step chain ladder.
        private val BASE_ALPHA = intArrayOf(35, 110, 180, 250)
    }

    /** Latest scene sample; written by the camera thread, read here. */
    @Volatile var field: SceneField? = null

    /** Latest color camera frame (display-oriented), for the sublayer. */
    @Volatile var cameraFrame: Bitmap? = null

    /** Camera sublayer mode ([CAM_OFF]..[CAM_MIL_NEG]): when not OFF the
     *  filtered live feed is drawn under the code on every screen (the
     *  base texture dims to let it show through). */
    @Volatile var cameraMode = CAM_OFF

    /** Video brightness multiplier for the sublayer (0.25..2). */
    @Volatile var cameraBrightness = 1f

    /** Latest composed frame. Hold [frameLock] while drawing it. */
    @Volatile var latestBitmap: Bitmap? = null
        private set

    /**
     * Guards [latestBitmap]: the render thread swaps buffers under this
     * lock, so a reader holding it is guaranteed the frame is not being
     * overwritten mid-draw (that race shows up as flicker in recordings).
     */
    val frameLock = Any()

    /** Invoked on the main thread after every composed frame. */
    var onFrame: (() -> Unit)? = null

    @Volatile private var pendingColor = 0
    @Volatile private var pendingRot = 0
    @Volatile private var pendingMode = CodeMode.EDGE
    @Volatile private var running = false
    private var worker: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun setColor(idx: Int) {
        pendingColor = idx.coerceIn(0, MatrixColors.SCHEMES.size - 1)
    }

    fun setRotation(deg: Int) {
        pendingRot = ((deg % 360) + 360) % 360
    }

    fun setMode(mode: CodeMode) {
        pendingMode = mode
    }

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "matrix-render") { loop() }
    }

    fun stop() {
        running = false
        worker?.join(500)
        worker = null
    }

    // ------------------------------------------------- render thread state

    private class Atlas(val bmp: Bitmap, val cell: Int)

    private class Drop(rnd: Random, rows: Int, initial: Boolean) {
        var head = 0f
        var speed = 0f
        var len = 0
        var lastHeadRow = Int.MIN_VALUE

        init {
            reset(rnd, rows, initial)
        }

        fun reset(rnd: Random, rows: Int, initial: Boolean) {
            len = MIN_CHAIN + rnd.nextInt(MAX_CHAIN - MIN_CHAIN + 1)
            speed = MIN_SPEED + rnd.nextFloat() * (MAX_SPEED - MIN_SPEED)
            // Initial drops start scattered over the screen; respawned ones
            // re-enter from a random distance above it.
            head = if (initial) rnd.nextFloat() * rows else -rnd.nextFloat() * 40f
            lastHeadRow = Int.MIN_VALUE
        }
    }

    private val rnd = Random()
    private var atlases: Array<Atlas> = emptyArray()     // by quadtree level
    private var glowAtlases: Array<Atlas> = emptyArray() // padded, haloed heads
    private lateinit var vecAtlas: Atlas                 // VECTOR overlay code
    private lateinit var vecGlowAtlas: Atlas             // VECTOR runners
    private var appliedRot = -1
    private var appliedColor = -1
    private var bgColor = Color.BLACK
    private var headGlow = false
    private var appliedMode: CodeMode? = null
    private var cells = CELLS_DEFAULT   // cell size per level
    private var splits = SPLITS_DEFAULT // split threshold per level
    private var fine = 8f               // finest cell = cells.last()
    private var worldW = 0
    private var worldH = 0
    private var fineCols = 0
    private var fineRows = 0
    private var grid = IntArray(0)        // glyph index per finest cell
    private var boostField = FloatArray(0) // chain boost per finest cell
    private var drops: Array<Array<Drop>> = emptyArray()

    private val bodyPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val headPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val camPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val camDst = RectF()
    private var appliedCamMode = -1
    private var appliedCamBr = -1f
    private val src = Rect()
    private val dst = RectF()
    private var drawCanvas: Canvas? = null

    // Last sample(): buffer position, display luminance and size signal.
    private var bX = 0f
    private var bY = 0f
    private var sLuma = 0f
    private var sProx = 0f

    // Monotonic render clock (drives VECTOR runners and glyph re-rolls).
    private var clock = 0f
    // Reusable arc-length station buffer for one vector: x,y pairs.
    private var stations = FloatArray(1024)

    private fun loop() {
        // Triple buffering: a published frame only becomes a draw target
        // two frames later, so the UI thread's asynchronous texture upload
        // can never observe a buffer mid-redraw (that showed as tearing).
        val bufs = Array(3) { Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888) }
        var backIdx = 0
        var last = System.nanoTime()
        while (running) {
            val t0 = System.nanoTime()
            if (appliedRot != pendingRot || appliedMode != pendingMode) {
                appliedRot = pendingRot
                appliedMode = pendingMode
                rebuild()
            }
            if (appliedColor != pendingColor) {
                appliedColor = pendingColor
                val s = MatrixColors.SCHEMES[appliedColor]
                bodyPaint.colorFilter = LightingColorFilter(s.body, 0)
                headPaint.colorFilter = LightingColorFilter(s.head, 0)
                bgColor = s.bg
                headGlow = s.glow
                appliedCamMode = -1 // camera filter depends on the scheme
            }
            if (appliedCamMode != cameraMode || appliedCamBr != cameraBrightness) {
                appliedCamMode = cameraMode
                appliedCamBr = cameraBrightness
                buildCamFilter()
            }
            val dt = ((t0 - last) / 1e9f).coerceIn(0f, 0.1f)
            last = t0
            clock += dt
            val back = bufs[backIdx]
            renderFrame(Canvas(back), dt)
            synchronized(frameLock) {
                latestBitmap = back
            }
            backIdx = (backIdx + 1) % 3
            mainHandler.post { onFrame?.invoke() }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            if (elapsedMs < FRAME_MS) {
                try {
                    Thread.sleep(FRAME_MS - elapsedMs)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** Re-rasterizes the atlas for the current rotation and mode, and
     *  restarts the simulation in the matching world orientation. */
    private fun rebuild() {
        if (appliedMode == CodeMode.EMBOSS) {
            cells = CELLS_EMBOSS
            splits = SPLITS_EMBOSS
        } else {
            cells = CELLS_DEFAULT
            splits = SPLITS_DEFAULT
        }
        fine = cells.last()
        // Bold glyphs drawn to fill their cell almost completely: the glyph
        // set's maximum ink box is calibrated (with horizontal stretching,
        // since half-width katakana are narrow) to cell - 1 px, and every
        // glyph is centered by its own ink bounds — so neighboring glyphs
        // in the mosaic sit no more than 1 px apart.
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true // algorithmic bold reaches the CJK fallback
        }
        val bounds = Rect()
        p.textSize = 100f
        p.textScaleX = 1f
        var maxW = 1
        var maxH = 1
        for (i in GLYPHS.indices) {
            p.getTextBounds(GLYPHS, i, i + 1, bounds)
            if (bounds.width() > maxW) maxW = bounds.width()
            if (bounds.height() > maxH) maxH = bounds.height()
        }
        atlases = Array(cells.size) { level ->
            makeAtlas(p, bounds, maxW, maxH, cells[level], glow = false)
        }
        // Glow variant for chain heads: same calibration in double-size
        // cells with a baked soft halo (white, tinted at draw time — black
        // heads get the "glowing black" effect).
        glowAtlases = Array(cells.size) { level ->
            makeAtlas(p, bounds, maxW, maxH, cells[level], glow = true)
        }
        // Dedicated large glyphs for the VECTOR overlay code and its
        // glowing runners.
        vecAtlas = makeAtlas(p, bounds, maxW, maxH, VEC_CELL, glow = false)
        vecGlowAtlas = makeAtlas(p, bounds, maxW, maxH, VEC_CELL, glow = true)
        // World dimensions: rain simulates in an upright frame whose +Y is
        // the physical down; at 90/270 that frame is the screen transposed.
        worldW = if (appliedRot % 180 == 0) W else H
        worldH = if (appliedRot % 180 == 0) H else W
        fineCols = ceil(worldW / fine).toInt()
        fineRows = ceil(worldH / fine).toInt()
        grid = IntArray(fineCols * fineRows) { rnd.nextInt(GLYPHS.length) }
        boostField = FloatArray(fineCols * fineRows)
        val perColumn = max(2, fineRows / 30)
        drops = Array(fineCols) { Array(perColumn) { Drop(rnd, fineRows, initial = true) } }
    }

    /** Rasterizes one glyph strip: bold glyphs calibrated (with horizontal
     *  stretching) so the set's maximum ink box is cell - 1 px, each glyph
     *  centered by its own ink bounds and rotated to the view rotation.
     *  [glow] bakes a soft white halo into double-size cells (tinted at
     *  draw time). */
    private fun makeAtlas(
        p: Paint, bounds: Rect, maxW: Int, maxH: Int, cellSize: Float, glow: Boolean
    ): Atlas {
        val cell = max(2f, cellSize).toInt()
        val target = (cell - 1).toFloat()
        p.textSize = 100f * target / maxH
        p.textScaleX = target * 100f / (maxW * p.textSize)
        if (glow) p.setShadowLayer(cell * 0.45f, 0f, 0f, Color.WHITE)
        val cellOut = if (glow) cell * 2 else cell
        val bmp = Bitmap.createBitmap(cellOut * GLYPHS.length, cellOut, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        for (i in GLYPHS.indices) {
            p.getTextBounds(GLYPHS, i, i + 1, bounds)
            canvas.save()
            canvas.translate(cellOut * i + cellOut / 2f, cellOut / 2f)
            canvas.rotate(appliedRot.toFloat())
            canvas.drawText(
                GLYPHS, i, i + 1,
                -bounds.exactCenterX(), -bounds.exactCenterY(), p
            )
            canvas.restore()
        }
        if (glow) p.clearShadowLayer()
        return Atlas(bmp, cellOut)
    }

    /** World -> screen: rotate around the centers so world +Y lands on the
     *  physically-down direction (matches the button bar rotation
     *  convention), then sample the scene field there. Per the current
     *  mode, [sLuma] is the display luminance (negative in the NEG modes,
     *  relief in EMBOSS) and [sProx] the 0..1 signal that shrinks glyphs.
     *  The field covers the camera frame FILL_CENTER mapped onto the
     *  screen buffer. */
    private fun sample(wx: Float, wy: Float) {
        val dx = wx - worldW / 2f
        val dy = wy - worldH / 2f
        when (appliedRot) {
            0 -> { bX = W / 2f + dx; bY = H / 2f + dy }
            90 -> { bX = W / 2f - dy; bY = H / 2f + dx }
            180 -> { bX = W / 2f - dx; bY = H / 2f - dy }
            else -> { bX = W / 2f + dy; bY = H / 2f - dx }
        }
        val f = field
        if (f == null) {
            sLuma = 0.55f
            sProx = 0f
            return
        }
        val scale = max(W.toFloat() / f.w, H.toFloat() / f.h)
        val fx = ((bX - W / 2f) / scale + f.w / 2f).toInt().coerceIn(0, f.w - 1)
        val fy = ((bY - H / 2f) / scale + f.h / 2f).toInt().coerceIn(0, f.h - 1)
        val i = fy * f.w + fx
        when (appliedMode) {
            CodeMode.BRIGHT -> {
                sLuma = f.luma[i]
                sProx = sLuma
            }
            CodeMode.EDGE_NEG -> {
                sLuma = 1f - f.luma[i]
                sProx = f.prox[i]
            }
            CodeMode.BRIGHT_NEG -> {
                sLuma = 1f - f.luma[i]
                sProx = sLuma
            }
            CodeMode.EMBOSS -> {
                sLuma = f.emboss[i]
                sProx = (abs(f.emboss[i] - 0.5f) * 2f).coerceIn(0f, 1f)
            }
            else -> { // EDGE
                sLuma = f.luma[i]
                sProx = f.prox[i]
            }
        }
    }

    private fun renderFrame(canvas: Canvas, dt: Float) {
        val cam = if (appliedCamMode != CAM_OFF) cameraFrame else null
        // The camera underlay covers the whole buffer (FILL_CENTER), so the
        // background clear is skipped when it draws — one less full-screen
        // pass. The scheme wash/colorize lives in the paint's ColorMatrix.
        if (cam == null) canvas.drawColor(bgColor)
        if (fineCols == 0) return
        if (cam != null) {
            val fill = max(W.toFloat() / cam.width, H.toFloat() / cam.height)
            canvas.save()
            canvas.translate(W / 2f, H / 2f)
            canvas.scale(fill, fill)
            camDst.set(
                -cam.width / 2f, -cam.height / 2f, cam.width / 2f, cam.height / 2f
            )
            canvas.drawBitmap(cam, null, camDst, camPaint)
            canvas.restore()
        }
        drawCanvas = canvas
        // The texture keeps changing: a slice of cells mutates every frame.
        var mutations = grid.size / 50
        while (mutations-- > 0) {
            grid[rnd.nextInt(grid.size)] = rnd.nextInt(GLYPHS.length)
        }
        // Chains are brightness waves sliding over the solid mosaic on the
        // finest lattice, quantized to 4 steps: 4 = near-white head,
        // 3 = bright body, 2 = mid, 1 = dull — and the dull tail section
        // is never longer than 2 symbols.
        java.util.Arrays.fill(boostField, 0f)
        for (c in 0 until fineCols) {
            for (d in drops[c]) {
                d.head += d.speed * dt
                if (d.head - d.len > fineRows + 6) d.reset(rnd, fineRows, initial = false)
                val headRow = floor(d.head).toInt()
                if (headRow != d.lastHeadRow) {
                    // A fresh glyph materializes under the chain head.
                    d.lastHeadRow = headRow
                    if (headRow in 0 until fineRows) {
                        grid[c * fineRows + headRow] = rnd.nextInt(GLYPHS.length)
                    }
                }
                for (i in 0 until d.len) {
                    val row = headRow - i
                    if (row < 0 || row >= fineRows) continue
                    val b = when {
                        i == 0 -> 4f
                        i >= d.len - 2 -> 1f
                        i >= d.len - 4 -> 2f
                        else -> 3f
                    }
                    val idx = c * fineRows + row
                    if (b > boostField[idx]) boostField[idx] = b
                }
            }
        }
        // Adaptive mosaic: tile the world with base cells, splitting toward
        // the finest size where the mode's signal runs strong — the small
        // code traces contours / bright areas / relief lines, the rest
        // stays coarse. No voids either way.
        val base = cells[0]
        val baseCols = ceil(worldW / base).toInt()
        val baseRows = ceil(worldH / base).toInt()
        for (bc in 0 until baseCols) {
            for (br in 0 until baseRows) {
                cell(bc * base, br * base, base, 0)
            }
        }
        drawCanvas = null
        // VECTOR mode: the regular mosaic above, plus heavy code outlines
        // flowing along the traced edge vectors on top.
        if (appliedMode == CodeMode.VECTOR) renderVectors(canvas)
    }

    /** Draws one mosaic cell, or splits it in four while the mode signal
     *  exceeds the split threshold for its level. */
    private fun cell(wx0: Float, wy0: Float, size: Float, level: Int) {
        if (wx0 >= worldW || wy0 >= worldH) return
        val cx = wx0 + size / 2f
        val cy = wy0 + size / 2f
        sample(cx, cy)
        if (level < splits.size && sProx > splits[level]) {
            val half = size / 2f
            cell(wx0, wy0, half, level + 1)
            cell(wx0 + half, wy0, half, level + 1)
            cell(wx0, wy0 + half, half, level + 1)
            cell(wx0 + half, wy0 + half, half, level + 1)
            return
        }
        val canvas = drawCanvas ?: return
        val fc = (cx / fine).toInt().coerceIn(0, fineCols - 1)
        val fr = (cy / fine).toInt().coerceIn(0, fineRows - 1)
        val atlas = atlases[level]
        val g = grid[fc * fineRows + fr]
        val half = atlas.cell / 2f
        src.set(g * atlas.cell, 0, (g + 1) * atlas.cell, atlas.cell)
        dst.set(bX - half, bY - half, bX + half, bY + half)
        val b = boostField[fc * fineRows + fr]
        if (b >= 3.5f) {
            // Chain head: the brightest step, in the scheme's head color —
            // from the padded halo atlas when the scheme's heads glow.
            headPaint.alpha = 255
            if (headGlow) {
                val ga = glowAtlases[level]
                val halfG = ga.cell / 2f
                src.set(g * ga.cell, 0, (g + 1) * ga.cell, ga.cell)
                dst.set(bX - halfG, bY - halfG, bX + halfG, bY + halfG)
                canvas.drawBitmap(ga.bmp, src, dst, headPaint)
            } else {
                canvas.drawBitmap(atlas.bmp, src, dst, headPaint)
            }
            return
        }
        // 4 brightness steps only: chains draw at their step regardless of
        // the scene; the base texture quantizes scene luminance to the same
        // ladder (with a faint floor so the texture never tears open).
        val alpha = when {
            b >= 2.5f -> 255 // bright body
            b >= 1.5f -> 175 // mid body
            b >= 0.5f -> 110 // dull tail (at most 2 symbols)
            else -> {
                // The base texture halves when the camera sublayer is on so
                // the video shows through between the chains.
                val a = BASE_ALPHA[(sLuma * 4).toInt().coerceIn(0, 3)]
                if (appliedCamMode != CAM_OFF) a / 2 else a
            }
        }
        if (alpha < 24) return // invisible over the video; skip the blit
        bodyPaint.alpha = alpha
        canvas.drawBitmap(atlas.bmp, src, dst, bodyPaint)
    }

    /**
     * VECTOR mode: heavy code outlines. Every traced edge polyline is
     * resampled at glyph-sized arc steps and drawn as a gap-free chain of
     * code: dominated by the second-brightest step with occasional single
     * third-step glyphs — no dull step, no gaps. 2-3 brightest glyphs
     * (glowing heads) fly along the FULL length of each vector.
     */
    private fun renderVectors(canvas: Canvas) {
        val f = field ?: return
        val paths = f.paths
        if (paths.isEmpty()) return
        val scale = max(W.toFloat() / f.w, H.toFloat() / f.h)
        val atlas = vecAtlas
        val glowAtlas = vecGlowAtlas
        val sp = VEC_CELL // station spacing = glyph size, no gaps
        for (path in paths) {
            // Resample the polyline into stations every sp buffer px.
            var n = 0
            var carry = 0f
            var px = 0f
            var py = 0f
            for (k in path.indices step 2) {
                val x = (path[k] - f.w / 2f) * scale + W / 2f
                val y = (path[k + 1] - f.h / 2f) * scale + H / 2f
                if (k == 0) {
                    stations[0] = x
                    stations[1] = y
                    n = 1
                    px = x
                    py = y
                    carry = sp
                    continue
                }
                var segX = x - px
                var segY = y - py
                var segLen = sqrt(segX * segX + segY * segY)
                while (segLen >= carry && carry > 0f) {
                    val t = carry / segLen
                    px += segX * t
                    py += segY * t
                    segX = x - px
                    segY = y - py
                    segLen -= carry
                    carry = sp
                    if ((n + 1) * 2 > stations.size) {
                        stations = stations.copyOf(stations.size * 2)
                    }
                    stations[n * 2] = px
                    stations[n * 2 + 1] = py
                    n++
                }
                carry -= segLen
                px = x
                py = y
            }
            if (n < 2) continue
            // Body pass: solid chain along the vector.
            val half = atlas.cell / 2f
            for (s in 0 until n) {
                val sx = stations[s * 2]
                val sy = stations[s * 2 + 1]
                val cx = (sx / 8f).toInt()
                val cy = (sy / 8f).toInt()
                // Staggered ~0.5 s re-rolls keep the code alive without
                // synchronized blinking.
                val slot = ((clock * 20f).toInt() + (hash(cx, cy, 0) and 0x3FF)) / 10
                val g = hash(cx, cy, slot) % GLYPHS.length
                bodyPaint.alpha = if (hash(cx, cy, 99991) % 5 == 0) 175 else 255
                src.set(g * atlas.cell, 0, (g + 1) * atlas.cell, atlas.cell)
                dst.set(sx - half, sy - half, sx + half, sy + half)
                canvas.drawBitmap(atlas.bmp, src, dst, bodyPaint)
            }
            // Runner pass: brightest glyphs flying across the whole vector.
            val len = (n - 1) * sp
            val runners = if (len > 400f) 3 else 2
            val halfG = glowAtlas.cell / 2f
            headPaint.alpha = 255
            for (j in 0 until runners) {
                val speed = 90f + 50f * j
                val pos = ((clock * speed + j * len / runners) % len + len) % len
                val s = (pos / sp).toInt().coerceIn(0, n - 1)
                val sx = stations[s * 2]
                val sy = stations[s * 2 + 1]
                val g = hash(s, j, (clock * 30f).toInt()) % GLYPHS.length
                src.set(g * glowAtlas.cell, 0, (g + 1) * glowAtlas.cell, glowAtlas.cell)
                dst.set(sx - halfG, sy - halfG, sx + halfG, sy + halfG)
                canvas.drawBitmap(glowAtlas.bmp, src, dst, headPaint)
            }
        }
    }

    /**
     * Camera-feed filter for the current mode, scheme and brightness.
     * NORMAL: brightness only (the palette survives; the scheme wash is
     * drawn separately). MILITARY: luminance through a high-contrast curve,
     * colorized with the scheme's signature color ("green display" on the
     * green scheme); MIL_NEG is its negative.
     */
    private fun buildCamFilter() {
        val br = appliedCamBr.coerceIn(0.25f, 2f)
        if (appliedCamMode == CAM_MIL || appliedCamMode == CAM_MIL_NEG) {
            val s = MatrixColors.SCHEMES[appliedColor.coerceIn(0, MatrixColors.SCHEMES.size - 1)]
            val t = if (s.glow) s.bg else s.body
            val tr = Color.red(t) / 255f
            val tg = Color.green(t) / 255f
            val tb = Color.blue(t) / 255f
            val k = MIL_CONTRAST
            val o = 127.5f * (1f - k) // keeps mid-gray fixed under contrast
            // L' = k*(L*br) + o, colorized; negative flips the curve.
            val neg = appliedCamMode == CAM_MIL_NEG
            val m = if (neg) -k * br else k * br
            val off = if (neg) 255f - o else o
            val cm = ColorMatrix(
                floatArrayOf(
                    m * 0.299f * tr, m * 0.587f * tr, m * 0.114f * tr, 0f, off * tr,
                    m * 0.299f * tg, m * 0.587f * tg, m * 0.114f * tg, 0f, off * tg,
                    m * 0.299f * tb, m * 0.587f * tb, m * 0.114f * tb, 0f, off * tb,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            camPaint.colorFilter = ColorMatrixColorFilter(cm)
        } else {
            // True color with brightness; the scheme's translucent color
            // wash is folded into the matrix (saves a full-screen pass).
            val s = MatrixColors.SCHEMES[appliedColor.coerceIn(0, MatrixColors.SCHEMES.size - 1)]
            val t = if (s.glow) s.bg else s.body
            val a = 0.35f
            val sc = br * (1f - a)
            val cm = ColorMatrix(
                floatArrayOf(
                    sc, 0f, 0f, 0f, a * Color.red(t),
                    0f, sc, 0f, 0f, a * Color.green(t),
                    0f, 0f, sc, 0f, a * Color.blue(t),
                    0f, 0f, 0f, 1f, 0f
                )
            )
            camPaint.colorFilter = ColorMatrixColorFilter(cm)
        }
    }

    private fun hash(x: Int, y: Int, t: Int): Int {
        var h = x * 374761393 + y * 668265263 + t * -1640531527
        h = h xor (h ushr 13)
        h *= 1274126177
        return (h xor (h ushr 16)) and Int.MAX_VALUE
    }
}
