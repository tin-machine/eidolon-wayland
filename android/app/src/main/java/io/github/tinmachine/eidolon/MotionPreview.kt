package io.github.tinmachine.eidolon

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.util.Log
import android.view.Choreographer
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.AlphaMode
import com.meta.spatial.runtime.MaterialSidedness
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.SceneMaterial
import com.meta.spatial.runtime.SceneMesh
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.SceneTexture
import com.meta.spatial.runtime.TriangleMesh
import com.meta.spatial.toolkit.Hittable
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.Visible
import java.util.concurrent.CompletableFuture
import kotlin.random.Random

internal enum class MotionPreviewEffect(val durationMs: Int, val windowLeadInMs: Int = 0) {
    FUSUMA_OPEN(FusumaPreviewGeometry.OPEN_DURATION_MS),
    FUSUMA_CLOSE(FusumaPreviewGeometry.CLOSE_DURATION_MS, FusumaPreviewGeometry.CLOSE_HOLD_MS),
    SAKURA_OPEN(1200),
    SAKURA_CLOSE(1200),
    MOTIF_OPEN(0),
    MOTIF_CLOSE(0),
    OPTICAL_OPEN(0),
    OPTICAL_CLOSE(0);

    val sakura get() = this == SAKURA_OPEN || this == SAKURA_CLOSE

    val motif get() = this == MOTIF_OPEN || this == MOTIF_CLOSE
    val optical get() = this == OPTICAL_OPEN || this == OPTICAL_CLOSE
    val usesWindowMask get() = sakura || motif || optical
    val opensWithMask get() = this == SAKURA_OPEN || this == MOTIF_OPEN || this == OPTICAL_OPEN

    fun geometry(artwork: List<PreviewRectangle>, playback: WindowMotionPlayback,
                 footprint: WindowMotionFootprint?): MotionPreviewGeometry = when (this) {
        FUSUMA_OPEN -> FusumaPreviewGeometry(opening = true, artwork = artwork)
        FUSUMA_CLOSE -> FusumaPreviewGeometry(opening = false, artwork = artwork)
        SAKURA_OPEN -> SakuraPreviewGeometry(true, artwork, playback.sakura)
        SAKURA_CLOSE -> SakuraPreviewGeometry(false, artwork, playback.sakura)
        MOTIF_OPEN, MOTIF_CLOSE -> MotifMotionGeometry(this == MOTIF_OPEN, playback.theme as MotionTheme,
            playback.direction, artwork, footprint, seed = Random.nextInt())
        OPTICAL_OPEN, OPTICAL_CLOSE -> {
            val theme = playback.theme as OpticalMotionTheme
            if (theme.effect == OpticalEffect.PARTICLES) {
                ParticlePreviewGeometry(artwork, opensWithMask, theme.durationMs)
            } else OpticalPreviewGeometry(opensWithMask, theme, playback.direction, artwork, footprint)
        }
    }
}

