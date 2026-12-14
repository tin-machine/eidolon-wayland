package io.github.tinmachine.eidolon

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.widget.Toast
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.runtime.HitInfo
import com.meta.spatial.runtime.InputListener
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.toolkit.*

/** Debug-only, independent of Wayland sessions. Content and callbacks belong to a particular panel entity. */
internal class TerminalOutlinePanel(
    private val context: Context, private val viewer: () -> Pose?,
    private val focused: () -> Boolean,
) {
    private val ui = Handler(Looper.getMainLooper())
    private class Window(val entity: Entity) {
        var output: Output? = null
        var verification: OutlineSample? = null
        var grip: PanelGrip? = null
        var obj: SceneObject? = null
        val inputs = mutableListOf<Long>()
    }
    private val windows = linkedMapOf<Long,Window>()
    private var sample = OutlineSample()
    private var pending: String? = null
    private var targetCount = 1
    private var visible = false

    val registrations: List<PanelRegistration> = listOf(VideoSurfacePanelRegistration(
        R.id.outline_probe_panel,
        surfaceConsumer = { entity, surface -> ui.post {
            val w = windows[entity.id] ?: return@post
            if (w.output?.surface !== surface) {
                w.output?.close()
                w.output = Output(context,surface)
            }
            w.output?.update(sample,visible)
            w.verification?.let { w.output?.verify(it); w.verification=null }
        } },
        settingsCreator = { MediaPanelSettings(shape=QuadShapeOptions(width=1.30f,height=.80f),
            display=PixelDisplayOptions(width=1024,height=640), style=ClientAlphaPanelStyle) },
        panelSetup = { obj, entity -> ui.post {
            val w = windows[entity.id] ?: return@post
            detachInputs(w)
            w.obj=obj
            val grip=PanelGrip(entity,{viewer()?.t},{windows[entity.id]===w && focused()},
                depthScale=ViewerPanelPlacement.DepthScale.WINDOW)
            w.grip=grip
            w.inputs.add(obj.addInputListener(grip))
            w.inputs.add(obj.addInputListener(object : InputListener {
                override fun onInput(receiver: SceneObject, hitInfo: HitInfo, sourceOfInput: Entity,
                                     changed: Int, buttonState: Int, downTime: Long): Boolean {
                    val trigger=ButtonBits.ButtonTriggerL or ButtonBits.ButtonTriggerR
                    if (changed and buttonState and trigger==0 || hitInfo.entity?.id!=entity.id || !focused()) return false
                    val uv=hitInfo.textureCoordinate
                    ui.post { if (windows[entity.id]===w && focused()) touch(uv.x,uv.y) }
                    return true
                }
            }))
        } },
    ))

    fun accept(intent: Intent?) {
        if (intent?.action != ACTION) return
        try {
            val next = parse(intent, sample)
            val count = intent.getIntExtra("windows", if (windows.isEmpty()) 1 else windows.size)
            require(count==1 || count==4) { "windows: 1 / 4" }
            val operation=intent.getStringExtra("operation") ?: "show"
            require(operation in setOf("show","verify","close")) { "operation: show / verify / close" }
            sample=next; targetCount=count; pending=operation
            refresh()
        } catch (e: IllegalArgumentException) {
            Log.w(OutlineRenderer.TAG,"invalid option: ${e.message}")
            Toast.makeText(context,e.message,Toast.LENGTH_SHORT).show()
        }
    }

    fun show() { targetCount=1; pending="show"; refresh() }
    fun setVisible(value: Boolean) {
        if (value==visible) { refresh(); return }
        visible=value
        for (w in windows.values) {
            if (!value) w.grip?.cancel()
            w.output?.update(sample,visible)
        }
        refresh()
    }
    private fun refresh() {
        val op=pending ?: return
        if (op=="close") { close(); return }
        if (!visible || !focused()) return
        val eye=viewer() ?: return
        while (windows.size>targetCount) remove(windows.values.last())
        while (windows.size<targetCount) {
            val i=windows.size
            val center=(eye*Pose(Vector3(if (i%2==0) .0f else 1.34f, if (i<2) -.04f else .82f, 1.48f))).t
            val pose=ViewerPanelPlacement.facing(eye.t,center) ?: return
            val entity=Entity.create(listOf(Panel(R.id.outline_probe_panel),Transform(pose)))
            windows[entity.id]=Window(entity)
        }
        pending=null
        for (w in windows.values) {
            w.output?.update(sample,visible)
            if (op=="verify") {
                val output=w.output
                if (output==null) w.verification=sample else output.verify(sample)
            }
        }
        Log.i(OutlineRenderer.TAG,"applied windows=${windows.size} ${sample}")
    }
    private fun touch(x: Float, y: Float) {
        val s=sample
        if (!s.controls) sample=s.copy(controls=true)
        else if (y<.85f) sample=s.copy(mode=(s.mode+1)%3)
        else when ((x*7).toInt().coerceIn(0,6)) {
            0 -> sample=s.copy(mode=(s.mode+1)%3)
            1 -> sample=s.copy(backend=OutlineBackend.entries[(s.backend.ordinal+1)%OutlineBackend.entries.size])
            2 -> sample=s.copy(width=(s.width+1)%3)
            3 -> sample=s.copy(textSize=listOf(20,30,40,52,64).firstOrNull { it>s.textSize } ?: 20)
            4 -> sample=s.copy(scroll=!s.scroll)
            5 -> sample=s.copy(controls=false)
            6 -> { close(); return }
        }
        for (w in windows.values) w.output?.update(sample,visible)
    }
    private fun detachInputs(w: Window) {
        w.grip?.dispose(); w.grip=null
        w.inputs.forEach { w.obj?.removeInputListener(it) }
        w.inputs.clear(); w.obj=null
    }
    private fun remove(w: Window) {
        windows.remove(w.entity.id)
        detachInputs(w)
        w.output?.close(); w.entity.destroy()
    }
    fun close() {
        pending=null
        windows.values.toList().forEach(::remove)
    }

    companion object {
        const val ACTION="io.github.tinmachine.eidolon.OUTLINE_POC"
        fun parse(intent: Intent, old: OutlineSample): OutlineSample {
            fun color(key: String, reset: String, fallback: Int?): Int? {
                val value=intent.getStringExtra(key) ?: return fallback
                if (value.equals(reset,true)) return null
                val hex=value.removePrefix("#")
                require(hex.matches(Regex("[0-9a-fA-F]{6}"))) { "$key: RRGGBB / $reset" }
                return hex.toInt(16)
            }
            val size=intent.getIntExtra("text_size_px",old.textSize)
            require(size in 8..96) { "text_size_px: 8–96" }
            val width=intent.getIntExtra("outline_width",old.width)
            require(width in 0..2) { "outline_width: 0–2 atlas px" }
            val mode=intent.getStringExtra("mode")?.uppercase()?.let {
                require(it in setOf("A","B","C")) { "mode: A / B / C" }; "ABC".indexOf(it)
            } ?: old.mode
            val backend=intent.getStringExtra("backend")?.let { OutlineBackend.valueOf(it.uppercase()) } ?: old.backend
            return OutlineSample(mode,backend,width,size,color("text_color","ansi",old.foreground),
                color("outline_color","auto",old.outline),intent.getBooleanExtra("scroll",old.scroll),
                intent.getBooleanExtra("controls",old.controls),intent.getBooleanExtra("dense",old.dense))
        }
    }

    private class Output(context: Context, val surface: Surface) {
        private val thread=HandlerThread("OutlineGL").apply { start() }
        private val worker=Handler(thread.looper)
        private val renderer=OutlineRenderer(context.assets)
        private var ready=false
        private var state=OutlineSample()
        private var running=false
        private var pendingVerification: OutlineSample? = null
        private var start=0L
        private var frames=0
        private val timings=LongArray(120)
        private var timeMs=0L
        private val draw=object : Runnable {
            override fun run() {
                if (!ready || !running) return
                try {
                    val now=SystemClock.elapsedRealtime()
                    if (state.scroll) timeMs+=now-start
                    val begin=System.nanoTime()
                    renderer.frame(state,timeMs,false)
                    timings[frames++]=System.nanoTime()-begin
                    if (frames==timings.size) {
                        val sorted=timings.sorted()
                        Log.i(OutlineRenderer.TAG,"submitSwapWallUs p50=${sorted[59]/1000} p95=${sorted[113]/1000} p99=${sorted[118]/1000} frames=$frames backend=${state.backend}")
                        frames=0
                    }
                    start=now
                    verifyIfReady()
                    if (state.scroll) worker.postDelayed(this,16)
                } catch (e: RuntimeException) { ready=false; Log.e(OutlineRenderer.TAG,"draw failed",e) }
            }
        }
        init { worker.post {
            try { renderer.attach(surface); ready=true }
            catch (e: RuntimeException) { Log.e(OutlineRenderer.TAG,"surface setup failed",e) }
        } }
        fun update(next: OutlineSample, active: Boolean) { worker.post {
            worker.removeCallbacks(draw)
            if (next!=state || active!=running) frames=0
            state=next; running=active; start=SystemClock.elapsedRealtime()
            if (active) draw.run()
        } }
        fun verify(s: OutlineSample) { worker.post {
            pendingVerification=s
            verifyIfReady()
        } }
        private fun verifyIfReady() {
            val s=pendingVerification ?: return
            if (!ready || !running) return
            pendingVerification=null
            try {
                for (backend in OutlineBackend.entries) for (mode in 0..2)
                    renderer.frame(s.copy(mode=mode,backend=backend,scroll=false),0,true)
                renderer.frame(state,timeMs,false)
                Log.i(OutlineRenderer.TAG,"verification complete")
            } catch (e: RuntimeException) { Log.e(OutlineRenderer.TAG,"verification failed",e) }
        }
        fun close() { worker.post {
            ready=false; worker.removeCallbacks(draw); renderer.close(); thread.quitSafely()
        } }
    }
}
