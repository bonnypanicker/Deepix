package com.devomind.gallerysearch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * Draggable perspective frame (order TL, TR, BR, BL) whose edges can bow.
 *
 * Tap an edge to add a point, drag it to bend that edge, double-tap it to remove it. The exported
 * [Boundary] carries the corners and the per-edge points, so [PhotoEditOps] can flatten a curved
 * frame instead of only applying the four-corner homography.
 */
class EditorQuadView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {
    private val accentColor = DesignTokens.accent(context)

    private sealed class Handle {
        data class Corner(val index: Int) : Handle()
        data class Point(val edge: Int, val index: Int) : Handle()
    }

    private class Insertion(val edge: Int, val index: Int, val x: Float, val y: Float)

    /** Corners plus the per-edge points, in image-relative coordinates. */
    class Boundary(val corners: FloatArray, val edges: Array<FloatArray>)

    private val bounds = RectF()
    private val pts = Array(4) { PointF() }

    /** Interior points per edge: 0 top (TL→TR), 1 right (TR→BR), 2 bottom (BL→BR), 3 left (TL→BL). */
    private val interior = Array(4) { mutableListOf<PointF>() }

    private var ready = false
    private var dragging: Handle? = null
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var pendingTap: Handle.Point? = null
    private var pendingTapTime = 0L

