package io.github.tinmachine.eidolon

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.opengl.EGL14 as EGL
import android.opengl.EGLConfig
import android.opengl.GLES30 as GL
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

internal enum class OutlineBackend { BITMAP, SDF, MTSDF, STROKER, MORPH }
internal data class OutlineSample(
    val mode: Int = 2, val backend: OutlineBackend = OutlineBackend.BITMAP,
    val width: Int = 1, val textSize: Int = 40, val foreground: Int? = null, val outline: Int? = null, val scroll: Boolean = false,
    val controls: Boolean = true, val dense: Boolean = false,
)

/** All EGL and GL objects are confined to the panel's render worker. The SDK owns the Surface. */
internal class OutlineRenderer(private val assets: AssetManager) : AutoCloseable {
    private var display = EGL.EGL_NO_DISPLAY
    private var context = EGL.EGL_NO_CONTEXT
    private var window = EGL.EGL_NO_SURFACE
    private lateinit var gpuTimer: OutlineGpuTimer
    private var program = 0
    private val textures = IntArray(3)
    private val buffers = IntArray(2)
    private var w = 0
    private var h = 0
    private var chars = ""
    private var extent = 0
    private var period = 0f
    private var readbackBuffer: ByteBuffer? = null
    private var textVertices = 0
    private var barVertices = 0
    private var last: OutlineSample? = null
    private val uniforms = HashMap<String, Int>()
    private val lines = listOf("Ready   y v w x k K M N A R", "0O  1lI  8B  rn m  cl d",
        ". , : ; ! | / \\ _ - = < >", "日本語入力・構築・監視・障害・機器・識別",
        "INFO   prod-01  latency=18ms", "ERROR  prod-O1  errno=13", "CPU  61.5 C    GPU  58.7 C")
    private val colors = listOf(0xe8f5ff,0xe8f5ff,0xe8f5ff,0xffffff,0x80e8b5,0xff925f,0x78bcff)

