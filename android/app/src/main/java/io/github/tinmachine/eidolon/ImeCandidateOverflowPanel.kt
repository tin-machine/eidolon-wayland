package io.github.tinmachine.eidolon

import android.graphics.Bitmap
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import com.meta.spatial.compose.ComposeViewPanelRegistration
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SpatialContext
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.PanelSceneObject
import com.meta.spatial.runtime.Scene
import com.meta.spatial.toolkit.*
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** The overflow is a visual continuation of the parent texture with no collision. */
internal class ImeCandidateOverflowPanels(private val reserve: (Scene, Long) -> Boolean) {
    internal class ImageFrame(val revision: Long, val bitmap: Bitmap)

    private data class Key(val scene: Scene, val id: Long)

    internal class Child(val scene: Scene, val entity: Entity, val scope: SdkResourceScope) {
        val frame = mutableStateOf<ImageFrame?>(null)
    }

    private val children = ConcurrentHashMap<Key, Child>()
    private val widthMetres = 1.2f
    private val heightMetres = .9f

    private fun delegate(child: Child) = ComposeViewPanelRegistration(
        R.id.ime_candidate_overflow_panel,
        composeViewCreator = { _, context ->
            ComposeView(context).apply {
                setContent {
                    child.frame.value?.let { frame ->
                        Image(frame.bitmap.asImageBitmap(), contentDescription = null,
                            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    }
                }
            }
        },
        settingsCreator = {
            UIPanelSettings(
                shape = QuadShapeOptions(width = widthMetres, height = heightMetres),
                display = DpPerMeterDisplayOptions(dpPerMeter = 440f),
                style = PanelStyleOptions(themeResourceId = R.style.EidolonTheme),
            )
        },
    )
    val registration = object : PanelRegistration(R.id.ime_candidate_overflow_panel) {
        override fun panelCreator(sdkScene: Scene, spatialContext: SpatialContext): (Entity) -> PanelSceneObject = { entity ->
            val child = children.getValue(Key(sdkScene, entity.id))
            child.scope.produce { delegate(child).panelCreator(sdkScene, spatialContext)(entity) }
        }
    }

    fun show(
        existing: Child?,
        scene: Scene,
        parent: Entity,
        scope: SdkResourceScope,
        frame: ImageFrame,
        placement: JSONObject,
        surface: Size,
        decoration: JSONObject?,
    ): Child {
        val content = placement.getJSONObject("content")
        val rect = placement.getJSONObject("rect")
        val origin = rect.getJSONObject("origin")
        val width = content.getDouble("width")
        val height = content.getDouble("height")
        val canvas = decoration?.getJSONObject("canvas")
        val decorationOrigin = decoration?.getJSONArray("content_origin")
        val canvasWidth = canvas?.getDouble("width") ?: width
        val canvasHeight = canvas?.getDouble("height") ?: height
        val contentX = decorationOrigin?.getDouble(0) ?: 0.0
        val contentY = decorationOrigin?.getDouble(1) ?: 0.0

        // Same letterbox and decoration offset as eidolon_model::layout::ContentViewport.
        val pixelsPerUnit = minOf(surface.width / canvasWidth, surface.height / canvasHeight)
        val canvasX = (surface.width - canvasWidth * pixelsPerUnit) / 2
        val canvasY = (surface.height - canvasHeight * pixelsPerUnit) / 2
        val relativeWidth = canvasWidth / width
        val relativeHeight = canvasHeight / height
        val visualX = (canvasWidth - width - 2 * contentX) / (2 * width)
        val visualY = -(canvasHeight - height - 2 * contentY) / (2 * height)
        val x = origin.getDouble("x") + frame.bitmap.width / 2.0 + contentX
        val y = origin.getDouble("y") + frame.bitmap.height / 2.0 + contentY
        val centerX = visualX + ((canvasX + x * pixelsPerUnit) / surface.width - .5) * relativeWidth
        val centerY = visualY + (.5 - (canvasY + y * pixelsPerUnit) / surface.height) * relativeHeight
        val transform = Transform(Pose(Vector3((centerX * widthMetres).toFloat(), (centerY * heightMetres).toFloat(), -.006f)))
        val scale = Scale(Vector3(
            (frame.bitmap.width * pixelsPerUnit / surface.width * relativeWidth).toFloat(),
            (frame.bitmap.height * pixelsPerUnit / surface.height * relativeHeight).toFloat(),
            1f,
        ))
        if (existing != null) {
            existing.entity.setComponent(transform)
            existing.entity.setComponent(scale)
            existing.frame.value = frame
            return existing
        }
        val body = scope.createEntity {
            Entity.create(listOf(transform, scale, TransformParent(parent), Hittable(MeshCollision.NoCollision)))
        }
        val child = Child(scene, body, scope)
        try {
            check(reserve(scene, body.id)) { "SDK_CANDIDATE_ENTITY_REUSED" }
            children[Key(scene, body.id)] = child
            child.frame.value = frame
            body.setComponent(Panel(R.id.ime_candidate_overflow_panel, MeshCollision.NoCollision))
        } catch (failure: Exception) {
            close(child)
            throw failure
        }
        return child
    }

    fun close(child: Child) {
        child.frame.value = null
        children.remove(Key(child.scene, child.entity.id), child)
        child.scope.destroyEntity(child.entity)
    }

    companion object {
        /** Read only on the snapshot worker. A stale JNI revision yields no pixels. */
        fun load(handle: Long, placement: JSONObject, revision: Long): ImageFrame? {
            val size = placement.getJSONObject("rect").getJSONObject("size")
            val width = size.getInt("width")
            val height = size.getInt("height")
            if (width !in 1..1024 || height !in 1..1024) return null
            val bytes = NativeBridge.nativeCandidateOverflow(handle, revision) ?: return null
            if (bytes.size != width * height * 4) return null
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
            return ImageFrame(revision, bitmap)
        }
    }
}