/** A scene-owned preview with no input, panel surface, or Linux window lifetime. */
internal class MotionPreview(
    private val canPlay: () -> Boolean,
) {
    private var active: Effect? = null
    private val clock by lazy { Choreographer.getInstance() }
    private val handler = Handler(Looper.getMainLooper())
    private var generation = 0L
    private var copying = false
    private var copyDeadline: Runnable? = null
    private var restoreWindow: (() -> Unit)? = null
    private var windowCurrent: (() -> Boolean)? = null
    private val frame = Choreographer.FrameCallback(::update)

    fun play(
        scene: Scene,
        objects: SceneObjectSystem,
        pose: Pose,
        playback: WindowMotionPlayback,
        footprint: WindowMotionFootprint? = null,
        image: SakuraWindowImage? = null,
    ) {
        if (!canPlay()) return
        cancel()
        // Stop allocating in this scene if the previous effect could not be released.
        if (active != null) return
        val start = System.nanoTime()
        val optical = playback.theme as? OpticalMotionTheme
        fun begin(bitmap: Bitmap?) {
            if (bitmap == null && footprint != null && optical?.effect?.requiresImage == true) {
                Log.i(TAG, "skipped effect=${playback.effect} optical=${optical.effect} reason=SNAPSHOT_UNAVAILABLE")
                return
            }
            val effect = Effect(objects, playback, footprint, bitmap != null)
            // Short effects get their full animation time after the separately bounded copy.
            effect.startNanos = if (optical == null) start else System.nanoTime()
            startEffect(effect, scene, pose, bitmap)
        }
        if (image == null || copying) {
            begin(null)
            return
        }
        val ticket = generation
        val visibility = image.visible
        val current = image.current
        val deadline = Runnable {
            if (generation == ticket) {
                generation++
                clock.removeFrameCallback(frame)
                finish("completed")
                if (optical != null && canPlay() && current()) begin(null)
            }
        }
        copyDeadline = deadline
        val copyWait = if (optical != null) 100 else playback.theme?.durationMs ?: playback.sakura.durationMs
        handler.postDelayed(deadline, copyWait.toLong())
        copying = true
        try {
            image.request(handler) { bitmap ->
                copying = false
                try {
                    if (generation != ticket) return@request
                    if (!canPlay() || !current() || System.nanoTime() - start >= copyWait * 1_000_000L) {
                        cancel()
                        return@request
                    }
                    if (bitmap == null) releaseWindow()
                    else if (optical != null) {
                        handler.removeCallbacks(deadline)
                        copyDeadline = null
                    }
                    begin(bitmap)
                } finally { bitmap?.recycle() }
            }
            windowCurrent = current
            restoreWindow = { visibility(true) }
            visibility(false)
        } catch (failure: Exception) {
            copying = false
            cancel()
            begin(null)
        }
    }

    private fun startEffect(effect: Effect, scene: Scene, pose: Pose, bitmap: Bitmap?) {
        active = effect
        try {
            effect.create(scene, pose, bitmap)
            Log.i(TAG, "started effect=${effect.type} window=${effect.window} snapshot=${bitmap != null}${effect.details}")
            clock.postFrameCallback(frame)
        } catch (failure: Exception) {
            Log.w(TAG, "preview creation failed", failure)
            finish("creation_failed")
        }
    }

    private fun releaseWindow() {
        copyDeadline?.let(handler::removeCallbacks)
        copyDeadline = null
        windowCurrent = null
        restoreWindow?.invoke()
        restoreWindow = null
    }

    fun cancel() {
        generation++
        releaseWindow()
        if (active == null) return
        clock.removeFrameCallback(frame)
        finish("cancelled")
    }

    fun sceneClosing() {
        cancel()
        // The SDK is about to discard this scene, including resources whose release failed.
        active = null
    }

    private fun update(frameNanos: Long) {
        val effect = active ?: return
        if (!canPlay() || windowCurrent?.invoke() == false) {
            finish("cancelled")
            return
        }
        val elapsedMs = effect.initialMs + (frameNanos - effect.startNanos) / 1_000_000f
        if (elapsedMs >= effect.durationMs) {
            finish("completed")
            return
        }
        try {
            effect.draw(elapsedMs)
            clock.postFrameCallback(frame)
        } catch (failure: Exception) {
            Log.w(TAG, "preview mesh update failed", failure)
            finish("update_failed")
        }
    }

    private fun finish(reason: String) {
        releaseWindow()
        val effect = active ?: return
        try {
            effect.close()
            active = null
            Log.i(TAG, "$reason effect=${effect.type} updated_frames=${effect.updatedFrames} resources=0")
        } catch (failure: Exception) {
            Log.w(TAG, "preview cleanup incomplete", failure)
        }
    }

    private class Effect(
        private val objects: SceneObjectSystem,
        playback: WindowMotionPlayback,
        private val footprint: WindowMotionFootprint?,
        hasImage: Boolean,
    ) : AutoCloseable {
        val type = playback.effect
        val details = when (val theme = playback.theme) {
            is MotionTheme -> " motif=${theme.motif} strategy=${theme.strategy} direction=${playback.direction}"
            is OpticalMotionTheme -> " optical=${theme.effect} direction=${playback.direction}"
            null -> ""
        }
        private val previewLeadInMs = if (footprint == null && (type.optical && !type.opensWithMask)) 300 else 0
        val initialMs = if (footprint != null) type.windowLeadInMs else -previewLeadInMs
        val window = footprint != null
        private val motionDurationMs = playback.theme?.durationMs
            ?: if (type.sakura) playback.sakura.durationMs else type.durationMs
        val durationMs = motionDurationMs + if (!window && type.opensWithMask) 450 else 0
        private val geometry = type.geometry(when {
            hasImage -> listOf(PreviewRectangle(-.31f, -.194f, .31f, .194f, 0f, -1))
            footprint == null -> previewWindowArtwork
            type.windowLeadInMs != 0 || (type.usesWindowMask && !type.opensWithMask && !type.optical) ->
                closingWindowArtwork
            else -> emptyList()
        }, playback, footprint)
        private var imageTexture: SceneTexture? = null
        private var imageMaterial: SceneMaterial? = null
        private var texture: SceneTexture? = null
        private var material: SceneMaterial? = null
        private var source: TriangleMesh? = null
        private var mesh: SceneMesh? = null
        private var entity: Entity? = null
        private var objectInScene: SceneObject? = null
        var startNanos = 0L
        var updatedFrames = 0
            private set

        fun create(scene: Scene, pose: Pose, bitmap: Bitmap?) {
            val white = SceneTexture(Color.valueOf(Color.WHITE)).also { texture = it }
            val blend = if (type.motif || type.optical) AlphaMode.PREMULTIPLIED else AlphaMode.OPAQUE
            val unlit = SceneMaterial(white, blend, SceneMaterial.UNLIT_SHADER)
                .also { material = it }
            unlit.setUnlit(true)
            unlit.setSidedness(MaterialSidedness.DOUBLE_SIDED)
            if (initialMs != 0) geometry.update(initialMs.toFloat())
            val picture = bitmap?.let {
                val texture = SceneTexture(it, com.meta.spatial.runtime.SamplerConfig()).also { t -> imageTexture = t }
                SceneMaterial(texture, AlphaMode.PREMULTIPLIED, SceneMaterial.UNLIT_SHADER).also { mat ->
                    imageMaterial = mat
                    mat.setUnlit(true)
                    mat.setSidedness(MaterialSidedness.DOUBLE_SIDED)
                }
            }
            val split = if (picture == null) 0 else (geometry as WindowMaskGeometry).imageIndexCount
            val ranges = if (split in 1 until geometry.indices.size) intArrayOf(0, split, split, geometry.indices.size)
                else intArrayOf(0, geometry.indices.size)
            val materials = when {
                picture == null -> arrayOf(unlit)
                split == geometry.indices.size -> arrayOf(picture)
                else -> arrayOf(picture, unlit)
            }
            val triangles = TriangleMesh(geometry.vertexCount, geometry.indices.size, ranges, materials).also { source = it }
            triangles.updateGeometry(0, geometry.positions, geometry.normals, geometry.uvs, geometry.colors)
            triangles.updatePrimitives(0, geometry.indices)
            val renderMesh = SceneMesh.fromTriangleMesh(triangles, false).also { mesh = it }
            val owner = Entity.create(listOf(
                Transform(pose), Hittable(MeshCollision.NoCollision), Visible(true),
            )).also { entity = it }
            val renderObject = SceneObject(scene, renderMesh, "motion-preview", owner)
                .also { objectInScene = it }
            renderObject.setPosition(pose.t)
            renderObject.setRotationQuat(pose.q)
            footprint?.let { renderObject.setScale(Vector3(it.width / .62f, it.height / .388f, 1f)) }
            objects.addSceneObject(owner, CompletableFuture.completedFuture(renderObject))
        }

        fun draw(elapsedMs: Float) {
            if (!geometry.update(elapsedMs)) return
            val triangles = checkNotNull(source)
            triangles.updateGeometry(0, geometry.positions, geometry.normals, geometry.uvs, geometry.colors)
            checkNotNull(objectInScene).updateSceneMesh { updateWithTriangleMesh(triangles, false) }
            updatedFrames++
        }

        override fun close() {
            objectInScene?.setIsVisible(false)
            entity?.let(objects::removeSceneObject)
            objectInScene?.destroy()
            objectInScene = null
            entity?.destroy()
            entity = null
            mesh?.destroy()
            mesh = null
            source?.destroy()
            source = null
            material?.destroy()
            material = null
            texture?.destroy()
            texture = null
            imageMaterial?.destroy()
            imageMaterial = null
            imageTexture?.destroy()
            imageTexture = null
        }
    }

    companion object {
        private const val TAG = "EidolonMotionPreview"
    }
}