    fun attach(surface: Surface) {
        val started = SystemClock.elapsedRealtimeNanos()
        display = EGL.eglGetDisplay(EGL.EGL_DEFAULT_DISPLAY)
        check(EGL.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(EGL.EGL_RENDERABLE_TYPE, 0x40, EGL.EGL_SURFACE_TYPE, EGL.EGL_WINDOW_BIT,
            EGL.EGL_RED_SIZE,8,EGL.EGL_GREEN_SIZE,8,EGL.EGL_BLUE_SIZE,8,EGL.EGL_ALPHA_SIZE,8,EGL.EGL_NONE)
        check(EGL.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] == 1)
        context = EGL.eglCreateContext(display, configs[0], EGL.EGL_NO_CONTEXT, intArrayOf(EGL.EGL_CONTEXT_CLIENT_VERSION,3,EGL.EGL_NONE),0)
        window = EGL.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL.EGL_NONE),0)
        check(EGL.eglMakeCurrent(display,window,window,context))
        fun dimension(key: Int): Int = IntArray(1).also { check(EGL.eglQuerySurface(display,window,key,it,0)) }[0]
        w = dimension(EGL.EGL_WIDTH); h = dimension(EGL.EGL_HEIGHT)
        require(w > 0 && h > 0)
        chars = assets.open("terminal-outline/repertoire.txt").bufferedReader().use { it.readText() }
        program = GL.glCreateProgram()
        for ((kind, name) in listOf(GL.GL_VERTEX_SHADER to "outline.vert", GL.GL_FRAGMENT_SHADER to "outline.frag")) {
            val shader = GL.glCreateShader(kind)
            GL.glShaderSource(shader, assets.open("terminal-outline/$name").bufferedReader().use { it.readText() })
            GL.glCompileShader(shader)
            val status = IntArray(1)
            GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { GL.glGetShaderInfoLog(shader) }
            GL.glAttachShader(program,shader); GL.glDeleteShader(shader)
        }
        GL.glLinkProgram(program)
        val status = IntArray(1)
        GL.glGetProgramiv(program, GL.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { GL.glGetProgramInfoLog(program) }
        GL.glUseProgram(program)
        GL.glGenTextures(3,textures,0)
        for ((unit,name) in listOf("coverage","mtsdf","border").withIndex()) {
            val options = BitmapFactory.Options().apply { inPremultiplied=false; inScaled=false }
            val bitmap = assets.open("terminal-outline/$name.png").use { BitmapFactory.decodeStream(it,null,options) }!!
            try {
                require(bitmap.rowBytes == bitmap.width*4 && !bitmap.isPremultiplied)
                val raw = ByteBuffer.allocateDirect(bitmap.byteCount)
                bitmap.copyPixelsToBuffer(raw); raw.rewind()
                GL.glActiveTexture(GL.GL_TEXTURE0+unit)
                GL.glBindTexture(GL.GL_TEXTURE_2D,textures[unit])
                GL.glTexImage2D(GL.GL_TEXTURE_2D,0,GL.GL_RGBA8,bitmap.width,bitmap.height,0,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,raw)
                for (filter in listOf(GL.GL_TEXTURE_MIN_FILTER,GL.GL_TEXTURE_MAG_FILTER))
                    GL.glTexParameteri(GL.GL_TEXTURE_2D,filter,GL.GL_LINEAR)
                for (wrap in listOf(GL.GL_TEXTURE_WRAP_S,GL.GL_TEXTURE_WRAP_T))
                    GL.glTexParameteri(GL.GL_TEXTURE_2D,wrap,GL.GL_CLAMP_TO_EDGE)
                GL.glUniform1i(uniform(name),unit)
                extent = bitmap.height
            } finally { bitmap.recycle() }
        }
        GL.glGenBuffers(2,buffers,0)
        GL.glViewport(0,0,w,h)
        GL.glUniform2f(uniform("viewport"),w.toFloat(),h.toFloat())
        GL.glEnable(GL.GL_BLEND)
        GL.glBlendFunc(GL.GL_ONE, GL.GL_ONE_MINUS_SRC_ALPHA)
        gpuTimer = OutlineGpuTimer()
        check(GL.glGetError()==GL.GL_NO_ERROR)
        Log.i(TAG,"ready size=${w}x$h atlasBytes=${textures.size*16*56*extent*4} coldMs=${(SystemClock.elapsedRealtimeNanos()-started)/1000000}")
    }

    private fun uniform(name: String) = uniforms.getOrPut(name) { GL.glGetUniformLocation(program,name) }
    private fun upload(slot: Int, data: ArrayList<Float>): Int {
        val bytes = ByteBuffer.allocateDirect(data.size*4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (v in data) bytes.put(v)
        bytes.flip()
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER,buffers[slot])
        GL.glBufferData(GL.GL_ARRAY_BUFFER,data.size*4,bytes,GL.GL_STATIC_DRAW)
        return data.size / 7
    }
    private fun text(vertices: ArrayList<Float>, string: String, x: Float, y: Float, scale: Float, color: Int) {
        var pen = x
        for (char in string) {
            val i = chars.indexOf(char)
            if (i >= 0 && char != ' ') {
                val col = i % 16
                val row = i / 16
                for (corner in CORNERS) {
                    val u = (corner and 1).toFloat(); val v = (corner shr 1).toFloat()
                    vertices.add(pen + (u*56-6)*scale); vertices.add(y + (v*56-39)*scale)
                    vertices.add((col+u)/16); vertices.add((row+v)*56/extent)
                    vertices.add((color shr 16 and 255)/255f)
                    vertices.add((color shr 8 and 255)/255f)
                    vertices.add((color and 255)/255f)
                }
            }
            pen += (if (char.code >= 0x3000) 40 else 20)*scale
        }
    }
    private fun layout(s: OutlineSample) {
        if (last?.textSize != s.textSize || last?.dense != s.dense) {
            val rows = ArrayList<Float>()
            val factor = s.textSize / 40f
            val pitch = 51*factor
            period = lines.size*pitch
            val n = (h/pitch).toInt()+lines.size+2
            for (row in 0 until n) {
                val i = row % lines.size
                val copies = if (s.dense) 4 else 1
                text(rows,List(copies) { lines[i] }.joinToString("  "), w*.035f, h*.09f+row*pitch, factor, colors[i])
            }
            textVertices = upload(0,rows)
        }
        if (last != s) {
            val bar = ArrayList<Float>()
            if (s.controls) {
                val labels = listOf("ABC:${"ABC"[s.mode]}",s.backend.name,"W:${s.width}", "PX:${s.textSize}","SCROLL","HIDE","CLOSE")
                for ((i,label) in labels.withIndex()) text(bar,label,(i+.12f)*w/7,h*.955f,w/1024f*.56f,0xcceeff)
            }
            barVertices = upload(1,bar)
        }
        last=s
    }
    private fun drawBatch(slot: Int, count: Int) {
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER,buffers[slot])
        for ((index,size) in listOf(2,2,3).withIndex()) {
            GL.glEnableVertexAttribArray(index)
            GL.glVertexAttribPointer(index,size,GL.GL_FLOAT,false,28,listOf(0,8,16)[index])
        }
        GL.glDrawArrays(GL.GL_TRIANGLES,0,count)
    }
    fun frame(s: OutlineSample, scrollTimeMs: Long, readback: Boolean) {
        layout(s)
        GL.glClearColor(0f,0f,0f,0f); GL.glClear(GL.GL_COLOR_BUFFER_BIT)
        fun color(name: String, rgb: Int?) {
            GL.glUniform4f(uniform(name), ((rgb ?: 0) shr 16 and 255)/255f,
                ((rgb ?: 0) shr 8 and 255)/255f, ((rgb ?: 0) and 255)/255f, if (rgb == null) 0f else 1f)
        }
        color("foreground", s.foreground); color("outline", s.outline)
        GL.glUniform1i(uniform("mode"),s.mode)
        GL.glUniform1i(uniform("backend"),s.backend.ordinal)
        GL.glUniform1f(uniform("width"),s.width.toFloat())
        GL.glUniform1f(uniform("offsetY"), if (s.scroll) (scrollTimeMs*.055f % period) else 0f)
        GL.glEnable(GL.GL_SCISSOR_TEST)
        GL.glScissor(0,(h*.15f).toInt(),w,(h*.83f).toInt())
        val measure = s.scroll && !readback
        if (measure) gpuTimer.begin(s)
        drawBatch(0,textVertices)
        if (measure) gpuTimer.end()
        GL.glDisable(GL.GL_SCISSOR_TEST)
        GL.glUniform1f(uniform("offsetY"),0f); GL.glUniform1i(uniform("mode"),0)
        color("foreground", null)
        drawBatch(1,barVertices)
        if (readback) measurePixels(s)
        check(EGL.eglSwapBuffers(display,window)) { "eglSwapBuffers ${EGL.eglGetError()}" }
    }
    private fun measurePixels(s: OutlineSample) {
        val start = (h*.16f).toInt()
        val size = w*((h*.98f).toInt()-start)
        val pixels = readbackBuffer ?: ByteBuffer.allocateDirect(size*4).also { readbackBuffer=it }
        pixels.clear()
        GL.glReadPixels(0,start,w,size/w,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,pixels)
        check(GL.glGetError()==GL.GL_NO_ERROR)
        val alphaChannel = ByteArray(size)
        val colorChannels = ByteArray(size*3)
        var ink=0; var aa=0; var emptyColor=0; var marginInk=0
        repeat(size) { i ->
            val r=pixels.get().toInt() and 255; val g=pixels.get().toInt() and 255
            val b=pixels.get().toInt() and 255; val a=pixels.get().toInt() and 255
            alphaChannel[i]=a.toByte()
            colorChannels[3*i]=r.toByte(); colorChannels[3*i+1]=g.toByte(); colorChannels[3*i+2]=b.toByte()
            if (a>0) ink++ else if (r+g+b>0) emptyColor++
            if (a in 1..254) aa++
            if (i%w < w/100 && a!=0) marginInk++
        }
        val alpha=CRC32().apply { update(alphaChannel) }
        val rgb=CRC32().apply { update(colorChannels) }
        Log.i(TAG,"pixels backend=${s.backend} mode=${s.mode} alpha=${alpha.value} rgb=${rgb.value} ink=$ink aa=$aa emptyColor=$emptyColor marginInk=$marginInk")
    }
    override fun close() {
        if (display != EGL.EGL_NO_DISPLAY) {
            EGL.eglMakeCurrent(display,EGL.EGL_NO_SURFACE,EGL.EGL_NO_SURFACE,EGL.EGL_NO_CONTEXT)
            if (window != EGL.EGL_NO_SURFACE) EGL.eglDestroySurface(display,window)
            if (context != EGL.EGL_NO_CONTEXT) EGL.eglDestroyContext(display,context)
            EGL.eglTerminate(display); EGL.eglReleaseThread()
        }
    }
    companion object {
        const val TAG = "EidolonOutline"
        private val CORNERS = intArrayOf(0,1,2,2,1,3)
    }
}
