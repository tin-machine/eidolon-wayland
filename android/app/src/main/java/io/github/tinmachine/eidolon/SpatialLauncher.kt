package io.github.tinmachine.eidolon

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Trace
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.meta.spatial.compose.ComposeViewPanelRegistration
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Query
import com.meta.spatial.core.SpatialSDKExperimentalAPI
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.ControllerPose
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.runtime.HitInfo
import com.meta.spatial.runtime.InputListener
import com.meta.spatial.runtime.PointerEventType
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.core.Vector2
import com.meta.spatial.toolkit.AvatarAttachment
import com.meta.spatial.toolkit.Controller
import com.meta.spatial.toolkit.ControllerType
import com.meta.spatial.runtime.Scene
import com.meta.spatial.toolkit.DpPerMeterDisplayOptions
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelStyleOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.toolkit.Visible
import com.meta.spatial.toolkit.getAbsoluteTransform

private const val HAND_SOURCE = -1L
private const val SHORTCUT_LEFT_HAND = -2L
private const val SHORTCUT_RIGHT_HAND = -3L
internal const val APP_SHELF_WIDTH = 2.4f
internal const val APP_SHELF_HEIGHT = 1.5f
private const val SHELF_DP_PER_METER = 540f

/** Convert Compose's top-left origin to the shelf's local plane, then lift the copy toward the user. */
internal fun shelfCardCopyPose(shelf: Pose, bounds: Rect) = shelf * Pose(Vector3(
    (bounds.center.x - .5f) * APP_SHELF_WIDTH, (.5f - bounds.center.y) * APP_SHELF_HEIGHT, -.06f))

internal enum class LauncherPreset(val title: String) {
    STANDARD("標準"), SUMMON("前方に呼ぶ"), PULL("手元から引き出す"), PINNED("棚を置いておく")
}

