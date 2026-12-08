package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** One resize gesture on a captured window. All callers supply rays in the same scene space. */
internal class TwoHandWindowResize {
    companion object {
        const val MAX_PIXELS = 6144
    }

    enum class Side { LEFT, RIGHT }
    enum class Input { HAND, CONTROLLER, DEBUG }
    data class Source(val side: Side, val input: Input, val id: Long)
    data class Ray(val origin: Vector3, val direction: Vector3)
    data class Size(val width: Int, val height: Int, val physical: WindowPhysicalSize)
    data class Limit(val width: Int = MAX_PIXELS, val height: Int = MAX_PIXELS)
    data class Window(val key: InputWindowKey, val pose: Pose, val size: Size, val limit: Limit = Limit())
    enum class CancelReason {
        TRACKING_LOST, RELEASED_BEFORE_PREVIEW, UNCHANGED_SIZE, INVALID_RAY, INVALID_SIZE,
    }

    sealed interface Change {
        data class Preview(val window: Window, val size: Size) : Change
        data class Commit(val window: Window, val size: Size) : Change
        data class Cancel(val window: Window, val reason: CancelReason) : Change
    }

    private data class Point(val x: Float, val y: Float) {
        fun separation(other: Point) = Point(abs(x - other.x), abs(y - other.y))
    }

    private var window: Window? = null
    private val rays = mutableMapOf<Source, Ray>()
    private var start: Point? = null
    private var preview: Size? = null
    val target: InputWindowKey? get() = window?.key
    fun holds(source: Source): Boolean = source in rays

    fun press(source: Source, ray: Ray, hit: Window, capturedByGrip: Boolean = false): Change.Preview? {
        if (source.id <= 0 || rays.size == 2 || rays.keys.any { it.side == source.side || it.input != source.input }) {
            return null
        }
        val captured = window ?: hit
        if (captured.key != hit.key || !captured.size.valid()) return null
        val point = intersect(captured.pose, ray) ?: return null
        if (!capturedByGrip && (abs(point.x) > captured.size.physical.width / 2 ||
            abs(point.y) > captured.size.physical.height / 2)) return null
        if (rays.isEmpty()) {
            window = captured
            rays[source] = ray
            return null
        }
        val other = intersect(captured.pose, rays.values.single()) ?: return null
        rays[source] = ray
        start = point.separation(other)
        preview = captured.size
        return Change.Preview(captured, captured.size)
    }

    fun move(source: Source, ray: Ray): Change? {
        val captured = window ?: return null
        if (source !in rays) return null
        val point = intersect(captured.pose, ray) ?: return cancel(captured, CancelReason.INVALID_RAY)
        rays[source] = ray
        val initial = start ?: return null
        val other = intersect(captured.pose, rays.entries.single { it.key != source }.value)
            ?: return cancel(captured, CancelReason.INVALID_RAY)
        val distance = point.separation(other)
        val size = captured.size.resizeBy(distance.x - initial.x, distance.y - initial.y, captured.limit)
            ?: return cancel(captured, CancelReason.INVALID_SIZE)
        preview = size
        return Change.Preview(captured, size)
    }

    fun release(source: Source): Change? {
        val captured = window ?: return null
        if (source !in rays) return null
        val size = preview
        clear()
        return when (size) {
            null -> Change.Cancel(captured, CancelReason.RELEASED_BEFORE_PREVIEW)
            captured.size -> Change.Cancel(captured, CancelReason.UNCHANGED_SIZE)
            else -> Change.Commit(captured, size)
        }
    }

    fun trackingLost(source: Source): Change.Cancel? =
        window?.takeIf { source in rays }?.let { cancel(it, CancelReason.TRACKING_LOST) }

    private fun cancel(window: Window, reason: CancelReason): Change.Cancel {
        clear()
        return Change.Cancel(window, reason)
    }

    fun cancel() = clear()

    private fun clear() {
        window = null
        rays.clear()
        start = null
        preview = null
    }

    private fun intersect(pose: Pose, ray: Ray): Point? {
        val local = pose.inverse()
        val origin = local * ray.origin
        val direction = local * (ray.origin + ray.direction) - origin
        if (!direction.z.isFinite() || abs(direction.z) < .000001f) return null
        val along = -origin.z / direction.z
        if (!along.isFinite() || along < 0f) return null
        val point = origin + direction * along
        return Point(point.x, point.y).takeIf { it.x.isFinite() && it.y.isFinite() }
    }

    private fun Size.valid() = width > 0 && height > 0 && physical.valid()

    private fun Size.resizeBy(x: Float, y: Float, limit: Limit): Size? {
        if (x == 0f && y == 0f) return this
        val horizontal = axis(width, physical.width, x, 320, limit.width) ?: return null
        val vertical = axis(height, physical.height, y, 200, limit.height) ?: return null
        return Size(horizontal.first, vertical.first, WindowPhysicalSize(horizontal.second, vertical.second))
    }

    private fun axis(pixels: Int, meters: Float, delta: Float, minimum: Int, maximum: Int): Pair<Int, Float>? {
        val metersPerPixel = meters.toDouble() / pixels
        val low = maxOf(minimum, ceil(.25 / metersPerPixel).toInt())
        val high = minOf(maximum, MAX_PIXELS, floor(WindowPhysicalSize.MAX_METERS / metersPerPixel).toInt())
        if (low > high) return null
        val value = ((meters.toDouble() + delta) / metersPerPixel)
            .coerceIn(low.toDouble(), high.toDouble()).roundToInt()
        return value to (value * metersPerPixel).toFloat()
    }
}
