package com.devomind.gallerysearch

/**
 * The triangle mesh that flattens a [CurvedQuad] into an `outW × outH` rectangle.
 *
 * Output vertex (i, j) sits on a uniform grid and carries the Coons patch sample at
 * (i/[CELLS], j/[CELLS]) as its texture coordinate, in source-bitmap pixels.
 *
 * Built away from `Canvas` because `Canvas.drawVertices` takes the **number of float values** as
 * its `vertexCount`, not the number of vertices. Passing the vertex count silently draws only the
 * first half of the mesh and folds the rest, so that invariant is worth a unit test rather than a
 * device.
 */
object PerspectiveMesh {

    /** Cells per side. 32 keeps a bowed edge smooth without a large buffer. */
    const val CELLS = 32

    class Mesh(
        /** x, y pairs in output pixels. */
        val verts: FloatArray,
        /** u, v pairs in source pixels, one per vertex. */
        val texs: FloatArray,
        /** Triangle indices into the logical vertices. */
        val indices: ShortArray
    ) {
        /** Logical vertices, which is what [indices] address. */
        val vertexCount: Int get() = verts.size / 2

        /**
         * The value `Canvas.drawVertices` calls `vertexCount`: the number of floats in the vertex
         * array, not the number of vertices. It is always even.
         */
        val vertexValueCount: Int get() = verts.size
    }

    fun build(quad: CurvedQuad, outW: Int, outH: Int): Mesh {
        val side = CELLS + 1
        val verts = FloatArray(side * side * 2)
        val texs = FloatArray(side * side * 2)
        for (j in 0..CELLS) {
            val v = j.toFloat() / CELLS
            for (i in 0..CELLS) {
                val u = i.toFloat() / CELLS
                val at = (j * side + i) * 2
                verts[at] = u * outW
                verts[at + 1] = v * outH
                val s = quad.sourceAt(u, v)
                texs[at] = s.x
                texs[at + 1] = s.y
            }
        }

        val indices = ShortArray(CELLS * CELLS * 6)
        var k = 0
        for (j in 0 until CELLS) {
            for (i in 0 until CELLS) {
                val a = (j * side + i).toShort()
                val b = (j * side + i + 1).toShort()
                val c = ((j + 1) * side + i).toShort()
                val d = ((j + 1) * side + i + 1).toShort()
                indices[k++] = a; indices[k++] = b; indices[k++] = c
                indices[k++] = b; indices[k++] = d; indices[k++] = c
            }
        }
        return Mesh(verts, texs, indices)
    }
}
