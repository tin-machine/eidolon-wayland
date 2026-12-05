package io.github.tinmachine.eidolon

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.meta.spatial.compose.ComposeViewPanelRegistration
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.toolkit.*

/** The native player belongs to this scene. Opening the same video again brings it back into reach. */
internal class YouTubePanel(
    private val viewer: () -> Pose?,
    private val hasInputFocus: () -> Boolean,
    private val openBrowser: (YouTubeLink) -> Unit,
) {
    private var entity: Entity? = null
    private var link by mutableStateOf<YouTubeLink?>(null)
    private var grip: PanelGrip? = null
    private var listener: Pair<SceneObject, Long>? = null
    @Volatile private var titleBounds: Rect? = null

    val registration = ComposeViewPanelRegistration(
        R.id.youtube_video_panel,
        composeViewCreator = { owner, context -> ComposeView(context).apply {
            setContent {
                val video = link
                if (video != null && entity?.id == owner.id) MaterialTheme {
                    Column(Modifier.fillMaxSize().background(Color.Black)) {
                        Row(Modifier.fillMaxWidth().background(Color(0xFF282033)).padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.weight(1f).heightIn(min = 48.dp).onGloballyPositioned { title ->
                                    if (entity?.id == owner.id) {
                                        val root = title.findRootCoordinates().size
                                        val bounds = title.boundsInRoot()
                                        titleBounds = if (root.width > 0 && root.height > 0) Rect(
                                            bounds.left / root.width, bounds.top / root.height,
                                            bounds.right / root.width, bounds.bottom / root.height,
                                        ) else null
                                    }
                                },
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text("YouTube · タイトルを掴んで移動", color = Color.White)
                            }
                            TextButton(onClick = { openBrowser(video) }) { Text("Quest Browser で開く") }
                            TextButton(onClick = { if (entity?.id == owner.id) close() }) { Text("閉じる") }
                        }
                        key(video.videoId) { Player(video, Modifier.fillMaxSize()) }
                    }
                }
            }
        } },
        settingsCreator = { UIPanelSettings(
            shape = QuadShapeOptions(width = 1.4f, height = .86f),
            display = DpPerMeterDisplayOptions(dpPerMeter = 720f),
            style = PanelStyleOptions(themeResourceId = R.style.EidolonTheme),
        ) },
        panelSetupWithComposeView = { view, obj, _ -> view.post {
            val current = entity ?: return@post
            if (obj.entity?.id != current.id) return@post
            detachGrip()
            val move = PanelGrip(current, { viewer()?.t }, { entity === current && hasInputFocus() },
                buttons = PanelGrip.SQUEEZE or ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR,
                depthScale = ViewerPanelPlacement.DepthScale.WINDOW,
                acceptsPress = { hit, button ->
                    if (button and PanelGrip.SQUEEZE != 0) true
                    else titleBounds?.contains(Offset(hit.textureCoordinate.x, hit.textureCoordinate.y)) == true
                })
            grip = move
            listener = obj to obj.addInputListener(move)
        } },
    )

    fun show(video: YouTubeLink): Boolean {
        if (video.videoId == null) return false
        val eye = viewer() ?: return false
        val center = (eye * Pose(Vector3(.85f, 0f, 1.55f))).t
        val pose = ViewerPanelPlacement.facing(eye.t, center) ?: return false
        cancelMove()
        val existing = entity
        if (existing == null) entity = Entity.create(listOf(Panel(R.id.youtube_video_panel), Transform(pose)))
        else existing.setComponent(Transform(pose))
        link = video
        return true
    }

    fun cancelMove() { grip?.cancel() }

    private fun detachGrip() {
        grip?.dispose()
        grip = null
        listener?.let { (obj, token) -> obj.removeInputListener(token) }
        listener = null
    }

    fun close() {
        detachGrip()
        titleBounds = null
        link = null
        entity?.destroy()
        entity = null
    }
}

@Composable
private fun Player(link: YouTubeLink, modifier: Modifier) {
    var failed by remember { mutableStateOf(false) }
    if (failed) {
        Button(onClick = { failed = false }) { Text("プレーヤーを再読み込み") }
    } else {
        AndroidView(
            factory = { context -> VideoView(context).apply { load(link) { failed = true } } },
            modifier = modifier,
            onRelease = { it.releasePlayer() },
        )
    }
}

private class VideoView(context: Context) : FrameLayout(context) {
    private var player: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun load(link: YouTubeLink, failed: () -> Unit) {
        val id = requireNotNull(link.videoId)
        val web = try {
            WebView(context)
        } catch (_: RuntimeException) {
            post(failed)
            return
        }
        player = web
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
        }
        val embed = "https://www.youtube.com/embed/$id"
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && request.url.toString().substringBefore('?') != embed

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                releasePlayer()
                failed()
                return true
            }
        }
        // YouTube requires the embedding Android app's HTTPS identity as the Referer.
        web.loadUrl(embed, mapOf("Referer" to "https://${context.packageName}/"))
    }

    fun releasePlayer() {
        val web = player ?: return
        player = null
        removeView(web)
        web.destroy()
    }
}
