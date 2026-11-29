package com.devomind.gallerysearch

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure bitmap operations for the in-app editor. Each returns a NEW bitmap; callers own recycling of
 * the previous one via the editor's undo stack.
 */
object PhotoEditOps {

    private fun paint() = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun rotate(src: Bitmap, degrees: Float): Bitmap {
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    fun flipHorizontal(src: Bitmap): Bitmap {
        val m = Matrix().apply { preScale(-1f, 1f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /** Crops [src] to the given pixel rect (clamped to bounds). */
    fun crop(src: Bitmap, rect: Rect): Bitmap {
        val l = rect.left.coerceIn(0, src.width - 1)
        val t = rect.top.coerceIn(0, src.height - 1)
        val r = rect.right.coerceIn(l + 1, src.width)
        val b = rect.bottom.coerceIn(t + 1, src.height)
        return Bitmap.createBitmap(src, l, t, r - l, b - t)
    }

    /**
     * Perspective-corrects [src] using four source corners (in bitmap pixels, order TL, TR, BR, BL)
     * and warps the enclosed quad into an upright rectangle — deskews documents / photos of screens.
     *
     * [edges] holds interior points per side, in the same order as [CurvedQuad]: top TL→TR, right
     * TR→BR, bottom BL→BR, left TL→BL, each a flat `x, y` array in bitmap pixels. When they bow a
     * side off its chord the frame is flattened with a Coons patch; otherwise the exact four-corner
     * homography runs, so an ordinary straight quad is corrected exactly as before.
     */
    fun perspective(
        src: Bitmap,
        corners: FloatArray,
        edges: Array<FloatArray> = emptyArray()
    ): Bitmap {
        require(corners.size == 8)
        val curved = curvedQuad(corners, edges)
        if (curved == null || !curved.hasCurves) return perspectiveStraight(src, corners)
        return perspectiveCurved(src, curved) ?: perspectiveStraight(src, corners)
    }

    /**
     * Builds the curved frame from pixel-space corners and per-edge points, or null when the edges
     * are missing/malformed — a hand-built op from an older version has corners only.
     */
    private fun curvedQuad(corners: FloatArray, edges: Array<FloatArray>): CurvedQuad? {
        if (edges.size < 4) return null
        val interior = ArrayList<List<CurvedQuad.Pt>>(4)
        for (e in 0 until 4) {
            val arr = edges[e]
            if (arr.size % 2 != 0) return null
            interior += (0 until arr.size / 2).map { CurvedQuad.Pt(arr[it * 2], arr[it * 2 + 1]) }
        }
        return CurvedQuad(
            tl = CurvedQuad.Pt(corners[0], corners[1]),
            tr = CurvedQuad.Pt(corners[2], corners[3]),
            br = CurvedQuad.Pt(corners[4], corners[5]),
            bl = CurvedQuad.Pt(corners[6], corners[7]),
            interior = interior
        )
    }

    /**
     * Flattens a bowed frame into a rectangle.
     *
     * A homography cannot express a curved boundary, and `drawBitmapMesh` maps a uniform source
     * grid onto a uniform destination grid — the inverse of what a curved frame needs. So the
     * destination is a uniform [PerspectiveMesh] grid and each vertex samples the Coons patch at
     * its normalized position: [Canvas.drawVertices] with a [BitmapShader] then interpolates
     * between those exact samples.
     *
     * Returns null if drawing fails for a non-memory reason, so the caller can fall back to the
     * straight warp. Out-of-memory is rethrown: the full-resolution save already retries at a lower
     * decode sample, and silently saving a straight warp would be worse than a smaller curved one.
     */
    private fun perspectiveCurved(src: Bitmap, quad: CurvedQuad): Bitmap? = try {
        // Output is the longest opposite edges, capped at 2× the source area so a very bowed edge
        // cannot ask for an allocation several times the source. Uniform scaling keeps the aspect.
        val naturalW = quad.width.roundToInt().coerceAtLeast(1)
        val naturalH = quad.height.roundToInt().coerceAtLeast(1)
        val areaScale = sqrt(
            2.0 * src.width * src.height / (naturalW.toDouble() * naturalH)
        ).toFloat()
        val scale = minOf(1f, areaScale)
        val outW = (naturalW * scale).roundToInt().coerceAtLeast(1)
        val outH = (naturalH * scale).roundToInt().coerceAtLeast(1)

        val mesh = PerspectiveMesh.build(quad, outW, outH)
        val shader = BitmapShader(
            src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP
        )
        val p = paint().apply { this.shader = shader }
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        Canvas(out).drawVertices(
            Canvas.VertexMode.TRIANGLES,
            // Value count, not vertex count: see PerspectiveMesh.vertexValueCount.
            mesh.vertexValueCount,
            mesh.verts, 0,
            mesh.texs, 0,
            null, 0,
            mesh.indices, 0,
            mesh.indices.size,
            p
        )
        out
    } catch (oom: OutOfMemoryError) {
        throw oom
    } catch (t: Throwable) {
        null
    }

    /** The original four-corner projective correction, kept exact for frames that are not bowed. */
    private fun perspectiveStraight(src: Bitmap, corners: FloatArray): Bitmap {
        require(corners.size == 8)
        val tlx = corners[0]; val tly = corners[1]
        val trx = corners[2]; val tryy = corners[3]
        val brx = corners[4]; val bry = corners[5]
        val blx = corners[6]; val bly = corners[7]

        val widthTop = hypot((trx - tlx).toDouble(), (tryy - tly).toDouble())
        val widthBottom = hypot((brx - blx).toDouble(), (bry - bly).toDouble())
        val heightLeft = hypot((blx - tlx).toDouble(), (bly - tly).toDouble())
        val heightRight = hypot((brx - trx).toDouble(), (bry - tryy).toDouble())

        val outW = max(widthTop, widthBottom).roundToInt().coerceAtLeast(1)
        val outH = max(heightLeft, heightRight).roundToInt().coerceAtLeast(1)

        val dst = floatArrayOf(
            0f, 0f,
            outW.toFloat(), 0f,
            outW.toFloat(), outH.toFloat(),
            0f, outH.toFloat()
        )
        // Map source quad -> output rect. If the quad is degenerate, fall back to a bounding crop.
        val m = Matrix()
        if (!m.setPolyToPoly(corners, 0, dst, 0, 4)) {
            val left = minOf(tlx, trx, brx, blx)
            val top = minOf(tly, tryy, bry, bly)
            val right = maxOf(tlx, trx, brx, blx)
            val bottom = maxOf(tly, tryy, bry, bly)
            return crop(src, Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt()))
        }

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val shader = BitmapShader(
            src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP
        ).apply { setLocalMatrix(m) }
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
        Canvas(out).drawRect(0f, 0f, outW.toFloat(), outH.toFloat(), p)
        return out
    }

    /** Bakes a brightness/contrast/saturation adjustment into a new bitmap. */
    fun applyColorMatrix(src: Bitmap, matrix: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val p = paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }
        Canvas(out).drawBitmap(src, 0f, 0f, p)
        return out
    }

    /**
     * Builds a color matrix from UI values.
     * @param brightness -100..100 (offset), @param contrast -100..100, @param saturation 0..200 (100 = normal)
     */
    fun colorMatrix(brightness: Float, contrast: Float, saturation: Float): ColorMatrix {
        val cm = ColorMatrix()
        cm.setSaturation((saturation / 100f).coerceIn(0f, 2f))

        val c = 1f + (contrast / 100f) // 0..2
        val t = (1f - c) * 128f
        cm.postConcat(
            ColorMatrix(
                floatArrayOf(
                    c, 0f, 0f, 0f, t,
                    0f, c, 0f, 0f, t,
                    0f, 0f, c, 0f, t,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
        val b = brightness
        cm.postConcat(
            ColorMatrix(
                floatArrayOf(
                    1f, 0f, 0f, 0f, b,
                    0f, 1f, 0f, 0f, b,
                    0f, 0f, 1f, 0f, b,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
        return cm
    }

    /** One-tap document look: strong contrast, lifted brightness, reduced colour for legible text. */
    fun documentMatrix(): ColorMatrix = colorMatrix(brightness = 12f, contrast = 42f, saturation = 35f)

    /**
     * A freehand stroke stored resolution-independently: [points] are x,y pairs normalized to
     * 0..1 of the image, and [widthFraction] is the stroke width as a fraction of image width — so
     * it can be replayed identically at any resolution.
     */
    class Stroke(val points: FloatArray, val color: Int, val widthFraction: Float)

    /** Draws normalized [strokes] onto a copy of [src] at its native resolution. */
    fun drawStrokes(src: Bitmap, strokes: List<Stroke>): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val w = out.width
        val h = out.height
        for (s in strokes) {
            if (s.points.size < 2) continue
            p.color = s.color
            p.strokeWidth = (s.widthFraction * w).coerceAtLeast(1f)
            val path = android.graphics.Path()
            path.moveTo(s.points[0] * w, s.points[1] * h)
            var i = 2
            while (i + 1 < s.points.size) {
                path.lineTo(s.points[i] * w, s.points[i + 1] * h)
                i += 2
            }
            if (s.points.size == 2) {
                // Single tap → dot.
                canvas.drawPoint(s.points[0] * w, s.points[1] * h, p.apply { style = Paint.Style.FILL })
                p.style = Paint.Style.STROKE
            } else {
                canvas.drawPath(path, p)
            }
        }
        return out
    }
}