    /** Point created by the current gesture: its release must not arm a double-tap removal. */
    private var inserted: Handle.Point? = null

    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor; style = Paint.Style.STROKE; strokeWidth = dp(2f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22FFFFFF }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor; style = Paint.Style.FILL }
    private val knobRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = dp(2f)
    }
    private val pointFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL
    }
    private val pointRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor; style = Paint.Style.STROKE; strokeWidth = dp(2f)
    }

    private val cornerSlop = dp(28f)
    private val pointSlop = dp(22f)
    private val edgeSlop = dp(18f)
    private val moveSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val knobRadius = dp(8f)
    private val pointRadius = dp(6f)

    /** Source bitmap for the magnifier loupe shown while dragging a handle. */
    var magnifierSource: Bitmap? = null

    fun setImageBounds(r: RectF) {
        bounds.set(r)
        val ix = r.width() * 0.12f
        val iy = r.height() * 0.12f
        pts[0].set(r.left + ix, r.top + iy)
        pts[1].set(r.right - ix, r.top + iy)
        pts[2].set(r.right - ix, r.bottom - iy)
        pts[3].set(r.left + ix, r.bottom - iy)
        interior.forEach { it.clear() }
        pendingTap = null
        ready = true
        invalidate()
    }

    /** Corners plus every interior edge point, as 0..1 fractions of the image bounds. */
    fun normalizedBoundary(): Boundary? {
        if (bounds.width() <= 0f || bounds.height() <= 0f) return null
        val corners = FloatArray(8)
        for (i in 0 until 4) {
            corners[i * 2] = ((pts[i].x - bounds.left) / bounds.width()).coerceIn(0f, 1f)
            corners[i * 2 + 1] = ((pts[i].y - bounds.top) / bounds.height()).coerceIn(0f, 1f)
        }
        val edges = Array(4) { e ->
            val list = interior[e]
            FloatArray(list.size * 2) { i ->
                val p = list[i / 2]
                if (i % 2 == 0) {
                    ((p.x - bounds.left) / bounds.width()).coerceIn(0f, 1f)
                } else {
                    ((p.y - bounds.top) / bounds.height()).coerceIn(0f, 1f)
                }
            }
        }
        return Boundary(corners, edges)
    }

    override fun onDraw(canvas: Canvas) {
        if (!ready) return
        val path = boundaryPath()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, edge)

        for (p in pts) {
            canvas.drawCircle(p.x, p.y, knobRadius, knob)
            canvas.drawCircle(p.x, p.y, knobRadius, knobRing)
        }
        for (e in 0 until 4) {
            for (p in interior[e]) {
                canvas.drawCircle(p.x, p.y, pointRadius, pointFill)
                canvas.drawCircle(p.x, p.y, pointRadius, pointRing)
            }
        }

        // The loupe is for the four corners only; an edge point moves along a curve the user can
        // already see, so a magnifier there just covers the frame.
        val src = magnifierSource
        val corner = dragging as? Handle.Corner
        if (src != null && corner != null) {
            val p = pts[corner.index]
            EditorMagnifier.draw(
                canvas, src, bounds, p.x, p.y, resources.displayMetrics.density, accentColor
            )
        }
    }

    /**
     * The frame outline, each edge sampled from its Catmull-Rom curve.
     *
     * Interior points are stored along each edge's own direction (bottom BL→BR, left TL→BL), so the
     * outline walk reverses those two to close the loop without cutting across the frame.
     */
    private fun boundaryPath(): Path {
        val controls = edgeControls()
        val ordered = listOf(
            controls[0],
            controls[1],
            controls[2].asReversed(),
            controls[3].asReversed()
        )
        val path = Path()
        var started = false
        ordered.forEach { control ->
            val samples = CurvedQuad.sample(control.map { CurvedQuad.Pt(it.x, it.y) })
            for (p in samples) {
                if (!started) {
                    path.moveTo(p.x, p.y)
                    started = true
                } else {
                    path.lineTo(p.x, p.y)
                }
            }
        }
        path.close()
        return path
    }

    /** Edge control points in the same order as [interior]; bottom runs left→right. */
    private fun edgeControls(): List<List<PointF>> = listOf(
        listOf(pts[0]) + interior[0] + pts[1],
        listOf(pts[1]) + interior[1] + pts[2],
        listOf(pts[3]) + interior[2] + pts[2],
        listOf(pts[0]) + interior[3] + pts[3]
    )

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!ready) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                moved = false
                inserted = null

                val corner = nearestCorner(event.x, event.y)
                if (corner >= 0) {
                    pendingTap = null
                    dragging = Handle.Corner(corner)
                    return true
                }

                val point = nearestPoint(event.x, event.y)
                if (point != null) {
                    // A second tap on the same point (without dragging) removes it; see ACTION_UP.
                    dragging = point
                    return true
                }

                pendingTap = null
                val insertion = nearestEdgeInsertion(event.x, event.y) ?: return false
                interior[insertion.edge].add(insertion.index, PointF(insertion.x, insertion.y))
                val created = Handle.Point(insertion.edge, insertion.index)
                inserted = created
                dragging = created
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val handle = dragging ?: return false
                if (!moved && hypot(
                        (event.x - downX).toDouble(), (event.y - downY).toDouble()
                    ) > moveSlop
                ) {
                    moved = true
                    pendingTap = null
                }
                moveHandle(handle, event.x, event.y)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                val handle = dragging
                if (handle is Handle.Point && !moved && handle != inserted) {
                    val now = SystemClock.uptimeMillis()
                    if (pendingTap == handle && now - pendingTapTime <= DOUBLE_TAP_MS) {
                        removePoint(handle)
                        pendingTap = null
                    } else {
                        pendingTap = handle
                        pendingTapTime = now
                    }
                }
                inserted = null
                dragging = null
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                inserted = null
                dragging = null
                pendingTap = null
                return true
            }
        }
        return false
    }

    private fun moveHandle(handle: Handle, x: Float, y: Float) {
        val cx = x.coerceIn(bounds.left, bounds.right)
        val cy = y.coerceIn(bounds.top, bounds.bottom)
        when (handle) {
            is Handle.Corner -> pts[handle.index].set(cx, cy)
            is Handle.Point -> interior[handle.edge].getOrNull(handle.index)?.set(cx, cy)
        }
    }

    private fun removePoint(handle: Handle.Point) {
        val list = interior[handle.edge]
        if (handle.index in list.indices) list.removeAt(handle.index)
        invalidate()
    }

    private fun nearestCorner(x: Float, y: Float): Int {
        var best = -1
        var bestD = cornerSlop
        for (i in 0 until 4) {
            val d = hypot((x - pts[i].x).toDouble(), (y - pts[i].y).toDouble()).toFloat()
            if (d <= bestD) { bestD = d; best = i }
        }
        return best
    }

    private fun nearestPoint(x: Float, y: Float): Handle.Point? {
        var best: Handle.Point? = null
        var bestD = pointSlop
        for (e in 0 until 4) {
            interior[e].forEachIndexed { i, p ->
                val d = hypot((x - p.x).toDouble(), (y - p.y).toDouble()).toFloat()
                if (d <= bestD) {
                    bestD = d
                    best = Handle.Point(e, i)
                }
            }
        }
        return best
    }

    /**
     * Finds the nearest edge within [edgeSlop] and the spot where a new point belongs. The tap is
     * projected onto the sampled curve segment it fell nearest, so adding a point to an edge that is
     * already bowed leaves the outline where the user sees it instead of snapping back to the chord.
     */
    private fun nearestEdgeInsertion(x: Float, y: Float): Insertion? {
        var best: Insertion? = null
        var bestD = edgeSlop
        edgeControls().forEachIndexed { e, control ->
            val samples = CurvedQuad.sample(control.map { CurvedQuad.Pt(it.x, it.y) })
            for (i in 0 until samples.size - 1) {
                val a = samples[i]
                val b = samples[i + 1]
                val d = CurvedQuad.distanceToSegment(CurvedQuad.Pt(x, y), a, b)
                if (d <= bestD) {
                    val segment = (i / CurvedQuad.SEGMENT_STEPS).coerceAtMost(control.size - 2)
                    val t = projectFraction(x, y, a.x, a.y, b.x, b.y)
                    bestD = d
                    best = Insertion(
                        e,
                        segment,
                        (a.x + t * (b.x - a.x)).coerceIn(bounds.left, bounds.right),
                        (a.y + t * (b.y - a.y)).coerceIn(bounds.top, bounds.bottom)
                    )
                }
            }
        }
        return best
    }

    /** Where [x],[y] falls along a→b, clamped to the segment. */
    private fun projectFraction(
        x: Float, y: Float, ax: Float, ay: Float, bx: Float, by: Float
    ): Float {
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        return if (len2 <= 1e-6f) 0f else (((x - ax) * dx + (y - ay) * dy) / len2).coerceIn(0f, 1f)
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private companion object {
        const val DOUBLE_TAP_MS = 350L
    }
}
