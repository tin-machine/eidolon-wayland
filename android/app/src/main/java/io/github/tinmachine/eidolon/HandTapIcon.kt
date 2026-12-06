package io.github.tinmachine.eidolon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.createBitmap
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.DepthTest
import com.meta.spatial.runtime.DepthWrite
import com.meta.spatial.runtime.MaterialSidedness
import com.meta.spatial.runtime.SamplerConfig
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.SceneMaterial
import com.meta.spatial.runtime.SceneMesh
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.SceneTexture
import com.meta.spatial.toolkit.Hittable
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Visible
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class HandTapIconSource(
    val host: String,
    val app: String,
    val label: String,
    val fallback: String,
    val hash: String?,
    val png: String?,
    val hostStatus: String? = null,
)

private const val ICON_TILE_SIZE = 128
private const val ICON_ATLAS_SIZE = 2 * ICON_TILE_SIZE

internal data class HandTapIconCell(val side: WristSide, val region: HandTapRegion) {
    val x get() = side.ordinal * ICON_TILE_SIZE
    val y get() = region.ordinal * ICON_TILE_SIZE

    fun textureCoordinates(): FloatArray {
        // Inset by half a texel so filtering cannot sample the next cell.
        val left = (x + .5f) / ICON_ATLAS_SIZE
        val top = (y + .5f) / ICON_ATLAS_SIZE
        val right = (x + ICON_TILE_SIZE - .5f) / ICON_ATLAS_SIZE
        val bottom = (y + ICON_TILE_SIZE - .5f) / ICON_ATLAS_SIZE
        return floatArrayOf(left, top, right, top, right, bottom, left, bottom)
    }
}

/** Allocated once per guide. All four labels commit their pixels in a single texture update. */
internal class HandTapIconAtlas : AutoCloseable {
    private val pixels = createBitmap(ICON_ATLAS_SIZE, ICON_ATLAS_SIZE)
    private val buffer = ByteBuffer.allocateDirect(pixels.rowBytes * ICON_ATLAS_SIZE)
    private val canvas = Canvas(pixels)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 22f
        textAlign = Paint.Align.CENTER
    }
    private val texture = SceneTexture(
        ICON_ATLAS_SIZE, ICON_ATLAS_SIZE, 1, SamplerConfig(), Color.valueOf(Color.TRANSPARENT),
    )
    private val material: SceneMaterial
    private var dirty = false

    init {
        val ink = try {
            SceneMaterial(texture, AlphaMode.PREMULTIPLIED, SceneMaterial.UNLIT_SHADER)
        } catch (error: Exception) {
            texture.destroy()
            pixels.recycle()
            throw error
        }
        try {
            ink.setUnlit(true)
            ink.setSidedness(MaterialSidedness.DOUBLE_SIDED)
            ink.setDepthTest(DepthTest.ALWAYS)
            ink.setDepthWrite(DepthWrite.DISABLE)
        } catch (error: Exception) {
            ink.destroy()
            texture.destroy()
            pixels.recycle()
            throw error
        }
        material = ink
    }

    fun createMesh(cell: HandTapIconCell): SceneMesh = SceneMesh.meshWithMaterials(
        // The front face points toward the viewer, as with the window mode badge.
        floatArrayOf(-.55f, .55f, 0f, .55f, .55f, 0f, .55f, -.55f, 0f, -.55f, -.55f, 0f),
        floatArrayOf(0f, 0f, -1f, 0f, 0f, -1f, 0f, 0f, -1f, 0f, 0f, -1f),
        cell.textureCoordinates(),
        IntArray(4) { Color.WHITE }, intArrayOf(0, 1, 2, 0, 2, 3), intArrayOf(0, 6),
        arrayOf(material), true,
    )

    fun draw(cell: HandTapIconCell, source: HandTapIconSource, appIcon: Bitmap?) {
        val saved = canvas.save()
        try {
            canvas.translate(cell.x.toFloat(), cell.y.toFloat())
            canvas.clipRect(0, 0, ICON_TILE_SIZE, ICON_TILE_SIZE)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            drawLabel(source, appIcon)
        } finally {
            canvas.restoreToCount(saved)
        }
        dirty = true
    }

    private fun drawLabel(source: HandTapIconSource, appIcon: Bitmap?) {
        val iconSize = 84f
        val center = ICON_TILE_SIZE / 2f
        val iconY = 46f
        if (appIcon == null) {
            val radius = iconSize / 2f
            paint.color = 0xff20303f.toInt()
            canvas.drawRoundRect(center - radius, iconY - radius, center + radius, iconY + radius, 18f, 18f, paint)
            paint.color = Color.WHITE
            paint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            paint.textSize = 52f
            paint.textAlign = Paint.Align.CENTER
            val baseline = iconY - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(launcherIcon(source.fallback), center, baseline, paint)
        } else {
            val scale = iconSize / maxOf(appIcon.width, appIcon.height)
            val halfWidth = appIcon.width * scale / 2
            val halfHeight = appIcon.height * scale / 2
            canvas.drawBitmap(appIcon, null, RectF(
                center - halfWidth, iconY - halfHeight, center + halfWidth, iconY + halfHeight,
            ), paint)
        }
        paint.color = 0xff20303f.toInt()
        canvas.drawRoundRect(1f, 92f, ICON_TILE_SIZE - 1f, 126f, 8f, 8f, paint)
        fun caption(text: String, y: Float, size: Float) {
            captionPaint.textSize = size
            val singleLine = text.replace('\n', ' ').replace('\r', ' ')
            val clipped = TextUtils.ellipsize(singleLine, captionPaint, ICON_TILE_SIZE - 10f, TextUtils.TruncateAt.END)
            val baseline = y - (captionPaint.ascent() + captionPaint.descent()) / 2f
            canvas.drawText(clipped, 0, clipped.length, center, baseline, captionPaint)
        }
        val status = source.hostStatus
        caption(source.label, if (status == null) 109f else 100f, if (status == null) 20f else 17f)
        if (status != null) caption(status, 118f, 14f)
    }

    fun flush() {
        if (!dirty) return
        buffer.clear()
        pixels.copyPixelsToBuffer(buffer)
        buffer.rewind()
        texture.update(buffer, ICON_ATLAS_SIZE, ICON_ATLAS_SIZE, pixels.rowBytes)
        dirty = false
    }

    override fun close() {
        material.destroy()
        texture.destroy()
        pixels.recycle()
    }
}

