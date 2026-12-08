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
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Whiteboard/blackboard drawn on with robust geometry-distinct hand gestures & state machine:
 *
 *  PINCH (thumb + index < 0.25)        -> draw (checked first with hysteresis & lock)
 *  PEACE SIGN (index + middle up)      -> erase (segment/point eraser)
 *  FIST (all fingers curled)           -> pan / drag board
 *  TWO OPEN PALMS                      -> zoom in (coming together) / zoom out (going away)
 *  SINGLE OPEN PALM                    -> hover (safe resting position)
 */
class DrawingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { NO_HAND, HOVER, DRAW, ERASE, ZOOM, PAN }
    enum class Brush(val label: String) {
        PEN("Pen"), MARKER("Marker"), NEON("Neon"), RAINBOW("Rainbow")
    }

    class Stroke(val color: Int, val width: Float, val brush: Brush) {
        val points = ArrayList<PointF>()
        val path = Path()

        fun rebuildPath() {
            path.reset()
            if (points.isEmpty()) return
            path.moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) {
                val l = points[i - 1]
                val curr = points[i]
                path.quadTo(l.x, l.y, (l.x + curr.x) / 2f, (l.y + curr.y) / 2f)
            }
        }

        fun add(x: Float, y: Float) {
            points.add(PointF(x, y))
            rebuildPath()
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

    private var viewScale = 1f
    private var panX = 0f
    private var panY = 0f

    private val strokes = ArrayList<Stroke>()
    private var current: Stroke? = null
    private var mode = Mode.NO_HAND
    private var pinching = false

    private var cursorX = 0f
    private var cursorY = 0f
    private var prevCursorX = 0f
    private var prevCursorY = 0f
    private var lastSeenNs = 0L

    // State machine & debounce counters (requires 3 consecutive frames to switch mode)
    private var targetModeCandidate = Mode.HOVER
    private var candidateFrames = 0
    private val debounceThreshold = 3

    // Two-hand zoom state (coming together = zoom in, going away = zoom out)
    private var zoomStartHandsDist = 0f
    private var initialZoomScale = 1f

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

    // ================= TUNING (Hysteresis & Thresholds) =================
    private val pinchOn = 0.25f
    private val pinchOff = 0.40f
    private val extAngle = 145f
    private val peaceFoldAngle = 135f
    private val eraseRadius = 40f
    private val minPointDistance = 3f
    private val edgeMargin = 0.10f
    private val lostGraceNs = 150_000_000L
    // ====================================================================

    private fun mapX(nx: Float) = ((nx - edgeMargin) / (1f - 2f * edgeMargin)).coerceIn(0f, 1f) * width
    private fun mapY(ny: Float) = ((ny - edgeMargin) / (1f - 2f * edgeMargin)).coerceIn(0f, 1f) * height

    fun onHands(allLandmarks: List<List<NormalizedLandmark>>, imgW: Int, imgH: Int) {
        if (allLandmarks.isEmpty()) {
            onHandLost()
            return
        }

        // Two hands detected -> Check for 2-hand open-palm zoom gesture!
        if (allLandmarks.size >= 2) {
            val hand1 = allLandmarks[0]
            val hand2 = allLandmarks[1]
            if (hand1.size >= 21 && hand2.size >= 21) {
                if (isHandOpen(hand1) && isHandOpen(hand2)) {
                    val now = System.nanoTime()
                    lastSeenNs = now

                    val dx = (hand1[0].x() - hand2[0].x()) * imgW
                    val dy = (hand1[0].y() - hand2[0].y()) * imgH
                    val handDist = sqrt(dx * dx + dy * dy)

                    if (mode != Mode.ZOOM) {
                        endStroke()
                        zoomStartHandsDist = handDist
                        initialZoomScale = viewScale
                    }

                    setMode(Mode.ZOOM)
                    if (zoomStartHandsDist > 0f) {
                        // Coming together (close to each other) = zoom in (ratio > 1)
                        // Going away from each other = zoom out (ratio < 1)
                        val zoomRatio = zoomStartHandsDist / handDist
                        viewScale = (initialZoomScale * zoomRatio).coerceIn(0.4f, 6.0f)
                    }

                    cursorX = ((hand1[0].x() + hand2[0].x()) / 2f) * width
                    cursorY = ((hand1[0].y() + hand2[0].y()) / 2f) * height
                    onDebug?.invoke("2-Hand Zoom | dist: %.1f | scale: %.2fx".format(handDist, viewScale))
                    invalidate()
                    return
                }
            }
        }

        // Single hand processing (Draw, Erase, Pan, Hover)
        onHand(allLandmarks[0], imgW, imgH)
    }

    private fun isHandOpen(lm: List<NormalizedLandmark>): Boolean {
        // Rotation-invariant check: distance from wrist (0) to fingertip > distance from wrist (0) to MCP
        fun isExt(tip: Int, mcp: Int): Boolean {
            val dx = lm[tip].x() - lm[0].x()
            val dy = lm[tip].y() - lm[0].y()
            val dz = lm[tip].z() - lm[0].z()
            val dTip = sqrt(dx * dx + dy * dy + dz * dz)

            val mx = lm[mcp].x() - lm[0].x()
            val my = lm[mcp].y() - lm[0].y()
            val mz = lm[mcp].z() - lm[0].z()
            val dMcp = sqrt(mx * mx + my * my + mz * mz)
            return dTip > dMcp * 1.15f
        }

        val extIndex = isExt(8, 5)
        val extMiddle = isExt(12, 9)
        val extRing = isExt(16, 13)
        val extPinky = isExt(20, 17)

        val extCount = listOf(extIndex, extMiddle, extRing, extPinky).count { it }
        return extCount >= 3
    }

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

        val ang = floatArrayOf(angle(5, 6, 8), angle(9, 10, 12), angle(13, 14, 16), angle(17, 18, 20))
        val ext = BooleanArray(4) { ang[it] > extAngle }
        val extCount = ext.count { it }

        // 1. Peace sign (Erase): Index and middle up, ring and pinky folded
        val peace = ext[0] && ext[1] && ang[2] < peaceFoldAngle && ang[3] < peaceFoldAngle

        // 2. Fist (Pan): All 4 fingers curled, thumb not pinching
        val fist = extCount == 0 && pinchRatio > pinchOff

        // 3. Pinch (Draw): Thumb & index close together (with hysteresis), checked FIRST
        pinching = if (pinching) pinchRatio < pinchOff else (pinchRatio < pinchOn)

        val rawMode = when {
            pinching -> Mode.DRAW
            peace -> Mode.ERASE
            fist -> Mode.PAN
            else -> Mode.HOVER
        }

        // State Machine with 3-frame debounce & draw lock
        val activeMode: Mode
        if (mode == Mode.DRAW) {
            if (pinching) {
                activeMode = Mode.DRAW
            } else {
                activeMode = Mode.HOVER
                pinching = false
            }
        } else {
            if (rawMode == targetModeCandidate) {
                candidateFrames++
            } else {
                targetModeCandidate = rawMode
                candidateFrames = 1
            }

            activeMode = if (candidateFrames >= debounceThreshold) {
                targetModeCandidate
            } else {
                mode
            }
        }

        val (a, b) = when (activeMode) {
            Mode.ERASE -> 8 to 12
            Mode.ZOOM -> 0 to 9
            Mode.PAN -> 0 to 9
            else -> 4 to 8
        }
        val nx = (lm[a].x() + lm[b].x()) / 2f
        val ny = (lm[a].y() + lm[b].y()) / 2f
        val t = now
        prevCursorX = cursorX
        prevCursorY = cursorY
        cursorX = filterX.filter(mapX(nx), t)
        cursorY = filterY.filter(mapY(ny), t)

        setMode(activeMode)

        when (activeMode) {
            Mode.DRAW -> addDrawPoint()
            Mode.PAN -> {
                endStroke()
                panX += (cursorX - prevCursorX)
                panY += (cursorY - prevCursorY)
            }
            Mode.ERASE -> {
                endStroke()
                eraseAtCursor()
            }
            else -> endStroke()
        }

        onDebug?.invoke("pinch %.2f | ext %d | mode %s".format(pinchRatio, extCount, activeMode.name))
        invalidate()
    }

    fun onHandLost() {
        val now = System.nanoTime()
        if (mode != Mode.NO_HAND && now - lastSeenNs < lostGraceNs) return
        endStroke()
        pinching = false
        zoomStartHandsDist = 0f
        candidateFrames = 0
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

        val newStrokes = ArrayList<Stroke>()
        for (s in strokes) {
            var currentSubPoints: ArrayList<PointF>? = null
            for (p in s.points) {
                val dist = hypot(p.x - wx, p.y - wy)
                if (dist < r) {
                    if (currentSubPoints != null && currentSubPoints.isNotEmpty()) {
                        val sub = Stroke(s.color, s.width, s.brush)
                        for (sp in currentSubPoints) sub.add(sp.x, sp.y)
                        newStrokes.add(sub)
                        currentSubPoints = null
                    }
                } else {
                    if (currentSubPoints == null) {
                        currentSubPoints = ArrayList()
                    }
                    currentSubPoints.add(p)
                }
            }
            if (currentSubPoints != null && currentSubPoints.isNotEmpty()) {
                val sub = Stroke(s.color, s.width, s.brush)
                for (sp in currentSubPoints) sub.add(sp.x, sp.y)
                newStrokes.add(sub)
            }
        }
        strokes.clear()
        strokes.addAll(newStrokes)
        for (s in strokes) s.rebuildPath()
    }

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
            Mode.PAN -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = 5f
                cursorPaint.color = Color.rgb(255, 152, 0)
                cursorPaint.alpha = 230
                canvas.drawCircle(cursorX, cursorY, 35f, cursorPaint)
            }
            Mode.ZOOM -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = 5f
                cursorPaint.color = Color.rgb(0, 150, 136)
                cursorPaint.alpha = 230
                canvas.drawCircle(cursorX, cursorY, 50f, cursorPaint)
                textPaint.color = fg
                canvas.drawText("%.1fx".format(viewScale), cursorX, cursorY - 70f, textPaint)
            }
        }
    }
}
