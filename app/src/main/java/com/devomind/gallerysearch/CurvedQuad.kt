package com.devomind.gallerysearch

import kotlin.math.hypot
import kotlin.math.max

/**
 * A four-sided perspective frame whose edges may bow.
 *
 * The four corners are the frame. Each edge may also carry interior points, in order along the
 * edge: top TL→TR, right TR→BR, bottom BL→BR, left TL→BL. The edge is a Catmull-Rom curve through
 * its corners and points, so dragging one point bends that side smoothly.
 *
 * [sourceAt] is the transfinite (Coons) patch that interpolates all four boundary curves. It lets a
 * frame that follows a curved page be flattened into a rectangle instead of only the four-corner
 * homography. A frame whose points still sit on their chords reports [hasCurves] = false, so the
 * caller keeps the exact projective correction for an ordinary straight quad.
 *
 * Pure Kotlin on purpose: the curve and patch arithmetic is worth unit-testing rather than tapping.
 */
class CurvedQuad(
    val tl: Pt,
    val tr: Pt,
    val br: Pt,
    val bl: Pt,
    interior: List<List<Pt>> = emptyList()
) {
    data class Pt(val x: Float, val y: Float)

    private val topInterior = interior.getOrElse(0) { emptyList() }
    private val rightInterior = interior.getOrElse(1) { emptyList() }
    private val bottomInterior = interior.getOrElse(2) { emptyList() }
    private val leftInterior = interior.getOrElse(3) { emptyList() }

    val top = Edge(listOf(tl) + topInterior + listOf(tr))
    val right = Edge(listOf(tr) + rightInterior + listOf(br))
    /** Bottom runs left→right, matching the top's u direction for the Coons patch. */
    val bottom = Edge(listOf(bl) + bottomInterior + listOf(br))
    val left = Edge(listOf(tl) + leftInterior + listOf(bl))

    /** Arc lengths of the flattened output, in source pixels. */
    val width: Float = max(top.length, bottom.length)
    val height: Float = max(left.length, right.length)

    /** True when at least one edge's points pull it off its corner-to-corner chord. */
    val hasCurves: Boolean =
        bows(tl, tr, topInterior) ||
            bows(tr, br, rightInterior) ||
            bows(bl, br, bottomInterior) ||
            bows(tl, bl, leftInterior)

    /**
     * Source position for normalized output coordinates ([u] across, [v] down).
     *
     * Coons: top/bottom interpolate across u, left/right down v, minus the bilinear corner term
     * that would otherwise be counted twice.
     */
    fun sourceAt(u: Float, v: Float): Pt {
        val uc = u.coerceIn(0f, 1f)
        val vc = v.coerceIn(0f, 1f)
        val t = top.pointAt(uc)
        val b = bottom.pointAt(uc)
        val l = left.pointAt(vc)
        val r = right.pointAt(vc)
        val bilinearX =
            (1 - uc) * (1 - vc) * tl.x + uc * (1 - vc) * tr.x +
                (1 - uc) * vc * bl.x + uc * vc * br.x
        val bilinearY =
            (1 - uc) * (1 - vc) * tl.y + uc * (1 - vc) * tr.y +
                (1 - uc) * vc * bl.y + uc * vc * br.y
        return Pt(
            (1 - vc) * t.x + vc * b.x + (1 - uc) * l.x + uc * r.x - bilinearX,
            (1 - vc) * t.y + vc * b.y + (1 - uc) * l.y + uc * r.y - bilinearY
        )
    }

    /** One boundary curve, sampled and indexed by arc length so opposite edges align by distance. */
    class Edge(control: List<Pt>) {
        val samples: List<Pt> = sample(control)
        private val cumulative = FloatArray(samples.size).also { lengths ->
            for (i in 1 until samples.size) {
                lengths[i] = lengths[i - 1] + hypot(
                    (samples[i].x - samples[i - 1].x).toDouble(),
                    (samples[i].y - samples[i - 1].y).toDouble()
                ).toFloat()
            }
        }

        val length: Float = if (cumulative.isEmpty()) 0f else cumulative.last()

        /** Point at normalized arc length [t] (0 = start, 1 = end). */
        fun pointAt(t: Float): Pt {
            if (samples.isEmpty()) return Pt(0f, 0f)
            if (samples.size == 1 || length <= 0f) return samples.first()
            val target = t.coerceIn(0f, 1f) * length
            var lo = 0
            var hi = cumulative.lastIndex
            while (lo + 1 < hi) {
                val mid = (lo + hi) / 2
                if (cumulative[mid] <= target) lo = mid else hi = mid
            }
            val span = cumulative[hi] - cumulative[lo]
            val f = if (span <= 1e-6f) 0f else (target - cumulative[lo]) / span
            return Pt(
                samples[lo].x + (samples[hi].x - samples[lo].x) * f,
                samples[lo].y + (samples[hi].y - samples[lo].y) * f
            )
        }
    }

    companion object {
        /** Samples per control segment; enough that a 32-cell warp mesh reads as a smooth curve. */
        const val SEGMENT_STEPS = 12

        /** Catmull-Rom through [control], with the end tangents mirrored from the first/last chord. */
        fun sample(control: List<Pt>, steps: Int = SEGMENT_STEPS): List<Pt> {
            if (control.size < 2) return control
            if (control.size == 2) return listOf(control[0], control[1])
            val out = ArrayList<Pt>((control.size - 1) * steps + 1)
            for (i in 0 until control.size - 1) {
                val p1 = control[i]
                val p2 = control[i + 1]
                val p0 = if (i == 0) {
                    Pt(2 * p1.x - p2.x, 2 * p1.y - p2.y)
                } else {
                    control[i - 1]
                }
                val p3 = if (i + 2 >= control.size) {
                    Pt(2 * p2.x - p1.x, 2 * p2.y - p1.y)
                } else {
                    control[i + 2]
                }
                for (s in 0 until steps) {
                    out += catmullRom(p0, p1, p2, p3, s.toFloat() / steps)
                }
            }
            out += control.last()
            return out
        }

        fun distanceToSegment(p: Pt, a: Pt, b: Pt): Float {
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len2 = dx * dx + dy * dy
            if (len2 <= 1e-6f) return hypot((p.x - a.x).toDouble(), (p.y - a.y).toDouble()).toFloat()
            val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0f, 1f)
            return hypot((p.x - (a.x + t * dx)).toDouble(), (p.y - (a.y + t * dy)).toDouble()).toFloat()
        }

        private fun catmullRom(p0: Pt, p1: Pt, p2: Pt, p3: Pt, t: Float): Pt {
            val t2 = t * t
            val t3 = t2 * t
            return Pt(
                0.5f * (
                    2 * p1.x + (-p0.x + p2.x) * t +
                        (2 * p0.x - 5 * p1.x + 4 * p2.x - p3.x) * t2 +
                        (-p0.x + 3 * p1.x - 3 * p2.x + p3.x) * t3
                    ),
                0.5f * (
                    2 * p1.y + (-p0.y + p2.y) * t +
                        (2 * p0.y - 5 * p1.y + 4 * p2.y - p3.y) * t2 +
                        (-p0.y + 3 * p1.y - 3 * p2.y + p3.y) * t3
                    )
            )
        }

        private fun bows(a: Pt, b: Pt, interior: List<Pt>): Boolean =
            interior.any { distanceToSegment(it, a, b) > 0.5f }
    }
}