/** The marker owns one reusable, non-interactive quad. Only changes to the image upload pixels. */
internal class HandTapIcon(
    scene: Scene,
    private val objects: SceneObjectSystem,
    private val scope: CoroutineScope,
    private val context: Context,
    private val atlas: HandTapIconAtlas,
    private val cell: HandTapIconCell,
) : AutoCloseable {
    private var mesh: SceneMesh? = null
    private var entity: Entity? = null
    private var obj: SceneObject? = null
    private var visible = false
    private var source: HandTapIconSource? = null
    private var bitmap: Bitmap? = null
    private var loading: Job? = null
    private var redraw = false
    private var lastRadius = 0f

    init {
        try {
            val quad = atlas.createMesh(cell)
            mesh = quad
            val owner = Entity.create(listOf(Hittable(MeshCollision.NoCollision), Visible(false)))
            entity = owner
            val node = SceneObject(scene, quad, "eidolon-hand-tap-icon-${cell.side.name}-${cell.region.name}", owner)
            obj = node
            node.setIsVisible(false)
            objects.addSceneObject(owner, CompletableFuture.completedFuture(node))
        } catch (error: Exception) {
            runCatching { close() }
            throw error
        }
    }

    fun draw(next: HandTapIconSource, pose: Pose, radius: Float) {
        if (source != next) {
            // A cache hit must still belong to this app. Invalidation takes effect on this frame.
            val old = source
            val sameImage = old != null && old.host == next.host && old.app == next.app &&
                old.hash == next.hash && old.png == next.png
            source = next
            if (!sameImage) {
                loading?.cancel()
                bitmap = null
                val hash = next.hash
                if (hash != null) loading = scope.launch {
                    bitmap = withContext(Dispatchers.IO) {
                        LauncherIconCache.read(context, next.host, hash, next.png)
                    }
                    redraw = true
                }
            }
            redraw = true
        }
        if (redraw) {
            atlas.draw(cell, next, bitmap)
            redraw = false
        }
        val node = checkNotNull(obj)
        node.setPosition(pose.t)
        node.setRotationQuat(pose.q)
        if (lastRadius != radius) {
            node.setScale(Vector3(radius))
            lastRadius = radius
        }
        if (!visible) {
            entity?.setComponent(Visible(true))
            node.setIsVisible(true)
        }
        visible = true
    }

    fun hide() {
        if (visible) {
            entity?.setComponent(Visible(false))
            obj?.setIsVisible(false)
        }
        visible = false
    }

    override fun close() {
        loading?.cancel()
        loading = null
        bitmap = null
        entity?.let { objects.removeSceneObject(it) }
        obj?.let { it.setIsVisible(false); it.destroy(); obj = null }
        entity?.destroy()
        entity = null
        mesh?.destroy()
        mesh = null
    }
}
