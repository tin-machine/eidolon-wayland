package io.github.tinmachine.eidolon

import android.opengl.GLES30 as GL
import android.util.Log

/** A small ring of asynchronous elapsed-time queries. An unavailable result never blocks drawing. */
internal class OutlineGpuTimer {
    private val names = IntArray(6)
    private val pending = BooleanArray(names.size)
    private val answer = IntArray(1)
    private var active = -1
    private val samples = LongArray(120)
    private var count = 0
    private var key: OutlineSample? = null
    private val enabled: Boolean

    init {
        GL.glGetIntegerv(GL.GL_NUM_EXTENSIONS, answer, 0)
        enabled = (0 until answer[0]).any {
            GL.glGetStringi(GL.GL_EXTENSIONS, it) == "GL_EXT_disjoint_timer_query"
        }
        if (enabled) GL.glGenQueries(names.size, names, 0)
        Log.i(OutlineRenderer.TAG, "elapsedQuery=$enabled")
    }

    fun begin(s: OutlineSample) {
        if (!enabled) return
        GL.glGetIntegerv(GPU_DISJOINT, answer, 0)
        if (answer[0] != 0 || s != key) {
            // A past query's result belongs to its original workload and clock interval.
            pending.fill(false)
            count = 0
            key = s
        }
        for (i in names.indices) {
            if (!pending[i]) continue
            GL.glGetQueryObjectuiv(names[i], GL.GL_QUERY_RESULT_AVAILABLE, answer, 0)
            if (answer[0] == 0) continue
            GL.glGetQueryObjectuiv(names[i], GL.GL_QUERY_RESULT, answer, 0)
            samples[count++] = Integer.toUnsignedLong(answer[0]) / 1000
            pending[i] = false
            if (count == samples.size) {
                val sorted = samples.sorted()
                Log.i(OutlineRenderer.TAG, "textGpuUs p50=${sorted[59]} p95=${sorted[113]} p99=${sorted[118]} frames=$count backend=${s.backend}")
                count = 0
            }
        }
        active = pending.indexOf(false)
        if (active >= 0) GL.glBeginQuery(TIME_ELAPSED, names[active])
    }

    fun end() {
        if (active < 0) return
        GL.glEndQuery(TIME_ELAPSED)
        pending[active] = true
        active = -1
    }

    companion object {
        private const val TIME_ELAPSED = 0x88BF
        private const val GPU_DISJOINT = 0x8FBB
    }
}
