package com.airdraw.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.util.AttributeSet
import android.view.View
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Whiteboard/blackboard that is drawn on with hand gestures (camera is never shown).
 *
 *  PINCH (thumb + index)                    -> draw
 *  PEACE sign (index + middle up)           -> erase strokes under the cursor
 *  SPREAD hand (all 5 fingers wide apart)   -> zoom mode: close hand toward a claw = zoom out,
 *                                              open/spread wider = zoom in. Make a fist to leave.
 *  anything else                            -> hover (cursor only)
 */
class DrawingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { NO_HAND, HOVER, DRAW, ERASE, ZOOM }
    enum class Brush(val label: String) {
        PEN("Pen"), MARKER("Marker"), NEON("Neon"), RAINBOW("Rainbow")
    }

    private class Stroke(val color: Int, val width: Float, val brush: Brush) {
        val points = ArrayList<PointF>()   // world coordinates
        val path = Path()

        fun add(x: Float, y: Float) {
            if (points.isEmpty()) {
                path.moveTo(x, y)
            } else {
                val l = points.last()
                path.quadTo(l.x, l.y, (l.x + x) / 2f, (l.y + y) / 2f)
            }
            points.add(PointF(x, y))
        }
    }

    var brushColor: Int = Color.rgb(33, 150, 243)
    var brushWidth: Float = 10f
    var brush: Brush = Brush.PEN
    var darkBoard: Boolean = false
        set(value) {
            field = value
            setBackgroundColor(if (value) Color.rgb(18, 18, 18) else Color.WHITE)
            invalidate()
        }
    var onModeChanged: ((Mode) -> Unit)? = null
    var onDebug: ((String) -> Unit)? = null

    init { setBackgroundColor(Color.WHITE) }

    // ---- world <-> screen transform (for zoom) ----
    private var viewScale = 1f
    private var panX = 0f
    private var panY = 0f

    private val strokes = ArrayList<Stroke>()
    private var current: Stroke? = null
    private var mode = Mode.NO_HAND
    private var pinching = false

    private var cursorX = 0f
    private var cursorY = 0f
    private var lastSeenNs = 0L
    private var drawLockUntil = 0L

    // zoom state
    private var zoomArm = 0
    private var pinchHold = 0
    private var zoomAx = 0f
    private var zoomAy = 0f
    private var uPrev = 0f
    private var uSmooth = 0f

    private val filterX = OneEuroFilter()
    private val filterY = OneEuroFilter()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 56f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    // ================= TUNING (all gesture thresholds live here) =================
    private val pinchOn = 0.30f        // thumb-index distance / palm size to START drawing
    private val pinchOff = 0.45f       // ... to STOP drawing (hysteresis)
    private val extAngle = 145f        // finger "extended" if PIP angle above this
    private val peaceFoldAngle = 135f  // ring/pinky count as "folded" if angle below this
    private val spreadMin = 0.45f      // adjacent fingertip gap / palm size to enter zoom
    private val zoomExitOpen = 0.20f   // fist (openness below this) leaves zoom mode
    private val zoomGain = 2.5f        // zoom change per unit of hand openness
    private val minZoom = 0.4f
    private val maxZoom = 6f
    private val eraseRadius = 45f      // screen px
    private val minPointDistance = 3f  // screen px
    private val edgeMargin = 0.10f     // camera-frame margin ignored so screen edges are reachable
    private val lostGraceNs = 150_000_000L  // ignore hand dropouts shorter than this
    private val lockAfterZoomNs = 350_000_000L
    // ==============================================================================

    private fun mapX(nx: Float) = ((nx - edgeMargin) / (1f - 2f * edgeMargin)).coerceIn(0f, 1f) * width
    private fun mapY(ny: Float) = ((ny - edgeMargin) / (1f - 2f * edgeMargin)).coerceIn(0f, 1f) * height

    // ---------------------------------------------------------------- hand input

    fun onHand(lm: List<NormalizedLandmark>, imgW: Int, imgH: Int) {
        if (width == 0 || height == 0 || lm.size < 21) return
        val now = System.nanoTime()
        lastSeenNs = now

        fun px(i: Int) = lm[i].x() * imgW
        fun py(i: Int) = lm[i].y() * imgH
        fun pz(i: Int) = lm[i].z() * imgW
        fun dist(a: Int, b: Int): Float {
            val dx = px(a) - px(b)
            val dy = py(a) - py(b)
            val dz = pz(a) - pz(b)
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
        // angle at joint b formed by a-b-c, in degrees (180 = straight)
        fun angle(a: Int, b: Int, c: Int): Float {
            val v1x = px(a) - px(b); val v1y = py(a) - py(b); val v1z = pz(a) - pz(b)
            val v2x = px(c) - px(b); val v2y = py(c) - py(b); val v2z = pz(c) - pz(b)
            val n = sqrt(v1x * v1x + v1y * v1y + v1z * v1z) * sqrt(v2x * v2x + v2y * v2y + v2z * v2z)
            if (n < 1e-3f) return 180f
            val cos = ((v1x * v2x + v1y * v2y + v1z * v2z) / n).coerceIn(-1f, 1f)
            return Math.toDegrees(acos(cos).toDouble()).toFloat()
        }

        val palm = max(dist(0, 9), 1f)
        val pinchRatio = dist(4, 8) / palm

        // Finger straightness (index, middle, ring, pinky) using 3D joint angles:
        // works even if the hand is tilted toward the camera.
        val ang = floatArrayOf(angle(5, 6, 8), angle(9, 10, 12), angle(13, 14, 16), angle(17, 18, 20))
        val ext = BooleanArray(4) { ang[it] > extAngle }
        val peace = ext[0] && ext[1] && ang[2] < peaceFoldAngle && ang[3] < peaceFoldAngle

        // Hand openness (0 = fist, 1 = fully open) and finger spread.
        val openRaw = (dist(0, 8) + dist(0, 12) + dist(0, 16) + dist(0, 20)) / 4f / palm
        val u = ((openRaw - 1.0f) / 0.8f).coerceIn(0f, 1f)
        val spread = (dist(8, 12) + dist(12, 16) + dist(16, 20)) / 3f / palm
        val allExt = ext.all { it }

        // ---- decide mode ----
        var zooming = mode == Mode.ZOOM
        if (zooming) {
            pinchHold = if (pinchRatio < pinchOn) pinchHold + 1 else 0
            val fist = u < zoomExitOpen
            if (fist || peace || pinchHold >= 8) {
                if (fist) drawLockUntil = now + lockAfterZoomNs
                pinchHold = 0
                zoomArm = 0
                zooming = false
            }
        }

        val newMode: Mode
        if (zooming) {
            newMode = Mode.ZOOM
        } else {
            pinching = if (pinching) pinchRatio < pinchOff
            else (pinchRatio < pinchOn && now >= drawLockUntil)
            zoomArm = if (allExt && spread > spreadMin && !pinching) zoomArm + 1 else 0
            newMode = when {
                pinching -> Mode.DRAW
                peace -> Mode.ERASE
                zoomArm >= 4 -> Mode.ZOOM
                else -> Mode.HOVER
            }
        }

        // ---- cursor position (thumb+index midpoint; index+middle for erase; palm for zoom) ----
        val (a, b) = when (newMode) {
            Mode.ERASE -> 8 to 12
            Mode.ZOOM -> 9 to 9
            else -> 4 to 8
        }
        val nx = (lm[a].x() + lm[b].x()) / 2f
        val ny = (lm[a].y() + lm[b].y()) / 2f
        val t = now
        cursorX = filterX.filter(mapX(nx), t)
        cursorY = filterY.filter(mapY(ny), t)

        // entering zoom: freeze the anchor point
        if (newMode == Mode.ZOOM && mode != Mode.ZOOM) {
            endStroke()
            zoomAx = cursorX
            zoomAy = cursorY
            uPrev = u
            uSmooth = u
            pinchHold = 0
        }

        setMode(newMode)

        when (newMode) {
            Mode.ZOOM -> updateZoom(u)
            Mode.DRAW -> addDrawPoint()
            Mode.ERASE -> {
                endStroke()
                eraseAtCursor()
            }
            else -> endStroke()
        }

        onDebug?.invoke(
            "pinch %.2f | I%d M%d R%d P%d | spread %.2f | open %.2f | zoom %.1fx".format(
                pinchRatio,
                if (ext[0]) 1 else 0, if (ext[1]) 1 else 0, if (ext[2]) 1 else 0, if (ext[3]) 1 else 0,
                spread, u, viewScale
            )
        )
        invalidate()
    }

    fun onHandLost() {
        val now = System.nanoTime()
        // Ignore very short dropouts so a stroke is not cut in the middle of fast movement.
        if (mode != Mode.NO_HAND && now - lastSeenNs < lostGraceNs) return
        endStroke()
        pinching = false
        zoomArm = 0
        pinchHold = 0
        filterX.reset()
        filterY.reset()
        setMode(Mode.NO_HAND)
        invalidate()
    }

    private fun setMode(m: Mode) {
        if (m != mode) {
            mode = m
            onModeChanged?.invoke(m)
        }
    }

    private fun updateZoom(u: Float) {
        uSmooth += (u - uSmooth) * 0.5f
        val du = uSmooth - uPrev
        uPrev = uSmooth
        val newScale = (viewScale * exp(zoomGain * du)).coerceIn(minZoom, maxZoom)
        // keep the world point under the anchor fixed
        val wx = (zoomAx - panX) / viewScale
        val wy = (zoomAy - panY) / viewScale
        viewScale = newScale
        panX = zoomAx - wx * viewScale
        panY = zoomAy - wy * viewScale
    }

    private fun addDrawPoint() {
        val wx = (cursorX - panX) / viewScale
        val wy = (cursorY - panY) / viewScale
        val s = current ?: Stroke(brushColor, brushWidth / viewScale, brush).also {
            current = it
            strokes.add(it)
        }
        val last = s.points.lastOrNull()
        if (last == null || hypot(wx - last.x, wy - last.y) >= minPointDistance / viewScale) {
            s.add(wx, wy)
        }
    }

    private fun endStroke() {
        current = null
    }

    private fun eraseAtCursor() {
        val wx = (cursorX - panX) / viewScale
        val wy = (cursorY - panY) / viewScale
        val r = eraseRadius / viewScale
        strokes.removeAll { s -> s.points.any { hypot(it.x - wx, it.y - wy) < r } }
    }

    // ---------------------------------------------------------------- actions

    fun undo() {
        endStroke()
        if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex)
        invalidate()
    }

    fun clearAll() {
        endStroke()
        strokes.clear()
        invalidate()
    }

    fun resetZoom() {
        viewScale = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    // ---------------------------------------------------------------- rendering

    /** "Ink" (black) shows as white on the dark board and vice-versa. */
    private fun resolve(c: Int): Int = when {
        darkBoard && c == Color.BLACK -> Color.WHITE
        !darkBoard && c == Color.WHITE -> Color.BLACK
        else -> c
    }

    private fun darken(c: Int) = Color.rgb(
        (Color.red(c) * 0.55f).toInt(), (Color.green(c) * 0.55f).toInt(), (Color.blue(c) * 0.55f).toInt()
    )

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(panX, panY)
        canvas.scale(viewScale, viewScale)
        for (s in strokes) drawStroke(canvas, s)
        canvas.restore()
        drawCursor(canvas)
    }

    private fun drawStroke(canvas: Canvas, s: Stroke) {
        if (s.points.isEmpty()) return
        val col = resolve(s.color)
        paint.style = Paint.Style.STROKE

        if (s.points.size == 1) {
            val p = s.points[0]
            paint.style = Paint.Style.FILL
            paint.color = col
            paint.alpha = 255
            canvas.drawCircle(p.x, p.y, s.width / 2f, paint)
            return
        }

        when (s.brush) {
            Brush.PEN -> {
                paint.color = col
                paint.alpha = 255
                paint.strokeWidth = s.width
                canvas.drawPath(s.path, paint)
            }
            Brush.MARKER -> {
                paint.color = col
                paint.alpha = 110
                paint.strokeWidth = s.width * 2.2f
                canvas.drawPath(s.path, paint)
            }
            Brush.NEON -> {
                paint.color = col
                paint.alpha = 40
                paint.strokeWidth = s.width * 3f
                canvas.drawPath(s.path, paint)
                paint.alpha = 90
                paint.strokeWidth = s.width * 1.8f
                canvas.drawPath(s.path, paint)
                paint.color = if (darkBoard) Color.WHITE else darken(col)
                paint.alpha = 255
                paint.strokeWidth = s.width * 0.7f
                canvas.drawPath(s.path, paint)
            }
            Brush.RAINBOW -> {
                paint.strokeWidth = s.width
                paint.alpha = 255
                val hsv = floatArrayOf(0f, 0.9f, if (darkBoard) 1f else 0.85f)
                for (i in 1 until s.points.size) {
                    hsv[0] = (i * 4f) % 360f
                    paint.color = Color.HSVToColor(hsv)
                    val p0 = s.points[i - 1]
                    val p1 = s.points[i]
                    canvas.drawLine(p0.x, p0.y, p1.x, p1.y, paint)
                }
            }
        }
    }

    private fun drawCursor(canvas: Canvas) {
        val fg = if (darkBoard) Color.WHITE else Color.DKGRAY
        when (mode) {
            Mode.NO_HAND -> return
            Mode.DRAW -> {
                cursorPaint.style = Paint.Style.FILL
                cursorPaint.color = resolve(brushColor)
                cursorPaint.alpha = 200
                canvas.drawCircle(cursorX, cursorY, max(brushWidth / 2f, 8f), cursorPaint)
            }
            Mode.HOVER -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = 4f
                cursorPaint.color = fg
                cursorPaint.alpha = 220
                canvas.drawCircle(cursorX, cursorY, 18f, cursorPaint)
            }
            Mode.ERASE -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = 5f
                cursorPaint.color = Color.RED
                cursorPaint.alpha = 230
                canvas.drawCircle(cursorX, cursorY, eraseRadius, cursorPaint)
            }
            Mode.ZOOM -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = 5f
                cursorPaint.color = Color.rgb(0, 150, 136)
                cursorPaint.alpha = 230
                canvas.drawCircle(zoomAx, zoomAy, 70f, cursorPaint)
                textPaint.color = fg
                canvas.drawText("%.1fx".format(viewScale), zoomAx, zoomAy - 90f, textPaint)
            }
        }
    }
}
