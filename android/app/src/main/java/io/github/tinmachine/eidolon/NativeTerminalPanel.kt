package io.github.tinmachine.eidolon

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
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
    private val pickFont: (Int, Boolean) -> Unit,
    private val scene: () -> com.meta.spatial.runtime.Scene?,
    private val dispatchWorkspaceKey: (KeyEvent) -> Boolean,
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
                prefs.getBoolean("shadow", false),
                prefs.getInt("shadowColor", 0).takeIf { prefs.contains("shadowColor") },
            )
        )
    var bindings by mutableStateOf(TerminalAction.entries.associateWith {
        prefs.getString("shortcut.${it.name}", it.default) ?: it.default
    })
        private set
    private var keepExited by mutableStateOf(prefs.getBoolean("keepExited", false))
    private val heldShortcuts = mutableMapOf<Pair<Int, Int>, Long>()
    private var bodyName by mutableStateOf(prefs.getString("fontName4", null))
    private var symbolName by mutableStateOf(prefs.getString("fontName5", null))
    private var termuxFolder by mutableStateOf(false)
    private var fontNotice by mutableStateOf("")
    private var entity: Entity? = null
    private var grip: NativeTerminalGrip? = null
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
    private var status by mutableStateOf(TerminalConnectionStatus.Opening)
    private var historyMode by mutableStateOf(false)
    private var historyText by mutableStateOf<String?>(null)
    private var historyRequest = 0L
    private var returnFocusToSession = 0L
    private var composing by mutableStateOf(false)
    private var ime: TerminalMozc? = null
    private var pendingImeRequests = 0
    private var closingIme = false
    private val directAfterIme = mutableListOf<Pair<Int, Int>>()
    private var imeReady by mutableStateOf(false)
    private var imeFrame by mutableStateOf(TerminalImeFrame())
    private var imeError by mutableStateOf<String?>(null)
    private var modelHandler: Handler? = null
    private val queuedInputs = java.util.concurrent.atomic.AtomicInteger()
    private var resizePending = false
    private var panelKeys: PanelKeyboardBridge? = null
    private val fontRequests = LongArray(2)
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
                    val presentation = obj.display?.presentation
                    // Android Dialog cancels a Presentation on Escape/Back by default. Only
                    // the spatial owner may remove this window (including during a resize).
                    presentation?.setCancelable(false)
                    presentation?.setCanceledOnTouchOutside(false)
                    presentation?.window?.let { window ->
                        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                        panelKeys =
                            PanelKeyboardBridge(view, window, linuxKeys = true) { event ->
                                if (entity?.id != panel.id || !active || !focused()) false
                                else if (key(event)) true
                                // Android can deliver to this Presentation after a Wayland window takes focus.
                                else if (!ownsInput() && NativeSessionHost.keyboardFocused()) dispatchWorkspaceKey(event)
                                else false
                            }
                    }
                    val g =
                        NativeTerminalGrip(
                            panel,
                            width,
                            height,
                            { viewer()?.t },
                            scene,
                            { entity === panel && active && focused() },
                            { w, h -> resizePanel(w - width, h - height, centered = true) },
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
            .putBoolean("shadow", a.shadow)
            .apply {
                if (a.shadowColor == null) remove("shadowColor")
                else putInt("shadowColor", a.shadowColor)
            }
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
                    "${terminalHostName} · ${status.label}",
                    Modifier.weight(1f).padding(start = 8.dp),
                    color = Color.White,
                )
                if (status.reconnect) {
                    TextButton(onClick = { restart() }) { Text("再接続") }
                }
                TextButton(enabled = session != 0L, onClick = { toggleIme() }) {
                    Text(if (composing) "IMEを閉じる" else "日本語入力")
                }
                TextButton(
                    enabled = session != 0L,
                    onClick = { if (historyMode) leaveHistory() else openHistory() },
                ) {
                    Text(if (historyMode) "本文へ" else "履歴・検索")
                }
                if (!historyMode)
                    TextButton(enabled = status == TerminalConnectionStatus.Ready, onClick = ::pasteClipboard) {
                        Text("貼り付け")
                    }
                val theme = NativeSessionHost.themeUi.value
                val accent = if (theme.selection == "off") Color.White
                    else theme.importedHud?.normalColor?.let { Color(it) } ?: Color(0xffffb2d0)
                IconButton(onClick = ::close, modifier = Modifier.semantics { contentDescription = "専用端末を閉じる" }) {
                    Text("×", color = accent, style = MaterialTheme.typography.headlineMedium)
                }
            }
            imeError?.let { Text(it, color = Color.White, modifier = Modifier.background(Color.DarkGray)) }
            status.reason?.let { reason ->
                Text(reason, Modifier.fillMaxWidth().background(Color(0xff20242a)).padding(horizontal = 8.dp), color = Color.White)
            }
            if (composing) {
                Column(Modifier.fillMaxWidth().background(Color(0xff20242a)).padding(horizontal = 8.dp)) {
                    Text(if (!imeReady) "Mozc に接続中…" else imeFrame.preedit.ifEmpty { "日本語入力 · Mozc" },
                        color = Color.White)
                    if (imeFrame.candidates.isNotEmpty()) {
                        val shown = imeFrame
                        val list = rememberLazyListState()
                        LaunchedEffect(shown.cursor, shown.candidates) {
                            if (shown.cursor in shown.candidates.indices &&
                                list.layoutInfo.visibleItemsInfo.none { it.index == shown.cursor })
                                list.scrollToItem(shown.cursor)
                        }
                        LazyRow(state = list) {
                            itemsIndexed(shown.candidates) { index, word ->
                                TextButton(onClick = {
                                    if (ownsInput() && !closingIme) {
                                        if (ime?.select(index, shown.revision) == true) pendingImeRequests++ else imeFailed()
                                    }
                                }) {
                                    Text(word, color = if (index == shown.cursor) Color.Yellow else Color.White)
                                }
                            }
                        }
                    }
                }
            }
            if (historyMode) TerminalHistory(historyText, ::openHistory, ::pasteClipboard) {
                if (active && focused() && entity?.id == owner.id && !ownsInput())
                    inputEpoch = NativeSessionHost.claimTerminalKeys()
            }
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
                                        if (focused() && entity?.id == owner.id) {
                                            endIme()
                                            inputEpoch = NativeSessionHost.claimTerminalKeys()
                                        }
                                    },
                                    ::key,
                                )
                                .also {
                                    it.preImeShortcut = ::shortcut
                                    screen = it
                                    it.frame = latest
                                    restoreRawFocus(it)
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
    fun Settings(spatial: SpatialInputBindings) {
        Column(Modifier.fillMaxWidth().padding(8.dp)) {
            Text("専用ターミナル", style = MaterialTheme.typography.titleMedium, color = Color.White)
            NativeSessionHost.launcherConnectionsUi.value.filter { it.source.linux }.forEach { connection ->
                TextButton(onClick = { show(connection.source) }) { Text("端末を開く · " + connection.name) }
            }
            TerminalShortcutSettings(bindings, spatial) { next ->
                val editor = prefs.edit()
                next.forEach { (action, value) -> editor.putString("shortcut.${action.name}", value) }
                editor.apply()
                bindings = next
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("シェル終了後も窓を残す", color = Color.White)
                Switch(keepExited, { keepExited = it; prefs.edit().putBoolean("keepExited", it).apply() })
            }
            TerminalColorSetting(
                "内側輪郭",
                appearance.outline,
                appearance.fixedColor,
                { save(appearance.copy(outline = it)) },
                { save(appearance.copy(fixedColor = it)) },
            )
            TerminalColorSetting(
                "文字の影",
                appearance.shadow,
                appearance.shadowColor,
                { save(appearance.copy(shadow = it)) },
                { save(appearance.copy(shadowColor = it)) },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("フォントの場所", color = Color.White)
                TextButton(onClick = { termuxFolder = !termuxFolder }) { Text(if (termuxFolder) "Termux ホーム" else "ダウンロード") }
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
                            else -> bodyName ?: "追加した本文フォント"
                        }
                    )
                }
                TextButton(onClick = { pickFont(4, termuxFolder) }) { Text("本文を追加") }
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
                            else -> symbolName ?: "追加した記号フォント"
                        }
                    )
                }
                TextButton(onClick = { pickFont(5, termuxFolder) }) { Text("記号を追加") }
            }
            Text("TTF / OTF（各32 MiBまで）。ZIP は展開してから選択します。追加すると同じ枠を置き換えます。", color = Color.White)
            if (fontNotice.isNotEmpty()) Text(fontNotice, color = Color.White)
            TextButton(onClick = {
                for (i in fontRequests.indices) fontRequests[i]++
                save(appearance.copy(textFont = 0, symbols = 2))
                fontNotice = "本文と記号を既定に戻しました"
            }) { Text("本文と記号を既定に戻す") }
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
        val request = ++fontRequests[slot - 4]
        Thread {
                val temp = runCatching { java.io.File.createTempFile("terminal-font-", null, context.filesDir) }.getOrElse { ui.post { fontError() }; return@Thread }
                try {
                    val column = android.provider.OpenableColumns.DISPLAY_NAME
                    val name = context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }?.filterNot { it.isISOControl() }?.take(96)?.takeIf { it.isNotBlank() } ?: "追加フォント"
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
                            if (request != fontRequests[slot - 4]) return@post
                            require(NativeBridge.nativeTerminalSetFont(slot, temp.path) == 1)
                            java.nio.file.Files.move(
                                temp.toPath(),
                                fontFile(slot).toPath(),
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            )
                            prefs.edit().putString("fontName$slot", name).apply()
                            if (slot == 4) bodyName = name else symbolName = name
                            fontNotice = "${if (slot == 4) "本文" else "記号"}に $name を適用しました"
                            if (slot == 4) save(appearance.copy(textFont = slot))
                            else save(appearance.copy(symbols = slot))
                            screen?.fontsChanged()
                        } catch (_: Exception) {
                            if (fontFile(slot).exists()) NativeBridge.nativeTerminalSetFont(slot, fontFile(slot).path)
                            screen?.fontsChanged()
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
        fontNotice = "読み込めませんでした。展開済みの TTF / OTF とサイズを確認してください。"
        notice(fontNotice)
    }

    private var pendingShow = false

    private var source = LauncherSource.TERMUX
    private val terminalHostName get() = if (source == LauncherSource.TERMUX) "Termux" else NativeSessionHost.connectionName(source)

    fun show(target: LauncherSource = LauncherSource.TERMUX) {
        if (entity != null && source.profile != target.profile) {
            notice("接続先を変更するには現在の専用端末を閉じてください")
            return
        }
        source = target
        if (!focused()) {
            pendingShow = true
            return
        }
        pendingShow = false
        val eye = viewer() ?: return
        val center = (eye * Pose(Vector3(.42f, .02f, 1.5f))).t
        val pose = ViewerPanelPlacement.facing(eye.t, center) ?: return
        entity?.let { existing ->
            grip?.cancel()
            setAbsoluteTransform(existing, pose)
            if (session != 0L && !composing && !historyMode) requestRawFocus()
            return
        }
        for (slot in 4..5) {
            val f = fontFile(slot)
            if (f.exists()) NativeBridge.nativeTerminalSetFont(slot, f.path)
        }
        expires = SystemClock.elapsedRealtime() + 25000
        entity = Entity.create(listOf(Panel(R.id.native_terminal_panel), Transform(pose)))
        NativeSessionHost.refreshShelfHost(source)
    }

    fun releaseInput() {
        TermuxImeWindows.terminalInput(false)
        returnFocusToSession = 0L
        endIme()
        inputEpoch = null
    }

    fun wantsResizeHands() = active && grip != null

    fun sampleResizeHands(sdk: com.meta.spatial.runtime.Scene, pair: WristHandTracking.Pair) {
        grip?.hands(sdk, pair)
    }

    fun cancelResizeHands() {
        grip?.cancelHands()
    }

    private fun resizePanel(dx: Int, dy: Int, centered: Boolean = false) {
        val old = entity ?: return
        val w = (width + dx).coerceIn(480, 4096)
        val h = (height + dy).coerceIn(320, 4096)
        if (w == width && h == height) return
        val pose =
            if (centered) getAbsoluteTransform(old)
            else
                getAbsoluteTransform(old) *
                    Pose(Vector3((w - width) / 1600f, (height - h) / 1600f, 0f))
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
        status = TerminalConnectionStatus.Opening
        NativeSessionHost.refreshShelfHost(source)
        ensureSession()
    }

    private fun ensureSession() {
        val g = grid ?: return
        if (entity == null || !active) return
        if (session != 0L) {
            val id = session
            val bg = modelHandler
            if (g != applied && !resizePending && bg != null) {
                resizePending = true
                bg.post {
                    val sent =
                        NativeBridge.nativePtyResize(id, g.cols, g.rows, g.width, g.height) == 1
                    ui.post {
                        if (session == id) {
                            resizePending = false
                            if (sent) {
                                applied = g
                                Log.i(TAG, "PTY resize ${g.cols}x${g.rows}")
                            }
                        }
                    }
                }
            }
            return
        }
        if (openPending || SystemClock.elapsedRealtime() > expires) {
            if (!openPending) status = TerminalConnectionStatus.openTimeout(terminalHostName)
            return
        }
        openPending = true
        val gen = generation
        NativeSessionHost.openPty(source, g) { id ->
            if (generation != gen || entity == null) {
                if (id != 0L && modelHandler?.post { NativeBridge.nativePtyClose(id) } != true) {
                    NativeBridge.nativePtyClose(id)
                }
                resizePending = false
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
            val bg = Handler(thread.looper)
            modelHandler = bg
            poll(id, bg, TerminalImages(id))
            Log.i(TAG, "PTY opened ${g.cols}x${g.rows}")
        }
    }

    private fun poll(id: Long, bg: Handler, images: TerminalImages) {
        bg.post {
            val f = NativeBridge.nativePtyPoll(id)?.let { TerminalFrame.decode(it, images::load) }
            ui.post {
                if (session != id) return@post
                if (f != null) {
                    latest = f
                    screen?.frame = f
                    val next = TerminalConnectionStatus.fromWire(f.status, terminalHostName)
                    if (status != next) Log.i(TAG, "PTY state=${f.status}")
                    status = next
                    if (next.shellExited && !keepExited) {
                        close()
                        return@post
                    }
                }
                val raw = active && focused() && !historyMode && ownsInput() && status == TerminalConnectionStatus.Ready
                if (!raw && composing) endIme()
                TermuxImeWindows.terminalInput(raw)
                ensureSession()
                ui.postDelayed(
                    { if (session == id) poll(id, bg, images) },
                    if (!active) 160 else if (f == null) 42 else 16,
                )
            }
        }
    }

    private fun openHistory() {
        TermuxImeWindows.terminalInput(false)
        val id = session
        val bg = modelHandler ?: return
        endIme()
        if (!ownsInput()) inputEpoch = NativeSessionHost.claimTerminalKeys()
        historyMode = true
        val request = ++historyRequest
        bg.post {
            val value = NativeBridge.nativePtyHistory(id)
            ui.post {
                if (session == id && historyMode && request == historyRequest)
                    historyText = value.orEmpty()
            }
        }
    }

    private fun restoreRawFocus(view: TerminalScreenView) {
        val id = returnFocusToSession
        if (id == 0L) return
        view.post {
            if (
                id != session ||
                    returnFocusToSession != id ||
                    composing ||
                    historyMode ||
                    screen !== view ||
                    !view.isAttachedToWindow ||
                    !active ||
                    !focused()
            )
                return@post
            if (view.requestFocus()) {
                view.context
                    .getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(view.windowToken, 0)
                inputEpoch = NativeSessionHost.claimTerminalKeys()
                returnFocusToSession = 0L
            }
        }
    }

    private fun requestRawFocus() {
        returnFocusToSession = session
        screen?.let(::restoreRawFocus)
    }

    private fun leaveHistory() {
        ++historyRequest
        historyMode = false
        historyText = null
        requestRawFocus()
    }

    private fun endIme() {
        screen?.preedit = ""
        composing = false
        ime?.close()
        ime = null
        pendingImeRequests = 0
        closingIme = false
        directAfterIme.clear()
        imeReady = false
        imeFrame = TerminalImeFrame()
    }

    private fun imeFailed() {
        endIme()
        imeError = "Termux の Mozc に接続できないか、入力が中断されました。「日本語入力」で再接続できます。"
    }

    private fun toggleIme() {
        if (composing) {
            // Keep a confirmed Enter ahead of subsequent shell keys if its SSH reply is still in flight.
            if (pendingImeRequests == 0) endIme() else closingIme = true
            return
        }
        if (status != TerminalConnectionStatus.Ready || !focused() || !active) return
        if (historyMode) { historyMode = false; ++historyRequest; historyText = null }
        returnFocusToSession = 0L
        inputEpoch = NativeSessionHost.claimTerminalKeys()
        val epoch = inputEpoch
        val id = session
        fun current() = composing && epoch == inputEpoch && session == id && active && focused() && ownsInput()
        composing = true
        imeError = null
        TermuxImeWindows.terminalInput(true)
        ime = TerminalMozc(
            ready = { if (current()) imeReady = true },
            result = { frame, commit, fallback, mods ->
                if (current()) {
                    imeFrame = frame
                    screen?.preedit = frame.preedit
                    pendingImeRequests--
                    if (commit.isNotEmpty() && !submitText(id, commit, false)) imeFailed()
                    else if (fallback != null && !sendCode(id, fallback, mods)) imeFailed()
                    else if (closingIme && pendingImeRequests == 0) {
                        val direct = directAfterIme.toList()
                        endIme()
                        if (!direct.all { (code, modifiers) -> sendCode(id, code, modifiers) }) notice("入力を送信できませんでした")
                    }
                }
            },
            failed = { if (current()) imeFailed() },
        ).also { it.start() }
    }

    // Keep key dispatch and the Android InputConnection off the model mutex. The
    // Handler orders accepted input and poll/resize work on this PTY's single worker.
    private fun enqueueInput(id: Long, send: () -> Boolean): Boolean {
        val bg = modelHandler ?: return false
        if (id == 0L || session != id || status != TerminalConnectionStatus.Ready || queuedInputs.get() >= 128) return false
        queuedInputs.incrementAndGet()
        val accepted =
            bg.post {
                try {
                    if (!send()) ui.post { if (session == id) notice("入力を送信できませんでした") }
                } finally {
                    queuedInputs.decrementAndGet()
                }
            }
        if (!accepted) queuedInputs.decrementAndGet()
        return accepted
    }

    private fun submitText(id: Long, value: String, paste: Boolean): Boolean {
        if (value.isEmpty()) return true
        if (value.length > 16384 || value.toByteArray(Charsets.UTF_8).size > 16384) return false
        return enqueueInput(id) { NativeBridge.nativePtyText(id, value, if (paste) 1 else 0) == 1 }
    }

    private fun pasteClipboard() {
        if (!active || !focused() || status != TerminalConnectionStatus.Ready) return
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
        if (text.isNullOrEmpty() || text.length > 16384) {
            notice(if (text.isNullOrEmpty()) "貼り付けるテキストがありません" else "貼り付け上限は16 KiBです")
            return
        }
        endIme()
        if (historyMode) leaveHistory() else requestRawFocus()
        if (!submitText(session, text.toString(), true)) notice("貼り付けられませんでした（上限16 KiB）")
    }

    private fun notice(text: String) =
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()

    private fun sendCode(id: Long, code: Int, mods: Int) =
        enqueueInput(id) { NativeBridge.nativePtyKey(id, code, mods) == 1 }

    private fun sendKey(id: Long, event: KeyEvent) =
        terminalKey(event) { code, mods -> sendCode(id, code, mods) }


    private fun ownsInput() = inputEpoch?.let(NativeSessionHost::ownsTerminalKeys) == true

    private fun shortcut(event: KeyEvent): Boolean {
        val press = event.deviceId to event.keyCode
        if (heldShortcuts[press] == event.downTime) {
            if (event.action == KeyEvent.ACTION_UP) heldShortcuts.remove(press)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 || event.isCanceled ||
            historyMode || !active || !focused() || status != TerminalConnectionStatus.Ready || !ownsInput()) return false
        val label = ShortcutChord.fromEvent(event)?.label ?: return false
        val action = bindings.entries.firstOrNull { it.value == label }?.key ?: return false
        if (composing && action != TerminalAction.IME) return false
        heldShortcuts[press] = event.downTime
        when (action) {
            TerminalAction.IME -> toggleIme()
            TerminalAction.HISTORY -> openHistory()
            TerminalAction.PASTE -> pasteClipboard()
        }
        return true
    }

    fun key(event: KeyEvent): Boolean {
        if (shortcut(event)) return true
        val epoch = inputEpoch ?: return false
        if (!active || !focused() || !NativeSessionHost.ownsTerminalKeys(epoch)) {
            inputEpoch = null
            return false
        }
        if (historyMode || session == 0L || status != TerminalConnectionStatus.Ready) return false
        if (composing) return terminalKey(event) { code, mods ->
            if (closingIme) {
                if (directAfterIme.size < 128) directAfterIme.add(code to mods) else imeFailed()
            } else if (ime?.key(code, mods) == true) pendingImeRequests++ else imeFailed()
            true
        }
        return sendKey(session, event)
    }

    fun setActive(value: Boolean) {
        active = value
        if (!value) {
            TermuxImeWindows.terminalInput(false)
            heldShortcuts.clear()
            returnFocusToSession = 0L
            endIme()
            inputEpoch = null
            grip?.cancel()
        } else {
            if (pendingShow) show(source)
            ensureSession()
        }
    }

    private fun detach() {
        panelKeys?.close()
        panelKeys = null
        endIme()
        grip?.dispose()
        grip = null
        listener?.let { it.first.removeInputListener(it.second) }
        listener = null
    }

    private fun endSession() {
        endIme()
        imeError = null
        TermuxImeWindows.terminalInput(false)
        generation++
        heldShortcuts.clear()
        returnFocusToSession = 0L
        openPending = false
        val id = session
        session = 0
        if (id != 0L && modelHandler?.post { NativeBridge.nativePtyClose(id) } != true) {
            NativeBridge.nativePtyClose(id)
        }
        resizePending = false
        worker?.quitSafely()
        worker = null
        modelHandler = null
        ++historyRequest
        historyMode = false
        historyText = null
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
        status = TerminalConnectionStatus.Opening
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