/** Scene owner for the common app shelf and the controller-side controls. */
internal class SpatialLauncher(
    context: Context,
    private val live: () -> Boolean,
    private val setupKeyboard: (ComposeView, android.view.Window) -> PanelKeyboardBridge,
    private val handsExtensions: () -> Set<String>,
    private val wantsResizeHands: () -> Boolean,
    private val resizeHands: (Scene, WristHandTracking.Pair) -> Unit,
    private val cancelResizeHands: () -> Unit,
    private val youtube: (YouTubeLink, Boolean) -> Unit,
) : AutoCloseable {
    private val preferences = context.getSharedPreferences("spatial_launcher", Context.MODE_PRIVATE)
    private val shelfAnchor = ShelfAnchor(preferences)
    private val handler = Handler(Looper.getMainLooper())
    private val preset = mutableStateOf(LauncherPreset.entries.firstOrNull {
        it.name == preferences.getString("preset", null)
    } ?: LauncherPreset.SUMMON)
    private val movingShelf = mutableStateOf(false)
    private var scene: Scene? = null
    private val visibility = WristVisibility()
    private val press = WristPress()
    private val hands = WristHandTracking()
    private val handTap = HandTapLauncher(preferences, NativeSessionHost.handTapAssignments(context))
    private val handTapGrip = HandTapGrip(
        assign = { slot, app -> if (app.host == launcherSourceKey(app.source)) handTap.assign(slot, app) },
        claim = { WristInputOwnership.controller = it },
        release = { if (WristInputOwnership.controller == it) WristInputOwnership.finishController(it) },
    )
    private val controllers = Query.where { has(Controller.id, AvatarAttachment.id, Transform.id) }
    private val appContext = context.applicationContext
    private val handTapGuide = HandTapGuide(appContext)
    private val handTapCatalogApps = mutableMapOf<HandTapSlot, Pair<HandTapAssignment, androidx.compose.runtime.State<HandTapGuide.App>>>()
    private var handTapPanel: Entity? = null
    private var handTapKeyboard: PanelKeyboardBridge? = null
    private var input = mutableStateOf(readSetting("wristInput", WristInput.AUTO))
    private var side = mutableStateOf(readSetting("wristSide", WristSide.LEFT))
    private val skin = mutableStateOf(readSetting("wristSkin", WristSkin.CIRCLE))
    private val wristStatus = mutableStateOf("追跡を待っています")
    private val calibrationStatus = mutableStateOf("")
    private val hover = mutableStateOf<WristAction?>(null)
    private val pressed = mutableStateOf<WristAction?>(null)
    private var wristPose: Pose? = null
    private var wristListener: Pair<SceneObject, Long>? = null
    @Volatile private var actualInput: WristInput? = null
    private var handNeutral = false
    private var handPinching = false
    private val handleDrag = LauncherHandleDrag()
    private val handleFeedback = mutableStateOf(HandleFeedback.IDLE)
    private var lastHandleSample: String? = null
    private var lastTheme = preferences.getString("lastDecor", "builtin") ?: "builtin"
    private var preview: Entity? = null

    private inline fun <reified T : Enum<T>> readSetting(key: String, fallback: T): T =
        runCatching { enumValueOf<T>(preferences.getString(key, null).orEmpty()) }.getOrDefault(fallback)

    private fun upKey() = if (side.value.left) "controllerUpLeft" else "controllerUpRight"
    private fun configuredUp(): Vector3? {
        val values = preferences.getString(upKey(), null)?.split(",")?.map { it.toFloatOrNull() } ?: return null
        if (values.size != 3 || values.any { it == null || !it.isFinite() }) return null
        val vector = Vector3(values[0]!!, values[1]!!, values[2]!!)
        return vector.takeIf { it.length() > .01f }?.normalize()
    }

    private fun calibrate() {
        val pose = controller(side.value.left)
        if (!active || !live() || pose == null) {
            calibrationStatus.value = "${side.value.title}のコントローラーを追跡できません"
            return
        }
        val up = pose.q.inverse() * Vector3(0f, 1f, 0f)
        preferences.edit().putString(upKey(), "${up.x},${up.y},${up.z}").apply()
        resetWrist()
        calibrationStatus.value = "${side.value.title}の向きを登録しました"
    }

    private var shelf by mutableStateOf<Entity?>(null)
    private var wrist: Entity? = null
    private var handle: Entity? = null
    private var shelfListener: Pair<SceneObject, Long>? = null
    private var shelfKeyboard: PanelKeyboardBridge? = null
    private var pinnedPose: Pose? = null
    private var explicitlyPinned = false
    private var poseBeforeMove: Pose? = null
    private var shelfGrip: PanelGrip? = null
    private var shelfSource: Long? = null
    private sealed interface Placement {
        val target: LauncherTarget
        val origin: ShelfCardOrigin
        class Button(override val target: LauncherTarget, override val origin: ShelfCardOrigin) : Placement
        class Window(override val target: LauncherTarget, override val origin: ShelfCardOrigin, val snapshot: LauncherUi) : Placement
    }
    private val placement = mutableStateOf<Placement?>(null)
    private data class Shortcut(val entity: Entity, val target: LauncherTarget, val bounds: Rect, val showDesktopId: Boolean)
    private val shortcuts = androidx.compose.runtime.mutableStateMapOf<Long, Shortcut>()
    private val shortcutMove = ShortcutButtonMove()
    private val movingShortcut = mutableStateOf<Long?>(null)
    private var shortcutClickBlockedUntil = 0L
    private var active = false
    private val menuPress = LeftMenuPress()
    private val leftMenuSettings = mutableStateOf(preferences.getBoolean("leftMenuSettings", false))
    private var reportedInputError = false
    private var lastInputFrameMs = 0L
    private val frame = object : Runnable {
        override fun run() {
            if (!active || !live()) return
            try {
                val now = SystemClock.elapsedRealtime()
                if (lastInputFrameMs != 0L && now - lastInputFrameMs > 150L) {
                    menuPress.reset()
                    // Drop stale grip samples, but keep the selected app available for another grab.
                    if (handleDrag.owner != null) InputDebugLog.record { "handle_cancel reason=stale_frame" }
                    cancelShortcutMove()
                    cancelResizeHands()
                    resetWrist()
                    handTapGuide.close()
                    handTapGrip.cancel()
                    handTap.reset()
                }
                lastInputFrameMs = now
                if (leftMenuSettings.value) {
                    val left = controllers.eval().firstOrNull { it.getComponent<AvatarAttachment>().type == "left_controller" }
                    val down = left?.let(::physicalController)?.buttonState?.let { it and ButtonBits.ButtonMenu != 0 }
                    if (menuPress.sample(down, now)) NativeSessionHost.openSettings(SettingsRoute.TOP)
                }
                scene?.let { sdk -> shelfAnchor.tick(sdk) { restored ->
                    pinnedPose = restored
                    explicitlyPinned = true
                    showShelf(restored)
                } }
                scene?.let(::updateHandTapGrip)
                traceWrist("Eidolon.wrist.update") { updateWrist() }
                reportedInputError = false
            } catch (e: RuntimeException) {
                if (!reportedInputError) {
                    android.util.Log.w("EidolonWrist", e.javaClass.simpleName)
                    InputDebugLog.record { "wrist_error type=${e.javaClass.simpleName}" }
                }
                reportedInputError = true
                wristStatus.value = "手首の入力を確認できません"
                cancelResizeHands()
                handTapGrip.cancel()
                handTap.reset()
                runCatching { handTapGuide.close() }
                runCatching { cancelShortcutMove() }
                runCatching { resetWrist() }
            }
            val searching = actualInput == null && placement.value == null && !movingShelf.value &&
                !shelfAnchor.busy && !handTap.needsTracking && handTapPanel == null && shortcuts.isEmpty() && !wantsResizeHands()
            handler.postDelayed(this, if (searching) 75L else 25L)
        }
    }

    val registrations = listOf(
        ComposeViewPanelRegistration(
            R.id.spatial_hand_tap_settings,
            composeViewCreator = { _, context -> ComposeView(context).apply { setContent {
                MaterialTheme { HandTapSettings(handTap, handTapGrip, ::closeHandTapSettings) }
            } } },
            settingsCreator = { settings(1.44f, 1.02f, 540f) },
            panelSetupWithComposeView = { view, obj, _ ->
                val owner = obj.entity?.id
                view.post {
                    if (owner != null && handTapPanel?.id == owner && live()) {
                        obj.display?.presentation?.window?.let {
                            handTapKeyboard?.close()
                            handTapKeyboard = setupKeyboard(view, it)
                        }
                    }
                }
            },
        ),
        ComposeViewPanelRegistration(
            R.id.spatial_app_shelf,
            composeViewCreator = { owner, context ->
                ComposeView(context).apply { setContent {
                    // A retained presentation must release its search field when its panel closes.
                    if (shelf?.id != owner.id) return@setContent
                    MaterialTheme {
                        LauncherSettings(
                            modifier = Modifier.fillMaxSize(),
                            close = ::hideShelf,
                            placeShelf = if (!shelfAnchor.fixed.value && !movingShelf.value) ::moveShelf else null,
                            finishShelf = if (movingShelf.value) ::finishShelfMove else null,
                            fixed = shelfAnchor.fixed.value,
                            anchorStatus = shelfAnchor.status.value,
                            toggleFix = {
                                if (shelfAnchor.fixed.value) {
                                    explicitlyPinned = false
                                    shelfAnchor.erase()
                                } else {
                                    if (movingShelf.value) finishShelfMove()
                                    shelf?.let { shelfAnchor.save(getAbsoluteTransform(it)) }
                                }
                            },
                            placeApp = ::beginAppPlacement,
                            cancelPlacement = if (placement.value != null) ::cancelAppPlacement else null,
                            placementFeedback = if (placement.value == null || handleFeedback.value == HandleFeedback.IDLE) null
                                else handleFeedback.value.caption,
                            youtube = youtube,
                            launcherControls = { this@SpatialLauncher.Presets() },
                            openConnectionSettings = { NativeSessionHost.openSettings(SettingsRoute.CONNECTIONS) },
                        )
                    }
                } }
            },
            settingsCreator = { settings(APP_SHELF_WIDTH, APP_SHELF_HEIGHT, SHELF_DP_PER_METER) },
            panelSetupWithComposeView = { view, object3d, _ ->
                val owner = object3d.entity?.id
                view.post {
                    if (owner != null && shelf?.id == owner && live()) {
                        shelfListener?.let { (obj, token) -> obj.removeInputListener(token) }
                        shelfListener = object3d to object3d.addInputListener(object : InputListener {
                            override fun onInput(receiver: SceneObject, hitInfo: HitInfo, sourceOfInput: Entity,
                                changed: Int, state: Int, downTime: Long): Boolean {
                                val trigger = changed and (ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR or PanelGrip.SQUEEZE)
                                if (movingShelf.value && trigger != 0 && physicalController(sourceOfInput) != null) {
                                    val pressed = state and trigger
                                    if (Integer.bitCount(pressed) == 1 && hitInfo.entity?.id == owner) {
                                        handler.post {
                                            val grip = shelfGrip ?: return@post
                                            if (shelf?.id == owner && !grip.active) {
                                                grip.begin(sourceOfInput, pressed)
                                                if (grip.active) {
                                                    shelfSource = sourceOfInput.id
                                                    WristInputOwnership.controller = sourceOfInput.id
                                                }
                                            }
                                        }
                                    }
                                    return true
                                }
                                if (changed and ButtonBits.ButtonThumbRU == 0 || ShelfReasonFocus.hovered == null) return false
                                if (state and ButtonBits.ButtonThumbRU != 0) handler.post { ShelfReasonFocus.request.intValue++ }
                                return true
                            }
                        })
                        object3d.display?.presentation?.window?.let {
                            shelfKeyboard?.close()
                            shelfKeyboard = setupKeyboard(view, it)
                        }
                    }
                }
            },
        ),
        ComposeViewPanelRegistration(
            R.id.spatial_launcher_wrist,
            composeViewCreator = { _, context -> ComposeView(context).apply { setContent {
                MaterialTheme { this@SpatialLauncher.WristMenu() }
            } } },
            settingsCreator = { settings(.40f, .40f, 400f) },
            panelSetupWithComposeView = { _, obj, _ ->
                val id = obj.entity?.id
                handler.post {
                    if (id != null && wrist?.id == id && live()) {
                        val token = obj.addInputListener(wristInputListener(id))
                        wristListener = obj to token
                    }
                }
            },
        ),
        ComposeViewPanelRegistration(
            R.id.spatial_launcher_handle,
            composeViewCreator = { _, context -> ComposeView(context).apply { setContent {
                MaterialTheme {
                    val stage = handleFeedback.value
                    val color = when (stage) {
                        HandleFeedback.IDLE -> Color(0xFF394B68)
                        HandleFeedback.AIMED -> Color(0xFF735300)
                        HandleFeedback.HELD -> Color(0xFF175680)
                        HandleFeedback.READY -> Color(0xFF116444)
                        HandleFeedback.OUT_OF_RANGE -> Color(0xFF833A33)
                    }
                    Column(Modifier.fillMaxSize().background(color), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stage.caption, color = Color.White, style = MaterialTheme.typography.labelLarge)
                        Text("棚を引く", color = Color.White, maxLines = 2)
                    }
                }
            } } },
            settingsCreator = { settings(.46f, .13f, 720f) },
        ),
        ComposeViewPanelRegistration(
            R.id.spatial_launcher_card_copy,
            composeViewCreator = { _, context -> ComposeView(context).apply { setContent {
                val selection = placement.value
                if (selection != null) MaterialTheme(colorScheme = launcherColors) {
                    val stage = handleFeedback.value
                    val outline = when (stage) {
                        HandleFeedback.IDLE -> Color(0xFFE5C5FA)
                        HandleFeedback.AIMED -> Color(0xFFFFD055)
                        HandleFeedback.HELD -> Color(0xFF83C7FF)
                        HandleFeedback.READY -> Color(0xFF73EEAF)
                        HandleFeedback.OUT_OF_RANGE -> Color(0xFFFF9583)
                    }
                    OutlinedCard(modifier = Modifier.fillMaxSize(),
                        colors = CardDefaults.outlinedCardColors(containerColor = shelfCardColor),
                        border = BorderStroke(3.dp, outline)) {
                        ShelfAppFace(NativeSessionHost.resolveLauncherApp(selection.target), selection.origin.showDesktopId,
                            Modifier.fillMaxSize()) {
                            Text(when (stage) {
                                HandleFeedback.IDLE -> "つかんで移動"
                                HandleFeedback.AIMED -> "照準が合いました"
                                HandleFeedback.HELD -> "移動中"
                                HandleFeedback.READY -> "離すと配置"
                                HandleFeedback.OUT_OF_RANGE -> "範囲外"
                            }, modifier = Modifier.widthIn(max = 76.dp), color = outline,
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            } } },
            settingsCreator = { cardSettings(placement.value?.origin?.bounds) },
            panelSetupWithComposeView = { _, _, entity ->
                handler.post { logCopyVisibility(entity) }
            },
        ),
        ComposeViewPanelRegistration(
            R.id.spatial_launcher_preview,
            composeViewCreator = { _, context -> ComposeView(context).apply { setContent {
                Box(Modifier.fillMaxSize().padding(3.dp).border(2.dp, Color(0xFFD6B2E7)), contentAlignment = Alignment.TopCenter) {
                    Text(placement.value?.let { NativeSessionHost.resolveLauncherApp(it.target).title } ?: "棚をここに置く", color = Color.White)
                }
            } } },
            settingsCreator = { settings(2.4f, 1.5f, 540f) },
        ),
        ComposeViewPanelRegistration(
            R.id.spatial_launcher_shortcut,
            composeViewCreator = { entity, context -> ComposeView(context).apply { setContent {
                MaterialTheme(colorScheme = launcherColors) {
                    val shortcut = shortcuts[entity.id]
                    if (shortcut != null) {
                        OutlinedCard(onClick = {
                            if (shortcutCanClick()) NativeSessionHost.openLauncherApp(shortcut.target)?.let {
                                android.widget.Toast.makeText(appContext, it, android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }, modifier = Modifier.fillMaxSize(), colors = CardDefaults.outlinedCardColors(containerColor = shelfCardColor),
                            border = if (movingShortcut.value == entity.id) BorderStroke(3.dp, Color(0xFF83C7FF))
                                else BorderStroke(1.dp, shelfCardOutline)) {
                            ShelfAppFace(NativeSessionHost.resolveLauncherApp(shortcut.target), shortcut.showDesktopId,
                                Modifier.fillMaxSize()) {
                                if (movingShortcut.value == entity.id) Text("移動中", color = Color(0xFF83C7FF))
                                else TextButton(onClick = {
                                    if (shortcutCanClick()) shortcuts.remove(entity.id)?.entity?.destroy()
                                }) { Text("削除") }
                            }
                        }
                    }
                }
            } } },
            settingsCreator = { entity -> cardSettings(shortcuts[entity.id]?.bounds) },
        ),
    )

    // A queued registration can still arrive after cancellation or deletion.
    private fun cardSettings(bounds: Rect?) = settings(bounds?.let { it.width * APP_SHELF_WIDTH } ?: .46f,
        bounds?.let { it.height * APP_SHELF_HEIGHT } ?: .13f, SHELF_DP_PER_METER)

    private fun settings(width: Float, height: Float, dpPerMeter: Float? = null) = UIPanelSettings(
        shape = QuadShapeOptions(width = width, height = height),
        display = dpPerMeter?.let { DpPerMeterDisplayOptions(dpPerMeter = it) } ?: DpPerMeterDisplayOptions(),
        style = PanelStyleOptions(themeResourceId = R.style.EidolonTheme),
    )

    @Composable
    fun Presets() {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("左コントローラーのメニュー短押しで設定", color = Color.White)
            androidx.compose.material3.Switch(leftMenuSettings.value, { enabled ->
                menuPress.reset()
                leftMenuSettings.value = enabled
                preferences.edit().putBoolean("leftMenuSettings", enabled).apply()
            })
        }
        val expanded = remember { mutableStateOf(false) }
        val colors = ButtonDefaults.outlinedButtonColors(
            contentColor = Color(0xFFD6C6FF),
            disabledContentColor = Color(0xFFAEB6C7),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { expanded.value = !expanded.value }, colors = colors) { Text("棚の表示方式") }
            Text(preset.value.title, color = Color.White)
        }
        WristSettings()
        OutlinedButton(onClick = { NativeSessionHost.openSettings(SettingsRoute.HAND_TAP) }, colors = colors) { Text("手のタップランチャー") }
        if (expanded.value) {
            for (row in LauncherPreset.entries.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in row) {
                        OutlinedButton(enabled = preset.value != option, onClick = { choose(option) }, colors = colors) {
                            Text(option.title)
                        }
                    }
                }
            }
        }
    }

    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    @Composable
    private fun WristSettings() {
        val expanded = remember { mutableStateOf(false) }
        OutlinedButton(onClick = { expanded.value = !expanded.value },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD6C6FF))) { Text("手首ランチャー") }
        if (!expanded.value) return
        Text(wristStatus.value, color = Color.White)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (value in WristInput.entries) {
                FilterChip(selected = input.value == value, label = { Text(value.title) }, onClick = {
                    input.value = value
                    preferences.edit().putString("wristInput", value.name).apply()
                    resetWrist()
                })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (value in WristSide.entries) {
                FilterChip(selected = side.value == value, label = { Text("${value.title}手首") }, onClick = {
                    side.value = value
                    preferences.edit().putString("wristSide", value.name).apply()
                    calibrationStatus.value = ""
                    resetWrist()
                })
            }
            OutlinedButton(onClick = ::calibrate) { Text("今の向きを登録") }
            OutlinedButton(onClick = {
                preferences.edit().remove(upKey()).apply()
                calibrationStatus.value = "${side.value.title}を標準の向きに戻しました"
                resetWrist()
            }) { Text("標準に戻す") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (value in WristSkin.entries) {
                FilterChip(selected = skin.value == value, label = { Text(value.title) }, onClick = {
                    skin.value = value
                    preferences.edit().putString("wristSkin", value.name).apply()
                    resetWrist()
                })
            }
        }
        Text(calibrationStatus.value.ifEmpty {
            if (configuredUp() == null) "標準の向き" else "${side.value.title}に登録した向き"
        }, color = Color.White)
    }

    @Composable
    private fun WristMenu() = WristWheel(hover.value, pressed.value, skin.value)

    private fun dispatch(action: WristAction) {
        if (!active || !live() || !visibility.shown) return
        val theme = NativeSessionHost.themeUi.value
        when (action) {
            WristAction.APPS -> open()
            WristAction.SETTINGS -> NativeSessionHost.openSettings(SettingsRoute.WRIST)
            WristAction.RECALL -> if (preset.value == LauncherPreset.STANDARD) NativeSessionHost.showLauncher() else summon(force = true)
            WristAction.MOTION -> if (!theme.loading) NativeSessionHost.setTheme(theme.selection, !theme.reduced)
            WristAction.DECOR -> if (!theme.loading) {
                if (theme.selection == "off") NativeSessionHost.setTheme(lastTheme)
                else {
                    lastTheme = theme.selection
                    preferences.edit().putString("lastDecor", lastTheme).apply()
                    NativeSessionHost.setTheme("off")
                }
            }
        }
    }

    private fun selectionButton() = if (side.value.left) ButtonBits.ButtonTriggerR else ButtonBits.ButtonTriggerL

    private fun wristInputListener(id: Long) = object : InputListener {
        override fun onInput(receiver: SceneObject, hitInfo: HitInfo, sourceOfInput: Entity,
            changed: Int, state: Int, downTime: Long): Boolean {
            if (movingShelf.value || actualInput != WristInput.CONTROLLERS) return false
            val button = selectionButton()
            if (changed and button == 0) return false
            val controller = runCatching { sourceOfInput.getComponent<Controller>() }.getOrNull()
            if (controller?.type != ControllerType.CONTROLLER) return false
            handler.post {
                if (!active || !live() || movingShelf.value || wrist?.id != id || actualInput != WristInput.CONTROLLERS) return@post
                if (this@SpatialLauncher.controller(side.value.left) == null ||
                    this@SpatialLauncher.controller(side.value.opposite.left) == null) {
                    resetWrist()
                    return@post
                }
                val target = targetAt(hitInfo.point)
                hover.value = target
                if (state and button != 0) {
                    press.start(sourceOfInput.id, target)
                    pressed.value = press.action
                    if (press.held) WristInputOwnership.controller = sourceOfInput.id
                } else {
                    val action = press.release(sourceOfInput.id, target)
                    pressed.value = press.action
                    if (WristInputOwnership.controller == sourceOfInput.id) WristInputOwnership.finishController(sourceOfInput.id)
                    action?.let(::dispatch)
                }
            }
            return true
        }

        override fun onPointerEvent(receiver: SceneObject, hitInfo: HitInfo, type: Int,
            sourceOfInput: Entity, scrollInfo: Vector2, semanticType: Int) {
            handler.post {
                if (wrist?.id != id || actualInput != WristInput.CONTROLLERS) return@post
                if (type == PointerEventType.Cancel.id) cancelPress()
                else if (type == PointerEventType.Unhover.id) hover.value = null
                else hover.value = targetAt(hitInfo.point)
            }
        }

        override fun stopInput(receiver: SceneObject, sourceOfInput: Entity, downTime: Long) {
            handler.post { if (wrist?.id == id && WristInputOwnership.controller == sourceOfInput.id) cancelPress() }
        }
    }

    private fun targetAt(point: Vector3): WristAction? {
        val local = wristPose?.inverse()?.times(point) ?: return null
        // WristWheel uses a 160dp circle in a 400dp/m panel (see settings below).
        return WristAction.hit(.5f + local.x / .40f, .5f - local.y / .40f, skin.value)
    }

    fun bind(scene: Scene, objects: SceneObjectSystem) {
        close()
        this.scene = scene
        handTapGuide.bind(scene, objects)
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        menuPress.reset()
        handler.removeCallbacks(frame)
        lastInputFrameMs = 0L
        if (value) {
            shelf?.setComponent(Visible(true))
            handTapPanel?.setComponent(Visible(true))
            shortcuts.values.forEach { it.entity.setComponent(Visible(true)) }
            handler.post(frame)
        } else {
            cancelShortcutMove()
            cancelResizeHands()
            shelfAnchor.cancel(scene)
            NativeSessionHost.cancelLauncherPlacement()
            cancelAppPlacement()
            finishShelfMove(save = false)
            shelf?.setComponent(Visible(false))
            shortcuts.values.forEach { it.entity.setComponent(Visible(false)) }
            handTapGuide.close()
            handTapPanel?.setComponent(Visible(false))
            handTapGrip.cancel()
            handTap.reset()
            resetWrist()
        }
    }

    fun openForConnection(source: LauncherSource) {
        NativeSessionHost.shelfHostFilter.value = source.profile
        if (!active || !live() || preset.value == LauncherPreset.STANDARD) NativeSessionHost.showLauncher()
        else summon()
    }

    fun showRequestedShelf() {
        if (active && live()) summon(force = preset.value == LauncherPreset.STANDARD)
    }

    fun open() {
        NativeSessionHost.shelfHostFilter.value = null
        if (!active || !live() || preset.value == LauncherPreset.STANDARD) {
            NativeSessionHost.showLauncher()
            return
        }
        if (preset.value == LauncherPreset.PINNED && shelf != null) hideShelf() else summon()
    }

    private fun choose(value: LauncherPreset) {
        NativeSessionHost.cancelLauncherPlacement()
        cancelAppPlacement()
        hideShelf()
        resetWrist()
        preset.value = value
        preferences.edit().putString("preset", value.name).apply()
        handler.removeCallbacks(frame)
        if (active) handler.post(frame)
        if (value == LauncherPreset.STANDARD) {
            NativeSessionHost.showLauncher()
        } else {
            summon()
        }
    }

    internal fun openSettingsRoute(route: SettingsRoute) {
        hideShelf()
        if (route == SettingsRoute.HAND_TAP) openHandTapSettings()
        else if (handTapPanel != null) closeHandTapSettings()
    }

    private fun openHandTapSettings() {
        if (!active || !live() || handTapPanel != null) return
        val eye = viewer() ?: return
        val pose = ViewerPanelPlacement.facing(eye.t, (eye * Pose(Vector3(0f, -.08f, 1.42f))).t) ?: return
        handTap.edit(true)
        NativeSessionHost.handTapSettingsShown.value = true
        handTapPanel = Entity.create(listOf(Panel(R.id.spatial_hand_tap_settings), Transform(pose)))
        NativeSessionHost.spatialShelfOpen = true
        NativeSessionHost.refreshLauncherMenu()
    }

    private fun closeHandTapSettings() {
        handTapGrip.closePanel()
        handTapGuide.close()
        handTapKeyboard?.close()
        handTapKeyboard = null
        handTapPanel?.destroy()
        handTapPanel = null
        NativeSessionHost.handTapSettingsShown.value = false
        NativeSessionHost.spatialShelfOpen = shelf != null
        handTap.edit(false)
    }

    private fun updateHandTapGrip(sdk: Scene) {
        val panel = handTapPanel ?: return
        if (movingShelf.value || placement.value != null ||
            NativeSessionHost.isLayoutEditing() || NativeSessionHost.appDialog.value != null ||
            TerminalImeController.activeState.value) {
            handTapGrip.cancel()
            return
        }
        val sources = controllers.eval().filter { physicalController(it) != null }
        for (side in WristSide.entries) {
            val attachment = if (side.left) "left_controller" else "right_controller"
            val source = sources.singleOrNull { it.getComponent<AvatarAttachment>().type == attachment }
            val aim = source?.takeIf { controller(side.left) != null }?.let(::getAbsoluteTransform)
            if (source == null || aim == null || !valid(aim) || aim.q.norm() !in .9f..1.1f) {
                handTapGrip.lose(side)
                continue
            }
            val controller = source.getComponent<Controller>()
            val button = if (side.left) ButtonBits.ButtonSqueezeL else ButtonBits.ButtonSqueezeR
            val owner = WristInputOwnership.controller
            val available = if (handTapGrip.drag == null) owner == null else owner == source.id
            // Resolve the ray again on release. A hover hit can belong to an earlier pose.
            handTapGrip.sample(side, source.id, controller.buttonState and button != 0, available) {
                sdk.lineSegmentIntersect(aim.t, aim * Vector3(0f, 0f, 8f))
                    ?.takeIf { it.entity?.id == panel.id }
                    ?.textureCoordinate?.let { Offset(it.x, it.y) }
            }
        }
    }

    private fun handTapApp(slot: HandTapSlot): HandTapGuide.App? {
        val assigned = handTap.assignments[slot] ?: return null
        // Resolve catalog metadata only when the assignment or observed Compose state changes.
        val cached = handTapCatalogApps[slot]
        if (cached != null && cached.first === assigned) return cached.second.value
        val view = androidx.compose.runtime.derivedStateOf {
            val app = NativeSessionHost.resolveLauncherApp(assigned.target)
            val icon = HandTapIconSource(assigned.host, assigned.app, app.entry.label, app.entry.icon,
                app.entry.iconHash, app.entry.iconPng, app.refusal ?: app.host)
            HandTapGuide.App(icon, app.runState())
        }
        handTapCatalogApps[slot] = assigned to view
        return view.value
    }

    private fun launchHandTap(slot: HandTapSlot) {
        if (!active || !live() || handTap.editing) return
        val app = handTap.assignments[slot] ?: return
        val refusal = NativeSessionHost.openLauncherApp(app.target)
        val message = refusal ?: "${app.label} · 起動をリクエストしました"
        android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun summon(force: Boolean = false) {
        if (!active || !live() || movingShelf.value) return
        if (!force && shelfAnchor.fixed.value && pinnedPose == null) {
            shelfAnchor.find()
            return
        }
        if (force && shelfAnchor.busy) shelfAnchor.cancel(scene)
        val pose = if ((explicitlyPinned || preset.value == LauncherPreset.PINNED) && !force) pinnedPose else null
        val location = pose ?: viewer()?.let { eye ->
            ViewerPanelPlacement.facing(eye.t, (eye * Pose(Vector3(0f, -.05f, 1.55f))).t)
        } ?: return
        if (preset.value == LauncherPreset.PINNED || explicitlyPinned) pinnedPose = location
        showShelf(location)
    }

    private fun showShelf(location: Pose) {
        if (!active || !live() || !valid(location)) return
        NativeSessionHost.launcherExpanded.value = false
        val existing = shelf
        if (existing != null) {
            NativeSessionHost.refreshVisibleShelf()
            existing.setComponent(Transform(location))
            return
        }
        shelf = Entity.create(listOf(Panel(R.id.spatial_app_shelf), Transform(location)))
        NativeSessionHost.spatialShelfOpen = true
        NativeSessionHost.refreshVisibleShelf()
    }

    private fun hideShelf() {
        cancelAppPlacement()
        finishShelfMove(save = false)
        shelfAnchor.cancel(scene)
        shelfListener?.let { (obj, token) -> runCatching { obj.removeInputListener(token) } }
        shelfListener = null
        ShelfReasonFocus.clear()
        if (shelf != null) NativeSessionHost.appDialog.value = null
        shelfKeyboard?.close()
        shelfKeyboard = null
        shelf?.destroy()
        shelf = null
        NativeSessionHost.spatialShelfOpen = handTapPanel != null
    }

    private fun moveShelf() {
        val entity = shelf ?: return
        if (movingShelf.value || shelfAnchor.fixed.value) return
        cancelAppPlacement()
        cancelPress()
        poseBeforeMove = getAbsoluteTransform(entity)
        shelfGrip = PanelGrip(entity, { viewer()?.t }, { movingShelf.value && live() && active && shelf == entity },
            buttons = PanelGrip.SQUEEZE or ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR,
            aim = { _, button -> controller(button == ButtonBits.ButtonTriggerL || button == ButtonBits.ButtonSqueezeL) },
            accepts = ::validDrop, finished = { pose ->
                if (movingShelf.value) finishShelfMove(save = pose != null, releasedPose = pose)
            })
        movingShelf.value = true
    }

    private fun physicalController(source: Entity): Controller? =
        runCatching { source.getComponent<Controller>() }.getOrNull()
            ?.takeIf { it.isActive && it.type == ControllerType.CONTROLLER }

    private fun finishShelfMove() = finishShelfMove(save = true)

    private fun finishShelfMove(save: Boolean, releasedPose: Pose? = null) {
        if (!movingShelf.value) return
        movingShelf.value = false
        val panel = shelf
        val grip = shelfGrip
        val finalPose = releasedPose ?: panel?.let(::getAbsoluteTransform)
        grip?.cancel()
        if (panel != null) {
            val pose = finalPose ?: getAbsoluteTransform(panel)
            val accepted = save && valid(pose)
            if (accepted) { panel.setComponent(Transform(pose)); pinnedPose = pose; explicitlyPinned = true }
            else poseBeforeMove?.let { panel.setComponent(Transform(it)) }
        }
        shelfSource?.let { source ->
            if (WristInputOwnership.controller == source) WristInputOwnership.finishController(source)
        }
        shelfSource = null
        shelfGrip = null
        poseBeforeMove = null
    }

    private fun viewer(): Pose? = runCatching { scene?.getViewerPose() }.getOrNull()?.takeIf(::valid)

    @OptIn(SpatialSDKExperimentalAPI::class)
    private fun controller(left: Boolean): Pose? {
        val sample = runCatching { scene?.getControllerPoseAtTime(left, SystemClock.elapsedRealtimeNanos()) }.getOrNull()
        if (sample == null || sample.flags and ControllerPose.TrackedBits != ControllerPose.TrackedBits) return null
        val pose = sample.pose.takeIf(::valid) ?: return null
        val norm = pose.q.norm()
        return if (norm in .9f..1.1f) Pose(pose.t, pose.q.normalize()) else null
    }

    private inline fun <T> traceWrist(section: String, block: () -> T): T {
        if (!Trace.isEnabled()) return block()
        Trace.beginSection(section)
        return try { block() } finally { Trace.endSection() }
    }

    internal fun sampleShortcutHands(): WristHandTracking.Pair {
        val sdk = scene ?: return WristHandTracking.Pair(null, null)
        val extensions = handsExtensions()
        if ("XR_FB_hand_tracking_aim" !in extensions || "XR_EXT_hand_tracking" !in extensions) {
            return WristHandTracking.Pair(null, null)
        }
        return hands.sample(sdk, "XR_EXT_hand_tracking_data_source" in extensions)
    }

    internal fun shortcutsBusy(): Boolean =
        handTapGrip.drag != null || movingShelf.value || placement.value != null ||
            press.held || handleDrag.owner != null || shortcutMove.source != null || handPinching ||
            WristInputOwnership.controller != null || SystemClock.elapsedRealtime() < WristInputOwnership.handTailUntil

    private fun updateWrist() {
        if (handTapGrip.drag != null) {
            cancelShortcutMove()
            handTap.reset()
            handTapGuide.close()
            if (wrist != null) dropWrist()
            return
        }
        val sdk = scene ?: return
        val menuSide = side.value
        val selectedInput = input.value
        val extensions = handsExtensions()
        val canSampleHands = "XR_FB_hand_tracking_aim" in extensions && "XR_EXT_hand_tracking" in extensions
        // With the wrist off, the shelf can still provide a controller placement handle.
        val mode = if (selectedInput == WristInput.OFF && placement.value != null) WristInput.CONTROLLERS else selectedInput
        val app = placement.value
        val unobstructed = "XR_EXT_hand_tracking_data_source" in extensions
        var handPair = if (canSampleHands && handTap.needsTracking) hands.sample(sdk, unobstructed, contacts = true) else null
        var supportController: Pose? = null
        var touchPointer: LauncherHandleDrag.Pointer? = null
        fun sampleHands(): WristHandTracking.Pair = handPair ?: traceWrist("Eidolon.wrist.hands") {
            hands.sample(sdk, "XR_EXT_hand_tracking_data_source" in extensions)
        }.also { handPair = it }
        // In automatic mode a physical controller can take aim even after selecting the card with a hand.
        val preferred = if (app != null && handleDrag.owner == null) null else actualInput
        val next = selectTrackedWristInput(mode, preferred) { source ->
            if (source == WristInput.CONTROLLERS) {
                traceWrist("Eidolon.wrist.controllers") {
                    supportController = controller(menuSide.left)
                    val tracked = controller(menuSide.opposite.left) != null
                    if (tracked && (app != null || preset.value == LauncherPreset.PULL)) {
                        touchPointer = controllerPointer(menuSide.opposite)
                    }
                    tracked && (if (app != null) touchPointer != null else supportController != null)
                }
            } else {
                canSampleHands && sampleHands().let { pair ->
                    (app != null || pair.get(menuSide) != null) && pair.get(menuSide.opposite)?.aim != null
                }
            }
        }
        if (next != actualInput) {
            if (app != null) InputDebugLog.record { "handle_source side=${menuSide.opposite} input=${next ?: "untracked"}" }
            resetWrist()
            actualInput = next
        }
        wristStatus.value = when {
            selectedInput == WristInput.OFF -> "手首表示はオフです"
            next != null -> "${next.title} · ${menuSide.title}手首"
            selectedInput == WristInput.HANDS && !canSampleHands -> "この環境では素手の追跡を開始できません"
            selectedInput == WristInput.HANDS && !hands.usable -> "素手の追跡を利用できません"
            selectedInput == WristInput.CONTROLLERS -> "両方のコントローラーを追跡できません"
            else -> "両手を追跡できる位置で呼び出してください"
        }
        val now = SystemClock.elapsedRealtime()
        if (!handTap.needsTracking) handTapGuide.close()
        val view = if (handTap.needsTracking || next != null || shortcuts.isNotEmpty()) viewer() else null
        val eye = view?.t?.let { HandTapPoint(it.x, it.y, it.z) }
        val handTapOwns = handTap.update(handPair, eye, now,
            busy = movingShelf.value || placement.value != null || press.held || handleDrag.owner != null ||
                shortcutMove.source != null ||
                handPinching || NativeSessionHost.isLayoutEditing() || NativeSessionHost.windowOperationActive() ||
                TerminalImeController.activeState.value ||
                NativeSessionHost.appDialog.value != null,
            guide = { side, reading, stage, selectedIndex ->
                handTapGuide.draw(side, reading, stage, now, selectedIndex, view, ::handTapApp)
            },
            launch = ::launchHandTap,
        )
        handTapGuide.flushIcons()
        if (handTapOwns) WristInputOwnership.handTailUntil = now + 100L
        if (shortcuts.isNotEmpty()) {
            val blocked = handTapOwns || app != null || movingShelf.value || press.held || handleDrag.owner != null ||
                NativeSessionHost.isLayoutEditing() || NativeSessionHost.windowOperationActive() ||
                TerminalImeController.activeState.value || NativeSessionHost.appDialog.value != null ||
                WristInputOwnership.controller?.let { it != shortcutMove.source } == true
            if (blocked || view == null) cancelShortcutMove()
            else if (updateShortcutMove(sdk, view, if (canSampleHands) sampleHands() else null)) {
                cancelResizeHands()
                return
            }
        }
        if (wantsResizeHands() && canSampleHands) {
            if (shortcutsBusy()) cancelResizeHands() else resizeHands(sdk, sampleHands())
        }
        val handMode = next == WristInput.HANDS
        val support = if (handMode) handPair?.get(menuSide)?.palm else supportController
        if (app is Placement.Window) {
            val latest = NativeSessionHost.launcherUi.value
            if (latest.runtime != app.snapshot.runtime || latest.capture != app.snapshot.capture ||
                latest.session != app.snapshot.session || latest.revision != app.snapshot.revision ||
                latest.entries.none { it.id == app.target.fallback.id }) {
                cancelAppPlacement()
            }
        }
        val shelfHome = placement.value?.origin?.bounds?.let { bounds ->
            shelf?.let { shelfCardCopyPose(getAbsoluteTransform(it), bounds) }
        }
        if (next == null || view == null) {
            if (next != null) resetWrist()
            if (shelfHome != null) updateHandle(sdk, shelfHome, view, null)
            return
        }
        val relativeUp = if (handMode) Vector3(0f, -1f, 0f) else configuredUp() ?: Vector3(0f, 1f, 0f)
        val menuPose = support?.let { Pose(it.t + Vector3(0f, .14f, .025f), view.q) }
        val holding = press.held || handleDrag.owner != null
        val shown = support != null && !(handMode && handTap.previewing.value) && selectedInput != WristInput.OFF &&
            visibility.update((support.q * relativeUp).y, now, holding)
        if (shown && menuPose != null) {
            if (!holding || wristPose == null) wristPose = menuPose
            val pose = checkNotNull(wristPose)
            val menu = wrist
            if (menu == null) wrist = Entity.create(listOf(Panel(R.id.spatial_launcher_wrist), Transform(pose)))
            else menu.setComponent(Transform(pose))
        } else if (wrist != null) dropWrist(keepAppHandle = true)

        val home = when {
            shelfHome != null -> shelfHome
            shown && menuPose != null && preset.value == LauncherPreset.PULL -> menuPose * Pose(Vector3(0f, -.26f, 0f))
            else -> null
        }
        val hand = if (handMode && !handTapOwns) handPair?.get(menuSide.opposite) else null
        val captured = if (home != null) {
            val pointer = when {
                !handMode -> touchPointer
                hand?.aim != null -> LauncherHandleDrag.Pointer(HAND_SOURCE, hand.aim, if (hand.pinching) 1 else 0)
                else -> null
            }
            updateHandle(sdk, home, view, pointer)
        } else {
            clearHandle()
            false
        }
        if (hand?.aim != null) updateHandInput(sdk, hand.aim, hand.pinching, captured)
    }

    private fun shortcutCanClick() = active && live() && shortcutMove.source == null &&
        SystemClock.elapsedRealtime() >= shortcutClickBlockedUntil

    private fun updateShortcutMove(sdk: Scene, view: Pose, handPair: WristHandTracking.Pair?): Boolean {
        val inputs = buildList {
            for (side in WristSide.entries) {
                val hand = handPair?.get(side)
                val squeeze = if (side.left) ButtonBits.ButtonSqueezeL else ButtonBits.ButtonSqueezeR
                val trigger = if (side.left) ButtonBits.ButtonTriggerL else ButtonBits.ButtonTriggerR
                val controller = if (controller(side.left) != null) controllerPointer(side) else null
                // Treat a primary press as unavailable, so switching buttons while held cannot start a grab.
                if (controller != null && (controller.source == shortcutMove.source || controller.buttons and trigger == 0)) {
                    add(ShortcutButtonMove.Pointer(controller.source, controller.aim, controller.buttons and squeeze != 0))
                }
                val handSource = if (side.left) SHORTCUT_LEFT_HAND else SHORTCUT_RIGHT_HAND
                if (hand?.aim != null && (handSource == shortcutMove.source || !hand.pinching)) {
                    add(ShortcutButtonMove.Pointer(handSource, hand.aim, hand.gripping))
                }
            }
        }
        val update = shortcutMove.sample(view.t, inputs) { aim ->
            val hit = sdk.lineSegmentIntersect(aim.t, aim * Vector3(0f, 0f, 8f))?.entity?.id
            hit?.let(shortcuts::get)?.let { ShortcutButtonMove.Target(it.entity.id, getAbsoluteTransform(it.entity)) }
        }
        if (update == null) {
            // An out-of-range preview keeps its owner and stays at the last valid position.
            val source = shortcutMove.source ?: return false
            if (source == SHORTCUT_LEFT_HAND || source == SHORTCUT_RIGHT_HAND) {
                WristInputOwnership.handTailUntil = SystemClock.elapsedRealtime() + 100L
            }
            return true
        }
        applyShortcutMove(update)
        return true
    }

    private fun cancelShortcutMove() {
        shortcutMove.cancel()?.let(::applyShortcutMove)
    }

    private fun applyShortcutMove(update: ShortcutButtonMove.Update) {
        val moving = update.phase == ShortcutButtonMove.Phase.GRABBED || update.phase == ShortcutButtonMove.Phase.MOVING
        val hand = update.source == SHORTCUT_LEFT_HAND || update.source == SHORTCUT_RIGHT_HAND
        if (hand) WristInputOwnership.handTailUntil = SystemClock.elapsedRealtime() + 100L
        else if (moving) WristInputOwnership.controller = update.source
        else if (WristInputOwnership.controller == update.source) WristInputOwnership.finishController(update.source)
        movingShortcut.value = update.target.takeIf { moving }
        if (!moving) shortcutClickBlockedUntil = SystemClock.elapsedRealtime() + 100L
        shortcuts[update.target]?.entity?.setComponent(Transform(update.pose))
        if (update.phase != ShortcutButtonMove.Phase.MOVING) InputDebugLog.record {
            "shortcut_move state=${update.phase} input=${if (hand) "hand" else "controller"}"
        }
    }

    private fun controllerPointer(side: WristSide): LauncherHandleDrag.Pointer? {
        val attachment = if (side.left) "left_controller" else "right_controller"
        val entity = controllers.eval().singleOrNull {
            it.getComponent<AvatarAttachment>().type == attachment && physicalController(it) != null
        } ?: return null
        val aim = getAbsoluteTransform(entity)
        if (!valid(aim) || aim.q.norm() !in .9f..1.1f) return null
        val buttons = if (side.left) ButtonBits.ButtonTriggerL or ButtonBits.ButtonSqueezeL
            else ButtonBits.ButtonTriggerR or ButtonBits.ButtonSqueezeR
        return LauncherHandleDrag.Pointer(entity.id, aim, entity.getComponent<Controller>().buttonState and buttons)
    }

    private fun updateHandle(sdk: Scene, home: Pose, view: Pose?, pointer: LauncherHandleDrag.Pointer?): Boolean {
        val item = handle ?: run {
            val panel = if (placement.value == null) R.id.spatial_launcher_handle else R.id.spatial_launcher_card_copy
            Entity.create(listOf(Panel(panel), Transform(home))).also { handle = it }
        }
        val before = handleDrag.owner
        val available = pointer?.takeIf { !press.held && !movingShelf.value &&
            (WristInputOwnership.controller == null || WristInputOwnership.controller == it.source) }
        val hit = if (before == null && available != null) sdk.lineSegmentIntersect(
            available.aim.t, available.aim * Vector3(0f, 0f, 8f))?.entity?.id else null
        val aimed = hit == item.id
        if (InputDebugLog.enabled && placement.value != null) {
            val ray = when {
                pointer == null -> "untracked"
                available == null -> "busy"
                before != null -> "captured"
                aimed -> "handle"
                hit != null -> "other"
                else -> "miss"
            }
            val sample = "handle_input source=${actualInput ?: "none"} side=${side.value.opposite} ray=$ray buttons=${pointer?.buttons ?: 0}"
            if (lastHandleSample != sample) InputDebugLog.record { sample }
            lastHandleSample = sample
        } else lastHandleSample = null
        val frame = if (view != null) handleDrag.sample(home, view.t, available, aimed, placingApp = placement.value != null) else {
            handleDrag.reset()
            LauncherHandleDrag.Frame(HandleFeedback.IDLE, home)
        }
        val owner = handleDrag.owner
        if (before != owner) {
            releaseHandleInput(before)
            if (owner != null && owner != HAND_SOURCE) WristInputOwnership.controller = owner
        }
        if (owner == HAND_SOURCE) WristInputOwnership.handTailUntil = SystemClock.elapsedRealtime() + 100L
        if (placement.value != null && handleFeedback.value != frame.feedback)
            InputDebugLog.record { "handle_feedback state=${frame.feedback}" }
        if (before != null && owner == null) InputDebugLog.record {
            "handle_end result=${when {
                frame.drop != null -> "placed"
                available?.source != before -> "tracking_lost"
                frame.releasedAt == HandleFeedback.HELD -> "too_short"
                else -> "out_of_range"
            }}"
        }
        handleFeedback.value = frame.feedback
        if (placement.value != null && frame.releasedAt != null && frame.drop == null) {
            NativeSessionHost.launcherPlacementMessage.value = if (frame.releasedAt == HandleFeedback.HELD)
                "移動が 20 cm 未満でした。アプリカードをもう一度つかみ、緑色になったら離してください。"
            else "配置範囲の外です。アプリカードをもう一度つかみ、頭から 0.6〜4 m の範囲に置いてください。"
        }
        item.setComponent(Transform(frame.pose))
        // The button preview is the moving, viewer-facing app label itself.
        if (owner != null && placement.value !is Placement.Button && frame.feedback != HandleFeedback.OUT_OF_RANGE) {
            val ghost = preview
            if (ghost == null) preview = Entity.create(listOf(Panel(R.id.spatial_launcher_preview, MeshCollision.NoCollision), Transform(frame.pose)))
            else ghost.setComponent(Transform(frame.pose))
        } else clearPreview()
        frame.drop?.let { pose ->
            val app = placement.value
            if (app == null) showShelf(pose) else commitAppPlacement(app, pose)
        }
        return before != null || owner != null
    }

    private fun releaseHandleInput(owner: Long?) {
        if (owner != null && owner != HAND_SOURCE && WristInputOwnership.controller == owner)
            WristInputOwnership.finishController(owner)
    }

    private fun updateHandInput(sdk: Scene, aim: Pose, pinching: Boolean, handleCaptured: Boolean) {
        if (press.held || handleCaptured) WristInputOwnership.handTailUntil = SystemClock.elapsedRealtime() + 100L
        val hit = if (wrist != null && !handleCaptured) sdk.lineSegmentIntersect(aim.t, aim * Vector3(0f, 0f, 8f)) else null
        val target = if (wrist?.id != null && wrist?.id == hit?.entity?.id) hit?.point?.let(::targetAt) else null
        hover.value = target
        if (!handleCaptured && !movingShelf.value && pinching && !handPinching && handNeutral) press.start(HAND_SOURCE, target)
        if (!pinching && handPinching) press.release(HAND_SOURCE, target)?.let(::dispatch)
        pressed.value = press.action
        handPinching = pinching
        if (!pinching) handNeutral = true
    }

    private fun clearPreview() {
        preview?.destroy()
        preview = null
    }

    private fun clearHandle() {
        if (handleDrag.owner != null) InputDebugLog.record { "handle_cancel reason=reset" }
        releaseHandleInput(handleDrag.owner)
        handleDrag.reset()
        handleFeedback.value = HandleFeedback.IDLE
        handle?.destroy()
        handle = null
        lastHandleSample = null
        clearPreview()
    }

    private fun logCopyVisibility(entity: Entity) {
        if (!InputDebugLog.enabled || handle?.id != entity.id) return
        val bounds = placement.value?.origin?.bounds ?: return
        val eye = viewer()?.t ?: return
        val point = getAbsoluteTransform(entity).t
        // Record whether the shelf occludes this copy. This is a sight-line probe, independent of hand input.
        val hit = scene?.lineSegmentIntersect(eye, point + (point - eye) * .05f)?.entity?.id
        val visibility = when (hit) { entity.id -> "copy"; null -> "miss"; shelf?.id -> "shelf"; else -> "other" }
        InputDebugLog.record { "card_copy center=${bounds.center.x},${bounds.center.y} sight=$visibility" }
    }

    private fun beginAppPlacement(target: LauncherTarget, state: LauncherUi, shortcut: Boolean, origin: ShelfCardOrigin) {
        if (!active || !live() || shelf == null) return
        if (shortcut && shortcuts.size >= 4) {
            NativeSessionHost.launcherPlacementMessage.value = "起動ボタンは4個まで置けます。"
            return
        }
        if (origin.bounds == null) {
            NativeSessionHost.launcherPlacementMessage.value = "カードを表示してから、もう一度選んでください。"
            return
        }
        clearHandle()
        val hand = side.value.opposite.title + "手"
        val dropHint = if (shortcut) "カードが 20 cm 以上動いて緑色になったら、置きたい場所で離してください。"
            else "カードが 20 cm 以上動いて緑色になったら、窓を開く場所で離してください。"
        NativeSessionHost.launcherPlacementMessage.value =
            "手前に浮いたアプリカードを${hand}のトリガーかグリップ（素手はピンチ）でつかみ、$dropHint"
        InputDebugLog.record { "placement_selected kind=${if (shortcut) "button" else "window"} side=${side.value.opposite} mode=${input.value}" }
        placement.value = if (shortcut) Placement.Button(target, origin) else Placement.Window(target, origin, state)
    }

    private fun cancelAppPlacement() {
        if (placement.value == null) return
        clearHandle()
        placement.value = null
        NativeSessionHost.launcherPlacementMessage.value = ""
    }

    private fun commitAppPlacement(selection: Placement, pose: Pose) {
        cancelAppPlacement()
        when (selection) {
            is Placement.Button -> {
                val bounds = selection.origin.bounds ?: return
                val entity = Entity.create(listOf(Transform(pose)))
                shortcuts[entity.id] = Shortcut(entity, selection.target, bounds, selection.origin.showDesktopId)
                try {
                    entity.setComponent(Panel(R.id.spatial_launcher_shortcut))
                } catch (error: RuntimeException) {
                    shortcuts.remove(entity.id)
                    entity.destroy()
                    throw error
                }
                InputDebugLog.record { "shortcut_created" }
            }
            is Placement.Window -> {
                val source = selection.target.source
                val entry = selection.target.fallback
                val latest = NativeSessionHost.shelfState(source)
                val snapshot = selection.snapshot
                if (latest.runtime != snapshot.runtime || latest.capture != snapshot.capture ||
                    latest.session != snapshot.session || latest.revision != snapshot.revision || latest.busy) return
                val wire = PanelPoseCodec.fromSdk(pose) ?: return
                val scene = NativeSessionHost.currentSceneEpoch()
                NativeSessionHost.guardAppLaunch(source, snapshot, entry, onShelf = true) {
                    NativeSessionHost.launchInPlace(snapshot, entry.id, wire, scene)
                }
            }
        }
    }

    private fun validDrop(pose: Pose): Boolean {
        if (!valid(pose)) return false
        val viewer = viewer() ?: return false
        return pose.t.distanceTo(viewer.t) in .60f..4.0f
    }

    private fun valid(pose: Pose): Boolean = listOf(
        pose.t.x, pose.t.y, pose.t.z, pose.q.x, pose.q.y, pose.q.z, pose.q.w,
    ).all(Float::isFinite)

    private fun cancelPress() {
        press.clear()
        pressed.value = null
        hover.value = null
        if (handleDrag.owner == null && shortcutMove.source == null && shelfSource == null && handTapGrip.drag == null)
            WristInputOwnership.controller?.let(WristInputOwnership::finishController)
    }

    private fun resetWrist() {
        actualInput = null
        visibility.reset()
        // Reacquiring an input source must not replace the panel under a stationary pointer.
        dropWrist(keepAppHandle = handleDrag.owner == null)
        handNeutral = false
        handPinching = false
    }

    private fun dropWrist(keepAppHandle: Boolean = false) {
        cancelPress()
        wristListener?.let { (obj, token) -> runCatching { obj.removeInputListener(token) } }
        wristListener = null
        wrist?.destroy()
        wrist = null
        wristPose = null
        if (!keepAppHandle || placement.value == null) clearHandle()
    }

    override fun close() {
        setActive(false)
        hands.close()
        closeHandTapSettings()
        handTapCatalogApps.clear()
        handTapGuide.unbind()
        hideShelf()
        dropWrist()
        shortcuts.values.forEach { it.entity.destroy() }
        shortcuts.clear()
        pinnedPose = null
        scene = null
    }
}
