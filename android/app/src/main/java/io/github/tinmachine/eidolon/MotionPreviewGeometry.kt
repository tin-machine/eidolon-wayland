package io.github.tinmachine.eidolon

internal data class PreviewRectangle(
    val left: Float,
    val bottom: Float,
    val right: Float,
    val top: Float,
    val z: Float,
    val color: Int,
)

internal val previewWindowArtwork = listOf(
    PreviewRectangle(-.31f, -.194f, .31f, .194f, 0f, 0xff75ddeb.toInt()),
    PreviewRectangle(-.307f, -.190f, .307f, .190f, -.001f, 0xff173044.toInt()),
    PreviewRectangle(-.307f, .137f, .307f, .190f, -.002f, 0xff22516b.toInt()),
    PreviewRectangle(-.270f, .156f, -.228f, .172f, -.003f, 0xffb4f6ff.toInt()),
    PreviewRectangle(-.260f, .073f, .074f, .084f, -.004f, 0xffa1dae9.toInt()),
    PreviewRectangle(-.260f, .029f, .171f, .040f, -.005f, 0xff679eaf.toInt()),
    PreviewRectangle(-.260f, -.015f, -.020f, -.004f, -.006f, 0xff8fc6d7.toInt()),
    PreviewRectangle(-.260f, -.059f, .123f, -.048f, -.007f, 0xff679eaf.toInt()),
)

internal val closingWindowArtwork = listOf(
    PreviewRectangle(-.31f, -.194f, .31f, -.190f, 0f, 0xff86b4bf.toInt()),
    PreviewRectangle(-.31f, .190f, .31f, .194f, 0f, 0xff86b4bf.toInt()),
    PreviewRectangle(-.31f, -.190f, -.306f, .190f, 0f, 0xff86b4bf.toInt()),
    PreviewRectangle(.306f, -.190f, .31f, .190f, 0f, 0xff86b4bf.toInt()),
)

/** Unlit scene mesh backed by fixed-size arrays. Invisible faces have zero area. */
internal abstract class MotionPreviewGeometry(rectangles: List<PreviewRectangle>, triangleColors: IntArray = IntArray(0)) {
    protected val rectangleVertices = rectangles.size * 4
    val vertexCount = rectangleVertices + triangleColors.size * 3
    val positions = FloatArray(vertexCount * 3)
    val normals = FloatArray(positions.size) { if (it % 3 == 2) -1f else 0f }
    val uvs = FloatArray(vertexCount * 2)
    val colors = IntArray(vertexCount) {
        if (it < rectangleVertices) rectangles[it / 4].color else triangleColors[(it - rectangleVertices) / 3]
    }
    val indices = IntArray(rectangles.size * 6 + triangleColors.size * 3).apply {
        val quad = intArrayOf(0, 1, 2, 0, 2, 3)
        val end = rectangles.size * 6
        for (i in 0 until end) this[i] = (i / 6) * 4 + quad[i % 6]
        for (i in end until size) this[i] = rectangleVertices + i - end
    }

    abstract fun update(elapsedMs: Float): Boolean

    protected fun rectangle(index: Int, bounds: PreviewRectangle, left: Float = bounds.left, right: Float = bounds.right) {
        val first = index * 4
        if (left >= right) {
            positions.fill(0f, first * 3, (first + 4) * 3)
            return
        }
        vertex(first, left, bounds.top, bounds.z)
        vertex(first + 1, right, bounds.top, bounds.z)
        vertex(first + 2, right, bounds.bottom, bounds.z)
        vertex(first + 3, left, bounds.bottom, bounds.z)
    }

    protected fun windowUvs(index: Int, bounds: PreviewRectangle) {
        val left = .5f + bounds.left / .62f
        val right = .5f + bounds.right / .62f
        val top = .5f - bounds.top / .388f
        val bottom = .5f - bounds.bottom / .388f
        floatArrayOf(left, top, right, top, right, bottom, left, bottom).copyInto(uvs, index * 8)
    }

    protected fun rectangleOpacity(index: Int, color: Int, opacity: Float) {
        fun channel(shift: Int) = (((color ushr shift and 255) * opacity + .5f).toInt() shl shift)
        colors.fill(channel(24) or channel(16) or channel(8) or channel(0), index * 4, index * 4 + 4)
    }

    protected fun vertex(index: Int, x: Float, y: Float, z: Float) {
        val offset = index * 3
        positions[offset] = x
        positions[offset + 1] = y
        positions[offset + 2] = z
    }
}
