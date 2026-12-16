package io.github.tinmachine.eidolon

import android.os.Build
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import com.meta.spatial.compose.ComposeFeature
import com.meta.spatial.compose.ComposeViewPanelRegistration
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Hand
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.SpatialSDKExperimentalAPI
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.ControllerPose
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.SessionState
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.DpPerMeterDisplayOptions
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.PanelStyleOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.vr.VRFeature
import org.json.JSONArray

/** XR診断パネル。nativeとAPKの版整合をここでも表示する。 */
class MainActivity : AppSystemActivity() {
    private class GripBinding(val obj: SceneObject, val grip: PanelGrip) {
        private val listener = obj.addInputListener(grip)
        fun close() {
            grip.dispose()
            obj.removeInputListener(listener)
        }
    }
    private val fixedPanelGrips = mutableMapOf<Int, GripBinding>()
    private var staticPanelsFaced = false
    private fun bindGrip(id: Int, obj: SceneObject) {
        val entity = obj.entity ?: return
        fixedPanelGrips.remove(id)?.close()
        val grip = PanelGrip(entity, { runCatching { scene.getViewerPose().t }.getOrNull() },
            { ownsScene() && resumed && observedXr == "FOCUSED" && fixedPanelGrips[id]?.obj === obj },
            depthScale = if (id == R.id.settings_panel) ViewerPanelPlacement.DepthScale.WINDOW else ViewerPanelPlacement.DepthScale.CONTROLS)
        fixedPanelGrips[id] = GripBinding(obj, grip)
    }
    private var sceneRequests: kotlinx.coroutines.CoroutineScope? = null
    private var launcher: Entity? = null
    private val keyboardPanels = mutableListOf<PanelKeyboardBridge>()
    private val deviceMetrics by lazy { DeviceMetrics(applicationContext,NativeSessionHost::publishDeviceMetrics) }
    private val activityOwner = NativeSessionHost.registerActivityOwner()
    private var sceneEpoch=0L
    private var resumed=false
    private val activityHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val guiHeartbeat = object : Runnable {
        override fun run() {
            if (!resumed) return
            if (ownsScene()) NativeSessionHost.guiLiveness(sceneEpoch, activityOwner)
            openPendingSharedVideo()
            activityHandler.postDelayed(this, 10_000)
        }
    }
    private var xrScene: com.meta.spatial.runtime.Scene?=null
    private var observedXr="IDLE"
    private fun ownsScene(): Boolean = !isDestroyed && NativeSessionHost.ownsActivityScene(activityOwner,sceneEpoch)
    private val hud by lazy { QuestStatusHud(applicationContext, activityOwner) }
    private val mousepadAnchor by lazy { MousepadAnchor(applicationContext, activityOwner) }
    private val nativePanels by lazy {
        SpatialPanelAdapter(mousepadAnchor, ::summonFeedback, ::playWindowMotion, { hud.windowMetrics.value })
    }
    private var lastSummonPulse = -500L
    private var summonFeedbackGeneration = 0L
    @OptIn(SpatialSDKExperimentalAPI::class)
    private fun summonFeedback(result: String, sceneLive: Boolean) {
        if (!sceneLive || !ownsScene() || !resumed || observedXr != "FOCUSED") return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSummonPulse < 200) return
        lastSummonPulse = now
        val request = ++summonFeedbackGeneration
        val epoch = sceneEpoch
        fun pulse(strength: Float, durationNs: Long): Boolean = runCatching {
            if (summonFeedbackGeneration != request || !ownsScene() || epoch != sceneEpoch ||
                !resumed || observedXr != "FOCUSED"
            ) return false
            val tracking = scene.getControllerPoseAtTime(false, android.os.SystemClock.elapsedRealtimeNanos())
            if (tracking == null || tracking.flags and ControllerPose.TrackedBits != ControllerPose.TrackedBits) return false
            spatialContext.spatial.applyHapticFeedback(Hand.RIGHT, strength, durationNs, 110f)
            true
        }.getOrDefault(false)
        val success = result == "summoned" || result == "returned"
        val played = if (success) pulse(.48f, 42_000_000L) else pulse(.17f, 115_000_000L)
        if (played && result == "returned") activityHandler.postDelayed({ pulse(.48f, 42_000_000L) }, 105)
        if (!played || !success) {
            val message = when (result) {
                "summoned" -> "窓を呼び寄せました"
                "returned" -> "窓を元の配置に戻しました"
                "no_clear_position" -> "呼び寄せ先の空きが見つかりません"
                "restoration_pending" -> "前の窓が元の配置に戻るのを待っています"
                "busy" -> "入力や配置の操作を終えてから再試行してください"
                "stale" -> "窓の表示が変わりました。指し直してください"
                else -> "窓の配置を変更できませんでした"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }
    private val keyboard: PhysicalKeyboard by lazy {
        PhysicalKeyboard(this, onOpenLauncher = { spatialLauncher.open() },
            onImeToggle = { TerminalImeController.toggle() }, onShortcut = { microgestures.prepareKey(it) })
    }
    private val mouse by lazy { PhysicalMouse(applicationContext, nativePanels) }
    private var settingsWindow by mutableStateOf<Entity?>(null)
    private var faultWindow: Entity? = null
    private var settingsKeyboard: PanelKeyboardBridge? = null
    private val settingsRoute = mutableStateOf(SettingsRoute.TOP)
    private val settingsResumeCount = mutableIntStateOf(0)
    private val windowMotion by lazy { WindowMotionSettings(applicationContext) }
    private val microgestures by lazy {
        MicrogestureInput(SpatialInputStore(applicationContext),
            focused = { ownsScene() && resumed && observedXr == "FOCUSED" },
            hands = { spatialLauncher.sampleShortcutHands() },
            inputBusy = {
                spatialLauncher.shortcutsBusy() || nativePanels.shortcutsBusy() ||
                    NativeSessionHost.isLayoutEditing() || NativeSessionHost.appDialog.value != null
            },
            shortcutSettingsOpen = {
                NativeSessionHost.shownSettings.value.let { it == SettingsRoute.KEYBOARD || it == SettingsRoute.SHORTCUTS }
            },
            panels = nativePanels, toggleHud = hud::toggle, openLauncher = { spatialLauncher.open() })
    }
    private var handExtensions = emptySet<String>()
    private val spatialLauncher: SpatialLauncher by lazy {
        SpatialLauncher(applicationContext, ::ownsScene, { view, window ->
            mouse.track(view)
            PanelKeyboardBridge(view, window, linuxKeys = true) { event ->
                ownsScene() && (terminalPanel.key(event) || mouse.key(event) || keyboard.dispatch(event, "spatial-launcher"))
            }
        }, { handExtensions }, {nativePanels.wantsResizeHands() || terminalPanel.wantsResizeHands()}, {sdk,pair ->
            nativePanels.sampleResizeHands(sdk,pair);terminalPanel.sampleResizeHands(sdk,pair) },
            {nativePanels.cancelPhysicalResize();terminalPanel.cancelResizeHands()}, ::openYouTube)
    }
    private fun motionAllowed(): Boolean =
        ownsScene() && resumed && observedXr == "FOCUSED" && !NativeSessionHost.themeUi.value.reduced

    private val motionPreview = MotionPreview(::motionAllowed)
    private val windowTransition = MotionPreview(::motionAllowed)

    private fun playWindowMotion(opening: Boolean, footprint: WindowMotionFootprint, image: () -> SakuraWindowImage?) {
        if (!motionAllowed()) return
        val theme = NativeSessionHost.themeUi.value
        val playback = windowMotion.playback(opening, theme.motion, theme.sakura) ?: return
        val current = xrScene ?: return
        val pose = footprint.pose * Pose(Vector3(0f, 0f, -.006f))
        windowTransition.play(current, systemManager.findSystem<SceneObjectSystem>(), pose, playback, footprint,
            if (playback.effect.usesWindowMask) image() else null)
    }

    private fun playMotionPreview(playback: WindowMotionPlayback) {
        if (!ownsScene() || !resumed || observedXr != "FOCUSED") return
        val current = xrScene ?: return
        val eye = current.getViewerPose()
        val center = (eye * Pose(Vector3(.21f, -.10f, 1.5f))).t
        val pose = ViewerPanelPlacement.facing(eye.t, center) ?: return
        motionPreview.play(current, systemManager.findSystem<SceneObjectSystem>(), pose, playback)
    }

    private val terminalPanel by lazy { NativeTerminalPanel(applicationContext,
        { if (ownsScene()) runCatching { scene.getViewerPose() }.getOrNull() else null },
        { ownsScene() && resumed && observedXr == "FOCUSED" && xrScene === scene }, ::chooseTerminalFont, {xrScene},
        { event -> ownsScene() && (mouse.key(event) || keyboard.dispatch(event, "native-terminal")) }) }

    private val outlinePanel by lazy { TerminalOutlinePanel(applicationContext,
        { if (ownsScene()) runCatching { scene.getViewerPose() }.getOrNull() else null },
        { ownsScene() && resumed && observedXr == "FOCUSED" && xrScene === scene }) }

    private val videoPanel = YouTubePanel(
        viewer = {
            if (ownsScene() && resumed && (observedXr == "VISIBLE" || observedXr == "FOCUSED"))
                runCatching { scene.getViewerPose() }.getOrNull() else null
        },
        hasInputFocus = { ownsScene() && resumed && observedXr == "FOCUSED" },
        openBrowser = ::openYouTubeBrowser,
    )

    private var pendingSharedVideo: YouTubeLink? = null

    private fun receiveSharedVideo(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val text = runCatching {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: intent.clipData
                ?.takeIf { it.itemCount == 1 }
                ?.getItemAt(0)?.text
        }.getOrNull()
        pendingSharedVideo = YouTubeLink.parseShared(text)
        if (pendingSharedVideo == null) {
            Toast.makeText(this, "YouTube の動画リンクを共有してください。", Toast.LENGTH_SHORT).show()
        }
        openPendingSharedVideo()
    }

    private fun openPendingSharedVideo() {
        val link = pendingSharedVideo ?: return
        if (!resumed || !ownsScene() || observedXr != "FOCUSED" || xrScene !== scene) return
        if (videoPanel.show(link)) {
            pendingSharedVideo = null
            NativeSessionHost.resetInput()
        }
    }

    private fun openYouTube(link: YouTubeLink, inPanel: Boolean) {
        if (!ownsScene() || !resumed) return
        NativeSessionHost.resetInput()
        if (inPanel) {
            if (!videoPanel.show(link)) Toast.makeText(this, "視点を取得できません。もう一度お試しください。", Toast.LENGTH_SHORT).show()
        } else openYouTubeBrowser(link)
    }

    private fun openYouTubeBrowser(link: YouTubeLink) {
        val intent = packageManager.getLaunchIntentForPackage("com.oculus.vrshell")
        if (intent != null) {
            intent.putExtra("intent_data", "systemux://browser")
            intent.putExtra("uri", link.watchUrl)
            try {
                startActivity(intent)
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // The shell may have been updated since package resolution.
            } catch (_: SecurityException) {
                // Try the device's HTTPS handler when the shell is unavailable.
            }
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link.watchUrl)).setPackage("com.oculus.browser"))
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "Quest Browser が見つかりません。", Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, "Quest Browser を開けませんでした。", Toast.LENGTH_SHORT).show()
        }
    }

    private var themePickerToken: String? = null

    override fun registerFeatures(): List<SpatialFeature> =
        listOf(VRFeature(this, handMicrogestureLocomotion = false), ComposeFeature())

    override fun registerRequiredOpenXRExtensions(): List<String> {
        val defaults = super.registerRequiredOpenXRExtensions()
        if (!NativeBridge.status.ready) return defaults
        val anchorExtensions = try {
            val extensions = JSONArray(NativeBridge.nativeAnchorRequiredExtensions(applicationContext))
            List(extensions.length()) { extensions.getString(it) }
        } catch (_: Exception) {
            emptyList()
        } catch (_: LinkageError) {
            emptyList()
        }
        handExtensions = (defaults + anchorExtensions).filter { it.contains("hand_tracking") }.toSet()
        Log.i("EidolonWrist", "joint_extension=${"XR_EXT_hand_tracking" in handExtensions} " +
            "aim_extension=${"XR_FB_hand_tracking_aim" in handExtensions}")
        return (defaults + anchorExtensions).distinct()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        InputDebugLog.initialize(applicationContext)
        WindowDragSettings.initialize(applicationContext)
        themePickerToken = savedInstanceState?.getString("theme_picker_token")
        Log.i(TAG, "activity_created version=${BuildConfig.VERSION_CODE} api=${Build.VERSION.SDK_INT}")
        val native = NativeBridge.status
        NativeSessionHost.initialize(applicationContext)
        nativePanels.initialize(this)
        TermuxImeWindows.attach(window)
        mouse.track(window.decorView)
        if (native.ready) {
            Log.i(TAG, "native_ready version=${BuildConfig.VERSION_CODE} info=${native.info}")
        } else {
            Log.e(TAG, "native_failed version=${BuildConfig.VERSION_CODE} error=${native.error}")
        }
        TerminalImeController.activity(this)
        BuildHooks.imeProbeActivity(this)
        BuildHooks.accept(intent,nativePanels,applicationContext,{scene},{recreate()})
        if (savedInstanceState == null && BuildConfig.DEBUG && intent?.action == "$packageName.NATIVE_TERMINAL") terminalPanel.show()
        if (savedInstanceState == null) outlinePanel.accept(intent)
        if (savedInstanceState == null) receiveSharedVideo(intent)
        else pendingSharedVideo = YouTubeLink.parseShared(savedInstanceState.getString("pending_shared_video"))
    }

    override fun onSceneReady() {
        super.onSceneReady()
        val epoch = NativeSessionHost.sceneReady(activityOwner)
        if (epoch <= 0) return
        sceneEpoch=epoch
        if(resumed) keyboard.resume()
        NativeSessionHost.setActivityVisible(resumed,epoch,activityOwner)
        NativeSessionHost.setXrState(if(xrScene === scene) observedXr else "IDLE",epoch,activityOwner)
        scene.setReferenceSpace(ReferenceSpace.LOCAL_FLOOR)
        scene.setViewOrigin(0f, 0f, 0f, 0f)
        val eye = runCatching { scene.getViewerPose().t }.getOrNull()
        fun initial(center: Vector3) = eye?.let { ViewerPanelPlacement.facing(it, center) } ?: Pose(center)
        if(launcher==null) {
            launcher=Entity.create(listOf(
                Panel(R.id.terminal_launcher_panel),Transform(initial(Vector3(-.80f,1.05f,1.75f))),
            ))
        }
        mousepadAnchor.bind(scene, epoch)
        nativePanels.sceneReady(epoch, scene)
        spatialLauncher.bind(scene, systemManager.findSystem<SceneObjectSystem>())
        val microgestureSystem = runCatching {
            systemManager.findSystem<com.meta.spatial.toolkit.MicrogesturesSystem>()
        }.getOrNull()
        microgestures.bind(microgestureSystem, "XR_META_hand_tracking_microgestures" in handExtensions)
        Log.i(TAG, "microgestures_listener_available=${microgestures.available}")
        hud.bind(scene, epoch)
        hud.setActive(resumed && observedXr in setOf("VISIBLE", "FOCUSED"))
        refreshMouseScene()
        TerminalImeController.sceneReady {scene}
        BuildHooks.sceneReady(nativePanels,{scene},{recreate()})
        sceneRequests?.cancel()
        sceneRequests = MainScope().also { scope ->
            scope.launch {
                snapshotFlow { NativeSessionHost.pendingSettings.value to NativeSessionHost.pendingTerminal.value }
                    .collect { dispatchPanelRequests() }
            }
            scope.launch {
                snapshotFlow { NativeSessionHost.launcherExpanded.value }.collect { if (it && ownsScene()) spatialLauncher.showRequestedShelf() }
            }
            scope.launch {
                snapshotFlow { NativeSessionHost.faultNotices.firstOrNull() }.collect { updateFaultWindow() }
            }
        }
        openPendingSharedVideo()
        Log.i(TAG, "scene_ready version=${BuildConfig.VERSION_CODE} launcher=${launcher?.id}")
    }

    override fun registerPanels(): List<PanelRegistration> = listOf(
        ComposeViewPanelRegistration(
            R.id.app_fault_panel,
            composeViewCreator = { owner, context -> ComposeView(context).apply {
                setContent { MaterialTheme(colorScheme = settingsColors) {
                    NativeSessionHost.faultNotices.firstOrNull()?.let { notice ->
                        AppFaultPanel(notice) {
                            if (ownsScene() && faultWindow?.id == owner.id && NativeSessionHost.faultNotices.firstOrNull() === notice) {
                                NativeSessionHost.faultNotices.removeAt(0)
                                updateFaultWindow()
                            }
                        }
                    }
                } }
            } },
            settingsCreator = { UIPanelSettings(
                shape = QuadShapeOptions(width = .84f, height = .54f),
                display = DpPerMeterDisplayOptions(),
                style = PanelStyleOptions(themeResourceId = R.style.EidolonTheme),
            ) },
        ),
        ComposeViewPanelRegistration(
            R.id.settings_panel,
            composeViewCreator = { owner, context -> ComposeView(context).apply {
                setContent {
                    if (settingsWindow?.id != owner.id) return@setContent
                    MaterialTheme(colorScheme = settingsColors) {
                        val route = settingsRoute.value
                        SideEffect {
                            if (ownsScene() && settingsWindow?.id == owner.id) NativeSessionHost.shownSettings.value = route
                        }
                        val close = { if (ownsScene() && settingsWindow?.id == owner.id) closeSettingsWindow() }
                        SettingsPanel(route,
                            onPage = { if (ownsScene() && settingsWindow?.id == owner.id) settingsRoute.value = it },
                            onClose = close,
                        ) { section ->
                            if(section==SettingsRoute.APPEARANCE) terminalPanel.Settings(microgestures.store.bindings)
                            if(section==SettingsRoute.KEYBOARD) {
                                WorkspaceInputControls(mouse.enabled.value) { mouse.toggle() }
                            }
                            if(section==SettingsRoute.CONNECTIONS) WorkspaceConnectionControls()
                            if(section==SettingsRoute.DIAGNOSTICS) Text("Eidolon · Build ${BuildConfig.VERSION_CODE}")
                            SettingsSection(section, ::chooseTheme, ::allowTermux,
                                { TermuxServiceSettings(this@MainActivity, settingsResumeCount.intValue, ::openTermux) },
                                hud, windowMotion, ::playMotionPreview, motionPreview::cancel,
                                { MouseToggle(mouse.enabled.value) { if (ownsScene()) mouse.toggle() } }, close,
                                { source -> if (ownsScene()) { close(); spatialLauncher.openForConnection(source) } },
                                { spatialLauncher.Presets() }, { restoring -> MousepadAnchorControls(mousepadAnchor, restoring) },
                                { SpatialInputSettings(microgestures, terminalPanel.bindings) })
                        }
                    }
                }
            } },
            settingsCreator = { UIPanelSettings(
                shape = QuadShapeOptions(width = 2.445f, height = 2.24f),
                display = DpPerMeterDisplayOptions(),
                style = PanelStyleOptions(themeResourceId = R.style.EidolonTheme),
            ) },
            panelSetupWithComposeView = { view, obj, _ ->
                val owner = obj.entity
                val ownerScene = xrScene
                view.post {
                    if (owner != null && ownsScene() && xrScene === ownerScene && settingsWindow?.id == owner.id) {
                        bindGrip(R.id.settings_panel, obj)
                        mouse.track(view)
                        obj.display?.presentation?.window?.let { window ->
                            settingsKeyboard?.close()
                            settingsKeyboard = PanelKeyboardBridge(view, window) { event -> ownsScene() && mouse.key(event) }
                        }
                    }
                }
            },
        ),
        ComposeViewPanelRegistration(
            R.id.terminal_launcher_panel,
            composeViewCreator={_,context -> ComposeView(context).apply {setContent {
                MaterialTheme {
                    LauncherStrip(spatialLauncher::open)
                }
            }}},
            settingsCreator={UIPanelSettings(shape=QuadShapeOptions(width=.34f,height=.16f),
                display=DpPerMeterDisplayOptions(),style=PanelStyleOptions(themeResourceId=R.style.EidolonTheme))},
            panelSetupWithComposeView = { view, obj, _ -> view.post {
                if(ownsScene()) obj.display?.presentation?.window?.let { window ->
                    bindGrip(R.id.terminal_launcher_panel, obj)
                    mouse.track(view)
                    keyboardPanels.add(PanelKeyboardBridge(view,window, linuxKeys = true) {event -> ownsScene() && (terminalPanel.key(event) || mouse.key(event) || keyboard.dispatch(event,"launcher"))})
                }
            } },
        ),
    ) + terminalPanel.registration + outlinePanel.registrations + videoPanel.registration + hud.registration + spatialLauncher.registrations + nativePanels.registration +
        nativePanels.decorationRegistration + nativePanels.candidateRegistration + TerminalImeController.registrations() + BuildHooks.additionalPanels()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        TerminalImeController.activity(this)
        BuildHooks.imeProbeActivity(this)
        BuildHooks.accept(intent,nativePanels,applicationContext,{scene},{recreate()})
        if (BuildConfig.DEBUG && intent?.action == "$packageName.NATIVE_TERMINAL") terminalPanel.show()
        outlinePanel.accept(intent)
        receiveSharedVideo(intent)
    }

    @Suppress("DEPRECATION")
    private fun chooseTerminalFont(slot: Int, termuxFolder: Boolean) {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                    if (termuxFolder) android.provider.DocumentsContract.buildDocumentUri("com.termux.documents", "/data/data/com.termux/files/home")
                    else android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
            }, if (slot == 4) 4202 else 4203)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "ファイル選択を開けませんでした", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun chooseTheme() {
        if (themePickerToken != null) return
        NativeSessionHost.beginThemeImport { token ->
            if (isDestroyed || isFinishing) { NativeSessionHost.cancelThemeImport(token); return@beginThemeImport }
            themePickerToken = token
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                }, THEME_PICKER)
            } catch (_: android.content.ActivityNotFoundException) {
                themePickerToken = null; NativeSessionHost.cancelThemeImport(token)
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("theme_picker_token", themePickerToken)
        outState.putString("pending_shared_video", pendingSharedVideo?.watchUrl)
        super.onSaveInstanceState(outState)
    }
    @Deprecated("Activity result bridge required by Spatial activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode in 4202..4203) {
            if (resultCode == RESULT_OK) data?.data?.let { terminalPanel.importFont(requestCode - 4198, it) }
            return
        }
        if (requestCode != THEME_PICKER) return
        val token = themePickerToken ?: return
        themePickerToken = null
        val uri = data?.data
        if (resultCode == RESULT_OK && uri != null) NativeSessionHost.readTheme(applicationContext,uri,token)
        else NativeSessionHost.cancelThemeImport(token)
    }

    private fun allowTermux() {
        NativeSessionHost.resetInput()
        if(checkSelfPermission(TermuxStarter.PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(TermuxStarter.PERMISSION),4202)
    }
    private fun openTermux() {
        NativeSessionHost.resetInput()
        val intent = packageManager.getLaunchIntentForPackage("com.termux")
        if (intent == null) {
            Toast.makeText(this, "Termux が見つかりません", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "Termux を開けませんでした", Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, "Termux の起動が許可されていません", Toast.LENGTH_SHORT).show()
        }
    }
    override fun onResume() {
        super.onResume()
        settingsResumeCount.intValue++
        deviceMetrics.start()
        resumed=true
        hud.setActive(ownsScene() && observedXr in setOf("VISIBLE", "FOCUSED"))
        if(ownsScene()) {keyboard.resume();NativeSessionHost.setActivityVisible(true,sceneEpoch,activityOwner)}
        activityHandler.removeCallbacks(guiHeartbeat)
        activityHandler.post(guiHeartbeat)
        refreshMouseScene()
        openPendingSharedVideo()
        Log.i(TAG, "activity_resumed version=${BuildConfig.VERSION_CODE}")
    }

    override fun onPause() {
        microgestures.invalidate()
        motionPreview.cancel()
        windowTransition.cancel()
        videoPanel.cancelMove()
        terminalPanel.setActive(false)
        outlinePanel.setVisible(false)
        fixedPanelGrips.values.forEach { it.grip.cancel() }
        deviceMetrics.stop()
        resumed=false
        activityHandler.removeCallbacks(guiHeartbeat)
        hud.setActive(false)
        spatialLauncher.setActive(false)
        mouse.setFocusedScene(null)
        val current=ownsScene()
        if(current) TerminalImeController.pause()
        keyboard.pause(resetInput=current)
        if(current) NativeSessionHost.setActivityVisible(false,sceneEpoch,activityOwner)
        Log.i(TAG, "activity_paused version=${BuildConfig.VERSION_CODE}")
        super.onPause()
    }

    fun dispatchImePanelKey(event: KeyEvent, source: String): Boolean = ownsScene() && keyboard.dispatch(event,source)
    fun resetImeShortcut() { keyboard.resetShortcutState() }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.repeatCount == 0) InputDebugLog.record { "keyboard action=${event.action}" }
        return (ownsScene() && (terminalPanel.key(event) || mouse.key(event) || keyboard.dispatch(event))) || super.dispatchKeyEvent(event)
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        mouse.focusChanged()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        mouse.focusChanged()
        if (!hasFocus && ownsScene() && !TerminalImeController.awaitingEditorFocus()) {
            keyboard.resetShortcutState()
            TerminalImeController.externalLoss()
            NativeSessionHost.resetInput()
        }
    }

    override fun onSessionStateChanged(state: SessionState) {
        super.onSessionStateChanged(state)
        xrScene=runCatching {scene}.getOrNull()
        observedXr=when (state) {
            SessionState.FOCUSED -> "FOCUSED"
            SessionState.VISIBLE -> "VISIBLE"
            else -> "IDLE"
        }
        if(!ownsScene()) return
        hud.setActive(resumed && observedXr in setOf("VISIBLE", "FOCUSED"))
        Log.i(TAG, "xr_state=$state version=${BuildConfig.VERSION_CODE}")
        if(state != SessionState.FOCUSED) { keyboard.resetShortcutState();TerminalImeController.externalLoss() }
        NativeSessionHost.setXrState(observedXr,sceneEpoch,activityOwner)
        refreshMouseScene()
        openPendingSharedVideo()
    }

    private fun updateFaultWindow() {
        if (NativeSessionHost.faultNotices.isEmpty() || !ownsScene() || !resumed || observedXr != "FOCUSED") {
            faultWindow?.destroy()
            faultWindow = null
            return
        }
        if (faultWindow != null) return
        val eye = runCatching { scene.getViewerPose() }.getOrNull() ?: return
        val center = (eye * Pose(Vector3(0f, .12f, 1.35f))).t
        val pose = ViewerPanelPlacement.facing(eye.t, center) ?: return
        faultWindow = Entity.create(listOf(Panel(R.id.app_fault_panel), Transform(pose)))
    }

    private fun dispatchPanelRequests() {
        if (!ownsScene() || !resumed || observedXr != "FOCUSED") return
        openPendingSettings()
        val target = NativeSessionHost.pendingTerminal.value ?: return
        NativeSessionHost.pendingTerminal.value = null
        spatialLauncher.openSettingsRoute(SettingsRoute.TOP)
        when (target) {
            TerminalLauncher.TERMUX -> terminalPanel.show()
            TerminalLauncher.OUTLINE -> if (BuildConfig.DEBUG) outlinePanel.show()
        }
    }

    private fun openPendingSettings() {
        val route = NativeSessionHost.pendingSettings.value ?: return
        if (!ownsScene() || !resumed || observedXr != "FOCUSED") return
        if (route == SettingsRoute.HAND_TAP) {
            spatialLauncher.openSettingsRoute(route)
            if (!NativeSessionHost.handTapSettingsShown.value) return
            closeSettingsWindow()
        } else {
            val viewer = runCatching { scene.getViewerPose() }.getOrNull() ?: return
            val center = (viewer * Pose(Vector3(.18f, -.085f, 1.8f))).t
            val pose = ViewerPanelPlacement.facing(viewer.t, center) ?: return
            spatialLauncher.openSettingsRoute(route)
            terminalPanel.releaseInput()
            settingsRoute.value = route
            val existing = settingsWindow
            if (existing == null) {
                settingsWindow = Entity.create(listOf(Panel(R.id.settings_panel), Transform(pose)))
            } else {
                fixedPanelGrips[R.id.settings_panel]?.grip?.cancel()
                existing.setComponent(Transform(pose))
            }
        }
        NativeSessionHost.pendingSettings.value = null
    }

    private fun closeSettingsWindow() {
        val current = settingsWindow ?: return
        settingsWindow = null
        if (ownsScene()) NativeSessionHost.shownSettings.value = null
        fixedPanelGrips.remove(R.id.settings_panel)?.close()
        settingsKeyboard?.close()
        settingsKeyboard = null
        current.destroy()
    }

    private fun refreshMouseScene() {
        updateFaultWindow()
        val focused = ownsScene() && resumed && observedXr == "FOCUSED"
        terminalPanel.setActive(focused)
        outlinePanel.setVisible(focused)
        if (focused && !staticPanelsFaced) {
            val eye = runCatching { scene.getViewerPose().t }.getOrNull()
            if (eye != null && launcher != null) {
                val panels = listOfNotNull(launcher)
                val poses = panels.map { ViewerPanelPlacement.facing(eye, it.getComponent<Transform>().transform.t) }
                if (poses.all { it != null }) {
                    panels.zip(poses).forEach { (body, pose) -> body.setComponent(Transform(checkNotNull(pose))) }
                    staticPanelsFaced = true
                }
            }
        }
        if (!focused) {
            microgestures.invalidate()
            motionPreview.cancel()
            windowTransition.cancel()
            videoPanel.cancelMove()
            fixedPanelGrips.values.forEach { it.grip.cancel() }
        }
        mouse.setFocusedScene(xrScene.takeIf { focused })
        spatialLauncher.setActive(focused)
        if (focused) {
            if (NativeSessionHost.launcherExpanded.value) spatialLauncher.showRequestedShelf()
            dispatchPanelRequests()
        }
    }

    override fun onSpatialShutdown() {
        faultWindow?.destroy()
        faultWindow = null
        microgestures.close()
        closeSettingsWindow()
        motionPreview.sceneClosing()
        windowTransition.sceneClosing()
        fixedPanelGrips.values.forEach { it.close() }
        fixedPanelGrips.clear()
        staticPanelsFaced = false
        mousepadAnchor.close()
        hud.close()
        terminalPanel.close()
        outlinePanel.close()
        videoPanel.close()
        spatialLauncher.close()
        mouse.setFocusedScene(null)
        NativeSessionHost.sceneClosing(activityOwner,sceneEpoch)
        xrScene=null;observedXr="IDLE"
        TerminalImeController.sceneClosing(this)
        BuildHooks.sceneClosing()
        keyboardPanels.forEach {it.close()};keyboardPanels.clear()
        nativePanels.close()
        launcher?.destroy();launcher=null
        sceneRequests?.cancel()
        sceneRequests = null
        Log.i(TAG, "spatial_shutdown version=${BuildConfig.VERSION_CODE}")
        super.onSpatialShutdown()
    }

    companion object {
        private val settingsColors = darkColorScheme(
            primary = Color(0xFFA8E5EF), onPrimary = Color(0xFF0D3540),
            secondaryContainer = Color(0xFF1E5361), onSecondaryContainer = Color(0xFFE0F6FA),
            onSurface = Color(0xFFECF6FA), onSurfaceVariant = Color(0xFFCBDCE4), outline = Color(0xFF6C899B),
        )
        internal const val CONTROL_X = -1.45f
        internal const val CONTROL_Y = 1.4f
        internal const val CONTROL_Z = 1.4f
        private const val TAG = "EidolonPhase0"
        private const val THEME_PICKER = 4201
    }
}
