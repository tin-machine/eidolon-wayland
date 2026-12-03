package io.github.tinmachine.eidolon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.AlphaMode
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
            ink.setDepthWrite(DepthWrite.DISABLE)
            val quad = SceneMesh.meshWithMaterials(
                floatArrayOf(-.45f, 0f, -.45f, -.45f, 0f, .45f, .45f, 0f, .45f, .45f, 0f, -.45f),
                floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f),
                floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f),
                IntArray(4) { Color.WHITE }, intArrayOf(0, 1, 2, 0, 2, 3), intArrayOf(0, 6),
                arrayOf(ink), true,
            )
            mesh = quad
            val owner = Entity.create(listOf(Hittable(MeshCollision.NoCollision)))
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
            upload(next.fallback)
            redraw = false
        }
        val node = checkNotNull(obj)
        node.setPosition(pose.t)
        node.setRotationQuat(pose.q)
        if (lastRadius != radius) {
            node.setScale(Vector3(radius))
            lastRadius = radius
        }
        if (!visible) node.setIsVisible(true)
        visible = true
    }

    private fun upload(fallback: String) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val appIcon = bitmap
        if (appIcon == null) {
            paint.color = Color.WHITE
            paint.textSize = 74f
            paint.textAlign = Paint.Align.CENTER
            val baseline = SIZE / 2f - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(launcherIcon(fallback), SIZE / 2f, baseline, paint)
        } else {
            val scale = SIZE.toFloat() / maxOf(appIcon.width, appIcon.height)
            val halfWidth = appIcon.width * scale / 2
            val halfHeight = appIcon.height * scale / 2
            val center = SIZE / 2f
            canvas.drawBitmap(appIcon, null, RectF(
                center - halfWidth, center - halfHeight, center + halfWidth, center + halfHeight,
            ), paint)
        }
        buffer.clear()
        pixels.copyPixelsToBuffer(buffer)
        buffer.rewind()
        checkNotNull(texture).update(buffer, SIZE, SIZE, pixels.rowBytes)
    }

    fun hide() {
        if (visible) obj?.setIsVisible(false)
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
        const val SIZE = 96
    }
}
