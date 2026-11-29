package com.devomind.gallerysearch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mesh invariants `Canvas.drawVertices` depends on. The one that broke the first cut: its
 * `vertexCount` parameter is the number of floats in the vertex array, not the number of vertices.
 * Passing 33×33 = 1089 (odd) instead of 2178 made Skia draw only the top half of the mesh and fold
 * the rest.
 */
class PerspectiveMeshTest {

    private val quad = CurvedQuad(
        CurvedQuad.Pt(0f, 0f),
        CurvedQuad.Pt(100f, 0f),
        CurvedQuad.Pt(100f, 200f),
        CurvedQuad.Pt(0f, 200f),
        listOf(listOf(CurvedQuad.Pt(50f, -10f)), emptyList(), emptyList(), emptyList())
    )

    @Test
    fun `vertex count is the float value count, not the vertex count`() {
        val mesh = PerspectiveMesh.build(quad, 100, 200)
        val side = PerspectiveMesh.CELLS + 1

        assertEquals(side * side * 2, mesh.vertexValueCount)
        assertEquals(0, mesh.vertexValueCount % 2)
        assertEquals(side * side, mesh.vertexCount)
        assertEquals(mesh.verts.size, mesh.texs.size)
    }

    @Test
    fun `indices cover the full grid and stay inside the vertex range`() {
        val mesh = PerspectiveMesh.build(quad, 100, 200)

        assertEquals(PerspectiveMesh.CELLS * PerspectiveMesh.CELLS * 6, mesh.indices.size)
        assertEquals(0, mesh.indices.minOrNull()!!.toInt())
        assertEquals(mesh.vertexCount - 1, mesh.indices.maxOrNull()!!.toInt())
        // The far corner is only referenced when the index grid spans the whole side.
        assertTrue(mesh.indices.contains((mesh.vertexCount - 1).toShort()))
    }

    @Test
    fun `output grid spans the rectangle and carries the quad corners as texture`() {
        val mesh = PerspectiveMesh.build(quad, 100, 200)
        val last = mesh.vertexCount - 1

        assertEquals(0f, mesh.verts[0], 0.01f)
        assertEquals(0f, mesh.verts[1], 0.01f)
        assertEquals(100f, mesh.verts[last * 2], 0.01f)
        assertEquals(200f, mesh.verts[last * 2 + 1], 0.01f)

        assertEquals(quad.tl.x, mesh.texs[0], 0.01f)
        assertEquals(quad.tl.y, mesh.texs[1], 0.01f)
        assertEquals(quad.br.x, mesh.texs[last * 2], 0.01f)
        assertEquals(quad.br.y, mesh.texs[last * 2 + 1], 0.01f)
    }
}
