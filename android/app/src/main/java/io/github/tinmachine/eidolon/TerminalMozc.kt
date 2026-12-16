package io.github.tinmachine.eidolon

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.ArrayBlockingQueue

internal data class TerminalImeFrame(
    val preedit: String = "",
    val candidates: List<String> = emptyList(),
    val cursor: Int = -1,
    val revision: Int = 0,
)

/** One ordered key stream per composition owner. Only the UI owner may deliver a reply to the PTY. */
internal class TerminalMozc(
    private val ready: () -> Unit,
    private val result: (TerminalImeFrame, String, Int?, Int) -> Unit,
    private val failed: () -> Unit,
) : AutoCloseable {
    private data class Request(val kind: Int, val value: Int, val argument: Int)
    private val queue = ArrayBlockingQueue<Request>(128)
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    private var socket: ParcelFileDescriptor? = null
    private val thread = Thread(::run, "TerminalMozc")

    fun start() = thread.start()
    fun key(code: Int, mods: Int) = queue.offer(Request(0, code, mods))
    fun select(index: Int, revision: Int) = queue.offer(Request(1, index, revision))

    private fun run() {
        try {
            var fd = NativeSessionHost.openTerminalImeSocket()
            if (fd < 0) {
                NativeSessionHost.refreshShelfHost(LauncherSource.TERMUX)
                val until = SystemClock.elapsedRealtime() + 8000
                while (!closed && fd < 0 && SystemClock.elapsedRealtime() < until) {
                    Thread.sleep(100)
                    fd = NativeSessionHost.openTerminalImeSocket()
                }
            }
            check(fd >= 0)
            ParcelFileDescriptor.adoptFd(fd).use { owner ->
                try {
                    synchronized(this) {
                        if (closed) return
                        socket = owner
                    }
                    val timeout = StructTimeval.fromMillis(8000)
                    Os.setsockoptTimeval(owner.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, timeout)
                    Os.setsockoptTimeval(owner.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, timeout)
                    DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(owner.dup())).use { input ->
                        DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(owner.dup()))).use { output ->
                            check(read(input).getInt("version") == 1)
                            ui.post { if (!closed) ready() }
                            while (!closed) {
                                val request = queue.take()
                                output.writeInt(request.kind)
                                output.writeInt(request.value)
                                output.writeInt(request.argument)
                                output.flush()
                                val reply = read(input)
                                val rows = reply.getJSONArray("candidates")
                                check(rows.length() <= 32)
                                val frame = TerminalImeFrame(reply.getString("preedit"), List(rows.length()) { rows.getString(it) },
                                    reply.getInt("cursor"), reply.getInt("revision"))
                                val commit = reply.getString("commit")
                                val pass = request.value.takeIf { request.kind == 0 && !reply.getBoolean("used") }
                                ui.post { if (!closed) result(frame, commit, pass, request.argument) }
                            }
                        }
                    }
                } finally {
                    synchronized(this) { socket = null }
                }
            }
        } catch (_: Exception) {
            ui.post { if (!closed) failed() }
        }
    }

    private fun read(input: DataInputStream): JSONObject {
        val size = input.readInt()
        check(size in 1..65536)
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return JSONObject(bytes.toString(Charsets.UTF_8))
    }

    @Synchronized override fun close() {
        closed = true
        socket?.let { runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) } }
        thread.interrupt()
        queue.clear()
    }
}
