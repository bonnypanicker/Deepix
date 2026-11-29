package com.devomind.gallerysearch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The curved frame's arithmetic, tested rather than tapped: a straight frame must stay exactly the
 * old four-corner quad, and a bowed one must move the warp with the visible curve.
 */
class CurvedQuadTest {

    private val tl = CurvedQuad.Pt(0f, 0f)
    private val tr = CurvedQuad.Pt(100f, 0f)
    private val br = CurvedQuad.Pt(100f, 100f)
    private val bl = CurvedQuad.Pt(0f, 100f)

    private fun straight() = CurvedQuad(tl, tr, br, bl)

    /** Top edge pulled [depth] pixels off the chord at its midpoint (negative = upwards). */
    private fun bulgeTop(depth: Float) = CurvedQuad(
        tl, tr, br, bl,
        listOf(
            listOf(CurvedQuad.Pt(50f, depth)),
            emptyList(),
            emptyList(),
            emptyList()
        )
    )

    @Test
    fun `straight frame keeps the four-corner size and centre`() {
        val q = straight()

        assertFalse(q.hasCurves)
        assertEquals(100f, q.width, 0.01f)
        assertEquals(100f, q.height, 0.01f)
        assertEquals(50f, q.sourceAt(0.5f, 0.5f).x, 0.01f)
        assertEquals(50f, q.sourceAt(0.5f, 0.5f).y, 0.01f)
    }

    @Test
    fun `output corners are the frame corners even when an edge bows`() {
        val q = bulgeTop(-20f)

        assertPt(tl, q.sourceAt(0f, 0f))
        assertPt(tr, q.sourceAt(1f, 0f))
        assertPt(br, q.sourceAt(1f, 1f))
        assertPt(bl, q.sourceAt(0f, 1f))
    }

    @Test
    fun `points still on their chord do not count as a curve`() {
        val q = CurvedQuad(
            tl, tr, br, bl,
            listOf(
                listOf(CurvedQuad.Pt(25f, 0f), CurvedQuad.Pt(75f, 0f)),
                emptyList(),
                emptyList(),
                emptyList()
            )
        )

        assertFalse(q.hasCurves)
        assertEquals(100f, q.width, 0.01f)
    }

    @Test
    fun `bulging the top moves the top boundary and lengthens the output`() {
        val q = bulgeTop(-20f)

        assertTrue(q.hasCurves)
        // v = 0 is the top boundary, so the warp follows the visible curve there.
        assertTrue("top boundary should bow upward", q.sourceAt(0.5f, 0f).y < -10f)
        // The arc through the bulge is longer than the 100px chord.
        assertTrue("output should widen to the arc", q.width > 100f)
        assertEquals(100f, q.height, 0.01f)
    }

    @Test
    fun `edge samples run corner to corner by arc length`() {
        val edge = CurvedQuad.Edge(listOf(tl, CurvedQuad.Pt(50f, -20f), tr))

        assertPt(tl, edge.pointAt(0f))
        assertPt(tr, edge.pointAt(1f))
        assertTrue(edge.length > 100f)

        val mid = edge.pointAt(0.5f)
        assertEquals(50f, mid.x, 0.5f)
        assertEquals(-20f, mid.y, 0.5f)
    }

    @Test
    fun `distance to a segment is perpendicular and clamps past the ends`() {
        assertEquals(5f, CurvedQuad.distanceToSegment(CurvedQuad.Pt(50f, 5f), tl, tr), 0.01f)
        assertEquals(10f, CurvedQuad.distanceToSegment(CurvedQuad.Pt(-10f, 0f), tl, tr), 0.01f)
    }

    private fun assertPt(expected: CurvedQuad.Pt, actual: CurvedQuad.Pt) {
        assertEquals(expected.x, actual.x, 0.01f)
        assertEquals(expected.y, actual.y, 0.01f)
    }
}
