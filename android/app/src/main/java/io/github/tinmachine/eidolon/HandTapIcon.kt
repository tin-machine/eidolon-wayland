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
)

/** The marker owns one reusable, non-interactive quad. Only changes to the image upload pixels. */
internal class HandTapIcon(
    scene: Scene,
    private val objects: SceneObjectSystem,
    private val scope: CoroutineScope,
    private val context: Context,
) : AutoCloseable {
    private val pixels = createBitmap(SIZE, SIZE)
    private val buffer = ByteBuffer.allocateDirect(pixels.rowBytes * SIZE)
    private val canvas = Canvas(pixels)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 22f
        textAlign = Paint.Align.CENTER
    }
    private var texture: SceneTexture? = null
    private var material: SceneMaterial? = null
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
            val image = SceneTexture(SIZE, SIZE, 1, SamplerConfig(), Color.valueOf(Color.TRANSPARENT))
            texture = image
            val ink = SceneMaterial(image, AlphaMode.PREMULTIPLIED, SceneMaterial.UNLIT_SHADER)
            material = ink
            ink.setUnlit(true)
            ink.setSidedness(MaterialSidedness.DOUBLE_SIDED)
            // The icon is a hand guide. The tracked hand's mesh can cover its center even while
            // the ring around the fingers stays visible.
            ink.setDepthTest(DepthTest.ALWAYS)
            ink.setDepthWrite(DepthWrite.DISABLE)
            val quad = SceneMesh.meshWithMaterials(
                // Use the same front face and UV convention as the viewer-facing window badge.
                floatArrayOf(-.55f, .55f, 0f, .55f, .55f, 0f, .55f, -.55f, 0f, -.55f, -.55f, 0f),
                floatArrayOf(0f, 0f, -1f, 0f, 0f, -1f, 0f, 0f, -1f, 0f, 0f, -1f),
                floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
                IntArray(4) { Color.WHITE }, intArrayOf(0, 1, 2, 0, 2, 3), intArrayOf(0, 6),
                arrayOf(ink), true,
            )
            mesh = quad
            val owner = Entity.create(listOf(Hittable(MeshCollision.NoCollision), Visible(false)))
            entity = owner
            val node = SceneObject(scene, quad, "eidolon-hand-tap-icon", owner)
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
            upload(next)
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

    private fun upload(source: HandTapIconSource) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val iconSize = 84f
        val center = SIZE / 2f
        val iconY = 46f
        val appIcon = bitmap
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
        canvas.drawRoundRect(1f, 92f, SIZE - 1f, 126f, 8f, 8f, paint)
        val singleLine = source.label.replace('\n', ' ').replace('\r', ' ')
        val clipped = TextUtils.ellipsize(singleLine, captionPaint, SIZE - 12f, TextUtils.TruncateAt.END)
        val baseline = 109f - (captionPaint.ascent() + captionPaint.descent()) / 2f
        canvas.drawText(clipped, 0, clipped.length, center, baseline, captionPaint)
        buffer.clear()
        pixels.copyPixelsToBuffer(buffer)
        buffer.rewind()
        checkNotNull(texture).update(buffer, SIZE, SIZE, pixels.rowBytes)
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
        material?.destroy()
        material = null
        texture?.destroy()
        texture = null
        pixels.recycle()
    }

    private companion object {
        const val SIZE = 128
    }
}
