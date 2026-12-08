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
import kotlin.math.hypot
import kotlin.math.max

/**
 * Canvas that turns hand landmarks into drawing.
 *
 * Gestures:
 *  - PINCH (thumb + index together)  -> draw
 *  - PEACE sign (index + middle up)  -> erase strokes under the cursor
 *  - anything else                   -> hover (cursor only)
 */
class DrawingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { NO_HAND, HOVER, DRAW, ERASE }
    enum class Brush(val label: String) {
        PEN("Pen"), MARKER("Marker"), NEON("Neon"), RAINBOW("Rainbow")
    }

    private class Stroke(val color: Int, val width: Float, val brush: Brush) {
        val points = ArrayList<PointF>()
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
    var onModeChanged: ((Mode) -> Unit)? = null

    private val strokes = ArrayList<Stroke>()
    private var current: Stroke? = null
    private var mode = Mode.NO_HAND
    private var pinching = false

    private var cursorX = 0f
    private var cursorY = 0f

    private val filterX = OneEuroFilter()
    private val filterY = OneEuroFilter()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // ---- Gesture thresholds (relative to palm size). Tune these on a real device. ----
    private val pinchOn = 0.25f
    private val pinchOff = 0.40f
    private val eraseRadius = 45f
    private val minPointDistance = 3f

    // ---------------------------------------------------------------- hand input

    fun onHand(lm: List<NormalizedLandmark>, imgW: Int, imgH: Int) {
        if (width == 0 || height == 0 || lm.size < 21) return

        fun px(i: Int) = lm[i].x() * imgW
        fun py(i: Int) = lm[i].y() * imgH
        fun dist(a: Int, b: Int) = hypot(px(a) - px(b), py(a) - py(b))
        fun extended(tip: Int, pip: Int) = dist(0, tip) > dist(0, pip) * 1.05f

        val palm = max(dist(0, 9), 1f)
        val pinchRatio = dist(4, 8) / palm
        pinching = if (pinching) pinchRatio < pinchOff else pinchRatio < pinchOn

        val peace = extended(8, 6) && extended(12, 10) && !extended(16, 14) && !extended(20, 18)

        val newMode = when {
            pinching -> Mode.DRAW
            peace -> Mode.ERASE
            else -> Mode.HOVER
        }

        // Cursor position in image pixels: midpoint of thumb+index (or index+middle for erase).
        val (a, b) = if (newMode == Mode.ERASE) 8 to 12 else 4 to 8
        val ix = (px(a) + px(b)) / 2f
        val iy = (py(a) + py(b)) / 2f

        // Map image pixels -> view pixels (matches PreviewView FILL_CENTER).
        val scale = max(width / imgW.toFloat(), height / imgH.toFloat())
        val offX = (width - imgW * scale) / 2f
        val offY = (height - imgH * scale) / 2f
        val t = System.nanoTime()
        cursorX = filterX.filter(ix * scale + offX, t)
        cursorY = filterY.filter(iy * scale + offY, t)

        setMode(newMode)

        when (newMode) {
            Mode.DRAW -> addDrawPoint()
            Mode.ERASE -> {
                endStroke()
                eraseAtCursor()
            }
            else -> endStroke()
        }
        invalidate()
    }

    fun onHandLost() {
        endStroke()
        pinching = false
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
        val s = current ?: Stroke(brushColor, brushWidth, brush).also {
            current = it
            strokes.add(it)
        }
        val last = s.points.lastOrNull()
        if (last == null || hypot(cursorX - last.x, cursorY - last.y) >= minPointDistance) {
            s.add(cursorX, cursorY)
        }
    }

    private fun endStroke() {
        current = null
    }

    private fun eraseAtCursor() {
        strokes.removeAll { s ->
            s.points.any { hypot(it.x - cursorX, it.y - cursorY) < eraseRadius }
        }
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

    // ---------------------------------------------------------------- rendering

    override fun onDraw(canvas: Canvas) {
        for (s in strokes) drawStroke(canvas, s)
        drawCursor(canvas)
    }

    private fun drawStroke(canvas: Canvas, s: Stroke) {
        if (s.points.isEmpty()) return
        paint.style = Paint.Style.STROKE

        // A single point = a dot
        if (s.points.size == 1) {
            val p = s.points[0]
            paint.style = Paint.Style.FILL
            paint.color = s.color
            paint.alpha = 255
            canvas.drawCircle(p.x, p.y, s.width / 2f, paint)
            return
        }

        when (s.brush) {
            Brush.PEN -> {
                paint.color = s.color
                paint.alpha = 255
                paint.strokeWidth = s.width
                canvas.drawPath(s.path, paint)
            }
            Brush.MARKER -> {
                paint.color = s.color
                paint.alpha = 110
                paint.strokeWidth = s.width * 2.2f
                canvas.drawPath(s.path, paint)
            }
            Brush.NEON -> {
                paint.color = s.color
                paint.alpha = 40
                paint.strokeWidth = s.width * 3f
                canvas.drawPath(s.path, paint)
                paint.alpha = 90
                paint.strokeWidth = s.width * 1.8f
                canvas.drawPath(s.path, paint)
                paint.color = Color.WHITE
                paint.alpha = 255
                paint.strokeWidth = s.width * 0.7f
                canvas.drawPath(s.path, paint)
            }
            Brush.RAINBOW -> {
                paint.strokeWidth = s.width
                paint.alpha = 255
                val hsv = floatArrayOf(0f, 0.9f, 1f)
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
        when (mode) {
            Mode.NO_HAND -> return
            Mode.DRAW -> {
                cursorPaint.style = Paint.Style.FILL
                cursorPaint.color = brushColor
                cursorPaint.alpha = 200
                canvas.drawCircle(cursorX, cursorY, max(brushWidth / 2f, 8f), cursorPaint)
            }
            Mode.HOVER -> {
                cursorPaint.style = Paint.Style.STROKE
                cursorPaint.strokeWidth = 4f
                cursorPaint.color = Color.DKGRAY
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
        }
    }
}
