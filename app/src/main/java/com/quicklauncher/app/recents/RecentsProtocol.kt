package com.quicklauncher.app.recents

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/** Localhost port shared with the root helper process. */
const val RECENTS_HELPER_PORT = 47653

data class RecentsTask(
    val taskId: Int,
    val packageName: String,
    val label: String,
    val snapshotPath: String,
    val topClass: String
)

/**
 * Line protocol with [RecentsHelper]. Every message is a single UTF-8 line.
 * Helper -> app: HELLO, CURRENT, SHOW, MOVE, HOLD, UP, CANCEL, TASKS_BEGIN,
 * TOP, TASK, TASKS_END, PONG.
 * App -> helper: STATE 0/1, PING, LIST, LAUNCH <id>, REMOVE <id>, HOME, CLEARALL.
 */
class RecentsHelperClient {
    companion object {
        // All socket writes happen off the main thread (StrictMode rejects sockets on main).
        private val sender = Executors.newSingleThreadExecutor { r ->
            Thread(r, "RecentsHelperSend").apply { isDaemon = true }
        }
    }

    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val sendLock = Any()

    fun connect(): Boolean {
        close()
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress("127.0.0.1", RECENTS_HELPER_PORT), 450)
            socket = s
            writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))
            reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            true
        } catch (_: Throwable) {
            close()
            false
        }
    }

    /** Blocking read loop; returns when the helper closes the connection. */
    fun readLoop(onLine: (String) -> Unit) {
        val r = reader ?: return
        try {
            while (true) {
                val line = r.readLine() ?: break
                onLine(line)
            }
        } catch (_: Throwable) {
        }
    }

    fun send(line: String) {
        try {
            sender.execute {
                synchronized(sendLock) {
                    try {
                        val w = writer ?: return@synchronized
                        w.write(line)
                        w.write("\n")
                        w.flush()
                    } catch (_: Throwable) {
                        // Connection dropped; the read loop notices and reconnects.
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun close() {
        synchronized(sendLock) {
            try { writer?.close() } catch (_: Throwable) {}
            try { reader?.close() } catch (_: Throwable) {}
            try { socket?.close() } catch (_: Throwable) {}
            writer = null
            reader = null
            socket = null
        }
    }
}
