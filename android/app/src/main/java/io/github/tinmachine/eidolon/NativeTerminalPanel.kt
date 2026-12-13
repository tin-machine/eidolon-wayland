package io.github.tinmachine.eidolon

import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.meta.spatial.compose.ComposeViewPanelRegistration
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.toolkit.*
import kotlin.math.roundToInt

/** The panel can be recreated during a resize while the shell keeps its PTY and screen. */
internal class NativeTerminalPanel(
    private val context: Context,
    private val viewer: () -> Pose?,
    private val focused: () -> Boolean,
    private val pickFont: (Int) -> Unit,
) {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("native-terminal", Context.MODE_PRIVATE)
    private var appearance by
        mutableStateOf(
            TerminalAppearance(
                prefs.getInt("px", 24).coerceIn(12, 64),
                prefs.getBoolean("outline", true),
                prefs.getInt("color", 0).takeIf { prefs.contains("color") },
                prefs.getInt("textFont", 0),
                prefs.getInt("symbols", 2),
                prefs.getBoolean("transparentCells", false),
            )
        )
    private var entity: Entity? = null
    private var grip: PanelGrip? = null
    private var listener: Pair<SceneObject, Long>? = null
    private var width = 1024
    private var height = 640
    private var grid: TerminalGrid? = null
    private var applied: TerminalGrid? = null
    private var session = 0L
    private var generation = 0L
    private var openPending = false
    private var expires = 0L
    private var worker: HandlerThread? = null
    private var latest: TerminalFrame? = null
    private var screen: TerminalScreenView? = null
    private var status by mutableStateOf("接続中")
    private var editing by mutableStateOf(false)
    private var inputEpoch: Long? = null
    private var active = false

    val registration =
        ComposeViewPanelRegistration(
            R.id.native_terminal_panel,
            composeViewCreator = { owner, ctx ->
                ComposeView(ctx).apply {
                    setContent { if (entity?.id == owner.id) MaterialTheme { Content(owner) } }
                }
            },
            settingsCreator = {
                UIPanelSettings(
                    shape = QuadShapeOptions(width = width / 800f, height = height / 800f),
                    display =
                        DpDisplayOptions(
                            width = width.toFloat(),
                            height = height.toFloat(),
                            dpi = 160,
                        ),
                    style =
                        object : PanelStyleOptions(R.style.EidolonTheme) {
                            override fun applyTo(
                                options: com.meta.spatial.runtime.PanelConfigOptions
                            ) {
                                super.applyTo(options)
                                options.enableClientAlpha()
                            }
                        },
                )
            },
            panelSetupWithComposeView = { view, obj, _ ->
                view.post {
                    val panel = entity ?: return@post
                    if (obj.entity?.id != panel.id) return@post
                    detach()
                    val g =
                        PanelGrip(
                            panel,
                            { viewer()?.t },
                            { entity === panel && focused() },
                            depthScale = ViewerPanelPlacement.DepthScale.WINDOW,
                        )
                    grip = g
                    listener = obj to obj.addInputListener(g)
                }
            },
        )

    private fun save(a: TerminalAppearance) {
        appearance = a
        prefs
            .edit()
            .putInt("px", a.px)
            .putBoolean("outline", a.outline)
            .putInt("textFont", a.textFont)
            .putInt("symbols", a.symbols)
            .putBoolean("transparentCells", a.transparentCells)
            .apply { if (a.fixedColor == null) remove("color") else putInt("color", a.fixedColor) }
            .apply()
    }

    @Composable
    private fun Content(owner: Entity) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().background(Color(0xff20242a)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Termux · $status",
                    Modifier.weight(1f).padding(start = 8.dp),
                    color = Color.White,
                )
                if (status == "接続できません" || status.startsWith("終了") || status == "切断") {
                    TextButton(onClick = { restart() }) { Text("再接続") }
                }
                TextButton(
                    onClick = {
                        inputEpoch = null
                        editing = !editing
                    }
                ) {
                    Text(if (editing) "本文へ" else "表示設定")
                }
                TextButton(onClick = { close() }) { Text("閉じる") }
            }
            if (editing) Settings()
            else
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { ctx ->
                            TerminalScreenView(
                                    ctx,
                                    { value ->
                                        if (entity?.id == owner.id) {
                                            grid = value
                                            ensureSession()
                                        }
                                    },
                                    {
                                        if (focused() && entity?.id == owner.id)
                                            inputEpoch = NativeSessionHost.claimTerminalKeys()
                                    },
                                    ::key,
                                )
                                .also {
                                    screen = it
                                    it.frame = latest
                                }
                        },
                        update = { it.appearance = appearance },
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        Modifier.align(Alignment.BottomEnd)
                            .size(40.dp)
                            .background(Color(0xaa242931))
                            .pointerInput(owner) {
                                var dx = 0f
                                var dy = 0f
                                detectDragGestures(
                                    onDragStart = {
                                        dx = 0f
                                        dy = 0f
                                    },
                                    onDragEnd = {
                                        if (entity?.id == owner.id)
                                            resizePanel(dx.roundToInt(), dy.roundToInt())
                                    },
                                ) { change, delta ->
                                    change.consume()
                                    dx += delta.x
                                    dy += delta.y
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("◢", color = Color.White)
                    }
                }
        }
    }

    @Composable
    private fun Settings() {
        var color by remember {
            mutableStateOf("%06X".format((appearance.fixedColor ?: 0xc8ff00) and 0xffffff))
        }
        Column(Modifier.fillMaxSize().background(Color(0xff25292e)).padding(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("内側輪郭", color = Color.White)
                Switch(appearance.outline, { save(appearance.copy(outline = it)) })
                TextButton(onClick = { save(appearance.copy(fixedColor = null)) }) {
                    Text(if (appearance.fixedColor == null) "自動色 ✓" else "自動色")
                }
                OutlinedTextField(
                    color,
                    {
                        if (it.length <= 6 && it.all { c -> c.digitToIntOrNull(16) != null })
                            color = it
                    },
                    Modifier.width(140.dp),
                    singleLine = true,
                    label = { Text("輪郭色 RGB") },
                )
                TextButton(
                    enabled = color.length == 6,
                    onClick = {
                        save(appearance.copy(fixedColor = color.toInt(16) or AndroidColor.BLACK))
                    },
                ) {
                    Text("固定色を適用")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("本文フォント", color = Color.White)
                TextButton(
                    onClick = {
                        val options =
                            listOf(0, 3) + listOfNotNull(4.takeIf { fontFile(4).exists() })
                        save(
                            appearance.copy(
                                textFont =
                                    options[
                                        (options.indexOf(appearance.textFont) + 1) % options.size]
                            )
                        )
                    }
                ) {
                    Text(
                        when (appearance.textFont) {
                            0 -> "Utatane"
                            3 -> "Android 等幅"
                            else -> "追加フォント"
                        }
                    )
                }
                TextButton(onClick = { pickFont(4) }) { Text("本文を追加") }
                Text("記号", color = Color.White)
                TextButton(
                    onClick = {
                        val options =
                            listOf(2, -1) + listOfNotNull(5.takeIf { fontFile(5).exists() })
                        save(
                            appearance.copy(
                                symbols =
                                    options[
                                        (options.indexOf(appearance.symbols) + 1) % options.size]
                            )
                        )
                    }
                ) {
                    Text(
                        when (appearance.symbols) {
                            2 -> "Symbols Nerd Font Mono"
                            -1 -> "本文と同じ"
                            else -> "追加フォント"
                        }
                    )
                }
                TextButton(onClick = { pickFont(5) }) { Text("記号を追加") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("文字サイズ  ${appearance.px} px", color = Color.White)
                TextButton(
                    onClick = { save(appearance.copy(px = (appearance.px - 2).coerceAtLeast(12))) }
                ) {
                    Text("−")
                }
                TextButton(
                    onClick = { save(appearance.copy(px = (appearance.px + 2).coerceAtMost(64))) }
                ) {
                    Text("＋")
                }
                Text("アプリ指定の背景も透過", color = Color.White)
                Switch(
                    appearance.transparentCells,
                    { save(appearance.copy(transparentCells = it)) },
                )
            }
        }
    }

    private fun fontFile(slot: Int) = java.io.File(context.filesDir, "terminal-font-$slot")

    fun importFont(slot: Int, uri: android.net.Uri) {
        if (slot !in 4..5) return
        val gen = generation
        Thread {
                val temp = java.io.File.createTempFile("terminal-font-", null, context.cacheDir)
                try {
                    context.contentResolver.openInputStream(uri)!!.use { input ->
                        temp.outputStream().use { out ->
                            val buffer = ByteArray(32768)
                            var total = 0
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= 32 * 1024 * 1024)
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                    ui.post {
                        try {
                            if (gen != generation || entity == null) return@post
                            require(NativeBridge.nativeTerminalSetFont(slot, temp.path) == 1)
                            java.nio.file.Files.move(
                                temp.toPath(),
                                fontFile(slot).toPath(),
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            )
                            if (slot == 4) save(appearance.copy(textFont = slot))
                            else save(appearance.copy(symbols = slot))
                            screen?.fontsChanged()
                        } catch (_: Exception) {
                            fontError()
                        } finally {
                            temp.delete()
                        }
                    }
                } catch (_: Exception) {
                    temp.delete()
                    ui.post { fontError() }
                }
            }
            .start()
    }

    private fun fontError() {
        android.widget.Toast.makeText(context, "フォントを読み込めませんでした", android.widget.Toast.LENGTH_SHORT)
            .show()
    }

    private var pendingShow = false

    fun show() {
        if (!focused()) {
            pendingShow = true
            return
        }
        pendingShow = false
        if (entity != null) return
        val eye = viewer() ?: return
        val center = (eye * Pose(Vector3(.42f, .02f, 1.5f))).t
        val pose = ViewerPanelPlacement.facing(eye.t, center) ?: return
        for (slot in 4..5) {
            val f = fontFile(slot)
            if (f.exists()) NativeBridge.nativeTerminalSetFont(slot, f.path)
        }
        expires = SystemClock.elapsedRealtime() + 25000
        entity = Entity.create(listOf(Panel(R.id.native_terminal_panel), Transform(pose)))
        NativeSessionHost.refreshShelfHost(LauncherSource.TERMUX)
    }

    private fun resizePanel(dx: Int, dy: Int) {
        val old = entity ?: return
        val w = (width + dx).coerceIn(480, 1920)
        val h = (height + dy).coerceIn(320, 1280)
        if (w == width && h == height) return
        val pose =
            getAbsoluteTransform(old) * Pose(Vector3((w - width) / 1600f, (height - h) / 1600f, 0f))
        detach()
        screen = null
        width = w
        height = h
        entity = Entity.create(listOf(Panel(R.id.native_terminal_panel), Transform(pose)))
        old.destroy()
    }

    private fun restart() {
        endSession()
        expires = SystemClock.elapsedRealtime() + 25000
        status = "接続中"
        NativeSessionHost.refreshShelfHost(LauncherSource.TERMUX)
        ensureSession()
    }

    private fun ensureSession() {
        val g = grid ?: return
        if (entity == null || !active) return
        if (session != 0L) {
            if (
                g != applied &&
                    NativeBridge.nativePtyResize(session, g.cols, g.rows, g.width, g.height) == 1
            ) {
                applied = g
                Log.i(TAG, "PTY resize ${g.cols}x${g.rows}")
            }
            return
        }
        if (openPending || SystemClock.elapsedRealtime() > expires) {
            if (!openPending) status = "接続できません"
            return
        }
        openPending = true
        val gen = generation
        NativeSessionHost.openPty(g) { id ->
            if (generation != gen || entity == null) {
                if (id != 0L) NativeBridge.nativePtyClose(id)
                return@openPty
            }
            openPending = false
            if (id == 0L) {
                ui.postDelayed({ if (generation == gen) ensureSession() }, 400)
                return@openPty
            }
            session = id
            applied = g
            val thread = HandlerThread("TerminalModel").apply { start() }
            worker = thread
            poll(id, Handler(thread.looper))
            Log.i(TAG, "PTY opened ${g.cols}x${g.rows}")
        }
    }

    private fun poll(id: Long, bg: Handler) {
        bg.post {
            val f = NativeBridge.nativePtyPoll(id)?.let(TerminalFrame::decode)
            ui.post {
                if (session != id) return@post
                if (f != null) {
                    latest = f
                    screen?.frame = f
                    val label =
                        when (f.status) {
                            "ready" -> "接続済み"
                            "opening" -> "接続中"
                            "disconnected" -> "切断"
                            else ->
                                if (f.status.startsWith("exit "))
                                    "終了 ${f.status.removePrefix("exit ")}"
                                else "接続できません"
                        }
                    if (status != label) Log.i(TAG, "PTY state=${f.status}")
                    status = label
                }
                ensureSession()
                ui.postDelayed(
                    { if (session == id) poll(id, bg) },
                    if (!active) 160 else if (f == null) 42 else 16,
                )
            }
        }
    }

    fun key(event: KeyEvent): Boolean {
        val epoch = inputEpoch ?: return false
        if (editing || !active || !focused() || !NativeSessionHost.ownsTerminalKeys(epoch)) {
            inputEpoch = null
            return false
        }
        if (session == 0L || status != "接続済み") return false
        return terminalKey(event) { code, mods ->
            NativeBridge.nativePtyKey(session, code, mods) == 1
        }
    }

    fun setActive(value: Boolean) {
        active = value
        if (!value) {
            inputEpoch = null
            grip?.cancel()
        } else {
            if (pendingShow) show()
            ensureSession()
        }
    }

    private fun detach() {
        grip?.dispose()
        grip = null
        listener?.let { it.first.removeInputListener(it.second) }
        listener = null
    }

    private fun endSession() {
        generation++
        openPending = false
        val id = session
        session = 0
        if (id != 0L) NativeBridge.nativePtyClose(id)
        worker?.quitSafely()
        worker = null
        latest = null
        screen?.frame = null
        applied = null
        inputEpoch = null
    }

    fun close() {
        pendingShow = false
        endSession()
        detach()
        val old = entity
        entity = null
        old?.destroy()
        screen = null
        grid = null
        editing = false
        status = "接続中"
    }

    private companion object {
        const val TAG = "EidolonTerminal"
    }
}

private fun terminalKey(e: KeyEvent, send: (Int, Int) -> Boolean): Boolean {
    if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return false
    val code =
        when (e.keyCode) {
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> -1
            KeyEvent.KEYCODE_DEL -> -2
            KeyEvent.KEYCODE_TAB -> -3
            KeyEvent.KEYCODE_ESCAPE -> -4
            KeyEvent.KEYCODE_DPAD_UP -> -5
            KeyEvent.KEYCODE_DPAD_DOWN -> -6
            KeyEvent.KEYCODE_DPAD_LEFT -> -7
            KeyEvent.KEYCODE_DPAD_RIGHT -> -8
            KeyEvent.KEYCODE_MOVE_HOME -> -9
            KeyEvent.KEYCODE_MOVE_END -> -10
            KeyEvent.KEYCODE_PAGE_UP -> -11
            KeyEvent.KEYCODE_PAGE_DOWN -> -12
            KeyEvent.KEYCODE_FORWARD_DEL -> -13
            KeyEvent.KEYCODE_INSERT -> -14
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> -21 - (e.keyCode - KeyEvent.KEYCODE_F1)
            else ->
                e.getUnicodeChar(
                        e.metaState and (KeyEvent.META_SHIFT_MASK or KeyEvent.META_CAPS_LOCK_ON)
                    )
                    .takeIf { it > 0 } ?: return KeyEvent.isModifierKey(e.keyCode)
        }
    val mods =
        (if (e.isCtrlPressed) 1 else 0) or
            (if (e.isAltPressed) 2 else 0) or
            (if (e.isShiftPressed) 4 else 0)
    if (e.action == KeyEvent.ACTION_DOWN) send(code, mods)
    return true
}
